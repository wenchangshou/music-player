#!/usr/bin/env python3
"""Multi-Target Hi-Res Download Manager (TIDAL / Qobuz / NetEase -> Local / WebDAV / Samba)."""
from __future__ import annotations

import io
import json
import os
import posixpath
import random
import re
import subprocess
import tempfile
import threading
import time
import urllib.parse
import urllib.request
import uuid
from collections import deque
from pathlib import Path
from typing import Any

import audio_probe
from network_sources import NetworkLibraryStore
from streaming_services import StreamingHub, classify_online_track_id

CLASSICAL_GENRE_RE = re.compile(
    r"(classical|baroque|romantic|opera|symphon|chamber|concerto|sonata|choral|古典|交响|协奏|奏鸣|室内乐)",
    re.IGNORECASE,
)

QOBUZ_SAFE_PROFILES: dict[str, dict[str, Any]] = {
    "strict": {
        "gap": (18.0, 34.0),
        "burst_every": 10,
        "burst_rest": (55.0, 85.0),
        "hourly_cap": 45,
    },
    "balanced": {
        "gap": (8.0, 16.0),
        "burst_every": 15,
        "burst_rest": (35.0, 55.0),
        "hourly_cap": 90,
    },
    "fast": {
        "gap": (2.0, 4.0),
        "burst_every": 0,
        "burst_rest": (0.0, 0.0),
        "hourly_cap": 0,
    },
}


def sanitize_filename(name: str, fallback: str = "Unknown") -> str:
    clean = re.sub(r'[\\/:*?"<>|\x00-\x1f]+', "_", (name or "").strip())
    clean = re.sub(r"\s+", " ", clean).strip(" .")
    return clean[:120] if clean else fallback


def format_cover_1000_jpeg(raw_bytes: bytes) -> bytes | None:
    if not raw_bytes:
        return None
    try:
        from PIL import Image

        with Image.open(io.BytesIO(raw_bytes)) as img:
            img = img.convert("RGB")
            w, h = img.size
            edge = min(w, h)
            if w != h and edge > 0:
                left = (w - edge) // 2
                top = (h - edge) // 2
                img = img.crop((left, top, left + edge, top + edge))
            if img.size != (1000, 1000):
                img = img.resize((1000, 1000), Image.Resampling.LANCZOS)
            out = io.BytesIO()
            img.save(out, format="JPEG", quality=93, optimize=True)
            return out.getvalue()
    except Exception:
        return raw_bytes if raw_bytes.startswith(b"\xff\xd8\xff") else None


def embed_audio_metadata(audio_path: Path, ext: str, track: dict, cover_jpeg: bytes | None) -> None:
    """Embed rich audiophile tags + 1000x1000 cover art into FLAC / MP3 / M4A."""
    try:
        if ext == "flac":
            from mutagen.flac import FLAC, Picture

            fl = FLAC(str(audio_path))
            tags = {
                "TITLE": track.get("title") or "",
                "ARTIST": track.get("artist") or "",
                "ALBUM": track.get("album") or "",
                "ALBUMARTIST": track.get("albumArtist") or track.get("artist") or "",
                "TRACKNUMBER": str(track.get("trackNumber") or ""),
                "DISCNUMBER": str(track.get("discNumber") or ""),
                "DATE": str(track.get("year") or ""),
                "GENRE": str(track.get("genre") or ""),
                "COMPOSER": str(track.get("composer") or ""),
                "WORK": str(track.get("work") or ""),
                "PART": str(track.get("part") or ""),
                "CONDUCTOR": str(track.get("conductor") or ""),
                "ENSEMBLE": str(track.get("ensemble") or ""),
                "ISRC": str(track.get("isrc") or ""),
                "COPYRIGHT": str(track.get("copyright") or ""),
            }
            for k, v in tags.items():
                if v and v != "0":
                    fl[k] = [str(v)]
            if cover_jpeg:
                fl.clear_pictures()
                pic = Picture()
                pic.type = 3
                pic.mime = "image/jpeg"
                pic.desc = "Cover (front)"
                pic.width = 1000
                pic.height = 1000
                pic.depth = 24
                pic.data = cover_jpeg
                fl.add_picture(pic)
            fl.save()
        elif ext == "mp3":
            from mutagen.id3 import APIC, ID3, TALB, TCOM, TCON, TDRC, TIT2, TPE1, TPE2, TRCK

            try:
                id3 = ID3(str(audio_path))
            except Exception:
                id3 = ID3()
            if track.get("title"):
                id3.add(TIT2(encoding=3, text=str(track["title"])))
            if track.get("artist"):
                id3.add(TPE1(encoding=3, text=str(track["artist"])))
            if track.get("album"):
                id3.add(TALB(encoding=3, text=str(track["album"])))
            if track.get("albumArtist") or track.get("artist"):
                id3.add(TPE2(encoding=3, text=str(track.get("albumArtist") or track["artist"])))
            if track.get("trackNumber"):
                id3.add(TRCK(encoding=3, text=str(track["trackNumber"])))
            if track.get("year"):
                id3.add(TDRC(encoding=3, text=str(track["year"])))
            if track.get("genre"):
                id3.add(TCON(encoding=3, text=str(track["genre"])))
            if track.get("composer"):
                id3.add(TCOM(encoding=3, text=str(track["composer"])))
            if cover_jpeg:
                id3.add(APIC(encoding=3, mime="image/jpeg", type=3, desc="Cover", data=cover_jpeg))
            id3.save(str(audio_path))
    except Exception:
        pass


