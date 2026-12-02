import base64
import tempfile
import threading
import time
import unittest
from pathlib import Path

import relay_hub


class FakeAccounts:
    def devices(self, username):
        return []


JPEG = b"\xff\xd8\xff\xe0" + b"0" * 100


class RelayHubStateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.hub = relay_hub.UnifiedRelayHub(FakeAccounts(), Path(self.tmp.name))
        self.dev = relay_hub.RelayDevice("m7", {"name": "M7", "platform": "android", "username": "u"})
        self.hub.devices["m7"] = self.dev

    def tearDown(self):
        self.hub.mirror.close() if hasattr(self.hub.mirror, "close") else None
        self.tmp.cleanup()

    def poll(self, **body):
        return self.hub.poll(self.dev, body)

    def test_unchanged_queue_keeps_last_queue(self):
        self.poll(state={"queue": [{"id": 1}, {"id": 2}], "queueOffset": 0, "queueTotal": 2, "index": 1})
        reply = self.poll(state={"queueUnchanged": True, "queueTotal": 2, "index": 1, "playing": True})
        self.assertNotIn("queue_needed", reply)
        self.assertEqual([1, 2], [t["id"] for t in self.dev.state["queue"]])
        self.assertTrue(self.dev.state["playing"])
        self.assertNotIn("queueUnchanged", self.dev.state)

    def test_unchanged_queue_without_history_asks_for_it(self):
        reply = self.poll(state={"queueUnchanged": True, "index": 0})
        self.assertTrue(reply.get("queue_needed"))

    def test_local_cover_is_requested_stored_and_linked(self):
        state = {"nowPlaying": {"id": 7, "cover": "/api/artwork/7"}, "queue": [{"id": 7, "cover": "/api/artwork/7"}], "index": 0}
        reply = self.poll(state=state, artwork_key="7:1:2")
        self.assertEqual("7:1:2", reply.get("artwork_needed"))
        reply = self.poll(state=state, artwork_key="7:1:2",
                          artwork={"key": "7:1:2", "jpeg": base64.b64encode(JPEG).decode()})
        self.assertNotIn("artwork_needed", reply)
        cover = self.dev.state["nowPlaying"]["cover"]
        self.assertRegex(cover, r"^/artwork/r/[A-Za-z0-9_-]{24}\.jpg$")
        self.assertEqual(cover, self.dev.state["queue"][0]["cover"])
        self.assertEqual(JPEG, self.hub.artwork_bytes(cover.split("/")[-1][:-4]))

        # Control receipts point at the same thumbnail instead of the phone-only address.
        self.poll(state=state, artwork_key="7:1:2",
                  result={"id": "c1", "payload": {"nowPlaying": {"id": 7, "cover": "/api/artwork/7"}}})
        self.assertEqual(cover, self.dev.receipts["c1"][1]["payload"]["nowPlaying"]["cover"])

        # A new track asks again and is never shown with the previous track's cover.
        reply = self.poll(state={"nowPlaying": {"id": 8}}, artwork_key="8:1:2")
        self.assertEqual("8:1:2", reply.get("artwork_needed"))
        self.assertNotIn("cover", self.dev.state["nowPlaying"])
        # Its upload replaces the old thumbnail, so each device keeps one at most.
        self.poll(state={"nowPlaying": {"id": 8}}, artwork_key="8:1:2",
                  artwork={"key": "8:1:2", "jpeg": base64.b64encode(JPEG).decode()})
        self.assertIsNone(self.hub.artwork_bytes(cover.split("/")[-1][:-4]))
        self.assertEqual(1, len(self.hub.artworks))

    def test_local_library_without_mirror_goes_to_device(self):
        self.poll(state={"index": 0})
        res = self.hub.control(self.dev, {"op": "library", "action": "local", "query": ""})
        self.assertTrue(res.get("queued"))

    def test_new_library_revision_asks_for_sync(self):
        reply = self.poll(state={"index": 0}, library_rev="v2:5")
        self.assertTrue(reply.get("library_sync_needed"))

    def test_synced_library_is_not_requested_again(self):
        self.hub.mirror.sync("m7", "v3:5", [{"id": 1, "title": "a", "artist": "b", "album": "c"}])
        self.assertNotIn("library_sync_needed", self.poll(state={"index": 0}, library_rev="v2:5"))
        self.assertTrue(self.poll(state={"index": 0}, library_rev="v2:6").get("library_sync_needed"))

    def test_mirrored_album_cover_is_fetched_from_device_once(self):
        self.hub.mirror.sync("m7", "v3:1", [{"id": 42, "title": "t", "artist": "a", "album": "Al"}])
        self.poll(state={"index": 0})
        groups = self.hub.mirror.query_local("m7", {"op": "library", "action": "local", "category": 1})["groups"]
        token = groups[0]["cover"].split("/")[-1][:-4]
        asked = []

        def phone():
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline:
                with self.hub.lock:
                    pending = list(self.dev.pending)
                    self.dev.pending.clear()
                for _, cid, cmd in pending:
                    asked.append(cmd)
                    self.hub.report_receipt(self.dev, {"id": cid, "payload": {"jpeg": base64.b64encode(JPEG).decode()}})
                    return
                time.sleep(0.02)

        worker = threading.Thread(target=phone)
        worker.start()
        self.assertEqual(JPEG, self.hub.fetch_mirror_artwork(token))
        worker.join()
        self.assertEqual([{"op": "artwork", "id": 42}], asked)
        # Served from the cache afterwards, without asking the phone again.
        self.assertEqual(JPEG, self.hub.fetch_mirror_artwork(token))
        self.assertEqual(1, len(asked))

    def test_unknown_mirror_cover_token(self):
        self.assertIsNone(self.hub.fetch_mirror_artwork("x" * 24))

    def test_control_and_receipt_speak_both_remote_formats(self):
        self.poll(state={"index": 0})
        sent = self.hub.control(self.dev, {"op": "toggle"})
        self.assertEqual(sent["id"], sent["command"])
        pending = self.hub.receipt(self.dev, sent["id"])
        self.assertTrue(pending["pending"])
        self.assertNotIn("result", pending)
        self.poll(state={"index": 0}, result={"id": sent["id"], "payload": {"playing": True}})
        done = self.hub.receipt(self.dev, sent["id"])
        self.assertEqual({"playing": True}, done["payload"])
        self.assertEqual({"playing": True}, done["result"])

    def test_device_cover_paths_become_mirror_album_covers(self):
        self.hub.mirror.sync("m7", "v3:1", [
            {"id": -5, "title": "t1", "artist": "a", "album": "Al"},
            {"id": -6, "title": "t2", "artist": "a", "album": "Al"},
        ])
        self.poll(state={"index": 0})
        sent = self.hub.control(self.dev, {"op": "library", "action": "classical"})
        self.hub.report_receipt(self.dev, {"id": sent["id"], "payload": {"albums": [
            {"cover": "/api/artwork/-5"}, {"cover": "/api/artwork/-6"}, {"cover": "/api/artwork/-99"},
            {"cover": "https://example.com/x.jpg"}]}})
        albums = self.hub.receipt(self.dev, sent["id"])["result"]["albums"]
        self.assertRegex(albums[0]["cover"], r"^/artwork/m/[A-Za-z0-9_-]+\.jpg$")
        self.assertEqual(albums[0]["cover"], albums[1]["cover"])  # same album, one cover
        self.assertEqual("/api/artwork/-99", albums[2]["cover"])  # not mirrored: unchanged
        self.assertEqual("https://example.com/x.jpg", albums[3]["cover"])

    def test_web_cover_is_left_alone(self):
        state = {"nowPlaying": {"id": 7, "cover": "https://example.com/a.jpg"}}
        self.poll(state=state, artwork_key="7:1:2", artwork={"key": "7:1:2", "jpeg": base64.b64encode(JPEG).decode()})
        self.assertEqual("https://example.com/a.jpg", self.dev.state["nowPlaying"]["cover"])

    def test_non_jpeg_upload_is_rejected(self):
        state = {"nowPlaying": {"id": 7, "cover": "/api/artwork/7"}}
        self.poll(state=state, artwork_key="7:1:2", artwork={"key": "7:1:2", "jpeg": base64.b64encode(b"<svg/>").decode()})
        self.assertEqual("/api/artwork/7", self.dev.state["nowPlaying"]["cover"])
        self.assertEqual({}, self.hub.artworks)


if __name__ == "__main__":
    unittest.main()
