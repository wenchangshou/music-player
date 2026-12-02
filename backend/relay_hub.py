"""Unified Cloud Relay Hub & Android OTA Server embedded directly into Listening Room Web.

Unifies the previously separate Relay server (server.py / music.5ifly.art) and Web Player server
under ONE shared Accounts SSO database, ONE process, and ONE token:
- Device control plane: /device/poll, /device/receipt, /device/library-sync
- Controller plane: /api/devices, /api/state?device=<id>, /api/control?device=<id>, /api/receipt?device=<id>
- Unified SSO endpoints: /account/me, /account/logout-others, /account/remove-device
- Android OTA distribution: /updates/android/latest.json, /updates/android/apk, /device/android/latest, /device/android/apk
"""
from __future__ import annotations

import base64
import json
import os
import re
import secrets
import threading
import time
from pathlib import Path

from library_mirror import LibraryMirror


# The Android relay client uses a 15 s read timeout, so a held poll must return well before
# that, and a device counts as online for longer than one hold plus the client's 1.5 s pause.
ONLINE_TIMEOUT = 25.0
POLL_HOLD = 2.5
COMMAND_TTL = 15.0
RECEIPT_TTL = 60.0
ID_RE = re.compile(r"^[a-zA-Z0-9_-]{1,64}$")
ARTWORK_KEY_RE = re.compile(r"^[A-Za-z0-9:._-]{1,128}$")
ARTWORK_TOKEN_RE = re.compile(r"^[A-Za-z0-9_-]{24}$")
MAX_ARTWORK = 96 * 1024
DEVICE_ART_RE = re.compile(r"^/api/artwork/(-?\d+)$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")


class RelayDevice:
    """In-memory state & command mailbox for one online device registered under an SSO user."""

    def __init__(self, identifier: str, session: dict):
        self.id = identifier
        self.name = str(session.get("name") or identifier)
        self.platform = str(session.get("platform") or "desktop")
        self.username = str(session.get("username") or "").lower()
        self.last_seen: float | None = None
        self.state: dict = {}
        self.pending: list[tuple[float, str, dict]] = []
        self.inflight: dict[str, float] = {}
        self.receipts: dict[str, tuple[float, dict]] = {}
        self.revoked = False
        # (artwork_key, token or None) for the cover of the device's current local track.
        self.artwork: tuple[str, str | None] | None = None


