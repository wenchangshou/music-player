"""Local Cache -> Cloud Drive archive engine with rate limiting, size verification, zero-loss migration & off-peak scheduler."""
from __future__ import annotations

import datetime as _dt
import json
import posixpath
import threading
import time

import audio_probe


class LocalArchiveManager:
    """Archives local-folder albums to WebDAV / SMB / CloudDrive sources without losing track IDs or metadata."""

    def __init__(self, store, admin_logs, error_cls=ValueError):
        self.store = store
        self.admin_logs = admin_logs
        self._error_cls = error_cls
        self.lock = threading.Lock()
        self._stop_event = threading.Event()
        self.state = {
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

    def _raise(self, status: int, msg: str):
        if self._error_cls is ValueError:
            raise ValueError(msg)
        raise self._error_cls(status, msg)

    def load_config(self) -> dict:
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

    def save_config(self, body: dict, actor: str = "") -> dict:
        cfg = self.load_config()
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

    def status(self, source_id: str = "") -> dict:
        all_sources = self.store.list_sources(redact_secrets=True)
        local_sources = [s for s in all_sources if s.get("kind") == "local" and s.get("enabled")]
        target_sources = [s for s in all_sources if s.get("enabled")]
        cfg = self.load_config()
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

        with self.lock:
            job = dict(self.state)

        return {
            "ok": True,
            "localSources": local_sources,
            "targetSources": target_sources,
            "selectedSourceId": active_src,
            "albums": albums[:200],
            "job": job,
            "config": cfg,
        }

    def start(self, body: dict, actor: str = "") -> dict:
        source_id = str(body.get("sourceId") or "").strip()
        target_source_id = str(body.get("targetSourceId") or "").strip()
        if not source_id or not target_source_id:
            self._raise(400, "请选择来源本地源和目标网盘源")
        if source_id == target_source_id:
            self._raise(400, "来源与目标存储源不能相同")
        src_raw = self.store.get_source_raw(source_id)
        dst_raw = self.store.get_source_raw(target_source_id)
        if not src_raw or src_raw.get("kind") != "local":
            self._raise(400, "归档来源必须是本地目录存储源")
        if not dst_raw or not dst_raw.get("enabled"):
            self._raise(400, "目标存储源不存在或已禁用")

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
            self._raise(400, "未找到可归档的本地音轨")

        with self.lock:
            if self.state["running"]:
                self._raise(409, "已有归档上传任务正在运行，请等待完成或先取消")
            self._stop_event.clear()
            total_bytes = sum(int(x.get("file_size") or 0) for x in selected)
            self.state = {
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
                    if self._stop_event.is_set():
                        break
                    tid = int(item["id"])
                    rel = str(item["rel_path"] or "")
                    cov_rel = str(item.get("cover_rel_path") or "")
                    lrc_rel = str(item.get("lrc_rel_path") or "")
                    local_audio = src_drv._target(rel)
                    with self.lock:
                        self.state["currentFile"] = posixpath.basename(rel)
                    if not local_audio.is_file():
                        with self.lock:
                            self.state["failedTracks"] += 1
                            self.state["lastError"] = f"本地文件缺失: {rel}"
                            self.state["errors"] = (self.state["errors"] + [f"缺失: {rel}"])[-20:]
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
                            with self.lock:
                                self.state["sentBytes"] = cur_total
                                if spd is not None:
                                    self.state["speedBps"] = spd

                        dst_drv.upload_file(rel, local_audio, on_progress=_on_prog, max_bps=max_bps)
                        remote_sz = dst_drv.file_size(rel) if hasattr(dst_drv, "file_size") else fsize
                        if remote_sz >= 0 and remote_sz != fsize:
                            raise IOError(f"上传校验失败: 本地 {fsize}B != 远端 {remote_sz}B")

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
                        with self.lock:
                            self.state["completedTracks"] += 1
                            self.state["sentBytes"] = base_sent
                    except Exception as err:
                        with self.lock:
                            self.state["failedTracks"] += 1
                            self.state["lastError"] = str(err)
                            self.state["errors"] = (self.state["errors"] + [f"{posixpath.basename(rel)}: {err}"])[-20:]
                self.admin_logs.add(
                    "INFO",
                    "archive",
                    f"本地归档完成: 成功 {self.state['completedTracks']}/{self.state['totalTracks']} 首 -> {dst_raw['name']}",
                    actor=actor,
                )
            finally:
                with self.lock:
                    self.state["running"] = False
                    self.state["speedBps"] = 0
                    self.state["currentFile"] = ""
                    self.state["finishedAt"] = int(time.time())

        threading.Thread(target=_worker, name="local-cache-archive", daemon=True).start()
        return {"ok": True, "job": dict(self.state)}

    def cancel(self) -> dict:
        self._stop_event.set()
        with self.lock:
            return {"ok": True, "job": dict(self.state)}

    def scheduler_loop(self) -> None:
        time.sleep(120)
        while True:
            try:
                cfg = self.load_config()
                if cfg.get("enabled") and cfg.get("sourceId") and cfg.get("targetSourceId"):
                    now_h = _dt.datetime.now().hour
                    sh = int(cfg.get("startHour", 1))
                    eh = int(cfg.get("endHour", 7))
                    in_window = (sh <= now_h < eh) if sh < eh else (now_h >= sh or now_h < eh)
                    if in_window and not self.state["running"]:
                        st = self.status(cfg["sourceId"])
                        if st.get("albums"):
                            self.start({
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
