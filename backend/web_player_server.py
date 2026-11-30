#!/usr/bin/env python3
"""Standalone Lossless Web Music Server for '听音室' (Listening Room).

Serves the redesigned Web Gallery & 4D Classical Hall UI and streams bit-perfect
lossless audio (FLAC / WAV / ALAC / MP3 via HTTP 206 Range; DSD/APE via live
lossless FLAC remux) directly to Mac / PC / mobile browsers from WebDAV, Samba
(SMB), and local/CloudDrive2 sources.
"""
from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import mimetypes
import os
import posixpath
import random
import re
import secrets
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import audio_probe
import requests as _requests
from accounts import Accounts, NAME as _ACCT_NAME_RE, password_hash as _acct_pw_hash
from central_bridge import CentralRelayBridge, DEFAULT_RELAY_ORIGIN
from collections import deque
from contextlib import closing as _closing
from download_manager import MultiTargetDownloadManager
from network_sources import DEVICE_ID, NetworkLibraryStore
from streaming_services import StreamingHub, classify_online_track_id
from web_mcp import MCP_TOOLS, WebPlayerMcpHandler

ROOT = Path(__file__).resolve().parent
DEFAULT_ASSETS = Path(os.environ.get("TIDAL_REMOTE_ASSETS", ROOT.parent / "android/app/src/main/assets/remote"))
ADMIN_ASSETS = ROOT / "admin_ui"
MIRROR_ART_RE = re.compile(r"^/artwork/m/([A-Za-z0-9_-]{16,40})\.jpg$")
TRACK_ART_RE = re.compile(r"^/api/artwork/(-?\d+)$")
STREAM_RE = re.compile(r"^/api/stream/(-?\d+)$")
LYRICS_RAW_RE = re.compile(r"^/api/lyrics/(-?\d+)\.lrc$")


class APIError(Exception):
    def __init__(self, status: int, message: str):
        super().__init__(message)
        self.status = status


def _parse_http_byte_range(range_hdr: str | None, total_size: int) -> tuple[int, int, int]:
    """Parse HTTP Range header into (http_status, start_byte, end_byte)."""
    if total_size <= 0:
        return (200, 0, -1)
    if not range_hdr or not range_hdr.startswith("bytes="):
        return (200, 0, total_size - 1)
    spec = range_hdr[6:].split(",", 1)[0].strip()
    if "-" not in spec:
        return (416, 0, -1)
    left, right = spec.split("-", 1)
    try:
        if left == "":
            suffix = int(right)
            if suffix <= 0:
                return (416, 0, -1)
            start = max(0, total_size - suffix)
            end = total_size - 1
        else:
            start = int(left)
            end = int(right) if right else (total_size - 1)
            end = min(end, total_size - 1)
        if start < 0 or start >= total_size or start > end:
            return (416, 0, -1)
        return (206, start, end)
    except ValueError:
        return (416, 0, -1)


class _RawCacheJob:
    def __init__(self, key: str, part_path: Path, final_path: Path, known_size: int):
        self.key = key
        self.part_path = part_path
        self.final_path = final_path
        self.total_size = max(0, int(known_size or 0))
        self.written = 0
        self.headers_ready = False
        self.completed = False
        self.finished = False
        self.error: str = ""
        self.cond = threading.Condition()


class AudioStreamCache:
    """Read-ahead local disk audio buffer & LRU cache to eliminate network/WebDAV underruns."""

    def __init__(self, store: NetworkLibraryStore, max_bytes: int = 2_684_354_560):
        self.store = store
        self.max_bytes = max_bytes  # 2.5 GB default LRU cap
        self.cache_dir = store.data_dir / "audio_cache"
        self.cache_dir.mkdir(parents=True, exist_ok=True)
        self.lock = threading.Lock()
        self._jobs: dict[str, _RawCacheJob] = {}
        self._warm_inflight: set[int] = set()
        self._pruning = False
        for stale in self.cache_dir.glob("*.part"):
            try:
                stale.unlink()
            except Exception:
                pass
        for stale in self.cache_dir.glob("*.tmp"):
            try:
                stale.unlink()
            except Exception:
                pass

    def raw_cache_path(self, track_id: int, ext: str) -> Path:
        return self.cache_dir / f"raw_{int(track_id)}{ext}"

    def transcoded_cache_path(self, track_id: int, tier: str, out_ext: str) -> Path:
        return self.cache_dir / f"{tier}_{int(track_id)}{out_ext}"

    def is_hi_res_or_heavy(self, rec: dict, ext: str) -> bool:
        if ext in audio_probe.TRANSCODE_FLAC_EXTENSIONS:
            return True
        meta = rec.get("meta") or {}
        sr = int(meta.get("sampleRate") or 0)
        bd = int(meta.get("bitDepth") or 0)
        dur = int(meta.get("duration") or 0)
        fsize = int(rec.get("file_size") or 0)
        if sr > 48000:
            return True
        if sr == 0 and bd > 16:
            return True
        if dur > 0 and fsize > 0 and (fsize * 8 / dur) > 1_650_000:
            return True
        if dur == 0 and fsize > 52 * 1024 * 1024:
            return True
        return False

    def ensure_raw_download(self, track_id: int, rec: dict) -> tuple[Path | None, _RawCacheJob | None]:
        ext = os.path.splitext(rec["file_name"])[1].lower()
        final_path = self.raw_cache_path(track_id, ext)
        part_path = self.cache_dir / f"raw_{int(track_id)}{ext}.part"
        key = f"raw_{int(track_id)}"

        with self.lock:
            if final_path.is_file() and final_path.stat().st_size > 0:
                return final_path, None
            existing = self._jobs.get(key)
            if existing is not None:
                return None, existing
            job = _RawCacheJob(key, part_path, final_path, int(rec.get("file_size") or 0))
            self._jobs[key] = job

        def _producer():
            drv = self.store.get_driver(rec["source_id"])
            chunks = None
            head_buf = bytearray()
            enriched_sent = bool(rec.get("tags_enriched"))
            with self.store.lock:
                self.store._active_streams += 1
            try:
                status, up_headers, chunks = drv.open_stream(
                    rec["rel_path"], range_header=None, known_size=rec["file_size"]
                )
                if status not in (200, 206):
                    raise IOError(f"上游返回 HTTP {status}")
                clen = int(up_headers.get("Content-Length") or rec["file_size"] or 0)
                with job.cond:
                    if clen > 0:
                        job.total_size = clen
                    job.headers_ready = True
                    job.cond.notify_all()

                with open(part_path, "wb") as wf:
                    for chunk in chunks:
                        if not chunk:
                            continue
                        wf.write(chunk)
                        wf.flush()
                        if not enriched_sent and len(head_buf) < 65536:
                            need = 65536 - len(head_buf)
                            head_buf.extend(chunk[:need])
                            if len(head_buf) >= 65536:
                                enriched_sent = True
                                snap = bytes(head_buf)
                                threading.Thread(
                                    target=self.store.enrich_from_header_bytes,
                                    args=(track_id, snap),
                                    daemon=True,
                                ).start()
                        with job.cond:
                            job.written += len(chunk)
                            job.cond.notify_all()

                if not enriched_sent and len(head_buf) >= 64:
                    threading.Thread(
                        target=self.store.enrich_from_header_bytes,
                        args=(track_id, bytes(head_buf)),
                        daemon=True,
                    ).start()

                if job.written > 0 and (job.total_size == 0 or job.written >= job.total_size):
                    os.replace(part_path, final_path)
                    with job.cond:
                        job.total_size = job.written
                        job.completed = True
                        job.cond.notify_all()
                    self.prune_lru_async()
                else:
                    try:
                        part_path.unlink(missing_ok=True)
                    except Exception:
                        pass
            except Exception as err:
                with job.cond:
                    job.error = str(err)
                    job.headers_ready = True
                    job.cond.notify_all()
                try:
                    part_path.unlink(missing_ok=True)
                except Exception:
                    pass
            finally:
                close_fn = getattr(chunks, "close", None)
                if callable(close_fn):
                    try:
                        close_fn()
                    except Exception:
                        pass
                with self.store.lock:
                    self.store._active_streams = max(0, self.store._active_streams - 1)
                with self.lock:
                    self._jobs.pop(key, None)
                with job.cond:
                    job.finished = True
                    job.cond.notify_all()

        threading.Thread(target=_producer, name=f"audio-cache-{track_id}", daemon=True).start()
        return None, job

    def ensure_url_download(self, track_id: int, url: str, ext: str, session) -> tuple[Path | None, _RawCacheJob | None]:
        final_path = self.raw_cache_path(track_id, ext)
        part_path = self.cache_dir / f"raw_{int(track_id)}{ext}.part"
        key = f"raw_{int(track_id)}"

        with self.lock:
            if final_path.is_file() and final_path.stat().st_size > 0:
                return final_path, None
            existing = self._jobs.get(key)
            if existing is not None:
                return None, existing
            job = _RawCacheJob(key, part_path, final_path, 0)
            self._jobs[key] = job

        def _producer():
            resp = None
            try:
                resp = session.get(url, stream=True, timeout=(12, 45))
                if resp.status_code not in (200, 206):
                    raise IOError(f"流媒体上游返回 HTTP {resp.status_code}")
                clen = int(resp.headers.get("Content-Length") or 0)
                with job.cond:
                    if clen > 0:
                        job.total_size = clen
                    job.headers_ready = True
                    job.cond.notify_all()

                with open(part_path, "wb") as wf:
                    for chunk in resp.iter_content(chunk_size=131072):
                        if not chunk:
                            continue
                        wf.write(chunk)
                        wf.flush()
                        with job.cond:
                            job.written += len(chunk)
                            job.cond.notify_all()

                if job.written > 0 and (job.total_size == 0 or job.written >= job.total_size):
                    os.replace(part_path, final_path)
                    with job.cond:
                        job.total_size = job.written
                        job.completed = True
                        job.cond.notify_all()
                    self.prune_lru_async()
                else:
                    part_path.unlink(missing_ok=True)
            except Exception as err:
                with job.cond:
                    job.error = str(err)
                    job.headers_ready = True
                    job.cond.notify_all()
                part_path.unlink(missing_ok=True)
            finally:
                if resp is not None:
                    try:
                        resp.close()
                    except Exception:
                        pass
                with self.lock:
                    self._jobs.pop(key, None)
                with job.cond:
                    job.finished = True
                    job.cond.notify_all()

        threading.Thread(target=_producer, name=f"online-cache-{track_id}", daemon=True).start()
        return None, job

    def warm_track_async(self, track_id: int, quality: int = 3) -> bool:
        tid = int(track_id)
        with self.lock:
            if tid in self._warm_inflight:
                return False
            self._warm_inflight.add(tid)

        def _warm():
            try:
                # Wait until active foreground download finishes so we never steal bandwidth
                for _ in range(90):
                    if self.store._active_streams == 0:
                        break
                    time.sleep(0.8)
                if self.store._active_streams > 0:
                    return
                rec = self.store.get_track_record(tid)
                if not rec:
                    return
                ext = os.path.splitext(rec["file_name"])[1].lower()
                raw_file: Path | None = None
                if rec["source_kind"] == "local":
                    drv = self.store.get_driver(rec["source_id"])
                    raw_file = drv._resolve(rec["rel_path"])  # type: ignore[attr-defined]
                else:
                    if (
                        rec["source_kind"] == "webdav"
                        and ext not in audio_probe.TRANSCODE_FLAC_EXTENSIONS
                        and (quality == 3 or (quality == 0 and not self.is_hi_res_or_heavy(rec, ext)))
                    ):
                        drv = self.store.get_driver(rec["source_id"])
                        if hasattr(drv, "resolve_direct_redirect") and drv.resolve_direct_redirect(rec["rel_path"]):
                            if not rec.get("tags_enriched"):
                                self.store.trigger_enrich_tracks([tid])
                            return
                    cached, job = self.ensure_raw_download(tid, rec)
                    if cached is not None:
                        raw_file = cached
                    elif job is not None:
                        with job.cond:
                            job.cond.wait_for(lambda: job.finished, timeout=180.0)
                        if job.completed and job.final_path.is_file():
                            raw_file = job.final_path

                if raw_file and raw_file.is_file() and quality == 0 and self.is_hi_res_or_heavy(rec, ext):
                    q0_out = self.transcoded_cache_path(tid, "q0", ".flac")
                    if not q0_out.is_file():
                        tmp_out = self.cache_dir / f"q0_{tid}.flac.tmp"
                        cmd = [
                            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                            "-i", str(raw_file), "-vn",
                            "-af", "volume=-0.6dB,aresample=resampler=soxr:precision=28:osr=48000:dither_method=triangular",
                            "-sample_fmt", "s16", "-c:a", "flac", "-compression_level", "4",
                            "-f", "flac", str(tmp_out),
                        ]
                        res = subprocess.run(cmd, timeout=120)
                        if res.returncode == 0 and tmp_out.is_file() and tmp_out.stat().st_size > 0:
                            os.replace(tmp_out, q0_out)
                            self.prune_lru_async()
                        else:
                            tmp_out.unlink(missing_ok=True)
            except Exception:
                pass
            finally:
                with self.lock:
                    self._warm_inflight.discard(tid)

        threading.Thread(target=_warm, name=f"warm-next-{tid}", daemon=True).start()
        return True

    def prune_lru_async(self):
        with self.lock:
            if self._pruning:
                return
            self._pruning = True

        def _prune():
            try:
                files = []
                total = 0
                for p in self.cache_dir.iterdir():
                    if not p.is_file() or p.name.endswith((".part", ".tmp")):
                        continue
                    try:
                        st = p.stat()
                        total += st.st_size
                        files.append((st.st_mtime, st.st_size, p))
                    except OSError:
                        pass
                if total <= self.max_bytes:
                    return
                files.sort(key=lambda x: x[0])  # oldest mtime first
                target = int(self.max_bytes * 0.82)
                for _mtime, sz, p in files:
                    if total <= target:
                        break
                    try:
                        p.unlink()
                        total -= sz
                    except OSError:
                        pass
            finally:
                with self.lock:
                    self._pruning = False

        threading.Thread(target=_prune, name="audio-cache-prune", daemon=True).start()

    def stats(self) -> dict:
        count = 0
        total = 0
        try:
            for p in self.cache_dir.iterdir():
                if not p.is_file() or p.name.endswith((".part", ".tmp")):
                    continue
                try:
                    total += p.stat().st_size
                    count += 1
                except OSError:
                    pass
        except OSError:
            pass
        return {
            "files": count,
            "bytes": total,
            "maxBytes": self.max_bytes,
            "dir": str(self.cache_dir),
        }

    def clear(self) -> dict:
        removed = 0
        freed = 0
        try:
            for p in self.cache_dir.iterdir():
                if not p.is_file() or p.name.endswith((".part", ".tmp")):
                    continue
                try:
                    sz = p.stat().st_size
                    p.unlink()
                    removed += 1
                    freed += sz
                except OSError:
                    pass
        except OSError:
            pass
        return {"removed": removed, "freedBytes": freed}


class AdminLogBuffer:
    """In-memory ring buffer for operational admin logs."""

    def __init__(self, maxlen: int = 400):
        self._lock = threading.Lock()
        self._entries: deque[dict] = deque(maxlen=maxlen)

    def add(self, level: str, category: str, message: str, actor: str = "") -> None:
        with self._lock:
            self._entries.append({
                "ts": int(time.time()),
                "level": level.upper(),
                "category": category,
                "message": str(message)[:500],
                "actor": actor,
            })

    def list(self, limit: int = 150, level: str = "") -> list[dict]:
        lvl = (level or "").strip().upper()
        with self._lock:
            items = list(self._entries)
        if lvl:
            items = [x for x in items if x["level"] == lvl]
        return list(reversed(items[-max(1, min(limit, 400)):]))


class WebAuthManager:
    """Standalone multi-user authentication with admin/user RBAC (web_accounts.sqlite3)."""

    COOKIE_NAME = "lr_web_session"
    SESSION_RE = re.compile(r"^[A-Za-z0-9_-]{43}$")
    VALID_ROLES = ("admin", "user")
    PERM_KEYS = ("allowDownload", "allowTidal", "allowQobuz", "allowNetease")

    def __init__(self, store: NetworkLibraryStore):
        self.store = store
        self.db_path = store.data_dir / "web_accounts.sqlite3"
        self.accounts = Accounts(str(self.db_path))
        self._setup_lock = threading.Lock()
        self._ensure_role_schema()

    def _ensure_role_schema(self) -> None:
        with _closing(self.accounts.connect()) as db, db:
            cols = {row[1] for row in db.execute("PRAGMA table_info(users)").fetchall()}
            if "role" not in cols:
                db.execute("ALTER TABLE users ADD COLUMN role TEXT NOT NULL DEFAULT 'user'")
            if "disabled" not in cols:
                db.execute("ALTER TABLE users ADD COLUMN disabled INTEGER NOT NULL DEFAULT 0")
            if "permissions_json" not in cols:
                db.execute("ALTER TABLE users ADD COLUMN permissions_json TEXT NOT NULL DEFAULT '{}'")
            # Upgrade safety: if users exist but nobody has role='admin', promote existing accounts
            total = db.execute("SELECT COUNT(*) FROM users").fetchone()[0]
            admins = db.execute("SELECT COUNT(*) FROM users WHERE role='admin'").fetchone()[0]
            if total > 0 and admins == 0:
                db.execute("UPDATE users SET role='admin'")

    @classmethod
    def default_permissions(cls, is_admin: bool = False) -> dict[str, bool]:
        if is_admin:
            return {
                "allowDownload": False,
                "allowTidal": True,
                "allowQobuz": True,
                "allowNetease": True,
            }
        return {
            "allowDownload": False,
            "allowTidal": False,
            "allowQobuz": False,
            "allowNetease": False,
        }

    @classmethod
    def normalize_permissions(cls, raw, is_admin: bool = False) -> dict[str, bool]:
        base = cls.default_permissions(is_admin=is_admin)
        if isinstance(raw, str):
            try:
                raw = json.loads(raw or "{}")
            except Exception:
                raw = {}
        if isinstance(raw, dict):
            for k in cls.PERM_KEYS:
                if k in raw and raw[k] is not None:
                    base[k] = bool(raw[k])
        return base

    def get_user_permissions(self, username: str, role: str | None = None) -> dict[str, bool]:
        uname = (username or "").strip().lower()
        if not uname:
            return self.default_permissions(is_admin=False)
        with _closing(self.accounts.connect()) as db:
            row = db.execute("SELECT role, permissions_json FROM users WHERE username=?", (uname,)).fetchone()
            if not row:
                return self.default_permissions(is_admin=(role == "admin"))
            eff_role = str(row["role"] or role or "user").lower()
            return self.normalize_permissions(row["permissions_json"], is_admin=(eff_role == "admin"))

    def set_user_permissions(self, username: str, perms: dict) -> dict[str, bool]:
        uname = (username or "").strip().lower()
        with _closing(self.accounts.connect()) as db, db:
            row = db.execute("SELECT role, permissions_json FROM users WHERE username=?", (uname,)).fetchone()
            if not row:
                raise ValueError("用户不存在")
            is_adm = str(row["role"] or "user").lower() == "admin"
            current = self.normalize_permissions(row["permissions_json"], is_admin=is_adm)
            if isinstance(perms, dict):
                for k in self.PERM_KEYS:
                    if k in perms and perms[k] is not None:
                        current[k] = bool(perms[k])
            db.execute(
                "UPDATE users SET permissions_json=? WHERE username=?",
                (json.dumps(current, separators=(",", ":")), uname),
            )
            return current

    def has_local_users(self) -> bool:
        with _closing(self.accounts.connect()) as db:
            return db.execute("SELECT 1 FROM users LIMIT 1").fetchone() is not None

    def get_user_role(self, username: str) -> str:
        uname = (username or "").strip().lower()
        if not uname:
            return "user"
        with _closing(self.accounts.connect()) as db:
            row = db.execute("SELECT role FROM users WHERE username=?", (uname,)).fetchone()
            if not row:
                return "user"
            r = str(row["role"] or "user").lower()
            return r if r in self.VALID_ROLES else "user"

    def is_user_disabled(self, username: str) -> bool:
        uname = (username or "").strip().lower()
        if not uname:
            return False
        with _closing(self.accounts.connect()) as db:
            row = db.execute("SELECT disabled FROM users WHERE username=?", (uname,)).fetchone()
            return bool(row and int(row["disabled"] or 0) != 0)

    def list_users(self) -> list[str]:
        with _closing(self.accounts.connect()) as db:
            return [str(r["username"]) for r in db.execute("SELECT username FROM users ORDER BY username").fetchall()]

    def list_users_detailed(self) -> list[dict]:
        now = int(time.time())
        with _closing(self.accounts.connect()) as db:
            rows = db.execute(
                """SELECT u.username, u.role, u.disabled, u.permissions_json,
                          COUNT(s.id) AS active_sessions
                   FROM users u
                   LEFT JOIN sessions s ON s.username = u.username AND s.expires > ?
                   GROUP BY u.username, u.role, u.disabled, u.permissions_json
                   ORDER BY CASE WHEN u.role = 'admin' THEN 0 ELSE 1 END, u.username""",
                (now,),
            ).fetchall()
            out = []
            for r in rows:
                role = str(r["role"] or "user")
                is_adm = role == "admin"
                out.append({
                    "username": str(r["username"]),
                    "role": role,
                    "isAdmin": is_adm,
                    "disabled": bool(int(r["disabled"] or 0)),
                    "sessions": int(r["active_sessions"] or 0),
                    "permissions": self.normalize_permissions(r["permissions_json"], is_admin=is_adm),
                })
            return out

    def list_sessions(self) -> list[dict]:
        now = int(time.time())
        with _closing(self.accounts.connect()) as db:
            rows = db.execute(
                """SELECT s.id, s.username, u.role, s.platform, s.name, s.expires
                   FROM sessions s
                   JOIN users u ON u.username = s.username
                   WHERE s.expires > ?
                   ORDER BY s.expires DESC""",
                (now,),
            ).fetchall()
            return [
                {
                    "id": str(r["id"]),
                    "username": str(r["username"]),
                    "role": str(r["role"] or "user"),
                    "platform": str(r["platform"] or "web"),
                    "name": str(r["name"] or ""),
                    "expires": int(r["expires"] or 0),
                }
                for r in rows
            ]

    def revoke_session(self, session_id: str) -> bool:
        sid = (session_id or "").strip()
        if not sid:
            return False
        with _closing(self.accounts.connect()) as db, db:
            return db.execute("DELETE FROM sessions WHERE id=?", (sid,)).rowcount > 0

    def upsert_user(self, username: str, password: str, role: str | None = None, permissions: dict | None = None) -> str:
        uname = (username or "").strip().lower()
        if not _ACCT_NAME_RE.fullmatch(uname) or not (4 <= len(password) <= 256):
            raise ValueError("用户名需为字母/数字/下划线(1-48位)，密码长度至少 4 位")
        if role is not None:
            role = str(role).strip().lower()
            if role not in self.VALID_ROLES:
                raise ValueError("角色必须为 admin 或 user")
        salt = secrets.token_bytes(16)
        digest = _acct_pw_hash(password, salt)
        with _closing(self.accounts.connect()) as db, db:
            existing = db.execute("SELECT role, permissions_json FROM users WHERE username=?", (uname,)).fetchone()
            if existing:
                eff_role = role if role is not None else str(existing["role"] or "user")
                if str(existing["role"] or "user") == "admin" and eff_role != "admin":
                    admins = db.execute("SELECT COUNT(*) FROM users WHERE role='admin'").fetchone()[0]
                    if admins <= 1:
                        raise ValueError("至少需要保留 1 个管理员账号，无法降级最后一个管理员")
                eff_perms_json = str(existing["permissions_json"] or "{}")
                if isinstance(permissions, dict):
                    merged = self.normalize_permissions(eff_perms_json, is_admin=(eff_role == "admin"))
                    for k in self.PERM_KEYS:
                        if k in permissions and permissions[k] is not None:
                            merged[k] = bool(permissions[k])
                    eff_perms_json = json.dumps(merged, separators=(",", ":"))
                db.execute(
                    "UPDATE users SET salt=?, digest=?, role=?, permissions_json=? WHERE username=?",
                    (salt, digest, eff_role, eff_perms_json, uname),
                )
            else:
                eff_role = role if role is not None else "user"
                init_perms = self.normalize_permissions(permissions or {}, is_admin=(eff_role == "admin"))
                eff_perms_json = json.dumps(init_perms, separators=(",", ":"))
                db.execute(
                    "INSERT INTO users (username, salt, digest, role, permissions_json) VALUES (?, ?, ?, ?, ?)",
                    (uname, salt, digest, eff_role, eff_perms_json),
                )
        return uname

    def set_user_role(self, username: str, role: str) -> str:
        uname = (username or "").strip().lower()
        eff_role = str(role or "").strip().lower()
        if eff_role not in self.VALID_ROLES:
            raise ValueError("角色必须为 admin 或 user")
        with _closing(self.accounts.connect()) as db, db:
            existing = db.execute("SELECT role FROM users WHERE username=?", (uname,)).fetchone()
            if not existing:
                raise ValueError("用户不存在")
            if str(existing["role"] or "user") == "admin" and eff_role != "admin":
                admins = db.execute("SELECT COUNT(*) FROM users WHERE role='admin'").fetchone()[0]
                if admins <= 1:
                    raise ValueError("至少需要保留 1 个管理员账号，无法降级最后一个管理员")
            db.execute("UPDATE users SET role=? WHERE username=?", (eff_role, uname))
        return eff_role

    def set_user_disabled(self, username: str, disabled: bool) -> bool:
        uname = (username or "").strip().lower()
        val = 1 if disabled else 0
        with _closing(self.accounts.connect()) as db, db:
            existing = db.execute("SELECT role, disabled FROM users WHERE username=?", (uname,)).fetchone()
            if not existing:
                raise ValueError("用户不存在")
            if val == 1 and str(existing["role"] or "user") == "admin":
                active_admins = db.execute("SELECT COUNT(*) FROM users WHERE role='admin' AND disabled=0").fetchone()[0]
                if active_admins <= 1:
                    raise ValueError("至少需要保留 1 个启用状态的管理员账号")
            db.execute("UPDATE users SET disabled=? WHERE username=?", (val, uname))
            if val == 1:
                db.execute("DELETE FROM sessions WHERE username=?", (uname,))
        return bool(val)

    def delete_user(self, username: str) -> bool:
        uname = (username or "").strip().lower()
        if not uname:
            return False
        with _closing(self.accounts.connect()) as db, db:
            total = db.execute("SELECT COUNT(*) FROM users").fetchone()[0]
            if total <= 1:
                raise ValueError("至少需要保留 1 个登录账号，无法删除最后一个账号")
            row = db.execute("SELECT role FROM users WHERE username=?", (uname,)).fetchone()
            if row and str(row["role"] or "user") == "admin":
                admins = db.execute("SELECT COUNT(*) FROM users WHERE role='admin'").fetchone()[0]
                if admins <= 1:
                    raise ValueError("至少需要保留 1 个管理员账号，无法删除最后一个管理员")
            db.execute("DELETE FROM sessions WHERE username=?", (uname,))
            return db.execute("DELETE FROM users WHERE username=?", (uname,)).rowcount > 0

    def setup_first_admin(self, username: str, password: str, client_name: str = "Web Browser", address: str = "127.0.0.1") -> dict:
        with self._setup_lock:
            if self.has_local_users():
                raise PermissionError("系统已完成初始化，请直接登录")
            uname = self.upsert_user(username, password, role="admin")
        res = self.accounts.login(
            {"username": uname, "password": password, "platform": "web", "name": (client_name or "Web Browser")[:80]},
            address,
        )
        res["role"] = "admin"
        res["isAdmin"] = True
        res["permissions"] = self.get_user_permissions(uname, role="admin")
        return res

    def login(self, username: str, password: str, client_name: str = "Web Browser", address: str = "127.0.0.1") -> dict:
        uname = (username or "").strip().lower()
        cname = (client_name or "Web Browser").strip()[:80] or "Web Browser"
        if not uname or not password:
            raise PermissionError("请输入用户名和密码")
        if not self.has_local_users():
            raise PermissionError("尚未初始化管理员账号，请先完成首次管理员注册")
        if self.is_user_disabled(uname):
            raise PermissionError("该账号已被管理员停用")
        res = self.accounts.login(
            {"username": uname, "password": password, "platform": "web", "name": cname},
            address,
        )
        role = self.get_user_role(uname)
        res["role"] = role
        res["isAdmin"] = role == "admin"
        res["permissions"] = self.get_user_permissions(uname, role=role)
        return res

    def extract_token(self, headers) -> str:
        auth_hdr = (headers.get("Authorization") or "").strip()
        if auth_hdr.lower().startswith("bearer "):
            cand = auth_hdr[7:].strip()
            if self.SESSION_RE.fullmatch(cand):
                return cand
        cookie_hdr = headers.get("Cookie") or ""
        if cookie_hdr:
            m = re.search(rf"(?:^|;\s*){self.COOKIE_NAME}=([A-Za-z0-9_-]{{43}})(?:;|$)", cookie_hdr)
            if m:
                return m.group(1)
        return ""

    def verify_headers(self, headers) -> dict | None:
        tok = self.extract_token(headers)
        if not tok:
            return None
        row = self.accounts.session(f"Bearer {tok}")
        if row is None:
            return None
        out = dict(row)
        uname = str(out.get("username") or "")
        if self.is_user_disabled(uname):
            return None
        role = self.get_user_role(uname)
        out["role"] = role
        out["isAdmin"] = role == "admin"
        out["permissions"] = self.get_user_permissions(uname, role=role)
        return out

    def logout_headers(self, headers) -> None:
        sess = self.verify_headers(headers)
        if sess:
            try:
                self.accounts.revoke(sess["username"], sess["id"])
            except Exception:
                pass


