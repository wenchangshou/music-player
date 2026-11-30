"""10-Band Parametric Equalizer (PEQ) cloud profile & audiophile preset service."""
from __future__ import annotations

import json
import time


class PeqService:
    """Manages per-user 10-band PEQ curves and built-in/custom headphone presets."""

    FREQS = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]
    PRESETS = [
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

    def __init__(self, store, error_cls=ValueError):
        self.store = store
        self._error_cls = error_cls

    def _raise(self, status: int, msg: str):
        if self._error_cls is ValueError:
            raise ValueError(msg)
        raise self._error_cls(status, msg)

    def default_profile(self) -> dict:
        return {
            "enabled": False,
            "presetId": "flat",
            "preampDb": 0.0,
            "bands": [{"freq": f, "gainDb": 0.0, "q": 1.41} for f in self.FREQS],
            "customPresets": [],
            "updatedAt": 0,
        }

    def handle(self, body: dict, username: str = "") -> dict:
        uname = (username or "").strip().lower() or "default"
        key = f"peq_v1:{uname}"
        action = str(body.get("action") or "get").strip().lower()
        raw = self.store.get_kv(key, "") or self.store.get_kv("peq_v1:default", "")
        cur = self.default_profile()
        if raw:
            try:
                loaded = json.loads(raw)
                if isinstance(loaded, dict):
                    cur.update(loaded)
            except Exception:
                pass
        if not isinstance(cur.get("bands"), list) or len(cur["bands"]) != len(self.FREQS):
            cur["bands"] = [{"freq": f, "gainDb": 0.0, "q": 1.41} for f in self.FREQS]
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
            if isinstance(in_bands, list) and len(in_bands) == len(self.FREQS):
                for idx, freq in enumerate(self.FREQS):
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
            elif isinstance(body.get("gains"), list) and len(body["gains"]) == len(self.FREQS):
                for idx, freq in enumerate(self.FREQS):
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
            return {"ok": True, "profile": cur, "presets": self.PRESETS}

        if action == "save-preset":
            pname = str(body.get("name") or "").strip()[:40]
            if not pname:
                self._raise(400, "预设名称不能为空")
            pid = f"custom_{int(time.time())}"
            gains = [float(b.get("gainDb", 0.0)) for b in cur["bands"]]
            if isinstance(body.get("gains"), list) and len(body["gains"]) == len(self.FREQS):
                gains = [max(-12.0, min(12.0, round(float(x), 1))) for x in body["gains"]]
            preamp = max(-12.0, min(6.0, round(float(body.get("preampDb", cur.get("preampDb", 0.0))), 1)))
            customs = [p for p in cur["customPresets"] if p.get("name") != pname]
            customs.append({"id": pid, "name": pname, "desc": "用户自定义曲线", "preampDb": preamp, "gains": gains})
            cur["customPresets"] = customs[-16:]
            cur["presetId"] = pid
            cur["updatedAt"] = int(time.time())
            self.store.set_kv(key, json.dumps(cur, ensure_ascii=False, separators=(",", ":")))
            return {"ok": True, "profile": cur, "presets": self.PRESETS}

        if action == "delete-preset":
            pid = str(body.get("presetId") or "").strip()
            cur["customPresets"] = [p for p in cur["customPresets"] if p.get("id") != pid]
            cur["updatedAt"] = int(time.time())
            self.store.set_kv(key, json.dumps(cur, ensure_ascii=False, separators=(",", ":")))
            return {"ok": True, "profile": cur, "presets": self.PRESETS}

        return {"ok": True, "profile": cur, "presets": self.PRESETS}
