#!/usr/bin/env python3
"""Bridge connecting Listening Room Web Server to Central Relay (https://music.5ifly.art).

Allows the standalone Web Music & Multi-Target Download Server to appear as an
online device on `https://music.5ifly.art` (alongside Shanling M7 / Android phones),
with full cloud library mirror sync, remote playback control, multi-platform search
(TIDAL / Qobuz / NetEase), and remote lossless downloading to Local / WebDAV / Samba.
"""
from __future__ import annotations

import base64
import concurrent.futures
import gzip
import json
import secrets
import threading
import time
from typing import TYPE_CHECKING, Any

import requests

from network_sources import DEVICE_ID, resize_cover_jpeg

if TYPE_CHECKING:
    from web_player_server import WebPlayerEngine

DEFAULT_RELAY_ORIGIN = "https://music.5ifly.art"


class CentralRelayBridge:
    def __init__(self, engine: "WebPlayerEngine"):
        self.engine = engine
        self.store = engine.store
        self.lock = threading.RLock()
        self._stop_event = threading.Event()
        self._thread: threading.Thread | None = None
        self._executor = concurrent.futures.ThreadPoolExecutor(max_workers=4, thread_name_prefix="relay-cmd")
        self._syncing_lib = False
        self._next_lib_sync_at = 0.0
        self.status_text = "未连接"
        self.connected = False

        self.session = requests.Session()
        self.session.trust_env = False
        self.session.headers["User-Agent"] = "ListeningRoomWebBridge/2.0"

        # Ensure persistent installation UID for stable session reuse on music.5ifly.art
        self.device_uid = self.store.get_kv("central_device_uid") or f"web-srv-{secrets.token_hex(8)}"
        self.store.set_kv("central_device_uid", self.device_uid)

        cfg = self._load_config()
        if cfg.get("enabled") and cfg.get("id") and cfg.get("key"):
            self._start_worker()

    def _load_config(self) -> dict[str, Any]:
        raw = self.store.get_kv("central_relay_config", "{}")
        try:
            return json.loads(raw) if raw else {}
        except Exception:
            return {}

    def _save_config(self, cfg: dict[str, Any]) -> None:
        self.store.set_kv("central_relay_config", json.dumps(cfg, ensure_ascii=False))

    def status(self) -> dict[str, Any]:
        cfg = self._load_config()
        return {
            "enabled": bool(cfg.get("enabled")),
            "connected": self.connected,
            "statusText": self.status_text,
            "origin": cfg.get("origin") or DEFAULT_RELAY_ORIGIN,
            "username": cfg.get("username") or "",
            "deviceName": cfg.get("name") or "流媒体无损服务器",
            "deviceId": cfg.get("id") or "",
        }

    def login(self, username: str, password: str, device_name: str = "家庭无损音乐服务器", origin: str = DEFAULT_RELAY_ORIGIN) -> dict[str, Any]:
        clean_origin = (origin or DEFAULT_RELAY_ORIGIN).strip().rstrip("/")
        if not clean_origin.startswith(("https://", "http://127.0.0.1", "http://localhost")):
            clean_origin = "https://" + clean_origin.removeprefix("http://")
        uname = (username or "").strip()
        dname = (device_name or "家庭无损音乐服务器").strip()[:64]
        if not uname or not password:
            raise ValueError("请输入 music.5ifly.art 的账号用户名与密码")

        resp = self.session.post(
            f"{clean_origin}/account/login",
            json={
                "username": uname,
                "password": password,
                "platform": "desktop",
                "name": dname,
                "device_uid": self.device_uid,
            },
            timeout=(10, 20),
        )
        data = resp.json() if resp.content else {}
        if resp.status_code != 200 or not data.get("key") or not data.get("id"):
            err_msg = data.get("error") or data.get("message") or f"HTTP {resp.status_code}"
            raise RuntimeError(f"登录 {clean_origin} 失败：{err_msg}")

        self.stop_worker()
        cfg = {
            "enabled": True,
            "origin": clean_origin,
            "username": data.get("username") or uname,
            "name": dname,
            "id": data["id"],
            "key": data["key"],
        }
        self._save_config(cfg)
        self._start_worker()
        return self.status()

    def disconnect(self) -> dict[str, Any]:
        cfg = self._load_config()
        self.stop_worker()
        if cfg.get("origin") and cfg.get("key"):
            try:
                self.session.post(
                    f"{cfg['origin']}/account/logout",
                    json={},
                    headers={"Authorization": f"Bearer {cfg['key']}"},
                    timeout=(5, 10),
                )
            except Exception:
                pass
        kept = {
            "enabled": False,
            "origin": cfg.get("origin") or DEFAULT_RELAY_ORIGIN,
            "username": cfg.get("username") or "",
            "name": cfg.get("name") or "家庭无损音乐服务器",
        }
        self._save_config(kept)
        self.connected = False
        self.status_text = "已断开"
        return self.status()

    def stop_worker(self):
        self._stop_event.set()
        t = self._thread
        if t and t.is_alive():
            t.join(timeout=3.5)
        self._thread = None

    def _start_worker(self):
        self.stop_worker()
        self._stop_event = threading.Event()
        self.status_text = "正在连接…"
        self._thread = threading.Thread(target=self._poll_loop, name="central-relay-bridge", daemon=True)
        self._thread.start()

    def _post_relay(self, cfg: dict, path: str, payload: dict, gzip_body: bool = False, timeout: tuple = (10, 15)) -> dict:
        headers = {
            "Authorization": f"Bearer {cfg['key']}",
            "X-Device-ID": cfg["id"],
            "Content-Type": "application/json",
        }
        raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if gzip_body:
            raw = gzip.compress(raw, compresslevel=5)
            headers["Content-Encoding"] = "gzip"
        resp = self.session.post(f"{cfg['origin']}{path}", data=raw, headers=headers, timeout=timeout)
        if resp.status_code == 401:
            raise PermissionError("账号会话已失效，请重新登录 music.5ifly.art")
        if resp.status_code != 200:
            msg = ""
            try:
                msg = resp.json().get("error") or ""
            except Exception:
                pass
            raise IOError(msg or f"HTTP {resp.status_code}")
        return resp.json() if resp.content else {}

    def _prepare_relay_jpeg(self, tid: int) -> bytes | None:
        jpeg = self.store.fetch_artwork_by_track(tid) if tid < 0 else None
        if not jpeg:
            return None
        if len(jpeg) > 96 * 1024:
            jpeg = resize_cover_jpeg(jpeg, max_dim=480) or jpeg
        if jpeg and len(jpeg) <= 96 * 1024 and jpeg.startswith(b"\xff\xd8\xff"):
            return jpeg
        return None

    def _trigger_library_sync(self, cfg: dict):
        with self.lock:
            if self._syncing_lib or time.monotonic() < self._next_lib_sync_at:
                return
            self._syncing_lib = True

        def _do_sync():
            try:
                entry = self.store.mirror._load(DEVICE_ID)
                if not entry or not entry.get("rev"):
                    return
                self._post_relay(
                    cfg,
                    "/device/library-sync",
                    {
                        "revision": f"v2:{entry['rev']}",
                        "tracks": entry.get("tracks") or [],
                        "playlists": entry.get("playlists") or {},
                    },
                    gzip_body=True,
                    timeout=(15, 60),
                )
            except Exception:
                with self.lock:
                    self._next_lib_sync_at = time.monotonic() + 20.0
            finally:
                with self.lock:
                    self._syncing_lib = False

        threading.Thread(target=_do_sync, name="central-lib-sync", daemon=True).start()

    def _execute_command(self, cmd_id: str, command: dict) -> dict:
        try:
            op = str(command.get("op") or "")
            if op == "artwork":
                tid = int(command.get("id") or 0)
                jpeg = self._prepare_relay_jpeg(tid)
                if jpeg:
                    payload = {"jpeg": base64.b64encode(jpeg).decode("ascii")}
                else:
                    payload = {"none": True}
            elif op == "status":
                payload = self._build_relay_state()
            elif op == "tracks":
                payload = self.engine.handle_control({
                    "op": "library",
                    "action": "play-list",
                    "tracks": command.get("tracks") or [],
                    "index": command.get("index", 0),
                    "shuffle": command.get("shuffle", False),
                })
            elif op == "search":
                q = str(command.get("query") or "").strip()
                payload = self.engine.handle_control({"op": "library", "action": "tidal-search", "query": q})
            else:
                payload = self.engine.handle_control(command)
                if isinstance(payload, dict) and payload.get("webPlayer") is True:
                    payload = {**payload, "webPlayer": False}
        except Exception as err:
            payload = {"error": str(err)}
        return {"id": cmd_id, "payload": payload}

    def _build_relay_state(self) -> dict:
        st = self.engine.build_state(slim=False)
        st["webPlayer"] = False  # Remote viewers on music.5ifly.art act as remote controllers
        st["deviceName"] = self._load_config().get("name") or "家庭无损音乐服务器"
        st["version"] = "web-2.0"
        st["fullMode"] = True
        st["features"] = ["downloads", "library"]
        st["filesRevision"] = f"{self.store.files_revision}.{self.engine.downloads.revision}"
        st["downloadsActive"] = self.engine.downloads.has_active()
        st["downloadsRevision"] = str(self.engine.downloads.revision)
        return st

    def _poll_loop(self):
        failures = 0
        pending_artwork: dict | None = None
        while not self._stop_event.is_set():
            cfg = self._load_config()
            if not cfg.get("enabled") or not cfg.get("id") or not cfg.get("key"):
                self.connected = False
                self.status_text = "未连接"
                return

            held = False
            try:
                state = self._build_relay_state()
                body: dict[str, Any] = {"state": state, "wait": True}
                entry = self.store.mirror._load(DEVICE_ID)
                if entry and entry.get("rev"):
                    body["library_rev"] = f"v2:{entry['rev']}"

                now_tr = state.get("nowPlaying")
                art_key = ""
                if isinstance(now_tr, dict) and int(now_tr.get("id") or 0) < 0:
                    art_key = f"{now_tr['id']}:1"
                    body["artwork_key"] = art_key
                    if pending_artwork and pending_artwork.get("key") == art_key:
                        body["artwork"] = pending_artwork

                reply = self._post_relay(cfg, "/device/poll", body, timeout=(10, 12))
                held = bool(reply.get("wait"))
                pending_artwork = None
                failures = 0
                self.connected = True
                self.status_text = f"已上线 ({cfg.get('origin')})"

                if reply.get("library_sync_needed"):
                    self._trigger_library_sync(cfg)

                if art_key and reply.get("artwork_needed") == art_key:
                    jpeg = self._prepare_relay_jpeg(int(now_tr["id"]))
                    if jpeg:
                        pending_artwork = {"key": art_key, "jpeg": base64.b64encode(jpeg).decode("ascii")}
                    else:
                        pending_artwork = {"key": art_key, "none": True}

                cmd = reply.get("command")
                cmd_id = reply.get("id")
                if isinstance(cmd, dict) and isinstance(cmd_id, str):
                    def _run_and_report(cid=cmd_id, cobj=cmd, ccfg=cfg):
                        rec = self._execute_command(cid, cobj)
                        try:
                            self._post_relay(ccfg, "/device/receipt", rec, timeout=(8, 15))
                        except Exception:
                            pass

                    self._executor.submit(_run_and_report)
                    continue
            except PermissionError as auth_err:
                self.connected = False
                self.status_text = str(auth_err)
                cfg["enabled"] = False
                self._save_config(cfg)
                return
            except Exception as err:
                failures += 1
                self.connected = False
                self.status_text = f"重连中 · {str(err)[:60]}"

            if held and self.connected:
                continue
            delay = 1.5 if self.connected else min(30.0, 2.0 * (1.5 ** min(failures, 6)))
            self._stop_event.wait(delay)