class PlayerClientSession:
    """Independent playback queue & transport state for a single browser instance."""

    def __init__(self, session_key: str, default_quality: int = 3, username: str = ""):
        self.session_key = session_key
        self.username = username
        self.queue: list[dict] = []
        self.unshuffled_queue: list[dict] = []
        self.index: int = -1
        self.playing: bool = False
        self.shuffle: bool = False
        self.repeat: int = 0  # 0=off, 1=all, 2=one
        self.volume: int = 85
        self.quality: int = default_quality if default_quality in (0, 1, 2, 3) else 3
        self.position_ms: int = 0
        self.duration_ms: int = 0
        self.state_time: float = time.time()
        self.queue_revision: int = 1
        self.auto_dj: bool = True
        self.last_active: float = time.time()


class WebPlayerEngine:
    DEFAULT_SESSION_KEY = "__default__"
    CLIENT_ID_RE = re.compile(r"^[A-Za-z0-9_.:-]{4,80}$")

    def __init__(self, store: NetworkLibraryStore, assets_dir: Path = DEFAULT_ASSETS):
        self.started_at = time.time()
        self.store = store
        self.assets_dir = Path(assets_dir)
        self.admin_assets_dir = ADMIN_ASSETS
        self.admin_logs = AdminLogBuffer()
        self.admin_logs.add("INFO", "server", f"流媒体服务器已启动 (dataDir={store.data_dir})")
        self.audio_cache = AudioStreamCache(store)
        self.hub = StreamingHub(store)
        self.downloads = MultiTargetDownloadManager(store, self.hub)
        self.auth = WebAuthManager(store)
        self.pair_token = store.get_kv("lan_pair_token") or secrets.token_urlsafe(24)
        store.set_kv("lan_pair_token", self.pair_token)
        self.mcp_token = store.get_kv("mcp_api_token") or self.pair_token
        store.set_kv("mcp_api_token", self.mcp_token)
        self.mcp = WebPlayerMcpHandler(self)
        self.central: CentralRelayBridge | None = None

        self.lock = threading.RLock()
        try:
            self._default_quality: int = int(store.get_kv("stream_quality", "3") or 3)
        except ValueError:
            self._default_quality = 3
        if self._default_quality not in (0, 1, 2, 3):
            self._default_quality = 3

        self._sessions: dict[str, PlayerClientSession] = {}
        self._ai_jobs: dict[str, dict] = {}
        self._lrc_candidates_cache: dict[str, dict] = {}
        self._radar_lock = threading.Lock()
        self._radar_scanning = False
        self._radar_error = ""
        self._enrich_lock = threading.Lock()
        self._enrich_stop = threading.Event()
        self._enrich_state = {
            "running": False,
            "mode": "",
            "done": 0,
            "total": 0,
            "fixed": 0,
            "failed": 0,
            "current": "",
            "startedAt": 0,
            "finishedAt": 0,
            "error": "",
        }
        self._archive_lock = threading.Lock()
        self._archive_stop = threading.Event()
        self._archive_state = {
            "running": False,
            "sourceId": "",
            "targetSourceId": "",
            "totalTracks": 0,
            "completedTracks": 0,
            "failedTracks": 0,
            "totalBytes": 0,
            "sentBytes": 0,
            "speedBps": 0,
            "currentFile": "",
            "deleteLocal": False,
            "maxMbps": 0.0,
            "startedAt": 0,
            "finishedAt": 0,
            "lastError": "",
            "errors": [],
        }

        # Initialize default headless session (used only by MCP / CentralRelayBridge)
        self._get_session_locked(self.DEFAULT_SESSION_KEY)
        self.central = CentralRelayBridge(self)
        threading.Thread(target=self._radar_scheduler_loop, name="release-radar-sched", daemon=True).start()
        threading.Thread(target=self._archive_scheduler_loop, name="archive-sched", daemon=True).start()

    @classmethod
    def make_session_key(cls, username: str = "", client_id: str = "") -> str:
        cid = (client_id or "").strip()
        uname = (username or "").strip().lower()
        if cid and cls.CLIENT_ID_RE.fullmatch(cid):
            return f"{uname or 'anon'}:{cid}"
        if uname:
            return f"{uname}:main"
        return cls.DEFAULT_SESSION_KEY

    def _get_session_locked(self, session_key: str = "") -> PlayerClientSession:
        skey = session_key or self.DEFAULT_SESSION_KEY
        ps = self._sessions.get(skey)
        if ps is not None:
            ps.last_active = time.time()
            return ps

        uname = skey.split(":", 1)[0] if ":" in skey else ""
        ps = PlayerClientSession(skey, default_quality=self._default_quality, username=uname)

        # Restore persisted queue ONLY for this exact session_key (never copy another browser's queue!)
        kv_key = f"saved_queue_v2:{skey}"
        saved_q = self.store.get_kv(kv_key, "")
        if saved_q:
            try:
                sq = json.loads(saved_q)
                q_items = sq.get("tracks") or sq.get("ids") or []
                restored = []
                for item in q_items[:500]:
                    tid = item.get("id") if isinstance(item, dict) else item
                    tid_int = int(tid)
                    if tid_int < 0:
                        rt = self.store.get_remote_track(tid_int)
                        if rt:
                            restored.append(rt)
                    elif isinstance(item, dict) and item.get("title"):
                        plat, _ = classify_online_track_id(tid_int)
                        tr = dict(item)
                        tr["id"] = tid_int
                        tr["kind"] = tr.get("kind") or plat
                        tr["isLocal"] = False
                        tr["streamUrl"] = f"/api/stream/{tid_int}"
                        restored.append(tr)
                if restored:
                    ps.queue = restored
                    ps.index = max(0, min(int(sq.get("index", 0)), len(restored) - 1))
                    ps.volume = max(0, min(100, int(sq.get("volume", 85))))
                    ps.repeat = int(sq.get("repeat", 0)) % 3
                    ps.shuffle = bool(sq.get("shuffle", False))
                    q_saved = int(sq.get("quality", self._default_quality))
                    if q_saved in (0, 1, 2, 3):
                        ps.quality = q_saved
                    cur = ps.queue[ps.index]
                    ps.duration_ms = int(cur.get("duration") or 0) * 1000
            except Exception:
                pass

        # Prune oldest in-memory sessions if > 64 concurrent browsers
        if len(self._sessions) >= 64:
            oldest_k = min(
                (k for k in self._sessions if k != self.DEFAULT_SESSION_KEY),
                key=lambda k: self._sessions[k].last_active,
                default=None,
            )
            if oldest_k:
                self._sessions.pop(oldest_k, None)

        self._sessions[skey] = ps
        return ps

    # Backwards-compatible default-session properties for MCP & tests
    @property
    def queue(self) -> list[dict]:
        return self._get_session_locked(self.DEFAULT_SESSION_KEY).queue

    @property
    def index(self) -> int:
        return self._get_session_locked(self.DEFAULT_SESSION_KEY).index

    @property
    def playing(self) -> bool:
        return self._get_session_locked(self.DEFAULT_SESSION_KEY).playing

    @property
    def volume(self) -> int:
        return self._get_session_locked(self.DEFAULT_SESSION_KEY).volume

    @property
    def quality(self) -> int:
        return self._get_session_locked(self.DEFAULT_SESSION_KEY).quality

    def _persist_queue_locked(self, ps: PlayerClientSession | None = None):
        target = ps or self._get_session_locked(self.DEFAULT_SESSION_KEY)
        try:
            keep_keys = ("id", "kind", "source", "title", "artist", "album", "cover", "duration", "lossless", "qualityLabel")
            payload = {
                "ids": [t["id"] for t in target.queue[:500] if "id" in t],
                "tracks": [{k: t[k] for k in keep_keys if k in t} for t in target.queue[:300] if "id" in t],
                "index": target.index,
                "volume": target.volume,
                "repeat": target.repeat,
                "shuffle": target.shuffle,
                "quality": target.quality,
            }
            self.store.set_kv(
                f"saved_queue_v2:{target.session_key}",
                json.dumps(payload, ensure_ascii=False, separators=(",", ":")),
            )
        except Exception:
            pass

    def current_position_ms_locked(self, ps: PlayerClientSession | None = None) -> int:
        target = ps or self._get_session_locked(self.DEFAULT_SESSION_KEY)
        if not target.playing:
            return target.position_ms
        elapsed = max(0, int((time.time() - target.state_time) * 1000))
        pos = target.position_ms + elapsed
        if target.duration_ms > 0 and pos > target.duration_ms:
            return target.duration_ms
        return pos

    def _attach_audiophile_meta(self, track: dict | None) -> dict | None:
        if not isinstance(track, dict):
            return track
        try:
            tid = int(track.get("id") or 0)
        except Exception:
            return track
        if tid >= 0:
            return track
        rec = self.store.get_track_record(tid)
        if not rec:
            return track
        meta = rec.get("meta") or {}
        extra = {}
        for k in ("rgTrackGain", "rgAlbumGain", "rgTrackPeak", "rgAlbumPeak", "lufs", "truePeakDb", "dr", "losslessCheck"):
            if meta.get(k) is not None:
                extra[k] = meta[k]
        if not extra:
            return track
        return {**track, **extra}

    def build_state(self, slim: bool = True, session_key: str = "", username: str = "") -> dict:
        with self.lock:
            ps = self._get_session_locked(session_key)
            now_track = self._attach_audiophile_meta(ps.queue[ps.index] if (0 <= ps.index < len(ps.queue)) else None)
            next_track = self._attach_audiophile_meta(self._peek_next_track_locked(ps))
            pos_ms = self.current_position_ms_locked(ps)
            dur_ms = ps.duration_ms or (int(now_track.get("duration") or 0) * 1000 if now_track else 0)
            summary = self.store.mirror.summary(DEVICE_ID) or {"tracks": 0, "albums": 0}
            eff_user = username or ps.username or ""
            role = self.auth.get_user_role(eff_user) if eff_user else "user"
            perms = self.auth.get_user_permissions(eff_user, role=role) if eff_user else self.auth.default_permissions(False)
            out = {
                "webPlayer": True,
                "username": eff_user,
                "role": role,
                "isAdmin": role == "admin",
                "permissions": perms,
                "clientSession": ps.session_key,
                "deviceName": f"👤 {eff_user} · 独立播放端" if eff_user else "本机无损直放",
                "playing": ps.playing,
                "loading": False,
                "shuffle": ps.shuffle,
                "repeat": ps.repeat,
                "volume": ps.volume,
                "position": pos_ms,
                "duration": dur_ms,
                "speed": 1,
                "autoDj": ps.auto_dj,
                "quality": ps.quality,
                "requestedQuality": "HI_RES_LOSSLESS" if ps.quality == 3 else ("LOSSLESS" if ps.quality == 0 else "HIGH"),
                "actualLevel": (now_track.get("audioBadge") or now_track.get("audioFormat") or "无损直通") if now_track else "无损直通",
                "audioSummary": (now_track.get("audioSummary") or "") if now_track else "",
                "revision": ps.queue_revision,
                "queueRevision": ps.queue_revision,
                "filesRevision": str(self.store.files_revision),
                "rawIndex": ps.index,
                "queueTotal": len(ps.queue),
                "nowPlaying": now_track,
                "nextTrack": next_track,
                "scanStatus": dict(self.store.scan_status),
                "librarySummary": summary,
                "sourcesCount": sum(1 for s in self.store.list_sources() if s["enabled"]),
                "downloadsActive": self.downloads.has_active(),
                "downloadsRevision": str(self.downloads.revision),
                "streamingStatus": self.hub.status_summary(),
                "centralRelay": self.central.status() if self.central else None,
            }
            if slim:
                out["slim"] = True
                out["index"] = 0 if now_track else -1
                out["queue"] = [now_track] if now_track else []
                out["queueOffset"] = max(0, ps.index)
            else:
                offset = max(0, min(ps.index - 20, max(0, len(ps.queue) - 100))) if ps.index >= 0 else 0
                slice_items = ps.queue[offset:offset + 100]
                out["slim"] = False
                out["queueOffset"] = offset
                out["queue"] = slice_items
                out["index"] = (ps.index - offset) if (offset <= ps.index < offset + len(slice_items)) else -1
            return out

    def _peek_next_track_locked(self, ps: PlayerClientSession | None = None) -> dict | None:
        target = ps or self._get_session_locked(self.DEFAULT_SESSION_KEY)
        if not target.queue or target.index < 0:
            return None
        if target.repeat == 2:
            return target.queue[target.index]
        nxt = target.index + 1
        if nxt < len(target.queue):
            return target.queue[nxt]
        if target.repeat == 1:
            return target.queue[0]
        return None

    def _hydrate_track(self, item) -> dict | None:
        tid = item.get("id") if isinstance(item, dict) else item
        try:
            tid_int = int(tid)
        except (TypeError, ValueError):
            return None
        if tid_int < 0:
            rt = self.store.get_remote_track(tid_int)
            if rt:
                rt = dict(rt)
                rt["isLocal"] = True
                rt["streamUrl"] = f"/api/stream/{tid_int}"
                return rt
            if isinstance(item, dict) and item.get("title"):
                fallback = dict(item)
                fallback["id"] = tid_int
                fallback["isLocal"] = True
                fallback["streamUrl"] = f"/api/stream/{tid_int}"
                return fallback
            return None

        if tid_int > 0:
            plat, _ = classify_online_track_id(tid_int)
            plat_source = "网易云" if plat == "netease" else ("Qobuz" if plat == "qobuz" else "TIDAL")
            if isinstance(item, dict) and item.get("title"):
                online = dict(item)
                online["id"] = tid_int
                online["kind"] = online.get("kind") or plat
                online["source"] = online.get("source") or plat_source
                online["isLocal"] = False
                online["streamUrl"] = f"/api/stream/{tid_int}"
                return online
            try:
                if plat == "tidal":
                    return self.hub.tidal_track_info(tid_int)
                if plat == "qobuz":
                    return self.hub.qobuz_track_info(tid_int)
            except Exception:
                pass
            return {
                "id": tid_int,
                "kind": plat,
                "source": plat_source,
                "isLocal": False,
                "title": f"{plat_source} 曲目 {tid_int}",
                "streamUrl": f"/api/stream/{tid_int}",
            }
        return None

    def _select_index_locked(self, idx: int, play: bool = True, ps: PlayerClientSession | None = None):
        target = ps or self._get_session_locked(self.DEFAULT_SESSION_KEY)
        if not target.queue:
            target.index = -1
            target.playing = False
            target.position_ms = 0
            target.duration_ms = 0
            return
        target.index = max(0, min(idx, len(target.queue) - 1))
        cur = target.queue[target.index]
        target.position_ms = 0
        target.duration_ms = int(cur.get("duration") or 0) * 1000
        target.state_time = time.time()
        target.playing = play
        self.store.record_play(cur["id"])
        self._persist_queue_locked(target)

    def export_mobile_library(self, known_rev: str = "") -> dict:
        entry = self.store.mirror._load(DEVICE_ID)
        sources = self.store.list_sources(redact_secrets=True)
        std_sources = [s["name"] for s in sources if s["enabled"] and s["libraryType"] != "classical"]
        cls_sources = [s["name"] for s in sources if s["enabled"] and s["libraryType"] == "classical"]
        if not entry:
            return {
                "revision": "empty",
                "standardSources": len(std_sources),
                "classicalSources": len(cls_sources),
                "tracks": [],
                "playlists": {},
            }
        rev = str(entry["rev"])
        if known_rev and known_rev == rev:
            return {
                "upToDate": True,
                "revision": rev,
                "standardSources": len(std_sources),
                "classicalSources": len(cls_sources),
            }
        from library_mirror import _album_artwork_token
        art_secret = entry["art_secret"]
        tracks_out = []
        for t in entry["tracks"]:
            tok = _album_artwork_token(art_secret, t)
            item = {
                "id": t["id"],
                "title": t["title"],
                "artist": t["artist"],
                "album": t["album"],
                "cover": f"/artwork/m/{tok}.jpg",
                "duration": t["duration"],
                "lossless": bool(t["lossless"]),
                "classical": t.get("classical") == 1,
            }
            if t.get("albumArtist"):
                item["album_artist"] = t["albumArtist"]
            if t.get("genre"):
                item["genre"] = t["genre"]
            if t.get("country"):
                item["country"] = t["country"]
            if t.get("year"):
                item["year"] = t["year"]
            if t.get("trackNumber", 0) > 0:
                item["track_number"] = str(t["trackNumber"])
            if t.get("discNumber", 0) > 0:
                item["disc_number"] = str(t["discNumber"])
            if t.get("audioFormat"):
                item["codec"] = t["audioFormat"]
            if t.get("sampleRate", 0) > 0:
                item["sampleRate"] = t["sampleRate"]
            if t.get("bitDepth", 0) > 0:
                item["bitDepth"] = t["bitDepth"]
            if t.get("bitrate", 0) > 0:
                item["bitrate"] = t["bitrate"]
            if t.get("lyrics") and t.get("lyrics") != "none":
                item["hasLyrics"] = True
            for k_src, k_dst in (
                ("composer", "composer"),
                ("work", "work"),
                ("part", "part"),
                ("conductor", "conductor"),
                ("ensemble", "ensemble"),
                ("discSubtitle", "disc_subtitle"),
            ):
                if t.get(k_src):
                    item[k_dst] = t[k_src]
            tracks_out.append(item)
        return {
            "revision": rev,
            "standardSources": len(std_sources),
            "classicalSources": len(cls_sources),
            "tracks": tracks_out,
            "playlists": entry["playlists"],
        }

    # ─── Admin Dashboard Overview & Actions ───────────────────────────────

    @staticmethod
    def _dir_stats(directory: Path) -> dict:
        count = 0
        total = 0
        if directory.is_dir():
            try:
                for p in directory.rglob("*"):
                    if p.is_file() and not p.name.endswith((".part", ".tmp")):
                        try:
                            total += p.stat().st_size
                            count += 1
                        except OSError:
                            pass
            except OSError:
                pass
        return {"files": count, "bytes": total, "dir": str(directory)}

    def _storage_breakdown(self) -> dict:
        ddir = self.store.data_dir
        audio = self.audio_cache.stats()
        ext_art = self._dir_stats(ddir / "ext_art_cache")
        mirror_art = self._dir_stats(ddir / "mirror_artwork")
        staging = self._dir_stats(ddir / "dl_staging")
        db_bytes = 0
        db_files = 0
        try:
            for p in ddir.glob("*.sqlite3*"):
                if p.is_file():
                    db_bytes += p.stat().st_size
                    db_files += 1
        except OSError:
            pass
        return {
            "audioCache": audio,
            "extArtCache": ext_art,
            "mirrorArt": mirror_art,
            "dlStaging": staging,
            "databases": {"files": db_files, "bytes": db_bytes},
            "totalBytes": audio["bytes"] + ext_art["bytes"] + mirror_art["bytes"] + staging["bytes"] + db_bytes,
        }

    def _admin_library_stats(self) -> dict:
        from library_mirror import _infer_region

        formats: dict[str, int] = {}
        genres: dict[str, int] = {}
        countries: dict[str, int] = {}
        tiers = {"hiRes": 0, "cd": 0, "other": 0}
        missing_lyrics = 0
        enriched_count = 0
        total_tracks = 0
        total_bytes = 0
        with self.store.lock:
            rows = self.store.conn.execute(
                "SELECT file_name, file_size, lrc_rel_path, tags_enriched, meta_json FROM source_tracks"
            ).fetchall()
        for r in rows:
            total_tracks += 1
            total_bytes += int(r["file_size"] or 0)
            if int(r["tags_enriched"] or 0):
                enriched_count += 1
            try:
                meta = json.loads(r["meta_json"] or "{}")
            except Exception:
                meta = {}
            fmt = str(meta.get("audioFormat") or os.path.splitext(str(r["file_name"] or ""))[1].lstrip(".") or "UNKNOWN").upper()
            formats[fmt] = formats.get(fmt, 0) + 1
            g = str(meta.get("genre") or "").strip()
            if g:
                genres[g] = genres.get(g, 0) + 1
            reg = str(meta.get("country") or "").strip() or _infer_region(meta)
            if reg:
                countries[reg] = countries.get(reg, 0) + 1
            sr = int(meta.get("sampleRate") or 0)
            bd = int(meta.get("bitDepth") or 0)
            if sr > 48000 or bd > 16 or fmt in ("DSD", "DSF", "DFF"):
                tiers["hiRes"] += 1
            elif sr >= 44100 or fmt in ("FLAC", "ALAC", "WAV", "APE", "WV"):
                tiers["cd"] += 1
            else:
                tiers["other"] += 1
            has_lrc = bool(r["lrc_rel_path"]) or (meta.get("lyrics") and meta.get("lyrics") != "none")
            if not has_lrc:
                missing_lyrics += 1
        fmt_list = [{"format": k, "count": v} for k, v in sorted(formats.items(), key=lambda x: -x[1])]
        genre_list = [{"genre": k, "count": v} for k, v in sorted(genres.items(), key=lambda x: (-x[1], x[0].lower()))[:80]]
        country_list = [{"country": k, "count": v} for k, v in sorted(countries.items(), key=lambda x: (-x[1], x[0].lower()))[:40]]
        return {
            "totalTracks": total_tracks,
            "totalBytes": total_bytes,
            "enrichedCount": enriched_count,
            "missingLyrics": missing_lyrics,
            "tiers": tiers,
            "formats": fmt_list,
            "genres": genre_list,
            "countries": country_list,
        }

    def _admin_library_tracks(self, body: dict) -> dict:
        from library_mirror import _infer_region

        q = str(body.get("query") or "").strip().lower()
        source_id = str(body.get("sourceId") or "").strip()
        lib_type = str(body.get("libraryType") or "").strip().lower()
        fmt_filter = str(body.get("format") or "").strip().upper()
        genre_filter = str(body.get("genre") or "").strip()
        country_filter = str(body.get("country") or "").strip()
        missing_lyrics_only = bool(body.get("missingLyrics", False))
        offset = max(0, int(body.get("offset", 0) or 0))
        limit = max(1, min(200, int(body.get("limit", 50) or 50)))

        with self.store.lock:
            src_map = {
                str(r["id"]): {"name": str(r["name"]), "libraryType": str(r["library_type"])}
                for r in self.store.conn.execute("SELECT id, name, library_type FROM sources").fetchall()
            }
            if source_id:
                rows = self.store.conn.execute(
                    """SELECT id, source_id, rel_path, file_name, file_size, lrc_rel_path,
                              tags_enriched, favorite, meta_json
                       FROM source_tracks WHERE source_id=? ORDER BY ord ASC""",
                    (source_id,),
                ).fetchall()
            else:
                rows = self.store.conn.execute(
                    """SELECT id, source_id, rel_path, file_name, file_size, lrc_rel_path,
                              tags_enriched, favorite, meta_json
                       FROM source_tracks ORDER BY source_id ASC, ord ASC"""
                ).fetchall()

        matched = []
        g_low = genre_filter.lower()
        c_low = country_filter.lower()
        for r in rows:
            sid = str(r["source_id"])
            sinfo = src_map.get(sid, {"name": sid, "libraryType": "standard"})
            if lib_type in ("standard", "classical") and sinfo["libraryType"] != lib_type:
                continue
            try:
                meta = json.loads(r["meta_json"] or "{}")
            except Exception:
                meta = {}
            has_lrc = bool(r["lrc_rel_path"]) or (meta.get("lyrics") and meta.get("lyrics") != "none")
            if missing_lyrics_only and has_lrc:
                continue
            fmt = str(meta.get("audioFormat") or os.path.splitext(str(r["file_name"] or ""))[1].lstrip(".") or "").upper()
            if fmt_filter and fmt != fmt_filter:
                continue
            title = str(meta.get("title") or r["file_name"] or "")
            artist = str(meta.get("artist") or "")
            album = str(meta.get("album") or "")
            genre = str(meta.get("genre") or "")
            explicit_country = str(meta.get("country") or "").strip()
            region = explicit_country or _infer_region(meta)
            composer = str(meta.get("composer") or "")
            work = str(meta.get("work") or "")
            if genre_filter:
                if genre_filter == "__empty__":
                    if genre.strip():
                        continue
                elif genre.strip().lower() != g_low:
                    continue
            if country_filter and region.strip().lower() != c_low:
                continue
            if q:
                hay = f"{title} {artist} {album} {genre} {region} {composer} {work} {r['rel_path']}".lower()
                if q not in hay:
                    continue
            matched.append({
                "id": int(r["id"]),
                "sourceId": sid,
                "sourceName": sinfo["name"],
                "libraryType": sinfo["libraryType"],
                "relPath": str(r["rel_path"]),
                "fileName": str(r["file_name"]),
                "fileSize": int(r["file_size"] or 0),
                "hasLyrics": bool(has_lrc),
                "tagsEnriched": bool(r["tags_enriched"]),
                "favorite": bool(r["favorite"]),
                "title": title,
                "artist": artist,
                "album": album,
                "albumArtist": str(meta.get("albumArtist") or ""),
                "genre": genre,
                "country": explicit_country,
                "region": region,
                "year": str(meta.get("year") or ""),
                "duration": int(meta.get("duration") or 0),
                "audioFormat": fmt,
                "sampleRate": int(meta.get("sampleRate") or 0),
                "bitDepth": int(meta.get("bitDepth") or 0),
                "composer": composer,
                "work": work,
                "part": str(meta.get("part") or ""),
                "conductor": str(meta.get("conductor") or ""),
                "ensemble": str(meta.get("ensemble") or ""),
                "lufs": meta.get("lufs"),
                "dr": meta.get("dr"),
                "rgTrackGain": meta.get("rgTrackGain"),
                "losslessCheck": meta.get("losslessCheck"),
            })

        total = len(matched)
        page = matched[offset:offset + limit]
        return {"tracks": page, "total": total, "offset": offset, "limit": limit}

    def _admin_edit_track(self, body: dict, actor: str = "") -> dict:
        tid = int(body.get("id") or 0)
        if not tid:
            raise APIError(400, "缺少曲目 ID")
        editable = ("title", "artist", "album", "albumArtist", "genre", "country", "year", "composer", "work", "part", "conductor", "ensemble")
        with self.store.lock:
            row = self.store.conn.execute("SELECT meta_json FROM source_tracks WHERE id=?", (tid,)).fetchone()
            if not row:
                raise APIError(404, "找不到该曲目")
            meta = json.loads(row["meta_json"] or "{}")
            for field in editable:
                if field in body and body[field] is not None:
                    meta[field] = str(body[field]).strip()
            with self.store.conn:
                self.store.conn.execute(
                    "UPDATE source_tracks SET meta_json=?, tags_enriched=1 WHERE id=?",
                    (json.dumps(meta, ensure_ascii=False, separators=(",", ":")), tid),
                )
        self.store._sync_mirror_from_db()
        self.admin_logs.add("INFO", "library", f"编辑曲目元数据 #{tid}: {meta.get('title') or ''}", actor=actor)
        return {"ok": True, "id": tid, "meta": meta}

    def _admin_batch_meta(self, body: dict, actor: str = "") -> dict:
        raw_ids = body.get("ids") or []
        clean_ids: list[int] = []
        for x in raw_ids:
            try:
                clean_ids.append(int(x))
            except (TypeError, ValueError):
                pass
        if not clean_ids:
            raise APIError(400, "未选择要修改的曲目")
        updates: dict[str, str] = {}
        for field in ("genre", "country"):
            if field in body and body[field] is not None:
                updates[field] = str(body[field]).strip()[:64]
        if not updates:
            raise APIError(400, "请指定要批量更新的流派或国家/地区")
        updated = 0
        with self.store.lock:
            placeholders = ",".join("?" for _ in clean_ids)
            rows = self.store.conn.execute(
                f"SELECT id, meta_json FROM source_tracks WHERE id IN ({placeholders})",
                clean_ids,
            ).fetchall()
            with self.store.conn:
                for r in rows:
                    try:
                        meta = json.loads(r["meta_json"] or "{}")
                    except Exception:
                        meta = {}
                    for k, v in updates.items():
                        meta[k] = v
                    self.store.conn.execute(
                        "UPDATE source_tracks SET meta_json=?, tags_enriched=1 WHERE id=?",
                        (json.dumps(meta, ensure_ascii=False, separators=(",", ":")), int(r["id"])),
                    )
                    updated += 1
        if updated:
            self.store._sync_mirror_from_db()
            self.admin_logs.add(
                "INFO",
                "library",
                f"批量更新 {updated} 首曲目元数据: {json.dumps(updates, ensure_ascii=False)}",
                actor=actor,
            )
        return {"ok": True, "updated": updated, "updates": updates}

    def _admin_delete_tracks(self, ids: list, actor: str = "") -> dict:
        clean_ids = []
        for x in ids or []:
            try:
                clean_ids.append(int(x))
            except (TypeError, ValueError):
                pass
        if not clean_ids:
            raise APIError(400, "未选择要移除的曲目")
        with self.store.lock:
            with self.store.conn:
                placeholders = ",".join("?" for _ in clean_ids)
                cur = self.store.conn.execute(f"DELETE FROM source_tracks WHERE id IN ({placeholders})", clean_ids)
                removed = cur.rowcount
        self.store._sync_mirror_from_db()
        self.admin_logs.add("WARN", "library", f"从索引库移除了 {removed} 首曲目记录", actor=actor)
        return {"ok": True, "removed": removed}

    def _verify_tracks_lossless(self, ids: list, actor: str = "") -> dict:
        clean_ids: list[int] = []
        for x in (ids or [])[:10]:
            try:
                clean_ids.append(int(x))
            except (TypeError, ValueError):
                pass
        if not clean_ids:
            raise APIError(400, "请选择要校验的曲目")
        results = []
        for tid in clean_ids:
            rec = self.store.get_track_record(tid)
            if not rec:
                results.append({"id": tid, "ok": False, "error": "曲目不存在"})
                continue
            meta = dict(rec.get("meta") or {})
            ext = os.path.splitext(rec.get("file_name") or "")[1].lower() or ".flac"
            tmp_file = None
            analyze_path = ""
            try:
                drv = self.store.get_driver(rec["source_id"])
                if hasattr(drv, "_target"):
                    cand = drv._target(rec["rel_path"])
                    if cand.is_file():
                        analyze_path = str(cand)
                if not analyze_path:
                    # Reuse cached original file if present in audio_cache
                    for cpath in self.cache_dir.glob(f"{tid}_*"):
                        if cpath.is_file() and cpath.stat().st_size > 8192 and not cpath.name.endswith(".aac"):
                            analyze_path = str(cpath)
                            break
                if not analyze_path:
                    # Stream track from WebDAV / SMB into temporary file (cap at 64 MB for fast check)
                    status, _hdrs, chunks = drv.open_stream(rec["rel_path"], None, known_size=int(rec.get("file_size") or 0))
                    if status not in (200, 206):
                        raise IOError(f"读取音频流失败 (HTTP {status})")
                    fd, tmp_path = tempfile.mkstemp(prefix="lr_verify_", suffix=ext)
                    tmp_file = tmp_path
                    written = 0
                    max_bytes = 64 * 1024 * 1024
                    with os.fdopen(fd, "wb") as wf:
                        for ch in chunks:
                            if not ch:
                                continue
                            wf.write(ch)
                            written += len(ch)
                            if written >= max_bytes:
                                break
                    analyze_path = tmp_path

                integrity = audio_probe.analyze_audio_integrity(
                    analyze_path,
                    sample_rate=int(meta.get("sampleRate") or 0),
                    bit_depth=int(meta.get("bitDepth") or 0),
                    duration=float(meta.get("duration") or 0),
                    audio_format=str(meta.get("audioFormat") or ext.lstrip(".").upper()),
                )
                if not integrity or not integrity.get("losslessCheck"):
                    raise RuntimeError("无法解析音频频谱信息")

                meta["losslessCheck"] = integrity["losslessCheck"]
                for rk in ("lufs", "truePeakDb", "dr"):
                    if integrity.get(rk) is not None:
                        meta[rk] = integrity[rk]
                for rk in ("rgTrackGain", "rgTrackPeak"):
                    if rk not in meta and integrity.get(rk) is not None:
                        meta[rk] = integrity[rk]

                with self.store.lock, self.store.conn:
                    self.store.conn.execute(
                        "UPDATE source_tracks SET meta_json = ? WHERE id = ?",
                        (json.dumps(meta, ensure_ascii=False, separators=(",", ":")), tid),
                    )
                results.append({
                    "id": tid,
                    "ok": True,
                    "title": meta.get("title") or rec.get("file_name") or "",
                    "losslessCheck": integrity["losslessCheck"],
                    "lufs": meta.get("lufs"),
                    "dr": meta.get("dr"),
                    "rgTrackGain": meta.get("rgTrackGain"),
                })
            except Exception as err:
                results.append({"id": tid, "ok": False, "error": str(err)})
            finally:
                if tmp_file:
                    try:
                        os.unlink(tmp_file)
                    except OSError:
                        pass
        ok_cnt = sum(1 for r in results if r.get("ok"))
        if ok_cnt:
            self.admin_logs.add("INFO", "library", f"无损频谱验真完成：{ok_cnt}/{len(results)} 首", actor=actor)
        return {"ok": True, "results": results, "verified": ok_cnt}

    # ─── New Release Radar (Qobuz / TIDAL) ────────────────────────────────

    def _radar_load_config(self) -> dict:
        raw = self.store.get_kv("release_radar_config_v1", "")
        try:
            cfg = json.loads(raw) if raw else {}
        except Exception:
            cfg = {}
        wl = [str(x).strip() for x in (cfg.get("watchlist") or []) if str(x).strip()][:40]
        hours = int(cfg.get("autoScanHours", 24) or 0)
        return {"watchlist": wl, "autoScanHours": max(0, min(168, hours))}

    def _radar_top_library_artists(self, limit: int = 8) -> list[str]:
        skip = {"various artists", "various", "unknown artist", "未知艺人", "群星", "合辑", ""}
        counts: dict[str, int] = {}
        try:
            with self.store.lock:
                rows = self.store.conn.execute(
                    """SELECT st.favorite, st.meta_json, rp.played_at
                       FROM source_tracks st
                       JOIN sources s ON s.id = st.source_id
                       LEFT JOIN recent_plays rp ON rp.track_id = st.id
                       WHERE s.enabled = 1"""
                ).fetchall()
            for r in rows:
                try:
                    meta = json.loads(r["meta_json"] or "{}")
                except Exception:
                    continue
                cand = str(meta.get("albumArtist") or meta.get("artist") or "").strip()
                if not cand:
                    continue
                first = re.split(r"\s*(?:~|;|；|、|/|\bfeat\.?|\bft\.)\s*", cand, maxsplit=1, flags=re.I)[0].strip()
                if not first or first.lower() in skip or len(first) < 2:
                    continue
                weight = 1 + (4 if r["favorite"] else 0) + (3 if r["played_at"] else 0)
                counts[first] = counts.get(first, 0) + weight
        except Exception:
            pass
        ranked = sorted(counts.items(), key=lambda kv: (-kv[1], kv[0].lower()))
        return [name for name, _ in ranked[:limit]]

    def _get_release_radar(self) -> dict:
        cfg = self._radar_load_config()
        raw = self.store.get_kv("release_radar_v1", "")
        try:
            data = json.loads(raw) if raw else {}
        except Exception:
            data = {}
        return {
            "items": data.get("items") or [],
            "artists": data.get("artists") or [],
            "scannedAt": int(data.get("scannedAt") or 0),
            "watchlist": cfg["watchlist"],
            "autoArtists": self._radar_top_library_artists(8),
            "autoScanHours": cfg["autoScanHours"],
            "scanning": self._radar_scanning,
            "error": self._radar_error,
        }

    def _save_release_radar_config(self, watchlist=None, auto_scan_hours=None, actor: str = "") -> dict:
        cur = self._radar_load_config()
        if isinstance(watchlist, list):
            cur["watchlist"] = [str(x).strip() for x in watchlist if str(x).strip()][:40]
        if auto_scan_hours is not None:
            try:
                cur["autoScanHours"] = max(0, min(168, int(auto_scan_hours)))
            except Exception:
                pass
        self.store.set_kv("release_radar_config_v1", json.dumps(cur, ensure_ascii=False))
        self.admin_logs.add("INFO", "radar", f"更新新碟雷达关注列表（{len(cur['watchlist'])} 项，周期 {cur['autoScanHours']}h）", actor=actor)
        return self._get_release_radar()

    def _run_release_radar_scan_sync(self, custom_artists: list[str] | None = None, actor: str = "") -> dict:
        with self._radar_lock:
            if self._radar_scanning:
                return self._get_release_radar()
            self._radar_scanning = True
            self._radar_error = ""
        try:
            cfg = self._radar_load_config()
            seeds: list[str] = []
            seen_seed: set[str] = set()
            source_list = (
                [str(x).strip() for x in custom_artists if str(x).strip()]
                if isinstance(custom_artists, list) and custom_artists
                else (cfg["watchlist"] + self._radar_top_library_artists(8))
            )
            for name in source_list:
                low = name.lower()
                if low not in seen_seed:
                    seen_seed.add(low)
                    seeds.append(name)
                if len(seeds) >= 10:
                    break

            # Build normalized existing library album keys so we only surface NEW albums
            existing_albums: set[str] = set()
            with self.store.lock:
                for row in self.store.conn.execute("SELECT meta_json FROM source_tracks").fetchall():
                    try:
                        m = json.loads(row["meta_json"] or "{}")
                        alb = re.sub(r"[^a-z0-9\u4e00-\u9fff]+", "", str(m.get("album") or "").lower())
                        if len(alb) >= 3:
                            existing_albums.add(alb)
                    except Exception:
                        pass

            stm = self.hub.status_summary()
            use_qobuz = bool(stm.get("qobuz", {}).get("loggedIn") or stm.get("qobuz", {}).get("activeCount", 0) > 0)
            use_tidal = bool(stm.get("tidal", {}).get("loggedIn"))
            cur_year = time.gmtime().tm_year
            min_year = cur_year - 2
            found: list[dict] = []
            seen_keys: set[str] = set()

            for artist_q in seeds:
                candidates: list[tuple[str, dict]] = []
                if use_qobuz:
                    try:
                        for col in (self.hub.qobuz_collections("ALBUM", artist_q, 0) or [])[:8]:
                            candidates.append(("qobuz", col))
                    except Exception:
                        pass
                if use_tidal:
                    try:
                        for col in (self.hub.tidal_collections("ALBUM", artist_q, 0) or [])[:8]:
                            candidates.append(("tidal", col))
                    except Exception:
                        pass

                for plat, col in candidates:
                    title = str(col.get("title") or col.get("name") or "").strip()
                    artist = str(col.get("artist") or artist_q).strip()
                    cid = str(col.get("id") or "").strip()
                    if not title or not cid:
                        continue
                    # Ensure relevance to searched artist/label
                    norm_q = artist_q.lower()
                    if norm_q not in artist.lower() and norm_q not in title.lower():
                        continue
                    norm_alb = re.sub(r"[^a-z0-9\u4e00-\u9fff]+", "", title.lower())
                    if norm_alb and norm_alb in existing_albums:
                        continue
                    yr_raw = str(col.get("year") or col.get("releaseDate") or "")
                    m_yr = re.search(r"(19|20)\d{2}", yr_raw)
                    yr_num = int(m_yr.group(0)) if m_yr else 0
                    if yr_num and yr_num < min_year:
                        continue
                    dedup_key = f"{plat}:{cid}"
                    title_key = f"t:{norm_alb}:{artist.lower()[:24]}"
                    if dedup_key in seen_keys or title_key in seen_keys:
                        continue
                    seen_keys.add(dedup_key)
                    seen_keys.add(title_key)
                    found.append({
                        "id": cid,
                        "source": plat,
                        "title": title,
                        "artist": artist,
                        "year": str(yr_num) if yr_num else yr_raw[:10],
                        "yearNum": yr_num,
                        "tracks": int(col.get("tracks") or 0),
                        "cover": str(col.get("cover") or ""),
                        "matchedArtist": artist_q,
                    })

            found.sort(key=lambda x: (-int(x.get("yearNum") or 0), x.get("artist", "").lower(), x.get("title", "").lower()))
            payload = {
                "items": found[:60],
                "artists": seeds,
                "scannedAt": int(time.time()),
            }
            self.store.set_kv("release_radar_v1", json.dumps(payload, ensure_ascii=False, separators=(",", ":")))
            self.admin_logs.add("INFO", "radar", f"新碟雷达扫描完成：检索 {len(seeds)} 位艺人/厂牌，发现 {len(payload['items'])} 张库外新碟", actor=actor)
        except Exception as err:
            self._radar_error = str(err)
        finally:
            with self._radar_lock:
                self._radar_scanning = False
        return self._get_release_radar()

    def _trigger_release_radar_scan(self, custom_artists=None, sync: bool = False, actor: str = "") -> dict:
        if sync:
            return self._run_release_radar_scan_sync(custom_artists=custom_artists, actor=actor)
        if not self._radar_scanning:
            threading.Thread(
                target=self._run_release_radar_scan_sync,
                args=(custom_artists, actor),
                name="release-radar-scan",
                daemon=True,
            ).start()
        res = self._get_release_radar()
        res["scanning"] = True
        return res

    def _radar_scheduler_loop(self):
        # Wait 90s after boot, then periodically check if scheduled auto-scan is due
        time.sleep(90)
        while True:
            try:
                cfg = self._radar_load_config()
                hours = int(cfg.get("autoScanHours") or 0)
                if hours > 0:
                    cur = self._get_release_radar()
                    age = time.time() - int(cur.get("scannedAt") or 0)
                    if age >= hours * 3600:
                        stm = self.hub.status_summary()
                        if stm.get("qobuz", {}).get("loggedIn") or stm.get("tidal", {}).get("loggedIn"):
                            self._run_release_radar_scan_sync(actor="scheduler")
            except Exception:
                pass
            time.sleep(3600)

    # ─── 10-Band PEQ Cloud Profile (#5) ───────────────────────────────────

    PEQ_FREQS = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]
    PEQ_PRESETS = [
        {
            "id": "flat",
            "name": "原音直通 (Flat)",
            "desc": "零染色直出，适合参考级监听与母带试听",
            "preampDb": 0.0,
            "gains": [0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
        },
        {
            "id": "harman_iem",
            "name": "Harman 2019 入耳 (IEM)",
            "desc": "适度极低频下潜与 3kHz 人声自然聚焦",
            "preampDb": -3.0,
            "gains": [2.8, 2.2, 0.8, -0.5, -0.4, 0.5, 1.8, 2.2, 0.5, -0.8],
        },
        {
            "id": "harman_oe",
            "name": "Harman 头戴发烧 (Over-Ear)",
            "desc": "宽厚低频骨架 + 清澈空气感延伸",
            "preampDb": -2.5,
            "gains": [2.5, 2.0, 0.5, -0.6, 0.0, 0.6, 1.4, 1.2, 0.8, 0.5],
        },
        {
            "id": "classical_hall",
            "name": "古典音乐厅 (Symphony)",
            "desc": "大提琴/低音提琴厚度与小提琴高频空气泛音",
            "preampDb": -2.0,
            "gains": [1.5, 1.2, 0.4, -0.3, 0.0, 0.4, 0.8, 1.4, 2.0, 1.8],
        },
        {
            "id": "vocal_warm",
            "name": "人声温润 (Vocal Warmth)",
            "desc": "中频密度增强，适度柔化 4-8kHz 齿音",
            "preampDb": -2.0,
            "gains": [0.5, 1.0, 1.4, 1.2, 0.8, 1.5, 1.8, -1.0, -1.2, 0.4],
        },
        {
            "id": "bass_punch",
            "name": "低频氛围 (Deep Bass)",
            "desc": "31-125Hz 弹性低频增强，流行/爵士/电音",
            "preampDb": -4.0,
            "gains": [4.0, 3.5, 2.0, 0.4, -0.5, 0.0, 0.6, 1.0, 0.8, 0.5],
        },
        {
            "id": "shanling_m7",
            "name": "山灵 M7 润泽微调",
            "desc": "模拟 AKM/ESS 润泽模拟味，柔和耐听不刺耳",
            "preampDb": -1.5,
            "gains": [1.2, 1.5, 0.8, 0.4, 0.2, 0.6, 0.5, -0.6, 0.4, 1.0],
        },
    ]

    def _peq_default_profile(self) -> dict:
        return {
            "enabled": False,
            "presetId": "flat",
            "preampDb": 0.0,
            "bands": [{"freq": f, "gainDb": 0.0, "q": 1.41} for f in self.PEQ_FREQS],
            "customPresets": [],
            "updatedAt": 0,
        }

    def _handle_peq(self, body: dict, username: str = "") -> dict:
        uname = (username or "").strip().lower() or "default"
        key = f"peq_v1:{uname}"
        action = str(body.get("action") or "get").strip().lower()
        raw = self.store.get_kv(key, "") or self.store.get_kv("peq_v1:default", "")
        cur = self._peq_default_profile()
        if raw:
            try:
                loaded = json.loads(raw)
                if isinstance(loaded, dict):
                    cur.update(loaded)
            except Exception:
                pass
        if not isinstance(cur.get("bands"), list) or len(cur["bands"]) != len(self.PEQ_FREQS):
            cur["bands"] = [{"freq": f, "gainDb": 0.0, "q": 1.41} for f in self.PEQ_FREQS]
        if not isinstance(cur.get("customPresets"), list):
            cur["customPresets"] = []

        if action == "save":
            enabled = bool(body.get("enabled", cur.get("enabled", False)))
            preset_id = str(body.get("presetId") or cur.get("presetId") or "custom")[:48]
            try:
                preamp = max(-12.0, min(6.0, round(float(body.get("preampDb", cur.get("preampDb", 0.0))), 1)))
            except (TypeError, ValueError):
                preamp = 0.0
            in_bands = body.get("bands")
            bands = []
            if isinstance(in_bands, list) and len(in_bands) == len(self.PEQ_FREQS):
                for idx, freq in enumerate(self.PEQ_FREQS):
                    b = in_bands[idx] if isinstance(in_bands[idx], dict) else {}
                    try:
                        g = max(-12.0, min(12.0, round(float(b.get("gainDb", b.get("gain", 0.0))), 1)))
                    except (TypeError, ValueError):
                        g = 0.0
                    try:
                        q = max(0.3, min(8.0, round(float(b.get("q", 1.41)), 2)))
                    except (TypeError, ValueError):
                        q = 1.41
                    bands.append({"freq": freq, "gainDb": g, "q": q})
            elif isinstance(body.get("gains"), list) and len(body["gains"]) == len(self.PEQ_FREQS):
                for idx, freq in enumerate(self.PEQ_FREQS):
                    try:
                        g = max(-12.0, min(12.0, round(float(body["gains"][idx]), 1)))
                    except (TypeError, ValueError):
                        g = 0.0
                    bands.append({"freq": freq, "gainDb": g, "q": 1.41})
            else:
                bands = cur["bands"]

            cur["enabled"] = enabled
            cur["presetId"] = preset_id
            cur["preampDb"] = preamp
            cur["bands"] = bands
            cur["updatedAt"] = int(time.time())
            self.store.set_kv(key, json.dumps(cur, ensure_ascii=False, separators=(",", ":")))
            if uname != "default":
                self.store.set_kv("peq_v1:default", json.dumps(cur, ensure_ascii=False, separators=(",", ":")))
            return {"ok": True, "profile": cur, "presets": self.PEQ_PRESETS}

        if action == "save-preset":
            pname = str(body.get("name") or "").strip()[:40]
            if not pname:
                raise APIError(400, "预设名称不能为空")
            pid = f"custom_{int(time.time())}"
            gains = [float(b.get("gainDb", 0.0)) for b in cur["bands"]]
            if isinstance(body.get("gains"), list) and len(body["gains"]) == len(self.PEQ_FREQS):
                gains = [max(-12.0, min(12.0, round(float(x), 1))) for x in body["gains"]]
            preamp = max(-12.0, min(6.0, round(float(body.get("preampDb", cur.get("preampDb", 0.0))), 1)))
            customs = [p for p in cur["customPresets"] if p.get("name") != pname]
            customs.append({"id": pid, "name": pname, "desc": "用户自定义曲线", "preampDb": preamp, "gains": gains})
            cur["customPresets"] = customs[-16:]
            cur["presetId"] = pid
            cur["updatedAt"] = int(time.time())
            self.store.set_kv(key, json.dumps(cur, ensure_ascii=False, separators=(",", ":")))
            return {"ok": True, "profile": cur, "presets": self.PEQ_PRESETS}

        if action == "delete-preset":
            pid = str(body.get("presetId") or "").strip()
            cur["customPresets"] = [p for p in cur["customPresets"] if p.get("id") != pid]
            cur["updatedAt"] = int(time.time())
            self.store.set_kv(key, json.dumps(cur, ensure_ascii=False, separators=(",", ":")))
            return {"ok": True, "profile": cur, "presets": self.PEQ_PRESETS}

        return {"ok": True, "profile": cur, "presets": self.PEQ_PRESETS}

    # ─── Library Health Center (#2): Dedupe, Missing Tracks, Batch Enrich ─

    @staticmethod
    def _norm_dedupe_text(s: str) -> str:
        t = re.sub(r"\([^)]*\)|\[[^\]]*\]|【[^】]*】", " ", str(s or "").lower())
        t = re.sub(r"[^a-z0-9\u4e00-\u9fff]+", "", t)
        return t

    @staticmethod
    def _quality_rank_score(meta: dict, file_size: int) -> tuple:
        lc = meta.get("losslessCheck") if isinstance(meta.get("losslessCheck"), dict) else {}
        verdict = str(lc.get("verdict") or "")
        verdict_score = {
            "hires_verified": 5,
            "cd_verified": 4,
            "valid": 3,
            "": 2,
            "upsampled_hires": 1,
            "suspect_lossy": 0,
        }.get(verdict, 2)
        sr = int(meta.get("sampleRate") or 0)
        bd = int(meta.get("bitDepth") or 0)
        br = int(meta.get("bitrate") or 0)
        fmt = str(meta.get("format") or "").upper()
        is_lossless = 1 if fmt in ("FLAC", "WAV", "ALAC", "AIFF", "DSD", "DSF", "DFF", "APE", "WV") else 0
        return (verdict_score, is_lossless, bd, sr, br, int(file_size or 0))

    def _admin_library_health_scan(self) -> dict:
        with self.store.lock:
            src_map = {
                str(r["id"]): {"name": str(r["name"]), "kind": str(r["kind"]), "libraryType": str(r["library_type"])}
                for r in self.store.conn.execute("SELECT id, name, kind, library_type FROM sources").fetchall()
            }
            rows = self.store.conn.execute(
                """SELECT id, source_id, rel_path, file_name, file_size,
                          cover_rel_path, lrc_rel_path, tags_enriched, favorite, meta_json
                   FROM source_tracks"""
            ).fetchall()

        total_tracks = len(rows)
        missing_lyrics_ids: list[int] = []
        missing_cover_ids: list[int] = []
        missing_classical_ids: list[int] = []

        # Group for duplicate detection & album track gap detection
        dedupe_buckets: dict[tuple[str, str], list[dict]] = {}
        album_buckets: dict[tuple[str, str], dict] = {}

        for r in rows:
            tid = int(r["id"])
            sid = str(r["source_id"])
            src_info = src_map.get(sid, {"name": sid, "kind": "local", "libraryType": "standard"})
            try:
                meta = json.loads(r["meta_json"] or "{}")
            except Exception:
                meta = {}
            title = str(meta.get("title") or r["file_name"] or "").strip()
            artist = str(meta.get("artist") or "").strip()
            album = str(meta.get("album") or "").strip()
            dur = int(meta.get("duration") or 0)
            fsize = int(r["file_size"] or 0)
            has_lrc = bool(r["lrc_rel_path"]) or bool(meta.get("lyrics"))
            has_cov = bool(r["cover_rel_path"]) or bool(meta.get("hasEmbeddedArt")) or bool(meta.get("cover"))
            is_cls = bool(meta.get("classical")) or src_info["libraryType"] == "classical"

            if not has_lrc and not is_cls:
                missing_lyrics_ids.append(tid)
            if not has_cov:
                missing_cover_ids.append(tid)
            if is_cls and (not str(meta.get("composer") or "").strip() or not str(meta.get("work") or "").strip()):
                missing_classical_ids.append(tid)

            nt = self._norm_dedupe_text(title)
            na = self._norm_dedupe_text(artist)
            if nt and na:
                dedupe_buckets.setdefault((na, nt), []).append({
                    "id": tid,
                    "sourceId": sid,
                    "sourceName": src_info["name"],
                    "relPath": str(r["rel_path"] or ""),
                    "title": title,
                    "artist": artist,
                    "album": album,
                    "duration": dur,
                    "fileSize": fsize,
                    "sampleRate": int(meta.get("sampleRate") or 0),
                    "bitDepth": int(meta.get("bitDepth") or 0),
                    "bitrate": int(meta.get("bitrate") or 0),
                    "format": str(meta.get("format") or "").upper(),
                    "favorite": bool(r["favorite"]),
                    "losslessCheck": meta.get("losslessCheck"),
                    "_score": self._quality_rank_score(meta, fsize),
                })

            if album:
                tnum = int(meta.get("trackNumber") or meta.get("track") or 0)
                ttot = int(meta.get("totalTracks") or meta.get("trackTotal") or 0)
                disc = int(meta.get("discNumber") or meta.get("disc") or 1)
                if tnum > 0:
                    akey = (sid, f"{album.lower()}::d{disc}")
                    ab = album_buckets.setdefault(akey, {
                        "album": album,
                        "artist": artist or str(meta.get("albumArtist") or ""),
                        "sourceId": sid,
                        "sourceName": src_info["name"],
                        "disc": disc,
                        "present": set(),
                        "total": 0,
                    })
                    ab["present"].add(tnum)
                    if ttot > ab["total"]:
                        ab["total"] = ttot

        # Build duplicate groups (duration within ±6s or same exact album)
        duplicate_groups = []
        dup_track_count = 0
        for _, items in dedupe_buckets.items():
            if len(items) < 2:
                continue
            # Sub-cluster by duration tolerance so radio edit vs 12-min live aren't merged
            clusters: list[list[dict]] = []
            for it in items:
                placed = False
                for cl in clusters:
                    ref_d = cl[0]["duration"]
                    if ref_d == 0 or it["duration"] == 0 or abs(ref_d - it["duration"]) <= 8:
                        cl.append(it)
                        placed = True
                        break
                if not placed:
                    clusters.append([it])
            for cl in clusters:
                if len(cl) < 2:
                    continue
                cl.sort(key=lambda x: x["_score"], reverse=True)
                best_id = cl[0]["id"]
                clean_items = []
                for idx, x in enumerate(cl):
                    item_out = {k: v for k, v in x.items() if k != "_score"}
                    item_out["recommendedKeep"] = (idx == 0)
                    clean_items.append(item_out)
                dup_track_count += len(cl) - 1
                duplicate_groups.append({
                    "key": f"{cl[0]['artist']} - {cl[0]['title']}",
                    "title": cl[0]["title"],
                    "artist": cl[0]["artist"],
                    "keepId": best_id,
                    "dropIds": [x["id"] for x in cl[1:]],
                    "copies": clean_items,
                })
        duplicate_groups.sort(key=lambda g: (-len(g["copies"]), g["key"]))

        # Build missing-track albums
        incomplete_albums = []
        for ab in album_buckets.values():
            present = sorted(ab["present"])
            if not present:
                continue
            expected_max = max(ab["total"], present[-1])
            if expected_max <= 1 or expected_max > 80:
                continue
            missing = [n for n in range(1, expected_max + 1) if n not in ab["present"]]
            if missing and len(present) >= 2:
                incomplete_albums.append({
                    "album": ab["album"],
                    "artist": ab["artist"],
                    "sourceId": ab["sourceId"],
                    "sourceName": ab["sourceName"],
                    "disc": ab["disc"],
                    "presentCount": len(present),
                    "expectedTotal": expected_max,
                    "missingNumbers": missing[:20],
                })
        incomplete_albums.sort(key=lambda a: (len(a["missingNumbers"]), -a["presentCount"], a["album"]))

        return {
            "ok": True,
            "summary": {
                "totalTracks": total_tracks,
                "duplicateGroups": len(duplicate_groups),
                "redundantTracks": dup_track_count,
                "incompleteAlbums": len(incomplete_albums),
                "missingLyrics": len(missing_lyrics_ids),
                "missingCovers": len(missing_cover_ids),
                "missingClassicalTags": len(missing_classical_ids),
            },
            "duplicateGroups": duplicate_groups[:120],
            "incompleteAlbums": incomplete_albums[:100],
            "enrichStatus": dict(self._enrich_state),
        }

    def _admin_dedupe_delete(self, ids: list, delete_files: bool = False, actor: str = "") -> dict:
        clean_ids = []
        for x in ids or []:
            try:
                clean_ids.append(int(x))
            except (TypeError, ValueError):
                pass
        if not clean_ids:
            raise APIError(400, "未选择要清理的重复曲目")
        deleted_files = 0
        if delete_files:
            for tid in clean_ids:
                rec = self.store.get_track_record(tid)
                if rec:
                    try:
                        drv = self.store.get_driver(rec["source_id"])
                        if hasattr(drv, "delete_file") and drv.delete_file(rec["rel_path"]):
                            deleted_files += 1
                    except Exception:
                        pass
        res = self._admin_delete_tracks(clean_ids, actor=actor)
        res["deletedFiles"] = deleted_files
        if delete_files:
            self.admin_logs.add("WARN", "library", f"跨源去重已删除 {deleted_files} 个底层重复音频文件", actor=actor)
        return res

    _CLASSICAL_COMPOSERS = [
        ("Bach", "Johann Sebastian Bach"), ("Beethoven", "Ludwig van Beethoven"),
        ("Mozart", "Wolfgang Amadeus Mozart"), ("Chopin", "Frédéric Chopin"),
        ("Brahms", "Johannes Brahms"), ("Tchaikovsky", "Pyotr Ilyich Tchaikovsky"),
        ("Mahler", "Gustav Mahler"), ("Rachmaninoff", "Sergei Rachmaninoff"),
        ("Rachmaninov", "Sergei Rachmaninoff"), ("Debussy", "Claude Debussy"),
        ("Ravel", "Maurice Ravel"), ("Schubert", "Franz Schubert"),
        ("Schumann", "Robert Schumann"), ("Liszt", "Franz Liszt"),
        ("Vivaldi", "Antonio Vivaldi"), ("Haydn", "Joseph Haydn"),
        ("Handel", "George Frideric Handel"), ("Dvořák", "Antonín Dvořák"),
        ("Dvorak", "Antonín Dvořák"), ("Sibelius", "Jean Sibelius"),
        ("Shostakovich", "Dmitri Shostakovich"), ("Prokofiev", "Sergei Prokofiev"),
        ("Stravinsky", "Igor Stravinsky"), ("Wagner", "Richard Wagner"),
        ("Verdi", "Giuseppe Verdi"), ("Puccini", "Giacomo Puccini"),
        ("Mendelssohn", "Felix Mendelssohn"), ("Bruckner", "Anton Bruckner"),
        ("Elgar", "Edward Elgar"), ("Saint-Saëns", "Camille Saint-Saëns"),
        ("巴赫", "Johann Sebastian Bach"), ("贝多芬", "Ludwig van Beethoven"),
        ("莫扎特", "Wolfgang Amadeus Mozart"), ("肖邦", "Frédéric Chopin"),
        ("勃拉姆斯", "Johannes Brahms"), ("柴可夫斯基", "Pyotr Ilyich Tchaikovsky"),
        ("马勒", "Gustav Mahler"), ("拉赫玛尼诺夫", "Sergei Rachmaninoff"),
        ("德彪西", "Claude Debussy"), ("舒伯特", "Franz Schubert"),
    ]

    def _start_batch_enrich(self, mode: str = "lyrics", limit: int = 80, actor: str = "") -> dict:
        clean_mode = (mode or "lyrics").strip().lower()
        if clean_mode not in ("lyrics", "classical", "all"):
            clean_mode = "lyrics"
        max_n = max(1, min(int(limit or 80), 300))
        with self._enrich_lock:
            if self._enrich_state["running"]:
                return {"ok": True, "alreadyRunning": True, **self._enrich_state}
            self._enrich_stop.clear()
            self._enrich_state = {
                "running": True,
                "mode": clean_mode,
                "done": 0,
                "total": 0,
                "fixed": 0,
                "failed": 0,
                "current": "正在筛选待补全曲目…",
                "startedAt": int(time.time()),
                "finishedAt": 0,
                "error": "",
            }

        def _worker():
            try:
                with self.store.lock:
                    src_types = {
                        str(r["id"]): str(r["library_type"])
                        for r in self.store.conn.execute("SELECT id, library_type FROM sources").fetchall()
                    }
                    rows = self.store.conn.execute(
                        "SELECT id, source_id, rel_path, file_name, lrc_rel_path, meta_json FROM source_tracks"
                    ).fetchall()
                targets = []
                for r in rows:
                    try:
                        meta = json.loads(r["meta_json"] or "{}")
                    except Exception:
                        meta = {}
                    is_cls = bool(meta.get("classical")) or src_types.get(str(r["source_id"])) == "classical"
                    need_lrc = (clean_mode in ("lyrics", "all")) and (not is_cls) and (not r["lrc_rel_path"]) and (not meta.get("lyrics"))
                    need_cls = (clean_mode in ("classical", "all")) and is_cls and (
                        not str(meta.get("composer") or "").strip() or not str(meta.get("work") or "").strip()
                    )
                    if need_lrc or need_cls:
                        targets.append((int(r["id"]), str(r["rel_path"] or ""), meta, need_lrc, need_cls))
                        if len(targets) >= max_n:
                            break

                with self._enrich_lock:
                    self._enrich_state["total"] = len(targets)

                for tid, rel_path, meta, need_lrc, need_cls in targets:
                    if self._enrich_stop.is_set():
                        break
                    title = str(meta.get("title") or "").strip()
                    artist = str(meta.get("artist") or "").strip()
                    album = str(meta.get("album") or "").strip()
                    with self._enrich_lock:
                        self._enrich_state["current"] = f"{artist} - {title}" if artist else title
                    fixed_this = False
                    try:
                        if need_lrc and title:
                            q_str = f"{title} {artist}".strip()
                            lrc_url = "https://lrclib.net/api/search?" + urllib.parse.urlencode({"q": q_str})
                            req = urllib.request.Request(lrc_url, headers={"User-Agent": "ListeningRoomWeb/1.0"})
                            with urllib.request.urlopen(req, timeout=8) as resp:
                                items = json.loads(resp.read().decode("utf-8"))
                            best_txt = ""
                            for it in (items or [])[:5]:
                                synced = str(it.get("syncedLyrics") or "").strip()
                                plain = str(it.get("plainLyrics") or "").strip()
                                if synced:
                                    best_txt = synced
                                    break
                                if plain and not best_txt:
                                    best_txt = plain
                            if best_txt:
                                self.store.save_lyrics(tid, best_txt, guide=False)
                                fixed_this = True

                        if need_cls:
                            hay = f"{meta.get('composer') or ''} {artist} {album} {title} {rel_path}"
                            new_comp = str(meta.get("composer") or "").strip()
                            if not new_comp:
                                for needle, canonical in self._CLASSICAL_COMPOSERS:
                                    if needle.lower() in hay.lower():
                                        new_comp = canonical
                                        break
                            new_work = str(meta.get("work") or "").strip()
                            if not new_work and title:
                                if ":" in title:
                                    new_work = title.split(":", 1)[0].strip()
                                elif " - " in title:
                                    new_work = title.split(" - ", 1)[0].strip()
                                elif album:
                                    new_work = album
                            if (new_comp and new_comp != meta.get("composer")) or (new_work and new_work != meta.get("work")):
                                if new_comp:
                                    meta["composer"] = new_comp
                                if new_work:
                                    meta["work"] = new_work
                                meta["classical"] = True
                                with self.store.lock, self.store.conn:
                                    self.store.conn.execute(
                                        "UPDATE source_tracks SET meta_json = ?, tags_enriched = 1 WHERE id = ?",
                                        (json.dumps(meta, ensure_ascii=False, separators=(",", ":")), tid),
                                    )
                                fixed_this = True
                        with self._enrich_lock:
                            self._enrich_state["done"] += 1
                            if fixed_this:
                                self._enrich_state["fixed"] += 1
                    except Exception:
                        with self._enrich_lock:
                            self._enrich_state["done"] += 1
                            self._enrich_state["failed"] += 1
                    time.sleep(0.25)

                if self._enrich_state["fixed"] > 0:
                    self.store._sync_mirror_from_db()
                self.admin_logs.add(
                    "INFO",
                    "library",
                    f"批量补全结束 ({clean_mode}): 处理 {self._enrich_state['done']} 首，成功补齐 {self._enrich_state['fixed']} 首",
                    actor=actor,
                )
            except Exception as err:
                with self._enrich_lock:
                    self._enrich_state["error"] = str(err)
            finally:
                with self._enrich_lock:
                    self._enrich_state["running"] = False
                    self._enrich_state["finishedAt"] = int(time.time())
                    self._enrich_state["current"] = ""

        threading.Thread(target=_worker, name="library-batch-enrich", daemon=True).start()
        return {"ok": True, **self._enrich_state}

    def _stop_batch_enrich(self) -> dict:
        self._enrich_stop.set()
        return {"ok": True, **self._enrich_state}

    # ─── Local Cache → Cloud Drive Archive & Off-Peak Scheduler (#1) ──────

    def _archive_load_config(self) -> dict:
        raw = self.store.get_kv("archive_config_v1", "")
        cfg = {
            "enabled": False,
            "sourceId": "",
            "targetSourceId": "",
            "startHour": 1,
            "endHour": 7,
            "maxMbps": 0.0,
            "deleteLocal": False,
            "lastAutoRunAt": 0,
        }
        if raw:
            try:
                loaded = json.loads(raw)
                if isinstance(loaded, dict):
                    cfg.update(loaded)
            except Exception:
                pass
        return cfg

    def _archive_save_config(self, body: dict, actor: str = "") -> dict:
        cfg = self._archive_load_config()
        if "enabled" in body:
            cfg["enabled"] = bool(body["enabled"])
        if "sourceId" in body:
            cfg["sourceId"] = str(body["sourceId"] or "").strip()
        if "targetSourceId" in body:
            cfg["targetSourceId"] = str(body["targetSourceId"] or "").strip()
        if "startHour" in body:
            cfg["startHour"] = max(0, min(23, int(body["startHour"] or 0)))
        if "endHour" in body:
            cfg["endHour"] = max(0, min(23, int(body["endHour"] or 0)))
        if "maxMbps" in body:
            try:
                cfg["maxMbps"] = max(0.0, min(200.0, round(float(body["maxMbps"] or 0.0), 1)))
            except (TypeError, ValueError):
                cfg["maxMbps"] = 0.0
        if "deleteLocal" in body:
            cfg["deleteLocal"] = bool(body["deleteLocal"])
        self.store.set_kv("archive_config_v1", json.dumps(cfg, ensure_ascii=False))
        self.admin_logs.add("INFO", "archive", f"更新本地缓存错峰归档配置 (enabled={cfg['enabled']})", actor=actor)
        return {"ok": True, "config": cfg}

    def _archive_status(self, source_id: str = "") -> dict:
        all_sources = self.store.list_sources(redact_secrets=True)
        local_sources = [s for s in all_sources if s.get("kind") == "local" and s.get("enabled")]
        target_sources = [s for s in all_sources if s.get("enabled")]
        cfg = self._archive_load_config()
        active_src = (source_id or cfg.get("sourceId") or (local_sources[0]["id"] if local_sources else "")).strip()

        albums: list[dict] = []
        if active_src:
            with self.store.lock:
                rows = self.store.conn.execute(
                    """SELECT id, rel_path, file_size, meta_json
                       FROM source_tracks
                       WHERE source_id = ?
                       ORDER BY ord ASC""",
                    (active_src,),
                ).fetchall()
            grouped: dict[str, dict] = {}
            for r in rows:
                try:
                    m = json.loads(r["meta_json"] or "{}")
                except Exception:
                    m = {}
                rel = str(r["rel_path"] or "")
                folder = posixpath.dirname(rel) or "(根目录)"
                alb = str(m.get("album") or posixpath.basename(folder) or "未知专辑").strip()
                art = str(m.get("artist") or m.get("albumArtist") or "").strip()
                g = grouped.setdefault(folder, {
                    "key": folder,
                    "folder": folder,
                    "album": alb,
                    "artist": art,
                    "trackCount": 0,
                    "totalBytes": 0,
                    "trackIds": [],
                })
                g["trackCount"] += 1
                g["totalBytes"] += int(r["file_size"] or 0)
                g["trackIds"].append(int(r["id"]))
            albums = sorted(grouped.values(), key=lambda x: (-x["totalBytes"], x["album"]))

        with self._archive_lock:
            job = dict(self._archive_state)

        return {
            "ok": True,
            "localSources": local_sources,
            "targetSources": target_sources,
            "selectedSourceId": active_src,
            "albums": albums[:200],
            "job": job,
            "config": cfg,
        }

    def _archive_start(self, body: dict, actor: str = "") -> dict:
        source_id = str(body.get("sourceId") or "").strip()
        target_source_id = str(body.get("targetSourceId") or "").strip()
        if not source_id or not target_source_id:
            raise APIError(400, "请选择来源本地源和目标网盘源")
        if source_id == target_source_id:
            raise APIError(400, "来源与目标存储源不能相同")
        src_raw = self.store.get_source_raw(source_id)
        dst_raw = self.store.get_source_raw(target_source_id)
        if not src_raw or src_raw.get("kind") != "local":
            raise APIError(400, "归档来源必须是本地目录存储源")
        if not dst_raw or not dst_raw.get("enabled"):
            raise APIError(400, "目标存储源不存在或已禁用")

        folder_keys = set(str(x) for x in (body.get("folders") or []) if x)
        explicit_ids = {int(x) for x in (body.get("trackIds") or []) if str(x).lstrip("-").isdigit()}
        delete_local = bool(body.get("deleteLocal", False))
        try:
            max_mbps = max(0.0, min(200.0, float(body.get("maxMbps") or 0.0)))
        except (TypeError, ValueError):
            max_mbps = 0.0
        max_bps = int(max_mbps * 1024 * 1024) if max_mbps > 0 else 0

        with self.store.lock:
            rows = self.store.conn.execute(
                """SELECT id, rel_path, file_size, cover_rel_path, lrc_rel_path
                   FROM source_tracks WHERE source_id = ? ORDER BY ord ASC""",
                (source_id,),
            ).fetchall()
        selected = []
        for r in rows:
            rel = str(r["rel_path"] or "")
            folder = posixpath.dirname(rel) or "(根目录)"
            tid = int(r["id"])
            if (not folder_keys and not explicit_ids) or (folder in folder_keys) or (tid in explicit_ids):
                selected.append(dict(r))
        if not selected:
            raise APIError(400, "未找到可归档的本地音轨")

        with self._archive_lock:
            if self._archive_state["running"]:
                raise APIError(409, "已有归档上传任务正在运行，请等待完成或先取消")
            self._archive_stop.clear()
            total_bytes = sum(int(x.get("file_size") or 0) for x in selected)
            self._archive_state = {
                "running": True,
                "sourceId": source_id,
                "targetSourceId": target_source_id,
                "totalTracks": len(selected),
                "completedTracks": 0,
                "failedTracks": 0,
                "totalBytes": total_bytes,
                "sentBytes": 0,
                "speedBps": 0,
                "currentFile": "",
                "deleteLocal": delete_local,
                "maxMbps": max_mbps,
                "startedAt": int(time.time()),
                "finishedAt": 0,
                "lastError": "",
                "errors": [],
            }

        def _worker():
            src_drv = self.store.get_driver(source_id)
            dst_drv = self.store.get_driver(target_source_id)
            uploaded_covers: set[str] = set()
            base_sent = 0
            last_t = time.monotonic()
            last_b = 0
            try:
                for item in selected:
                    if self._archive_stop.is_set():
                        break
                    tid = int(item["id"])
                    rel = str(item["rel_path"] or "")
                    cov_rel = str(item.get("cover_rel_path") or "")
                    lrc_rel = str(item.get("lrc_rel_path") or "")
                    local_audio = src_drv._target(rel)
                    with self._archive_lock:
                        self._archive_state["currentFile"] = posixpath.basename(rel)
                    if not local_audio.is_file():
                        with self._archive_lock:
                            self._archive_state["failedTracks"] += 1
                            self._archive_state["lastError"] = f"本地文件缺失: {rel}"
                            self._archive_state["errors"] = (self._archive_state["errors"] + [f"缺失: {rel}"])[-20:]
                        continue
                    fsize = local_audio.stat().st_size
                    try:
                        def _on_prog(sent, _tot):
                            nonlocal last_t, last_b
                            now_t = time.monotonic()
                            cur_total = base_sent + int(sent)
                            dt = now_t - last_t
                            spd = None
                            if dt >= 0.4:
                                spd = max(0, int((cur_total - last_b) / dt))
                                last_t = now_t
                                last_b = cur_total
                            with self._archive_lock:
                                self._archive_state["sentBytes"] = cur_total
                                if spd is not None:
                                    self._archive_state["speedBps"] = spd

                        dst_drv.upload_file(rel, local_audio, on_progress=_on_prog, max_bps=max_bps)
                        # Verify uploaded file size when driver supports file_size()
                        remote_sz = dst_drv.file_size(rel) if hasattr(dst_drv, "file_size") else fsize
                        if remote_sz >= 0 and remote_sz != fsize:
                            raise IOError(f"上传校验失败: 本地 {fsize}B != 远端 {remote_sz}B")

                        # Upload companion .lrc and cover.jpg if present
                        new_lrc = ""
                        if lrc_rel:
                            local_lrc = src_drv._target(lrc_rel)
                            if local_lrc.is_file():
                                try:
                                    dst_drv.upload_file(lrc_rel, local_lrc, content_type="text/plain; charset=utf-8")
                                    new_lrc = lrc_rel
                                except Exception:
                                    pass
                        new_cov = ""
                        if cov_rel:
                            local_cov = src_drv._target(cov_rel)
                            if cov_rel in uploaded_covers:
                                new_cov = cov_rel
                            elif local_cov.is_file():
                                try:
                                    dst_drv.upload_file(cov_rel, local_cov, content_type="image/jpeg")
                                    uploaded_covers.add(cov_rel)
                                    new_cov = cov_rel
                                except Exception:
                                    pass

                        # Zero-loss in-place DB migration (preserves track ID, favorites, plays, losslessCheck)
                        self.store.migrate_track_source(
                            tid,
                            target_source_id,
                            rel,
                            new_cover_rel_path=new_cov if cov_rel else "",
                            new_lrc_rel_path=new_lrc if lrc_rel else "",
                        )

                        if delete_local:
                            try:
                                local_audio.unlink(missing_ok=True)
                                if lrc_rel:
                                    src_drv._target(lrc_rel).unlink(missing_ok=True)
                                # Remove parent dir if now empty (or only cover left and no audio remains)
                                parent_dir = local_audio.parent
                                if parent_dir.is_dir():
                                    rem = list(parent_dir.iterdir())
                                    if not any(audio_probe.is_audio_filename(p.name) for p in rem if p.is_file()):
                                        for p in rem:
                                            if p.is_file():
                                                p.unlink(missing_ok=True)
                                        try:
                                            parent_dir.rmdir()
                                        except OSError:
                                            pass
                            except Exception:
                                pass

                        base_sent += fsize
                        with self._archive_lock:
                            self._archive_state["completedTracks"] += 1
                            self._archive_state["sentBytes"] = base_sent
                    except Exception as err:
                        with self._archive_lock:
                            self._archive_state["failedTracks"] += 1
                            self._archive_state["lastError"] = str(err)
                            self._archive_state["errors"] = (self._archive_state["errors"] + [f"{posixpath.basename(rel)}: {err}"])[-20:]
                self.admin_logs.add(
                    "INFO",
                    "archive",
                    f"本地归档完成: 成功 {self._archive_state['completedTracks']}/{self._archive_state['totalTracks']} 首 -> {dst_raw['name']}",
                    actor=actor,
                )
            finally:
                with self._archive_lock:
                    self._archive_state["running"] = False
                    self._archive_state["speedBps"] = 0
                    self._archive_state["currentFile"] = ""
                    self._archive_state["finishedAt"] = int(time.time())

        threading.Thread(target=_worker, name="local-cache-archive", daemon=True).start()
        return {"ok": True, "job": dict(self._archive_state)}

    def _archive_cancel(self) -> dict:
        self._archive_stop.set()
        with self._archive_lock:
            return {"ok": True, "job": dict(self._archive_state)}

    def _archive_scheduler_loop(self):
        import datetime as _dt
        time.sleep(120)
        while True:
            try:
                cfg = self._archive_load_config()
                if cfg.get("enabled") and cfg.get("sourceId") and cfg.get("targetSourceId"):
                    now_h = _dt.datetime.now().hour
                    sh = int(cfg.get("startHour", 1))
                    eh = int(cfg.get("endHour", 7))
                    in_window = (sh <= now_h < eh) if sh < eh else (now_h >= sh or now_h < eh)
                    if in_window and not self._archive_state["running"]:
                        st = self._archive_status(cfg["sourceId"])
                        if st.get("albums"):
                            self._archive_start({
                                "sourceId": cfg["sourceId"],
                                "targetSourceId": cfg["targetSourceId"],
                                "maxMbps": cfg.get("maxMbps", 0.0),
                                "deleteLocal": cfg.get("deleteLocal", False),
                            }, actor="offpeak-scheduler")
                            cfg["lastAutoRunAt"] = int(time.time())
                            self.store.set_kv("archive_config_v1", json.dumps(cfg, ensure_ascii=False))
            except Exception:
                pass
            time.sleep(600)

    def _read_service_logs(self, limit: int = 120) -> list[str]:
        try:
            res = subprocess.run(
                ["journalctl", "-u", "listening-room-web", "-n", str(max(10, min(limit, 300))), "--no-pager", "-o", "short-iso"],
                capture_output=True,
                text=True,
                timeout=3,
            )
            if res.returncode == 0 and res.stdout.strip():
                return res.stdout.strip().splitlines()
        except Exception:
            pass
        return []

    def build_admin_overview(self, current_user: str = "") -> dict:
        summary = self.store.mirror.summary(DEVICE_ID) or {"tracks": 0, "albums": 0}
        cls_res = self.store.mirror.query_classical(DEVICE_ID, {"action": "classical"}) or {}
        cls_stats = cls_res.get("stats") or {"works": 0, "composers": 0, "performers": 0, "albums": 0, "tracks": 0}
        sources = self.store.list_sources(redact_secrets=True)
        dl_summary = self.downloads.list_jobs(limit=120)
        storage = self._storage_breakdown()
        with self.lock:
            players = []
            for skey, ps in self._sessions.items():
                if skey == self.DEFAULT_SESSION_KEY and not ps.queue:
                    continue
                cur = ps.queue[ps.index] if (0 <= ps.index < len(ps.queue)) else None
                players.append({
                    "sessionKey": skey,
                    "username": ps.username or ("MCP/系统" if skey == self.DEFAULT_SESSION_KEY else ""),
                    "playing": bool(ps.playing),
                    "quality": ps.quality,
                    "volume": ps.volume,
                    "queueTotal": len(ps.queue),
                    "lastActive": int(ps.last_active),
                    "nowPlaying": {
                        "id": cur.get("id"),
                        "title": cur.get("title") or "",
                        "artist": cur.get("artist") or "",
                        "album": cur.get("album") or "",
                        "audioBadge": cur.get("audioBadge") or cur.get("audioFormat") or "",
                    } if cur else None,
                })
            players.sort(key=lambda x: (-int(x["playing"]), -x["lastActive"]))
        return {
            "currentUser": current_user,
            "server": {
                "version": "web-2.0",
                "startedAt": int(self.started_at),
                "uptimeSec": max(0, int(time.time() - self.started_at)),
                "dataDir": str(self.store.data_dir),
                "hostName": socket.gethostname(),
            },
            "library": {
                "tracks": int(summary.get("tracks") or 0),
                "albums": int(summary.get("albums") or 0),
                "classical": cls_stats,
                "scan": dict(self.store.scan_status),
            },
            "sources": sources,
            "streaming": self.hub.status_summary(),
            "downloads": dl_summary,
            "users": self.auth.list_users_detailed(),
            "sessions": self.auth.list_sessions(),
            "activePlayers": players,
            "cache": storage["audioCache"],
            "storage": storage,
            "centralRelay": self.central.status() if self.central else None,
            "aiConfig": self._handle_ai_config({}),
            "mcp": {
                "token": self.mcp_token,
                "toolsCount": len(MCP_TOOLS),
                "tools": [{"name": t["name"], "description": t.get("description", "")} for t in MCP_TOOLS],
            },
        }

    def handle_admin_action(self, body: dict, current_user: str = "") -> dict:
        action = str(body.get("action") or "").strip()
        if action == "cache-clear":
            target = str(body.get("target") or "audio").strip().lower()
            removed = 0
            freed = 0
            if target in ("audio", "all"):
                r_a = self.audio_cache.clear()
                removed += r_a["removed"]
                freed += r_a["freedBytes"]
            if target in ("ext_art", "all"):
                ext_dir = self.store.data_dir / "ext_art_cache"
                if ext_dir.is_dir():
                    for p in ext_dir.iterdir():
                        if p.is_file():
                            try:
                                sz = p.stat().st_size
                                p.unlink()
                                removed += 1
                                freed += sz
                            except OSError:
                                pass
            self.admin_logs.add("INFO", "cache", f"清理缓存 ({target}): 移除 {removed} 个文件，释放 {freed} 字节", actor=current_user)
            storage = self._storage_breakdown()
            return {"removed": removed, "freedBytes": freed, "cache": storage["audioCache"], "storage": storage}
        if action == "session-revoke":
            sid = str(body.get("sessionId") or "").strip()
            if not sid:
                raise APIError(400, "缺少会话 ID")
            ok = self.auth.revoke_session(sid)
            self.admin_logs.add("INFO", "auth", f"撤销会话 {sid[:8]}…", actor=current_user)
            return {"ok": ok, "sessions": self.auth.list_sessions(), "users": self.auth.list_users_detailed()}
        if action == "user-role":
            target_u = str(body.get("username") or "").strip().lower()
            new_role = str(body.get("role") or "").strip().lower()
            if target_u == (current_user or "").strip().lower() and new_role != "admin":
                raise APIError(400, "不能取消当前登录账号的管理员权限")
            try:
                role = self.auth.set_user_role(target_u, new_role)
            except ValueError as ve:
                raise APIError(400, str(ve))
            self.admin_logs.add("INFO", "auth", f"修改用户 {target_u} 角色为 {role}", actor=current_user)
            return {"ok": True, "username": target_u, "role": role, "users": self.auth.list_users_detailed()}
        if action == "user-disable":
            target_u = str(body.get("username") or "").strip().lower()
            disabled = bool(body.get("disabled", False))
            if target_u == (current_user or "").strip().lower() and disabled:
                raise APIError(400, "不能停用当前正在登录的管理员账号")
            try:
                eff = self.auth.set_user_disabled(target_u, disabled)
            except ValueError as ve:
                raise APIError(400, str(ve))
            self.admin_logs.add("WARN" if eff else "INFO", "auth", f"{'停用' if eff else '启用'}用户 {target_u}", actor=current_user)
            return {"ok": True, "username": target_u, "disabled": eff, "users": self.auth.list_users_detailed(), "sessions": self.auth.list_sessions()}
        if action == "user-permissions":
            target_u = str(body.get("username") or "").strip().lower()
            perms_in = body.get("permissions")
            if not target_u or not isinstance(perms_in, dict):
                raise APIError(400, "缺少用户名或权限配置")
            try:
                updated_perms = self.auth.set_user_permissions(target_u, perms_in)
            except ValueError as ve:
                raise APIError(400, str(ve))
            self.admin_logs.add("INFO", "auth", f"更新用户 {target_u} 权限: {json.dumps(updated_perms, ensure_ascii=False)}", actor=current_user)
            return {"ok": True, "username": target_u, "permissions": updated_perms, "users": self.auth.list_users_detailed()}
        if action == "users-list":
            return {"users": self.auth.list_users_detailed(), "sessions": self.auth.list_sessions(), "currentUser": current_user}
        if action == "library-stats":
            return self._admin_library_stats()
        if action == "library-tracks":
            return self._admin_library_tracks(body)
        if action == "library-edit-track":
            return self._admin_edit_track(body, actor=current_user)
        if action == "library-batch-meta":
            return self._admin_batch_meta(body, actor=current_user)
        if action == "library-delete-tracks":
            return self._admin_delete_tracks(body.get("ids") or [], actor=current_user)
        if action == "library-verify-lossless":
            ids = body.get("ids") or ([body["id"]] if body.get("id") else [])
            return self._verify_tracks_lossless(ids, actor=current_user)
        if action == "release-radar":
            return self._get_release_radar()
        if action == "release-radar-scan":
            return self._trigger_release_radar_scan(
                custom_artists=body.get("artists"),
                sync=bool(body.get("sync", False)),
                actor=current_user,
            )
        if action == "release-radar-watchlist":
            return self._save_release_radar_config(
                watchlist=body.get("watchlist"),
                auto_scan_hours=body.get("autoScanHours"),
                actor=current_user,
            )
        if action == "listening-stats":
            return self.store.get_listening_stats(
                days=int(body.get("days", 30) or 30),
                username=str(body.get("username") or ""),
            )
        if action == "peq":
            return self._handle_peq(body, username=current_user)
        if action == "library-health-scan":
            return self._admin_library_health_scan()
        if action == "library-dedupe-delete":
            return self._admin_dedupe_delete(
                body.get("ids") or [],
                delete_files=bool(body.get("deleteFiles", False)),
                actor=current_user,
            )
        if action == "library-batch-enrich":
            return self._start_batch_enrich(
                mode=str(body.get("mode") or "lyrics"),
                limit=int(body.get("limit", 80) or 80),
                actor=current_user,
            )
        if action == "library-batch-enrich-status":
            with self._enrich_lock:
                return {"ok": True, **self._enrich_state}
        if action == "library-batch-enrich-stop":
            return self._stop_batch_enrich()
        if action == "archive-status":
            return self._archive_status(source_id=str(body.get("sourceId") or ""))
        if action == "archive-start":
            return self._archive_start(body, actor=current_user)
        if action == "archive-cancel":
            return self._archive_cancel()
        if action == "archive-config":
            return self._archive_save_config(body, actor=current_user)
        if action == "logs":
            limit = int(body.get("limit", 150) or 150)
            level = str(body.get("level") or "")
            return {
                "events": self.admin_logs.list(limit=limit, level=level),
                "serviceLogs": self._read_service_logs(limit=limit),
            }
        raise APIError(400, f"未知后台操作: {action}")

    # ─── Control Dispatch ─────────────────────────────────────────────────

    ADMIN_ONLY_OPS = frozenset({
        "web-users",
        "sources",
        "library-scan",
        "central-relay",
        "mcp-config",
        "files",
        "file-directory",
    })
    ADMIN_ONLY_LIBRARY_ACTIONS = frozenset({
        "genre-update",
        "lyrics-fill",
        "lyrics-stop",
        "lyrics-save",
    })

    @staticmethod
    def _platform_perm_key(plat: str) -> str:
        p = (plat or "").strip().lower()
        if p == "tidal":
            return "allowTidal"
        if p == "qobuz":
            return "allowQobuz"
        if p == "netease":
            return "allowNetease"
        return ""

    def handle_control(
        self,
        body: dict,
        session_key: str = "",
        username: str = "",
        is_admin: bool = True,
        permissions: dict | None = None,
    ) -> dict:
        op = str(body.get("op") or "").strip()
        slim = bool(body.get("slim", False))
        skey = session_key or self.DEFAULT_SESSION_KEY
        eff_perms = permissions if isinstance(permissions, dict) else (
            self.auth.default_permissions(is_admin=True)
            if is_admin
            else self.auth.get_user_permissions(username, role="user")
        )

        if not is_admin:
            if op in self.ADMIN_ONLY_OPS:
                raise APIError(403, "仅管理员可执行此后台管理操作")
            if op == "streaming-auth" and str(body.get("action") or "status").strip() != "status":
                raise APIError(403, "仅管理员可修改流媒体账号与代理设置")
            if op == "ai-config" and body.get("save"):
                raise APIError(403, "仅管理员可修改 AI 大模型配置")
            if op == "download":
                if not eff_perms.get("allowDownload"):
                    raise APIError(403, "当前账号未获授权执行下载操作")
                req_src = str(body.get("source") or "").strip().lower()
                pk = self._platform_perm_key(req_src)
                if pk and not eff_perms.get(pk):
                    raise APIError(403, f"当前账号未获授权下载 {req_src.upper()} 音源")
            if op == "downloads":
                dl_act = str(body.get("action") or "list").strip()
                if not eff_perms.get("allowDownload"):
                    raise APIError(403, "当前账号未获授权访问下载管理")
                if dl_act in ("settings", "parallel"):
                    raise APIError(403, "仅管理员可修改服务器下载落盘与并发配置")
            if op == "library":
                lib_act = str(body.get("action") or "")
                if lib_act in self.ADMIN_ONLY_LIBRARY_ACTIONS:
                    raise APIError(403, "仅管理员可执行曲库整理操作")
                if lib_act.startswith("tidal-") and not eff_perms.get("allowTidal"):
                    raise APIError(403, "当前账号未获授权访问 TIDAL 网络源")
                if lib_act.startswith("qobuz-") and not eff_perms.get("allowQobuz"):
                    raise APIError(403, "当前账号未获授权访问 Qobuz 网络源")
                if lib_act.startswith("netease-") and not eff_perms.get("allowNetease"):
                    raise APIError(403, "当前账号未获授权访问网易云音乐网络源")

        if op == "web-users":
            act = str(body.get("action") or "list")
            if act == "list":
                return {
                    "users": self.auth.list_users(),
                    "usersDetailed": self.auth.list_users_detailed(),
                    "sessions": self.auth.list_sessions(),
                    "currentUser": username,
                }
            if act == "create":
                role_arg = body.get("role")
                perms_arg = body.get("permissions") if isinstance(body.get("permissions"), dict) else None
                try:
                    created = self.auth.upsert_user(
                        str(body.get("username") or ""),
                        str(body.get("password") or ""),
                        role=str(role_arg) if role_arg is not None and str(role_arg).strip() else None,
                        permissions=perms_arg,
                    )
                except ValueError as ve:
                    raise APIError(400, str(ve))
                return {
                    "ok": True,
                    "username": created,
                    "users": self.auth.list_users(),
                    "usersDetailed": self.auth.list_users_detailed(),
                }
            if act == "set-role":
                target_u = str(body.get("username") or "").strip().lower()
                new_role = str(body.get("role") or "").strip().lower()
                if target_u == (username or "").strip().lower() and new_role != "admin":
                    raise APIError(400, "不能取消当前登录账号的管理员权限")
                try:
                    role = self.auth.set_user_role(target_u, new_role)
                except ValueError as ve:
                    raise APIError(400, str(ve))
                return {
                    "ok": True,
                    "username": target_u,
                    "role": role,
                    "users": self.auth.list_users(),
                    "usersDetailed": self.auth.list_users_detailed(),
                }
            if act == "delete":
                target_u = str(body.get("username") or "").strip().lower()
                if target_u and target_u == (username or "").strip().lower():
                    raise APIError(400, "不能删除当前正在登录的账号")
                try:
                    self.auth.delete_user(target_u)
                except ValueError as ve:
                    raise APIError(400, str(ve))
                return {
                    "ok": True,
                    "users": self.auth.list_users(),
                    "usersDetailed": self.auth.list_users_detailed(),
                }
            raise APIError(400, f"未知 web-users 操作: {act}")

        if op == "sources":
            return self._handle_sources(body)
        if op == "library-scan":
            return self.store.start_scan(str(body.get("sourceId") or ""))
        if op == "library":
            return self._handle_library(body, slim=slim, session_key=skey, username=username)
        if op == "queue":
            return self._handle_queue_page(body, session_key=skey)
        if op == "files":
            return self.store.list_roots_for_explorer()
        if op == "file-directory":
            return self.store.browse_directory(
                source_id=str(body.get("root") or ""),
                path=str(body.get("path") or ""),
                preview=str(body.get("preview") or ""),
                name=str(body.get("name") or ""),
                track_id=int(body.get("id") or 0),
            )
        if op == "central-relay":
            if not self.central:
                raise APIError(500, "云中枢桥接器未初始化")
            act = str(body.get("action") or "status")
            try:
                if act == "status":
                    return self.central.status()
                if act == "login":
                    return self.central.login(
                        username=str(body.get("username") or ""),
                        password=str(body.get("password") or ""),
                        device_name=str(body.get("deviceName") or "家庭无损音乐服务器"),
                        origin=str(body.get("origin") or "https://music.5ifly.art"),
                    )
                if act == "disconnect":
                    return self.central.disconnect()
                raise APIError(400, f"未知 central-relay 操作: {act}")
            except APIError:
                raise
            except Exception as err:
                raise APIError(400, str(err))
        if op == "mcp-config":
            if body.get("rotate"):
                self.mcp_token = secrets.token_urlsafe(24)
                self.store.set_kv("mcp_api_token", self.mcp_token)
            return {
                "token": self.mcp_token,
                "toolsCount": len(MCP_TOOLS),
                "tools": [t["name"] for t in MCP_TOOLS],
            }
        if op == "streaming-auth":
            return self._handle_streaming_auth(body)
        if op == "download":
            try:
                return self.downloads.enqueue_request(body)
            except Exception as err:
                raise APIError(400, str(err))
        if op == "downloads":
            try:
                return self.downloads.handle_action(body)
            except Exception as err:
                raise APIError(400, str(err))
        if op == "ai-config":
            return self._handle_ai_config(body)
        if op == "ai":
            return self._handle_ai_call(body)
        if op == "client-sync":
            return self._handle_client_sync(body, session_key=skey, username=username)
        if op == "handoff":
            return self._handle_handoff(body, session_key=skey, username=username)
        if op == "peq":
            return self._handle_peq(body, username=username)
        if op == "listening-stats":
            act = str(body.get("action") or "get").strip().lower()
            if act == "record":
                tid = int(body.get("trackId") or body.get("id") or 0)
                if tid:
                    self.store.record_play(
                        tid,
                        played_ms=int(body.get("playedMs") or 0),
                        device=str(body.get("device") or "client"),
                        username=username,
                    )
                return {"ok": True}
            return self.store.get_listening_stats(
                days=int(body.get("days", 30) or 30),
                username=str(body.get("username") or ""),
            )
        if op == "profile-sync":
            return self.store.sync_profile(
                favorites_add=body.get("favoritesAdd"),
                favorites_remove=body.get("favoritesRemove"),
                playlists_in=body.get("playlists"),
                playlists_delete=body.get("playlistsDelete"),
                history_in=body.get("history"),
                device=str(body.get("device") or ""),
                username=username,
            )

        # Transport & Queue Mutations (Isolated Per Browser Session!)
        with self.lock:
            ps = self._get_session_locked(skey)
            if op == "toggle":
                if ps.index < 0 and ps.queue:
                    self._select_index_locked(0, play=True, ps=ps)
                elif ps.index >= 0:
                    ps.position_ms = self.current_position_ms_locked(ps)
                    ps.state_time = time.time()
                    ps.playing = not ps.playing
            elif op == "play":
                idx = int(body.get("index", 0))
                offset = int(body.get("offset", 0))
                target = idx + offset if "offset" in body else idx
                self._select_index_locked(target, play=True, ps=ps)
            elif op == "next":
                if ps.queue:
                    if ps.index + 1 < len(ps.queue):
                        self._select_index_locked(ps.index + 1, play=True, ps=ps)
                    elif ps.repeat == 1:
                        self._select_index_locked(0, play=True, ps=ps)
                    else:
                        ps.position_ms = ps.duration_ms
                        ps.playing = False
            elif op == "previous":
                if ps.queue:
                    if self.current_position_ms_locked(ps) > 4000:
                        ps.position_ms = 0
                        ps.state_time = time.time()
                    elif ps.index > 0:
                        self._select_index_locked(ps.index - 1, play=True, ps=ps)
                    else:
                        self._select_index_locked(len(ps.queue) - 1 if ps.repeat == 1 else 0, play=True, ps=ps)
            elif op == "seek":
                ms = max(0, int(body.get("ms", 0)))
                if ps.duration_ms > 0:
                    ms = min(ms, ps.duration_ms)
                ps.position_ms = ms
                ps.state_time = time.time()
            elif op == "volume":
                ps.volume = max(0, min(100, int(body.get("value", ps.volume))))
                self._persist_queue_locked(ps)
            elif op == "shuffle":
                ps.shuffle = not ps.shuffle
                if ps.queue:
                    cur = ps.queue[ps.index] if 0 <= ps.index < len(ps.queue) else None
                    if ps.shuffle:
                        ps.unshuffled_queue = list(ps.queue)
                        rest = [t for i, t in enumerate(ps.queue) if i != ps.index]
                        random.shuffle(rest)
                        ps.queue = ([cur] + rest) if cur else rest
                        ps.index = 0 if cur else -1
                    elif ps.unshuffled_queue:
                        ps.queue = list(ps.unshuffled_queue)
                        if cur:
                            for i, t in enumerate(ps.queue):
                                if t["id"] == cur["id"]:
                                    ps.index = i
                                    break
                    ps.queue_revision += 1
                self._persist_queue_locked(ps)
            elif op == "repeat":
                ps.repeat = (ps.repeat + 1) % 3
                self._persist_queue_locked(ps)
            elif op == "clear":
                ps.queue = []
                ps.unshuffled_queue = []
                ps.index = -1
                ps.playing = False
                ps.position_ms = 0
                ps.duration_ms = 0
                ps.queue_revision += 1
                self._persist_queue_locked(ps)
            elif op == "remove":
                idx = int(body.get("index", -1))
                if 0 <= idx < len(ps.queue):
                    ps.queue.pop(idx)
                    if not ps.queue:
                        ps.index = -1
                        ps.playing = False
                    elif idx < ps.index:
                        ps.index -= 1
                    elif idx == ps.index:
                        self._select_index_locked(min(idx, len(ps.queue) - 1), play=ps.playing, ps=ps)
                    ps.queue_revision += 1
                    self._persist_queue_locked(ps)
            elif op == "move":
                src_i = int(body.get("from", -1))
                dst_i = int(body.get("to", -1))
                if 0 <= src_i < len(ps.queue) and 0 <= dst_i < len(ps.queue) and src_i != dst_i:
                    cur_id = ps.queue[ps.index]["id"] if 0 <= ps.index < len(ps.queue) else None
                    item = ps.queue.pop(src_i)
                    ps.queue.insert(dst_i, item)
                    if cur_id is not None:
                        for i, t in enumerate(ps.queue):
                            if t["id"] == cur_id:
                                ps.index = i
                                break
                    ps.queue_revision += 1
                    self._persist_queue_locked(ps)
            elif op == "add":
                raw_ids = body.get("tracks") or (body.get("ids") if isinstance(body.get("ids"), list) else [body.get("track") or body.get("id")])
                play_next = bool(body.get("next", False))
                added = [self._hydrate_track(x) for x in raw_ids if x is not None]
                added = [x for x in added if x is not None]
                if added:
                    was_empty = len(ps.queue) == 0
                    if play_next and 0 <= ps.index < len(ps.queue):
                        for offset_i, tr in enumerate(added):
                            ps.queue.insert(ps.index + 1 + offset_i, tr)
                    else:
                        ps.queue.extend(added)
                    ps.queue_revision += 1
                    if was_empty:
                        self._select_index_locked(0, play=True, ps=ps)
                    else:
                        self._persist_queue_locked(ps)
            elif op == "quality":
                try:
                    q_val = int(body.get("value", ps.quality))
                    if q_val in (0, 1, 2, 3):
                        ps.quality = q_val
                        self._persist_queue_locked(ps)
                except (TypeError, ValueError):
                    pass
            elif op == "warm-next":
                tid = int(body.get("id") or 0)
                q_req = int(body.get("quality", ps.quality) or 0)
                if tid < 0:
                    self.audio_cache.warm_track_async(tid, quality=q_req)
                return {"ok": True}
            else:
                raise APIError(400, f"不支持的控制指令: {op}")

            return self.build_state(slim=slim, session_key=skey, username=username)

    def _handle_client_sync(self, body: dict, session_key: str = "", username: str = "") -> dict:
        skey = session_key or self.DEFAULT_SESSION_KEY
        with self.lock:
            ps = self._get_session_locked(skey)
            track_id = body.get("trackId")
            cur = ps.queue[ps.index] if 0 <= ps.index < len(ps.queue) else None
            if cur and track_id is not None and int(track_id) != int(cur["id"]):
                return self.build_state(slim=True, session_key=skey, username=username)
            if "duration" in body and int(body["duration"] or 0) > 0:
                ps.duration_ms = int(body["duration"])
                if cur and not cur.get("duration"):
                    cur["duration"] = round(ps.duration_ms / 1000)
            if "position" in body:
                ps.position_ms = max(0, int(body["position"] or 0))
                ps.state_time = time.time()
            if "playing" in body and isinstance(body["playing"], bool):
                ps.playing = body["playing"]
                ps.state_time = time.time()
            if body.get("ended") and ps.queue and ps.index >= 0:
                if ps.repeat == 2:
                    ps.position_ms = 0
                    ps.state_time = time.time()
                    ps.playing = True
                elif ps.index + 1 < len(ps.queue):
                    self._select_index_locked(ps.index + 1, play=True, ps=ps)
                elif ps.repeat == 1:
                    self._select_index_locked(0, play=True, ps=ps)
                else:
                    ps.playing = False
                    ps.position_ms = 0
            # Keep user's cross-device handoff snapshot fresh when Web player syncs position
            cur_after = ps.queue[ps.index] if 0 <= ps.index < len(ps.queue) else None
            if cur_after and int(cur_after.get("id") or 0) < 0:
                pos_now = int(self.current_position_ms_locked(ps))
                if pos_now >= 15000:
                    try:
                        self.store.record_play(int(cur_after["id"]), played_ms=pos_now, device="Web 无损播放端", username=username)
                    except Exception:
                        pass
                if username:
                    self._save_handoff_snapshot_locked(username, ps, device_name="Web 无损播放端")
            return self.build_state(slim=True, session_key=skey, username=username)

    def _save_handoff_snapshot_locked(self, username: str, ps: PlayerClientSession, device_name: str = "Web 无损播放端") -> dict:
        cur = ps.queue[ps.index] if 0 <= ps.index < len(ps.queue) else None
        if not cur:
            return {}
        start = max(0, ps.index - 15)
        slice_q = ps.queue[start:start + 60]
        rel_idx = max(0, min(len(slice_q) - 1, ps.index - start))
        snap = {
            "trackId": int(cur.get("id") or 0),
            "title": str(cur.get("title") or ""),
            "artist": str(cur.get("artist") or ""),
            "album": str(cur.get("album") or ""),
            "queueIds": [int(t.get("id") or 0) for t in slice_q if int(t.get("id") or 0) != 0],
            "index": rel_idx,
            "positionMs": int(self.current_position_ms_locked(ps)),
            "playing": bool(ps.playing),
            "deviceName": str(device_name or "Web 无损播放端")[:64],
            "updatedAt": int(time.time()),
        }
        try:
            self.store.set_kv(f"handoff_v1:{username.lower()}", json.dumps(snap, ensure_ascii=False, separators=(",", ":")))
        except Exception:
            pass
        return snap

    def _handle_handoff(self, body: dict, session_key: str = "", username: str = "") -> dict:
        uname = (username or "").strip().lower() or "default"
        action = str(body.get("action") or "get").strip().lower()
        kv_key = f"handoff_v1:{uname}"

        if action in ("push", "save"):
            # Either explicit track/queue payload (from Android APK) or current Web session
            tid = int(body.get("trackId") or 0)
            if tid != 0:
                q_ids_raw = body.get("queueIds") or [tid]
                q_ids = []
                for x in q_ids_raw[:80]:
                    try:
                        q_ids.append(int(x))
                    except Exception:
                        pass
                if not q_ids:
                    q_ids = [tid]
                idx = max(0, min(len(q_ids) - 1, int(body.get("index", 0) or 0)))
                rec = self.store.get_track_record(tid) if tid < 0 else None
                meta = (rec.get("meta") or {}) if rec else {}
                snap = {
                    "trackId": tid,
                    "title": str(body.get("title") or meta.get("title") or ""),
                    "artist": str(body.get("artist") or meta.get("artist") or ""),
                    "album": str(body.get("album") or meta.get("album") or ""),
                    "queueIds": q_ids,
                    "index": idx,
                    "positionMs": max(0, int(body.get("positionMs", 0) or 0)),
                    "playing": bool(body.get("playing", True)),
                    "deviceName": str(body.get("deviceName") or "移动端 APK")[:64],
                    "updatedAt": int(time.time()),
                }
                self.store.set_kv(kv_key, json.dumps(snap, ensure_ascii=False, separators=(",", ":")))
                return {"ok": True, "handoff": snap}
            with self.lock:
                ps = self._get_session_locked(session_key or self.DEFAULT_SESSION_KEY)
                snap = self._save_handoff_snapshot_locked(uname, ps, device_name=str(body.get("deviceName") or "Web 无损播放端"))
                if not snap:
                    raise APIError(400, "当前没有正在播放的曲目可推送")
                return {"ok": True, "handoff": snap}

        raw = self.store.get_kv(kv_key, "")
        snap = None
        if raw:
            try:
                snap = json.loads(raw)
            except Exception:
                snap = None

        if not snap:
            # Fallback to the user's most recently active Web Player session
            with self.lock:
                best_ps = None
                for sk, ps in self._sessions.items():
                    if ps.queue and 0 <= ps.index < len(ps.queue) and (ps.username.lower() == uname or sk == session_key):
                        if best_ps is None or ps.last_active > best_ps.last_active:
                            best_ps = ps
                if best_ps is not None:
                    snap = self._save_handoff_snapshot_locked(uname, best_ps)

        if action == "get":
            return {"ok": True, "handoff": snap}

        if action == "resume":
            if not snap or not snap.get("queueIds"):
                raise APIError(404, "暂无可接力的跨端播放记录")
            hydrated = []
            for qid in snap["queueIds"][:80]:
                tr = self._hydrate_track(qid)
                if tr:
                    hydrated.append(tr)
            if not hydrated:
                raise APIError(404, "接力记录中的曲目已不在当前曲库中")
            target_tid = int(snap.get("trackId") or 0)
            target_idx = int(snap.get("index") or 0)
            for i, tr in enumerate(hydrated):
                if int(tr.get("id") or 0) == target_tid:
                    target_idx = i
                    break
            target_idx = max(0, min(len(hydrated) - 1, target_idx))
            pos_ms = max(0, int(snap.get("positionMs") or 0))
            with self.lock:
                ps = self._get_session_locked(session_key or self.DEFAULT_SESSION_KEY)
                ps.queue = hydrated
                ps.unshuffled_queue = list(hydrated)
                ps.shuffle = False
                ps.queue_revision += 1
                self._select_index_locked(target_idx, play=True, ps=ps)
                ps.position_ms = pos_ms
                ps.state_time = time.time()
                self._persist_queue_locked(ps)
                return self.build_state(slim=False, session_key=ps.session_key, username=username)

        raise APIError(400, f"未知 handoff 操作: {action}")

    def _handle_queue_page(self, body: dict, session_key: str = "") -> dict:
        skey = session_key or self.DEFAULT_SESSION_KEY
        with self.lock:
            ps = self._get_session_locked(skey)
            total = len(ps.queue)
            limit = max(1, min(int(body.get("limit", 100)), 300))
            if body.get("aroundCurrent") and ps.index >= 0:
                offset = max(0, min(ps.index - limit // 3, max(0, total - limit)))
            else:
                offset = max(0, min(int(body.get("offset", 0)), max(0, total)))
            items = ps.queue[offset:offset + limit]
            return {
                "revision": ps.queue_revision,
                "offset": offset,
                "total": total,
                "index": ps.index,
                "hasPrev": offset > 0,
                "hasMore": offset + len(items) < total,
                "items": items,
            }

    def _handle_sources(self, body: dict) -> dict:
        action = str(body.get("action") or "list")
        if action == "list":
            return {
                "sources": self.store.list_sources(redact_secrets=True),
                "scan": dict(self.store.scan_status),
            }
        if action == "test":
            try:
                return self.store.test_source_config(
                    kind=str(body.get("kind") or "webdav"),
                    config=body.get("config") or {},
                    existing_id=str(body.get("id") or ""),
                )
            except Exception as err:
                raise APIError(400, str(err))
        if action == "save":
            try:
                res = self.store.save_source(body)
                saved_src = self.store.get_source_raw(res["id"])
                if body.get("scanNow", True) and (not saved_src or saved_src["enabled"]):
                    self.store.start_scan(res["id"])
                res["scan"] = dict(self.store.scan_status)
                return res
            except Exception as err:
                raise APIError(400, str(err))
        if action in ("toggle", "set-enabled", "enable", "disable"):
            sid = str(body.get("id") or "")
            if not sid:
                raise APIError(400, "缺少音源 ID")
            try:
                if action == "enable":
                    new_state = True
                elif action == "disable":
                    new_state = False
                elif "enabled" in body:
                    new_state = bool(body.get("enabled"))
                else:
                    cur = self.store.get_source_raw(sid)
                    if not cur:
                        raise ValueError(f"音源不存在: {sid}")
                    new_state = not bool(cur["enabled"])
                return self.store.set_source_enabled(sid, new_state)
            except Exception as err:
                raise APIError(400, str(err))
        if action == "delete":
            sid = str(body.get("id") or "")
            if not sid:
                raise APIError(400, "缺少音源 ID")
            return self.store.delete_source(sid)
        if action == "scan":
            return self.store.start_scan(str(body.get("id") or ""))
        raise APIError(400, f"未知 sources 操作: {action}")

    def _handle_streaming_auth(self, body: dict) -> dict:
        action = str(body.get("action") or "status").strip()
        try:
            if action == "status":
                return self.hub.status_summary()
            if action == "save-proxy":
                cfg = self.hub.save_proxy_config(bool(body.get("enabled", False)), str(body.get("url") or ""))
                return {"proxy": cfg, "status": self.hub.status_summary()}
            if action == "test-proxy":
                return self.hub.test_proxy(str(body.get("url") or ""), enabled=bool(body.get("enabled", True)))
            if action == "tidal-device-start":
                return self.hub.tidal_device_start()
            if action == "tidal-device-poll":
                res = self.hub.tidal_device_poll()
                if not res.get("pending"):
                    res["resumedDownloads"] = self.downloads.on_platform_reauthenticated("tidal")
                return res
            if action == "tidal-token":
                st = self.hub.tidal_login_token(str(body.get("accessToken") or ""), str(body.get("refreshToken") or ""))
                return {"status": st, "resumedDownloads": self.downloads.on_platform_reauthenticated("tidal")}
            if action == "tidal-logout":
                return {"status": self.hub.tidal_logout()}
            if action == "qobuz-oauth-url":
                return self.hub.qobuz_oauth_url()
            if action == "qobuz-login":
                st = self.hub.qobuz_login(
                    email=str(body.get("email") or ""),
                    password=str(body.get("password") or ""),
                    user_auth_token=str(body.get("token") or ""),
                    user_id=str(body.get("userId") or ""),
                )
                return {
                    "status": st,
                    "addedCount": st.get("addedCount", 1),
                    "partialErrors": st.get("partialErrors", []),
                    "resumedDownloads": self.downloads.on_platform_reauthenticated("qobuz"),
                }
            if action == "qobuz-remove":
                return {"status": self.hub.qobuz_remove_account(str(body.get("accountId") or ""))}
            if action == "qobuz-logout":
                return {"status": self.hub.qobuz_logout()}
            if action == "netease-qr-start":
                return self.hub.netease_qr_start()
            if action == "netease-qr-poll":
                res = self.hub.netease_qr_poll()
                if not res.get("pending"):
                    res["resumedDownloads"] = self.downloads.on_platform_reauthenticated("netease")
                return res
            if action == "netease-cookie":
                res = self.hub.netease_login_cookie(str(body.get("cookie") or ""))
                res["resumedDownloads"] = self.downloads.on_platform_reauthenticated("netease")
                return res
            if action == "netease-logout":
                return {"status": self.hub.netease_logout()}
        except Exception as err:
            raise APIError(400, str(err))
        raise APIError(400, f"未知流媒体认证操作: {action}")

    def _handle_library(self, body: dict, slim: bool = False, session_key: str = "", username: str = "") -> dict:
        action = str(body.get("action") or "local")
        skey = session_key or self.DEFAULT_SESSION_KEY

        if action == "local":
            res = self.store.mirror.query_local(DEVICE_ID, body) or {"tracks": [], "groups": [], "total": 0, "next": -1, "playlists": []}
            if body.get("group") and res.get("tracks"):
                self.store.trigger_enrich_tracks([t["id"] for t in res["tracks"][:20]])
            return res

        if action == "classical":
            res = self.store.mirror.query_classical(DEVICE_ID, body) or {
                "stats": {"works": 0, "composers": 0, "performers": 0, "albums": 0, "tracks": 0},
                "composers": [], "performers": [], "albums": [], "works": [], "shuffledTracks": [],
            }
            if body.get("album") and res.get("tracks"):
                self.store.trigger_enrich_tracks([t["id"] for t in res["tracks"][:20]])
            return res

        if action == "recent":
            tracks = self.store.recent_tracks(limit=int(body.get("limit", 100)))
            return {"tracks": tracks, "total": len(tracks), "next": -1}

        if action == "play-list":
            raw_tracks = body.get("tracks") or []
            hydrated = [self._hydrate_track(t) for t in raw_tracks]
            hydrated = [t for t in hydrated if t is not None]
            if not hydrated:
                raise APIError(400, "没有可播放的曲目")
            shuffle_req = bool(body.get("shuffle", False))
            start_idx = max(0, min(int(body.get("index", 0)), len(hydrated) - 1))
            with self.lock:
                ps = self._get_session_locked(skey)
                ps.unshuffled_queue = list(hydrated)
                if shuffle_req:
                    ps.shuffle = True
                    picked = hydrated[start_idx] if "index" in body else random.choice(hydrated)
                    rest = [t for t in hydrated if t["id"] != picked["id"]]
                    random.shuffle(rest)
                    ps.queue = [picked] + rest
                    ps.queue_revision += 1
                    self._select_index_locked(0, play=True, ps=ps)
                else:
                    ps.queue = hydrated
                    ps.queue_revision += 1
                    self._select_index_locked(start_idx, play=True, ps=ps)
                return self.build_state(slim=False, session_key=skey, username=username)

        if action == "song":
            tr = self._hydrate_track(body.get("track") or body.get("id"))
            if not tr:
                raise APIError(404, "找不到该曲目")
            mode = str(body.get("mode") or "play").lower()
            with self.lock:
                ps = self._get_session_locked(skey)
                if mode == "next":
                    was_empty = len(ps.queue) == 0
                    insert_at = ps.index + 1 if 0 <= ps.index < len(ps.queue) else len(ps.queue)
                    ps.queue.insert(insert_at, tr)
                    ps.queue_revision += 1
                    if was_empty:
                        self._select_index_locked(0, play=True, ps=ps)
                    else:
                        self._persist_queue_locked(ps)
                    return self.build_state(slim=False, session_key=skey, username=username)

                for i, existing in enumerate(ps.queue):
                    if existing["id"] == tr["id"]:
                        self._select_index_locked(i, play=True, ps=ps)
                        return self.build_state(slim=False, session_key=skey, username=username)
                insert_at = ps.index + 1 if 0 <= ps.index < len(ps.queue) else len(ps.queue)
                ps.queue.insert(insert_at, tr)
                ps.queue_revision += 1
                self._select_index_locked(insert_at, play=True, ps=ps)
                return self.build_state(slim=False, session_key=skey, username=username)

        if action == "lyrics":
            tid = int(body.get("id", 0))
            if tid > 0:
                plat, _ = classify_online_track_id(tid)
                res = {"lyrics": "", "subtitles": ""}
                if plat == "tidal":
                    res = self.hub.tidal_lyrics(tid)
                elif plat == "netease":
                    res = self.hub.netease_lyrics(tid)
                if not res.get("lyrics"):
                    with self.lock:
                        ps = self._get_session_locked(skey)
                        q_tr = next((t for t in ps.queue if int(t.get("id") or 0) == tid), None)
                    if q_tr and q_tr.get("title"):
                        q_str = f"{q_tr.get('title')} {q_tr.get('artist') or ''}".strip()
                        try:
                            lrc_url = "https://lrclib.net/api/search?" + urllib.parse.urlencode({"q": q_str})
                            req = urllib.request.Request(lrc_url, headers={"User-Agent": "ListeningRoomWeb/1.0"})
                            with urllib.request.urlopen(req, timeout=6) as r:
                                items = json.loads(r.read().decode("utf-8"))
                                for it in (items or [])[:3]:
                                    txt = it.get("syncedLyrics") or it.get("plainLyrics") or ""
                                    if txt:
                                        res = {"lyrics": txt, "subtitles": it.get("syncedLyrics") or ""}
                                        break
                        except Exception:
                            pass
                return self._attach_cached_lyrics_translation(tid, res)
            res = self.store.read_lyrics(tid, guide=False)
            return self._attach_cached_lyrics_translation(tid, res)

        if action == "lyrics-translate":
            tid = int(body.get("id", 0))
            raw_lrc = str(body.get("lyrics") or "").strip()
            force = bool(body.get("force", False))
            return self._translate_lyrics_with_ai(tid, raw_lrc=raw_lrc, force=force, session_key=skey)

        if action == "listening-guide":
            tid = int(body.get("id", 0))
            if body.get("generate"):
                return self._start_listening_guide_job(tid)
            if body.get("job"):
                job = self._ai_jobs.get(str(body["job"]))
                if not job:
                    raise APIError(404, "导聆任务不存在")
                return job
            return self.store.read_lyrics(tid, guide=True)

        if action == "lyrics-missing":
            return self.store.mirror.query_lyrics_missing(DEVICE_ID, body) or {"tracks": [], "total": 0, "next": -1}

        if action == "lyrics-candidates":
            return self._search_lyrics_candidates(
                int(body.get("id", 0)),
                custom_title=str(body["title"]).strip() if "title" in body and body.get("title") is not None else None,
                custom_artist=str(body["artist"]).strip() if "artist" in body and body.get("artist") is not None else None,
                custom_query=str(body.get("query") or "").strip(),
            )

        if action == "lyrics-preview":
            cand_id = str(body.get("track") or "")
            source = str(body.get("source") or "")
            return self._fetch_candidate_lyrics(source, cand_id)

        if action == "verify-lossless":
            ids = body.get("ids") or ([body["id"]] if body.get("id") else [])
            return self._verify_tracks_lossless(ids, actor=username)

        if action == "release-radar":
            return self._get_release_radar()

        if action == "release-radar-scan":
            return self._trigger_release_radar_scan(
                custom_artists=body.get("artists"),
                sync=bool(body.get("sync", False)),
                actor=username,
            )

        if action == "release-radar-watchlist":
            return self._save_release_radar_config(
                watchlist=body.get("watchlist"),
                auto_scan_hours=body.get("autoScanHours"),
                actor=username,
            )

        if action == "lyrics-save":
            tid = int(body.get("id", 0))
            cand_id = str(body.get("track") or "")
            source = str(body.get("source") or "")
            text = str(body.get("lyrics") or "").strip()
            if not text and cand_id:
                fetched = self._fetch_candidate_lyrics(source, cand_id)
                text = (fetched.get("synced") or "").strip()
                if not text and (body.get("plain") or not fetched.get("synced")):
                    text = (fetched.get("plain") or fetched.get("lyrics") or "").strip()
            if not text:
                raise APIError(400, "歌词内容为空")
            res = self.store.save_lyrics(tid, text, guide=False)
            with self.lock:
                for ps in self._sessions.values():
                    changed = False
                    for qlist in (ps.queue, ps.unshuffled_queue):
                        for qt in qlist:
                            if int(qt.get("id") or 0) == tid:
                                qt["lyrics"] = "synced"
                                changed = True
                    if changed:
                        ps.queue_revision += 1
            return res

        if action == "listening-stats":
            return self.store.get_listening_stats(
                days=int(body.get("days", 30) or 30),
                username=str(body.get("username") or ""),
            )
        if action == "lyrics-status":
            with self._enrich_lock:
                st = dict(self._enrich_state)
            return {"running": st["running"], "done": st["done"], "total": st["total"], "matched": st["fixed"], "current": st["current"]}
        if action == "lyrics-stop":
            st = self._stop_batch_enrich()
            return {"running": st["running"], "done": st["done"], "total": st["total"], "matched": st["fixed"]}
        if action == "lyrics-fill":
            st = self._start_batch_enrich(mode="lyrics", limit=int(body.get("limit", 100) or 100), actor=username)
            return {"running": st["running"], "done": st["done"], "total": st["total"], "matched": st["fixed"]}

        if action == "album-notes":
            tid = int(body.get("id", 0))
            rec = self.store.get_track_record(tid)
            album_key = (rec["meta"].get("album") or str(tid)).lower() if rec else str(tid)
            if "notes" in body and body.get("notes"):
                self.store.set_kv(f"album_notes:{album_key}", json.dumps(body["notes"], ensure_ascii=False))
                return {"ok": True}
            saved = self.store.get_kv(f"album_notes:{album_key}", "")
            if saved:
                try:
                    return {"notes": json.loads(saved)}
                except Exception:
                    return {"notes": saved}
            return {"notes": None}

        if action == "create":
            return self.store.create_playlist(str(body.get("name") or ""))
        if action == "delete":
            return self.store.delete_playlist(str(body.get("name") or body.get("playlist") or ""))
        if action == "playlist-add":
            ids = body.get("ids") if isinstance(body.get("ids"), list) else [body.get("id")]
            return self.store.playlist_modify(str(body.get("playlist") or ""), [int(x) for x in ids if x is not None], add=True)
        if action == "playlist-remove":
            ids = body.get("ids") if isinstance(body.get("ids"), list) else [body.get("id")]
            return self.store.playlist_modify(str(body.get("playlist") or ""), [int(x) for x in ids if x is not None], add=False)
        if action == "local-favorite":
            return self.store.toggle_favorite(int(body.get("id", 0)), body.get("favorite"))
        if action == "genre-update":
            return self.store.update_genres(body.get("albumGenres"), body.get("trackGenres"))

        # Cloud Streaming Services (TIDAL + Qobuz + NetEase)
        q = str(body.get("query") or "").strip()
        offset = max(0, int(body.get("offset", 0) or 0))
        kind = str(body.get("kind") or "ALBUM").upper()
        col_id = str(body.get("collection") or body.get("id") or "")
        try:
            if action == "tidal-search":
                return {"tracks": self.hub.tidal_search_tracks(q, offset)}
            if action == "tidal-collections":
                return {"collections": self.hub.tidal_collections(kind, q, offset)}
            if action == "tidal-collection":
                return {"tracks": self.hub.tidal_collection_tracks(kind, col_id, offset)}
            if action == "tidal-artist-albums":
                return {"collections": self.hub.tidal_artist_albums(col_id)}
            if action == "tidal-favorites":
                return self.hub.tidal_favorites(offset)
            if action == "tidal-favorite":
                return self.hub.tidal_toggle_favorite(int(body.get("id", 0)), bool(body.get("enabled", True)))
            if action == "tidal-audio-spec":
                spec = self.hub.tidal_resolve_stream(int(body.get("id", 0)))
                return {"bitDepth": spec.get("bitDepth", 0), "sampleRate": spec.get("sampleRate", 0)}

            if action == "qobuz-search":
                return {"tracks": self.hub.qobuz_search_tracks(q, offset)}
            if action == "qobuz-collections":
                return {"collections": self.hub.qobuz_collections(kind, q, offset)}
            if action == "qobuz-collection":
                return {"tracks": self.hub.qobuz_collection_tracks(kind, col_id, offset)}
            if action == "qobuz-artist-albums":
                return {"collections": self.hub.qobuz_artist_albums(col_id)}

            if action == "netease-recommended":
                return self.hub.netease_recommended()
            if action == "netease-search":
                return {"tracks": self.hub.netease_search_tracks(q, offset)}
            if action == "netease-collections":
                return {"collections": self.hub.netease_collections(kind, q, offset)}
            if action == "netease-collection":
                return {"tracks": self.hub.netease_collection_tracks(kind, col_id, offset)}
            if action == "netease-artist-albums":
                return {"collections": self.hub.netease_artist_albums(col_id)}
        except Exception as err:
            raise APIError(400, str(err))

        return {"ok": True}

    @staticmethod
    def _clean_lyrics_title(title: str) -> str:
        s = re.sub(r"\s*[\(\[（【][^)\]）】]*(?:live|remaster|deluxe|version|ver\.|edit|mix|现场|伴奏)[^)\]）】]*[\)\]）】]", "", title or "", flags=re.IGNORECASE)
        return re.sub(r"\s+", " ", s).strip()

    @staticmethod
    def _norm_lyrics_key(text: str) -> str:
        return re.sub(r"[\s\-_.,'\"!?()（）【】\[\]/·•]+", "", (text or "").lower())

    @staticmethod
    def _is_synced_lrc(text: str) -> bool:
        return bool(re.search(r"(?m)^\s*\[\d{1,4}:\d{2}", text or ""))

    def _fetch_candidate_lyrics(self, source: str, cand_id: str) -> dict:
        cached = self._lrc_candidates_cache.get(cand_id)
        if cached:
            synced = str(cached.get("synced") or "").strip()
            plain = str(cached.get("plain") or "").strip()
            if not synced and not plain:
                raw = str(cached.get("lyrics") or "").strip()
                if self._is_synced_lrc(raw):
                    synced = raw
                else:
                    plain = raw
            return {"synced": synced, "plain": plain, "lyrics": synced or plain, "subtitles": synced}

        src_low = (source or "").strip().lower()
        raw_text = ""
        try:
            if cand_id.startswith("netease:") or src_low in ("网易云", "netease"):
                tid = int(cand_id.split(":", 1)[1]) if ":" in cand_id else int(cand_id)
                res = self.hub.netease_lyrics(tid)
                raw_text = str(res.get("subtitles") or res.get("lyrics") or "").strip()
            elif cand_id.startswith("tidal:") or src_low == "tidal":
                tid = int(cand_id.split(":", 1)[1]) if ":" in cand_id else int(cand_id)
                res = self.hub.tidal_lyrics(tid)
                raw_text = str(res.get("subtitles") or res.get("lyrics") or "").strip()
        except Exception:
            raw_text = ""

        synced = raw_text if self._is_synced_lrc(raw_text) else ""
        plain = "" if synced else raw_text
        if raw_text and cand_id:
            self._lrc_candidates_cache[cand_id] = {"synced": synced, "plain": plain, "lyrics": raw_text}
        return {"synced": synced, "plain": plain, "lyrics": raw_text, "subtitles": synced}

    def _search_lyrics_candidates(
        self,
        track_id: int,
        custom_title: str | None = None,
        custom_artist: str | None = None,
        custom_query: str = "",
    ) -> dict:
        rec = self.store.get_track_record(track_id)
        if not rec:
            raise APIError(404, "找不到该曲目")
        meta = rec["meta"]
        default_title = str(meta.get("title") or "").strip()
        default_artist = str(meta.get("artist") or "").strip()
        track_dur = int(meta.get("duration") or 0)

        search_title = custom_title if custom_title is not None else default_title
        search_artist = custom_artist if custom_artist is not None else default_artist
        q = f"{search_title} {search_artist}".strip() if (custom_title is not None or custom_artist is not None) else (
            custom_query or f"{default_title} {default_artist}".strip()
        )
        if not q:
            return {"candidates": []}

        # Keep cache bounded so long-running servers stay lean
        if len(self._lrc_candidates_cache) > 500:
            self._lrc_candidates_cache.clear()

        want_title_key = self._norm_lyrics_key(self._clean_lyrics_title(search_title or q))
        want_artist_key = self._norm_lyrics_key(search_artist)

        def is_match(c_title: str, c_artist: str, c_dur: int) -> bool:
            tk = self._norm_lyrics_key(self._clean_lyrics_title(c_title))
            if not want_title_key or not tk:
                return False
            title_ok = (tk == want_title_key) or (want_title_key in tk) or (tk in want_title_key)
            if not title_ok:
                return False
            if want_artist_key:
                ak = self._norm_lyrics_key(c_artist)
                if ak and (want_artist_key not in ak and ak not in want_artist_key):
                    return False
            if track_dur > 0 and c_dur > 0 and abs(track_dur - c_dur) > 18:
                return False
            return True

        candidates: list[dict] = []
        seen_ids: set[str] = set()

        def run_query(query_text: str):
            # 1. NetEase Cloud Music (fast domestic gateway, best coverage for Chinese + popular songs)
            try:
                ne_tracks = self.hub.netease_search_tracks(query_text, 0)
                for t in (ne_tracks or [])[:10]:
                    cid = f"netease:{int(t['id'])}"
                    if cid in seen_ids:
                        continue
                    seen_ids.add(cid)
                    c_title = str(t.get("title") or "")
                    c_artist = str(t.get("artist") or "")
                    c_dur = int(t.get("duration") or 0)
                    candidates.append({
                        "id": cid,
                        "source": "网易云",
                        "title": c_title,
                        "artist": c_artist,
                        "album": str(t.get("album") or ""),
                        "duration": c_dur,
                        "synced": True,
                        "match": is_match(c_title, c_artist, c_dur),
                    })
            except Exception:
                pass

            # 2. LRCLIB (fast open lyrics DB, great for Western/international tracks)
            try:
                url = "https://lrclib.net/api/search?" + urllib.parse.urlencode({"q": query_text})
                req = urllib.request.Request(url, headers={"User-Agent": "ListeningRoomWeb/1.0"})
                with urllib.request.urlopen(req, timeout=5) as resp:
                    items = json.loads(resp.read().decode("utf-8"))
                    for it in (items or [])[:10]:
                        synced_txt = str(it.get("syncedLyrics") or "").strip()
                        plain_txt = str(it.get("plainLyrics") or "").strip()
                        lrc = synced_txt or plain_txt
                        if not lrc:
                            continue
                        cid = f"lrclib:{it.get('id')}"
                        if cid in seen_ids:
                            continue
                        seen_ids.add(cid)
                        self._lrc_candidates_cache[cid] = {
                            "synced": synced_txt,
                            "plain": plain_txt,
                            "lyrics": lrc,
                        }
                        c_title = str(it.get("trackName") or "")
                        c_artist = str(it.get("artistName") or "")
                        c_dur = round(float(it.get("duration") or 0))
                        candidates.append({
                            "id": cid,
                            "source": "LRCLIB",
                            "title": c_title,
                            "artist": c_artist,
                            "album": str(it.get("albumName") or ""),
                            "duration": c_dur,
                            "synced": bool(synced_txt),
                            "match": is_match(c_title, c_artist, c_dur),
                        })
            except Exception:
                pass

            # 3. TIDAL (when logged in)
            try:
                if self.hub.status_summary().get("tidal", {}).get("loggedIn"):
                    td_tracks = self.hub.tidal_search_tracks(query_text, 0)
                    for t in (td_tracks or [])[:6]:
                        cid = f"tidal:{int(t['id'])}"
                        if cid in seen_ids:
                            continue
                        seen_ids.add(cid)
                        c_title = str(t.get("title") or "")
                        c_artist = str(t.get("artist") or "")
                        c_dur = int(t.get("duration") or 0)
                        candidates.append({
                            "id": cid,
                            "source": "TIDAL",
                            "title": c_title,
                            "artist": c_artist,
                            "album": str(t.get("album") or ""),
                            "duration": c_dur,
                            "synced": True,
                            "match": is_match(c_title, c_artist, c_dur),
                        })
            except Exception:
                pass

        run_query(q)
        # If initial search with "(Live)" / bracketed noise found nothing, auto-retry with cleaned title
        if not candidates:
            cleaned = self._clean_lyrics_title(search_title)
            fallback_q = f"{cleaned} {search_artist}".strip() if cleaned else ""
            if fallback_q and fallback_q != q:
                run_query(fallback_q)
            if not candidates and cleaned and cleaned != q and cleaned != fallback_q:
                run_query(cleaned)

        candidates.sort(key=lambda c: (not c.get("match"), c.get("source") != "网易云"))
        return {"candidates": candidates}

    # ─── AI Configuration & Completion Jobs ───────────────────────────────

    def _handle_ai_config(self, body: dict) -> dict:
        if body.get("save"):
            cfg = body["save"]
            old = json.loads(self.store.get_kv("ai_config", "{}") or "{}")
            merged = {
                "provider": str(cfg.get("provider") or old.get("provider") or "deepseek"),
                "endpoint": str(cfg.get("endpoint") or old.get("endpoint") or "https://api.deepseek.com/v1").strip(),
                "model": str(cfg.get("model") or old.get("model") or "deepseek-chat").strip(),
                "apiKey": str(cfg.get("apiKey") or old.get("apiKey") or "").strip(),
            }
            self.store.set_kv("ai_config", json.dumps(merged, ensure_ascii=False))
            return {
                "configured": bool(merged["endpoint"] and merged["apiKey"] and merged["model"]),
                "provider": merged["provider"],
                "endpoint": merged["endpoint"],
                "model": merged["model"],
                "hasKey": bool(merged["apiKey"]),
            }
        cfg = json.loads(self.store.get_kv("ai_config", "{}") or "{}")
        return {
            "configured": bool(cfg.get("endpoint") and cfg.get("apiKey") and cfg.get("model")),
            "provider": cfg.get("provider") or "deepseek",
            "endpoint": cfg.get("endpoint") or "",
            "model": cfg.get("model") or "",
            "hasKey": bool(cfg.get("apiKey")),
        }

    # ─── AI Lyrics Translation Engine (Cached Bilingual LRC) ──────────────

    _LRC_TIME_RE = re.compile(r"\[(\d{1,4}):(\d{2})(?:[.:](\d{1,3}))?[^\]]{0,6}\]")
    _LRC_CREDIT_RE = re.compile(r"^[^:：]{1,14}[:：]")

    @classmethod
    def _lrc_strip_existing_translations(cls, lrc_text: str) -> str:
        """If an LRC already contains duplicate-timestamp second lines (translations), keep only the primary lines."""
        lines = (lrc_text or "").splitlines()
        out = []
        last_ts: str | None = None
        last_primary_kept = False
        for raw in lines:
            s = raw.strip()
            matches = list(cls._LRC_TIME_RE.finditer(s))
            if matches and matches[0].start() == 0:
                ts_prefix = s[: matches[-1].end()]
                content = s[matches[-1].end():].strip()
                if not content:
                    continue
                if len(matches) == 1 and ts_prefix == last_ts and last_primary_kept:
                    # Skip second line on identical timestamp (existing translation)
                    last_primary_kept = False
                    continue
                last_ts = ts_prefix
                last_primary_kept = True
                out.append(s)
            else:
                last_ts = None
                last_primary_kept = False
                out.append(raw)
        return "\n".join(out).strip()

    @classmethod
    def _lrc_has_bilingual(cls, lrc_text: str) -> bool:
        """True if at least 2 timestamps have a paired second line (translation)."""
        seen: dict[str, str] = {}
        pairs = 0
        for raw in (lrc_text or "").splitlines():
            s = raw.strip()
            matches = list(cls._LRC_TIME_RE.finditer(s))
            if not matches or matches[0].start() != 0:
                continue
            content = s[matches[-1].end():].strip()
            if not content:
                continue
            for m in matches:
                ts_key = f"{int(m.group(1)):02d}:{int(m.group(2)):02d}.{(m.group(3) or '00')[:2]}"
                prev = seen.get(ts_key)
                if prev is not None and prev != content:
                    pairs += 1
                    if pairs >= 2:
                        return True
                else:
                    seen[ts_key] = content
        return False

    @staticmethod
    def _lrc_norm_key(text: str) -> str:
        return re.sub(r"\s+", " ", str(text or "").strip()).lower()

    @classmethod
    def _merge_lrc_translations(cls, lrc_text: str, trans_map: dict[str, str]) -> str:
        if not lrc_text or not trans_map:
            return lrc_text
        out: list[str] = []
        has_any_ts = bool(cls._LRC_TIME_RE.search(lrc_text))
        for raw in lrc_text.splitlines():
            s = raw.strip()
            if not s:
                continue
            matches = list(cls._LRC_TIME_RE.finditer(s))
            if matches and matches[0].start() == 0:
                content = s[matches[-1].end():].strip()
                if not content:
                    continue
                tr = trans_map.get(cls._lrc_norm_key(content), "").strip()
                if len(matches) == 1:
                    out.append(s)
                    if tr and tr != content:
                        out.append(f"{s[:matches[0].end()]}{tr}")
                else:
                    # Expand multi-timestamp line so each timestamp pairs cleanly with its translation
                    for m in matches:
                        tag = m.group(0)
                        out.append(f"{tag}{content}")
                        if tr and tr != content:
                            out.append(f"{tag}{tr}")
            else:
                out.append(s)
                if not has_any_ts and not s.startswith("["):
                    tr = trans_map.get(cls._lrc_norm_key(s), "").strip()
                    if tr and tr != s:
                        out.append(tr)
        return "\n".join(out)

    @staticmethod
    def _lrc_hash(lrc_text: str) -> str:
        return hashlib.sha256((lrc_text or "").strip().encode("utf-8")).hexdigest()[:16]

    def _attach_cached_lyrics_translation(self, tid: int, res: dict) -> dict:
        if not isinstance(res, dict):
            return res
        out = dict(res)
        base_lrc = str(out.get("subtitles") or out.get("lyrics") or "").strip()
        if not base_lrc:
            out["hasTranslation"] = False
            out["translationSource"] = ""
            return out
        if self._lrc_has_bilingual(base_lrc):
            out["hasTranslation"] = True
            out["translationSource"] = "lrc"
            return out
        h = self._lrc_hash(base_lrc)
        cached_raw = self.store.get_kv(f"lrc_tr_v1:{tid}:{h}", "")
        if cached_raw:
            try:
                cached = json.loads(cached_raw)
                tmap = cached.get("map") if isinstance(cached, dict) else None
                if isinstance(tmap, dict) and tmap:
                    merged = self._merge_lrc_translations(base_lrc, tmap)
                    out["lyrics"] = merged
                    if out.get("subtitles") or self._LRC_TIME_RE.search(merged):
                        out["subtitles"] = merged
                    out["hasTranslation"] = True
                    out["translationSource"] = "ai"
                    return out
            except Exception:
                pass
        out["hasTranslation"] = False
        out["translationSource"] = ""
        return out

    def _translate_lyrics_with_ai(self, tid: int, raw_lrc: str = "", force: bool = False, session_key: str = "") -> dict:
        # 1. Load source lyrics if caller didn't pass raw_lrc
        base_lrc = raw_lrc.strip()
        if not base_lrc and tid < 0:
            r = self.store.read_lyrics(tid, guide=False)
            base_lrc = str(r.get("subtitles") or r.get("lyrics") or "").strip()
        elif not base_lrc and tid > 0:
            plat, _ = classify_online_track_id(tid)
            r = self.hub.tidal_lyrics(tid) if plat == "tidal" else (self.hub.netease_lyrics(tid) if plat == "netease" else {})
            base_lrc = str(r.get("subtitles") or r.get("lyrics") or "").strip()
        if not base_lrc:
            raise APIError(404, "当前曲目暂无可翻译的歌词")

        # Strip existing duplicate-timestamp translation lines so re-translation operates cleanly on originals
        clean_lrc = self._lrc_strip_existing_translations(base_lrc) if self._lrc_has_bilingual(base_lrc) else base_lrc
        lrc_hash = self._lrc_hash(clean_lrc)
        kv_key = f"lrc_tr_v1:{tid}:{lrc_hash}"

        if not force:
            cached_raw = self.store.get_kv(kv_key, "")
            if cached_raw:
                try:
                    cached = json.loads(cached_raw)
                    tmap = cached.get("map") if isinstance(cached, dict) else None
                    if isinstance(tmap, dict) and tmap:
                        merged = self._merge_lrc_translations(clean_lrc, tmap)
                        return {
                            "ok": True,
                            "lyrics": merged,
                            "subtitles": merged if self._LRC_TIME_RE.search(merged) else "",
                            "hasTranslation": True,
                            "translationSource": "ai",
                            "translatedCount": len(tmap),
                            "cached": True,
                        }
                except Exception:
                    pass

        # 2. Extract unique lyric lines to translate (cap at 160 unique lines)
        unique_lines: list[str] = []
        seen_keys: set[str] = set()
        for raw in clean_lrc.splitlines():
            s = raw.strip()
            if not s:
                continue
            matches = list(self._LRC_TIME_RE.finditer(s))
            if matches and matches[0].start() == 0:
                content = s[matches[-1].end():].strip()
            elif s.startswith("[") and s.endswith("]"):
                continue  # metadata tag like [ar:...] [ti:...]
            else:
                content = s
            if not content or len(content) < 2:
                continue
            if self._LRC_CREDIT_RE.match(content) and len(content) < 36:
                continue
            nk = self._lrc_norm_key(content)
            if nk not in seen_keys:
                seen_keys.add(nk)
                unique_lines.append(content)
                if len(unique_lines) >= 160:
                    break

        if not unique_lines:
            raise APIError(400, "未找到可翻译的歌词正文")

        # 3. Call configured AI LLM in batches of up to 75 lines for crisp accuracy
        trans_map: dict[str, str] = {}
        batch_size = 75
        for start in range(0, len(unique_lines), batch_size):
            batch = unique_lines[start:start + batch_size]
            numbered = "\n".join(f"{i + 1}|{line}" for i, line in enumerate(batch))
            prompt = (
                "把下面这首歌的歌词逐行翻译成自然、贴合歌意的简体中文（像中文歌词一样简洁优雅）。\n"
                "严格要求：\n"
                "1. 每一行必须严格按照「编号|中文译文」格式输出，编号与输入一一对应，不要合并或遗漏任何一行。\n"
                "2. 如果某一行本来就是中文，或者只是人名/纯语气词，直接保留或微调润色即可。\n"
                "3. 不要输出任何解释、标题或 Markdown 代码块，只输出编号与译文。\n\n"
                f"{numbered}"
            )
            ai_res = self._execute_ai_completion({
                "messages": [
                    {"role": "system", "content": "你是专业音乐歌词翻译官，擅长将外文歌词译为自然优美的简体中文。"},
                    {"role": "user", "content": prompt},
                ],
                "temperature": 0.3,
                "max_tokens": 3500,
            })
            reply = str(ai_res.get("content") or ai_res.get("reply") or "").strip()
            for out_line in reply.splitlines():
                m = re.match(r"^\s*(\d+)\s*[|｜:：\.\-、]\s*(.+?)\s*$", out_line)
                if not m:
                    continue
                idx = int(m.group(1)) - 1
                zh = m.group(2).strip()
                if 0 <= idx < len(batch) and zh:
                    orig = batch[idx]
                    if self._lrc_norm_key(zh) != self._lrc_norm_key(orig):
                        trans_map[self._lrc_norm_key(orig)] = zh

        if not trans_map:
            raise APIError(502, "AI 未返回有效译文，请确认歌词为外文或稍后重试")

        self.store.set_kv(
            kv_key,
            json.dumps({"map": trans_map, "updatedAt": int(time.time())}, ensure_ascii=False, separators=(",", ":")),
        )
        merged = self._merge_lrc_translations(clean_lrc, trans_map)
        return {
            "ok": True,
            "lyrics": merged,
            "subtitles": merged if self._LRC_TIME_RE.search(merged) else "",
            "hasTranslation": True,
            "translationSource": "ai",
            "translatedCount": len(trans_map),
            "cached": False,
        }

    def _execute_ai_completion(self, body: dict) -> dict:
        cfg = json.loads(self.store.get_kv("ai_config", "{}") or "{}")
        if body.get("testConfig"):
            tc = body["testConfig"]
            cfg = {
                "endpoint": str(tc.get("endpoint") or cfg.get("endpoint") or "").strip(),
                "model": str(tc.get("model") or cfg.get("model") or "").strip(),
                "apiKey": str(tc.get("apiKey") or cfg.get("apiKey") or "").strip(),
            }
        if not (cfg.get("endpoint") and cfg.get("model")):
            raise APIError(503, "AI 大模型尚未配置，请联系管理员在管理后台 (/admin) 完成设置")

        from ai_gateway import in_chinese, reply_text

        messages = body.get("messages") or [{"role": "user", "content": "你好"}]
        if not isinstance(messages, list) or not messages:
            raise APIError(400, "AI 请求内容无效")
        clean_msgs = [
            {"role": str(m.get("role") or "user"), "content": str(m.get("content") or "")}
            for m in messages
            if isinstance(m, dict) and str(m.get("role") or "user") in ("system", "user", "assistant")
        ]
        if not clean_msgs:
            raise APIError(400, "AI 请求内容无效")

        endpoint = cfg["endpoint"].rstrip("/")
        if not endpoint.endswith("/chat/completions"):
            endpoint += "/chat/completions"

        model = cfg["model"]
        payload: dict[str, Any] = {
            "model": model,
            "messages": in_chinese(clean_msgs),
        }
        max_tokens = body.get("max_tokens")
        if isinstance(max_tokens, int) and max_tokens > 0:
            payload["max_tokens"] = min(4096, max_tokens)
        temp = body.get("temperature", 0.7)
        reasoner = any(mark in model.lower() for mark in ("reasoner", "r1", "o1", "o3"))
        if isinstance(temp, (int, float)) and not isinstance(temp, bool) and not reasoner:
            payload["temperature"] = max(0.0, min(1.5, float(temp)))
        if "volces.com" in endpoint and not reasoner:
            payload["thinking"] = {"type": "disabled"}

        headers = {
            "Content-Type": "application/json",
            "User-Agent": "ListeningRoomWeb/2.0",
        }
        if cfg.get("apiKey"):
            headers["Authorization"] = f"Bearer {cfg['apiKey']}"

        try:
            resp = self.hub.direct_session.post(endpoint, json=payload, headers=headers, timeout=(12, 55))
        except Exception as err:
            raise APIError(502, f"连接 AI 接口失败：{err}")

        if resp.status_code >= 400:
            detail = ""
            try:
                err_json = resp.json()
                err_obj = err_json.get("error")
                detail = err_obj.get("message") if isinstance(err_obj, dict) else str(err_obj or err_json.get("message") or "")
            except Exception:
                detail = (resp.text or "")[:160].strip()
            raise APIError(502, f"AI 服务返回 HTTP {resp.status_code}{('：' + detail) if detail else ''}")

        try:
            data = resp.json()
        except Exception:
            raise APIError(502, "AI 服务返回了非 JSON 响应")

        text = reply_text(data)
        choice = (data.get("choices") or [{}])[0] if isinstance(data, dict) else {}
        finish = str(choice.get("finish_reason") or "")
        return {"content": text, "reply": text, "finish": finish}

    def _handle_ai_call(self, body: dict) -> dict:
        if "job" in body:
            job = self._ai_jobs.get(str(body["job"]))
            if not job:
                raise APIError(404, "AI 任务不存在")
            return job

        cfg = json.loads(self.store.get_kv("ai_config", "{}") or "{}")
        if body.get("testConfig"):
            tc = body["testConfig"]
            cfg = {
                "endpoint": str(tc.get("endpoint") or cfg.get("endpoint") or "").strip(),
                "model": str(tc.get("model") or cfg.get("model") or "").strip(),
                "apiKey": str(tc.get("apiKey") or cfg.get("apiKey") or "").strip(),
            }
        if not (cfg.get("endpoint") and cfg.get("model")):
            raise APIError(400, "AI 大模型尚未配置，请联系管理员在管理后台 (/admin) 完成设置")

        job_id = uuid.uuid4().hex[:16]
        self._ai_jobs[job_id] = {"pending": True}

        def _run():
            try:
                out = self._execute_ai_completion(body)
                self._ai_jobs[job_id] = {
                    "pending": False,
                    "content": out["content"],
                    "reply": out["reply"],
                    "finish": out["finish"],
                }
            except Exception as err:
                self._ai_jobs[job_id] = {"pending": False, "error": str(err)}

        threading.Thread(target=_run, name="web-ai-job", daemon=True).start()
        return {"job": job_id}

    def _start_listening_guide_job(self, track_id: int) -> dict:
        rec = self.store.get_track_record(track_id)
        if not rec:
            raise APIError(404, "找不到该曲目")
        meta = rec["meta"]
        prompt = (
            f"请为无损曲目《{meta.get('title')}》（艺人：{meta.get('artist')}，专辑：{meta.get('album')}，"
            f"作曲：{meta.get('composer') or '未知'}，时长：{meta.get('duration') or 180}秒）"
            "撰写带 LRC 时间轴（[mm:ss.00] 导聆文字）的中文分段聆听指南，8到14行，只输出 LRC 行。"
        )
        res = self._handle_ai_call({"messages": [{"role": "user", "content": prompt}]})
        orig_job_id = res["job"]

        def _watch():
            for _ in range(120):
                time.sleep(0.5)
                st = self._ai_jobs.get(orig_job_id) or {}
                if not st.get("pending"):
                    if st.get("content"):
                        self.store.save_lyrics(track_id, st["content"], guide=True)
                        st["lyrics"] = st["content"]
                        st["subtitles"] = st["content"]
                    break

        threading.Thread(target=_watch, daemon=True).start()
        return {"job": orig_job_id, "pending": True}


class WebPlayerHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, engine: WebPlayerEngine):
        self.engine = engine
        super().__init__(addr, WebPlayerRequestHandler)


class WebPlayerRequestHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self):
        super().setup()
        try:
            self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except Exception:
            pass

    def log_message(self, fmt, *args):
        # Quiet normal polling noise
        pass

    @property
    def engine(self) -> WebPlayerEngine:
        return self.server.engine  # type: ignore[attr-defined]

    def _send_json(self, status: int, data: dict, extra_headers: dict[str, str] | None = None):
        raw = json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        accept_enc = self.headers.get("Accept-Encoding", "")
        if len(raw) > 1024 and "gzip" in accept_enc:
            raw = gzip.compress(raw, compresslevel=5)
            enc_header = "gzip"
        else:
            enc_header = None
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            if extra_headers:
                for hk, hv in extra_headers.items():
                    self.send_header(hk, hv)
            if enc_header:
                self.send_header("Content-Encoding", enc_header)
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _require_web_auth(self) -> dict | None:
        sess = self.engine.auth.verify_headers(self.headers)
        if sess is not None:
            return sess
        self._send_json(
            401,
            {
                "error": "请先登录流媒体账号",
                "needsSetup": not self.engine.auth.has_local_users(),
            },
        )
        return None

    def _require_admin_auth(self) -> dict | None:
        sess = self._require_web_auth()
        if sess is None:
            return None
        if not sess.get("isAdmin"):
            self._send_json(403, {"error": "权限不足：仅管理员可访问管理后台"})
            return None
        return sess

    def _session_key_for(self, auth_sess: dict, query: dict | None = None) -> str:
        cid = (self.headers.get("X-Client-ID") or "").strip()
        if not cid and query:
            cid = (query.get("cid", [""])[0] or "").strip()
        return self.engine.make_session_key(str(auth_sess.get("username") or ""), cid)

    def _send_redirect_302(self, target_url: str):
        try:
            self.send_response(302)
            self.send_header("Location", target_url)
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("Cache-Control", "private, no-store")
            self.send_header("X-Stream-Mode", "direct-302")
            self.send_header("Content-Length", "0")
            self.end_headers()
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _send_bytes(self, status: int, content_type: str, data: bytes, cache: str = "no-cache"):
        try:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Cache-Control", cache)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _check_mcp_auth(self, query: dict) -> bool:
        auth_hdr = self.headers.get("Authorization", "").strip()
        tok = ""
        if auth_hdr.lower().startswith("bearer "):
            tok = auth_hdr[7:].strip()
        if not tok:
            tok = query.get("token", [""])[0].strip()
        if not tok:
            return False
        return secrets.compare_digest(tok, self.engine.mcp_token) or secrets.compare_digest(tok, self.engine.pair_token)

    def _send_mcp_json(self, status: int, data: Any | None):
        try:
            self.send_response(status)
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, Authorization, Mcp-Session-Id, MCP-Protocol-Version")
            self.send_header("Access-Control-Allow-Methods", "POST, GET, DELETE, OPTIONS")
            self.send_header("Cache-Control", "no-store")
            if data is None:
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            raw = json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_OPTIONS(self):
        parsed = urlsplit(self.path)
        if parsed.path in ("/mcp", "/mcp/"):
            self._send_mcp_json(204, None)
            return
        self.send_response(204)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_DELETE(self):
        parsed = urlsplit(self.path)
        if parsed.path in ("/mcp", "/mcp/"):
            self._send_mcp_json(200, {"ok": True})
            return
        self._send_json(404, {"error": "Not found"})

    def do_HEAD(self):
        self._dispatch(head_only=True)

    def do_GET(self):
        self._dispatch(head_only=False)

    def _dispatch(self, head_only: bool = False):
        parsed = urlsplit(self.path)
        path = parsed.path
        query = parse_qs(parsed.query)

        if path in ("/mcp", "/mcp/"):
            if not self._check_mcp_auth(query):
                self._send_mcp_json(401, {"error": "Unauthorized: pass Authorization: Bearer <token> or ?token=<token>"})
                return
            accept = self.headers.get("Accept", "")
            if "text/event-stream" in accept:
                # Stateless Streamable HTTP MCP server: 405 signals client to use POST JSON-RPC without SSE background stream
                try:
                    self.send_response(405)
                    self.send_header("Allow", "POST, DELETE, OPTIONS")
                    self.send_header("Access-Control-Allow-Origin", "*")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                except (BrokenPipeError, ConnectionResetError):
                    pass
                return
            self._send_mcp_json(200, {
                "name": "listening-room-web",
                "protocol": "MCP Streamable HTTP (JSON-RPC 2.0)",
                "toolsCount": len(MCP_TOOLS),
                "tools": [t["name"] for t in MCP_TOOLS],
            })
            return

        if path in ("/", "/index.html"):
            html = (self.engine.assets_dir / "index.html").read_bytes()
            # Stamp data-web-player="1" onto <html> so browser audio engine activates immediately
            html = html.replace(b"<html ", b'<html data-web-player="1" ', 1)
            if b'data-web-player="1"' not in html:
                html = html.replace(b"<html>", b'<html data-web-player="1">', 1)
            if self.engine.auth.verify_headers(self.headers) is None:
                html = html.replace(b"<body>", b'<body class="cloud-locked">', 1)
                html = html.replace(b'id="adminPanel" hidden', b'id="adminPanel"', 1)
            self._send_bytes(200, "text/html; charset=utf-8", html, cache="no-cache")
            return

        if path == "/app.js":
            js = (self.engine.assets_dir / "app.js").read_bytes()
            accept_enc = self.headers.get("Accept-Encoding", "")
            if "gzip" in accept_enc and not head_only:
                gz = gzip.compress(js, compresslevel=5)
                try:
                    self.send_response(200)
                    self.send_header("Content-Type", "application/javascript; charset=utf-8")
                    self.send_header("Content-Encoding", "gzip")
                    self.send_header("Cache-Control", "no-cache")
                    self.send_header("Content-Length", str(len(gz)))
                    self.end_headers()
                    self.wfile.write(gz)
                except (BrokenPipeError, ConnectionResetError):
                    pass
                return
            self._send_bytes(200, "application/javascript; charset=utf-8", js, cache="no-cache")
            return

        if path in ("/admin", "/admin/"):
            dist_html = self.engine.admin_assets_dir / "dist" / "index.html"
            admin_html = dist_html if dist_html.is_file() else (self.engine.admin_assets_dir / "index.html")
            if not admin_html.is_file():
                self._send_json(404, {"error": "管理后台静态资源未找到"})
                return
            self._send_bytes(200, "text/html; charset=utf-8", admin_html.read_bytes(), cache="no-cache")
            return

        if path.startswith("/admin/assets/"):
            rel_a = path[len("/admin/assets/"):]
            if not rel_a or ".." in rel_a or rel_a.startswith("/"):
                self._send_json(404, {"error": "Not found"})
                return
            assets_root = (self.engine.admin_assets_dir / "dist" / "assets").resolve()
            candidate = (assets_root / rel_a).resolve()
            if not str(candidate).startswith(str(assets_root)) or not candidate.is_file():
                self._send_json(404, {"error": "Not found"})
                return
            raw = candidate.read_bytes()
            ctype = mimetypes.guess_type(candidate.name)[0] or "application/octet-stream"
            if ctype.startswith("text/") or "javascript" in ctype or "json" in ctype:
                ctype += "; charset=utf-8"
            accept_enc = self.headers.get("Accept-Encoding", "")
            if len(raw) > 1024 and "gzip" in accept_enc and not head_only and (
                "javascript" in ctype or "css" in ctype or "svg" in ctype or "json" in ctype
            ):
                gz = gzip.compress(raw, compresslevel=5)
                try:
                    self.send_response(200)
                    self.send_header("Content-Type", ctype)
                    self.send_header("Content-Encoding", "gzip")
                    self.send_header("Cache-Control", "public, max-age=31536000, immutable")
                    self.send_header("Content-Length", str(len(gz)))
                    self.end_headers()
                    self.wfile.write(gz)
                except (BrokenPipeError, ConnectionResetError):
                    pass
                return
            self._send_bytes(200, ctype, raw, cache="public, max-age=31536000, immutable")
            return

        if path in ("/admin/admin.css", "/admin/admin.js"):
            fname = path.rsplit("/", 1)[-1]
            asset = self.engine.admin_assets_dir / fname
            if not asset.is_file():
                self._send_json(404, {"error": "Not found"})
                return
            ctype = "text/css; charset=utf-8" if fname.endswith(".css") else "application/javascript; charset=utf-8"
            self._send_bytes(200, ctype, asset.read_bytes(), cache="no-cache")
            return

        if path == "/admin/api/overview":
            admin_sess = self._require_admin_auth()
            if not admin_sess:
                return
            self._send_json(200, self.engine.build_admin_overview(current_user=str(admin_sess.get("username") or "")))
            return

        if path == "/account/bootstrap":
            sess = self.engine.auth.verify_headers(self.headers)
            self._send_json(
                200,
                {
                    "needsSetup": not self.engine.auth.has_local_users(),
                    "authenticated": sess is not None,
                    "username": str(sess.get("username") or "") if sess else "",
                    "role": str(sess.get("role") or "user") if sess else "",
                    "isAdmin": bool(sess.get("isAdmin")) if sess else False,
                    "permissions": sess.get("permissions") if sess else self.engine.auth.default_permissions(False),
                },
            )
            return

        if (
            path in ("/api/state", "/api/mobile-library", "/api/qr", "/api/artwork/ext")
            or path.startswith(("/api/", "/artwork/"))
        ):
            auth_sess = self._require_web_auth()
            if not auth_sess:
                return
            skey = self._session_key_for(auth_sess, query)
            uname = str(auth_sess.get("username") or "")

            if path == "/api/state":
                slim = query.get("slim", ["0"])[0] == "1"
                self._send_json(200, self.engine.build_state(slim=slim, session_key=skey, username=uname))
                return

            if path == "/api/ai/config":
                ai_cfg = self.engine._handle_ai_config({})
                ai_cfg["managed"] = True
                self._send_json(200, ai_cfg)
                return

            if path == "/api/mobile-library":
                known_rev = query.get("rev", [""])[0].strip()
                self._send_json(200, self.engine.export_mobile_library(known_rev))
                return

            m_lrc = LYRICS_RAW_RE.match(path)
            if m_lrc:
                lrc_res = self.engine.store.read_lyrics(int(m_lrc.group(1)), guide=False)
                text = (lrc_res.get("lyrics") or "").strip()
                if text:
                    self._send_bytes(200, "text/plain; charset=utf-8", text.encode("utf-8"), cache="private, no-cache")
                else:
                    self._send_bytes(404, "text/plain; charset=utf-8", b"", cache="no-store")
                return

            if path == "/api/qr":
                qr_data = query.get("data", [""])[0].strip()[:512]
                if not qr_data:
                    self._send_json(400, {"error": "缺少二维码内容"})
                    return
                import io
                import qrcode
                import qrcode.image.svg

                qr = qrcode.QRCode(version=None, box_size=8, border=2)
                qr.add_data(qr_data)
                qr.make(fit=True)
                img = qr.make_image(image_factory=qrcode.image.svg.SvgPathImage)
                buf = io.BytesIO()
                img.save(buf)
                self._send_bytes(200, "image/svg+xml; charset=utf-8", buf.getvalue(), cache="no-store")
                return

            if path == "/api/artwork/ext":
                raw_u = query.get("u", [""])[0].strip()
                sp_u = urlsplit(raw_u)
                if sp_u.scheme not in ("http", "https") or sp_u.hostname not in ("resources.tidal.com", "static.qobuz.com"):
                    self._send_bytes(403, "text/plain", b"forbidden host", cache="no-store")
                    return
                import hashlib

                ext_cache_dir = self.engine.store.data_dir / "ext_art_cache"
                ext_cache_dir.mkdir(parents=True, exist_ok=True)
                art_file = ext_cache_dir / f"{hashlib.sha1(raw_u.encode('utf-8')).hexdigest()}.jpg"
                if art_file.is_file() and art_file.stat().st_size > 0:
                    self._send_bytes(200, "image/jpeg", art_file.read_bytes(), cache="public, max-age=604800, immutable")
                    return
                try:
                    r = self.engine.hub.overseas_session.get(raw_u, timeout=(8, 16))
                    if r.status_code == 200 and r.content:
                        ctype = r.headers.get("Content-Type", "image/jpeg").split(";")[0].strip() or "image/jpeg"
                        try:
                            art_file.write_bytes(r.content)
                        except OSError:
                            pass
                        self._send_bytes(200, ctype, r.content, cache="public, max-age=604800, immutable")
                        return
                except Exception:
                    pass
                self._send_bytes(404, "text/plain", b"no cover", cache="public, max-age=120")
                return

            m_art = MIRROR_ART_RE.match(path)
            if m_art:
                jpeg = self.engine.store.fetch_artwork_by_token(m_art.group(1))
                if jpeg:
                    self._send_bytes(200, "image/jpeg", jpeg, cache="public, max-age=604800, immutable")
                else:
                    self._send_bytes(404, "text/plain", b"no cover", cache="public, max-age=300")
                return

            m_tart = TRACK_ART_RE.match(path)
            if m_tart:
                jpeg = self.engine.store.fetch_artwork_by_track(int(m_tart.group(1)))
                if jpeg:
                    self._send_bytes(200, "image/jpeg", jpeg, cache="public, max-age=86400")
                else:
                    self._send_bytes(404, "text/plain", b"no cover", cache="public, max-age=300")
                return

            m_stream = STREAM_RE.match(path)
            if m_stream:
                tid_stream = int(m_stream.group(1))
                if tid_stream > 0 and not auth_sess.get("isAdmin"):
                    plat, _ = classify_online_track_id(tid_stream)
                    pk = self.engine._platform_perm_key(plat)
                    perms = auth_sess.get("permissions") or {}
                    if pk and not perms.get(pk):
                        self._send_json(403, {"error": f"当前账号未获授权播放 {plat.upper()} 网络源"})
                        return
                self._handle_audio_stream(tid_stream, query, head_only=head_only, session_key=skey)
                return

            self._send_json(404, {"error": "Not found"})
            return

        # Other static assets if any
        rel = path.lstrip("/")
        if rel and ".." not in rel:
            candidate = (self.engine.assets_dir / rel).resolve()
            if str(candidate).startswith(str(self.engine.assets_dir.resolve())) and candidate.is_file():
                ctype = mimetypes.guess_type(candidate.name)[0] or "application/octet-stream"
                self._send_bytes(200, ctype, candidate.read_bytes(), cache="public, max-age=3600")
                return

        self._send_json(404, {"error": "Not found"})

    def do_POST(self):
        parsed = urlsplit(self.path)
        path = parsed.path
        length = int(self.headers.get("Content-Length") or 0)
        if length > 4 * 1024 * 1024:
            self._send_json(413, {"error": "请求体过大"})
            return
        raw_body = self.rfile.read(length) if length > 0 else b"{}"
        try:
            body = json.loads(raw_body.decode("utf-8")) if raw_body else {}
        except Exception:
            self._send_json(400, {"error": "无效 JSON"})
            return

        if path in ("/mcp", "/mcp/"):
            query = parse_qs(parsed.query)
            if not self._check_mcp_auth(query):
                self._send_mcp_json(401, {
                    "jsonrpc": "2.0",
                    "id": body.get("id") if isinstance(body, dict) else None,
                    "error": {"code": -32001, "message": "Unauthorized: invalid or missing MCP token"},
                })
                return
            st_code, mcp_reply = self.engine.mcp.handle_payload(body)
            self._send_mcp_json(st_code, mcp_reply)
            return

        if path in ("/account/setup", "/account/login"):
            uname = str(body.get("username") or "").strip()
            pw = str(body.get("password") or "")
            cname = str(body.get("name") or "Web Browser").strip()
            client_ip = (self.headers.get("X-Real-IP") or self.client_address[0] or "127.0.0.1").split(",")[0].strip()
            try:
                if path == "/account/setup":
                    res = self.engine.auth.setup_first_admin(uname, pw, client_name=cname, address=client_ip)
                else:
                    res = self.engine.auth.login(uname, pw, client_name=cname, address=client_ip)
                is_https = (self.headers.get("X-Forwarded-Proto") or "").lower() == "https"
                cookie = f"{WebAuthManager.COOKIE_NAME}={res['key']}; Path=/; Max-Age=7776000; HttpOnly; SameSite=Lax"
                if is_https:
                    cookie += "; Secure"
                out = dict(res)
                out["webPlayer"] = True
                self.engine.admin_logs.add("INFO", "auth", f"账号登录成功 ({client_ip} · {cname})", actor=str(res.get("username") or uname))
                self._send_json(200, out, extra_headers={"Set-Cookie": cookie})
            except BlockingIOError as err:
                self._send_json(429, {"error": str(err) or "登录尝试过于频繁，请稍后再试"})
            except PermissionError as err:
                self._send_json(
                    401,
                    {
                        "error": str(err) or "用户名或密码错误",
                        "needsSetup": not self.engine.auth.has_local_users(),
                    },
                )
            except ValueError as err:
                self._send_json(400, {"error": str(err)})
            return

        if path == "/account/logout":
            self.engine.auth.logout_headers(self.headers)
            cookie = f"{WebAuthManager.COOKIE_NAME}=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax"
            self._send_json(200, {"ok": True}, extra_headers={"Set-Cookie": cookie})
            return

        if path == "/api/pair":
            self._send_json(
                401,
                {
                    "error": "流媒体服务器已启用独立账号认证，请先登录",
                    "needsSetup": not self.engine.auth.has_local_users(),
                },
            )
            return

        if path == "/admin/api/action":
            admin_sess = self._require_admin_auth()
            if not admin_sess:
                return
            try:
                result = self.engine.handle_admin_action(
                    body,
                    current_user=str(admin_sess.get("username") or ""),
                )
                self._send_json(200, result)
            except APIError as err:
                self._send_json(err.status, {"error": str(err)})
            except Exception as err:
                self._send_json(500, {"error": str(err)})
            return

        if path == "/api/ai/config":
            admin_sess = self._require_admin_auth()
            if not admin_sess:
                return
            try:
                out = self.engine._handle_ai_config({"save": body})
                out["managed"] = True
                self._send_json(200, out)
            except APIError as err:
                self._send_json(err.status, {"error": str(err)})
            except Exception as err:
                self._send_json(500, {"error": str(err)})
            return

        if path == "/api/ai":
            auth_sess = self._require_web_auth()
            if not auth_sess:
                return
            try:
                result = self.engine._execute_ai_completion(body)
                self._send_json(200, result)
            except APIError as err:
                self._send_json(err.status, {"error": str(err)})
            except Exception as err:
                self._send_json(500, {"error": str(err)})
            return

        if path == "/api/control":
            auth_sess = self._require_web_auth()
            if not auth_sess:
                return
            skey = self._session_key_for(auth_sess)
            try:
                result = self.engine.handle_control(
                    body,
                    session_key=skey,
                    username=str(auth_sess.get("username") or ""),
                    is_admin=bool(auth_sess.get("isAdmin")),
                    permissions=auth_sess.get("permissions"),
                )
                self._send_json(200, result)
            except APIError as err:
                self._send_json(err.status, {"error": str(err)})
            except Exception as err:
                self._send_json(500, {"error": str(err)})
            return

        self._send_json(404, {"error": "Not found"})

    def _handle_audio_stream(self, track_id: int, query: dict, head_only: bool = False, session_key: str = ""):
        if track_id > 0:
            self._handle_online_audio_stream(track_id, query, head_only=head_only, session_key=session_key)
            return

        store = self.engine.store
        cache = self.engine.audio_cache
        rec = store.get_track_record(track_id)
        if not rec:
            self._send_json(404, {"error": "曲目不存在"})
            return

        ext = os.path.splitext(rec["file_name"])[1].lower()
        drv = store.get_driver(rec["source_id"])
        raw_override = query.get("raw", ["0"])[0] == "1"
        proxy_forced = query.get("proxy", ["0"])[0] == "1"
        with self.engine.lock:
            default_q = self.engine._get_session_locked(session_key).quality
        try:
            q_tier = int(query.get("q", [str(default_q)])[0])
            if q_tier not in (0, 1, 2, 3):
                q_tier = 3
        except (TypeError, ValueError):
            q_tier = 3

        try:
            # 1. AAC bandwidth-saving tier (q=1: 320k AAC, q=2: 128k AAC)
            if not raw_override and q_tier in (1, 2):
                aac_cached = cache.transcoded_cache_path(track_id, f"q{q_tier}", ".aac")
                if aac_cached.is_file() and aac_cached.stat().st_size > 0:
                    self._serve_local_file_range(aac_cached, "audio/aac", head_only=head_only, cache_tag="HIT-AAC")
                    return
                self._stream_transcoded_audio(
                    drv, rec, query, mode=f"q{q_tier}", out_mime="audio/aac", out_ext=".aac", head_only=head_only
                )
                return

            # 2. Steady 48kHz Lossless FLAC tier (q=0) for Hi-Res / DSD over external tunnels & 48kHz CoreAudio
            if not raw_override and q_tier == 0 and cache.is_hi_res_or_heavy(rec, ext):
                q0_cached = cache.transcoded_cache_path(track_id, "q0", ".flac")
                if q0_cached.is_file() and q0_cached.stat().st_size > 0:
                    self._serve_local_file_range(q0_cached, "audio/flac", head_only=head_only, cache_tag="HIT-Q0")
                    return
                self._stream_transcoded_audio(
                    drv, rec, query, mode="q0", out_mime="audio/flac", out_ext=".flac", head_only=head_only
                )
                return

            # 3. Exotic audiophile formats (.dsf/.dff/.ape/.wv) -> lossless FLAC remux
            if not raw_override and ext in audio_probe.TRANSCODE_FLAC_EXTENSIONS:
                remux_cached = cache.transcoded_cache_path(track_id, "remux", ".flac")
                if remux_cached.is_file() and remux_cached.stat().st_size > 0:
                    self._serve_local_file_range(remux_cached, "audio/flac", head_only=head_only, cache_tag="HIT-REMUX")
                    return
                self._stream_transcoded_audio(
                    drv, rec, query, mode="remux", out_mime="audio/flac", out_ext=".flac", head_only=head_only
                )
                return

            # 4. Raw bit-perfect lossless stream:
            #    4A. OpenList / WebDAV 302 Direct Cloud-CDN Redirect (0 server bandwidth!)
            if (
                rec["source_kind"] == "webdav"
                and not raw_override
                and not proxy_forced
                and hasattr(drv, "resolve_direct_redirect")
            ):
                is_https = (self.headers.get("X-Forwarded-Proto") or "").lower() == "https"
                direct_url = drv.resolve_direct_redirect(
                    rec["rel_path"],
                    client_ua=self.headers.get("User-Agent", ""),
                    require_https=is_https,
                )
                if direct_url:
                    if not rec.get("tags_enriched"):
                        store.trigger_enrich_tracks([track_id])
                    self._send_redirect_302(direct_url)
                    return

            #    4B. Local disk direct OR read-ahead cached WebDAV/SMB
            ctype = audio_probe.MIME_BY_EXT.get(ext, "application/octet-stream")
            if rec["source_kind"] == "local":
                self._serve_upstream_direct(drv, rec, ctype, head_only=head_only)
                return

            self._serve_cached_or_tail_raw(track_id, rec, drv, ctype, head_only=head_only)
        except Exception as err:
            try:
                self._send_json(502, {"error": f"音频流读取失败: {err}"})
            except Exception:
                pass

    def _handle_online_audio_stream(self, track_id: int, query: dict, head_only: bool = False, session_key: str = ""):
        cache = self.engine.audio_cache
        hub = self.engine.hub
        start_sec = max(0.0, float(query.get("start", ["0"])[0] or 0))
        with self.engine.lock:
            default_q = self.engine._get_session_locked(session_key).quality
        try:
            q_tier = int(query.get("q", [str(default_q)])[0])
            if q_tier not in (0, 1, 2, 3):
                q_tier = 3
        except (TypeError, ValueError):
            q_tier = 3

        try:
            # 1. Fast path: already cached on local disk!
            if q_tier in (1, 2):
                aac_cached = cache.transcoded_cache_path(track_id, f"q{q_tier}", ".aac")
                if aac_cached.is_file() and aac_cached.stat().st_size > 0:
                    self._serve_local_file_range(aac_cached, "audio/aac", head_only=head_only, cache_tag="HIT-ONLINE-AAC")
                    return
            elif q_tier == 0:
                q0_cached = cache.transcoded_cache_path(track_id, "q0", ".flac")
                if q0_cached.is_file() and q0_cached.stat().st_size > 0:
                    self._serve_local_file_range(q0_cached, "audio/flac", head_only=head_only, cache_tag="HIT-ONLINE-Q0")
                    return

            existing_raw: Path | None = None
            existing_ext = ""
            for cand_ext in (".flac", ".m4a", ".mp3", ".aac"):
                p = cache.raw_cache_path(track_id, cand_ext)
                if p.is_file() and p.stat().st_size > 0:
                    existing_raw = p
                    existing_ext = cand_ext
                    break

            if existing_raw is not None:
                raw_mime = audio_probe.MIME_BY_EXT.get(existing_ext, "audio/flac")
                if q_tier == 3 or existing_ext != ".flac":
                    self._serve_local_file_range(existing_raw, raw_mime, head_only=head_only, cache_tag="HIT-ONLINE")
                    return
                if q_tier == 0:
                    with open(existing_raw, "rb") as rf:
                        info = audio_probe.probe_header_bytes(rf.read(65536), f"x{existing_ext}", existing_raw.stat().st_size)
                    if int(info.get("sampleRate") or 0) <= 48000:
                        self._serve_local_file_range(existing_raw, raw_mime, head_only=head_only, cache_tag="HIT-ONLINE")
                        return

            # 2. Resolve online stream URL / DASH manifest via StreamingHub
            plat, _ = classify_online_track_id(track_id)
            if plat == "tidal":
                sinfo = hub.tidal_resolve_stream(track_id, "HI_RES_LOSSLESS" if q_tier in (0, 3) else "HIGH")
                sess = hub.overseas_session
            elif plat == "qobuz":
                sinfo = hub.qobuz_resolve_stream(track_id, 27 if q_tier in (0, 3) else 5)
                sess = hub.overseas_session
            else:
                sinfo = hub.netease_resolve_stream(
                    track_id, "jymaster" if q_tier == 3 else ("lossless" if q_tier == 0 else "exhigh")
                )
                sess = hub.direct_session

            # Enrich queue metadata badge in-place so UI displays exact bitDepth / sampleRate
            bd = int(sinfo.get("bitDepth") or 0)
            sr = int(sinfo.get("sampleRate") or 0)
            res_badge = f"{bd} bit / {sr / 1000:g} kHz" if (bd > 0 and sr > 0) else str(sinfo.get("resolution") or "")
            if res_badge:
                with self.engine.lock:
                    for ps in self.engine._sessions.values():
                        for qt in ps.queue:
                            if int(qt.get("id") or 0) == track_id:
                                if bd:
                                    qt["bitDepth"] = bd
                                if sr:
                                    qt["sampleRate"] = sr
                                qt["audioBadge"] = res_badge

            ext = "." + str(sinfo.get("ext") or "flac").lstrip(".")
            ctype = str(sinfo.get("mime") or audio_probe.MIME_BY_EXT.get(ext, "audio/flac"))

            if head_only:
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                self.end_headers()
                return

            need_q0 = q_tier == 0 and sr > 48000 and ext == ".flac"
            need_aac = q_tier in (1, 2)

            # 3A. Direct single-URL stream without transcoding -> Read-ahead disk cache + HTTP 206 Range!
            if sinfo["kind"] == "direct" and not need_q0 and not need_aac and start_sec == 0.0:
                cached_now, job = cache.ensure_url_download(track_id, sinfo["url"], ext, sess)
                if cached_now is not None and cached_now.is_file():
                    self._serve_local_file_range(cached_now, ctype, head_only=False, cache_tag="HIT-ONLINE")
                    return
                if job is not None:
                    with job.cond:
                        job.cond.wait_for(lambda: job.headers_ready or job.completed or job.finished, timeout=15.0)
                    if job.completed and job.final_path.is_file():
                        self._serve_local_file_range(job.final_path, ctype, head_only=False, cache_tag="HIT-ONLINE")
                        return
                    if not job.error and job.total_size > 0:
                        self._tail_cache_job_range(job, ctype)
                        return

            # 3B. DASH fMP4 segments OR live FFmpeg transcode/seek
            out_mime = "audio/aac" if need_aac else ("audio/flac" if ext == ".flac" else ctype)
            out_ext = ".aac" if need_aac else (".flac" if ext == ".flac" else ext)
            mode = f"q{q_tier}" if need_aac else ("q0" if need_q0 else "raw")

            cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error"]
            if start_sec > 0:
                cmd += ["-ss", f"{start_sec:.3f}"]
            cmd += ["-i", str(existing_raw) if existing_raw else "pipe:0", "-vn"]
            if need_aac:
                br = "320k" if q_tier == 1 else "128k"
                cmd += ["-af", "volume=-0.6dB,aresample=resampler=soxr:precision=24:osr=48000", "-c:a", "aac", "-b:a", br, "-f", "adts", "pipe:1"]
            elif need_q0:
                cmd += ["-af", "volume=-0.6dB,aresample=resampler=soxr:precision=28:osr=48000:dither_method=triangular", "-sample_fmt", "s16", "-c:a", "flac", "-compression_level", "4", "-f", "flac", "pipe:1"]
            elif ext == ".flac":
                cmd += ["-c:a", "flac", "-compression_level", "3", "-f", "flac", "pipe:1"]
            else:
                cmd += ["-c:a", "copy", "-f", "adts" if out_ext == ".aac" else "mp4", "pipe:1"]

            feed_complete = threading.Event()
            if existing_raw is not None:
                feed_complete.set()
                proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, bufsize=262144)
            else:
                proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, bufsize=262144)
                urls_to_feed = sinfo["urls"] if sinfo["kind"] == "dash" else [sinfo["url"]]

                def _feed_online():
                    ok = True
                    try:
                        for seg_u in urls_to_feed:
                            if proc.stdin is None or proc.poll() is not None:
                                ok = False
                                break
                            r = sess.get(seg_u, stream=True, timeout=(12, 40))
                            try:
                                r.raise_for_status()
                                for ch in r.iter_content(chunk_size=131072):
                                    if not ch:
                                        continue
                                    if proc.stdin is None:
                                        ok = False
                                        break
                                    proc.stdin.write(ch)
                            finally:
                                r.close()
                    except Exception:
                        ok = False
                    finally:
                        if ok:
                            feed_complete.set()
                        try:
                            if proc.stdin:
                                proc.stdin.close()
                        except Exception:
                            pass

                threading.Thread(target=_feed_online, name=f"online-ffmpeg-{track_id}", daemon=True).start()

            final_cache = (
                cache.raw_cache_path(track_id, out_ext)
                if mode == "raw"
                else cache.transcoded_cache_path(track_id, mode, out_ext)
            )
            tmp_cache: Path | None = None
            cache_wf = None
            if start_sec == 0.0 and not final_cache.is_file():
                tmp_cache = cache.cache_dir / f"onl_{mode}_{track_id}_{uuid.uuid4().hex[:6]}{out_ext}.tmp"
                try:
                    cache_wf = open(tmp_cache, "wb")
                except OSError:
                    tmp_cache = None

            disconnected = False
            sent = 0
            try:
                self.send_response(200)
                self.send_header("Content-Type", out_mime)
                self.send_header("Cache-Control", "no-store")
                self.send_header("Connection", "close")
                self.close_connection = True
                self.end_headers()
                first = True
                while proc.stdout:
                    out = proc.stdout.read(65536)
                    if not out:
                        break
                    if cache_wf is not None:
                        cache_wf.write(out)
                    self.wfile.write(out)
                    if first:
                        self.wfile.flush()
                        first = False
                    sent += len(out)
            except (BrokenPipeError, ConnectionResetError):
                disconnected = True
            finally:
                if disconnected:
                    try:
                        proc.kill()
                    except Exception:
                        pass
                try:
                    rc = proc.wait(timeout=4)
                except Exception:
                    try:
                        proc.kill()
                    except Exception:
                        pass
                    rc = -1
                if cache_wf is not None:
                    try:
                        cache_wf.close()
                    except Exception:
                        pass
                    if not disconnected and rc == 0 and feed_complete.is_set() and sent > 4096 and tmp_cache and tmp_cache.is_file():
                        try:
                            os.replace(tmp_cache, final_cache)
                            cache.prune_lru_async()
                        except OSError:
                            tmp_cache.unlink(missing_ok=True)
                    elif tmp_cache:
                        tmp_cache.unlink(missing_ok=True)
        except Exception as err:
            try:
                self._send_json(502, {"error": f"在线音频流解析失败: {err}"})
            except Exception:
                pass

    def _tail_cache_job_range(self, job: _RawCacheJob, ctype: str):
        total_size = job.total_size
        range_hdr = self.headers.get("Range")
        status, start, end = _parse_http_byte_range(range_hdr, total_size)
        if status == 416:
            self.send_response(416)
            self.send_header("Content-Range", f"bytes */{total_size}")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        with job.cond:
            job.cond.wait_for(lambda: job.written > start or job.completed or job.finished, timeout=20.0)
        if job.completed and job.final_path.is_file():
            self._serve_local_file_range(job.final_path, ctype, head_only=False, cache_tag="HIT-ONLINE")
            return
        length = end - start + 1
        rf = None
        try:
            try:
                rf = open(job.part_path, "rb")
            except FileNotFoundError:
                rf = open(job.final_path, "rb")
            rf.seek(start)
            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Cache-Control", "private, max-age=3600")
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{total_size}")
            self.send_header("Content-Length", str(length))
            self.end_headers()
            pos = start
            first_flush = 0
            while pos <= end:
                with job.cond:
                    avail = min(job.written, end + 1) - pos
                    if avail <= 0:
                        if job.completed or job.finished:
                            if job.final_path.is_file():
                                rf.close()
                                rf = open(job.final_path, "rb")
                                rf.seek(pos)
                                avail = (end + 1) - pos
                            if avail <= 0 or (job.finished and not job.completed and pos >= job.written):
                                break
                        else:
                            job.cond.wait(timeout=15.0)
                            continue
                buf = rf.read(min(262144, avail))
                if not buf:
                    if job.finished:
                        break
                    time.sleep(0.02)
                    continue
                self.wfile.write(buf)
                if first_flush < 2:
                    self.wfile.flush()
                    first_flush += 1
                pos += len(buf)
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            if rf is not None:
                try:
                    rf.close()
                except Exception:
                    pass

    def _serve_local_file_range(self, file_path: Path, ctype: str, head_only: bool = False, cache_tag: str = "HIT"):
        total_size = file_path.stat().st_size
        try:
            os.utime(file_path, None)
        except OSError:
            pass

        range_hdr = self.headers.get("Range")
        if head_only:
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(total_size))
            self.send_header("X-Audio-Cache", cache_tag)
            self.end_headers()
            return

        status, start, end = _parse_http_byte_range(range_hdr, total_size)
        if status == 416:
            self.send_response(416)
            self.send_header("Content-Range", f"bytes */{total_size}")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return

        length = end - start + 1
        try:
            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Cache-Control", "private, max-age=3600")
            self.send_header("X-Audio-Cache", cache_tag)
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{total_size}")
            self.send_header("Content-Length", str(length))
            self.end_headers()

            rem = length
            with open(file_path, "rb") as rf:
                rf.seek(start)
                first = True
                while rem > 0:
                    buf = rf.read(min(262144, rem))
                    if not buf:
                        break
                    self.wfile.write(buf)
                    if first:
                        self.wfile.flush()
                        first = False
                    rem -= len(buf)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _serve_upstream_direct(self, drv, rec: dict, ctype: str, head_only: bool = False):
        store = self.engine.store
        range_hdr = self.headers.get("Range")
        if head_only:
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Accept-Ranges", "bytes")
            if rec["file_size"] > 0:
                self.send_header("Content-Length", str(rec["file_size"]))
            self.end_headers()
            return

        with store.lock:
            store._active_streams += 1
        chunks = None
        try:
            status, up_headers, chunks = drv.open_stream(
                rec["rel_path"], range_header=range_hdr, known_size=rec["file_size"]
            )
            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Cache-Control", "private, max-age=3600")
            for hk, hv in up_headers.items():
                self.send_header(hk, hv)
            self.end_headers()
            first_chunks = 0
            for chunk in chunks:
                self.wfile.write(chunk)
                if first_chunks < 2:
                    self.wfile.flush()
                    first_chunks += 1
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            close_fn = getattr(chunks, "close", None)
            if callable(close_fn):
                close_fn()
            with store.lock:
                store._active_streams = max(0, store._active_streams - 1)

    def _serve_cached_or_tail_raw(self, track_id: int, rec: dict, drv, ctype: str, head_only: bool = False):
        cache = self.engine.audio_cache
        ext = os.path.splitext(rec["file_name"])[1].lower()
        final_path = cache.raw_cache_path(track_id, ext)
        if final_path.is_file() and final_path.stat().st_size > 0:
            self._serve_local_file_range(final_path, ctype, head_only=head_only, cache_tag="HIT")
            return

        if head_only:
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Accept-Ranges", "bytes")
            if rec["file_size"] > 0:
                self.send_header("Content-Length", str(rec["file_size"]))
            self.end_headers()
            return

        cached_now, job = cache.ensure_raw_download(track_id, rec)
        if cached_now is not None and cached_now.is_file():
            self._serve_local_file_range(cached_now, ctype, head_only=False, cache_tag="HIT")
            return
        if job is None:
            self._serve_upstream_direct(drv, rec, ctype, head_only=False)
            return

        with job.cond:
            job.cond.wait_for(lambda: job.headers_ready or job.completed or job.finished, timeout=15.0)
            total_size = job.total_size
            err_msg = job.error
            completed = job.completed

        if completed and job.final_path.is_file():
            self._serve_local_file_range(job.final_path, ctype, head_only=False, cache_tag="HIT")
            return
        if err_msg or total_size <= 0:
            self._serve_upstream_direct(drv, rec, ctype, head_only=False)
            return

        range_hdr = self.headers.get("Range")
        status, start, end = _parse_http_byte_range(range_hdr, total_size)
        if status == 416:
            self.send_response(416)
            self.send_header("Content-Range", f"bytes */{total_size}")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return

        # If client seeks > 1 MB ahead of sequential cache frontier (or probes EOF tail), serve directly without waiting
        if start > job.written + 1024 * 1024:
            self._serve_upstream_direct(drv, rec, ctype, head_only=False)
            return

        with job.cond:
            job.cond.wait_for(lambda: job.written > start or job.completed or job.finished, timeout=20.0)
            if job.completed and job.final_path.is_file():
                done_early = True
            else:
                done_early = False

        if done_early:
            self._serve_local_file_range(job.final_path, ctype, head_only=False, cache_tag="HIT")
            return
        if job.error and job.written <= start:
            self._serve_upstream_direct(drv, rec, ctype, head_only=False)
            return

        length = end - start + 1
        rf = None
        try:
            try:
                rf = open(job.part_path, "rb")
            except FileNotFoundError:
                rf = open(job.final_path, "rb")
            rf.seek(start)

            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Cache-Control", "private, max-age=3600")
            self.send_header("X-Audio-Cache", "MISS-STREAM")
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{total_size}")
            self.send_header("Content-Length", str(length))
            self.end_headers()

            pos = start
            first_flush = 0
            while pos <= end:
                with job.cond:
                    avail = min(job.written, end + 1) - pos
                    if avail <= 0:
                        if job.completed or job.finished:
                            if job.final_path.is_file():
                                rf.close()
                                rf = open(job.final_path, "rb")
                                rf.seek(pos)
                                avail = (end + 1) - pos
                            if avail <= 0 or (job.finished and not job.completed and pos >= job.written):
                                break
                        else:
                            job.cond.wait(timeout=15.0)
                            continue

                to_read = min(262144, avail)
                buf = rf.read(to_read)
                if not buf:
                    if job.final_path.is_file() and rf.name != str(job.final_path):
                        rf.close()
                        rf = open(job.final_path, "rb")
                        rf.seek(pos)
                        buf = rf.read(to_read)
                    if not buf:
                        if job.finished:
                            break
                        time.sleep(0.02)
                        continue
                self.wfile.write(buf)
                if first_flush < 2:
                    self.wfile.flush()
                    first_flush += 1
                pos += len(buf)
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            if rf is not None:
                try:
                    rf.close()
                except Exception:
                    pass

    def _stream_transcoded_audio(
        self,
        drv,
        rec: dict,
        query: dict,
        mode: str = "remux",
        out_mime: str = "audio/flac",
        out_ext: str = ".flac",
        head_only: bool = False,
    ):
        if head_only:
            self.send_response(200)
            self.send_header("Content-Type", out_mime)
            self.end_headers()
            return

        store = self.engine.store
        cache = self.engine.audio_cache
        track_id = int(rec["id"])
        ext = os.path.splitext(rec["file_name"])[1].lower()
        start_sec = max(0.0, float(query.get("start", ["0"])[0] or 0))

        # Prefer local cached raw file if already available (avoids hitting WebDAV again!)
        local_src: Path | None = None
        if rec["source_kind"] == "local":
            local_src = drv._resolve(rec["rel_path"])  # type: ignore[attr-defined]
        else:
            raw_cached = cache.raw_cache_path(track_id, ext)
            if raw_cached.is_file() and raw_cached.stat().st_size > 0:
                local_src = raw_cached

        cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error"]
        if start_sec > 0:
            cmd += ["-ss", f"{start_sec:.3f}"]
        cmd += ["-i", str(local_src) if local_src else "pipe:0", "-vn"]

        if mode == "q0":
            cmd += [
                "-af", "volume=-0.6dB,aresample=resampler=soxr:precision=28:osr=48000:dither_method=triangular",
                "-sample_fmt", "s16", "-c:a", "flac", "-compression_level", "4", "-f", "flac", "pipe:1",
            ]
        elif mode in ("q1", "q2"):
            br = "320k" if mode == "q1" else "128k"
            cmd += [
                "-af", "volume=-0.6dB,aresample=resampler=soxr:precision=24:osr=48000",
                "-c:a", "aac", "-b:a", br, "-f", "adts", "pipe:1",
            ]
        else:
            cmd += ["-c:a", "flac", "-compression_level", "3", "-f", "flac", "pipe:1"]

        chunks = None
        feed_complete = threading.Event()
        if local_src is None:
            with store.lock:
                store._active_streams += 1
            _st, _hdrs, chunks = drv.open_stream(rec["rel_path"], range_header=None, known_size=rec["file_size"])
            proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, bufsize=262144)

            def _feed():
                head_buf = bytearray()
                enriched_sent = bool(rec.get("tags_enriched"))
                ok = True
                try:
                    for chunk in chunks:
                        if proc.stdin is None:
                            ok = False
                            break
                        proc.stdin.write(chunk)
                        if not enriched_sent and len(head_buf) < 65536:
                            head_buf.extend(chunk[: 65536 - len(head_buf)])
                            if len(head_buf) >= 65536:
                                enriched_sent = True
                                threading.Thread(
                                    target=store.enrich_from_header_bytes,
                                    args=(track_id, bytes(head_buf)),
                                    daemon=True,
                                ).start()
                except Exception:
                    ok = False
                finally:
                    if ok:
                        feed_complete.set()
                    try:
                        if proc.stdin:
                            proc.stdin.close()
                    except Exception:
                        pass
                    close_fn = getattr(chunks, "close", None)
                    if callable(close_fn):
                        close_fn()
                    with store.lock:
                        store._active_streams = max(0, store._active_streams - 1)

            threading.Thread(target=_feed, name=f"ffmpeg-feed-{track_id}", daemon=True).start()
        else:
            feed_complete.set()
            proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, bufsize=262144)

        # Save complete start-to-finish transcodes into disk cache for instant HTTP 206 replay & seeking
        save_to_cache = start_sec == 0.0
        tmp_cache_file: Path | None = None
        final_cache_file = cache.transcoded_cache_path(track_id, mode, out_ext)
        cache_wf = None
        if save_to_cache and not final_cache_file.is_file():
            tmp_cache_file = cache.cache_dir / f"{mode}_{track_id}_{uuid.uuid4().hex[:8]}{out_ext}.tmp"
            try:
                cache_wf = open(tmp_cache_file, "wb")
            except OSError:
                cache_wf = None
                tmp_cache_file = None

        client_disconnected = False
        bytes_sent = 0
        try:
            self.send_response(200)
            self.send_header("Content-Type", out_mime)
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Audio-Transcode", mode)
            self.send_header("Connection", "close")
            self.close_connection = True
            self.end_headers()
            first = True
            while proc.stdout:
                out = proc.stdout.read(65536)
                if not out:
                    break
                if cache_wf is not None:
                    cache_wf.write(out)
                self.wfile.write(out)
                if first:
                    self.wfile.flush()
                    first = False
                bytes_sent += len(out)
        except (BrokenPipeError, ConnectionResetError):
            client_disconnected = True
        finally:
            if client_disconnected:
                try:
                    proc.kill()
                except Exception:
                    pass
            try:
                rc = proc.wait(timeout=4)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass
                rc = -1

            if cache_wf is not None:
                try:
                    cache_wf.close()
                except Exception:
                    pass
                if (
                    not client_disconnected
                    and rc == 0
                    and feed_complete.is_set()
                    and bytes_sent > 4096
                    and tmp_cache_file is not None
                    and tmp_cache_file.is_file()
                ):
                    try:
                        os.replace(tmp_cache_file, final_cache_file)
                        cache.prune_lru_async()
                    except OSError:
                        tmp_cache_file.unlink(missing_ok=True)
                elif tmp_cache_file is not None:
                    tmp_cache_file.unlink(missing_ok=True)


