"""Library Health Center: cross-source deduplication, missing-track detection, and batch enrichment."""
from __future__ import annotations

import json
import re
import threading
import time
import urllib.parse
import urllib.request


class LibraryHealthService:
    """Scans library health, removes redundant copies, and runs background metadata/lyrics enrichment."""

    CLASSICAL_COMPOSERS = [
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

    ARTIST_METADATA_RULES = (
        (("explosions in the sky", "天空爆炸"), ("后摇", "美国")),
        (("hammock", "哈莫克"), ("后摇", "美国")),
        (("this will destroy you",), ("后摇", "美国")),
        (("caspian",), ("后摇", "美国")),
        (("eluvium",), ("氛围音乐", "美国")),
        (("stars of the lid",), ("氛围音乐", "美国")),
        (("the album leaf",), ("后摇", "美国")),
        (("tortoise",), ("后摇", "美国")),
        (("slint",), ("后摇", "美国")),
        (("yo-yo ma", "马友友"), ("古典", "美国")),
        (("miles davis",), ("爵士", "美国")),
        (("bill evans",), ("爵士", "美国")),
        (("john coltrane",), ("爵士", "美国")),
        (("chet baker",), ("爵士", "美国")),
        (("bob dylan",), ("民谣", "美国")),
        (("nirvana",), ("摇滚", "美国")),
        (("mogwai", "魔怪"), ("后摇", "英国")),
        (("65daysofstatic",), ("后摇", "英国")),
        (("maybeshewill",), ("后摇", "英国")),
        (("talk talk",), ("后摇", "英国")),
        (("bark psychosis",), ("后摇", "英国")),
        (("pink floyd", "平克·弗洛伊德"), ("摇滚", "英国")),
        (("radiohead", "电台司令"), ("另类摇滚", "英国")),
        (("queen", "皇后乐队"), ("摇滚", "英国")),
        (("the beatles", "披头士"), ("摇滚", "英国")),
        (("coldplay", "酷玩"), ("流行摇滚", "英国")),
        (("max richter", "马克斯·里希特"), ("新古典", "英国")),
        (("brian eno",), ("氛围音乐", "英国")),
        (("portishead",), ("电子", "英国")),
        (("massive attack",), ("电子", "英国")),
        (("godspeed you! black emperor", "godspeed you black emperor"), ("后摇", "加拿大")),
        (("do make say think",), ("后摇", "加拿大")),
        (("silver mt. zion", "thee silver mt. zion"), ("后摇", "加拿大")),
        (("leonard cohen",), ("民谣", "加拿大")),
        (("diana krall",), ("爵士", "加拿大")),
        (("sigur rós", "sigur ros", "席格若斯"), ("后摇", "冰岛")),
        (("ólafur arnalds", "olafur arnalds"), ("新古典", "冰岛")),
        (("björk", "bjork"), ("实验电子", "冰岛")),
        (("múm", "mum"), ("电子", "冰岛")),
        (("jóhann jóhannsson", "johann johannsson"), ("电影原声", "冰岛")),
        (("pg.lost",), ("后摇", "瑞典")),
        (("ef",), ("后摇", "瑞典")),
        (("immanu el",), ("后摇", "瑞典")),
        (("opeth",), ("金属", "瑞典")),
        (("secret garden", "神秘园"), ("新世纪", "挪威")),
        (("röyksopp", "royksopp"), ("电子", "挪威")),
        (("wardruna",), ("世界音乐", "挪威")),
        (("god is an astronaut",), ("后摇", "爱尔兰")),
        (("and so i watch you from afar",), ("数摇", "爱尔兰")),
        (("enya", "恩雅"), ("新世纪", "爱尔兰")),
        (("u2",), ("摇滚", "爱尔兰")),
        (("mono",), ("后摇", "日本")),
        (("toe",), ("数摇", "日本")),
        (("envy",), ("后摇", "日本")),
        (("world's end girlfriend", "worlds end girlfriend"), ("后摇", "日本")),
        (("mouse on the keys",), ("数摇", "日本")),
        (("lite",), ("数摇", "日本")),
        (("ryuichi sakamoto", "坂本龙一"), ("新古典", "日本")),
        (("joe hisaishi", "久石让"), ("电影原声", "日本")),
        (("椎名林檎", "sheena ringo"), ("摇滚", "日本")),
        (("宇多田光", "utada hikaru"), ("流行", "日本")),
        (("中岛美雪", "miyuki nakajima"), ("民谣", "日本")),
        (("玉置浩二", "koji tamaki"), ("流行", "日本")),
        (("nujabes",), ("爵士嘻哈", "日本")),
        (("daft punk",), ("电子", "法国")),
        (("air",), ("电子", "法国")),
        (("yann tiersen",), ("电影原声", "法国")),
        (("alcest",), ("后摇", "法国")),
        (("nils frahm",), ("新古典", "德国")),
        (("hans zimmer", "汉斯·季默"), ("电影原声", "德国")),
        (("kraftwerk",), ("电子", "德国")),
        (("ludovico einaudi", "埃伊纳乌迪"), ("新古典", "意大利")),
        (("ennio morricone", "莫里康内"), ("电影原声", "意大利")),
        (("toundra",), ("后摇", "西班牙")),
        (("sleepmakeswaves",), ("后摇", "澳大利亚")),
        (("we lost the sea",), ("后摇", "澳大利亚")),
        (("惘闻", "wang wen"), ("后摇", "中国内地")),
        (("沼泽", "zhaoze"), ("后摇", "中国内地")),
        (("花伦", "hua lun"), ("后摇", "中国内地")),
        (("文雀", "sparrow"), ("后摇", "中国内地")),
        (("万能青年旅店",), ("摇滚", "中国内地")),
        (("窦唯",), ("摇滚", "中国内地")),
        (("朴树",), ("民谣", "中国内地")),
        (("李志",), ("民谣", "中国内地")),
        (("许巍",), ("摇滚", "中国内地")),
        (("赵雷",), ("民谣", "中国内地")),
        (("崔健",), ("摇滚", "中国内地")),
        (("草东没有派对",), ("独立摇滚", "中国台湾")),
        (("甜梅号",), ("后摇", "中国台湾")),
        (("周杰伦", "jay chou"), ("华语流行", "中国台湾")),
        (("周传雄",), ("华语流行", "中国台湾")),
        (("伍佰",), ("摇滚", "中国台湾")),
        (("陈绮贞",), ("民谣", "中国台湾")),
        (("陶喆",), ("华语流行", "中国台湾")),
        (("林俊杰",), ("华语流行", "新加坡")),
        (("孙燕姿",), ("华语流行", "新加坡")),
        (("王菲", "faye wong"), ("华语流行", "中国香港")),
        (("陈奕迅", "eason chan"), ("华语流行", "中国香港")),
        (("张国荣", "leslie cheung"), ("华语流行", "中国香港")),
        (("beyond",), ("摇滚", "中国香港")),
        (("张学友",), ("华语流行", "中国香港")),
    )

    def __init__(self, store, admin_logs, delete_tracks_fn, error_cls=ValueError, execute_ai_fn=None):
        self.store = store
        self.admin_logs = admin_logs
        self._delete_tracks = delete_tracks_fn
        self._error_cls = error_cls
        self._execute_ai = execute_ai_fn
        self.lock = threading.Lock()
        self._stop_event = threading.Event()
        self.state = {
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

    def _raise(self, status: int, msg: str):
        if self._error_cls is ValueError:
            raise ValueError(msg)
        raise self._error_cls(status, msg)

    @staticmethod
    def norm_dedupe_text(s: str) -> str:
        t = re.sub(r"\([^)]*\)|\[[^\]]*\]|【[^】]*】", " ", str(s or "").lower())
        t = re.sub(r"[^a-z0-9\u4e00-\u9fff]+", "", t)
        return t

    @staticmethod
    def quality_rank_score(meta: dict, file_size: int) -> tuple:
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

    def enrich_status(self) -> dict:
        with self.lock:
            return {"ok": True, **self.state}

    def scan(self) -> dict:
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

            nt = self.norm_dedupe_text(title)
            na = self.norm_dedupe_text(artist)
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
                    "_score": self.quality_rank_score(meta, fsize),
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

        duplicate_groups = []
        dup_track_count = 0
        for _, items in dedupe_buckets.items():
            if len(items) < 2:
                continue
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

        with self.lock:
            enrich_snap = dict(self.state)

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
            "enrichStatus": enrich_snap,
        }

    def dedupe_delete(self, ids: list, delete_files: bool = False, actor: str = "") -> dict:
        clean_ids = []
        for x in ids or []:
            try:
                clean_ids.append(int(x))
            except (TypeError, ValueError):
                pass
        if not clean_ids:
            self._raise(400, "未选择要清理的重复曲目")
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
        res = self._delete_tracks(clean_ids, actor=actor)
        res["deletedFiles"] = deleted_files
        if delete_files:
            self.admin_logs.add("WARN", "library", f"跨源去重已删除 {deleted_files} 个底层重复音频文件", actor=actor)
        return res

    @classmethod
    def lookup_artist_metadata(cls, artist: str, album_artist: str = "") -> tuple[str, str]:
        cands = []
        for raw in (album_artist, artist):
            s = str(raw or "").strip().lower()
            if s:
                cands.append(s)
                for part in re.split(r"\s*(?:~|;|；|、|/|\bfeat\.?|\bft\.)\s*", s):
                    part = part.strip()
                    if part and part not in cands:
                        cands.append(part)
        for cand in cands:
            for aliases, (genre, country) in cls.ARTIST_METADATA_RULES:
                if cand in aliases:
                    return genre, country
        return "", ""

    def _enrich_metadata_worker(self, max_n: int, actor: str = "") -> None:
        with self.store.lock:
            src_types = {
                str(r["id"]): str(r["library_type"])
                for r in self.store.conn.execute("SELECT id, library_type FROM sources").fetchall()
            }
            rows = self.store.conn.execute(
                "SELECT id, source_id, rel_path, meta_json FROM source_tracks ORDER BY source_id ASC, ord ASC"
            ).fetchall()

        pending = []
        for r in rows:
            try:
                meta = json.loads(r["meta_json"] or "{}")
            except Exception:
                meta = {}
            is_cls = bool(meta.get("classical")) or src_types.get(str(r["source_id"])) == "classical"
            if is_cls:
                continue
            cur_g = str(meta.get("genre") or "").strip()
            cur_c = str(meta.get("country") or "").strip()
            if not cur_g or not cur_c:
                pending.append((int(r["id"]), meta, not cur_g, not cur_c))
                if len(pending) >= max_n:
                    break

        with self.lock:
            self.state["total"] = len(pending)
        if not pending:
            return

        # Group by (album, artist) so rule & AI lookups happen once per album/artist
        groups: dict[tuple[str, str], list[tuple[int, dict, bool, bool]]] = {}
        for item in pending:
            _tid, meta, _ng, _nc = item
            key = (
                str(meta.get("albumArtist") or meta.get("artist") or "").strip(),
                str(meta.get("album") or "").strip(),
            )
            groups.setdefault(key, []).append(item)

        updates: list[tuple[int, dict]] = []
        ai_queue: list[tuple[tuple[str, str], list[tuple[int, dict, bool, bool]]]] = []

        for (artist_key, album_key), items in groups.items():
            if self._stop_event.is_set():
                break
            with self.lock:
                self.state["current"] = f"规则匹配：{artist_key or album_key or '未知'}"
            rule_g, rule_c = self.lookup_artist_metadata(artist_key)
            need_ai_any = False
            for tid, meta, need_g, need_c in items:
                changed = False
                if need_g and rule_g:
                    meta["genre"] = rule_g
                    need_g = False
                    changed = True
                if need_c and rule_c:
                    meta["country"] = rule_c
                    need_c = False
                    changed = True
                if changed:
                    updates.append((tid, meta))
                if need_g or need_c:
                    need_ai_any = True
            if need_ai_any and self._execute_ai is not None:
                ai_queue.append(((artist_key, album_key), items))
            else:
                with self.lock:
                    self.state["done"] += len(items)
                    if rule_g or rule_c:
                        self.state["fixed"] += len(items)

        # Flush deterministic rule updates immediately
        if updates:
            with self.store.lock, self.store.conn:
                for tid, meta in updates:
                    self.store.conn.execute(
                        "UPDATE source_tracks SET meta_json = ?, tags_enriched = 1 WHERE id = ?",
                        (json.dumps(meta, ensure_ascii=False, separators=(",", ":")), tid),
                    )
            updates.clear()

        # Batch AI classification (20 album/artist groups per call) for unresolved items
        if ai_queue and self._execute_ai is not None and not self._stop_event.is_set():
            batch_size = 20
            for i in range(0, len(ai_queue), batch_size):
                if self._stop_event.is_set():
                    break
                chunk = ai_queue[i:i + batch_size]
                prompt_lines = []
                for idx_c, ((ak, alb), items) in enumerate(chunk):
                    sample_title = str(items[0][1].get("title") or "").strip()
                    cur_g = str(items[0][1].get("genre") or "").strip()
                    prompt_lines.append(f"{idx_c}. 艺人={ak or '未知'} | 专辑={alb or sample_title} | 现有流派={cur_g or '空'}")
                with self.lock:
                    self.state["current"] = f"AI 批量识别流派与国家 ({min(i + batch_size, len(ai_queue))}/{len(ai_queue)} 组)…"
                ai_res_map: dict[int, tuple[str, str]] = {}
                try:
                    resp = self._execute_ai({
                        "messages": [
                            {
                                "role": "system",
                                "content": (
                                    "你是资深音乐资料编目专家。请为每条音乐记录补充准确的中文音乐流派(genre)和艺人所属具体国家/地区(country)。"
                                    "流派示例：后摇、摇滚、独立摇滚、华语流行、民谣、爵士、电子、新古典、电影原声、新世纪、金属、世界音乐、数摇、氛围音乐。"
                                    "国家/地区示例：中国内地、中国台湾、中国香港、新加坡、日本、韩国、美国、英国、加拿大、冰岛、瑞典、挪威、丹麦、芬兰、德国、法国、意大利、爱尔兰、澳大利亚、西班牙、俄罗斯。"
                                    "仅返回合法 JSON：{\"items\":[{\"idx\":0,\"genre\":\"...\",\"country\":\"...\"}]}"
                                ),
                            },
                            {"role": "user", "content": "\n".join(prompt_lines)},
                        ],
                        "json": True,
                        "temperature": 0.1,
                    })
                    text = str(resp.get("text") or resp.get("content") or "").strip()
                    m_json = re.search(r"\{[\s\S]*\}", text)
                    if m_json:
                        parsed = json.loads(m_json.group(0))
                        for row_ai in parsed.get("items") or []:
                            if not isinstance(row_ai, dict):
                                continue
                            idx_val = int(row_ai.get("idx", -1))
                            g_val = str(row_ai.get("genre") or "").strip()[:48]
                            c_val = str(row_ai.get("country") or "").strip()[:48]
                            if 0 <= idx_val < len(chunk) and (g_val or c_val):
                                ai_res_map[idx_val] = (g_val, c_val)
                except Exception:
                    pass

                batch_updates: list[tuple[int, dict]] = []
                for idx_c, (_key, items) in enumerate(chunk):
                    ai_g, ai_c = ai_res_map.get(idx_c, ("", ""))
                    fixed_cnt = 0
                    for tid, meta, _ng, _nc in items:
                        changed = False
                        if not str(meta.get("genre") or "").strip() and ai_g:
                            meta["genre"] = ai_g
                            changed = True
                        if not str(meta.get("country") or "").strip() and ai_c:
                            meta["country"] = ai_c
                            changed = True
                        if changed:
                            batch_updates.append((tid, meta))
                            fixed_cnt += 1
                    with self.lock:
                        self.state["done"] += len(items)
                        self.state["fixed"] += fixed_cnt
                if batch_updates:
                    with self.store.lock, self.store.conn:
                        for tid, meta in batch_updates:
                            self.store.conn.execute(
                                "UPDATE source_tracks SET meta_json = ?, tags_enriched = 1 WHERE id = ?",
                                (json.dumps(meta, ensure_ascii=False, separators=(",", ":")), tid),
                            )

    def start_batch_enrich(self, mode: str = "lyrics", limit: int = 80, actor: str = "") -> dict:
        clean_mode = (mode or "lyrics").strip().lower()
        if clean_mode not in ("lyrics", "classical", "metadata", "all"):
            clean_mode = "lyrics"
        max_n = max(1, min(int(limit or 80), 2000 if clean_mode == "metadata" else 300))
        with self.lock:
            if self.state["running"]:
                return {"ok": True, "alreadyRunning": True, **self.state}
            self._stop_event.clear()
            self.state = {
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
                if clean_mode == "metadata":
                    self._enrich_metadata_worker(max_n, actor=actor)
                    if self.state["fixed"] > 0:
                        self.store._sync_mirror_from_db()
                    self.admin_logs.add(
                        "INFO",
                        "library",
                        f"批量补全流派与国家结束: 处理 {self.state['done']} 首，成功补齐 {self.state['fixed']} 首",
                        actor=actor,
                    )
                    return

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

                with self.lock:
                    self.state["total"] = len(targets)

                for tid, rel_path, meta, need_lrc, need_cls in targets:
                    if self._stop_event.is_set():
                        break
                    title = str(meta.get("title") or "").strip()
                    artist = str(meta.get("artist") or "").strip()
                    album = str(meta.get("album") or "").strip()
                    with self.lock:
                        self.state["current"] = f"{artist} - {title}" if artist else title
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
                                for needle, canonical in self.CLASSICAL_COMPOSERS:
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
                        with self.lock:
                            self.state["done"] += 1
                            if fixed_this:
                                self.state["fixed"] += 1
                    except Exception:
                        with self.lock:
                            self.state["done"] += 1
                            self.state["failed"] += 1
                    time.sleep(0.25)

                if self.state["fixed"] > 0:
                    self.store._sync_mirror_from_db()
                self.admin_logs.add(
                    "INFO",
                    "library",
                    f"批量补全结束 ({clean_mode}): 处理 {self.state['done']} 首，成功补齐 {self.state['fixed']} 首",
                    actor=actor,
                )
            except Exception as err:
                with self.lock:
                    self.state["error"] = str(err)
            finally:
                with self.lock:
                    self.state["running"] = False
                    self.state["finishedAt"] = int(time.time())
                    self.state["current"] = ""

        threading.Thread(target=_worker, name="library-batch-enrich", daemon=True).start()
        return self.enrich_status()

    def stop_batch_enrich(self) -> dict:
        self._stop_event.set()
        return self.enrich_status()