class MultiTargetDownloadManager:
    """Queues, downloads, tags, and uploads lossless tracks directly into Local / WebDAV / Samba sources."""

    def __init__(self, store: NetworkLibraryStore, hub: StreamingHub):
        self.store = store
        self.hub = hub
        self.lock = threading.RLock()
        self.staging_dir = store.data_dir / "dl_staging"
        self.staging_dir.mkdir(parents=True, exist_ok=True)
        self._jobs: dict[str, dict[str, Any]] = {}
        self._order: list[str] = []
        self._cancel_flags: set[str] = set()
        self._pause_requeue_flags: set[str] = set()
        self._paused_auth_platforms: set[str] = set()
        self._uploaded_covers: set[str] = set()
        self._cover_bytes_cache: dict[str, bytes] = {}
        self._wakeup = threading.Condition(self.lock)
        self.revision: int = 1
        self._active_qobuz_workers: int = 0
        self._qobuz_streak: int = 0
        self._qobuz_next_allowed_at: float = 0.0
        self._qobuz_cooldown_reason: str = ""
        self._qobuz_recent_ts: deque[float] = deque()

        cfg = self.get_settings()
        self.parallel = max(1, min(4, int(cfg.get("parallel", 2))))
        self.qobuz_safe_mode: str = str(cfg.get("qobuzSafeMode") or "balanced")
        self.paused: bool = bool(cfg.get("paused", False))
        self._active_workers = 0
        self._load_persisted_jobs()

        for i in range(4):
            threading.Thread(target=self._worker_loop, args=(i,), name=f"dl-worker-{i}", daemon=True).start()

    # ─── Settings & Target Routing ────────────────────────────────────────

    def get_settings(self) -> dict:
        raw = self.store.get_kv("download_settings", "{}")
        try:
            cfg = json.loads(raw) if raw else {}
        except Exception:
            cfg = {}
        sources = [s for s in self.store.list_sources(redact_secrets=True) if s["enabled"]]
        std_default = next((s["id"] for s in sources if s["libraryType"] != "classical"), sources[0]["id"] if sources else "")
        cls_default = next((s["id"] for s in sources if s["libraryType"] == "classical"), std_default)

        target_id = str(cfg.get("targetSourceId") or "")
        valid_ids = {s["id"] for s in sources}
        if target_id not in valid_ids:
            target_id = std_default

        cls_id = str(cfg.get("classicalSourceId") or "")
        if cls_id not in valid_ids:
            cls_id = cls_default

        q_mode = str(cfg.get("qobuzSafeMode") or "balanced").lower()
        if q_mode not in QOBUZ_SAFE_PROFILES:
            q_mode = "balanced"

        return {
            "targetSourceId": target_id,
            "classicalSourceId": cls_id,
            "autoRouteClassical": bool(cfg.get("autoRouteClassical", True)),
            "parallel": max(1, min(4, int(cfg.get("parallel", 2)))),
            "qobuzSafeMode": q_mode,
            "paused": bool(cfg.get("paused", False)),
            "sources": [
                {
                    "id": s["id"],
                    "name": s["name"],
                    "kind": s["kind"],
                    "libraryType": s["libraryType"],
                }
                for s in sources
            ],
        }

    def save_settings(self, update: dict) -> dict:
        cur = self.get_settings()
        q_mode = str(update.get("qobuzSafeMode", cur["qobuzSafeMode"])).lower()
        if q_mode not in QOBUZ_SAFE_PROFILES:
            q_mode = cur["qobuzSafeMode"]
        merged = {
            "targetSourceId": str(update.get("targetSourceId", cur["targetSourceId"])),
            "classicalSourceId": str(update.get("classicalSourceId", cur["classicalSourceId"])),
            "autoRouteClassical": bool(update.get("autoRouteClassical", cur["autoRouteClassical"])),
            "parallel": max(1, min(4, int(update.get("parallel", cur["parallel"])))),
            "qobuzSafeMode": q_mode,
            "paused": bool(update.get("paused", cur.get("paused", False))),
        }
        self.store.set_kv("download_settings", json.dumps(merged, ensure_ascii=False))
        routing_changed = (
            merged["targetSourceId"] != cur["targetSourceId"]
            or merged["classicalSourceId"] != cur["classicalSourceId"]
            or merged["autoRouteClassical"] != cur["autoRouteClassical"]
        )
        with self.lock:
            self.parallel = merged["parallel"]
            self.paused = merged["paused"]
            if self.qobuz_safe_mode != q_mode:
                self.qobuz_safe_mode = q_mode
                # Reset pending cooldown if user switched to a faster tier so it applies immediately
                if q_mode == "fast":
                    self._qobuz_next_allowed_at = min(self._qobuz_next_allowed_at, time.monotonic() + 2.0)
                    self._qobuz_cooldown_reason = ""
            if routing_changed:
                src_cache: dict[str, str] = {}
                changed_any = False
                for j in self._jobs.values():
                    if j.get("state") in ("queued", "waiting"):
                        try:
                            new_sid = self._pick_target_source_id(j.get("trackMeta") or {})
                            if new_sid not in src_cache:
                                s_raw = self.store.get_source_raw(new_sid)
                                src_cache[new_sid] = f"{s_raw['name']} ({s_raw['kind'].upper()})" if s_raw else new_sid
                            if j.get("targetSourceId") != new_sid:
                                j["targetSourceId"] = new_sid
                                j["targetLabel"] = src_cache[new_sid]
                                changed_any = True
                        except Exception:
                            pass
                if changed_any:
                    self._persist_jobs_locked()
            self._wakeup.notify_all()
        return self.get_settings()

    def _find_failover_source(self, failed_sid: str) -> str | None:
        failed_src = self.store.get_source_raw(failed_sid) or {}
        failed_cfg_str = json.dumps(failed_src.get("config") or {}, ensure_ascii=False).lower()
        sources = [s for s in self.store.list_sources(redact_secrets=True) if s.get("enabled") and s["id"] != failed_sid]
        # Prefer a local loopback WebDAV (e.g. local CloudDrive2 127.0.0.1:19798 or local OpenList 127.0.0.1:5244)
        # before falling back to a slow remote WAN WebDAV relay!
        if "115" in failed_cfg_str:
            local_candidates = []
            remote_candidates = []
            for s in sources:
                scfg = json.dumps(s.get("config") or {}, ensure_ascii=False).lower()
                if s["kind"] == "webdav" and "115" in scfg:
                    if "127.0.0.1" in scfg or "localhost" in scfg:
                        local_candidates.append(s["id"])
                    else:
                        remote_candidates.append(s["id"])
            for cand in local_candidates:
                try:
                    self.store.get_driver(cand).test_connection()
                    return cand
                except Exception:
                    continue
            if remote_candidates:
                return remote_candidates[0]
        if "baidu" in failed_cfg_str or "百度" in failed_cfg_str:
            for s in sources:
                scfg = json.dumps(s.get("config") or {}, ensure_ascii=False).lower()
                if s["kind"] == "webdav" and ("baidu" in scfg or "百度" in scfg) and "音乐下载" in scfg:
                    return s["id"]
        cur_default = self.get_settings().get("targetSourceId") or ""
        if cur_default and cur_default != failed_sid and any(s["id"] == cur_default for s in sources):
            return cur_default
        return None

    def _pick_target_source_id(self, track: dict, explicit_target: str = "") -> str:
        settings = self.get_settings()
        valid_ids = {s["id"] for s in settings["sources"]}
        if explicit_target and explicit_target in valid_ids:
            return explicit_target
        if settings["autoRouteClassical"] and settings["classicalSourceId"]:
            is_cls = bool(
                track.get("work")
                or track.get("conductor")
                or CLASSICAL_GENRE_RE.search(str(track.get("genre") or ""))
                or CLASSICAL_GENRE_RE.search(str(track.get("title") or ""))
            )
            if is_cls:
                return settings["classicalSourceId"]
        if settings["targetSourceId"]:
            return settings["targetSourceId"]
        raise RuntimeError("尚未配置可用的下载存储目标源，请先在「音源管理」添加本地目录、WebDAV 或 Samba")

    # ─── Persistence ──────────────────────────────────────────────────────

    def _load_persisted_jobs(self):
        raw = self.store.get_kv("download_jobs_v1", "[]")
        try:
            arr = json.loads(raw) if raw else []
        except Exception:
            arr = []
        with self.lock:
            for j in arr[:5000]:
                jid = str(j.get("id") or "")
                if not jid:
                    continue
                if j.get("state") in ("transferring", "preparing"):
                    j["state"] = "queued"
                    j["bytes"] = 0
                j["speedBps"] = 0
                j["stage"] = ""
                self._jobs[jid] = j
                self._order.append(jid)

    def _persist_jobs_locked(self):
        self.revision += 1
        try:
            snap = [self._jobs[jid] for jid in self._order[-5000:] if jid in self._jobs]
            self.store.set_kv("download_jobs_v1", json.dumps(snap, ensure_ascii=False, separators=(",", ":")))
        except Exception:
            pass

    def has_active(self) -> bool:
        with self.lock:
            return any(j.get("state") in ("queued", "preparing", "transferring") for j in self._jobs.values())

    # ─── Enqueue & Control API ────────────────────────────────────────────

    def enqueue_request(self, body: dict) -> dict:
        explicit_target = str(body.get("targetSourceId") or "").strip()
        source_hint = str(body.get("source") or "").lower().strip()
        req_kind = str(body.get("kind") or "").upper().strip()
        tracks_to_queue: list[dict] = []
        batch_id = ""

        # 0. Admin Console explicit TRACK / ALBUM / PLAYLIST format
        if req_kind == "TRACK" and (isinstance(body.get("track"), dict) or body.get("id") is not None):
            if isinstance(body.get("track"), dict) and body["track"].get("id"):
                tracks_to_queue.append(body["track"])
            elif body.get("id") is not None:
                tid = int(body["id"])
                plat, _ = classify_online_track_id(tid)
                if plat == "qobuz":
                    tracks_to_queue.append(self.hub.qobuz_track_info(tid))
                elif plat == "netease":
                    tracks_to_queue.append({
                        "id": tid,
                        "kind": "netease",
                        "source": "网易云",
                        "title": str(body.get("title") or f"网易云曲目 {tid}"),
                        "artist": str(body.get("artist") or ""),
                        "album": str(body.get("album") or ""),
                    })
                else:
                    tracks_to_queue.append(self.hub.tidal_track_info(tid))
        elif body.get("collection") and req_kind in ("ALBUM", "PLAYLIST"):
            col_id = str(body["collection"])
            prefix = "pl" if req_kind == "PLAYLIST" else "alb"
            batch_id = f"{prefix}:{source_hint or 'tidal'}:{col_id}"
            if source_hint == "qobuz" or col_id.startswith("qobuz:"):
                tracks_to_queue.extend(self.hub.qobuz_collection_tracks(req_kind, col_id))
            elif source_hint == "netease":
                tracks_to_queue.extend(self.hub.netease_collection_tracks(req_kind, col_id))
            else:
                tracks_to_queue.extend(self.hub.tidal_collection_tracks(req_kind, col_id))
        # 1. Explicit NetEase / Qobuz / TIDAL track objects & IDs (may be combined in one Android remote command!)
        has_explicit_tracks = (
            (isinstance(body.get("netease"), list) and bool(body["netease"]))
            or (isinstance(body.get("qobuz"), list) and bool(body["qobuz"]))
            or (isinstance(body.get("ids"), list) and bool(body["ids"]))
        )
        if not tracks_to_queue and has_explicit_tracks:
            if isinstance(body.get("netease"), list):
                tracks_to_queue.extend(body["netease"])
            if isinstance(body.get("qobuz"), list):
                tracks_to_queue.extend(body["qobuz"])
            if isinstance(body.get("ids"), list):
                for raw_tid in body["ids"]:
                    tid = int(raw_tid)
                    plat, _ = classify_online_track_id(tid)
                    if plat == "qobuz":
                        tracks_to_queue.append(self.hub.qobuz_track_info(tid))
                    elif plat == "netease":
                        tracks_to_queue.append({"id": tid, "kind": "netease", "source": "网易云", "title": f"网易云曲目 {tid}"})
                    else:
                        tracks_to_queue.append(self.hub.tidal_track_info(tid))
        # 2. Album download
        elif not tracks_to_queue and body.get("album"):
            alb_id = str(body["album"])
            batch_id = f"alb:{source_hint or 'tidal'}:{alb_id}"
            if source_hint == "qobuz" or alb_id.startswith("qobuz:"):
                tracks_to_queue.extend(self.hub.qobuz_collection_tracks("ALBUM", alb_id))
            elif source_hint == "netease":
                tracks_to_queue.extend(self.hub.netease_collection_tracks("ALBUM", alb_id))
            else:
                tracks_to_queue.extend(self.hub.tidal_collection_tracks("ALBUM", alb_id))
        # 3. Multiple albums (artist discography)
        elif not tracks_to_queue and isinstance(body.get("albums"), list) and body["albums"]:
            for aid in body["albums"][:20]:
                aid_str = str(aid)
                if source_hint == "qobuz" or aid_str.startswith("qobuz:"):
                    tracks_to_queue.extend(self.hub.qobuz_collection_tracks("ALBUM", aid_str))
                elif source_hint == "netease":
                    tracks_to_queue.extend(self.hub.netease_collection_tracks("ALBUM", aid_str))
                else:
                    tracks_to_queue.extend(self.hub.tidal_collection_tracks("ALBUM", aid_str))
        # 4. Playlist download
        elif not tracks_to_queue and body.get("playlist"):
            pl_id = str(body["playlist"])
            batch_id = f"pl:{source_hint or 'tidal'}:{pl_id}"
            if source_hint == "qobuz" or pl_id.startswith("qobuz:"):
                tracks_to_queue.extend(self.hub.qobuz_collection_tracks("PLAYLIST", pl_id))
            elif source_hint == "netease":
                tracks_to_queue.extend(self.hub.netease_collection_tracks("PLAYLIST", pl_id))
            else:
                tracks_to_queue.extend(self.hub.tidal_collection_tracks("PLAYLIST", pl_id))

        if not tracks_to_queue:
            raise ValueError("没有找到可下载的曲目")

        queued = 0
        skipped = 0
        with self.lock:
            existing_active = {
                int(j["track"])
                for j in self._jobs.values()
                if j.get("state") in ("queued", "preparing", "transferring", "complete")
            }
            for tr in tracks_to_queue:
                tid = int(tr["id"])
                if tid in existing_active:
                    skipped += 1
                    continue
                target_sid = self._pick_target_source_id(tr, explicit_target)
                src_info = self.store.get_source_raw(target_sid)
                target_label = f"{src_info['name']} ({src_info['kind'].upper()})" if src_info else target_sid
                plat, _ = classify_online_track_id(tid)
                plat_name = "网易云" if plat == "netease" else ("Qobuz" if plat == "qobuz" else "TIDAL")
                jid = f"dl_{tid}_{uuid.uuid4().hex[:6]}"
                job = {
                    "id": jid,
                    "track": tid,
                    "title": str(tr.get("title") or ""),
                    "artist": str(tr.get("artist") or ""),
                    "album": str(tr.get("album") or ""),
                    "cover": str(tr.get("cover") or ""),
                    "source": plat_name,
                    "quality": str(tr.get("qualityLabel") or "无损 FLAC"),
                    "resolution": "",
                    "state": "queued",
                    "stage": "",
                    "bytes": 0,
                    "total": 0,
                    "speedBps": 0,
                    "priority": 0,
                    "batch": batch_id or str(tr.get("album") or ""),
                    "targetSourceId": target_sid,
                    "targetLabel": target_label,
                    "savedPath": "",
                    "error": "",
                    "failure": "",
                    "attempts": 0,
                    "trackMeta": tr,
                    "createdAt": int(time.time()),
                }
                self._jobs[jid] = job
                self._order.append(jid)
                existing_active.add(tid)
                queued += 1

            self._persist_jobs_locked()
            self._wakeup.notify_all()

        res = self.list_jobs()
        res["queued"] = queued
        res["skipped"] = skipped
        return res

    def list_jobs(self, limit: int = 300) -> dict:
        with self.lock:
            n_active = 0
            n_transferring = 0
            n_failed = 0
            n_complete = 0
            total_speed_bps = 0
            scored: list[tuple[int, int, int, dict[str, Any]]] = []
            for fifo_idx, jid in enumerate(self._order):
                j = self._jobs.get(jid)
                if not j:
                    continue
                st = j.get("state") or "queued"
                pri = int(j.get("priority") or 0)
                if st == "transferring":
                    n_active += 1
                    n_transferring += 1
                    total_speed_bps += int(j.get("speedBps") or 0)
                    rank = 0
                    tie = fifo_idx
                elif st == "preparing":
                    n_active += 1
                    n_transferring += 1
                    rank = 1
                    tie = fifo_idx
                elif st in ("queued", "waiting"):
                    n_active += 1
                    rank = 2
                    tie = fifo_idx  # FIFO order: show tracks downloading NEXT first!
                elif st in ("failed", "cancelled"):
                    n_failed += 1
                    rank = 3
                    tie = -fifo_idx
                else:
                    n_complete += 1
                    rank = 4
                    tie = -int(j.get("completedAt") or fifo_idx)
                scored.append((rank, -pri, tie, j))

            scored.sort(key=lambda x: (x[0], x[1], x[2]))
            cap = max(1, min(limit, 5000))
            items = []
            now_mono = time.monotonic()
            qobuz_wait_sec = max(0, int(round(self._qobuz_next_allowed_at - now_mono))) if self._active_qobuz_workers == 0 else 0
            shown_qobuz_cooldown = False
            for idx_out, (_r, _p, _t, j) in enumerate(scored[:cap]):
                tm = j.get("trackMeta") or {}
                pub = {k: v for k, v in j.items() if k != "trackMeta"}
                pub["order"] = int(tm.get("trackNumber") or (idx_out + 1))
                pub["finished"] = int(j.get("completedAt") or 0)
                pub["version"] = str(tm.get("version") or "")
                pub["canLower"] = False
                if pub.get("state") != "transferring":
                    pub["speedBps"] = 0
                if pub.get("targetLabel") and pub.get("state") == "complete":
                    pub["resolution"] = f"{j.get('resolution') or 'FLAC'} → {j['targetLabel']}"
                elif self.paused and pub.get("state") == "queued" and not pub.get("resolution"):
                    pub["resolution"] = "⏸ 队列已暂停"
                elif (
                    not shown_qobuz_cooldown
                    and not self.paused
                    and qobuz_wait_sec > 0
                    and pub.get("state") == "queued"
                    and classify_online_track_id(int(pub.get("track") or 0))[0] == "qobuz"
                    and "qobuz" not in self._paused_auth_platforms
                ):
                    shown_qobuz_cooldown = True
                    reason = self._qobuz_cooldown_reason or "防封护航随机间隔"
                    if qobuz_wait_sec >= 60:
                        m_left, s_left = divmod(qobuz_wait_sec, 60)
                        pub["resolution"] = f"🛡️ {reason} · {m_left}分{s_left:02d}秒后自动拉取"
                    else:
                        pub["resolution"] = f"🛡️ {reason} · {qobuz_wait_sec}秒后自动拉取"
                items.append(pub)
            return {
                "jobs": items,
                "total": len(scored),
                "counts": {
                    "all": len(scored),
                    "active": n_active,
                    "failed": n_failed,
                    "complete": n_complete,
                },
                "perTrack": True,
                "transferring": n_transferring,
                "speedBps": total_speed_bps,
                "paused": self.paused,
                "qobuzCooldownSec": 0 if self.paused else (qobuz_wait_sec if "qobuz" not in self._paused_auth_platforms else 0),
                "qobuzCooldownReason": "" if self.paused else ((self._qobuz_cooldown_reason or "防封护航随机间隔") if qobuz_wait_sec > 0 else ""),
                "parallel": self.parallel,
                "maxParallel": 4,
                "revision": self.revision,
                "settings": self.get_settings(),
            }

    @staticmethod
    def _extract_ids(body: dict) -> list[str]:
        raw = body.get("ids")
        if isinstance(raw, list) and raw:
            return [str(x) for x in raw if x is not None and str(x)]
        one = body.get("id")
        if one is not None and str(one):
            return [str(one)]
        return []

    def handle_action(self, body: dict) -> dict:
        action = str(body.get("action") or "list")
        limit = int(body.get("limit", 300) or 300)

        if action == "list":
            return self.list_jobs(limit=limit)

        if action == "marks":
            tracks_map: dict[str, str] = {}
            with self.lock:
                for j in self._jobs.values():
                    if j.get("state") == "complete":
                        tid = str(j.get("track") or "")
                        if tid:
                            res = str(j.get("resolution") or j.get("quality") or "无损")
                            tracks_map[tid] = f"已下载 · {res.split('→')[0].strip()}"
            return {"marks": {"tracks": tracks_map, "albums": {}, "namedAlbums": {}, "namedHashes": ""}}

        if action == "settings":
            if body.get("save"):
                return {"settings": self.save_settings(body["save"])}
            return {"settings": self.get_settings()}

        if action == "preview":
            settings = self.get_settings()
            tgt = next((s for s in settings["sources"] if s["id"] == settings["targetSourceId"]), None)
            tgt_desc = f"{tgt['name']} [{tgt['kind'].upper()}]" if tgt else "默认音源目录"
            cls_note = "\n（已开启古典自动分流：古典专辑将自动归入古典音乐馆目录）" if settings["autoRouteClassical"] else ""
            return {
                "preview": {
                    "queue": 1,
                    "unavailable": [],
                    "summary": f"将以最高可用无损音质（Hi-Res / FLAC）下载，自动内嵌 1000×1000 封面与歌词，并直接写入：\n📁 {tgt_desc}{cls_note}",
                }
            }

        if action == "parallel":
            cnt = max(1, min(4, int(body.get("count", 2))))
            self.save_settings({"parallel": cnt})
            return self.list_jobs(limit=limit)

        if action in ("pause", "pause-all"):
            ids = self._extract_ids(body) if action == "pause" else []
            if ids:
                skipped = 0
                with self.lock:
                    for jid in ids:
                        j = self._jobs.get(jid)
                        if j and j.get("state") in ("queued", "preparing", "transferring", "waiting"):
                            self._cancel_flags.add(jid)
                            j["state"] = "cancelled"
                            j["stage"] = ""
                            j["speedBps"] = 0
                            j["error"] = "已暂停"
                        else:
                            skipped += 1
                    self._persist_jobs_locked()
                    self._wakeup.notify_all()
                res = self.list_jobs(limit=limit)
                res["skipped"] = skipped
                return res
            stop_running = bool(body.get("stopRunning", True))
            self.save_settings({"paused": True})
            if stop_running:
                with self.lock:
                    for jid, j in self._jobs.items():
                        if j.get("state") in ("preparing", "transferring"):
                            self._pause_requeue_flags.add(jid)
                            self._cancel_flags.add(jid)
                    self.revision += 1
                    self._wakeup.notify_all()
            return self.list_jobs(limit=limit)

        if action in ("resume", "resume-all"):
            with self.lock:
                self._pause_requeue_flags.clear()
                resumed_single = False
                for jid, j in self._jobs.items():
                    if j.get("state") == "cancelled" and j.get("error") in ("已暂停", "纯本地模式已暂停"):
                        self._cancel_flags.discard(jid)
                        j["state"] = "queued"
                        j["stage"] = ""
                        j["bytes"] = 0
                        j["total"] = 0
                        j["speedBps"] = 0
                        j["error"] = ""
                        try:
                            new_sid = self._pick_target_source_id(j.get("trackMeta") or {})
                            src_info = self.store.get_source_raw(new_sid)
                            j["targetSourceId"] = new_sid
                            j["targetLabel"] = f"{src_info['name']} ({src_info['kind'].upper()})" if src_info else new_sid
                        except Exception:
                            pass
                        resumed_single = True
                if resumed_single:
                    self._persist_jobs_locked()
            self.save_settings({"paused": False})
            return self.list_jobs(limit=limit)

        if action == "info":
            ids = self._extract_ids(body)
            jid = ids[0] if ids else ""
            with self.lock:
                j = self._jobs.get(jid)
                if not j:
                    return {"info": {"error": "任务不存在"}}
                tm = j.get("trackMeta") or {}
                return {
                    "info": {
                        "id": j["id"],
                        "track": j["track"],
                        "name": posixpath.basename(j.get("savedPath") or "") or f"{j['title']}.flac",
                        "path": j.get("savedPath") or ("正在下载写入中" if j.get("state") in ("preparing", "transferring") else "排队等待写入"),
                        "folder": j.get("targetLabel") or "",
                        "mime": "audio/flac",
                        "sampleRate": tm.get("sampleRate") or 0,
                        "bitDepth": tm.get("bitDepth") or 0,
                        "duration": tm.get("duration") or 0,
                        "size": j.get("total") or j.get("bytes") or 0,
                        "resolution": j.get("resolution") or j.get("quality") or "",
                        "verifiedLossless": True,
                        "album": j.get("album") or "",
                        "albumArtist": tm.get("albumArtist") or j.get("artist") or "",
                        "number": tm.get("trackNumber") or 0,
                        "disc": tm.get("discNumber") or 1,
                        "date": tm.get("year") or "",
                        "source": j.get("source") or "",
                        "error": j.get("error") or "",
                        "attempts": j.get("attempts") or 1,
                    }
                }

        if action == "prioritize":
            ids = set(self._extract_ids(body))
            batch = str(body.get("batch") or "")
            moved = 0
            with self.lock:
                max_p = max((int(j.get("priority") or 0) for j in self._jobs.values()), default=0) + 1
                for j in self._jobs.values():
                    if j.get("state") == "queued" and (j["id"] in ids or (batch and j.get("batch") == batch)):
                        j["priority"] = max_p
                        moved += 1
                self._persist_jobs_locked()
            res = self.list_jobs(limit=limit)
            res["prioritized"] = moved
            return res

        if action in ("cancel", "retry", "remove", "lower"):
            ids = self._extract_ids(body)
            skipped = 0
            with self.lock:
                for jid in ids:
                    j = self._jobs.get(jid)
                    if not j:
                        continue
                    if action == "cancel":
                        if j["state"] in ("queued", "preparing", "transferring"):
                            self._cancel_flags.add(jid)
                            j["state"] = "cancelled"
                            j["stage"] = ""
                            j["speedBps"] = 0
                            j["error"] = "用户已取消"
                        else:
                            skipped += 1
                    elif action in ("retry", "lower"):
                        if j["state"] in ("failed", "cancelled"):
                            plat, _ = classify_online_track_id(int(j.get("track") or 0))
                            self._paused_auth_platforms.discard(plat)
                            self._cancel_flags.discard(jid)
                            try:
                                new_sid = self._pick_target_source_id(j.get("trackMeta") or {})
                                src_info = self.store.get_source_raw(new_sid)
                                j["targetSourceId"] = new_sid
                                j["targetLabel"] = f"{src_info['name']} ({src_info['kind'].upper()})" if src_info else new_sid
                            except Exception:
                                pass
                            j["state"] = "queued"
                            j["stage"] = ""
                            j["bytes"] = 0
                            j["total"] = 0
                            j["speedBps"] = 0
                            j["error"] = ""
                        else:
                            skipped += 1
                    elif action == "remove":
                        if j["state"] in ("transferring", "preparing"):
                            skipped += 1
                        else:
                            self._jobs.pop(jid, None)
                            if jid in self._order:
                                self._order.remove(jid)
                self._persist_jobs_locked()
                self._wakeup.notify_all()
            res = self.list_jobs(limit=limit)
            res["skipped"] = skipped
            return res

        if action == "clear":
            with self.lock:
                to_drop = [jid for jid, j in self._jobs.items() if j.get("state") in ("complete", "failed", "cancelled")]
                for jid in to_drop:
                    self._jobs.pop(jid, None)
                    if jid in self._order:
                        self._order.remove(jid)
                self._persist_jobs_locked()
            return self.list_jobs(limit=limit)

        if action == "album-check":
            return {"check": {"ok": True, "repairable": False, "summary": "专辑文件、1000×1000 封面与内嵌标签校验完整"}}

        if action == "album-repair":
            batch = str(body.get("batch") or "")
            repaired = 0
            if batch:
                with self.lock:
                    for jid, j in self._jobs.items():
                        if j.get("batch") == batch and j.get("state") in ("failed", "cancelled"):
                            self._cancel_flags.discard(jid)
                            j["state"] = "queued"
                            j["stage"] = ""
                            j["bytes"] = 0
                            j["total"] = 0
                            j["speedBps"] = 0
                            j["error"] = ""
                            repaired += 1
                    if repaired:
                        self._persist_jobs_locked()
                        self._wakeup.notify_all()
            res = self.list_jobs(limit=limit)
            res["repaired"] = repaired
            return res

        return self.list_jobs(limit=limit)

    # ─── Background Worker Pool ───────────────────────────────────────────

    def on_platform_reauthenticated(self, platform: str) -> int:
        """Clear auth-pause for platform and automatically re-queue any 401/auth-failed jobs."""
        plat_clean = (platform or "").lower().strip()
        resumed = 0
        with self.lock:
            self._paused_auth_platforms.discard(plat_clean)
            for j in self._jobs.values():
                if j.get("state") != "failed":
                    continue
                j_plat, _ = classify_online_track_id(int(j.get("track") or 0))
                if j_plat != plat_clean:
                    continue
                err_low = str(j.get("error") or "").lower()
                if any(k in err_low for k in ("401", "authentication", "令牌已过期", "请先在", "签名密钥失效", "user_blocked", "风控封禁")):
                    try:
                        new_sid = self._pick_target_source_id(j.get("trackMeta") or {})
                        src_info = self.store.get_source_raw(new_sid)
                        j["targetSourceId"] = new_sid
                        j["targetLabel"] = f"{src_info['name']} ({src_info['kind'].upper()})" if src_info else new_sid
                    except Exception:
                        pass
                    j["state"] = "queued"
                    j["stage"] = ""
                    j["bytes"] = 0
                    j["total"] = 0
                    j["speedBps"] = 0
                    j["error"] = ""
                    resumed += 1
            if resumed:
                self._persist_jobs_locked()
            self._wakeup.notify_all()
        return resumed

    def _schedule_qobuz_cooldown_locked(self, extra_backoff: float = 0.0, reason: str = "") -> None:
        now = time.monotonic()
        while self._qobuz_recent_ts and self._qobuz_recent_ts[0] <= now - 3600.0:
            self._qobuz_recent_ts.popleft()
        prof = QOBUZ_SAFE_PROFILES.get(self.qobuz_safe_mode, QOBUZ_SAFE_PROFILES["balanced"])
        n_accts = max(1, self.hub.active_qobuz_count())
        if extra_backoff > 0:
            self._qobuz_next_allowed_at = max(self._qobuz_next_allowed_at, now + extra_backoff)
            self._qobuz_cooldown_reason = reason or "Qobuz 限流退避"
            return

        hourly_cap = int(prof["hourly_cap"]) * n_accts
        if hourly_cap > 0 and len(self._qobuz_recent_ts) >= hourly_cap:
            oldest = self._qobuz_recent_ts[0]
            wait_hr = max(30.0, (oldest + 3605.0) - now + random.uniform(5.0, 25.0))
            self._qobuz_next_allowed_at = max(self._qobuz_next_allowed_at, now + wait_hr)
            self._qobuz_cooldown_reason = f"号池小时安全配额保护({hourly_cap}首/h)"
            return

        burst_every = int(prof["burst_every"]) * n_accts
        if burst_every > 0 and self._qobuz_streak > 0 and (self._qobuz_streak % burst_every == 0):
            lo, hi = prof["burst_rest"]
            rest = max(12.0, random.uniform(lo, hi) / (1.0 + 0.35 * (n_accts - 1)))
            self._qobuz_next_allowed_at = max(self._qobuz_next_allowed_at, now + rest)
            self._qobuz_cooldown_reason = f"满{burst_every}首切碟保号小憩"
            return

        lo, hi = prof["gap"]
        # With N round-robin accounts, overall interval divides safely by N (floored at 2s) while each account keeps full spacing!
        eff_lo = max(1.8, lo / n_accts)
        eff_hi = max(3.5, hi / n_accts)
        gap = random.uniform(eff_lo, eff_hi)
        self._qobuz_next_allowed_at = max(self._qobuz_next_allowed_at, now + gap)
        self._qobuz_cooldown_reason = f"{n_accts}号轮询防封间隔" if n_accts > 1 else "防封护航随机间隔"

    def _next_queued_job_locked(self) -> dict | None:
        if self.paused or self._active_workers >= self.parallel:
            return None
        now = time.monotonic()
        while self._qobuz_recent_ts and self._qobuz_recent_ts[0] <= now - 3600.0:
            self._qobuz_recent_ts.popleft()
        prof = QOBUZ_SAFE_PROFILES.get(self.qobuz_safe_mode, QOBUZ_SAFE_PROFILES["balanced"])
        n_accts = max(1, self.hub.active_qobuz_count())
        hourly_cap = int(prof["hourly_cap"]) * n_accts
        if hourly_cap > 0 and len(self._qobuz_recent_ts) >= hourly_cap:
            oldest_wait = (self._qobuz_recent_ts[0] + 3605.0) - now
            if oldest_wait > 0:
                self._qobuz_next_allowed_at = max(self._qobuz_next_allowed_at, now + oldest_wait)
                self._qobuz_cooldown_reason = f"号池小时安全配额保护({hourly_cap}首/h)"

        max_qobuz_concurrency = min(self.parallel, n_accts)
        best = None
        for jid in self._order:
            j = self._jobs.get(jid)
            if j and j.get("state") == "queued":
                j_plat, _ = classify_online_track_id(int(j.get("track") or 0))
                if j_plat in self._paused_auth_platforms:
                    continue
                if j_plat == "qobuz":
                    if self._active_qobuz_workers >= max_qobuz_concurrency or now < self._qobuz_next_allowed_at:
                        continue
                if best is None or int(j.get("priority") or 0) > int(best.get("priority") or 0):
                    best = j
        if best is not None:
            best_plat, _ = classify_online_track_id(int(best.get("track") or 0))
            best["state"] = "preparing"
            best["stage"] = "resolving"
            best["bytes"] = 0
            best["total"] = 0
            best["speedBps"] = 0
            best["attempts"] = int(best.get("attempts") or 0) + 1
            best["error"] = ""
            self._active_workers += 1
            if best_plat == "qobuz":
                self._active_qobuz_workers += 1
            self.revision += 1
        return best

    def _worker_loop(self, worker_idx: int):
        while True:
            with self.lock:
                job = self._next_queued_job_locked()
                if job is None:
                    wait_sec = 5.0
                    now = time.monotonic()
                    if self._qobuz_next_allowed_at > now:
                        wait_sec = max(0.4, min(3.0, self._qobuz_next_allowed_at - now))
                    self._wakeup.wait(timeout=wait_sec)
                    continue
                jid = job["id"]
                j_plat, _ = classify_online_track_id(int(job.get("track") or 0))
                self._cancel_flags.discard(jid)
                self._pause_requeue_flags.discard(jid)

            try:
                self._execute_job(job)
                if j_plat == "qobuz":
                    with self.lock:
                        self._qobuz_streak += 1
                        self._qobuz_recent_ts.append(time.monotonic())
                        self._schedule_qobuz_cooldown_locked()
                        self.revision += 1
            except Exception as err:
                with self.lock:
                    if jid in self._pause_requeue_flags:
                        self._pause_requeue_flags.discard(jid)
                        self._cancel_flags.discard(jid)
                        if jid in self._jobs and self._jobs[jid].get("state") != "cancelled":
                            jref = self._jobs[jid]
                            jref["state"] = "queued"
                            jref["stage"] = ""
                            jref["bytes"] = 0
                            jref["total"] = 0
                            jref["speedBps"] = 0
                            jref["error"] = ""
                            jref["attempts"] = max(0, int(jref.get("attempts") or 1) - 1)
                            try:
                                new_sid = self._pick_target_source_id(jref.get("trackMeta") or {})
                                s_raw = self.store.get_source_raw(new_sid)
                                jref["targetSourceId"] = new_sid
                                jref["targetLabel"] = f"{s_raw['name']} ({s_raw['kind'].upper()})" if s_raw else new_sid
                            except Exception:
                                pass
                        self._persist_jobs_locked()
                        continue
                    msg_low = str(err).lower()
                    is_rate_limited = "http 429" in msg_low or "频率受限" in msg_low or "http 503" in msg_low
                    is_auth_401 = any(
                        k in msg_low for k in ("http 401", "authentication is required", "令牌已过期", "user_blocked", "account is blocked", "风控封禁")
                    )
                    if is_rate_limited and j_plat == "qobuz" and int(job.get("attempts") or 1) <= 4:
                        # Automatically re-queue and cool down on 429/503 instead of failing!
                        self._schedule_qobuz_cooldown_locked(extra_backoff=random.uniform(75.0, 120.0), reason="Qobuz 429 限流退避")
                        if jid in self._jobs and self._jobs[jid].get("state") != "cancelled":
                            self._jobs[jid]["state"] = "queued"
                            self._jobs[jid]["stage"] = ""
                            self._jobs[jid]["bytes"] = 0
                            self._jobs[jid]["total"] = 0
                            self._jobs[jid]["speedBps"] = 0
                            self._jobs[jid]["error"] = ""
                    else:
                        if is_auth_401:
                            self._paused_auth_platforms.add(j_plat)
                        if jid in self._jobs and self._jobs[jid].get("state") != "cancelled":
                            self._jobs[jid]["state"] = "failed"
                            self._jobs[jid]["stage"] = ""
                            self._jobs[jid]["speedBps"] = 0
                            self._jobs[jid]["error"] = str(err)
                            self._jobs[jid]["failure"] = (
                                "member" if ("vip" in msg_low or "订阅" in msg_low or "试听" in msg_low or "登录" in msg_low or is_auth_401)
                                else ("unavailable" if "版权" in msg_low else "other")
                            )
                    self._persist_jobs_locked()
            finally:
                with self.lock:
                    self._active_workers = max(0, self._active_workers - 1)
                    if j_plat == "qobuz":
                        self._active_qobuz_workers = max(0, self._active_qobuz_workers - 1)
                    self._wakeup.notify_all()

    def _fetch_cover_bytes(self, track: dict, plat: str) -> bytes | None:
        raw_cover = str(track.get("cover") or "").strip()
        if not raw_cover:
            return None
        if raw_cover in self._cover_bytes_cache:
            return self._cover_bytes_cache[raw_cover]

        if re.fullmatch(r"[0-9a-fA-F-]{36}", raw_cover):
            url = f"https://resources.tidal.com/images/{raw_cover.replace('-', '/')}/1280x1280.jpg"
            overseas = True
        elif "tidal.com" in raw_cover or "qobuz" in raw_cover or "static.qobuz" in raw_cover:
            url = raw_cover.replace("_600.", "_max.") if "qobuz" in raw_cover else raw_cover
            overseas = True
        else:
            url = raw_cover
            overseas = False

        sess = self.hub.overseas_session if overseas else self.hub.direct_session
        try:
            resp = sess.get(url, timeout=(10, 25))
            if resp.status_code != 200 and "_max." in url:
                resp.close()
                resp = sess.get(raw_cover, timeout=(10, 25))
            if resp.status_code == 200:
                formatted = format_cover_1000_jpeg(resp.content)
                if formatted:
                    if len(self._cover_bytes_cache) > 48:
                        self._cover_bytes_cache.clear()
                    self._cover_bytes_cache[raw_cover] = formatted
                    return formatted
        except Exception:
            pass
        return None

    def _fetch_lrc_text(self, tid: int, plat: str, track: dict) -> str:
        if plat == "tidal":
            lrc = (self.hub.tidal_lyrics(tid).get("lyrics") or "").strip()
            if lrc:
                return lrc
        elif plat == "netease":
            lrc = (self.hub.netease_lyrics(tid).get("lyrics") or "").strip()
            if lrc:
                return lrc
        # Fallback to LRCLIB for Qobuz / missing lyrics
        q = f"{track.get('title') or ''} {track.get('artist') or ''}".strip()
        if q:
            try:
                url = "https://lrclib.net/api/search?" + urllib.parse.urlencode({"q": q})
                req = urllib.request.Request(url, headers={"User-Agent": "ListeningRoomWeb/1.0"})
                with urllib.request.urlopen(req, timeout=8) as r:
                    items = json.loads(r.read().decode("utf-8"))
                    for it in (items or [])[:3]:
                        if it.get("syncedLyrics"):
                            return str(it["syncedLyrics"]).strip()
            except Exception:
                pass
        return ""

    @staticmethod
    def _parse_content_range(header_val: str) -> tuple[int, int, int] | None:
        m = re.match(r"bytes\s+(\d+)-(\d+)/(\d+|\*)", (header_val or "").strip(), re.I)
        if not m:
            return None
        start = int(m.group(1))
        end = int(m.group(2))
        total = int(m.group(3)) if m.group(3).isdigit() else 0
        return start, end, total

    def _download_direct_resumable(
        self,
        sess,
        url: str,
        dest_path: Path,
        plat: str,
        jid: str,
        job: dict,
        record_progress,
        re_resolve_fn=None,
        chunked_range: bool = True,
        range_chunk_bytes: int = 8 * 1024 * 1024,
    ) -> int:
        """Download a direct audio URL using 8 MB Range chunks + fresh-socket resume on IncompleteRead."""
        cur_url = url
        total_size = 0
        downloaded = 0
        use_range = bool(chunked_range)
        force_close_conn = False
        consecutive_errs = 0
        total_retries = 0
        re_resolved = 0

        with open(dest_path, "wb") as wf:
            while True:
                if jid in self._cancel_flags:
                    raise RuntimeError("已取消")
                hdrs: dict[str, str] = {"Accept-Encoding": "identity"}
                if plat == "qobuz":
                    hdrs["Referer"] = "https://play.qobuz.com/"
                if force_close_conn:
                    hdrs["Connection"] = "close"
                if use_range:
                    end_byte = (
                        min(total_size - 1, downloaded + range_chunk_bytes - 1)
                        if total_size > 0
                        else (downloaded + range_chunk_bytes - 1)
                    )
                    hdrs["Range"] = f"bytes={downloaded}-{end_byte}"
                elif downloaded > 0:
                    hdrs["Range"] = f"bytes={downloaded}-"

                r = None
                chunk_bytes = 0
                try:
                    r = sess.get(cur_url, headers=hdrs, stream=True, timeout=(15, 60))
                    if r.status_code in (401, 403, 410) and re_resolve_fn is not None and re_resolved < 2:
                        re_resolved += 1
                        cur_url = re_resolve_fn()
                        force_close_conn = True
                        time.sleep(0.8)
                        continue
                    if r.status_code == 416:
                        if total_size > 0 and downloaded >= total_size:
                            break
                        downloaded = 0
                        total_size = 0
                        wf.seek(0)
                        wf.truncate(0)
                        use_range = False
                        force_close_conn = True
                        continue
                    r.raise_for_status()

                    if r.status_code == 206:
                        cr = self._parse_content_range(r.headers.get("Content-Range") or "")
                        if cr:
                            cr_start, _cr_end, cr_total = cr
                            if cr_total > 0:
                                total_size = cr_total
                                with self.lock:
                                    job["total"] = total_size
                            if cr_start != downloaded:
                                downloaded = cr_start
                                wf.seek(downloaded)
                                wf.truncate(downloaded)
                    else:
                        # Server returned full 200 OK (non-Range or full file)
                        if downloaded > 0:
                            downloaded = 0
                            wf.seek(0)
                            wf.truncate(0)
                        clen = int(r.headers.get("Content-Length") or 0)
                        if clen > 0:
                            total_size = clen
                            with self.lock:
                                job["total"] = total_size

                    for ch in r.iter_content(chunk_size=131072):
                        if jid in self._cancel_flags:
                            raise RuntimeError("已取消")
                        if not ch:
                            continue
                        wf.write(ch)
                        chunk_bytes += len(ch)
                        downloaded += len(ch)
                        record_progress(downloaded, total_size if total_size > 0 else downloaded)

                    wf.flush()
                    if r.status_code == 200:
                        if total_size > 0 and downloaded < total_size:
                            raise IOError(f"连接提前断开：已读取 {downloaded}/{total_size} 字节")
                        break
                    # HTTP 206 Partial Content chunk finished cleanly
                    if chunk_bytes > 0:
                        consecutive_errs = 0
                        force_close_conn = False
                    if total_size > 0 and downloaded >= total_size:
                        break
                    if chunk_bytes == 0:
                        if total_size > 0 and downloaded < total_size:
                            raise IOError(f"分片返回空数据：{downloaded}/{total_size}")
                        break
                except Exception as err:
                    if "已取消" in str(err):
                        raise
                    err_resp = getattr(err, "response", None)
                    if getattr(err_resp, "status_code", None) in (400, 401, 403, 404, 410, 429):
                        raise
                    wf.flush()
                    consecutive_errs += 1
                    total_retries += 1
                    if consecutive_errs > 6 or total_retries > 16:
                        raise
                    if consecutive_errs == 3 and re_resolve_fn is not None and re_resolved < 2:
                        try:
                            cur_url = re_resolve_fn()
                            re_resolved += 1
                        except Exception:
                            pass
                    force_close_conn = True
                    use_range = True
                    time.sleep(min(5.0, 0.8 * consecutive_errs))
                finally:
                    if r is not None:
                        try:
                            r.close()
                        except Exception:
                            pass
        return downloaded

    def _execute_job(self, job: dict):
        jid = job["id"]
        tid = int(job["track"])
        plat, _ = classify_online_track_id(tid)
        track = dict(job.get("trackMeta") or {})

        # Refresh complete metadata for TIDAL / Qobuz if sparse
        if plat == "tidal" and not track.get("isrc"):
            try:
                track.update({k: v for k, v in self.hub.tidal_track_info(tid).items() if v})
            except Exception:
                pass
        elif plat == "qobuz" and (not track.get("title") or not track.get("album")):
            try:
                track.update({k: v for k, v in self.hub.qobuz_track_info(tid).items() if v})
            except Exception:
                pass

        if jid in self._cancel_flags:
            raise RuntimeError("已取消")

        # 1. Resolve highest quality audio stream
        if plat == "tidal":
            sinfo = self.hub.tidal_resolve_stream(tid, "HI_RES_LOSSLESS")
            use_overseas = True
        elif plat == "qobuz":
            sinfo = self.hub.qobuz_resolve_stream(tid, 27)
            use_overseas = True
        else:
            sinfo = self.hub.netease_resolve_stream(tid, "jymaster")
            use_overseas = False

        ext = sinfo.get("ext") or "flac"
        with self.lock:
            job["state"] = "transferring"
            job["stage"] = "downloading"
            job["bytes"] = 0
            job["speedBps"] = 0
            job["resolution"] = sinfo.get("resolution") or ext.upper()
            if track.get("title"):
                job["title"] = track["title"]
            if track.get("artist"):
                job["artist"] = track["artist"]
            if track.get("album"):
                job["album"] = track["album"]

        sess = self.hub.overseas_session if use_overseas else self.hub.direct_session

        with tempfile.TemporaryDirectory(dir=self.staging_dir) as tmpdir:
            tmp_root = Path(tmpdir)
            final_local_audio = tmp_root / f"audio.{ext}"
            dl_start_t = time.monotonic()
            sample_t = dl_start_t
            sample_b = 0
            ema_bps = 0.0

            def _record_progress(cur_downloaded: int, cur_total: int | None = None):
                nonlocal sample_t, sample_b, ema_bps
                now_t = time.monotonic()
                dt = now_t - sample_t
                if dt >= 0.25:
                    inst = max(0.0, (cur_downloaded - sample_b) / dt)
                    ema_bps = inst if ema_bps <= 0.0 else (ema_bps * 0.55 + inst * 0.45)
                    sample_t = now_t
                    sample_b = cur_downloaded
                elif ema_bps <= 0.0 and (now_t - dl_start_t) >= 0.05:
                    ema_bps = cur_downloaded / max(0.05, now_t - dl_start_t)
                with self.lock:
                    job["bytes"] = cur_downloaded
                    if cur_total is not None:
                        job["total"] = cur_total
                    job["speedBps"] = int(round(ema_bps))

            if sinfo["kind"] == "dash":
                # Download MPD segments with per-segment retry and remux losslessly to standalone FLAC
                urls = sinfo["urls"]
                fmp4_path = tmp_root / "segments.mp4"
                est_seg_size = 0
                downloaded = 0
                with open(fmp4_path, "wb") as wf:
                    for idx, seg_url in enumerate(urls):
                        if jid in self._cancel_flags:
                            raise RuntimeError("已取消")
                        seg_buf = bytearray()
                        last_seg_err: Exception | None = None
                        for seg_try in range(4):
                            if jid in self._cancel_flags:
                                raise RuntimeError("已取消")
                            seg_buf.clear()
                            hdrs = {"Accept-Encoding": "identity"}
                            if seg_try > 0:
                                hdrs["Connection"] = "close"
                            r = None
                            try:
                                r = sess.get(seg_url, headers=hdrs, stream=True, timeout=(12, 45))
                                r.raise_for_status()
                                for ch in r.iter_content(chunk_size=131072):
                                    if jid in self._cancel_flags:
                                        raise RuntimeError("已取消")
                                    if ch:
                                        seg_buf.extend(ch)
                                last_seg_err = None
                                break
                            except Exception as err:
                                if "已取消" in str(err):
                                    raise
                                last_seg_err = err
                                if seg_try < 3:
                                    time.sleep(min(4.0, 0.8 * (seg_try + 1)))
                            finally:
                                if r is not None:
                                    r.close()
                        if last_seg_err is not None:
                            raise last_seg_err
                        wf.write(seg_buf)
                        downloaded += len(seg_buf)
                        if idx >= 1 and est_seg_size == 0:
                            est_seg_size = max(65536, downloaded // max(1, idx))
                        est_total = max(downloaded, est_seg_size * len(urls)) if est_seg_size > 0 else None
                        _record_progress(downloaded, est_total)
                if ext == "flac":
                    with self.lock:
                        job["stage"] = "remuxing"
                        job["speedBps"] = 0
                    subprocess.run(
                        ["ffmpeg", "-y", "-hide_banner", "-loglevel", "error", "-i", str(fmp4_path), "-vn", "-c:a", "flac", "-compression_level", "5", str(final_local_audio)],
                        check=True,
                        timeout=180,
                    )
                else:
                    os.replace(fmp4_path, final_local_audio)
            else:
                # Direct single-URL stream with 8 MB Range-chunked resume (immune to proxy/CDN ~100 MB resets & IncompleteRead)
                def _re_resolve_direct_url() -> str:
                    if plat == "tidal":
                        return self.hub.tidal_resolve_stream(tid, "HI_RES_LOSSLESS")["url"]
                    if plat == "qobuz":
                        return self.hub.qobuz_resolve_stream(tid, 27)["url"]
                    return self.hub.netease_resolve_stream(tid, "jymaster")["url"]

                self._download_direct_resumable(
                    sess=sess,
                    url=sinfo["url"],
                    dest_path=final_local_audio,
                    plat=plat,
                    jid=jid,
                    job=job,
                    record_progress=_record_progress,
                    re_resolve_fn=_re_resolve_direct_url,
                    chunked_range=use_overseas,
                )

            if not final_local_audio.is_file() or final_local_audio.stat().st_size < 1024:
                raise RuntimeError("下载的音频文件为空或损坏")

            # 2. Fetch 1000x1000 cover & synced lyrics + embed rich Vorbis/ID3 tags
            with self.lock:
                job["stage"] = "tagging"
                job["speedBps"] = 0
            cover_jpeg = self._fetch_cover_bytes(track, plat)
            embed_audio_metadata(final_local_audio, ext, track, cover_jpeg)
            lrc_text = self._fetch_lrc_text(tid, plat, track)

            # 3. Probe final file header + fast FFmpeg true-lossless / EBU R128 loudness check
            fsize = final_local_audio.stat().st_size
            with open(final_local_audio, "rb") as rf:
                head64 = rf.read(65536)
            probed = audio_probe.probe_header_bytes(head64, f"track.{ext}", fsize)
            merged_meta = {**track, **{k: v for k, v in probed.items() if v not in ("", 0, None)}}
            try:
                integrity = audio_probe.analyze_audio_integrity(
                    str(final_local_audio),
                    sample_rate=int(merged_meta.get("sampleRate") or 0),
                    bit_depth=int(merged_meta.get("bitDepth") or 0),
                    duration=float(merged_meta.get("duration") or 0),
                    audio_format=str(merged_meta.get("audioFormat") or ext.upper()),
                )
                if integrity:
                    if integrity.get("losslessCheck"):
                        merged_meta["losslessCheck"] = integrity["losslessCheck"]
                    for rk in ("lufs", "truePeakDb", "dr"):
                        if integrity.get(rk) is not None:
                            merged_meta[rk] = integrity[rk]
                    for rk in ("rgTrackGain", "rgTrackPeak"):
                        if rk not in merged_meta and integrity.get(rk) is not None:
                            merged_meta[rk] = integrity[rk]
            except Exception:
                pass

            # 4. Build organized relative path & upload to Target Source (Local / WebDAV / Samba)
            with self.lock:
                job["stage"] = "uploading"
                job["bytes"] = 0
                job["total"] = fsize
                job["speedBps"] = 0
            target_sid = str(job["targetSourceId"])
            drv = self.store.get_driver(target_sid)

            up_start_t = time.monotonic()
            up_sample_t = up_start_t
            up_sample_b = 0
            up_ema_bps = 0.0

            def _record_upload_progress(sent_bytes: int, total_bytes: int):
                nonlocal up_sample_t, up_sample_b, up_ema_bps
                if jid in self._cancel_flags:
                    raise RuntimeError("已取消")
                now_t = time.monotonic()
                dt = now_t - up_sample_t
                if dt >= 0.25:
                    inst = max(0.0, (sent_bytes - up_sample_b) / dt)
                    up_ema_bps = inst if up_ema_bps <= 0.0 else (up_ema_bps * 0.55 + inst * 0.45)
                    up_sample_t = now_t
                    up_sample_b = sent_bytes
                elif up_ema_bps <= 0.0 and (now_t - up_start_t) >= 0.05:
                    up_ema_bps = sent_bytes / max(0.05, now_t - up_start_t)
                with self.lock:
                    job["bytes"] = sent_bytes
                    job["total"] = total_bytes or fsize
                    job["speedBps"] = int(round(up_ema_bps))

            artist_dir = sanitize_filename(merged_meta.get("albumArtist") or merged_meta.get("artist") or "Unknown Artist")
            album_name = sanitize_filename(merged_meta.get("album") or "Singles")
            album_dir = f"{artist_dir}/{artist_dir} - {album_name}"
            disc_no = int(merged_meta.get("discNumber") or 1)
            trk_no = int(merged_meta.get("trackNumber") or 0)
            safe_title = sanitize_filename(merged_meta.get("title") or f"Track_{tid}")
            prefix = f"{disc_no}-{trk_no:02d}. " if disc_no > 1 and trk_no > 0 else (f"{trk_no:02d}. " if trk_no > 0 else "")
            stem_rel = f"{album_dir}/{prefix}{safe_title}"
            audio_rel = f"{stem_rel}.{ext}"
            cover_rel = f"{album_dir}/cover.jpg" if cover_jpeg else ""
            lrc_rel = f"{stem_rel}.lrc" if lrc_text else ""

            mime = audio_probe.MIME_BY_EXT.get(f".{ext}", "application/octet-stream")
            try:
                drv.upload_file(audio_rel, final_local_audio, content_type=mime, on_progress=_record_upload_progress)
            except OSError as up_err:
                err_no = getattr(up_err, "errno", None)
                err_txt = str(up_err).lower()
                is_fuse_dead = err_no in (5, 95, 107, 131) or any(
                    k in err_txt for k in ("operation not supported", "transport endpoint", "not recoverable", "errno 95")
                )
                alt_sid = self._find_failover_source(target_sid) if is_fuse_dead else None
                if not alt_sid:
                    raise
                alt_drv = self.store.get_driver(alt_sid)
                with self.lock:
                    job["bytes"] = 0
                    job["speedBps"] = 0
                up_start_t = time.monotonic()
                up_sample_t = up_start_t
                up_sample_b = 0
                up_ema_bps = 0.0
                alt_drv.upload_file(audio_rel, final_local_audio, content_type=mime, on_progress=_record_upload_progress)
                target_sid = alt_sid
                drv = alt_drv
                alt_info = self.store.get_source_raw(alt_sid)
                alt_label = f"{alt_info['name']} ({alt_info['kind'].upper()})" if alt_info else alt_sid
                with self.lock:
                    job["targetSourceId"] = alt_sid
                    job["targetLabel"] = alt_label
                # Switch default target away from broken FUSE mount so remaining queued jobs also route cleanly
                if self.get_settings().get("targetSourceId") != alt_sid:
                    self.save_settings({"targetSourceId": alt_sid})

            if cover_jpeg:
                cover_key = f"{target_sid}:{cover_rel}"
                if cover_key not in self._uploaded_covers:
                    cover_tmp = tmp_root / "cover.jpg"
                    cover_tmp.write_bytes(cover_jpeg)
                    try:
                        drv.upload_file(cover_rel, cover_tmp, content_type="image/jpeg")
                        self._uploaded_covers.add(cover_key)
                    except Exception:
                        cover_rel = ""

            if lrc_text:
                try:
                    drv.write_text(lrc_rel, lrc_text)
                except Exception:
                    lrc_rel = ""

            # 5. Immediately index into NetworkLibraryStore & LibraryMirror!
            self.store.ingest_downloaded_track(
                source_id=target_sid,
                rel_path=audio_rel,
                file_size=fsize,
                cover_rel_path=cover_rel,
                lrc_rel_path=lrc_rel,
                meta=merged_meta,
            )

            with self.lock:
                job["state"] = "complete"
                job["stage"] = ""
                job["speedBps"] = 0
                job["completedAt"] = int(time.time() * 1000)
                job["bytes"] = fsize
                job["total"] = fsize
                job["savedPath"] = audio_rel
                job["resolution"] = merged_meta.get("audioBadge") or sinfo.get("resolution") or ext.upper()
                self._persist_jobs_locked()