class UnifiedRelayHub:
    """Single-account Cloud Relay + Android OTA service embedded in WebPlayerEngine."""

    def __init__(self, accounts, data_dir: Path, releases_dir: str = "", error_cls=ValueError):
        self.accounts = accounts
        self.data_dir = Path(data_dir)
        self._error_cls = error_cls
        self.lock = threading.Lock()
        self.signal = threading.Condition(self.lock)
        self.devices: dict[str, RelayDevice] = {}
        # Cover thumbnails of the devices' current local tracks, served at /artwork/r/<token>.jpg.
        self.artworks: dict[str, bytes] = {}
        # Album covers of mirrored libraries being fetched from their device (one fetch per token).
        self.mirror_art_inflight: dict[str, threading.Event] = {}
        self.mirror = LibraryMirror(str(self.data_dir / "relay_mirror.db"))
        self.releases = self._resolve_releases_dir(releases_dir)

    def _resolve_releases_dir(self, explicit: str) -> Path:
        candidates = [
            explicit,
            os.environ.get("LISTENING_ROOM_RELEASES_DIR", ""),
            str(self.data_dir / "releases"),
            "/var/lib/tidal-relay/releases",
        ]
        first_readable: Optional[Path] = None
        for cand in candidates:
            c = str(cand or "").strip()
            if not c:
                continue
            p = Path(c)
            try:
                if p.is_dir() and os.access(p, os.R_OK | os.X_OK):
                    if (p / "latest.json").is_file():
                        return p
                    if first_readable is None:
                        first_readable = p
            except OSError:
                continue
        if first_readable is not None:
            return first_readable
        fallback = self.data_dir / "releases"
        fallback.mkdir(parents=True, exist_ok=True)
        return fallback

    def _raise(self, status: int, msg: str):
        if self._error_cls is ValueError:
            raise ValueError(msg)
        raise self._error_cls(status, msg)

    def close(self) -> None:
        try:
            self.mirror.close()
        except Exception:
            pass

    def _get_or_create_device_locked(self, session: dict) -> RelayDevice:
        ident = str(session["id"])
        dev = self.devices.get(ident)
        if dev is None:
            dev = RelayDevice(ident, session)
            self.devices[ident] = dev
        else:
            dev.name = str(session.get("name") or dev.name)
            dev.platform = str(session.get("platform") or dev.platform)
            dev.username = str(session.get("username") or dev.username).lower()
            dev.revoked = False
        return dev

    @staticmethod
    def is_online(dev: RelayDevice) -> bool:
        return dev.last_seen is not None and (time.monotonic() - dev.last_seen) < ONLINE_TIMEOUT

    @staticmethod
    def _now_playing_summary(dev: RelayDevice) -> dict | None:
        st = dev.state
        np_obj = st.get("nowPlaying")
        if isinstance(np_obj, dict) and np_obj.get("title"):
            out = {k: str(np_obj[k])[:300] for k in ("title", "artist", "cover") if isinstance(np_obj.get(k), str)}
            out["playing"] = st.get("playing") is True
            return out
        q = st.get("queue")
        idx = st.get("index")
        if isinstance(q, list) and isinstance(idx, int) and 0 <= idx < len(q):
            tr = q[idx]
            if isinstance(tr, dict):
                out = {k: str(tr[k])[:300] for k in ("title", "artist", "cover") if isinstance(tr.get(k), str)}
                out["playing"] = st.get("playing") is True
                return out
        return None

    def _cleanup_locked(self, dev: RelayDevice, now: float) -> None:
        dev.pending = [(exp, cid, cmd) for exp, cid, cmd in dev.pending if exp > now]
        dev.inflight = {cid: exp for cid, exp in dev.inflight.items() if exp > now}
        dev.receipts = {cid: (exp, res) for cid, (exp, res) in dev.receipts.items() if exp > now}

    # ─── Device Authentication & Lifecycle ────────────────────────────────

    def device_for_token(self, identifier: str, auth_header: str) -> RelayDevice:
        raw_sess = self.accounts.session(auth_header or "")
        sess = dict(raw_sess) if raw_sess is not None else None
        if not sess or sess.get("id") != identifier or sess.get("platform") == "web":
            self._raise(401, "设备会话无效")
        with self.lock:
            return self._get_or_create_device_locked(sess)

    def target_device_for_user(self, username: str, device_id: str) -> RelayDevice:
        uname = (username or "").strip().lower()
        selected = next((dict(d) for d in self.accounts.devices(uname) if d["id"] == device_id), None)
        if selected is None:
            self._raise(404, "设备不存在")
        with self.lock:
            return self._get_or_create_device_locked(selected)

    def revoke_device(self, username: str, device_id: str, drop_mirror: bool = True) -> dict:
        if not ID_RE.fullmatch(device_id or ""):
            self._raise(400, "设备标识无效")
        with self.lock:
            if not self.accounts.revoke(username, device_id):
                self._raise(404, "设备不存在")
            dev = self.devices.pop(device_id, None)
            if dev is not None:
                dev.revoked = True
                self._drop_artwork_locked(dev)
                self.signal.notify_all()
            if drop_mirror:
                self.mirror.delete_device(device_id)
        return {"ok": True}

    def revoke_other_devices(self, username: str, keep_id: str) -> dict:
        with self.lock:
            for ident in self.accounts.revoke_others(username, keep_id):
                dev = self.devices.pop(ident, None)
                if dev is not None:
                    dev.revoked = True
                    self._drop_artwork_locked(dev)
                self.mirror.delete_device(ident)
            self.signal.notify_all()
        return {"ok": True}

    # ─── Device Endpoints (/device/poll, /device/receipt, /device/library-sync)

    def poll(self, dev: RelayDevice, payload: dict) -> dict:
        state = payload.get("state")
        result = payload.get("result")
        long_poll = payload.get("wait") is True
        state = self._viewer_covers(dev, state)
        result = self._viewer_covers(dev, result)
        now = time.monotonic()
        with self.lock:
            if dev.revoked:
                self._raise(401, "设备已移除，请重新登录")
            self._cleanup_locked(dev, now)
            dev.last_seen = now
            reply: dict = {}
            lib_rev = payload.get("library_rev")
            if lib_rev is not None and _library_rev_differs(self.mirror.revision(dev.id), lib_rev):
                reply["library_sync_needed"] = True
            if isinstance(state, dict):
                state = self._merge_unchanged_queue_locked(dev, state, reply)
                dev.state = self._sync_artwork_locked(dev, payload, state, reply)
            if isinstance(result, dict):
                cid = str(result.get("id") or "")
                if cid:
                    dev.inflight.pop(cid, None)
                    dev.receipts[cid] = (now + RECEIPT_TTL, self._stamp_receipt_cover_locked(dev, result))
                    self.signal.notify_all()

            if long_poll:
                reply["wait"] = True
            if result is not None and not dev.pending:
                return reply
            # A device asked for its cover or full queue should answer right away, not after the hold.
            needs_upload = bool(reply.get("artwork_needed") or reply.get("queue_needed"))
            if long_poll and not dev.pending and not needs_upload:
                self.signal.wait_for(lambda: bool(dev.pending) or dev.revoked, POLL_HOLD)
                if dev.revoked:
                    self._raise(401, "设备已移除，请重新登录")
                now = time.monotonic()
                self._cleanup_locked(dev, now)
                dev.last_seen = now
            if not dev.pending:
                return reply
            _, cid, cmd = dev.pending.pop(0)
            dev.inflight[cid] = now + 60.0
            return {**reply, "id": cid, "command": cmd}

    def report_receipt(self, dev: RelayDevice, payload: dict) -> dict:
        cid = str(payload.get("id") or "")
        if not cid:
            self._raise(400, "回执缺少命令 ID")
        payload = self._viewer_covers(dev, payload)
        now = time.monotonic()
        with self.lock:
            self._cleanup_locked(dev, now)
            dev.last_seen = now
            dev.inflight.pop(cid, None)
            dev.receipts[cid] = (now + RECEIPT_TTL, self._stamp_receipt_cover_locked(dev, payload))
            self.signal.notify_all()
        return {"ok": True}

    # ─── Queue & cover helpers (callers hold self.lock) ──────────────────

    @staticmethod
    def _merge_unchanged_queue_locked(dev: RelayDevice, state: dict, reply: dict) -> dict:
        """The device leaves the queue out while it is unchanged; keep the last one it sent,
        or ask for it again when there is none."""
        if not state.get("queueUnchanged"):
            return state
        queue = dev.state.get("queue")
        if not isinstance(queue, list):
            reply["queue_needed"] = True
            return state
        merged = {
            **state,
            "queue": queue,
            "queueOffset": dev.state.get("queueOffset", 0),
            "queueTotal": state.get("queueTotal", dev.state.get("queueTotal", len(queue))),
        }
        merged.pop("queueUnchanged", None)
        return merged

    def _viewer_covers(self, dev: RelayDevice, value):
        """Device results name local covers /api/artwork/<track id>, which only the phone serves.
        Point them at the album cover of the device's mirrored library instead."""
        found: set[int] = set()

        def collect(node):
            if isinstance(node, dict):
                for v in node.values():
                    collect(v)
            elif isinstance(node, list):
                for v in node:
                    collect(v)
            elif isinstance(node, str):
                m = DEVICE_ART_RE.match(node)
                if m:
                    found.add(int(m.group(1)))

        collect(value)
        if not found:
            return value
        try:
            urls = self.mirror.album_cover_urls(dev.id, found)
        except Exception:
            return value
        if not urls:
            return value

        def swap(node):
            if isinstance(node, dict):
                return {k: swap(v) for k, v in node.items()}
            if isinstance(node, list):
                return [swap(v) for v in node]
            if isinstance(node, str):
                m = DEVICE_ART_RE.match(node)
                if m:
                    return urls.get(int(m.group(1)), node)
            return node

        return swap(value)

    def _drop_artwork_locked(self, dev: RelayDevice) -> None:
        if dev.artwork and dev.artwork[1]:
            self.artworks.pop(dev.artwork[1], None)
        dev.artwork = None

    def _sync_artwork_locked(self, dev: RelayDevice, message: dict, state: dict, reply: dict) -> dict:
        """Store a cover the device uploaded and link it from its current local track. Asks for
        the cover with ``artwork_needed`` whenever the current track changes."""
        key = message.get("artwork_key")
        if not isinstance(key, str) or not ARTWORK_KEY_RE.fullmatch(key):
            return state
        upload = message.get("artwork")
        if isinstance(upload, dict) and upload.get("key") == key:
            data = None
            jpeg = upload.get("jpeg")
            if isinstance(jpeg, str) and len(jpeg) <= MAX_ARTWORK * 4 // 3 + 4:
                try:
                    data = base64.b64decode(jpeg, validate=True)
                except ValueError:
                    data = None
            self._drop_artwork_locked(dev)
            if data and len(data) <= MAX_ARTWORK and data.startswith(b"\xff\xd8\xff"):
                token = secrets.token_urlsafe(18)
                self.artworks[token] = data
                dev.artwork = (key, token)
            else:
                dev.artwork = (key, None)
        if dev.artwork is None or dev.artwork[0] != key:
            reply["artwork_needed"] = key
            return state
        token = dev.artwork[1]
        if not token:
            return state
        cover_url = f"/artwork/r/{token}.jpg"
        queue, index = state.get("queue"), state.get("index")
        if (isinstance(queue, list) and type(index) is int and 0 <= index < len(queue)
                and isinstance(queue[index], dict) and not _is_web_url(queue[index].get("cover"))):
            queue = list(queue)
            queue[index] = {**queue[index], "cover": cover_url}
            state = {**state, "queue": queue}
        now_playing = state.get("nowPlaying")
        if isinstance(now_playing, dict) and not _is_web_url(now_playing.get("cover")):
            state = {**state, "nowPlaying": {**now_playing, "cover": cover_url}}
        return state

    def _stamp_receipt_cover_locked(self, dev: RelayDevice, result: dict) -> dict:
        """Control receipts carry the device's own /api/artwork/<id> for local covers, which only
        the phone can serve; point them at the relay thumbnail instead."""
        payload = result.get("payload")
        if not isinstance(payload, dict) or not dev.artwork or not dev.artwork[1]:
            return result
        now_playing = payload.get("nowPlaying")
        if not isinstance(now_playing, dict) or _is_web_url(now_playing.get("cover")):
            return result
        if str(now_playing.get("id", "")) != str(dev.artwork[0]).split(":", 1)[0]:
            return result
        cover_url = f"/artwork/r/{dev.artwork[1]}.jpg"
        return {**result, "payload": {**payload, "nowPlaying": {**now_playing, "cover": cover_url}}}

    def fetch_mirror_artwork(self, token: str) -> bytes | None:
        """Album cover of a mirrored library: cached on disk, or asked once from its online device."""
        kind, found = self.mirror.lookup_artwork(token)
        if kind == "hit":
            return found
        if kind != "miss":
            return None
        device_id, track_id = found
        with self.lock:
            event = self.mirror_art_inflight.get(token)
            leader = event is None
            if leader:
                event = threading.Event()
                self.mirror_art_inflight[token] = event
        if not leader:
            event.wait(7.0)
            kind, found = self.mirror.lookup_artwork(token)
            return found if kind == "hit" else None
        try:
            payload = self._ask_device_for_artwork(device_id, track_id)
            if not isinstance(payload, dict) or payload.get("error"):
                return None
            data = None
            jpeg = payload.get("jpeg")
            if isinstance(jpeg, str) and len(jpeg) <= MAX_ARTWORK * 4 // 3 + 4:
                try:
                    data = base64.b64decode(jpeg, validate=True)
                except ValueError:
                    data = None
            if data and len(data) <= MAX_ARTWORK and data.startswith(b"\xff\xd8\xff"):
                self.mirror.store_artwork(token, data)
                return data
            if payload.get("none") is True:
                self.mirror.store_artwork(token, None)
            return None
        finally:
            with self.lock:
                self.mirror_art_inflight.pop(token, None)
            event.set()

    def _ask_device_for_artwork(self, device_id: str, track_id) -> dict | None:
        cid = secrets.token_urlsafe(12)
        with self.lock:
            dev = self.devices.get(device_id)
            if dev is None or not self.is_online(dev):
                return None
            now = time.monotonic()
            self._cleanup_locked(dev, now)
            # Leave room for the user's own commands when a page asks for many covers at once.
            if len(dev.pending) + len(dev.inflight) >= 48:
                return None
            dev.pending.append((now + 10.0, cid, {"op": "artwork", "id": track_id}))
            self.signal.notify_all()
            deadline = now + 6.5
            while True:
                hit = dev.receipts.pop(cid, None)
                if hit is not None:
                    return hit[1].get("payload")
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return None
                self.signal.wait(remaining)

    def artwork_bytes(self, token: str) -> bytes | None:
        if not ARTWORK_TOKEN_RE.fullmatch(token or ""):
            return None
        with self.lock:
            return self.artworks.get(token)

    def library_sync(self, dev: RelayDevice, payload: dict) -> dict:
        with self.lock:
            dev.last_seen = time.monotonic()
        return self.mirror.sync(
            dev.id,
            payload.get("revision"),
            payload.get("tracks"),
            payload.get("playlists"),
        )

    # ─── Controller Endpoints (/api/devices, /api/state?device=, /api/control?device=, /api/receipt)

    def list_devices(self, username: str, current_session_id: str = "") -> dict:
        uname = (username or "").strip().lower()
        rows = self.accounts.devices(uname)
        with self.lock:
            listing = []
            for row in rows:
                dev = self._get_or_create_device_locked(dict(row))
                online = self.is_online(dev)
                listing.append({
                    "id": dev.id,
                    "name": dev.name,
                    "platform": dev.platform,
                    "online": online,
                    "version": str(dev.state.get("version") or ""),
                    "self": dev.id == current_session_id,
                    "lastSeenAgo": None if dev.last_seen is None else int(time.monotonic() - dev.last_seen),
                    "nowPlaying": self._now_playing_summary(dev) if online else None,
                    "mirror": self.mirror.summary(dev.id),
                })
        return {"devices": listing}

    def snapshot(self, dev: RelayDevice, slim: bool = False) -> dict:
        with self.lock:
            if not self.is_online(dev):
                self._raise(409, "设备离线")
            st = dict(dev.state)
            if slim:
                compact = {k: v for k, v in st.items() if k not in ("queue", "queueOffset")}
                compact["slim"] = True
                return compact
            return st

    def control(self, dev: RelayDevice, command: dict) -> dict:
        op = str(command.get("op") or "")
        # Serve local mirror queries directly when device synced its mirror
        mirrored = self.mirror.summary(dev.id) if op == "library" and command.get("action") == "local" else None
        if mirrored and mirrored.get("tracks", 0) > 0:
            res = self.mirror.query_local(dev.id, command)
            if res is not None:
                return {"ok": True, "result": res, "mirrored": True}
        cid = secrets.token_urlsafe(12)
        now = time.monotonic()
        with self.lock:
            if not self.is_online(dev):
                self._raise(409, "设备离线")
            self._cleanup_locked(dev, now)
            dev.pending.append((now + COMMAND_TTL, cid, command))
            self.signal.notify_all()
        # "command" is the field name the classic phone remote (/remote) reads.
        return {"id": cid, "command": cid, "queued": True}

    def receipt(self, dev: RelayDevice, command_id: str, wait: bool = False) -> dict:
        cid = str(command_id or "").strip()
        if not cid:
            self._raise(400, "缺少 command 参数")
        deadline = time.monotonic() + (12.0 if wait else 0.0)
        with self.lock:
            while True:
                now = time.monotonic()
                self._cleanup_locked(dev, now)
                hit = dev.receipts.get(cid)
                if hit is not None:
                    # The classic remote reads "result"; the Vue remote reads "payload".
                    done = dict(hit[1])
                    done.setdefault("result", done.get("payload") if isinstance(done.get("payload"), dict) else {})
                    return done
                if not wait or now >= deadline or not self.is_online(dev):
                    return {"pending": True, "held": bool(wait), "id": cid}
                self.signal.wait(timeout=min(1.0, max(0.05, deadline - now)))

    # ─── Android OTA Distribution (/updates/android/*) ────────────────────

    def latest_release_manifest(self) -> dict | None:
        manifest_path = self.releases / "latest.json"
        if not manifest_path.is_file():
            return None
        try:
            data = json.loads(manifest_path.read_text(encoding="utf-8"))
            if isinstance(data, dict) and data.get("versionCode") and data.get("sha256"):
                return data
        except Exception:
            pass
        return None

    def resolve_apk_file(self, version: str = "", sha256: str = "") -> Path | None:
        meta = self.latest_release_manifest()
        if meta is None:
            return None
        ver = str(version or meta.get("versionCode") or "").strip()
        digest = str(sha256 or meta.get("sha256") or "").strip().lower()
        if not ver.isdigit() or not SHA256_RE.fullmatch(digest):
            return None
        candidate = self.releases / f"tidal-{ver}-{digest[:16]}.apk"
        if candidate.is_file():
            return candidate
        return None

    def summary(self) -> dict:
        with self.lock:
            online_cnt = sum(1 for d in self.devices.values() if self.is_online(d))
            total_cnt = len(self.devices)
        ota = self.latest_release_manifest()
        return {
            "enabled": True,
            "onlineDevices": online_cnt,
            "trackedDevices": total_cnt,
            "releasesDir": str(self.releases),
            "androidOta": {
                "versionCode": ota.get("versionCode"),
                "versionName": ota.get("versionName"),
                "size": ota.get("size"),
                "notes": ota.get("notes", ""),
            } if ota else None,
        }


def _is_web_url(value) -> bool:
    return isinstance(value, str) and value.startswith(("https://", "http://"))


_REV_PREFIX = re.compile(r"^v\d+:")


def _library_rev_differs(stored, reported) -> bool:
    """The app polls with "v2:<rev>" but uploads its mirror as "v3:<rev>"; compare the counter only."""
    reported = str(reported or "").strip()
    if not reported:
        return False
    if stored is None:
        return True
    return _REV_PREFIX.sub("", str(stored)) != _REV_PREFIX.sub("", reported)
