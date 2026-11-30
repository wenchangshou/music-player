"""Unified Cloud Relay Hub & Android OTA Server embedded directly into Listening Room Web.

Unifies the previously separate Relay server (server.py / music.5ifly.art) and Web Player server
under ONE shared Accounts SSO database, ONE process, and ONE token:
- Device control plane: /device/poll, /device/receipt, /device/library-sync
- Controller plane: /api/devices, /api/state?device=<id>, /api/control?device=<id>, /api/receipt?device=<id>
- Unified SSO endpoints: /account/me, /account/logout-others, /account/remove-device
- Android OTA distribution: /updates/android/latest.json, /updates/android/apk, /device/android/latest, /device/android/apk
"""
from __future__ import annotations

import json
import os
import re
import secrets
import threading
import time
from pathlib import Path

from library_mirror import LibraryMirror


ONLINE_TIMEOUT = 15.0
POLL_HOLD = 25.0
COMMAND_TTL = 15.0
RECEIPT_TTL = 60.0
ID_RE = re.compile(r"^[a-zA-Z0-9_-]{1,64}$")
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


class UnifiedRelayHub:
    """Single-account Cloud Relay + Android OTA service embedded in WebPlayerEngine."""

    def __init__(self, accounts, data_dir: Path, releases_dir: str = "", error_cls=ValueError):
        self.accounts = accounts
        self.data_dir = Path(data_dir)
        self._error_cls = error_cls
        self.lock = threading.Lock()
        self.signal = threading.Condition(self.lock)
        self.devices: dict[str, RelayDevice] = {}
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
                self.mirror.delete_device(ident)
            self.signal.notify_all()
        return {"ok": True}

    # ─── Device Endpoints (/device/poll, /device/receipt, /device/library-sync)

    def poll(self, dev: RelayDevice, payload: dict) -> dict:
        state = payload.get("state")
        result = payload.get("result")
        long_poll = payload.get("wait") is True
        now = time.monotonic()
        with self.lock:
            if dev.revoked:
                self._raise(401, "设备已移除，请重新登录")
            self._cleanup_locked(dev, now)
            dev.last_seen = now
            if isinstance(state, dict):
                dev.state = state
            if isinstance(result, dict):
                cid = str(result.get("id") or "")
                if cid:
                    dev.inflight.pop(cid, None)
                    dev.receipts[cid] = (now + RECEIPT_TTL, result)
                    self.signal.notify_all()

            reply: dict = {}
            if long_poll:
                reply["wait"] = True
            if result is not None and not dev.pending:
                return reply
            if long_poll and not dev.pending:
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
        now = time.monotonic()
        with self.lock:
            self._cleanup_locked(dev, now)
            dev.last_seen = now
            dev.inflight.pop(cid, None)
            dev.receipts[cid] = (now + RECEIPT_TTL, payload)
            self.signal.notify_all()
        return {"ok": True}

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
        if op == "library" and command.get("action") == "local" and self.mirror.summary(dev.id)["tracks"] > 0:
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
        return {"id": cid, "queued": True}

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
                    return hit[1]
                if not wait or now >= deadline or not self.is_online(dev):
                    return {"pending": True, "id": cid}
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
