#!/usr/bin/env python3
"""Unit and integration tests for standalone lossless web player & network sources."""
import io
import json
import struct
import tempfile
import threading
import urllib.request
from pathlib import Path

import audio_probe
from network_sources import NetworkLibraryStore, WebDavDriver
from web_player_server import WebPlayerEngine, WebPlayerHTTPServer


def _make_fake_flac(
    sample_rate: int = 96000,
    bit_depth: int = 24,
    duration_sec: int = 200,
    comments: dict | None = None,
) -> bytes:
    out = bytearray(b"fLaC")
    # Block 0: STREAMINFO (34 bytes)
    total_samples = sample_rate * duration_sec
    channels_minus_1 = 1  # stereo
    bps_minus_1 = bit_depth - 1
    packed = (
        ((sample_rate & 0xFFFFF) << 44)
        | ((channels_minus_1 & 0x7) << 41)
        | ((bps_minus_1 & 0x1F) << 36)
        | (total_samples & 0xFFFFFFFFF)
    )
    streaminfo = b"\x10\x00\x10\x00\x00\x00\x00\x00\x00\x00" + struct.pack(">Q", packed) + (b"\x00" * 16)
    has_comments = bool(comments)
    out.append((0x00 if has_comments else 0x80) | 0)
    out.extend(len(streaminfo).to_bytes(3, "big"))
    out.extend(streaminfo)

    if comments:
        cbuf = bytearray()
        vendor = b"test"
        cbuf.extend(struct.pack("<I", len(vendor)))
        cbuf.extend(vendor)
        items = [f"{k}={v}".encode("utf-8") for k, v in comments.items()]
        cbuf.extend(struct.pack("<I", len(items)))
        for it in items:
            cbuf.extend(struct.pack("<I", len(it)))
            cbuf.extend(it)
        out.append(0x80 | 4)
        out.extend(len(cbuf).to_bytes(3, "big"))
        out.extend(cbuf)

    out.extend(b"\xff\xf8" * 64)  # dummy audio frame bytes
    return bytes(out)


def test_flac_probe_and_path_heuristics():
    flac_bytes = _make_fake_flac(
        sample_rate=96000,
        bit_depth=24,
        duration_sec=245,
        comments={
            "TITLE": "Symphony No. 5: I. Allegro con brio",
            "ARTIST": "Carlos Kleiber、Wiener Philharmoniker",
            "ALBUM": "Beethoven: Symphonies Nos. 5 & 7",
            "COMPOSER": "Ludwig van Beethoven",
            "WORK": "Symphony No. 5 in C minor, Op. 67",
            "PART": "I. Allegro con brio",
            "CONDUCTOR": "Carlos Kleiber",
            "ENSEMBLE": "Wiener Philharmoniker",
            "DATE": "1975-05-01",
            "TRACKNUMBER": "1/8",
            "DISCNUMBER": "1/1",
        },
    )
    info = audio_probe.probe_header_bytes(flac_bytes, "01. Allegro.flac", len(flac_bytes))
    assert info["audioFormat"] == "FLAC"
    assert info["lossless"] is True
    assert info["sampleRate"] == 96000
    assert info["bitDepth"] == 24
    assert info["duration"] == 245
    assert info["audioBadge"] == "24-bit/96kHz"
    assert info["composer"] == "Ludwig van Beethoven"
    assert info["work"] == "Symphony No. 5 in C minor, Op. 67"
    assert info["part"] == "I. Allegro con brio"
    assert info["conductor"] == "Carlos Kleiber"
    assert info["year"] == "1975"
    assert info["trackNumber"] == 1

    heur = audio_probe.parse_path_heuristics(
        "Alfred Brendel/Alfred Brendel - Schubert_ Piano Works 1822-1828/2-01. Schubert_ Piano Sonata No. 20_ 1. Allegro.flac",
        "2-01. Schubert_ Piano Sonata No. 20_ 1. Allegro.flac",
        classical=True,
    )
    assert heur["discNumber"] == 2
    assert heur["trackNumber"] == 1
    assert heur["artist"] == "Alfred Brendel"
    assert "Schubert: Piano Works" in heur["album"]
    assert "Schubert: Piano Sonata No. 20: 1. Allegro" == heur["title"]


def test_webdav_multistatus_parsing():
    drv = WebDavDriver({"url": "http://127.0.0.1:19798/dav", "subpath": "/百度网盘/来自：Shanling M7/Classical"})
    sample_xml = b"""<?xml version="1.0" encoding="utf-8"?>
    <D:multistatus xmlns:D="DAV:">
      <D:response>
        <D:href>/dav/%E7%99%BE%E5%BA%A6%E7%BD%91%E7%9B%98/%E6%9D%A5%E8%87%AA%EF%BC%9AShanling%20M7/Classical/</D:href>
        <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
      </D:response>
      <D:response>
        <D:href>/dav/%E7%99%BE%E5%BA%A6%E7%BD%91%E7%9B%98/%E6%9D%A5%E8%87%AA%EF%BC%9AShanling%20M7/Classical/Alfred%20Brendel/</D:href>
        <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
      </D:response>
      <D:response>
        <D:href>/dav/%E7%99%BE%E5%BA%A6%E7%BD%91%E7%9B%98/%E6%9D%A5%E8%87%AA%EF%BC%9AShanling%20M7/Classical/01.%20Test.flac</D:href>
        <D:propstat><D:prop><D:getcontentlength>32029948</D:getcontentlength><D:getetag>"abc123"</D:getetag></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
      </D:response>
    </D:multistatus>"""
    entries = drv._parse_multistatus(sample_xml, "/dav/百度网盘/来自：Shanling M7/Classical/")
    assert len(entries) == 2
    assert entries[0].is_dir is True
    assert entries[0].name == "Alfred Brendel"
    assert entries[0].rel_path == "Alfred Brendel"
    assert entries[1].is_dir is False
    assert entries[1].name == "01. Test.flac"
    assert entries[1].size == 32029948