def bootstrap_default_sources(store: NetworkLibraryStore, seed_json: str = ""):
    if seed_json and Path(seed_json).is_file():
        existing_seeds = store.conn.execute("SELECT COUNT(*) FROM tag_seed_cache").fetchone()[0]
        if existing_seeds == 0:
            cnt = store.import_m7_seed_json(seed_json)
            print(f"[bootstrap] Imported {cnt} track metadata entries into seed cache.")

    if not store.list_sources(redact_secrets=False):
        dav_url = os.environ.get("DEFAULT_WEBDAV_URL", "").strip()
        dav_user = os.environ.get("DEFAULT_WEBDAV_USER", "").strip()
        dav_pass = os.environ.get("DEFAULT_WEBDAV_PASS", "")
        dav_prefix = os.environ.get("DEFAULT_WEBDAV_PREFIX", "/baidu" if ":5244" in dav_url else "/百度网盘").rstrip("/")
        if dav_url:
            default_defs = [
                {
                    "id": "src_baidu_m7_classical",
                    "name": "百度网盘 · M7 古典音乐馆",
                    "kind": "webdav",
                    "libraryType": "classical",
                    "rateLimited": True,
                    "config": {
                        "url": dav_url,
                        "subpath": f"{dav_prefix}/来自：Shanling M7/Classical",
                        "username": dav_user,
                        "password": dav_pass,
                    },
                },
                {
                    "id": "src_baidu_m7_music",
                    "name": "百度网盘 · M7 标准音乐库",
                    "kind": "webdav",
                    "libraryType": "standard",
                    "rateLimited": True,
                    "config": {
                        "url": dav_url,
                        "subpath": f"{dav_prefix}/来自：Shanling M7/music",
                        "username": dav_user,
                        "password": dav_pass,
                    },
                },
                {
                    "id": "src_baidu_music_extra",
                    "name": "百度网盘 · 音乐目录",
                    "kind": "webdav",
                    "libraryType": "standard",
                    "rateLimited": True,
                    "config": {
                        "url": dav_url,
                        "subpath": f"{dav_prefix}/音乐",
                        "username": dav_user,
                        "password": dav_pass,
                    },
                },
            ]
            for d in default_defs:
                try:
                    store.save_source(d)
                except Exception as err:
                    print(f"[bootstrap] Skipped {d['name']}: {err}")
            store.start_scan()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=int(os.environ.get("WEB_PLAYER_PORT", "8880")))
    parser.add_argument(
        "--data-dir",
        default=os.environ.get("WEB_PLAYER_DATA_DIR", "/hdd-data/tidal-downloads/work/web-player-data"),
    )
    parser.add_argument("--assets", default=str(DEFAULT_ASSETS))
    parser.add_argument(
        "--seed-json",
        default=os.environ.get("WEB_PLAYER_SEED_JSON", "/hdd-data/tidal-downloads/work/m7_seed_local_music.json"),
    )
    args = parser.parse_args()

    store = NetworkLibraryStore(args.data_dir)
    bootstrap_default_sources(store, seed_json=args.seed_json)
    engine = WebPlayerEngine(store, assets_dir=Path(args.assets))
    server = WebPlayerHTTPServer((args.host, args.port), engine)
    print(f"[listening-room-web] Serving lossless web player on http://{args.host}:{args.port}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
        store.close()


if __name__ == "__main__":
    main()
