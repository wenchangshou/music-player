"""AI Lyrics Translation Engine with bilingual LRC parsing, merging, and KV caching."""
from __future__ import annotations

import hashlib
import json
import re
import time

from streaming_services import classify_online_track_id


class LyricsAiTranslator:
    """Line-by-line AI lyrics translator that caches bilingual overlays per track & LRC hash."""

    LRC_TIME_RE = re.compile(r"\[(\d{1,4}):(\d{2})(?:[.:](\d{1,3}))?[^\]]{0,6}\]")
    LRC_CREDIT_RE = re.compile(r"^[^:：]{1,14}[:：]")

    def __init__(self, store, hub, execute_ai_fn, error_cls=ValueError):
        self.store = store
        self.hub = hub
        self._execute_ai = execute_ai_fn
        self._error_cls = error_cls

    def _raise(self, status: int, msg: str):
        if self._error_cls is ValueError:
            raise ValueError(msg)
        raise self._error_cls(status, msg)

    @classmethod
    def strip_existing_translations(cls, lrc_text: str) -> str:
        """If an LRC already contains duplicate-timestamp second lines (translations), keep only primary lines."""
        lines = (lrc_text or "").splitlines()
        out = []
        last_ts: str | None = None
        last_primary_kept = False
        for raw in lines:
            s = raw.strip()
            matches = list(cls.LRC_TIME_RE.finditer(s))
            if matches and matches[0].start() == 0:
                ts_prefix = s[: matches[-1].end()]
                content = s[matches[-1].end():].strip()
                if not content:
                    continue
                if len(matches) == 1 and ts_prefix == last_ts and last_primary_kept:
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
    def has_bilingual(cls, lrc_text: str) -> bool:
        """True if at least 2 timestamps have a paired second line (translation)."""
        seen: dict[str, str] = {}
        pairs = 0
        for raw in (lrc_text or "").splitlines():
            s = raw.strip()
            matches = list(cls.LRC_TIME_RE.finditer(s))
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
    def norm_key(text: str) -> str:
        return re.sub(r"\s+", " ", str(text or "").strip()).lower()

    @classmethod
    def merge_translations(cls, lrc_text: str, trans_map: dict[str, str]) -> str:
        if not lrc_text or not trans_map:
            return lrc_text
        out: list[str] = []
        has_any_ts = bool(cls.LRC_TIME_RE.search(lrc_text))
        for raw in lrc_text.splitlines():
            s = raw.strip()
            if not s:
                continue
            matches = list(cls.LRC_TIME_RE.finditer(s))
            if matches and matches[0].start() == 0:
                content = s[matches[-1].end():].strip()
                if not content:
                    continue
                tr = trans_map.get(cls.norm_key(content), "").strip()
                if len(matches) == 1:
                    out.append(s)
                    if tr and tr != content:
                        out.append(f"{s[:matches[0].end()]}{tr}")
                else:
                    for m in matches:
                        tag = m.group(0)
                        out.append(f"{tag}{content}")
                        if tr and tr != content:
                            out.append(f"{tag}{tr}")
            else:
                out.append(s)
                if not has_any_ts and not s.startswith("["):
                    tr = trans_map.get(cls.norm_key(s), "").strip()
                    if tr and tr != s:
                        out.append(tr)
        return "\n".join(out)

    @staticmethod
    def lrc_hash(lrc_text: str) -> str:
        return hashlib.sha256((lrc_text or "").strip().encode("utf-8")).hexdigest()[:16]

    def attach_cached(self, tid: int, res: dict) -> dict:
        if not isinstance(res, dict):
            return res
        out = dict(res)
        base_lrc = str(out.get("subtitles") or out.get("lyrics") or "").strip()
        if not base_lrc:
            out["hasTranslation"] = False
            out["translationSource"] = ""
            return out
        if self.has_bilingual(base_lrc):
            out["hasTranslation"] = True
            out["translationSource"] = "lrc"
            return out
        h = self.lrc_hash(base_lrc)
        cached_raw = self.store.get_kv(f"lrc_tr_v1:{tid}:{h}", "")
        if cached_raw:
            try:
                cached = json.loads(cached_raw)
                tmap = cached.get("map") if isinstance(cached, dict) else None
                if isinstance(tmap, dict) and tmap:
                    merged = self.merge_translations(base_lrc, tmap)
                    out["lyrics"] = merged
                    if out.get("subtitles") or self.LRC_TIME_RE.search(merged):
                        out["subtitles"] = merged
                    out["hasTranslation"] = True
                    out["translationSource"] = "ai"
                    return out
            except Exception:
                pass
        out["hasTranslation"] = False
        out["translationSource"] = ""
        return out

    def translate(self, tid: int, raw_lrc: str = "", force: bool = False) -> dict:
        base_lrc = raw_lrc.strip()
        if not base_lrc and tid < 0:
            r = self.store.read_lyrics(tid, guide=False)
            base_lrc = str(r.get("subtitles") or r.get("lyrics") or "").strip()
        elif not base_lrc and tid > 0:
            plat, _ = classify_online_track_id(tid)
            r = self.hub.tidal_lyrics(tid) if plat == "tidal" else (self.hub.netease_lyrics(tid) if plat == "netease" else {})
            base_lrc = str(r.get("subtitles") or r.get("lyrics") or "").strip()
        if not base_lrc:
            self._raise(404, "当前曲目暂无可翻译的歌词")

        clean_lrc = self.strip_existing_translations(base_lrc) if self.has_bilingual(base_lrc) else base_lrc
        lrc_hash = self.lrc_hash(clean_lrc)
        kv_key = f"lrc_tr_v1:{tid}:{lrc_hash}"

        if not force:
            cached_raw = self.store.get_kv(kv_key, "")
            if cached_raw:
                try:
                    cached = json.loads(cached_raw)
                    tmap = cached.get("map") if isinstance(cached, dict) else None
                    if isinstance(tmap, dict) and tmap:
                        merged = self.merge_translations(clean_lrc, tmap)
                        return {
                            "ok": True,
                            "lyrics": merged,
                            "subtitles": merged if self.LRC_TIME_RE.search(merged) else "",
                            "hasTranslation": True,
                            "translationSource": "ai",
                            "translatedCount": len(tmap),
                            "cached": True,
                        }
                except Exception:
                    pass

        unique_lines: list[str] = []
        seen_keys: set[str] = set()
        for raw in clean_lrc.splitlines():
            s = raw.strip()
            if not s:
                continue
            matches = list(self.LRC_TIME_RE.finditer(s))
            if matches and matches[0].start() == 0:
                content = s[matches[-1].end():].strip()
            elif s.startswith("[") and s.endswith("]"):
                continue
            else:
                content = s
            if not content or len(content) < 2:
                continue
            if self.LRC_CREDIT_RE.match(content) and len(content) < 36:
                continue
            nk = self.norm_key(content)
            if nk not in seen_keys:
                seen_keys.add(nk)
                unique_lines.append(content)
                if len(unique_lines) >= 160:
                    break

        if not unique_lines:
            self._raise(400, "未找到可翻译的歌词正文")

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
            ai_res = self._execute_ai({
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
                    if self.norm_key(zh) != self.norm_key(orig):
                        trans_map[self.norm_key(orig)] = zh

        if not trans_map:
            self._raise(502, "AI 未返回有效译文，请确认歌词为外文或稍后重试")

        self.store.set_kv(
            kv_key,
            json.dumps({"map": trans_map, "updatedAt": int(time.time())}, ensure_ascii=False, separators=(",", ":")),
        )
        merged = self.merge_translations(clean_lrc, trans_map)
        return {
            "ok": True,
            "lyrics": merged,
            "subtitles": merged if self.LRC_TIME_RE.search(merged) else "",
            "hasTranslation": True,
            "translationSource": "ai",
            "translatedCount": len(trans_map),
            "cached": False,
        }
