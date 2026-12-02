"""Relay tests: account devices, remote control between devices and session isolation."""
import http.server
import json
import os
import tempfile
import threading
import unittest
import urllib.error
import urllib.request

import server
from accounts import Accounts


class RelayTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        database = os.path.join(self.tmp.name, "accounts.db")
        accounts = Accounts(database)
        accounts.create("alice", "password1")
        accounts.create("bob", "password2")
        relay = server.Relay({"admin_token": "A" * 40, "devices": {}, "origin": "https://relay.example.com",
                              "releases": self.tmp.name, "account_db": database})
        self.server = server.Server(("127.0.0.1", 0), relay)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.base = f"http://127.0.0.1:{self.server.server_address[1]}"
        self.desktop = self.login("alice", "password1", "desktop", "Linux 桌面播放器")
        self.phone = self.login("alice", "password1", "android", "Pixel")
        self.state = {"queue": [{"id": 1, "title": "Song A", "artist": "X", "kind": "tidal",
                                 "cover": "https://resources.tidal.com/a.jpg"}],
                      "index": 0, "playing": True, "revision": 1, "repeat": 0, "volume": 40}

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.tmp.cleanup()

    def call(self, path, body=None, session=None, device=False):
        request = urllib.request.Request(self.base + path, method="GET" if body is None else "POST",
                                         data=None if body is None else json.dumps(body).encode())
        if body is not None:
            request.add_header("Content-Type", "application/json")
        if session:
            request.add_header("Authorization", "Bearer " + session["key"])
            if device:
                request.add_header("X-Device-ID", session["id"])
        try:
            with urllib.request.urlopen(request) as response:
                return response.status, json.loads(response.read())
        except urllib.error.HTTPError as error:
            with error:
                return error.code, json.loads(error.read())

    def login(self, username, password, platform, name):
        status, body = self.call("/account/login", {"username": username, "password": password,
                                                     "platform": platform, "name": name})
        self.assertEqual(status, 200)
        return body

    def poll(self, session, state=None, result=None):
        message = {"state": state or self.state}
        if result is not None:
            message["result"] = result
        return self.call("/device/poll", message, session, device=True)

    def test_device_list_marks_self_and_now_playing(self):
        self.poll(self.phone)
        status, body = self.call("/api/devices", session=self.desktop)
        self.assertEqual(status, 200)
        devices = {device["name"]: device for device in body["devices"]}
        self.assertTrue(devices["Linux 桌面播放器"]["self"])
        self.assertFalse(devices["Linux 桌面播放器"]["online"])
        self.assertIsNone(devices["Linux 桌面播放器"]["nowPlaying"])
        phone = devices["Pixel"]
        self.assertFalse(phone["self"])
        self.assertTrue(phone["online"])
        self.assertEqual(phone["nowPlaying"], {"title": "Song A", "artist": "X",
                                               "cover": "https://resources.tidal.com/a.jpg", "playing": True})

    def test_now_playing_ignores_malformed_state(self):
        self.poll(self.phone, {"queue": "nope", "index": 3})
        _, body = self.call("/api/devices", session=self.desktop)
        self.assertIsNone(next(d for d in body["devices"] if d["name"] == "Pixel")["nowPlaying"])

    def test_desktop_controls_phone_through_receipts(self):
        self.poll(self.phone)
        phone = self.phone["id"]
        for command in ({"op": "toggle"}, {"op": "tracks", "ids": [5, 6], "index": 1, "mode": "play", "position": 9000},
                        {"op": "volume", "value": 30}, {"op": "clear"}, {"op": "quality", "value": "LOSSLESS"},
                        {"op": "tidal", "method": "GET", "path": "albums/1/tracks?limit=100"},
                        {"op": "download", "album": "1", "quality": "BEST"},
                        {"op": "downloads", "action": "cancel", "id": "job"}):
            status, sent = self.call("/api/control?device=" + phone, command, self.desktop)
            self.assertEqual(status, 200, command)
            _, pending = self.call(f"/api/receipt?device={phone}&command={sent['command']}", session=self.desktop)
            self.assertEqual(pending, {"pending": True})
            _, reply = self.poll(self.phone)
            self.assertEqual(reply["command"], command)
            reply_state = {**self.state, "playing": False}
            self.poll(self.phone, reply_state, {"id": reply["id"], "payload": reply_state})
            status, receipt = self.call(f"/api/receipt?device={phone}&command={sent['command']}", session=self.desktop)
            self.assertEqual((status, receipt), (200, {"result": reply_state}))

    def test_ai_commands_may_be_larger_than_other_commands(self):
        self.poll(self.phone)
        phone = self.phone["id"]
        chat = {"op": "ai", "messages": [{"role": "user", "content": "x" * 8000}]}
        status, sent = self.call("/api/control?device=" + phone, chat, self.desktop)
        self.assertEqual(status, 200)
        _, reply = self.poll(self.phone)
        self.assertEqual(reply["command"], chat)
        status, _ = self.call("/api/control?device=" + phone, {"op": "search", "query": "x" * 8000}, self.desktop)
        self.assertEqual(status, 400)
        status, _ = self.call("/api/control?device=" + phone, {"op": "ai-config"}, self.desktop)
        self.assertEqual(status, 200)

    def test_long_poll_delivers_command_without_delay(self):
        import time
        self.poll(self.phone)
        replies = []
        holder = threading.Thread(target=lambda: replies.append(
            self.call("/device/poll", {"state": self.state, "wait": True}, self.phone, device=True)))
        started = time.monotonic()
        holder.start()
        time.sleep(0.3)
        _, sent = self.call("/api/control?device=" + self.phone["id"], {"op": "toggle"}, self.desktop)
        waiting = []
        receipt = threading.Thread(target=lambda: waiting.append(self.call(
            f"/api/receipt?device={self.phone['id']}&command={sent['command']}&wait=1", session=self.desktop)))
        receipt.start()
        holder.join(3)
        status, reply = replies[0]
        self.assertEqual(status, 200)
        self.assertEqual(reply["command"], {"op": "toggle"})
        self.assertLess(time.monotonic() - started, 1.5, "the held poll should return as soon as the command arrives")
        answered = time.monotonic()
        status, ack = self.call("/device/poll", {"state": self.state, "wait": True,
                                                 "result": {"id": reply["id"], "payload": {"ok": True}}},
                                self.phone, device=True)
        self.assertEqual((status, ack), (200, {"wait": True}), "the receipt poll returns at once, marked for re-polling")
        receipt.join(3)
        self.assertEqual(waiting[0], (200, {"result": {"ok": True}}))
        self.assertLess(time.monotonic() - answered, 1.0)

    def test_idle_long_poll_times_out_with_wait_flag(self):
        import time
        started = time.monotonic()
        status, reply = self.call("/device/poll", {"state": self.state, "wait": True}, self.phone, device=True)
        self.assertEqual((status, reply), (200, {"wait": True}))
        self.assertGreaterEqual(time.monotonic() - started, server.POLL_HOLD - 0.1)
        status, reply = self.poll(self.phone)
        self.assertEqual((status, reply), (200, {}), "polls without wait still answer at once")

    def test_removed_device_is_released_from_long_poll(self):
        replies = []
        holder = threading.Thread(target=lambda: replies.append(
            self.call("/device/poll", {"state": self.state, "wait": True}, self.phone, device=True)))
        holder.start()
        import time
        time.sleep(0.3)
        self.call("/account/remove-device", {"id": self.phone["id"]}, self.desktop)
        holder.join(3)
        self.assertEqual(replies[0][0], 401)

    def test_unknown_command_is_rejected(self):
        self.poll(self.phone)
        status, _ = self.call("/api/control?device=" + self.phone["id"], {"op": "rm -rf"}, self.desktop)
        self.assertEqual(status, 400)

    def test_offline_device_cannot_be_controlled(self):
        status, body = self.call("/api/control?device=" + self.phone["id"], {"op": "toggle"}, self.desktop)
        self.assertEqual(status, 409)
        self.assertEqual(body["error"], "设备离线")

    def test_other_accounts_devices_are_invisible(self):
        self.poll(self.phone)
        bob = self.login("bob", "password2", "desktop", "Bob")
        _, body = self.call("/api/devices", session=bob)
        self.assertEqual([device["name"] for device in body["devices"]], ["Bob"])
        status, _ = self.call("/api/control?device=" + self.phone["id"], {"op": "toggle"}, bob)
        self.assertEqual(status, 404)
        status, _ = self.call("/api/state?device=" + self.phone["id"], session=bob)
        self.assertEqual(status, 404)

    def test_removed_device_must_sign_in_again(self):
        self.poll(self.phone)
        status, _ = self.call("/account/remove-device", {"id": self.phone["id"]}, self.desktop)
        self.assertEqual(status, 200)
        status, _ = self.poll(self.phone)
        self.assertEqual(status, 401)
        _, body = self.call("/api/devices", session=self.desktop)
        self.assertNotIn("Pixel", [device["name"] for device in body["devices"]])

    def test_last_seen_is_reported_in_seconds(self):
        self.poll(self.phone)
        _, body = self.call("/api/devices", session=self.desktop)
        devices = {device["name"]: device for device in body["devices"]}
        self.assertEqual(devices["Pixel"]["lastSeenAgo"], 0)
        self.assertIsNone(devices["Linux 桌面播放器"]["lastSeenAgo"], "never polled since the relay started")

    def test_sign_out_other_devices_keeps_this_one(self):
        tablet = self.login("alice", "password1", "android", "Tablet")
        bob = self.login("bob", "password2", "desktop", "Bob")
        self.poll(self.phone)
        status, _ = self.call("/account/logout-others", {}, self.desktop)
        self.assertEqual(status, 200)
        self.assertEqual(self.poll(self.phone)[0], 401)
        self.assertEqual(self.poll(tablet)[0], 401)
        _, body = self.call("/api/devices", session=self.desktop)
        self.assertEqual([device["name"] for device in body["devices"]], ["Linux 桌面播放器"])
        self.assertEqual(self.poll(self.desktop)[0], 200, "the requesting device stays signed in")
        self.assertEqual(self.call("/api/devices", session=bob)[0], 200, "other accounts are untouched")

    def test_local_cover_is_uploaded_once_and_linked(self):
        import base64
        jpeg = b"\xff\xd8\xff\xe0" + b"cover" * 10
        local = {**self.state, "queue": [{"id": -5, "title": "Local", "artist": "X", "cover": "", "kind": "local"}]}
        message = {"state": local, "artwork_key": "-5:100:200"}
        status, reply = self.call("/device/poll", message, self.phone, device=True)
        self.assertEqual(reply.get("artwork_needed"), "-5:100:200")
        upload = {**message, "artwork": {"key": "-5:100:200", "jpeg": base64.b64encode(jpeg).decode()}}
        status, reply = self.call("/device/poll", upload, self.phone, device=True)
        self.assertNotIn("artwork_needed", reply)
        _, body = self.call("/api/devices", session=self.desktop)
        cover = next(d for d in body["devices"] if d["name"] == "Pixel")["nowPlaying"]["cover"]
        self.assertRegex(cover, r"^https://relay\.example\.com/artwork/[A-Za-z0-9_-]{24}\.jpg$")
        _, state = self.call("/api/state?device=" + self.phone["id"], session=self.desktop)
        self.assertEqual(state["queue"][0]["cover"], cover)
        path = cover.removeprefix("https://relay.example.com")
        with urllib.request.urlopen(self.base + path) as response:
            self.assertEqual((response.headers["Content-Type"], response.read()), ("image/jpeg", jpeg))
        # The next track replaces the cover; the old link stops working.
        self.call("/device/poll", {"state": local, "artwork_key": "-6:1:1"}, self.phone, device=True)
        self.call("/device/poll", {"state": local, "artwork_key": "-6:1:1",
                                   "artwork": {"key": "-6:1:1", "none": True}}, self.phone, device=True)
        self.assertEqual(self.call(path)[0], 404)
        _, reply = self.call("/device/poll", {"state": local, "artwork_key": "-6:1:1"}, self.phone, device=True)
        self.assertNotIn("artwork_needed", reply, "a track without a cover is not asked for again")

    def test_seek_receipt_keeps_the_relay_cover(self):
        import base64
        jpeg = b"\xff\xd8\xff\xe0" + b"cover" * 10
        local = {**self.state, "nowPlaying": {"id": -5, "title": "Local", "cover": ""},
                 "queue": [{"id": -5, "title": "Local", "cover": ""}]}
        self.call("/device/poll", {"state": local, "artwork_key": "-5:100:200",
                                   "artwork": {"key": "-5:100:200", "jpeg": base64.b64encode(jpeg).decode()}},
                  self.phone, device=True)
        _, state = self.call("/api/state?device=" + self.phone["id"], session=self.desktop)
        cover = state["nowPlaying"]["cover"]
        self.assertTrue(cover.startswith("https://relay.example.com/artwork/"))
        _, sent = self.call("/api/control?device=" + self.phone["id"], {"op": "seek", "ms": 1000}, self.desktop)
        _, reply = self.poll(self.phone)
        raw = {"slim": True, "nowPlaying": {"id": -5, "title": "Local", "cover": "/api/artwork/-5"}, "position": 1000}
        self.poll(self.phone, local, {"id": reply["id"], "payload": raw})
        _, receipt = self.call(f"/api/receipt?device={self.phone['id']}&command={sent['command']}", session=self.desktop)
        self.assertEqual(receipt["result"]["nowPlaying"]["cover"], cover)

    def test_cover_upload_rejects_non_jpeg(self):
        import base64
        local = {**self.state, "queue": [{"id": -5, "title": "Local", "cover": ""}]}
        self.call("/device/poll", {"state": local, "artwork_key": "k", "artwork": {
            "key": "k", "jpeg": base64.b64encode(b"<svg onload=alert(1)>").decode()}}, self.phone, device=True)
        _, state = self.call("/api/state?device=" + self.phone["id"], session=self.desktop)
        self.assertEqual(state["queue"][0]["cover"], "")

    def test_device_cannot_poll_as_another_device(self):
        status, _ = self.call("/device/poll", {"state": self.state},
                              {"key": self.desktop["key"], "id": self.phone["id"]}, device=True)
        self.assertEqual(status, 401)

    def test_csp_keeps_connections_same_origin(self):
        with urllib.request.urlopen(self.base + "/") as response:
            csp = response.headers.get("Content-Security-Policy", "")
            self.assertIn("connect-src 'self';", csp)

    def test_ai_requires_sign_in(self):
        status, _ = self.call("/api/ai", {"messages": [{"role": "user", "content": "hi"}]})
        self.assertEqual(status, 401)
        status, _ = self.call("/api/ai/config")
        self.assertEqual(status, 401)

    def test_ai_unconfigured_reports_and_refuses(self):
        status, body = self.call("/api/ai/config", session=self.desktop)
        self.assertEqual((status, body["configured"], body["managed"]), (200, False, True))
        status, _ = self.call("/api/ai", {"messages": [{"role": "user", "content": "hi"}]}, self.desktop)
        self.assertEqual(status, 503)
        status, _ = self.call("/api/ai/config", {"apiKey": "x"}, self.desktop)
        self.assertEqual(status, 405)

    def test_ai_uses_server_endpoint_and_key(self):
        seen = []

        class Upstream(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                seen.append((self.path, self.headers.get("Authorization"),
                             json.loads(self.rfile.read(int(self.headers["Content-Length"])))))
                reply = json.dumps({"choices": [{"message": {"content": " ok "}, "finish_reason": "stop"}]}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)

        upstream = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Upstream)
        threading.Thread(target=upstream.serve_forever, daemon=True).start()
        self.addCleanup(upstream.server_close)
        self.addCleanup(upstream.shutdown)
        gateway = self.server.relay.ai
        gateway.endpoint = f"http://127.0.0.1:{upstream.server_address[1]}/v1/chat/completions"
        gateway.model, gateway.key = "m1", "server-secret"
        status, body = self.call("/api/ai", {"messages": [{"role": "user", "content": "hi"}],
                                              "endpoint": "https://evil.example", "model": "x",
                                              "temperature": 9, "max_tokens": 99999}, self.desktop)
        self.assertEqual((status, body), (200, {"content": "ok", "finish": "stop"}))
        path, auth, sent = seen[0]
        self.assertEqual((path, auth), ("/v1/chat/completions", "Bearer server-secret"))
        self.assertEqual((sent["model"], sent["temperature"], sent["max_tokens"]), ("m1", 1.5, 4096))
        self.assertNotIn("endpoint", sent)
        status, body = self.call("/api/ai/config", session=self.desktop)
        self.assertNotIn("server-secret", json.dumps(body))
        status, _ = self.call("/api/ai", {"messages": [{"role": "tool", "content": "x"}]}, self.desktop)
        self.assertEqual(status, 400)

    def test_state_delta_omits_unchanged_queue(self):
        # First poll without a cached queue asks the device for the queue.
        status, reply = self.poll(self.phone, {"revision": 7, "index": 0, "rawIndex": 0, "queueUnchanged": True})
        self.assertEqual(status, 200)
        self.assertTrue(reply.get("queue_needed"))
        # Full state establishes the cached queue.
        full = {
            "revision": 7,
            "index": 0,
            "rawIndex": 0,
            "queueOffset": 0,
            "queueTotal": 4005,
            "playing": True,
            "position": 1000,
            "queue": [{"id": 1, "title": "Song", "artist": "Band", "cover": "https://example.com/c.jpg"}],
        }
        status, reply = self.poll(self.phone, full)
        self.assertEqual(status, 200)
        self.assertNotIn("queue_needed", reply)
        # Subsequent device heartbeat omits queue; relay preserves it and updates position.
        status, reply = self.poll(self.phone, {"revision": 7, "index": 0, "rawIndex": 0, "playing": True, "position": 2500, "queueUnchanged": True})
        self.assertEqual(status, 200)
        self.assertNotIn("queue_needed", reply)
        # Viewer without rev/idx gets full queue.
        status, body = self.call(f"/api/state?device={self.phone['id']}", session=self.desktop)
        self.assertEqual(status, 200)
        self.assertEqual(body["position"], 2500)
        self.assertEqual(len(body["queue"]), 1)
        # Viewer with matching rev & idx gets compact delta without queue.
        status, delta = self.call(f"/api/state?device={self.phone['id']}&rev=7&idx=0", session=self.desktop)
        self.assertEqual(status, 200)
        self.assertTrue(delta["queueUnchanged"])
        self.assertNotIn("queue", delta)
        self.assertEqual(delta["currentCover"], "https://example.com/c.jpg")
        # Viewer requesting slim=1 gets O(1) state with nowPlaying and no queue array.
        status, slim = self.call(f"/api/state?device={self.phone['id']}&slim=1", session=self.desktop)
        self.assertEqual(status, 200)
        self.assertTrue(slim["slim"])
        self.assertNotIn("queue", slim)
        self.assertEqual(slim["queueTotal"], 4005)
        self.assertEqual(slim["rawIndex"], 0)
        self.assertEqual(slim["nowPlaying"]["title"], "Song")
        # Paginated queue command is accepted by relay and delivered immediately via /device/receipt.
        status, queued = self.call(f"/api/control?device={self.phone['id']}",
                                   {"op": "queue", "offset": 0, "limit": 100, "aroundCurrent": True},
                                   session=self.desktop)
        self.assertEqual(status, 200)
        cmd_id = queued["command"]
        status, polled = self.poll(self.phone, {"revision": 7, "index": 0, "rawIndex": 0, "queueUnchanged": True})
        self.assertEqual(status, 200)
        self.assertEqual(polled["id"], cmd_id)
        status, ack = self.call("/device/receipt",
                                {"id": cmd_id, "payload": {"items": [], "offset": 0, "total": 0, "revision": 7}},
                                self.phone, device=True)
        self.assertEqual((status, ack), (200, {"ok": True}))
        status, got = self.call(f"/api/receipt?device={self.phone['id']}&command={cmd_id}", session=self.desktop)
        self.assertEqual(status, 200)
        self.assertEqual(got["result"]["revision"], 7)

    def test_cloud_library_mirror_sync_and_direct_query(self):
        import base64
        import gzip
        # 1. Poll with library_rev triggers library_sync_needed when relay has no mirror yet.
        status, reply = self.call("/device/poll", {"state": self.state, "library_rev": "42"}, self.phone, device=True)
        self.assertEqual(status, 200)
        self.assertTrue(reply.get("library_sync_needed"))

        # 2. Device uploads gzipped library metadata to /device/library-sync.
        payload = json.dumps({
            "revision": "42",
            "tracks": [
                {"id": -101, "title": "Track B", "artist": "pg.lost~MONO", "album": "Yes I Am",
                 "year": "2020", "genre": "Post-Rock",
                 "duration": 210, "trackNumber": 2, "discNumber": 1, "lossless": True, "lyrics": "none"},
                {"id": -102, "title": "Track A", "artist": "pg.lost", "album": "Yes I Am",
                 "year": "2020", "genre": "Post-Rock",
                 "duration": 180, "trackNumber": 1, "discNumber": 1, "lossless": True, "lyrics": "synced",
                 "audioFormat": "FLAC", "audioBadge": "Hi-Res FLAC",
                 "audioSummary": "Hi-Res FLAC · 24 bit / 96 kHz · 2814 kbps",
                 "bitDepth": 24, "sampleRate": 96000, "bitrate": 2814000},
                {"id": -103, "title": "Halcyon", "artist": "MONO", "album": "Hymn",
                 "year": "2009", "genre": "Post-Rock", "duration": 420, "trackNumber": 1, "lossless": False},
            ],
            "playlists": {"夜晚": [-103, -102]},
        }).encode()
        req = urllib.request.Request(
            f"{self.base}/device/library-sync",
            data=gzip.compress(payload),
            method="POST",
            headers={
                "Authorization": f"Bearer {self.phone['key']}",
                "X-Device-ID": self.phone["id"],
                "Content-Type": "application/json",
                "Content-Encoding": "gzip",
            },
        )
        with urllib.request.urlopen(req, timeout=5) as resp:
            synced = json.loads(resp.read())
            self.assertEqual(resp.status, 200)
        self.assertEqual(synced, {"ok": True, "revision": "42", "count": 3})

        # 3. Matching library_rev no longer asks to sync.
        status, reply = self.call("/device/poll", {"state": self.state, "library_rev": "42"}, self.phone, device=True)
        self.assertEqual(status, 200)
        self.assertFalse(reply.get("library_sync_needed"))

        # 4. Mark device offline and verify cloud mirror still serves local library queries directly.
        self.server.relay.account_devices[self.phone["id"]].last_seen = 0
        status, albums = self.call(f"/api/control?device={self.phone['id']}",
                                   {"op": "library", "action": "local", "category": 1, "offset": 0},
                                   session=self.desktop)
        self.assertEqual(status, 200)
        self.assertEqual(albums["result"]["total"], 2)
        self.assertEqual(albums["result"]["playlists"], ["夜晚"])

        # Album tracks sorted by trackNumber (Track A before Track B).
        yes_i_am = next(g for g in albums["result"]["groups"] if g["id"].startswith("yes i am"))
        status, album_tracks = self.call(f"/api/control?device={self.phone['id']}",
                                         {"op": "library", "action": "local", "category": 1, "group": yes_i_am["id"]},
                                         session=self.desktop)
        self.assertEqual([t["title"] for t in album_tracks["result"]["tracks"]], ["Track A", "Track B"])
        self.assertEqual(yes_i_am.get("audioBadge"), "Hi-Res FLAC")
        track_a = album_tracks["result"]["tracks"][0]
        self.assertEqual(track_a["audioBadge"], "Hi-Res FLAC")
        self.assertEqual(track_a["bitDepth"], 24)
        self.assertEqual(track_a["sampleRate"], 96000)
        self.assertEqual(track_a["bitrate"], 2814000)

        # Split artist ("pg.lost~MONO") matches MONO with 2 tracks.
        status, mono_tracks = self.call(f"/api/control?device={self.phone['id']}",
                                        {"op": "library", "action": "local", "artist": "MONO"},
                                        session=self.desktop)
        self.assertEqual(mono_tracks["result"]["total"], 2)

        # Playlist preserves order.
        status, pl_tracks = self.call(f"/api/control?device={self.phone['id']}",
                                      {"op": "library", "action": "local", "playlist": "夜晚"},
                                      session=self.desktop)
        self.assertEqual([t["id"] for t in pl_tracks["result"]["tracks"]], [-103, -102])

        # Missing lyrics query served directly from mirror.
        status, missing = self.call(f"/api/control?device={self.phone['id']}",
                                    {"op": "library", "action": "lyrics-missing"},
                                    session=self.desktop)
        self.assertEqual(missing["result"]["total"], 2)

        # 5. Bumped library_rev triggers resync again.
        status, reply = self.call("/device/poll", {"state": self.state, "library_rev": "43"}, self.phone, device=True)
        self.assertEqual(status, 200)
        self.assertTrue(reply.get("library_sync_needed"))

        # 6. Lazy album artwork fetch caches in cloud and serves even after device goes offline.
        cover_path = yes_i_am["cover"]
        self.assertTrue(cover_path.startswith("/artwork/m/"))
        sample_jpeg = b"\xff\xd8\xff\xe0" + b"\x00" * 32 + b"\xff\xd9"
        fetched = []

        def device_responder():
            st, polled = self.call("/device/poll", {"state": self.state, "wait": True}, self.phone, device=True)
            if st == 200 and polled.get("command", {}).get("op") == "artwork":
                self.call("/device/receipt",
                          {"id": polled["id"], "payload": {"jpeg": base64.b64encode(sample_jpeg).decode()}},
                          self.phone, device=True)

        worker = threading.Thread(target=device_responder)
        worker.start()
        with urllib.request.urlopen(self.base + cover_path, timeout=5) as resp:
            self.assertEqual(resp.status, 200)
            self.assertIn("immutable", resp.headers.get("Cache-Control", ""))
            fetched.append(resp.read())
        worker.join(3)
        self.assertEqual(fetched[0], sample_jpeg)

        # Device goes offline: cached album artwork is still served directly from cloud.
        self.server.relay.account_devices[self.phone["id"]].last_seen = 0
        with urllib.request.urlopen(self.base + cover_path, timeout=5) as resp:
            self.assertEqual(resp.status, 200)
            self.assertEqual(resp.read(), sample_jpeg)

        # Device listing exposes mirror summary even while offline.
        status, listing = self.call("/api/devices", session=self.desktop)
        self.assertEqual(status, 200)
        phone_entry = next(d for d in listing["devices"] if d["id"] == self.phone["id"])
        self.assertFalse(phone_entry["online"])
        self.assertEqual(phone_entry["mirror"]["tracks"], 3)
        self.assertEqual(phone_entry["mirror"]["albums"], 2)

        # Stable device_uid: logging in again reuses the exact same device id and keeps the mirror.
        status, first_uid = self.call("/account/login", {
            "username": "alice", "password": "password1",
            "platform": "android", "name": "M7-Stable", "device_uid": "and-abc123456789",
        })
        self.assertEqual(status, 200)
        status, second_uid = self.call("/account/login", {
            "username": "alice", "password": "password1",
            "platform": "android", "name": "M7-Stable", "device_uid": "and-abc123456789",
        })
        self.assertEqual(status, 200)
        self.assertEqual(first_uid["id"], second_uid["id"])
        self.assertNotEqual(first_uid["key"], second_uid["key"])


class ChineseRuleTest(unittest.TestCase):
    def test_every_request_asks_for_chinese(self):
        import ai_gateway
        alone = ai_gateway.AiGateway.request_body({"messages": [{"role": "user", "content": "hi"}]}, "m", "https://x")
        self.assertEqual(alone["messages"][0], {"role": "system", "content": ai_gateway.CHINESE})
        self.assertEqual(len(alone["messages"]), 2)
        joined = ai_gateway.AiGateway.request_body({"messages": [
            {"role": "system", "content": "你是音乐助理"}, {"role": "user", "content": "hi"}]}, "m", "https://x")
        self.assertEqual(joined["messages"][0]["content"], "你是音乐助理\n\n" + ai_gateway.CHINESE)
        self.assertEqual(len(joined["messages"]), 2)

if __name__ == "__main__":
    unittest.main()