def test_end_to_end_web_player_server():
    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        pop_dir = tmp_path / "pop" / "万能青年旅店" / "万能青年旅店"
        cls_dir = tmp_path / "classical" / "Carlos Kleiber" / "Beethoven Symphonies"
        pop_dir.mkdir(parents=True)
        cls_dir.mkdir(parents=True)

        pop_flac = _make_fake_flac(
            sample_rate=44100,
            bit_depth=16,
            duration_sec=310,
            comments={
                "TITLE": "杀死那个石家庄人",
                "ARTIST": "万能青年旅店",
                "ALBUM": "万能青年旅店",
                "GENRE": "Rock",
                "DATE": "2010",
                "TRACKNUMBER": "6",
            },
        )
        (pop_dir / "06. 杀死那个石家庄人.flac").write_bytes(pop_flac)
        (pop_dir / "06. 杀死那个石家庄人.lrc").write_text("[00:01.00]傍晚6点下班\n", encoding="utf-8")

        cls_flac = _make_fake_flac(
            sample_rate=96000,
            bit_depth=24,
            duration_sec=440,
            comments={
                "TITLE": "Symphony No. 5 in C minor, Op. 67: I. Allegro con brio",
                "ARTIST": "Carlos Kleiber、Wiener Philharmoniker",
                "ALBUM": "Beethoven: Symphonies Nos. 5 & 7",
                "COMPOSER": "Ludwig van Beethoven",
                "WORK": "Symphony No. 5 in C minor, Op. 67",
                "PART": "I. Allegro con brio",
                "CONDUCTOR": "Carlos Kleiber",
                "ENSEMBLE": "Wiener Philharmoniker",
                "DATE": "1975",
                "TRACKNUMBER": "1",
            },
        )
        (cls_dir / "01. Allegro con brio.flac").write_bytes(cls_flac)

        store = NetworkLibraryStore(tmp_path / "data")
        store.save_source({
            "id": "src_pop",
            "name": "测试流行库",
            "kind": "local",
            "libraryType": "standard",
            "rateLimited": False,
            "config": {"path": str(tmp_path / "pop")},
        })
        store.save_source({
            "id": "src_cls",
            "name": "测试古典库",
            "kind": "local",
            "libraryType": "classical",
            "rateLimited": False,
            "config": {"path": str(tmp_path / "classical")},
        })
        store.scan_all_sync()

        engine = WebPlayerEngine(store)
        httpd = WebPlayerHTTPServer(("127.0.0.1", 0), engine)
        port = httpd.server_address[1]
        t = threading.Thread(target=httpd.serve_forever, daemon=True)
        t.start()

        try:
            base = f"http://127.0.0.1:{port}"

            # 1. Unauthenticated / injects data-web-player="1" and locks body before login; /api/state returns 401
            html = urllib.request.urlopen(f"{base}/").read().decode("utf-8")
            assert 'data-web-player="1"' in html
            assert 'class="cloud-locked"' in html
            try:
                urllib.request.urlopen(f"{base}/api/state")
                assert False, "Expected 401 before login"
            except urllib.error.HTTPError as e:
                assert e.code == 401

            setup_req = urllib.request.Request(
                f"{base}/account/setup",
                data=json.dumps({"username": "admin", "password": "secret123"}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            setup_res = json.loads(urllib.request.urlopen(setup_req).read().decode("utf-8"))
            auth_hdr = {"Authorization": f"Bearer {setup_res['key']}"}

            def post_ctrl(payload):
                req = urllib.request.Request(
                    f"{base}/api/control",
                    data=json.dumps(payload).encode("utf-8"),
                    headers={"Content-Type": "application/json", **auth_hdr},
                    method="POST",
                )
                return json.loads(urllib.request.urlopen(req).read().decode("utf-8"))

            # 2. Strict dual-source isolation
            local_res = post_ctrl({"op": "library", "action": "local"})
            assert local_res["total"] == 1
            pop_track = local_res["tracks"][0]
            assert pop_track["title"] == "杀死那个石家庄人"

            cls_res = post_ctrl({"op": "library", "action": "classical", "tab": "composers"})
            assert cls_res["stats"]["tracks"] == 1
            assert any("贝多芬" in c["name"] for c in cls_res["composers"])

            # 3. Play track & verify queue state
            state = post_ctrl({"op": "library", "action": "play-list", "tracks": [pop_track]})
            assert state["webPlayer"] is True
            assert state["playing"] is True
            assert state["nowPlaying"]["id"] == pop_track["id"]

            # 4. Lyrics reading
            lrc = post_ctrl({"op": "library", "action": "lyrics", "id": pop_track["id"]})
            assert "傍晚6点下班" in lrc["lyrics"]

            # 5. True HTTP 206 Partial Content lossless FLAC byte range stream (also works via Cookie!)
            sreq = urllib.request.Request(
                f"{base}/api/stream/{pop_track['id']}",
                headers={"Range": "bytes=0-15", "Cookie": f"lr_web_session={setup_res['key']}"},
            )
            with urllib.request.urlopen(sreq) as sresp:
                assert sresp.status == 206
                assert sresp.headers.get("Content-Type") == "audio/flac"
                assert sresp.headers.get("Content-Range", "").startswith("bytes 0-15/")
                chunk = sresp.read()
                assert len(chunk) == 16
                assert chunk[:4] == b"fLaC"
        finally:
            httpd.shutdown()
            httpd.server_close()
            store.close()


def test_audio_stream_cache_and_steady_48k_tier():
    import subprocess
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer as HTTPServer

    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        # Generate a genuine 1.2s 96kHz/24-bit stereo FLAC via ffmpeg so we can test q=0 SoX resampling too
        hires_flac_path = tmp_path / "upstream_96k.flac"
        subprocess.run(
            [
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=96000:duration=1.2",
                "-ac", "2", "-sample_fmt", "s32", "-bits_per_raw_sample", "24",
                "-c:a", "flac", str(hires_flac_path),
            ],
            check=True,
        )
        raw_bytes = hires_flac_path.read_bytes()
        upstream_gets = {"count": 0}

        class MockDavHandler(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def do_PROPFIND(self):
                xml = f"""<?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:">
                  <D:response>
                    <D:href>/dav/</D:href>
                    <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/dav/01.%20Hebrides%2096k.flac</D:href>
                    <D:propstat><D:prop><D:getcontentlength>{len(raw_bytes)}</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                </D:multistatus>""".encode("utf-8")
                self.send_response(207)
                self.send_header("Content-Type", "application/xml; charset=utf-8")
                self.send_header("Content-Length", str(len(xml)))
                self.end_headers()
                self.wfile.write(xml)

            def do_GET(self):
                upstream_gets["count"] += 1
                self.send_response(200)
                self.send_header("Content-Type", "audio/flac")
                self.send_header("Content-Length", str(len(raw_bytes)))
                self.end_headers()
                self.wfile.write(raw_bytes)

        dav_srv = HTTPServer(("127.0.0.1", 0), MockDavHandler)
        dav_port = dav_srv.server_address[1]
        threading.Thread(target=dav_srv.serve_forever, daemon=True).start()

        store = NetworkLibraryStore(tmp_path / "data")
        store.save_source({
            "id": "src_dav",
            "name": "测试网盘",
            "kind": "webdav",
            "libraryType": "classical",
            "rateLimited": True,
            "config": {"url": f"http://127.0.0.1:{dav_port}/dav", "direct302": False},
        })
        store.scan_all_sync()
        engine = WebPlayerEngine(store)
        httpd = WebPlayerHTTPServer(("127.0.0.1", 0), engine)
        port = httpd.server_address[1]
        threading.Thread(target=httpd.serve_forever, daemon=True).start()

        try:
            base = f"http://127.0.0.1:{port}"
            adm = engine.auth.setup_first_admin("tester", "pass1234")
            ah = {"Authorization": f"Bearer {adm['key']}"}
            cls_req = urllib.request.Request(
                f"{base}/api/control",
                data=json.dumps({"op": "library", "action": "classical"}).encode("utf-8"),
                headers={"Content-Type": "application/json", **ah},
                method="POST",
            )
            cls_res = json.loads(urllib.request.urlopen(cls_req).read().decode("utf-8"))
            tid = cls_res["shuffledTracks"][0]["id"]
            assert upstream_gets["count"] == 0  # Zero-download scan on rateLimited source!

            # 1. Stream q=3 (raw): populates AudioStreamCache and enriches header tags with 1 upstream GET
            r1 = urllib.request.Request(f"{base}/api/stream/{tid}?q=3", headers={"Range": "bytes=0-", **ah})
            with urllib.request.urlopen(r1) as resp1:
                assert resp1.status == 206
                body1 = resp1.read()
                assert body1 == raw_bytes
            assert upstream_gets["count"] == 1

            # 2. Second stream request serves straight from local disk cache (0 additional upstream GETs!)
            r2 = urllib.request.Request(f"{base}/api/stream/{tid}?q=3", headers={"Range": "bytes=0-31", **ah})
            with urllib.request.urlopen(r2) as resp2:
                assert resp2.status == 206
                assert resp2.headers.get("X-Audio-Cache") == "HIT"
                assert resp2.read() == raw_bytes[:32]
            assert upstream_gets["count"] == 1

            # 3. Stream q=0 (steady 48kHz FLAC): resamples cached 96kHz/24-bit -> 48kHz/16-bit FLAC & caches q0!
            with urllib.request.urlopen(urllib.request.Request(f"{base}/api/stream/{tid}?q=0", headers=ah)) as resp_q0:
                assert resp_q0.status == 200
                q0_bytes = resp_q0.read()
                probed_q0 = audio_probe.probe_header_bytes(q0_bytes, "out.flac", len(q0_bytes))
                assert probed_q0["audioFormat"] == "FLAC"
                assert probed_q0["sampleRate"] == 48000
                assert probed_q0["bitDepth"] == 16
            assert upstream_gets["count"] == 1  # Reused cached raw file without touching WebDAV!

            # 4. Subsequent q=0 request hits local disk with HTTP 206 Range support!
            rq0_hit = urllib.request.Request(f"{base}/api/stream/{tid}?q=0", headers={"Range": "bytes=0-15", **ah})
            with urllib.request.urlopen(rq0_hit) as resp_q0_hit:
                assert resp_q0_hit.status == 206
                assert resp_q0_hit.headers.get("X-Audio-Cache") == "HIT-Q0"
                assert resp_q0_hit.read()[:4] == b"fLaC"
        finally:
            httpd.shutdown()
            httpd.server_close()
            dav_srv.shutdown()
            dav_srv.server_close()
            store.close()


def test_streaming_id_spaces_proxy_and_dash_parser():
    from streaming_services import (
        NETEASE_ID_BASE,
        QOBUZ_ID_BASE,
        StreamingHub,
        classify_online_track_id,
        normalize_proxy_url,
        parse_tidal_dash_segments,
    )

    p_json = StreamingHub._parse_qobuz_paste('{"infos":{"id":98765,"token":"tok_abc12345678901234567890","display_name":"HiFi"}}')
    assert p_json["token"] == "tok_abc12345678901234567890" and p_json["user_id"] == "98765"
    p_code = StreamingHub._parse_qobuz_paste("https://play.qobuz.com/discover?code_autorisation=xyz%2B99")
    assert p_code["code"] == "xyz+99"
    p_hdr = StreamingHub._parse_qobuz_paste("X-User-Auth-Token: my_secret_qobuz_token_123456")
    assert p_hdr["token"] == "my_secret_qobuz_token_123456"

    assert classify_online_track_id(-42) == ("local", -42)
    assert classify_online_track_id(251380837) == ("tidal", 251380837)
    assert classify_online_track_id(QOBUZ_ID_BASE + 19512574) == ("qobuz", 19512574)
    assert classify_online_track_id(NETEASE_ID_BASE + 186016) == ("netease", 186016)

    assert normalize_proxy_url("127.0.0.1:7890") == "http://127.0.0.1:7890"
    assert normalize_proxy_url("socks5://192.168.11.1:1080") == "socks5h://192.168.11.1:1080"

    sample_mpd = """<?xml version="1.0" encoding="UTF-8"?>
    <MPD xmlns="urn:mpeg:dash:schema:mpd:2011">
      <Period id="0">
        <AdaptationSet mimeType="audio/mp4">
          <Representation id="1" codecs="mp4a.40.2" bandwidth="320000">
            <SegmentTemplate initialization="https://cdn.example/init_aac.mp4" media="https://cdn.example/seg_aac_$Number$.m4s" startNumber="1">
              <SegmentTimeline><S d="96000" r="1"/></SegmentTimeline>
            </SegmentTemplate>
          </Representation>
          <Representation id="2" codecs="flac" bandwidth="2650000">
            <SegmentTemplate initialization="https://cdn.example/init_hires.mp4" media="https://cdn.example/seg_hires_$Number%03d$.m4s" startNumber="1">
              <SegmentTimeline><S d="192000" r="2"/></SegmentTimeline>
            </SegmentTemplate>
          </Representation>
        </AdaptationSet>
      </Period>
    </MPD>"""
    urls, codec = parse_tidal_dash_segments(sample_mpd)
    assert codec == "flac"
    assert urls == [
        "https://cdn.example/init_hires.mp4",
        "https://cdn.example/seg_hires_001.m4s",
        "https://cdn.example/seg_hires_002.m4s",
        "https://cdn.example/seg_hires_003.m4s",
    ]


def test_multi_target_download_to_webdav_and_local_with_instant_ingest():
    import io
    import subprocess
    import time
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer as HTTPServer
    from mutagen.flac import FLAC
    from PIL import Image
    from streaming_services import NETEASE_ID_BASE, QOBUZ_ID_BASE

    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        flac_src = tmp_path / "master.flac"
        subprocess.run(
            [
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "sine=frequency=528:sample_rate=48000:duration=0.6",
                "-ac", "2", "-sample_fmt", "s16", "-c:a", "flac", str(flac_src),
            ],
            check=True,
        )
        flac_bytes = flac_src.read_bytes()

        img_buf = io.BytesIO()
        Image.new("RGB", (600, 800), (42, 90, 160)).save(img_buf, format="JPEG")
        cover_raw = img_buf.getvalue()

        dav_uploads: dict[str, bytes] = {}
        dav_mkcols: list[str] = []

        class MockUpstreamAndDav(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def do_MKCOL(self):
                dav_mkcols.append(urllib.parse.unquote(self.path))
                self.send_response(201)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def do_PUT(self):
                clen = int(self.headers.get("Content-Length") or 0)
                body = self.rfile.read(clen) if clen > 0 else b""
                dav_uploads[urllib.parse.unquote(self.path)] = body
                self.send_response(201)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def do_GET(self):
                if self.path.startswith("/audio.flac"):
                    self.send_response(200)
                    self.send_header("Content-Type", "audio/flac")
                    self.send_header("Content-Length", str(len(flac_bytes)))
                    self.end_headers()
                    self.wfile.write(flac_bytes)
                    return
                if self.path.startswith("/cover.jpg"):
                    self.send_response(200)
                    self.send_header("Content-Type", "image/jpeg")
                    self.send_header("Content-Length", str(len(cover_raw)))
                    self.end_headers()
                    self.wfile.write(cover_raw)
                    return
                self.send_response(404)
                self.end_headers()

        mock_srv = HTTPServer(("127.0.0.1", 0), MockUpstreamAndDav)
        mport = mock_srv.server_address[1]
        threading.Thread(target=mock_srv.serve_forever, daemon=True).start()

        cls_local_dir = tmp_path / "classical_vault"
        cls_local_dir.mkdir(parents=True, exist_ok=True)

        store = NetworkLibraryStore(tmp_path / "data")
        store.save_source({
            "id": "src_dav_std",
            "name": "网盘标准库",
            "kind": "webdav",
            "libraryType": "standard",
            "config": {"url": f"http://127.0.0.1:{mport}/dav", "subpath": "/music"},
        })
        store.save_source({
            "id": "src_local_cls",
            "name": "本地古典库",
            "kind": "local",
            "libraryType": "classical",
            "config": {"path": str(cls_local_dir)},
        })

        engine = WebPlayerEngine(store)
        nid = NETEASE_ID_BASE + 88801
        qid = QOBUZ_ID_BASE + 77702

        # Stub stream & lyrics resolvers to point at local mock HTTP server
        engine.hub.netease_resolve_stream = lambda tid, level="jymaster": {
            "kind": "direct",
            "url": f"http://127.0.0.1:{mport}/audio.flac",
            "mime": "audio/flac",
            "ext": "flac",
            "bitDepth": 16,
            "sampleRate": 48000,
            "resolution": "网易云 LOSSLESS · FLAC",
            "overseas": False,
        }
        engine.hub.netease_lyrics = lambda tid: {"lyrics": "[00:01.00] 测试同步歌词", "subtitles": "[00:01.00] 测试同步歌词"}
        engine.hub.qobuz_track_info = lambda tid: {
            "id": qid,
            "kind": "qobuz",
            "source": "Qobuz",
            "isLocal": False,
            "title": "Goldberg Variations: Aria",
            "artist": "Glenn Gould",
            "album": "Bach: The Goldberg Variations",
            "albumArtist": "Glenn Gould",
            "cover": f"http://127.0.0.1:{mport}/cover.jpg",
            "duration": 185,
            "trackNumber": 1,
            "discNumber": 1,
            "year": "1981",
            "genre": "Classical",
            "composer": "Johann Sebastian Bach",
            "work": "Goldberg Variations, BWV 988",
            "part": "Aria",
        }
        engine.hub.qobuz_resolve_stream = lambda tid, fmt=27: {
            "kind": "direct",
            "url": f"http://127.0.0.1:{mport}/audio.flac",
            "mime": "audio/flac",
            "ext": "flac",
            "bitDepth": 24,
            "sampleRate": 96000,
            "resolution": "Qobuz FLAC · 24 bit / 96 kHz",
            "overseas": False,
        }
        # Ensure overseas_session has no proxy for localhost mock cover download
        engine.hub.save_proxy_config(False, "")

        httpd = WebPlayerHTTPServer(("127.0.0.1", 0), engine)
        port = httpd.server_address[1]
        threading.Thread(target=httpd.serve_forever, daemon=True).start()

        adm = engine.auth.setup_first_admin("dladmin", "pass1234")
        ah = {"Authorization": f"Bearer {adm['key']}"}

        def post_ctrl(payload: dict) -> dict:
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/control",
                data=json.dumps(payload).encode("utf-8"),
                headers={"Content-Type": "application/json", **ah},
                method="POST",
            )
            with urllib.request.urlopen(req) as r:
                return json.loads(r.read().decode("utf-8"))

        try:
            # 1. Verify QR SVG endpoint & SSRF guard on /api/artwork/ext
            with urllib.request.urlopen(urllib.request.Request(f"http://127.0.0.1:{port}/api/qr?data=https://link.tidal.com/ABC", headers=ah)) as qr_r:
                assert qr_r.status == 200
                assert b"<svg" in qr_r.read()

            try:
                urllib.request.urlopen(urllib.request.Request(f"http://127.0.0.1:{port}/api/artwork/ext?u=http://127.0.0.1:{mport}/cover.jpg", headers=ah))
                assert False, "Expected 403 for non-allowlisted host"
            except urllib.error.HTTPError as e:
                assert e.code == 403

            # 2. Verify live online lossless streaming via /api/stream/<positive_id>
            sreq = urllib.request.Request(f"http://127.0.0.1:{port}/api/stream/{nid}?q=3", headers={"Range": "bytes=0-15", **ah})
            with urllib.request.urlopen(sreq) as sresp:
                assert sresp.status == 206
                assert sresp.read()[:4] == b"fLaC"

            # 3. Enqueue NetEase track -> WebDAV target, AND Qobuz Classical track -> auto-routed Local Classical target!
            r_ne = post_ctrl({
                "op": "download",
                "netease": [{
                    "id": nid,
                    "kind": "netease",
                    "source": "网易云",
                    "title": "晴天",
                    "artist": "周杰伦",
                    "album": "叶惠美",
                    "trackNumber": 3,
                    "cover": f"http://127.0.0.1:{mport}/cover.jpg",
                }],
            })
            assert r_ne["queued"] == 1

            r_qb = post_ctrl({"op": "download", "source": "qobuz", "ids": [qid]})
            assert r_qb["queued"] == 1

            # Wait for both jobs to complete
            deadline = time.time() + 15.0
            while time.time() < deadline:
                dl_list = post_ctrl({"op": "downloads", "action": "list"})
                states = {j["track"]: j["state"] for j in dl_list["jobs"]}
                if states.get(nid) == "complete" and states.get(qid) == "complete":
                    break
                time.sleep(0.2)
            assert states.get(nid) == "complete", f"NetEase job did not complete: {dl_list['jobs']}"
            assert states.get(qid) == "complete", f"Qobuz job did not complete: {dl_list['jobs']}"

            # 4. Verify WebDAV received the tagged FLAC + 1000x1000 cover.jpg + .lrc!
            assert any(p.endswith("03. 晴天.flac") for p in dav_uploads), f"Uploads: {list(dav_uploads.keys())}"
            assert any(p.endswith("cover.jpg") for p in dav_uploads)
            assert any(p.endswith("03. 晴天.lrc") for p in dav_uploads)

            # 5. Verify Classical track was auto-routed to Local Classical Vault with 1000x1000 embedded Picture + Vorbis tags!
            saved_cls_flacs = list(cls_local_dir.rglob("*.flac"))
            assert len(saved_cls_flacs) == 1
            fl = FLAC(str(saved_cls_flacs[0]))
            assert fl["COMPOSER"] == ["Johann Sebastian Bach"]
            assert fl["WORK"] == ["Goldberg Variations, BWV 988"]
            assert len(fl.pictures) == 1
            assert (fl.pictures[0].width, fl.pictures[0].height) == (1000, 1000)

            # 6. Verify BOTH tracks are IMMEDIATELY indexed in Web Library & Classical Hall without rescanning!
            std_lib = post_ctrl({"op": "library", "action": "local"})
            assert std_lib["total"] == 1
            assert std_lib["tracks"][0]["title"] == "晴天"

            cls_lib = post_ctrl({"op": "library", "action": "classical"})
            assert cls_lib["stats"]["tracks"] == 1
            assert any("Bach" in c["name"] for c in cls_lib["composers"])
        finally:
            httpd.shutdown()
            httpd.server_close()
            mock_srv.shutdown()
            mock_srv.server_close()
            store.close()


def test_mcp_streamable_http_protocol_and_tools():
    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        local_music = tmp_path / "local_music"
        local_music.mkdir()
        store = NetworkLibraryStore(tmp_path / "data")
        store.save_source({
            "id": "src_local_1",
            "name": "测试本地源",
            "kind": "local",
            "libraryType": "standard",
            "config": {"path": str(local_music)},
        })
        engine = WebPlayerEngine(store)
        httpd = WebPlayerHTTPServer(("127.0.0.1", 0), engine)
        port = httpd.server_address[1]
        threading.Thread(target=httpd.serve_forever, daemon=True).start()

        try:
            mcp_url = f"http://127.0.0.1:{port}/mcp"
            # 1. Missing token -> 401
            try:
                urllib.request.urlopen(
                    urllib.request.Request(
                        mcp_url,
                        data=json.dumps({"jsonrpc": "2.0", "id": 1, "method": "ping"}).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                )
                assert False, "Expected 401 without token"
            except urllib.error.HTTPError as e:
                assert e.code == 401

            def mcp_post(payload, use_query_token=False):
                u = f"{mcp_url}?token={engine.mcp_token}" if use_query_token else mcp_url
                hdrs = {"Content-Type": "application/json"}
                if not use_query_token:
                    hdrs["Authorization"] = f"Bearer {engine.mcp_token}"
                req = urllib.request.Request(u, data=json.dumps(payload).encode("utf-8"), headers=hdrs, method="POST")
                with urllib.request.urlopen(req) as r:
                    raw = r.read()
                    return r.status, (json.loads(raw.decode("utf-8")) if raw else None)

            # 2. initialize
            st, init_res = mcp_post({
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "pytest", "version": "1.0"}},
            })
            assert st == 200
            assert init_res["result"]["protocolVersion"] == "2025-06-18"
            assert init_res["result"]["serverInfo"]["name"] == "listening-room-web"

            # 3. notifications/initialized -> 202 Accepted empty body
            st_notif, body_notif = mcp_post({"jsonrpc": "2.0", "method": "notifications/initialized"})
            assert st_notif == 202 and body_notif is None

            # 4. tools/list (using ?token=... query auth)
            st_tl, tl_res = mcp_post({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}, use_query_token=True)
            assert st_tl == 200
            tool_names = {t["name"] for t in tl_res["result"]["tools"]}
            assert {"player_status", "music_search", "music_download", "download_tasks", "storage_sources", "streaming_manage"} <= tool_names

            # 5. tools/call -> storage_sources & download_tasks & streaming_manage
            _, call_src = mcp_post({
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {"name": "storage_sources", "arguments": {"action": "list"}},
            })
            assert call_src["result"]["isError"] is False
            assert call_src["result"]["structuredContent"]["sources"][0]["id"] == "src_local_1"

            _, call_dl = mcp_post({
                "jsonrpc": "2.0",
                "id": 4,
                "method": "tools/call",
                "params": {"name": "download_tasks", "arguments": {"action": "set_target", "target_source_id": "src_local_1", "auto_route_classical": False}},
            })
            assert call_dl["result"]["structuredContent"]["settings"]["targetSourceId"] == "src_local_1"
            assert call_dl["result"]["structuredContent"]["settings"]["autoRouteClassical"] is False
            assert "central_relay_manage" in tool_names
        finally:
            httpd.shutdown()
            httpd.server_close()
            store.close()


def test_central_relay_bridge_and_file_directory_previews():
    import gzip
    import subprocess
    import time
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer as HTTPServer

    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        music_dir = tmp_path / "album"
        music_dir.mkdir(parents=True, exist_ok=True)
        flac_file = music_dir / "01. Nocturne.flac"
        lrc_file = music_dir / "01. Nocturne.lrc"
        cover_file = music_dir / "cover.jpg"

        subprocess.run(
            [
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=0.4",
                "-c:a", "flac", str(flac_file),
            ],
            check=True,
        )
        lrc_file.write_text("[00:00.50] Chopin Nocturne Test\n", encoding="utf-8")
        from PIL import Image
        import io
        ib = io.BytesIO()
        Image.new("RGB", (300, 300), (80, 120, 200)).save(ib, format="JPEG")
        cover_file.write_bytes(ib.getvalue())

        store = NetworkLibraryStore(tmp_path / "data")
        store.save_source({
            "id": "src_cls_test",
            "name": "测试古典盘",
            "kind": "local",
            "libraryType": "classical",
            "config": {"path": str(music_dir)},
        })
        store.scan_source_sync("src_cls_test")
        engine = WebPlayerEngine(store)

        # 1. Verify file-directory cover & lyrics preview by track_id
        listing = engine.handle_control({"op": "file-directory", "root": "src_cls_test", "path": ""})
        audio_items = [f for f in listing["files"] if not f.get("attachment")]
        assert len(audio_items) == 1
        tid = audio_items[0]["id"]
        cov_prev = engine.handle_control({"op": "file-directory", "root": "src_cls_test", "path": "", "preview": "cover", "id": tid})
        assert isinstance(cov_prev.get("image"), str) and len(cov_prev["image"]) > 100
        lrc_prev = engine.handle_control({"op": "file-directory", "root": "src_cls_test", "path": "", "preview": "lyrics", "id": tid})
        assert "Chopin Nocturne Test" in lrc_prev.get("text", "")

        # 2. Mock music.5ifly.art Central Relay server
        events: dict[str, object] = {"polls": 0, "synced_tracks": None, "receipt": None, "logged_out": False}
        cmd_sent = False

        class MockCentralRelay(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def _read_json(self):
                clen = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(clen) if clen > 0 else b"{}"
                if self.headers.get("Content-Encoding") == "gzip":
                    raw = gzip.decompress(raw)
                return json.loads(raw.decode("utf-8"))

            def _send_json(self, obj, code=200):
                body = json.dumps(obj).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_POST(self):
                nonlocal cmd_sent
                data = self._read_json()
                if self.path == "/account/login":
                    assert data["platform"] == "desktop"
                    assert data["username"] == "wcs"
                    self._send_json({"id": "acct_web_01", "key": "sess_secret_key_123456", "username": "wcs"})
                    return
                if self.path == "/device/poll":
                    assert self.headers.get("Authorization") == "Bearer sess_secret_key_123456"
                    assert self.headers.get("X-Device-ID") == "acct_web_01"
                    events["polls"] = int(events["polls"]) + 1  # type: ignore[arg-type]
                    reply: dict[str, object] = {"ok": True, "wait": False}
                    if events["synced_tracks"] is None:
                        reply["library_sync_needed"] = True
                    elif not cmd_sent:
                        cmd_sent = True
                        reply["id"] = "cmd_test_vol"
                        reply["command"] = {"op": "volume", "value": 66}
                    self._send_json(reply)
                    return
                if self.path == "/device/library-sync":
                    events["synced_tracks"] = data.get("tracks")
                    self._send_json({"ok": True})
                    return
                if self.path == "/device/receipt":
                    events["receipt"] = data
                    self._send_json({"ok": True})
                    return
                if self.path == "/account/logout":
                    events["logged_out"] = True
                    self._send_json({"ok": True})
                    return
                self._send_json({"error": "not found"}, 404)

        relay_srv = HTTPServer(("127.0.0.1", 0), MockCentralRelay)
        rport = relay_srv.server_address[1]
        threading.Thread(target=relay_srv.serve_forever, daemon=True).start()

        try:
            st = engine.handle_control({
                "op": "central-relay",
                "action": "login",
                "origin": f"http://127.0.0.1:{rport}",
                "deviceName": "测试无损服务器",
                "username": "wcs",
                "password": "secret",
            })
            assert st["enabled"] is True
            assert st["deviceId"] == "acct_web_01"

            deadline = time.time() + 8.0
            while time.time() < deadline:
                if events["synced_tracks"] is not None and events["receipt"] is not None:
                    break
                time.sleep(0.15)

            assert isinstance(events["synced_tracks"], list) and len(events["synced_tracks"]) == 1
            assert events["receipt"] is not None
            assert events["receipt"]["id"] == "cmd_test_vol"  # type: ignore[index]
            assert events["receipt"]["payload"]["volume"] == 66  # type: ignore[index]
            assert events["receipt"]["payload"]["webPlayer"] is False  # type: ignore[index]
            assert engine.volume == 66

            dis = engine.handle_control({"op": "central-relay", "action": "disconnect"})
            assert dis["enabled"] is False
            assert events["logged_out"] is True
        finally:
            if engine.central:
                engine.central.stop_worker()
            relay_srv.shutdown()
            relay_srv.server_close()
            store.close()


def test_qobuz_multi_account_pool_round_robin_and_failover():
    import time
    from streaming_services import QOBUZ_ID_BASE

    class FakeResp:
        def __init__(self, status_code: int, payload: dict, headers: dict | None = None):
            self.status_code = status_code
            self._payload = payload
            self.headers = headers or {}
            self.content = json.dumps(payload).encode("utf-8")

        def json(self):
            return self._payload

        def close(self):
            pass

    with tempfile.TemporaryDirectory() as tmp:
        store = NetworkLibraryStore(Path(tmp) / "data")
        engine = WebPlayerEngine(store)
        hub = engine.hub
        hub._save_qobuz_session({
            "app_id": "798273057",
            "secrets": ["abb21364945c0583309667d13ca3d93a"],
            "secret": "abb21364945c0583309667d13ca3d93a",
            "scraped_at": int(time.time()),
        })

        seen_tokens: list[str] = []
        block_tok1 = False

        def fake_req(method, url, params=None, data=None, headers=None, timeout=None):
            tok = (headers or {}).get("X-User-Auth-Token") or ""
            if "user/get" in url or "user/login" in url:
                uid = "101" if "tok_acct_one" in tok else ("102" if "tok_acct_two" in tok else "103")
                return FakeResp(200, {
                    "id": uid,
                    "email": f"u{uid}@example.com",
                    "country_code": "FR",
                    "credential": {"label": "Qobuz Studio"},
                    "user": {
                        "id": uid,
                        "email": f"u{uid}@example.com",
                        "country_code": "FR",
                        "credential": {"label": "Qobuz Studio"},
                    },
                    "user_auth_token": tok,
                })
            if "track/getFileUrl" in url:
                seen_tokens.append(tok)
                if block_tok1 and tok == "tok_acct_one_valid_12345":
                    return FakeResp(403, {"status": "error", "code": 403, "message": "Account is blocked", "error_code": "USER_BLOCKED"})
                if tok == "tok_acct_three_429_12345":
                    return FakeResp(429, {"message": "Too many requests"}, headers={"Retry-After": "90"})
                return FakeResp(200, {
                    "url": "https://streaming-qobuz-std.akamaized.net/file.flac",
                    "mime_type": "audio/flac",
                    "bit_depth": 24,
                    "sampling_rate": 96.0,
                })
            return FakeResp(200, {})

        hub.overseas_session.get = lambda url, **kw: fake_req("GET", url, **kw)  # type: ignore[assignment]
        hub.overseas_session.post = lambda url, **kw: fake_req("POST", url, **kw)  # type: ignore[assignment]

        try:
            # 1. Batch import 3 Qobuz accounts at once (one per line)
            batch_paste = "\n".join([
                '{"id":101,"email":"u101@example.com","token":"tok_acct_one_valid_12345"}',
                '{"id":102,"email":"u102@example.com","token":"tok_acct_two_valid_67890"}',
                '{"id":103,"email":"u103@example.com","token":"tok_acct_three_429_12345"}',
            ])
            res = engine.handle_control({"op": "streaming-auth", "action": "qobuz-login", "token": batch_paste})
            assert res["addedCount"] == 3
            assert res["status"]["qobuz"]["activeCount"] == 3
            assert res["status"]["qobuz"]["totalCount"] == 3

            # 2. Verify round-robin rotation + automatic 429 cooldown failover (acct 3 -> cooldown -> falls over cleanly)
            s1 = hub.qobuz_resolve_stream(QOBUZ_ID_BASE + 11111)
            s2 = hub.qobuz_resolve_stream(QOBUZ_ID_BASE + 22222)
            s3 = hub.qobuz_resolve_stream(QOBUZ_ID_BASE + 33333)
            assert s1["bitDepth"] == 24 and s2["bitDepth"] == 24 and s3["bitDepth"] == 24
            assert seen_tokens[:2] == ["tok_acct_one_valid_12345", "tok_acct_two_valid_67890"]
            # 3rd call tried acct_three (got 429 -> cooldown) and seamlessly fell over to acct_one!
            assert seen_tokens[2:4] == ["tok_acct_three_429_12345", "tok_acct_one_valid_12345"]
            assert hub.active_qobuz_count() == 2

            # 3. Simulate USER_BLOCKED on acct_one -> automatically quarantined & seamlessly served by acct_two!
            block_tok1 = True
            seen_tokens.clear()
            # Next RR index is acct_two, then acct_one (blocked -> failover to acct_two!)
            hub.qobuz_resolve_stream(QOBUZ_ID_BASE + 44444)
            hub.qobuz_resolve_stream(QOBUZ_ID_BASE + 55555)
            assert "tok_acct_one_valid_12345" in seen_tokens
            assert seen_tokens[-1] == "tok_acct_two_valid_67890"
            st_after = hub.status_summary()["qobuz"]
            assert st_after["activeCount"] == 1
            statuses = {a["name"]: a["status"] for a in st_after["accounts"]}
            assert statuses["u101@example.com"] == "blocked"
            assert statuses["u102@example.com"] == "active"
            assert statuses["u103@example.com"] == "cooldown"

            # 4. Purge dead/blocked accounts (__dead__) keeps active + cooldown accounts
            purged = engine.handle_control({"op": "streaming-auth", "action": "qobuz-remove", "accountId": "__dead__"})
            assert purged["status"]["qobuz"]["totalCount"] == 2
        finally:
            if engine.central:
                engine.central.stop_worker()
            store.close()


def test_standalone_auth_isolated_sessions_and_openlist_302_redirect():
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer as HTTPServer

    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        flac_a = _make_fake_flac(comments={"TITLE": "Track Alpha (115 CDN)", "ARTIST": "Artist A", "ALBUM": "Album A"})
        flac_b = _make_fake_flac(comments={"TITLE": "Track Beta (Baidu PCS)", "ARTIST": "Artist B", "ALBUM": "Album B"})
        dav_stats = {"full_audio_reads": 0, "range_probes": 0}

        class MockOpenListDav(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def do_PROPFIND(self):
                xml = f"""<?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:">
                  <D:response>
                    <D:href>/dav/</D:href>
                    <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/dav/alpha_115.flac</D:href>
                    <D:propstat><D:prop><D:getcontentlength>{len(flac_a)}</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/dav/beta_baidu.flac</D:href>
                    <D:propstat><D:prop><D:getcontentlength>{len(flac_b)}</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                </D:multistatus>""".encode("utf-8")
                self.send_response(207)
                self.send_header("Content-Type", "application/xml; charset=utf-8")
                self.send_header("Content-Length", str(len(xml)))
                self.end_headers()
                self.wfile.write(xml)

            def do_GET(self):
                rng = self.headers.get("Range") or ""
                if "alpha_115.flac" in self.path:
                    # Simulate OpenList 302 redirect to 115 Cloud AliyunOSS CDN!
                    if rng == "bytes=0-1":
                        dav_stats["range_probes"] += 1
                        self.send_response(302)
                        self.send_header("Location", "https://cdnfhnfile.115cdn.net/69c0/alpha_115.flac?oss_key=xyz")
                        self.send_header("Content-Length", "0")
                        self.end_headers()
                        return
                    if rng == "bytes=0-65535":
                        self.send_response(206)
                        self.send_header("Content-Type", "audio/flac")
                        self.send_header("Content-Length", str(len(flac_a)))
                        self.end_headers()
                        self.wfile.write(flac_a)
                        return
                    dav_stats["full_audio_reads"] += 1
                    self.send_response(200)
                    self.send_header("Content-Type", "audio/flac")
                    self.send_header("Content-Length", str(len(flac_a)))
                    self.end_headers()
                    self.wfile.write(flac_a)
                    return

                # Simulate Baidu PCS 302 redirect (*.baidupcs.com blocks browser UA -> must auto-fallback to server proxy!)
                if rng == "bytes=0-1":
                    self.send_response(302)
                    self.send_header("Location", "https://bjbgp01.baidupcs.com/file/beta_baidu.flac?sign=123")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                dav_stats["full_audio_reads"] += 1
                self.send_response(200)
                self.send_header("Content-Type", "audio/flac")
                self.send_header("Content-Length", str(len(flac_b)))
                self.end_headers()
                self.wfile.write(flac_b)

        dav_srv = HTTPServer(("127.0.0.1", 0), MockOpenListDav)
        dav_port = dav_srv.server_address[1]
        threading.Thread(target=dav_srv.serve_forever, daemon=True).start()

        store = NetworkLibraryStore(tmp_path / "data")
        store.save_source({
            "id": "src_openlist",
            "name": "OpenList 网盘挂载",
            "kind": "webdav",
            "libraryType": "standard",
            "rateLimited": True,
            "config": {"url": f"http://127.0.0.1:{dav_port}/dav", "direct302": True},
        })
        store.scan_all_sync()
        engine = WebPlayerEngine(store)
        httpd = WebPlayerHTTPServer(("127.0.0.1", 0), engine)
        port = httpd.server_address[1]
        threading.Thread(target=httpd.serve_forever, daemon=True).start()

        try:
            base = f"http://127.0.0.1:{port}"

            # 1. Bootstrap reports needsSetup=True; /api/pair & /api/state reject unauthenticated callers with 401
            boot0 = json.loads(urllib.request.urlopen(f"{base}/account/bootstrap").read().decode("utf-8"))
            assert boot0["needsSetup"] is True and boot0["authenticated"] is False

            for blocked_url, method in ((f"{base}/api/state", "GET"), (f"{base}/api/pair", "POST")):
                try:
                    req_b = urllib.request.Request(blocked_url, data=b"{}" if method == "POST" else None, method=method)
                    urllib.request.urlopen(req_b)
                    assert False, f"Expected 401 on {blocked_url}"
                except urllib.error.HTTPError as e:
                    assert e.code == 401

            # 2. First-time setup creates admin; second /account/setup attempt is rejected with 401!
            r_setup = urllib.request.Request(
                f"{base}/account/setup",
                data=json.dumps({"username": "wcs", "password": "pw_wcs_123"}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(r_setup) as resp_s:
                set_cookie = resp_s.headers.get("Set-Cookie") or ""
                assert "lr_web_session=" in set_cookie
                s_wcs = json.loads(resp_s.read().decode("utf-8"))
            try:
                urllib.request.urlopen(
                    urllib.request.Request(
                        f"{base}/account/setup",
                        data=json.dumps({"username": "hacker", "password": "pw1234"}).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                )
                assert False, "Second /account/setup must fail"
            except urllib.error.HTTPError as e:
                assert e.code == 401

            # Create a second independent user "alice" and log her in
            def call_api(token: str, cid: str, payload: dict) -> dict:
                req = urllib.request.Request(
                    f"{base}/api/control",
                    data=json.dumps(payload).encode("utf-8"),
                    headers={
                        "Content-Type": "application/json",
                        "Authorization": f"Bearer {token}",
                        "X-Client-ID": cid,
                    },
                    method="POST",
                )
                return json.loads(urllib.request.urlopen(req).read().decode("utf-8"))

            u_res = call_api(s_wcs["key"], "cli_tab_1", {"op": "web-users", "action": "create", "username": "alice", "password": "pw_alice"})
            assert set(u_res["users"]) == {"wcs", "alice"}

            s_alice = json.loads(
                urllib.request.urlopen(
                    urllib.request.Request(
                        f"{base}/account/login",
                        data=json.dumps({"username": "alice", "password": "pw_alice"}).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                ).read().decode("utf-8")
            )

            # 3. Verify independent playback sessions across BOTH different tabs of same user AND different users!
            tracks = call_api(s_wcs["key"], "cli_tab_1", {"op": "library", "action": "local"})["tracks"]
            tr_115 = next(t for t in tracks if "alpha_115" in t["title"])
            tr_baidu = next(t for t in tracks if "beta_baidu" in t["title"])

            # Browser Tab 1 (wcs, cli_tab_1) plays Track Alpha at volume 42
            st_tab1 = call_api(s_wcs["key"], "cli_tab_1", {"op": "library", "action": "play-list", "tracks": [tr_115]})
            call_api(s_wcs["key"], "cli_tab_1", {"op": "volume", "value": 42})
            assert st_tab1["nowPlaying"]["id"] == tr_115["id"]

            # Browser Tab 2 (wcs, cli_tab_2) starts COMPLETELY IDLE (empty queue, not playing Tab 1's track!)
            st_tab2_init = json.loads(
                urllib.request.urlopen(
                    urllib.request.Request(
                        f"{base}/api/state?slim=1",
                        headers={"Authorization": f"Bearer {s_wcs['key']}", "X-Client-ID": "cli_tab_2"},
                    )
                ).read().decode("utf-8")
            )
            assert st_tab2_init["playing"] is False
            assert st_tab2_init["queueTotal"] == 0
            assert st_tab2_init["nowPlaying"] is None

            # Browser 3 (alice, cli_alice) plays Track Beta at volume 91 without touching wcs's Tab 1!
            call_api(s_alice["key"], "cli_alice", {"op": "library", "action": "play-list", "tracks": [tr_baidu]})
            call_api(s_alice["key"], "cli_alice", {"op": "volume", "value": 91})

            st_tab1_check = json.loads(
                urllib.request.urlopen(
                    urllib.request.Request(
                        f"{base}/api/state?slim=1",
                        headers={"Authorization": f"Bearer {s_wcs['key']}", "X-Client-ID": "cli_tab_1"},
                    )
                ).read().decode("utf-8")
            )
            st_alice_check = json.loads(
                urllib.request.urlopen(
                    urllib.request.Request(
                        f"{base}/api/state?slim=1",
                        headers={"Authorization": f"Bearer {s_alice['key']}", "X-Client-ID": "cli_alice"},
                    )
                ).read().decode("utf-8")
            )
            assert st_tab1_check["nowPlaying"]["id"] == tr_115["id"] and st_tab1_check["volume"] == 42
            assert st_alice_check["nowPlaying"]["id"] == tr_baidu["id"] and st_alice_check["volume"] == 91

            # 4. Verify OpenList 302 Direct Cloud-CDN Redirect (0 full-file audio bytes pulled by server!)
            class NoRedirect(urllib.request.HTTPRedirectHandler):
                def redirect_request(self, req, fp, code, msg, headers, newurl):
                    return None

            opener = urllib.request.build_opener(NoRedirect)
            dav_stats["full_audio_reads"] = 0
            try:
                opener.open(
                    urllib.request.Request(
                        f"{base}/api/stream/{tr_115['id']}?q=3&cid=cli_tab_1",
                        headers={"Cookie": f"lr_web_session={s_wcs['key']}", "User-Agent": "Mozilla/5.0 Chrome/131.0"},
                    )
                )
                assert False, "Expected 302 Found redirect to 115 CDN"
            except urllib.error.HTTPError as redir:
                assert redir.code == 302
                assert redir.headers.get("Location") == "https://cdnfhnfile.115cdn.net/69c0/alpha_115.flac?oss_key=xyz"
                assert redir.headers.get("X-Stream-Mode") == "direct-302"
                assert redir.headers.get("Referrer-Policy") == "no-referrer"
            assert dav_stats["full_audio_reads"] == 0  # Zero audio traffic through our streaming server!

            # 5. Verify Baidu PCS (*.baidupcs.com) automatically falls back to 206 server proxy instead of broken 302!
            b_resp = opener.open(
                urllib.request.Request(
                    f"{base}/api/stream/{tr_baidu['id']}?q=3&cid=cli_alice",
                    headers={"Cookie": f"lr_web_session={s_alice['key']}", "Range": "bytes=0-15"},
                )
            )
            assert b_resp.status == 206
            assert b_resp.read()[:4] == b"fLaC"

            # 6. Verify ?proxy=1 fallback forces server proxy even on 115 track
            p_resp = opener.open(
                urllib.request.Request(
                    f"{base}/api/stream/{tr_115['id']}?q=3&proxy=1",
                    headers={"Cookie": f"lr_web_session={s_wcs['key']}", "Range": "bytes=0-15"},
                )
            )
            assert p_resp.status == 206
            assert p_resp.read()[:4] == b"fLaC"
        finally:
            if engine.central:
                engine.central.stop_worker()
            httpd.shutdown()
            httpd.server_close()
            dav_srv.shutdown()
            dav_srv.server_close()
            store.close()


def test_admin_console_rbac_and_overview():
    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        music_dir = tmp_path / "music"
        music_dir.mkdir()
        (music_dir / "01_test.flac").write_bytes(
            _make_fake_flac(comments={"TITLE": "Nocturne", "ARTIST": "Chopin", "ALBUM": "Nocturnes"})
        )

        store = NetworkLibraryStore(tmp_path / "data")
        store.save_source({
            "id": "src_local",
            "name": "测试本地曲库",
            "kind": "local",
            "libraryType": "standard",
            "config": {"path": str(music_dir)},
        })
        store.scan_all_sync()
        engine = WebPlayerEngine(store)
        httpd = WebPlayerHTTPServer(("127.0.0.1", 0), engine)
        port = httpd.server_address[1]
        threading.Thread(target=httpd.serve_forever, daemon=True).start()

        try:
            base = f"http://127.0.0.1:{port}"

            # 1. Admin Vue 3 SPA dist assets are served cleanly
            admin_html = urllib.request.urlopen(f"{base}/admin").read().decode("utf-8")
            assert '<div id="app"></div>' in admin_html
            import re as _re
            m_js = _re.search(r'src="(/admin/assets/[^"]+\.js)"', admin_html)
            m_css = _re.search(r'href="(/admin/assets/[^"]+\.css)"', admin_html)
            assert m_js is not None and m_css is not None
            assert urllib.request.urlopen(f"{base}{m_js.group(1)}").status == 200
            assert urllib.request.urlopen(f"{base}{m_css.group(1)}").status == 200

            # 2. First user becomes admin; second user defaults to non-admin 'user'
            def post_json(path: str, payload: dict, token: str = "") -> dict:
                hdrs = {"Content-Type": "application/json"}
                if token:
                    hdrs["Authorization"] = f"Bearer {token}"
                req = urllib.request.Request(
                    f"{base}{path}",
                    data=json.dumps(payload).encode("utf-8"),
                    headers=hdrs,
                    method="POST",
                )
                return json.loads(urllib.request.urlopen(req).read().decode("utf-8"))

            def get_json(path: str, token: str = "") -> dict:
                hdrs = {}
                if token:
                    hdrs["Authorization"] = f"Bearer {token}"
                req = urllib.request.Request(f"{base}{path}", headers=hdrs, method="GET")
                return json.loads(urllib.request.urlopen(req).read().decode("utf-8"))

            admin_login = post_json("/account/setup", {"username": "admin1", "password": "pw_admin_1"})
            assert admin_login["role"] == "admin" and admin_login["isAdmin"] is True

            boot_admin = get_json("/account/bootstrap", token=admin_login["key"])
            assert boot_admin["authenticated"] is True and boot_admin["isAdmin"] is True

            post_json(
                "/api/control",
                {"op": "web-users", "action": "create", "username": "listener1", "password": "pw_user_1"},
                token=admin_login["key"],
            )
            user_login = post_json("/account/login", {"username": "listener1", "password": "pw_user_1"})
            assert user_login["role"] == "user" and user_login["isAdmin"] is False

            # 3. Non-admin listener is blocked (403) from /admin/api/* and admin control ops
            for forbidden_call in (
                lambda: get_json("/admin/api/overview", token=user_login["key"]),
                lambda: post_json("/admin/api/action", {"action": "cache-clear"}, token=user_login["key"]),
                lambda: post_json("/api/control", {"op": "sources", "action": "list"}, token=user_login["key"]),
                lambda: post_json("/api/control", {"op": "web-users", "action": "list"}, token=user_login["key"]),
                lambda: post_json("/api/control", {"op": "downloads", "action": "list"}, token=user_login["key"]),
                lambda: post_json("/api/control", {"op": "mcp-config"}, token=user_login["key"]),
                lambda: post_json("/api/control", {"op": "ai-config", "save": {"model": "x"}}, token=user_login["key"]),
                lambda: post_json("/api/control", {"op": "streaming-auth", "action": "save-proxy", "enabled": False, "url": ""}, token=user_login["key"]),
            ):
                try:
                    forbidden_call()
                    assert False, "Expected HTTP 403 for non-admin user"
                except urllib.error.HTTPError as e:
                    assert e.code == 403

            # 4. Non-admin listener CAN still browse library and control their own playback
            lib = post_json("/api/control", {"op": "library", "action": "local"}, token=user_login["key"])
            assert len(lib["tracks"]) == 1
            st_u = post_json(
                "/api/control",
                {"op": "library", "action": "play-list", "tracks": lib["tracks"]},
                token=user_login["key"],
            )
            assert st_u["isAdmin"] is False and st_u["nowPlaying"]["title"] == "Nocturne"

            # 5. Admin can load /admin/api/overview, promote/demote roles, revoke session, and clear cache
            ov = get_json("/admin/api/overview", token=admin_login["key"])
            assert ov["library"]["tracks"] == 1
            assert len(ov["sources"]) == 1
            assert len(ov["users"]) == 2
            assert len(ov["activePlayers"]) >= 1
            assert ov["mcp"]["toolsCount"] > 0

            # Promote listener1 to admin and demote back to user
            r_prom = post_json(
                "/admin/api/action",
                {"action": "user-role", "username": "listener1", "role": "admin"},
                token=admin_login["key"],
            )
            assert r_prom["role"] == "admin"
            ov2 = get_json("/admin/api/overview", token=user_login["key"])
            assert ov2["currentUser"] == "listener1"

            r_dem = post_json(
                "/admin/api/action",
                {"action": "user-role", "username": "listener1", "role": "user"},
                token=admin_login["key"],
            )
            assert r_dem["role"] == "user"

            # Cache clear action works
            (engine.audio_cache.cache_dir / "raw_dummy.flac").write_bytes(b"0123456789")
            r_clr = post_json("/admin/api/action", {"action": "cache-clear", "target": "audio"}, token=admin_login["key"])
            assert r_clr["removed"] >= 1 and r_clr["freedBytes"] >= 10

            # 6. Library governance APIs (stats, search, edit metadata) + logs + disable user
            lstats = post_json("/admin/api/action", {"action": "library-stats"}, token=admin_login["key"])
            assert lstats["totalTracks"] == 1 and lstats["missingLyrics"] == 1
            ltrks = post_json("/admin/api/action", {"action": "library-tracks", "query": "Nocturne"}, token=admin_login["key"])
            assert ltrks["total"] == 1
            tid = ltrks["tracks"][0]["id"]
            post_json(
                "/admin/api/action",
                {"action": "library-edit-track", "id": tid, "genre": "Classical", "composer": "Frédéric Chopin"},
                token=admin_login["key"],
            )
            ltrks2 = post_json("/admin/api/action", {"action": "library-tracks", "query": "Chopin"}, token=admin_login["key"])
            assert ltrks2["tracks"][0]["genre"] == "Classical" and ltrks2["tracks"][0]["composer"] == "Frédéric Chopin"

            # 6.5 Fine-grained per-user permissions (allowDownload, allowTidal, allowQobuz, allowNetease)
            for blocked_src_act in ("tidal-search", "qobuz-search", "netease-search"):
                try:
                    post_json("/api/control", {"op": "library", "action": blocked_src_act, "query": "test"}, token=user_login["key"])
                    assert False, f"Expected 403 for {blocked_src_act}"
                except urllib.error.HTTPError as e:
                    assert e.code == 403

            # Grant listener1 download + netease only
            r_perm = post_json(
                "/admin/api/action",
                {"action": "user-permissions", "username": "listener1", "permissions": {"allowDownload": True, "allowNetease": True}},
                token=admin_login["key"],
            )
            assert r_perm["permissions"] == {
                "allowDownload": True,
                "allowTidal": False,
                "allowQobuz": False,
                "allowNetease": True,
            }
            boot_u = get_json("/account/bootstrap", token=user_login["key"])
            assert boot_u["permissions"]["allowDownload"] is True and boot_u["permissions"]["allowNetease"] is True
            assert boot_u["permissions"]["allowTidal"] is False and boot_u["permissions"]["allowQobuz"] is False

            # listener1 can now list downloads, but STILL cannot modify server download settings/parallel
            dl_u = post_json("/api/control", {"op": "downloads", "action": "list"}, token=user_login["key"])
            assert "jobs" in dl_u
            for still_admin_only in (
                lambda: post_json("/api/control", {"op": "downloads", "action": "settings", "save": {}}, token=user_login["key"]),
                lambda: post_json("/api/control", {"op": "downloads", "action": "parallel", "count": 4}, token=user_login["key"]),
                lambda: post_json("/api/control", {"op": "library", "action": "tidal-search", "query": "bach"}, token=user_login["key"]),
                lambda: post_json("/api/control", {"op": "library", "action": "qobuz-search", "query": "bach"}, token=user_login["key"]),
            ):
                try:
                    still_admin_only()
                    assert False, "Expected HTTP 403"
                except urllib.error.HTTPError as e:
                    assert e.code == 403

            # Disable listener1 -> immediately invalidates session and blocks re-login
            r_dis = post_json(
                "/admin/api/action",
                {"action": "user-disable", "username": "listener1", "disabled": True},
                token=admin_login["key"],
            )
            assert r_dis["disabled"] is True
            try:
                post_json("/account/login", {"username": "listener1", "password": "pw_user_1"})
                assert False, "Disabled user login must fail"
            except urllib.error.HTTPError as e:
                assert e.code == 401

            # Operational logs return recorded events
            logs = post_json("/admin/api/action", {"action": "logs", "limit": 50}, token=admin_login["key"])
            assert len(logs["events"]) >= 3
        finally:
            if engine.central:
                engine.central.stop_worker()
            httpd.shutdown()
            httpd.server_close()
            store.close()


def test_same_album_different_artists_grouped_together():
    from library_mirror import LibraryMirror

    mirror = LibraryMirror(":memory:")
    try:
        mirror.sync(
            "dev1",
            "rev-album-merge",
            [
                {"id": -1, "title": "Track 1", "artist": "Queen", "albumArtist": "Queen", "album": "Bohemian Rhapsody", "trackNumber": 1, "discNumber": 1},
                {"id": -2, "title": "Track 2", "artist": "Queen", "albumArtist": "Queen", "album": "Bohemian Rhapsody", "trackNumber": 2, "discNumber": 1},
                {"id": -3, "title": "Doing All Right", "artist": "Smile", "albumArtist": "Smile", "album": "Bohemian Rhapsody", "trackNumber": 3, "discNumber": 1},
                {"id": -4, "title": "Song A", "artist": "Alison Krauss", "albumArtist": "Alison Krauss", "album": "Songs of Joy & Peace", "trackNumber": 1, "discNumber": 1},
                {"id": -5, "title": "Song B", "artist": "Chris Botti", "albumArtist": "Chris Botti", "album": "Songs of Joy & Peace", "trackNumber": 2, "discNumber": 1},
                {"id": -6, "title": "Song C", "artist": "Dave Brubeck", "albumArtist": "Dave Brubeck", "album": "Songs of Joy & Peace", "trackNumber": 3, "discNumber": 1},
                {"id": -7, "title": "Song D", "artist": "Diana Krall", "albumArtist": "Diana Krall", "album": "Songs of Joy & Peace", "trackNumber": 4, "discNumber": 1},
            ],
        )
        res = mirror.query_local("dev1", {"category": 1, "offset": 0, "limit": 50})
        assert res["total"] == 2
        by_title = {g["title"]: g for g in res["groups"]}
        assert by_title["波西米亚狂想曲-Bohemian Rhapsody"]["count"] == 3
        assert by_title["波西米亚狂想曲-Bohemian Rhapsody"]["detail"] == "皇后乐队"
        assert "bohemian rhapsody" in by_title["波西米亚狂想曲-Bohemian Rhapsody"]["id"]
        assert by_title["欢乐与和平之歌-Songs of Joy & Peace"]["count"] == 4
        assert "4 位艺人" in by_title["欢乐与和平之歌-Songs of Joy & Peace"]["detail"]

        # Opening the merged album returns all tracks across artists in track order
        opened = mirror.query_local("dev1", {"category": 1, "group": by_title["波西米亚狂想曲-Bohemian Rhapsody"]["id"], "limit": 50})
        assert [t["id"] for t in opened["tracks"]] == [-1, -2, -3]
    finally:
        mirror.close()


def test_local_facets_and_multidimensional_filtering():
    from library_mirror import LibraryMirror

    mirror = LibraryMirror(":memory:")
    try:
        mirror.sync(
            "dev1",
            "rev-facets-1",
            [
                {"id": -101, "title": "夜的第七章", "artist": "周杰伦", "albumArtist": "周杰伦", "album": "依然范特西", "genre": "华语流行", "year": "2006"},
                {"id": -102, "title": "千里之外", "artist": "周杰伦", "albumArtist": "周杰伦", "album": "依然范特西", "genre": "华语流行", "year": "2006"},
                {"id": -103, "title": "Afterglow", "artist": "toe", "albumArtist": "toe", "album": "For Long Tomorrow", "genre": "数摇", "year": "2009"},
                {"id": -104, "title": "グッドバイ", "artist": "toe", "albumArtist": "toe", "album": "For Long Tomorrow", "genre": "数摇", "year": "2009"},
                {"id": -105, "title": "Hoppípolla", "artist": "Sigur Rós", "albumArtist": "Sigur Rós", "album": "Takk...", "genre": "后摇", "year": "2005"},
                {"id": -106, "title": "Your Hand in Mine", "artist": "Explosions in the Sky", "albumArtist": "Explosions in the Sky", "album": "The Earth Is Not a Cold Dead Place", "genre": "后摇", "year": "2003"},
                {"id": -107, "title": "Custom Track", "artist": "Some Band", "albumArtist": "Some Band", "album": "Custom Album", "genre": "爵士", "country": "英国", "year": "2022"},
                {"id": -108, "title": "Untagged Track", "artist": "Plain Artist", "albumArtist": "Plain Artist", "album": "No Genre Album", "genre": "", "year": "2021"},
            ],
        )

        # 1. Albums response carries dominant genre/country and facets
        alb_all = mirror.query_local("dev1", {"category": 1, "offset": 0, "limit": 50})
        assert alb_all["total"] == 6
        assert "facets" in alb_all
        facet_genres = {g["value"] for g in alb_all["facets"]["genres"]}
        assert {"华语流行", "数摇", "后摇", "爵士", "__empty__"} <= facet_genres
        facet_countries = {c["value"] for c in alb_all["facets"]["countries"]}
        assert {"华语/中国", "日本", "北欧", "欧美/国际", "英国"} <= facet_countries
        facet_decades = {d["value"] for d in alb_all["facets"]["decades"]}
        assert {"2000s", "2020s"} <= facet_decades

        by_album = {g["id"]: g for g in alb_all["groups"]}
        assert by_album["依然范特西\u0000"]["genre"] == "华语流行"
        assert by_album["依然范特西\u0000"]["country"] == "华语/中国"
        assert by_album["for long tomorrow\u0000"]["genre"] == "数摇"
        assert by_album["for long tomorrow\u0000"]["country"] == "日本"
        assert by_album["takk...\u0000"]["genre"] == "后摇"
        assert by_album["takk...\u0000"]["country"] == "北欧"
        assert by_album["custom album\u0000"]["country"] == "英国"

        # 2. Filter albums by genre + country
        pr_nordic = mirror.query_local("dev1", {"category": 1, "genre": "后摇", "country": "北欧"})
        assert pr_nordic["total"] == 1
        assert pr_nordic["groups"][0]["id"] == "takk...\u0000"

        # 3. Filter songs by genre, decade, artist, and __empty__
        songs_2020s = mirror.query_local("dev1", {"category": 0, "decade": "2020s"})
        assert songs_2020s["total"] == 2
        assert {t["id"] for t in songs_2020s["tracks"]} == {-107, -108}
        by_id = {t["id"]: t for t in songs_2020s["tracks"]}
        assert by_id[-107]["genre"] == "爵士" and by_id[-107]["country"] == "英国"

        songs_empty_genre = mirror.query_local("dev1", {"category": 0, "genre": "__empty__"})
        assert songs_empty_genre["total"] == 1
        assert songs_empty_genre["tracks"][0]["id"] == -108

        songs_artist_genre = mirror.query_local("dev1", {"category": 0, "artist": "周杰伦", "genre": "华语流行"})
        assert songs_artist_genre["total"] == 2

        # 4. Multi-token AND search across genre, country, artist, decade
        multi_alb = mirror.query_local("dev1", {"category": 1, "query": "北欧 后摇"})
        assert multi_alb["total"] == 1
        assert multi_alb["groups"][0]["id"] == "takk...\u0000"

        multi_songs = mirror.query_local("dev1", {"category": 0, "query": "2020s 英国 爵士"})
        assert multi_songs["total"] == 1
        assert multi_songs["tracks"][0]["id"] == -107

        # Partial artist / genre / country fallback
        partial_artist = mirror.query_local("dev1", {"category": 0, "artist": "sigur"})
        assert partial_artist["total"] == 1 and partial_artist["tracks"][0]["id"] == -105
        partial_country = mirror.query_local("dev1", {"category": 1, "country": "日本"})
        assert partial_country["total"] == 1 and partial_country["groups"][0]["id"] == "for long tomorrow\u0000"
    finally:
        mirror.close()


def test_admin_library_genre_country_filter_and_batch_meta():
    import time

    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        store = NetworkLibraryStore(tmp_path / "data")
        engine = WebPlayerEngine(store)
        try:
            with store.lock, store.conn:
                store.conn.execute(
                    "INSERT INTO sources (id, name, kind, library_type, enabled, config_json) VALUES (?, ?, ?, ?, 1, '{}')",
                    ("src_meta_test", "测试音源", "local", "standard"),
                )
                for tid, title, artist, album, genre in (
                    (-501, "Song 1", "Mono", "Hymn to the Immortal Wind", "后摇"),
                    (-502, "Song 2", "Mogwai", "Young Team", ""),
                ):
                    meta = {"title": title, "artist": artist, "album": album, "genre": genre, "year": "2009"}
                    store.conn.execute(
                        """INSERT INTO source_tracks
                           (id, source_id, rel_path, file_name, file_size, fingerprint,
                            cover_rel_path, lrc_rel_path, guide_rel_path, notes_rel_path,
                            tags_enriched, favorite, ord, meta_json)
                           VALUES (?, 'src_meta_test', ?, ?, 1000, ?, '', '', '', '', 1, 0, ?, ?)""",
                        (tid, f"{album}/{title}.flac", f"{title}.flac", f"fp{tid}", abs(tid), json.dumps(meta, ensure_ascii=False)),
                    )
            store._sync_mirror_from_db()

            # Stats include genres and countries
            st = engine.handle_admin_action({"action": "library-stats"}, current_user="admin")
            assert any(g["genre"] == "后摇" for g in st["genres"])
            assert any(c["country"] == "日本" for c in st["countries"])

            # Edit single track country
            engine.handle_admin_action({"action": "library-edit-track", "id": -502, "country": "英国", "genre": "后摇"}, current_user="admin")
            tr_uk = engine.handle_admin_action({"action": "library-tracks", "country": "英国", "genre": "后摇"}, current_user="admin")
            assert tr_uk["total"] == 1 and tr_uk["tracks"][0]["id"] == -502
            assert tr_uk["tracks"][0]["country"] == "英国"

            # Batch update country on both tracks
            res_batch = engine.handle_admin_action(
                {"action": "library-batch-meta", "ids": [-501, -502], "country": "日本", "genre": "器乐摇滚"},
                current_user="admin",
            )
            assert res_batch["updated"] == 2
            mirrored = engine.handle_control({"op": "library", "action": "local", "category": 0, "genre": "器乐摇滚", "country": "日本"})
            assert mirrored["total"] == 2

            # Batch metadata enrichment (rule + AI fallback) fills missing genre & specific country
            with store.lock, store.conn:
                for tid, title, artist, album in (
                    (-503, "Glasgow Mega-Snake", "Mogwai", "Mr Beast"),
                    (-504, "Mystery Song", "Unknown Indie Trio", "Obscure Tape"),
                ):
                    meta = {"title": title, "artist": artist, "album": album, "genre": "", "year": "2006"}
                    store.conn.execute(
                        """INSERT INTO source_tracks
                           (id, source_id, rel_path, file_name, file_size, fingerprint,
                            cover_rel_path, lrc_rel_path, guide_rel_path, notes_rel_path,
                            tags_enriched, favorite, ord, meta_json)
                           VALUES (?, 'src_meta_test', ?, ?, 1000, ?, '', '', '', '', 1, 0, ?, ?)""",
                        (tid, f"{album}/{title}.flac", f"{title}.flac", f"fp{tid}", abs(tid), json.dumps(meta, ensure_ascii=False)),
                    )
            engine.health._execute_ai = lambda _p: {
                "text": json.dumps({"items": [{"idx": 0, "genre": "独立摇滚", "country": "法国"}]}, ensure_ascii=False)
            }
            engine.handle_admin_action({"action": "library-batch-enrich", "mode": "metadata", "limit": 50}, current_user="admin")
            deadline = time.time() + 10.0
            while time.time() < deadline:
                st_en = engine.handle_admin_action({"action": "library-batch-enrich-status"}, current_user="admin")
                if not st_en.get("running"):
                    break
                time.sleep(0.05)
            assert st_en["fixed"] >= 2
            tr_mogwai = engine.handle_admin_action({"action": "library-tracks", "query": "Glasgow"}, current_user="admin")["tracks"][0]
            assert tr_mogwai["genre"] == "后摇" and tr_mogwai["country"] == "英国"
            tr_ai = engine.handle_admin_action({"action": "library-tracks", "query": "Mystery"}, current_user="admin")["tracks"][0]
            assert tr_ai["genre"] == "独立摇滚" and tr_ai["country"] == "法国"
        finally:
            if engine.central:
                engine.central.stop_worker()
            store.close()


def test_peq_cloud_profile_and_listening_stats():
    with tempfile.TemporaryDirectory() as tmp:
        td = Path(tmp)
        store = NetworkLibraryStore(td / "data")
        engine = WebPlayerEngine(store, td / "data")
        try:
            src_dir = td / "music"
            src_dir.mkdir()
            f1 = src_dir / "01.flac"
            f1.write_bytes(b"fLaC" + b"\x00" * 4096)
            s1 = store.save_source({"name": "主曲库", "kind": "local", "libraryType": "classical", "config": {"path": str(src_dir)}})
            t1 = store.ingest_downloaded_track(s1["id"], "01.flac", f1.stat().st_size, "", "", {
                "title": "Goldberg Variations", "artist": "Glenn Gould", "composer": "Johann Sebastian Bach",
                "album": "Bach: Goldberg Variations", "duration": 240, "sampleRate": 96000, "bitDepth": 24, "format": "FLAC",
            })

            # PEQ save / get / custom preset / delete preset
            saved = engine.handle_control({
                "op": "peq", "action": "save", "enabled": True, "presetId": "classical_hall", "preampDb": -2.0,
                "gains": [1.5, 1.2, 0.4, -0.3, 0.0, 0.4, 0.8, 1.4, 2.0, 1.8],
            }, username="alice")
            assert saved["profile"]["enabled"] is True and saved["profile"]["bands"][8]["gainDb"] == 2.0

            custom = engine.handle_control({
                "op": "peq", "action": "save-preset", "name": "我的 HD800S",
                "preampDb": -1.5, "gains": [2.0, 1.0, 0.0, 0.0, 0.0, 0.0, -1.0, -2.0, 0.5, 1.0],
            }, username="alice")
            assert len(custom["profile"]["customPresets"]) == 1
            pid = custom["profile"]["customPresets"][0]["id"]
            deleted = engine.handle_control({"op": "peq", "action": "delete-preset", "presetId": pid}, username="alice")
            assert deleted["profile"]["customPresets"] == []

            # Listening stats recording & aggregation
            engine.handle_control({"op": "listening-stats", "action": "record", "trackId": t1, "playedMs": 200000, "device": "M7"}, username="alice")
            stats = engine.handle_admin_action({"action": "listening-stats", "days": 30}, current_user="admin")
            assert stats["totalPlays"] == 1
            assert stats["hiresRatio"] == 100.0
            assert stats["topArtists"][0]["name"] == "Glenn Gould"
            assert stats["topComposers"][0]["name"] == "Johann Sebastian Bach"
        finally:
            if engine.central:
                engine.central.stop_worker()
            store.close()


def test_cross_device_profile_sync_and_handoff():
    with tempfile.TemporaryDirectory() as tmp:
        td = Path(tmp)
        store = NetworkLibraryStore(td / "data")
        engine = WebPlayerEngine(store, td / "data")
        try:
            src_dir = td / "music"
            src_dir.mkdir()
            f1 = src_dir / "a.flac"
            f1.write_bytes(b"fLaC" + b"\x00" * 4096)
            s1 = store.save_source({"name": "标准库", "kind": "local", "libraryType": "standard", "config": {"path": str(src_dir)}})
            t1 = store.ingest_downloaded_track(s1["id"], "a.flac", f1.stat().st_size, "", "", {
                "title": "Blue in Green", "artist": "Miles Davis", "album": "Kind of Blue", "duration": 327,
            })

            # Bidirectional profile sync
            ps = engine.handle_control({
                "op": "profile-sync",
                "favoritesAdd": [t1],
                "playlists": {"深夜爵士": [t1]},
                "history": [{"trackId": t1, "playedMs": 180000}],
                "device": "Android",
            }, username="alice")
            assert t1 in ps["favorites"]
            assert ps["playlists"]["深夜爵士"] == [t1]

            # Cross-device handoff push -> get -> resume
            engine.handle_control({
                "op": "handoff", "action": "push", "trackId": t1, "title": "Blue in Green",
                "queueIds": [t1], "index": 0, "positionMs": 65000, "playing": True, "deviceName": "Shanling M7",
            }, username="alice")
            got = engine.handle_control({"op": "handoff", "action": "get"}, username="alice")
            assert got["handoff"]["trackId"] == t1 and got["handoff"]["positionMs"] == 65000
            resumed = engine.handle_control({"op": "handoff", "action": "resume"}, username="alice", session_key="alice:web")
            assert resumed["nowPlaying"]["id"] == t1
        finally:
            if engine.central:
                engine.central.stop_worker()
            store.close()


def test_library_health_dedupe_and_local_archive_migration():
    import time
    with tempfile.TemporaryDirectory() as tmp:
        td = Path(tmp)
        src_local = td / "local_cache"
        src_cloud = td / "cloud_target"
        (src_local / "Beethoven - Sym 9").mkdir(parents=True)
        (src_cloud / "Dup").mkdir(parents=True)

        f1 = src_local / "Beethoven - Sym 9" / "01 Allegro.flac"
        f2 = src_local / "Beethoven - Sym 9" / "03 Adagio.flac"
        f1.write_bytes(b"fLaC" + b"\x00" * 8192)
        f2.write_bytes(b"fLaC" + b"\x00" * 16384)
        (src_local / "Beethoven - Sym 9" / "01 Allegro.lrc").write_text("[00:01.00]Allegro\n", encoding="utf-8")
        fdup = src_cloud / "Dup" / "01 Allegro.mp3"
        fdup.write_bytes(b"ID3" + b"\x00" * 4096)

        store = NetworkLibraryStore(td / "data")
        engine = WebPlayerEngine(store, td / "data")
        try:
            s1 = store.save_source({"name": "本地缓存", "kind": "local", "libraryType": "classical", "config": {"path": str(src_local)}})
            s2 = store.save_source({"name": "云端网盘", "kind": "local", "libraryType": "classical", "config": {"path": str(src_cloud)}})
            t1 = store.ingest_downloaded_track(s1["id"], "Beethoven - Sym 9/01 Allegro.flac", f1.stat().st_size, "", "Beethoven - Sym 9/01 Allegro.lrc", {
                "title": "Allegro", "artist": "Karajan", "album": "Symphony No. 9", "composer": "Beethoven",
                "duration": 900, "trackNumber": 1, "totalTracks": 4, "sampleRate": 96000, "bitDepth": 24, "format": "FLAC",
                "losslessCheck": {"verdict": "hires_verified"},
            })
            store.ingest_downloaded_track(s1["id"], "Beethoven - Sym 9/03 Adagio.flac", f2.stat().st_size, "", "", {
                "title": "Adagio", "artist": "Karajan", "album": "Symphony No. 9", "composer": "",
                "duration": 800, "trackNumber": 3, "totalTracks": 4, "sampleRate": 96000, "bitDepth": 24, "format": "FLAC",
            })
            tdup = store.ingest_downloaded_track(s2["id"], "Dup/01 Allegro.mp3", fdup.stat().st_size, "", "", {
                "title": "Allegro", "artist": "Karajan", "album": "Symphony No. 9 (MP3)",
                "duration": 902, "sampleRate": 44100, "bitDepth": 16, "format": "MP3", "bitrate": 128000,
            })
            store.toggle_favorite(t1, True)

            # Library Health Center: cross-source dedupe + album missing-track detection
            hl = engine.handle_admin_action({"action": "library-health-scan"}, current_user="admin")
            assert hl["summary"]["duplicateGroups"] == 1
            assert hl["duplicateGroups"][0]["keepId"] == t1
            assert hl["duplicateGroups"][0]["dropIds"] == [tdup]
            assert hl["incompleteAlbums"][0]["missingNumbers"] == [2, 4]

            ded = engine.handle_admin_action({"action": "library-dedupe-delete", "ids": [tdup], "deleteFiles": True}, current_user="admin")
            assert ded["removed"] == 1 and ded["deletedFiles"] == 1 and not fdup.exists()

            # Local Cache -> Cloud Archive with zero-loss index migration
            arc = engine.handle_admin_action({"action": "archive-status", "sourceId": s1["id"]}, current_user="admin")
            assert len(arc["albums"]) == 1 and arc["albums"][0]["trackCount"] == 2
            engine.handle_admin_action({
                "action": "archive-start", "sourceId": s1["id"], "targetSourceId": s2["id"],
                "folders": ["Beethoven - Sym 9"], "deleteLocal": True, "maxMbps": 50,
            }, current_user="admin")
            for _ in range(50):
                if not engine.archive.state["running"]:
                    break
                time.sleep(0.05)
            assert engine.archive.state["completedTracks"] == 2 and engine.archive.state["failedTracks"] == 0
            assert (src_cloud / "Beethoven - Sym 9" / "01 Allegro.flac").is_file()
            assert (src_cloud / "Beethoven - Sym 9" / "01 Allegro.lrc").is_file()
            assert not f1.exists()
            rec1 = store.get_track_record(t1)
            assert rec1["source_id"] == s2["id"]
            assert rec1["meta"]["losslessCheck"]["verdict"] == "hires_verified"
            assert t1 in store.sync_profile()["favorites"]
        finally:
            if engine.central:
                engine.central.stop_worker()
            store.close()


def test_ai_lyrics_translation_cache_merge_and_retranslate():
    with tempfile.TemporaryDirectory() as tmp:
        td = Path(tmp)
        store = NetworkLibraryStore(td / "data")
        engine = WebPlayerEngine(store, td / "data")
        try:
            calls = {"n": 0}
            def fake_ai(_body):
                calls["n"] += 1
                return {"content": "1|你好，世界\n2|再见，黑夜"}
            engine._execute_ai_completion = fake_ai

            sample_lrc = "[00:05.00]Hello world\n[00:10.50]Goodbye night\n[00:20.00]Hello world"
            r1 = engine.handle_control({"op": "library", "action": "lyrics-translate", "id": -777, "lyrics": sample_lrc})
            assert r1["ok"] and r1["hasTranslation"] and not r1["cached"] and calls["n"] == 1
            assert "[00:05.00]你好，世界" in r1["subtitles"] and "[00:20.00]你好，世界" in r1["subtitles"]

            # Cache hit skips AI call
            r2 = engine.handle_control({"op": "library", "action": "lyrics-translate", "id": -777, "lyrics": sample_lrc})
            assert r2["cached"] is True and calls["n"] == 1

            # Auto-attach cached translation on normal lyrics payload
            attached = engine._attach_cached_lyrics_translation(-777, {"lyrics": sample_lrc, "subtitles": sample_lrc})
            assert attached["hasTranslation"] is True and attached["translationSource"] == "ai"

            # Force re-translate strips old translations and invokes AI cleanly
            r3 = engine.handle_control({"op": "library", "action": "lyrics-translate", "id": -777, "lyrics": attached["subtitles"], "force": True})
            assert r3["cached"] is False and calls["n"] == 2
        finally:
            if engine.central:
                engine.central.stop_worker()
            store.close()


def test_unified_sso_relay_hub_and_android_ota():
    import hashlib
    with tempfile.TemporaryDirectory() as tmp:
        td = Path(tmp)
        store = NetworkLibraryStore(td / "data")
        engine = WebPlayerEngine(store, td / "data")
        # Create a fake Android OTA release inside relay_hub.releases
        apk_bytes = b"PK\x03\x04fake-apk-content-for-ota-test"
        apk_sha = hashlib.sha256(apk_bytes).hexdigest()
        (engine.relay_hub.releases / f"tidal-145-{apk_sha[:16]}.apk").write_bytes(apk_bytes)
        (engine.relay_hub.releases / "latest.json").write_text(
            json.dumps({"versionCode": 145, "versionName": "0.7.35", "sha256": apk_sha, "size": len(apk_bytes)}),
            encoding="utf-8",
        )

        httpd = WebPlayerHTTPServer(("127.0.0.1", 0), engine)
        port = httpd.server_address[1]
        t = threading.Thread(target=httpd.serve_forever, daemon=True)
        t.start()
        base = f"http://127.0.0.1:{port}"

        def post_json(path, payload, token="", extra_headers=None):
            hdrs = {"Content-Type": "application/json", **(extra_headers or {})}
            if token:
                hdrs["Authorization"] = f"Bearer {token}"
            req = urllib.request.Request(f"{base}{path}", data=json.dumps(payload).encode("utf-8"), headers=hdrs, method="POST")
            return json.loads(urllib.request.urlopen(req).read().decode("utf-8"))

        def get_json(path, token=""):
            hdrs = {"Authorization": f"Bearer {token}"} if token else {}
            req = urllib.request.Request(f"{base}{path}", headers=hdrs)
            return json.loads(urllib.request.urlopen(req).read().decode("utf-8"))

        try:
            # 1. Setup single SSO admin account
            admin = post_json("/account/setup", {"username": "owner", "password": "password123"})
            # 2. Home Server logs into the SAME SSO account with platform=desktop
            home = post_json("/account/login", {
                "username": "owner", "password": "password123",
                "platform": "desktop", "name": "家庭无损主机", "device_uid": "home-server-uid-01",
            })
            assert home["id"] and home["key"] and home["username"] == "owner"

            # 3. Home Server heartbeats via /device/poll & syncs mirror via /device/library-sync
            poll0 = post_json(
                "/device/poll",
                {"state": {"playing": True, "index": 0, "queue": [{"title": "Moonlight", "artist": "Beethoven"}], "version": "2.0"}},
                token=home["key"],
                extra_headers={"X-Device-ID": home["id"]},
            )
            assert isinstance(poll0, dict)

            # 4. Web/Android SSO client lists online devices via /api/devices
            devs = get_json("/api/devices", token=admin["key"])
            home_entry = next((d for d in devs["devices"] if d["id"] == home["id"]), None)
            assert home_entry is not None and home_entry["online"] is True
            assert home_entry["nowPlaying"]["title"] == "Moonlight"

            # 5. Controller sends remote command via /api/control?device=<id>, device polls & returns receipt
            queued = post_json(f"/api/control?device={home['id']}", {"op": "toggle"}, token=admin["key"])
            assert queued["queued"] is True and queued["id"]
            poll1 = post_json("/device/poll", {"state": {"playing": False}}, token=home["key"], extra_headers={"X-Device-ID": home["id"]})
            assert poll1["id"] == queued["id"] and poll1["command"]["op"] == "toggle"
            post_json("/device/receipt", {"id": queued["id"], "ok": True, "playing": False}, token=home["key"], extra_headers={"X-Device-ID": home["id"]})
            rcpt = get_json(f"/api/receipt?device={home['id']}&command={queued['id']}", token=admin["key"])
            assert rcpt["ok"] is True

            # 6. Android OTA endpoints served natively by unified backend
            ota_meta = get_json("/updates/android/latest.json")
            assert ota_meta["versionCode"] == 145
            apk_resp = urllib.request.urlopen(f"{base}/updates/android/apk?version=145&sha256={apk_sha}").read()
            assert apk_resp == apk_bytes
        finally:
            if engine.central:
                engine.central.stop_worker()
            httpd.shutdown()
            httpd.server_close()
            engine.relay_hub.close()
            store.close()


def test_resumable_chunked_download_recovers_from_incomplete_read_and_expired_url():
    import requests
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
    from download_manager import MultiTargetDownloadManager
    from streaming_services import StreamingHub

    payload = bytes(((i * 31 + 7) % 251) for i in range(25000))
    state = {"reqs": 0, "dropped_first": False, "dropped_mid": False, "re_resolved": 0}

    class FlakyRangeHandler(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            pass

        def do_GET(self):
            state["reqs"] += 1
            rng = self.headers.get("Range") or ""
            if self.path == "/no-range":
                self.send_response(200)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return

            start, end = 0, len(payload) - 1
            if rng.startswith("bytes="):
                spec = rng[6:].split(",")[0].strip()
                a, b = spec.split("-", 1)
                start = int(a) if a else 0
                end = min(len(payload) - 1, int(b)) if b else (len(payload) - 1)
            # Simulate expired signed URL mid-download on /v1 once past 8192 bytes
            if self.path == "/v1" and start >= 8192:
                self.send_response(403)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            chunk = payload[start : end + 1]

            # Exact failure mode: advertise full chunk Content-Length, send only 1 byte, then close socket!
            if not state["dropped_first"] and start == 0:
                state["dropped_first"] = True
                self.send_response(206)
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                self.send_header("Content-Length", str(len(chunk)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(chunk[:1])
                self.wfile.flush()
                self.close_connection = True
                return

            # Also simulate a mid-chunk drop on the second chunk
            if not state["dropped_mid"] and start >= 4096:
                state["dropped_mid"] = True
                self.send_response(206)
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                self.send_header("Content-Length", str(len(chunk)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(chunk[:100])
                self.wfile.flush()
                self.close_connection = True
                return

            self.send_response(206)
            self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
            self.send_header("Content-Length", str(len(chunk)))
            self.end_headers()
            self.wfile.write(chunk)

    srv = ThreadingHTTPServer(("127.0.0.1", 0), FlakyRangeHandler)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()

    with tempfile.TemporaryDirectory() as tmp:
        td = Path(tmp)
        store = NetworkLibraryStore(td / "data")
        hub = StreamingHub(store)
        dm = MultiTargetDownloadManager(store, hub)
        sess = requests.Session()
        try:
            dest1 = td / "out_resumed.flac"
            job1 = {"total": 0, "bytes": 0}
            progress = []

            def re_resolve():
                state["re_resolved"] += 1
                return f"http://127.0.0.1:{port}/v2"

            n1 = dm._download_direct_resumable(
                sess=sess,
                url=f"http://127.0.0.1:{port}/v1",
                dest_path=dest1,
                plat="qobuz",
                jid="job_test_1",
                job=job1,
                record_progress=lambda b, t: progress.append((b, t)),
                re_resolve_fn=re_resolve,
                chunked_range=True,
                range_chunk_bytes=4096,
            )
            assert n1 == len(payload)
            assert dest1.read_bytes() == payload
            assert state["dropped_first"] is True
            assert state["dropped_mid"] is True
            assert state["re_resolved"] == 1
            assert job1["total"] == len(payload)

            # Non-Range 200 OK fallback works cleanly too
            dest2 = td / "out_norange.flac"
            n2 = dm._download_direct_resumable(
                sess=sess,
                url=f"http://127.0.0.1:{port}/no-range",
                dest_path=dest2,
                plat="netease",
                jid="job_test_2",
                job={"total": 0, "bytes": 0},
                record_progress=lambda _b, _t: None,
                chunked_range=False,
            )
            assert n2 == len(payload)
            assert dest2.read_bytes() == payload
        finally:
            sess.close()
            srv.shutdown()
            srv.server_close()
            store.close()

