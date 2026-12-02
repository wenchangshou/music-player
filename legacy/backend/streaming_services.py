#!/usr/bin/env python3
"""Unified Cloud Streaming Hub (TIDAL + Qobuz + NetEase Cloud Music) with Overseas Proxy."""
from __future__ import annotations

import base64
import hashlib
import json
import re
import threading
import time
import urllib.parse
import xml.etree.ElementTree as ET
from typing import Any

import requests
from requests.adapters import HTTPAdapter

from network_sources import NetworkLibraryStore

# Safe JS integer ID ranges (matching Android QobuzClient & NeteaseClient 100%)
QOBUZ_ID_BASE = 1 << 51       # 2,251,799,813,685,248
NETEASE_ID_BASE = 1 << 52     # 4,503,599,627,370,496
MAX_JS_SAFE_ID = 1 << 53      # 9,007,199,254,740,992

# Official TIDAL Device + Hi-Res Client Profiles (matching tiddl)
_TIDAL_DEF_CID, _TIDAL_DEF_SEC = (
    base64.b64decode("NE4zbjZRMXg5NUxMNUs3cDtvS09YZkpXMzcxY1g2eGFaMFB5aGdHTkJkTkxsQlpkNEFLS1lvdWdNamlrPQ==")
    .decode("utf-8")
    .split(";")
)
_TIDAL_HIRES_CID = "6BDSRdpK9hqEBTgU"
_TIDAL_HIRES_SEC = "xeuPmY7nbpZ9IIbLAcQ93shka1VNheUAqN6IcszjTG8="

DEFAULT_NETEASE_GATEWAY = "https://music.5ifly.art/netease"


def classify_online_track_id(track_id: int) -> tuple[str, int]:
    """Return ('local'|'tidal'|'qobuz'|'netease', native_id)."""
    tid = int(track_id)
    if tid < 0:
        return ("local", tid)
    if tid >= NETEASE_ID_BASE:
        return ("netease", tid - NETEASE_ID_BASE)
    if tid >= QOBUZ_ID_BASE:
        return ("qobuz", tid - QOBUZ_ID_BASE)
    return ("tidal", tid)


def normalize_proxy_url(raw: str) -> str:
    val = (raw or "").strip()
    if not val:
        return ""
    if "://" not in val:
        val = "http://" + val
    sp = urllib.parse.urlsplit(val)
    scheme = sp.scheme.lower()
    if scheme == "socks5":
        # Use socks5h so DNS resolution also goes through proxy (prevents GFW DNS pollution)
        val = "socks5h://" + val[len("socks5://"):]
    elif scheme not in ("http", "https", "socks5h"):
        raise ValueError("代理协议仅支持 http://, https:// 或 socks5://")
    if not sp.hostname or not sp.port:
        raise ValueError("代理地址需包含主机与端口，例如 http://127.0.0.1:7890")
    return val


def parse_tidal_dash_segments(mpd_xml: str | bytes) -> tuple[list[str], str]:
    """Extract ordered [init_url, seg1_url, ...] and codec from TIDAL DASH MPD XML."""
    if isinstance(mpd_xml, bytes):
        mpd_xml = mpd_xml.decode("utf-8", errors="replace")
    root = ET.fromstring(mpd_xml)

    def local_tag(t: str) -> str:
        return t.rsplit("}", 1)[-1] if "}" in t else t

    best_rep = None
    best_bw = -1
    parent_base = ""
    parent_seg = None

    for period in root:
        if local_tag(period.tag) != "Period":
            continue
        p_base = ""
        for ch in period:
            if local_tag(ch.tag) == "BaseURL" and ch.text:
                p_base = ch.text.strip()
        for aset in period:
            if local_tag(aset.tag) != "AdaptationSet":
                continue
            a_mime = (aset.get("mimeType") or aset.get("contentType") or "").lower()
            if a_mime and "audio" not in a_mime:
                continue
            a_base = p_base
            a_seg = None
            for ch in aset:
                lt = local_tag(ch.tag)
                if lt == "BaseURL" and ch.text:
                    a_base = ch.text.strip()
                elif lt == "SegmentTemplate":
                    a_seg = ch
            for rep in aset:
                if local_tag(rep.tag) != "Representation":
                    continue
                bw = int(rep.get("bandwidth") or 0)
                codecs = (rep.get("codecs") or "").lower()
                # Prefer FLAC stereo representations over lossy/Atmos
                score = bw + (10_000_000 if codecs == "flac" else 0)
                if score > best_bw:
                    best_bw = score
                    best_rep = rep
                    parent_base = a_base
                    parent_seg = a_seg

    if best_rep is None:
        raise ValueError("DASH 清单中未找到音频音轨")

    codecs = (best_rep.get("codecs") or "flac").lower()
    rep_id = best_rep.get("id") or ""
    rep_bw = best_rep.get("bandwidth") or ""
    base_url = parent_base
    seg_tpl = parent_seg
    for ch in best_rep:
        lt = local_tag(ch.tag)
        if lt == "BaseURL" and ch.text:
            base_url = ch.text.strip()
        elif lt == "SegmentTemplate":
            seg_tpl = ch

    if seg_tpl is None:
        raise ValueError("DASH 清单缺少 SegmentTemplate")

    def _fill(tpl: str, num: int | None = None, time_val: int | None = None) -> str:
        out = tpl.replace("$RepresentationID$", rep_id).replace("$Bandwidth$", rep_bw)
        if num is not None:
            out = re.sub(
                r"\$Number(?:%0(\d+)d)?\$",
                lambda m: f"{num:0{int(m.group(1))}d}" if m.group(1) else str(num),
                out,
            )
        if time_val is not None:
            out = out.replace("$Time$", str(time_val))
        if base_url and not out.startswith(("http://", "https://")):
            out = urllib.parse.urljoin(base_url, out)
        return out

    init_tpl = seg_tpl.get("initialization") or ""
    media_tpl = seg_tpl.get("media") or ""
    start_num = int(seg_tpl.get("startNumber") or 1)
    if not media_tpl:
        raise ValueError("DASH SegmentTemplate 缺少 media 模板")

    urls: list[str] = []
    if init_tpl:
        urls.append(_fill(init_tpl, num=0, time_val=0))
    else:
        urls.append(_fill(media_tpl, num=0, time_val=0))

    timeline = None
    for ch in seg_tpl:
        if local_tag(ch.tag) == "SegmentTimeline":
            timeline = ch
            break
    if timeline is None:
        raise ValueError("DASH 清单缺少 SegmentTimeline")

    cur_num = start_num
    cur_time = 0
    for s_el in timeline:
        if local_tag(s_el.tag) != "S":
            continue
        if s_el.get("t") is not None:
            cur_time = int(s_el.get("t"))  # type: ignore[arg-type]
        dur = int(s_el.get("d") or 0)
        repeat = int(s_el.get("r") or 0)
        for _ in range(1 + max(0, repeat)):
            urls.append(_fill(media_tpl, num=cur_num, time_val=cur_time))
            cur_num += 1
            cur_time += dur

    return urls, codecs


class StreamingHub:
    """Manages Overseas Proxy + TIDAL + Qobuz + NetEase authentication, catalog & stream URLs."""

    def __init__(self, store: NetworkLibraryStore, netease_gateway_url: str = DEFAULT_NETEASE_GATEWAY):
        self.store = store
        self.lock = threading.RLock()
        self.netease_gateway = netease_gateway_url.rstrip("/")

        self.overseas_session = requests.Session()
        adapter = HTTPAdapter(pool_connections=16, pool_maxsize=24, max_retries=1)
        self.overseas_session.mount("http://", adapter)
        self.overseas_session.mount("https://", adapter)
        self.overseas_session.headers["User-Agent"] = (
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
        )

        self.direct_session = requests.Session()
        self.direct_session.trust_env = False
        self.direct_session.mount("http://", adapter)
        self.direct_session.mount("https://", adapter)
        self.direct_session.headers["User-Agent"] = self.overseas_session.headers["User-Agent"]

        self._tidal_device_grant: dict[str, Any] | None = None
        self._netease_qr_grant: dict[str, Any] | None = None
        self._qobuz_refresh_lock = threading.Lock()
        self._qobuz_rr_idx: int = 0
        self._apply_saved_proxy()
        threading.Thread(target=self._qobuz_keepalive_loop, name="qobuz-token-keepalive", daemon=True).start()

    # ─── Overseas Proxy Configuration ─────────────────────────────────────

    def get_proxy_config(self) -> dict:
        raw = self.store.get_kv("streaming_proxy", "{}")
        try:
            cfg = json.loads(raw) if raw else {}
        except Exception:
            cfg = {}
        return {
            "enabled": bool(cfg.get("enabled", False)),
            "url": str(cfg.get("url") or ""),
        }

    def _apply_saved_proxy(self):
        cfg = self.get_proxy_config()
        with self.lock:
            if cfg["enabled"] and cfg["url"]:
                self.overseas_session.proxies = {"http": cfg["url"], "https": cfg["url"]}
                self.overseas_session.trust_env = False
            else:
                self.overseas_session.proxies = {}
                self.overseas_session.trust_env = False

    def save_proxy_config(self, enabled: bool, raw_url: str) -> dict:
        clean_url = normalize_proxy_url(raw_url) if raw_url.strip() else ""
        if enabled and not clean_url:
            raise ValueError("启用代理时请填写代理地址（例如 http://127.0.0.1:7890 或 socks5://127.0.0.1:1080）")
        cfg = {"enabled": bool(enabled and clean_url), "url": clean_url}
        self.store.set_kv("streaming_proxy", json.dumps(cfg))
        self._apply_saved_proxy()
        return cfg

    def test_proxy(self, raw_url: str = "", enabled: bool = True) -> dict:
        clean = normalize_proxy_url(raw_url) if raw_url.strip() else ""
        sess = requests.Session()
        sess.trust_env = False
        if enabled and clean:
            sess.proxies = {"http": clean, "https": clean}
        results = {}
        for name, test_url in (("TIDAL", "https://auth.tidal.com"), ("Qobuz", "https://www.qobuz.com")):
            t0 = time.time()
            try:
                resp = sess.get(test_url, timeout=(6, 8), allow_redirects=False)
                resp.close()
                ms = round((time.time() - t0) * 1000)
                results[name] = {"ok": resp.status_code < 500, "status": resp.status_code, "ms": ms}
            except Exception as err:
                results[name] = {"ok": False, "error": str(err)[:120]}
        sess.close()
        return {"proxy": clean if enabled else "直连", "results": results}

    def status_summary(self) -> dict:
        tidal = self._load_tidal_session()
        qobuz = self._load_qobuz_session()
        netease = self._load_netease_session()
        now = int(time.time())
        pool = self._normalize_qobuz_pool(qobuz, now=now)
        active_accts = [a for a in pool if a.get("status") == "active"]
        primary = active_accts[0] if active_accts else (pool[0] if pool else {})
        pub_accounts = [
            {
                "id": a["id"],
                "name": a.get("name") or a.get("user_id") or a["id"],
                "label": a.get("label") or "",
                "country": a.get("country") or "",
                "hires": bool(a.get("hires")),
                "status": a.get("status") or "active",
                "usedCount": int(a.get("used_count") or 0),
                "lastError": a.get("last_error") or "",
                "cooldownLeft": max(0, int(a.get("cooldown_until") or 0) - now) if a.get("status") == "cooldown" else 0,
            }
            for a in pool
        ]
        return {
            "proxy": self.get_proxy_config(),
            "tidal": {
                "loggedIn": bool(tidal.get("access_token")),
                "userId": tidal.get("user_id") or "",
                "country": tidal.get("country_code") or "",
                "username": tidal.get("username") or "",
                "hiRes": bool(tidal.get("hires_token") or tidal.get("refresh_token")),
            },
            "qobuz": {
                "loggedIn": len(active_accts) > 0,
                "expired": len(pool) > 0 and len(active_accts) == 0,
                "activeCount": len(active_accts),
                "totalCount": len(pool),
                "name": primary.get("name") or "",
                "label": primary.get("label") or "",
                "country": primary.get("country") or "",
                "hiRes": any(bool(a.get("hires")) for a in active_accts) if active_accts else bool(primary.get("hires")),
                "refreshedAt": int(primary.get("refreshed_at") or 0),
                "accounts": pub_accounts,
            },
            "netease": {
                "loggedIn": bool(netease.get("session")),
                "uid": netease.get("uid") or "",
                "nickname": netease.get("nickname") or "",
            },
        }

    # ─── 1. TIDAL Integration ─────────────────────────────────────────────

    def _load_tidal_session(self) -> dict:
        try:
            return json.loads(self.store.get_kv("tidal_session", "{}") or "{}")
        except Exception:
            return {}

    def _save_tidal_session(self, data: dict):
        self.store.set_kv("tidal_session", json.dumps(data, ensure_ascii=False))

    def tidal_logout(self) -> dict:
        self.store.set_kv("tidal_session", "{}")
        self._tidal_device_grant = None
        return self.status_summary()

    def tidal_device_start(self) -> dict:
        resp = self.overseas_session.post(
            "https://auth.tidal.com/v1/oauth2/device_authorization",
            data={"client_id": _TIDAL_DEF_CID, "scope": "r_usr+w_usr+w_sub"},
            timeout=(10, 15),
        )
        if resp.status_code >= 400:
            raise RuntimeError(f"TIDAL 设备码请求失败 (HTTP {resp.status_code})，请检查海外代理是否可用")
        data = resp.json()
        uri = data.get("verificationUriComplete") or data.get("verificationUri") or "https://link.tidal.com"
        if not uri.startswith("http"):
            uri = "https://" + uri
        self._tidal_device_grant = {
            "device_code": data["deviceCode"],
            "user_code": data["userCode"],
            "verification_uri": uri,
            "expires_at": time.time() + int(data.get("expiresIn", 300)),
            "interval": int(data.get("interval", 5)),
        }
        return {
            "userCode": data["userCode"],
            "verificationUri": uri,
            "expiresIn": int(data.get("expiresIn", 300)),
        }

    def tidal_device_poll(self) -> dict:
        grant = self._tidal_device_grant
        if not grant or time.time() > grant["expires_at"]:
            self._tidal_device_grant = None
            raise RuntimeError("设备码已过期，请重新点击获取")
        resp = self.overseas_session.post(
            "https://auth.tidal.com/v1/oauth2/token",
            data={
                "client_id": _TIDAL_DEF_CID,
                "device_code": grant["device_code"],
                "grant_type": "urn:ietf:params:oauth:grant-type:device_code",
                "scope": "r_usr+w_usr+w_sub",
            },
            auth=(_TIDAL_DEF_CID, _TIDAL_DEF_SEC),
            timeout=(10, 15),
        )
        if resp.status_code in (400, 401):
            err = (resp.json() if resp.content else {}).get("error", "")
            if err in ("authorization_pending", "slow_down"):
                return {"pending": True, "userCode": grant["user_code"], "verificationUri": grant["verification_uri"]}
            self._tidal_device_grant = None
            raise RuntimeError(f"TIDAL 授权失败: {err or resp.status_code}")
        resp.raise_for_status()
        tok = resp.json()
        user = tok.get("user") or {}
        sess = {
            "access_token": tok["access_token"],
            "refresh_token": tok.get("refresh_token") or "",
            "expires_at": int(time.time()) + int(tok.get("expires_in", 86400)),
            "user_id": str(user.get("userId") or ""),
            "country_code": str(user.get("countryCode") or "US").upper(),
            "username": str(user.get("username") or user.get("email") or user.get("userId") or ""),
            "hires_token": "",
            "hires_expires_at": 0,
        }
        self._save_tidal_session(sess)
        self._tidal_device_grant = None
        try:
            self._ensure_tidal_hires_token()
        except Exception:
            pass
        return {"pending": False, "status": self.status_summary()}

    def tidal_login_token(self, access_token: str, refresh_token: str = "") -> dict:
        at = access_token.strip()
        if at.lower().startswith("bearer "):
            at = at[7:].strip()
        if not at:
            raise ValueError("Access Token 不能为空")
        resp = self.overseas_session.get(
            "https://api.tidal.com/v1/sessions",
            headers={"Authorization": f"Bearer {at}"},
            timeout=(10, 15),
        )
        if resp.status_code >= 400:
            raise RuntimeError(f"TIDAL Token 验证失败 (HTTP {resp.status_code})")
        info = resp.json()
        sess = {
            "access_token": at,
            "refresh_token": refresh_token.strip(),
            "expires_at": int(time.time()) + 86400,
            "user_id": str(info.get("userId") or ""),
            "country_code": str(info.get("countryCode") or "US").upper(),
            "username": str(info.get("userId") or ""),
            "hires_token": "",
            "hires_expires_at": 0,
        }
        self._save_tidal_session(sess)
        if sess["refresh_token"]:
            try:
                self._ensure_tidal_hires_token()
            except Exception:
                pass
        return self.status_summary()

    def _ensure_tidal_token(self, force_refresh: bool = False) -> tuple[str, str, str]:
        with self.lock:
            sess = self._load_tidal_session()
            if not sess.get("access_token"):
                raise RuntimeError("请先在「流媒体账号与代理」中登录 TIDAL")
            now = int(time.time())
            if (force_refresh or sess.get("expires_at", 0) <= now + 90) and sess.get("refresh_token"):
                resp = self.overseas_session.post(
                    "https://auth.tidal.com/v1/oauth2/token",
                    data={
                        "client_id": _TIDAL_DEF_CID,
                        "refresh_token": sess["refresh_token"],
                        "grant_type": "refresh_token",
                        "scope": "r_usr+w_usr+w_sub",
                    },
                    auth=(_TIDAL_DEF_CID, _TIDAL_DEF_SEC),
                    timeout=(10, 15),
                )
                if resp.status_code == 200:
                    data = resp.json()
                    sess["access_token"] = data["access_token"]
                    sess["expires_at"] = now + int(data.get("expires_in", 86400))
                    if data.get("refresh_token"):
                        sess["refresh_token"] = data["refresh_token"]
                    self._save_tidal_session(sess)
            return sess["access_token"], sess.get("country_code") or "US", sess.get("user_id") or ""

    def _ensure_tidal_hires_token(self) -> str:
        with self.lock:
            sess = self._load_tidal_session()
            now = int(time.time())
            if sess.get("hires_token") and sess.get("hires_expires_at", 0) > now + 90:
                return sess["hires_token"]
            if not sess.get("refresh_token"):
                return ""
            resp = self.overseas_session.post(
                "https://auth.tidal.com/v1/oauth2/token",
                data={
                    "client_id": _TIDAL_HIRES_CID,
                    "client_secret": _TIDAL_HIRES_SEC,
                    "refresh_token": sess["refresh_token"],
                    "grant_type": "refresh_token",
                    "scope": "r_usr+w_usr",
                },
                timeout=(10, 15),
            )
            if resp.status_code == 200:
                data = resp.json()
                sess["hires_token"] = data["access_token"]
                sess["hires_expires_at"] = now + int(data.get("expires_in", 86400))
                self._save_tidal_session(sess)
                return sess["hires_token"]
            return ""

    def _tidal_api(self, method: str, path: str, params: dict | None = None, data: dict | None = None) -> dict:
        token, country, user_id = self._ensure_tidal_token()
        path = path.replace("{user}", user_id)
        q = dict(params or {})
        q.setdefault("countryCode", country)
        url = f"https://api.tidal.com/v1/{path.lstrip('/')}"
        resp = self.overseas_session.request(
            method, url, params=q, data=data, headers={"Authorization": f"Bearer {token}"}, timeout=(10, 20)
        )
        if resp.status_code == 401:
            token, country, _ = self._ensure_tidal_token(force_refresh=True)
            resp = self.overseas_session.request(
                method, url, params=q, data=data, headers={"Authorization": f"Bearer {token}"}, timeout=(10, 20)
            )
        if resp.status_code >= 400:
            msg = ""
            try:
                msg = resp.json().get("userMessage") or resp.json().get("error") or ""
            except Exception:
                pass
            raise RuntimeError(f"TIDAL 请求失败 (HTTP {resp.status_code}){': ' + msg if msg else ''}")
        return resp.json() if resp.content else {}

    @staticmethod
    def _format_tidal_track(item: dict, album_fallback: dict | None = None) -> dict | None:
        if "item" in item and isinstance(item["item"], dict):
            item = item["item"]
        tid = int(item.get("id") or 0)
        if tid <= 0:
            return None
        title = str(item.get("title") or "")
        ver = str(item.get("version") or "").strip()
        if ver and ver.lower() != "null" and ver not in title:
            title = f"{title} ({ver})"
        artist_obj = item.get("artist") or ((item.get("artists") or [None])[0]) or {}
        artist_name = str(artist_obj.get("name") or "")
        album_obj = item.get("album") or album_fallback or {}
        album_title = str(album_obj.get("title") or "")
        cover = str(album_obj.get("cover") or "")
        tags = (item.get("mediaMetadata") or {}).get("tags") or []
        aq = str(item.get("audioQuality") or "")
        is_hires = "HIRES_LOSSLESS" in tags or "HI_RES_LOSSLESS" in tags or aq in ("HI_RES_LOSSLESS", "HIRES_LOSSLESS")
        is_lossless = is_hires or "LOSSLESS" in tags or aq == "LOSSLESS"
        q_label = "Max" if is_hires else ("High" if is_lossless else "")
        rel_date = str(item.get("streamStartDate") or album_obj.get("releaseDate") or "")
        return {
            "id": tid,
            "kind": "tidal",
            "source": "TIDAL",
            "isLocal": False,
            "title": title,
            "artist": artist_name,
            "artist_id": str(artist_obj.get("id") or ""),
            "album": album_title,
            "album_id": str(album_obj.get("id") or ""),
            "albumArtist": artist_name,
            "cover": cover,
            "duration": int(item.get("duration") or 0),
            "trackNumber": int(item.get("trackNumber") or 0),
            "discNumber": int(item.get("volumeNumber") or 1),
            "year": rel_date[:4] if len(rel_date) >= 4 else "",
            "isrc": str(item.get("isrc") or ""),
            "copyright": str(item.get("copyright") or ""),
            "lossless": is_lossless,
            "qualityLabel": q_label,
            "streamUrl": f"/api/stream/{tid}",
        }

    @staticmethod
    def _format_tidal_collection(item: dict, kind: str) -> dict | None:
        if "item" in item and isinstance(item["item"], dict):
            item = item["item"]
        cid = str(item.get("uuid") if kind == "PLAYLIST" else item.get("id") or "")
        if not cid:
            return None
        title = str(item.get("name") if kind == "ARTIST" else item.get("title") or "")
        artist_obj = item.get("artist") or ((item.get("artists") or [None])[0]) or {}
        author = str(artist_obj.get("name") or "")
        date = str(item.get("releaseDate") or "")
        year = date[:4] if len(date) >= 4 else ""
        sub = f"{author} · {year}".strip(" ·")
        if kind == "PLAYLIST":
            cover = str(item.get("squareImage") or item.get("image") or "")
        elif kind == "ARTIST":
            cover = str(item.get("picture") or item.get("selectedAlbumCoverFallback") or "")
        else:
            cover = str(item.get("cover") or "")
        tags = (item.get("mediaMetadata") or {}).get("tags") or []
        q_label = "Max" if ("HIRES_LOSSLESS" in tags or "HI_RES_LOSSLESS" in tags) else ("High" if "LOSSLESS" in tags else "")
        return {
            "id": cid,
            "uuid": cid if kind == "PLAYLIST" else "",
            "kind": "tidal",
            "source": "tidal",
            "sourceName": "TIDAL",
            "title": title,
            "name": title,
            "artist": author,
            "year": year,
            "subtitle": sub,
            "cover": cover,
            "qualityLabel": q_label,
            "volumes": int(item.get("numberOfVolumes") or 1),
        }

    def tidal_search_tracks(self, query: str, offset: int = 0) -> list[dict]:
        res = self._tidal_api("GET", "search", {"types": "TRACKS", "query": query, "limit": 50, "offset": offset})
        items = (res.get("tracks") or {}).get("items") or []
        return [t for t in (self._format_tidal_track(x) for x in items) if t]

    def tidal_collections(self, kind: str, query: str = "", offset: int = 0) -> list[dict]:
        k = (kind or "ALBUM").upper()
        if query.strip():
            tmap = {"ALBUM": ("ALBUMS", "albums"), "ARTIST": ("ARTISTS", "artists"), "PLAYLIST": ("PLAYLISTS", "playlists")}
            st, key = tmap.get(k, ("ALBUMS", "albums"))
            res = self._tidal_api("GET", "search", {"types": st, "query": query, "limit": 40, "offset": offset})
            items = (res.get(key) or {}).get("items") or []
        else:
            fmap = {"ALBUM": "albums", "ARTIST": "artists", "PLAYLIST": "playlists"}
            sub = fmap.get(k, "albums")
            res = self._tidal_api("GET", f"users/{{user}}/favorites/{sub}", {"limit": 50, "offset": offset})
            items = res.get("items") or []
        return [c for c in (self._format_tidal_collection(x, k) for x in items) if c]

    def tidal_collection_tracks(self, kind: str, cid: str, offset: int = 0) -> list[dict]:
        k = (kind or "ALBUM").upper()
        album_meta = None
        if k == "ALBUM":
            album_meta = self._tidal_api("GET", f"albums/{cid}")
            res = self._tidal_api("GET", f"albums/{cid}/tracks", {"limit": 100, "offset": offset})
        elif k == "ARTIST":
            res = self._tidal_api("GET", f"artists/{cid}/toptracks", {"limit": 50, "offset": offset})
        else:
            res = self._tidal_api("GET", f"playlists/{cid}/tracks", {"limit": 100, "offset": offset})
        items = res.get("items") or []
        return [t for t in (self._format_tidal_track(x, album_fallback=album_meta) for x in items) if t]

    def tidal_artist_albums(self, artist_id: str) -> list[dict]:
        res = self._tidal_api("GET", f"artists/{artist_id}/albums", {"limit": 50, "offset": 0})
        items = res.get("items") or []
        return [c for c in (self._format_tidal_collection(x, "ALBUM") for x in items) if c]

    def tidal_favorites(self, offset: int = 0) -> dict:
        res = self._tidal_api("GET", "users/{user}/favorites/tracks", {"limit": 50, "offset": offset, "order": "DATE", "orderDirection": "DESC"})
        items = res.get("items") or []
        tracks = [t for t in (self._format_tidal_track(x) for x in items) if t]
        total = int(res.get("totalNumberOfItems") or len(tracks))
        nxt = (offset + len(tracks)) if (offset + len(tracks) < total and tracks) else -1
        return {"tracks": tracks, "total": total, "next": nxt}

    def tidal_toggle_favorite(self, track_id: int, enabled: bool = True) -> dict:
        if enabled:
            self._tidal_api("POST", "users/{user}/favorites/tracks", data={"trackIds": str(track_id)})
        else:
            self._tidal_api("DELETE", f"users/{{user}}/favorites/tracks/{track_id}")
        return {"ok": True}

    def tidal_track_info(self, track_id: int) -> dict:
        raw = self._tidal_api("GET", f"tracks/{int(track_id)}")
        tr = self._format_tidal_track(raw)
        if not tr:
            raise RuntimeError("找不到该 TIDAL 曲目")
        try:
            credits = self._tidal_api("GET", f"tracks/{int(track_id)}/credits")
            if isinstance(credits, list):
                for entry in credits:
                    rtype = str(entry.get("type") or "").lower()
                    names = [c.get("name") for c in (entry.get("contributors") or []) if c.get("name")]
                    if not names:
                        continue
                    joined = " / ".join(names)
                    if "composer" in rtype and not tr.get("composer"):
                        tr["composer"] = joined
                    elif "conductor" in rtype and not tr.get("conductor"):
                        tr["conductor"] = joined
                    elif ("orchestra" in rtype or "ensemble" in rtype) and not tr.get("ensemble"):
                        tr["ensemble"] = joined
        except Exception:
            pass
        return tr

    def tidal_lyrics(self, track_id: int) -> dict:
        try:
            res = self._tidal_api("GET", f"tracks/{int(track_id)}/lyrics")
            sub = str(res.get("subtitles") or "").strip()
            lyr = str(res.get("lyrics") or "").strip()
            return {"lyrics": sub or lyr, "subtitles": sub}
        except Exception:
            return {"lyrics": "", "subtitles": ""}

    def tidal_resolve_stream(self, track_id: int, quality: str = "HI_RES_LOSSLESS") -> dict:
        """Return {'kind': 'direct'|'dash', 'url': ..., 'urls': [...], 'ext': 'flac'|'m4a', 'bitDepth': ..., 'sampleRate': ..., 'resolution': ...}."""
        token, country, _ = self._ensure_tidal_token()
        hires_tok = self._ensure_tidal_hires_token() if quality == "HI_RES_LOSSLESS" else ""
        path_url = f"https://api.tidal.com/v1/tracks/{int(track_id)}/playbackinfopostpaywall"
        params = {
            "playbackmode": "STREAM",
            "assetpresentation": "FULL",
            "audioquality": quality,
            "countryCode": country,
        }
        resp = None
        if hires_tok:
            resp = self.overseas_session.get(path_url, params=params, headers={"Authorization": f"Bearer {hires_tok}"}, timeout=(10, 20))
            if resp.status_code in (401, 403) or (resp.status_code == 200 and resp.json().get("audioQuality") not in ("HI_RES_LOSSLESS", "LOSSLESS")):
                resp.close()
                resp = None
        if resp is None:
            resp = self.overseas_session.get(path_url, params=params, headers={"Authorization": f"Bearer {token}"}, timeout=(10, 20))
        if resp.status_code >= 400 and quality == "HI_RES_LOSSLESS":
            resp.close()
            params["audioquality"] = "LOSSLESS"
            resp = self.overseas_session.get(path_url, params=params, headers={"Authorization": f"Bearer {token}"}, timeout=(10, 20))
        if resp.status_code >= 400:
            raise RuntimeError(f"TIDAL 音频流获取失败 (HTTP {resp.status_code})")

        info = resp.json()
        bd = int(info.get("bitDepth") or 16)
        sr = int(info.get("sampleRate") or 44100)
        aq = str(info.get("audioQuality") or "")
        mmime = str(info.get("manifestMimeType") or "")
        raw_manifest = base64.b64decode(info["manifest"])

        if mmime == "application/dash+xml":
            urls, codecs = parse_tidal_dash_segments(raw_manifest)
            res_label = f"{'Max · Hi-Res' if (bd > 16 or sr > 48000) else 'High'} FLAC · {bd} bit / {sr / 1000:g} kHz"
            return {
                "kind": "dash",
                "urls": urls,
                "codecs": codecs,
                "ext": "flac" if codecs == "flac" else "m4a",
                "bitDepth": bd,
                "sampleRate": sr,
                "audioQuality": aq,
                "resolution": res_label,
            }

        mjson = json.loads(raw_manifest.decode("utf-8"))
        if mjson.get("encryptionType", "NONE") != "NONE":
            raise RuntimeError("TIDAL 返回了加密流，无法无损直出")
        url = (mjson.get("urls") or [""])[0]
        mime = str(mjson.get("mimeType") or "audio/flac").lower()
        ext = "flac" if "flac" in mime else ("m4a" if "mp4" in mime else "aac")
        res_label = f"{'Max · Hi-Res' if (bd > 16 or sr > 48000) else 'High'} {ext.upper()} · {bd} bit / {sr / 1000:g} kHz"
        return {
            "kind": "direct",
            "url": url,
            "mime": mime,
            "ext": ext,
            "bitDepth": bd,
            "sampleRate": sr,
            "audioQuality": aq,
            "resolution": res_label,
        }

    # ─── 2. Qobuz Integration ─────────────────────────────────────────────

    def _load_qobuz_session(self) -> dict:
        try:
            return json.loads(self.store.get_kv("qobuz_session", "{}") or "{}")
        except Exception:
            return {}

    def _save_qobuz_session(self, data: dict):
        self.store.set_kv("qobuz_session", json.dumps(data, ensure_ascii=False))

    def _normalize_qobuz_pool(self, sess: dict, now: int | None = None) -> list[dict]:
        cur_now = int(time.time()) if now is None else now
        raw_list = sess.get("accounts")
        pool: list[dict] = []
        if isinstance(raw_list, list):
            for item in raw_list:
                if isinstance(item, dict) and item.get("token"):
                    a = dict(item)
                    if a.get("status") == "cooldown" and int(a.get("cooldown_until") or 0) <= cur_now:
                        a["status"] = "active"
                        a["cooldown_until"] = 0
                        a["last_error"] = ""
                    pool.append(a)
        elif sess.get("token"):
            tok = str(sess["token"])
            uid = str(sess.get("user_id") or "")
            aid = f"qbz_{uid}" if uid else f"qbz_{hashlib.sha1(tok.encode('utf-8')).hexdigest()[:10]}"
            pool.append({
                "id": aid,
                "token": tok,
                "user_id": uid,
                "name": str(sess.get("name") or uid or "Qobuz Account"),
                "label": str(sess.get("label") or ""),
                "country": str(sess.get("country") or ""),
                "hires": bool(sess.get("hires")),
                "status": "expired" if sess.get("auth_expired") else "active",
                "cooldown_until": 0,
                "refreshed_at": int(sess.get("refreshed_at") or 0),
                "used_count": 0,
                "last_error": "账号受限或已过期" if sess.get("auth_expired") else "",
            })
        return pool

    def _persist_qobuz_pool_locked(self, sess: dict, pool: list[dict]) -> None:
        sess["accounts"] = pool
        active = [a for a in pool if a.get("status") == "active"]
        head = active[0] if active else (pool[0] if pool else None)
        if head:
            sess["token"] = head["token"]
            sess["user_id"] = head.get("user_id") or ""
            sess["name"] = head.get("name") or ""
            sess["label"] = head.get("label") or ""
            sess["country"] = head.get("country") or ""
            sess["hires"] = bool(head.get("hires"))
            sess["auth_expired"] = len(active) == 0
            sess["refreshed_at"] = int(head.get("refreshed_at") or 0)
        else:
            for k in ("token", "user_id", "name", "label", "country", "hires", "auth_expired", "refreshed_at"):
                sess.pop(k, None)
        self._save_qobuz_session(sess)

    def active_qobuz_count(self) -> int:
        with self.lock:
            sess = self._load_qobuz_session()
            pool = self._normalize_qobuz_pool(sess)
            return sum(1 for a in pool if a.get("status") == "active")

    def qobuz_remove_account(self, account_id: str = "") -> dict:
        target = (account_id or "").strip()
        with self.lock:
            sess = self._load_qobuz_session()
            pool = self._normalize_qobuz_pool(sess)
            if target == "__dead__":
                pool = [a for a in pool if a.get("status") in ("active", "cooldown")]
            elif target:
                pool = [a for a in pool if a.get("id") != target]
            self._persist_qobuz_pool_locked(sess, pool)
        return self.status_summary()

    def qobuz_logout(self) -> dict:
        with self.lock:
            old = self._load_qobuz_session()
            kept = {k: old[k] for k in ("app_id", "secrets", "secret", "private_key", "scraped_at") if k in old}
            self._save_qobuz_session(kept)
        return self.status_summary()

    def _ensure_qobuz_app_credentials(self, force: bool = False) -> tuple[str, list[str]]:
        sess = self._load_qobuz_session()
        now = int(time.time())
        if not force and sess.get("app_id") and sess.get("secrets") and (now - int(sess.get("scraped_at", 0)) < 3 * 86400):
            cands = ([sess["secret"]] if sess.get("secret") else []) + [s for s in sess["secrets"] if s != sess.get("secret")]
            return str(sess["app_id"]), cands

        login_html = self.overseas_session.get("https://play.qobuz.com/login", timeout=(12, 20)).text
        m_bundle = re.search(r'<script src="(/resources/[\d.]+-[a-z]\d{3}/bundle\.js)"></script>', login_html)
        if not m_bundle:
            raise RuntimeError("无法获取 Qobuz Web 播放器脚本，请检查海外代理")
        js = self.overseas_session.get("https://play.qobuz.com" + m_bundle.group(1), timeout=(12, 35)).text
        m_app = re.search(r'production:\{api:\{appId:"(\d{9})",appSecret:"(\w{32})"', js)
        if not m_app:
            raise RuntimeError("Qobuz 脚本中未找到 app_id")
        app_id = m_app.group(1)
        m_pk = re.search(r'authenticate\(\{privateKey:"(\w+)"', js)
        private_key = m_pk.group(1) if m_pk else "6lz8C03UDIC7"

        seeds: dict[str, list[str]] = {}
        for sm in re.finditer(r'[a-z]\.initialSeed\("([\w=]+)",window\.utimezone\.([a-z]+)\)', js):
            seeds[sm.group(2)] = [sm.group(1)]
        zones = list(seeds.keys())
        if len(zones) >= 2:
            zones[0], zones[1] = zones[1], zones[0]
        zone_pat = "|".join(z.capitalize() for z in zones)
        secrets_out: list[str] = []
        if zone_pat:
            for im in re.finditer(rf'name:"\w+/({zone_pat})",info:"([\w=]+)",extras:"([\w=]+)"', js):
                zlow = im.group(1).lower()
                if zlow in seeds:
                    seeds[zlow].extend([im.group(2), im.group(3)])
        for z in zones:
            joined = "".join(seeds[z])
            if len(joined) > 44:
                try:
                    sec = base64.b64decode(joined[:-44]).decode("utf-8")
                    if re.fullmatch(r"\w{16,64}", sec) and sec not in secrets_out:
                        secrets_out.append(sec)
                except Exception:
                    pass
        if not secrets_out:
            secrets_out.append(m_app.group(2))

        sess["app_id"] = app_id
        sess["secrets"] = secrets_out
        sess["private_key"] = private_key
        sess["scraped_at"] = now
        self._save_qobuz_session(sess)
        return app_id, secrets_out

    def qobuz_oauth_url(self) -> dict:
        app_id, _ = self._ensure_qobuz_app_credentials()
        redir = urllib.parse.quote("https://play.qobuz.com/discover", safe="")
        return {
            "oauthUrl": f"https://www.qobuz.com/signin/oauth?ext_app_id={app_id}&redirect_url={redir}",
            "webPlayerUrl": "https://play.qobuz.com/login",
        }

    def _qobuz_keepalive_loop(self):
        """Proactively renew all active Qobuz pool tokens every 25 minutes."""
        time.sleep(15)
        while True:
            try:
                self.qobuz_refresh_session(force=False)
            except Exception:
                pass
            time.sleep(1500)

    def _refresh_single_qobuz_account(self, acct: dict, app_id: str, force: bool = False) -> bool:
        tok = str(acct.get("token") or "").strip()
        if not tok:
            return False
        now = int(time.time())
        if not force and (now - int(acct.get("refreshed_at") or 0) < 1200):
            return acct.get("status") == "active"
        headers = {
            "X-App-Id": app_id,
            "X-User-Auth-Token": tok,
            "Origin": "https://play.qobuz.com",
            "Referer": "https://play.qobuz.com/",
            "Accept": "application/json, text/plain, */*",
            "Accept-Language": "fr-FR,fr;q=0.9,en-US;q=0.8,en;q=0.7",
        }
        try:
            resp = self.overseas_session.post(
                "https://www.qobuz.com/api.json/0.2/user/login",
                params={"app_id": app_id, "extra": "partner"},
                data={"extra": "partner"},
                headers=headers,
                timeout=(12, 20),
            )
            try:
                if resp.status_code == 200:
                    data = resp.json()
                    new_tok = str(data.get("user_auth_token") or "").strip()
                    if new_tok:
                        acct["token"] = new_tok
                    if isinstance(data.get("user"), dict):
                        u = data["user"]
                        cred = u.get("credential") or {}
                        params = cred.get("parameters") or {}
                        lbl = str(cred.get("label") or cred.get("description") or params.get("shortLabel") or acct.get("label") or "")
                        acct["label"] = lbl
                        acct["hires"] = bool(params.get("hires_streaming") or "studio" in lbl.lower() or "sublime" in lbl.lower() or acct.get("hires"))
                        acct["name"] = str(u.get("email") or u.get("login") or u.get("display_name") or acct.get("name") or "")
                        acct["country"] = str(u.get("country_code") or u.get("countryCode") or acct.get("country") or "")
                    acct["status"] = "active"
                    acct["refreshed_at"] = now
                    acct["last_error"] = ""
                    return True
                if resp.status_code == 401:
                    acct["status"] = "expired"
                    acct["last_error"] = "HTTP 401 令牌过期"
                    return False
                if resp.status_code == 403:
                    rj = resp.json() if resp.content else {}
                    if rj.get("error_code") == "USER_BLOCKED" or "blocked" in str(rj.get("message") or "").lower():
                        acct["status"] = "blocked"
                        acct["last_error"] = "USER_BLOCKED 官方封禁"
                        return False
            finally:
                resp.close()
        except Exception:
            pass
        return acct.get("status") == "active"

    def qobuz_refresh_session(self, force: bool = False) -> bool:
        """Renew all active Qobuz accounts in the pool via user/login (extra=partner)."""
        with self._qobuz_refresh_lock:
            try:
                app_id, _ = self._ensure_qobuz_app_credentials()
            except Exception:
                return False
            with self.lock:
                sess = self._load_qobuz_session()
                pool = self._normalize_qobuz_pool(sess)
            if not pool:
                return False
            any_ok = False
            changed = False
            for acct in pool:
                if acct.get("status") not in ("active", "cooldown") and not force:
                    continue
                prev_tok = acct.get("token")
                prev_st = acct.get("status")
                prev_ref = acct.get("refreshed_at")
                ok = self._refresh_single_qobuz_account(acct, app_id, force=force)
                if ok:
                    any_ok = True
                if (acct.get("token"), acct.get("status"), acct.get("refreshed_at")) != (prev_tok, prev_st, prev_ref):
                    changed = True
                time.sleep(0.3)
            if changed:
                with self.lock:
                    cur_sess = self._load_qobuz_session()
                    self._persist_qobuz_pool_locked(cur_sess, pool)
            return any_ok

    def _pick_next_qobuz_account_locked(self, pool: list[dict], exclude_ids: set[str], prefer_hires: bool = False) -> dict | None:
        n = len(pool)
        if n == 0:
            return None
        candidates: list[tuple[int, dict]] = []
        for offset in range(n):
            idx = (self._qobuz_rr_idx + offset) % n
            a = pool[idx]
            if a.get("status") == "active" and a["id"] not in exclude_ids:
                candidates.append((idx, a))
        if not candidates:
            return None
        if prefer_hires:
            hires_cands = [(i, a) for i, a in candidates if a.get("hires")]
            if hires_cands:
                candidates = hires_cands
        chosen_idx, chosen = candidates[0]
        self._qobuz_rr_idx = (chosen_idx + 1) % n
        return chosen

    def _update_pool_account_locked(self, acct_id: str, mutator) -> None:
        sess = self._load_qobuz_session()
        pool = self._normalize_qobuz_pool(sess)
        for a in pool:
            if a["id"] == acct_id:
                mutator(a)
                break
        self._persist_qobuz_pool_locked(sess, pool)

    def _qobuz_call(
        self,
        path: str,
        params: dict,
        auth_required: bool = True,
        post: bool = False,
        fixed_token: str = "",
        count_usage: bool = False,
    ) -> dict:
        app_id, _ = self._ensure_qobuz_app_credentials()

        def _send_with_token(tok_str: str):
            q = {"app_id": app_id, **params}
            hdrs = {
                "X-App-Id": app_id,
                "Origin": "https://play.qobuz.com",
                "Referer": "https://play.qobuz.com/",
                "Accept": "application/json, text/plain, */*",
                "Accept-Language": "fr-FR,fr;q=0.9,en-US;q=0.7",
                "Sec-Fetch-Site": "same-site",
                "Sec-Fetch-Mode": "cors",
                "Sec-Fetch-Dest": "empty",
            }
            if tok_str:
                hdrs["X-User-Auth-Token"] = tok_str
            url = f"https://www.qobuz.com/api.json/0.2/{path.lstrip('/')}"
            return (
                self.overseas_session.post(url, data=q, headers=hdrs, timeout=(12, 20))
                if post
                else self.overseas_session.get(url, params=q, headers=hdrs, timeout=(12, 20))
            )

        # Unauthenticated call or explicit candidate token verification during login
        if not auth_required or fixed_token:
            resp = _send_with_token(fixed_token if auth_required else "")
            try:
                if resp.status_code >= 400:
                    rj = resp.json() if resp.content else {}
                    msg = rj.get("message") or ""
                    if rj.get("error_code") == "USER_BLOCKED" or "account is blocked" in msg.lower():
                        raise RuntimeError("该 Qobuz 账号已被官方风控封禁 (USER_BLOCKED)")
                    raise RuntimeError(f"Qobuz 请求失败 (HTTP {resp.status_code}){': ' + msg if msg else ''}")
                return resp.json()
            finally:
                resp.close()

        # Authenticated call -> Round-Robin across active pool accounts with automatic failover!
        tried_ids: set[str] = set()
        last_account_err = ""
        prefer_hires = path == "track/getFileUrl"

        for _ in range(16):
            with self.lock:
                sess = self._load_qobuz_session()
                pool = self._normalize_qobuz_pool(sess)
                if not pool:
                    raise RuntimeError("请先在「流媒体账号与代理」中添加 Qobuz 账号")
                acct = self._pick_next_qobuz_account_locked(pool, tried_ids, prefer_hires=prefer_hires)
                if acct is not None:
                    acct = dict(acct)
                    self._persist_qobuz_pool_locked(sess, pool)

            if acct is None:
                if last_account_err:
                    raise RuntimeError(last_account_err)
                raise RuntimeError("Qobuz 号池内暂无可用账号（均已过期或被风控封禁），请补充新的 Qobuz 账号")

            aid = acct["id"]
            tried_ids.add(aid)

            # Proactively refresh this account's sliding token if older than 25 minutes
            if path != "user/login" and int(time.time()) - int(acct.get("refreshed_at") or 0) > 1500:
                if self._refresh_single_qobuz_account(acct, app_id, force=False):
                    with self.lock:
                        self._update_pool_account_locked(aid, lambda a, u=acct: a.update(u))

            resp = _send_with_token(acct["token"])
            try:
                if resp.status_code == 200:
                    data = resp.json()
                    if count_usage and not data.get("sample"):
                        with self.lock:
                            self._update_pool_account_locked(
                                aid, lambda a: a.update({"used_count": int(a.get("used_count") or 0) + 1, "last_error": ""})
                            )
                    return data

                rj = {}
                try:
                    rj = resp.json() if resp.content else {}
                except Exception:
                    pass
                msg = str(rj.get("message") or "")
                err_code = str(rj.get("error_code") or "")

                # 1. Rate-limited (429): put ONLY this account on cooldown and failover to next account!
                if resp.status_code == 429:
                    cd_sec = min(600, max(60, int(resp.headers.get("Retry-After") or 120)))
                    with self.lock:
                        self._update_pool_account_locked(
                            aid,
                            lambda a, c=cd_sec: a.update({
                                "status": "cooldown",
                                "cooldown_until": int(time.time()) + c,
                                "last_error": f"HTTP 429 限流冷却({c}s)",
                            }),
                        )
                    last_account_err = f"Qobuz 请求频率受限 (HTTP 429)，账号已进入 {cd_sec}s 冷却"
                    continue

                # 2. Unauthorized (401): try 1 token renewal on this account; if dead, mark expired & failover!
                if resp.status_code == 401 and path != "user/login":
                    resp.close()
                    if self._refresh_single_qobuz_account(acct, app_id, force=True):
                        with self.lock:
                            self._update_pool_account_locked(aid, lambda a, u=acct: a.update(u))
                        resp2 = _send_with_token(acct["token"])
                        try:
                            if resp2.status_code == 200:
                                data2 = resp2.json()
                                if count_usage and not data2.get("sample"):
                                    with self.lock:
                                        self._update_pool_account_locked(
                                            aid, lambda a: a.update({"used_count": int(a.get("used_count") or 0) + 1})
                                        )
                                return data2
                        finally:
                            resp2.close()
                    with self.lock:
                        self._update_pool_account_locked(
                            aid, lambda a: a.update({"status": "expired", "last_error": "HTTP 401 令牌失效"})
                        )
                    last_account_err = "Qobuz 号池账号登录令牌已过期 (HTTP 401)，请补充或更新 localuser"
                    continue

                # 3. Account blocked (403 USER_BLOCKED): quarantine ONLY this account & failover to next account!
                if err_code == "USER_BLOCKED" or "account is blocked" in msg.lower():
                    with self.lock:
                        self._update_pool_account_locked(
                            aid, lambda a: a.update({"status": "blocked", "last_error": "USER_BLOCKED 官方封禁"})
                        )
                    last_account_err = "Qobuz 号池内所有账号均已被官方风控封禁 (USER_BLOCKED)，请添加新的 Qobuz 账号"
                    continue

                # Non-account error (e.g., 400 Invalid Request Signature or 404 Track not found) -> raise immediately
                raise RuntimeError(f"Qobuz 请求失败 (HTTP {resp.status_code}){': ' + msg if msg else ''}")
            finally:
                resp.close()

        raise RuntimeError(last_account_err or "Qobuz 号池请求失败")

    @staticmethod
    def _parse_qobuz_paste(raw: str) -> dict:
        """Extract {'code': ..., 'token': ..., 'user_id': ..., 'user_obj': ...} from any pasted Qobuz string."""
        s = (raw or "").strip()
        if not s:
            return {}
        # 1. Redirect URL or query string with code_autorisation=...
        m_code = re.search(r"(?:[?&]|^)code_autorisation=([^&#\s]+)", s)
        if m_code:
            return {"code": urllib.parse.unquote(m_code.group(1))}

        # 2. localStorage 'localuser' JSON (direct, single-quoted from DevTools Console, or nested infos)
        s_unwrapped = s
        if len(s_unwrapped) >= 2 and s_unwrapped[0] == "'" and s_unwrapped[-1] == "'":
            s_unwrapped = s_unwrapped[1:-1].strip()

        def _walk_json(val: Any) -> tuple[str, str, dict | None]:
            if isinstance(val, str):
                vs = val.strip()
                if vs.startswith("{") and vs.endswith("}"):
                    try:
                        return _walk_json(json.loads(vs))
                    except Exception:
                        pass
                return "", "", None
            if isinstance(val, dict):
                tok = str(val.get("token") or val.get("user_auth_token") or "").strip()
                uid = str(val.get("id") or val.get("user_id") or val.get("userId") or "").strip()
                uobj = val if (val.get("display_name") or val.get("credential") or val.get("login") or val.get("email")) else None
                for sub_k in ("infos", "user", "localuser", "data"):
                    if sub_k in val:
                        st, su, so = _walk_json(val[sub_k])
                        tok = tok or st
                        uid = uid or su
                        uobj = uobj or so
                return tok, uid, uobj
            return "", "", None

        if (s_unwrapped.startswith("{") and s_unwrapped.endswith("}")) or (s_unwrapped.startswith('"') and s_unwrapped.endswith('"')):
            try:
                parsed = json.loads(s_unwrapped)
                tok, uid, uobj = _walk_json(parsed)
                if tok:
                    return {"token": tok, "user_id": uid, "user_obj": uobj}
            except Exception:
                pass

        # 3. Header / cURL snippet: X-User-Auth-Token: <tok>
        m_hdr = re.search(r"X-User-Auth-Token\s*[:=]\s*['\"]?([A-Za-z0-9._~+-]{20,512})", s, re.IGNORECASE)
        if m_hdr:
            return {"token": m_hdr.group(1)}

        # 4. Bare token string
        clean_tok = s.strip("'\" ")
        if re.fullmatch(r"[A-Za-z0-9._~+-]{20,512}", clean_tok):
            return {"token": clean_tok}
        return {}

    @classmethod
    def _split_qobuz_batch_paste(cls, raw_input: str) -> list[str]:
        s = (raw_input or "").strip()
        if not s:
            return []
        # Check if multiple lines each parse independently as separate accounts/tokens
        lines = [ln.strip() for ln in s.splitlines() if ln.strip()]
        if len(lines) > 1:
            valid_lines = [ln for ln in lines if cls._parse_qobuz_paste(ln)]
            if len(valid_lines) >= 2:
                return valid_lines
        return [s]

    def _verify_and_upsert_qobuz_entry(self, chunk: str, fallback_uid: str = "") -> dict:
        parsed = self._parse_qobuz_paste(chunk)
        self._ensure_qobuz_app_credentials()
        sess = self._load_qobuz_session()

        if parsed.get("code"):
            pk = sess.get("private_key") or "6lz8C03UDIC7"
            cb = self._qobuz_call("oauth/callback", {"code": parsed["code"], "private_key": pk}, auth_required=False)
            tok = str(cb.get("token") or cb.get("user_auth_token") or "").strip()
            uid = str(cb.get("user_id") or cb.get("userId") or fallback_uid or "").strip()
            if not tok:
                raise RuntimeError("Qobuz 授权码已失效或已被网页端消费，请复制 localuser 内容登录")
        elif parsed.get("token"):
            tok = parsed["token"]
            uid = str(fallback_uid or parsed.get("user_id") or "").strip()
        else:
            raise ValueError("无法识别粘贴的 Qobuz 凭证，请粘贴 play.qobuz.com 的 localuser 内容或 X-User-Auth-Token")

        user = None
        if uid:
            try:
                user = self._qobuz_call("user/get", {"user_id": uid}, auth_required=True, fixed_token=tok)
            except Exception as e:
                if "USER_BLOCKED" in str(e) or "401" in str(e):
                    raise
                user = None
        if not user:
            try:
                res = self._qobuz_call("user/login", {"extra": "partner"}, auth_required=True, post=True, fixed_token=tok)
                user = res.get("user")
                if res.get("user_auth_token"):
                    tok = str(res["user_auth_token"]).strip()
            except Exception as e:
                if "USER_BLOCKED" in str(e):
                    raise
        if not user and parsed.get("user_obj"):
            self._qobuz_call("favorite/getUserFavorites", {"type": "albums", "limit": 1}, auth_required=True, fixed_token=tok)
            user = parsed["user_obj"]
        if not user:
            self._qobuz_call("favorite/getUserFavorites", {"type": "albums", "limit": 1}, auth_required=True, fixed_token=tok)
            user = {"id": uid, "name": uid or f"Qobuz-{tok[:6]}"}

        return self._upsert_qobuz_pool_account(tok, user)

    def qobuz_login(self, email: str = "", password: str = "", user_auth_token: str = "", user_id: str = "") -> dict:
        raw_input = user_auth_token.strip()
        if raw_input:
            chunks = self._split_qobuz_batch_paste(raw_input)
            added = 0
            errors: list[str] = []
            for ch in chunks:
                try:
                    self._verify_and_upsert_qobuz_entry(ch, fallback_uid=user_id if len(chunks) == 1 else "")
                    added += 1
                except Exception as err:
                    errors.append(str(err))
            if added == 0 and errors:
                raise RuntimeError(errors[0])
            st = self.status_summary()
            st["addedCount"] = added
            if errors:
                st["partialErrors"] = errors
            return st

        if not email.strip() or not password:
            raise ValueError("请先在 play.qobuz.com 登录并粘贴 localuser / Token（支持多行批量导入多个账号）")
        pwd = password if re.fullmatch(r"[0-9a-f]{32}", password) else hashlib.md5(password.encode("utf-8")).hexdigest()
        try:
            res = self._qobuz_call("user/login", {"email": email.strip(), "password": pwd}, auth_required=False)
        except Exception as err:
            if "401" in str(err) or "authentication is required" in str(err).lower():
                raise RuntimeError(
                    "Qobuz 官方现已停用第三方密码直连 API（即使密码正确也会返回 401）。请点击「1. 打开 Qobuz 网页版登录」，再复制 localuser 或 Token 粘贴加入号池！"
                )
            raise
        tok = str(res.get("user_auth_token") or "")
        if not tok:
            raise RuntimeError("Qobuz 登录未返回有效 Token")
        self._upsert_qobuz_pool_account(tok, res.get("user") or {})
        return self.status_summary()

    def _upsert_qobuz_pool_account(self, token: str, user: dict) -> dict:
        cred = user.get("credential") or {}
        params = cred.get("parameters") or {}
        label = str(cred.get("label") or cred.get("description") or params.get("shortLabel") or "")
        is_hires = bool(params.get("hires_streaming") or "studio" in label.lower() or "sublime" in label.lower() or not cred)
        uid = str(user.get("id") or "").strip()
        disp_name = str(user.get("email") or user.get("login") or user.get("display_name") or user.get("name") or uid or f"Qobuz-{token[:6]}")
        country = str(user.get("country_code") or user.get("countryCode") or "")
        aid = f"qbz_{uid}" if uid else f"qbz_{hashlib.sha1((disp_name + ':' + token).encode('utf-8')).hexdigest()[:10]}"
        now = int(time.time())

        with self.lock:
            sess = self._load_qobuz_session()
            pool = self._normalize_qobuz_pool(sess, now=now)
            matched = None
            for existing in pool:
                if (uid and existing.get("user_id") == uid) or existing.get("id") == aid or existing.get("token") == token:
                    matched = existing
                    break
            if matched is not None:
                matched.update({
                    "id": aid,
                    "token": token,
                    "user_id": uid or matched.get("user_id") or "",
                    "name": disp_name,
                    "label": label or matched.get("label") or "",
                    "country": country or matched.get("country") or "",
                    "hires": is_hires,
                    "status": "active",
                    "cooldown_until": 0,
                    "refreshed_at": now,
                    "last_error": "",
                })
                entry = matched
            else:
                entry = {
                    "id": aid,
                    "token": token,
                    "user_id": uid,
                    "name": disp_name,
                    "label": label,
                    "country": country,
                    "hires": is_hires,
                    "status": "active",
                    "cooldown_until": 0,
                    "refreshed_at": now,
                    "used_count": 0,
                    "last_error": "",
                }
                pool.append(entry)
            self._persist_qobuz_pool_locked(sess, pool)
        return entry

    @staticmethod
    def _format_qobuz_track(t: dict, album_ctx: dict | None = None) -> dict | None:
        raw_id = int(t.get("id") or 0)
        if raw_id <= 0:
            return None
        qid = QOBUZ_ID_BASE + raw_id
        album = t.get("album") or album_ctx or {}
        title = str(t.get("title") or "")
        ver = str(t.get("version") or "").strip()
        if ver and ver.lower() != "null" and ver not in title:
            title = f"{title} ({ver})"
        work = str(t.get("work") or "").strip()
        part = ""
        if work and work.lower() != "null" and not title.lower().startswith(work.lower()):
            part = title
            title = f"{work}: {title}"
        perf = t.get("performer") or album.get("artist") or {}
        artist_name = str(perf.get("name") or "")
        img = album.get("image") or {}
        cover = str(img.get("large") or img.get("small") or img.get("thumbnail") or "").replace("_230.", "_600.")
        bd = int(t.get("maximum_bit_depth") or 16)
        sr = int(round(float(t.get("maximum_sampling_rate") or 44.1) * 1000))
        comp_obj = t.get("composer") or album.get("composer") or {}
        composer = str(comp_obj.get("name") or "").strip()
        conductor = ""
        ensemble = ""
        performers_str = str(t.get("performers") or "")
        if performers_str and performers_str.lower() != "null":
            conds, enss = [], []
            for seg in re.split(r"\s+-\s+", performers_str):
                if "," not in seg:
                    continue
                person, role = seg.split(",", 1)
                person, rlow = person.strip(), role.strip().lower()
                if not person:
                    continue
                if "conductor" in rlow or "direction" in rlow:
                    conds.append(person)
                elif any(w in rlow for w in ("orchestra", "ensemble", "choir", "quartet", "philharmon")):
                    enss.append(person)
                elif "composer" in rlow and not composer:
                    composer = person
            conductor = " / ".join(conds)
            ensemble = " / ".join(enss)

        rel_date = str(album.get("release_date_original") or "")
        return {
            "id": qid,
            "kind": "qobuz",
            "source": "Qobuz",
            "isLocal": False,
            "title": title,
            "artist": artist_name,
            "album": str(album.get("title") or ""),
            "qobuz_album": str(album.get("id") or ""),
            "albumArtist": str((album.get("artist") or {}).get("name") or artist_name),
            "cover": cover,
            "duration": int(t.get("duration") or 0),
            "trackNumber": int(t.get("track_number") or 0),
            "discNumber": int(t.get("media_number") or 1),
            "year": rel_date[:4] if len(rel_date) >= 4 else "",
            "genre": str((album.get("genre") or {}).get("name") or ""),
            "label": str((album.get("label") or {}).get("name") or ""),
            "isrc": str(t.get("isrc") or ""),
            "composer": composer,
            "work": work if work.lower() != "null" else "",
            "part": part,
            "conductor": conductor,
            "ensemble": ensemble,
            "bitDepth": bd,
            "sampleRate": sr,
            "lossless": bd >= 16,
            "qualityLabel": f"Hi-Res {bd}/{sr / 1000:g}k" if (bd > 16 or sr > 48000) else "CD",
            "streamUrl": f"/api/stream/{qid}",
        }

    @staticmethod
    def _format_qobuz_collection(c: dict, kind: str) -> dict | None:
        raw_id = str(c.get("id") or "")
        if not raw_id:
            return None
        cid = f"qobuz:{raw_id}"
        k = kind.upper()
        img = c.get("image") or {}
        cover = str(img.get("large") or img.get("small") or img.get("thumbnail") or "").replace("_230.", "_600.")
        if k == "ARTIST":
            title = str(c.get("name") or "")
            sub = "Qobuz 艺人"
            author = title
            year = ""
        elif k == "PLAYLIST":
            title = str(c.get("name") or "")
            imgs = c.get("images300") or []
            if imgs and not cover:
                cover = str(imgs[0])
            author = str((c.get("owner") or {}).get("name") or "")
            year = ""
            sub = author
        else:
            title = str(c.get("title") or "")
            ver = str(c.get("version") or "").strip()
            if ver and ver.lower() != "null" and ver not in title:
                title = f"{title} ({ver})"
            author = str((c.get("artist") or {}).get("name") or "")
            date = str(c.get("release_date_original") or "")
            year = date[:4] if len(date) >= 4 else ""
            sub = f"{author} · {year}".strip(" ·")
        return {
            "id": cid,
            "uuid": cid if k == "PLAYLIST" else "",
            "kind": "qobuz",
            "source": "qobuz",
            "sourceName": "Qobuz",
            "title": title,
            "name": title,
            "artist": author,
            "year": year,
            "subtitle": sub,
            "cover": cover,
            "volumes": max(1, int(c.get("media_count") or 1)),
        }

    def qobuz_search_tracks(self, query: str, offset: int = 0) -> list[dict]:
        res = self._qobuz_call("catalog/search", {"query": query, "type": "tracks", "limit": 50, "offset": offset})
        items = (res.get("tracks") or {}).get("items") or []
        return [t for t in (self._format_qobuz_track(x) for x in items) if t]

    def qobuz_collections(self, kind: str, query: str = "", offset: int = 0) -> list[dict]:
        k = (kind or "ALBUM").upper()
        tmap = {"ALBUM": "albums", "ARTIST": "artists", "PLAYLIST": "playlists"}
        qtype = tmap.get(k, "albums")
        if query.strip():
            res = self._qobuz_call("catalog/search", {"query": query, "type": qtype, "limit": 40, "offset": offset})
        else:
            res = self._qobuz_call("album/getFeatured", {"type": "new-releases-full", "limit": 40})
            qtype = "albums"
        items = (res.get(qtype) or {}).get("items") or []
        return [c for c in (self._format_qobuz_collection(x, k) for x in items) if c]

    def qobuz_collection_tracks(self, kind: str, cid: str, offset: int = 0) -> list[dict]:
        raw_id = cid[6:] if cid.startswith("qobuz:") else cid
        k = (kind or "ALBUM").upper()
        if k == "ALBUM":
            alb = self._qobuz_call("album/get", {"album_id": raw_id, "limit": 500})
            items = (alb.get("tracks") or {}).get("items") or []
            return [t for t in (self._format_qobuz_track(x, album_ctx=alb) for x in items) if t]
        if k == "ARTIST":
            art = self._qobuz_call("artist/get", {"artist_id": raw_id, "extra": "tracks", "limit": 50})
            items = (art.get("tracks") or {}).get("items") or []
            return [t for t in (self._format_qobuz_track(x) for x in items) if t]
        pl = self._qobuz_call("playlist/get", {"playlist_id": raw_id, "extra": "tracks", "limit": 100, "offset": offset})
        items = (pl.get("tracks") or {}).get("items") or []
        return [t for t in (self._format_qobuz_track(x) for x in items) if t]

    def qobuz_artist_albums(self, cid: str) -> list[dict]:
        raw_id = cid[6:] if cid.startswith("qobuz:") else cid
        art = self._qobuz_call("artist/get", {"artist_id": raw_id, "extra": "albums", "limit": 80})
        items = (art.get("albums") or {}).get("items") or []
        return [c for c in (self._format_qobuz_collection(x, "ALBUM") for x in items) if c]

    def qobuz_track_info(self, track_id: int) -> dict:
        _, native_id = classify_online_track_id(track_id)
        raw = self._qobuz_call("track/get", {"track_id": str(native_id)})
        tr = self._format_qobuz_track(raw)
        if not tr:
            raise RuntimeError("找不到该 Qobuz 曲目")
        return tr

    def qobuz_resolve_stream(self, track_id: int, format_id: int = 27) -> dict:
        _, native_id = classify_online_track_id(track_id)
        last_err = None
        for round_idx in range(2):
            _, secrets_list = self._ensure_qobuz_app_credentials(force=(round_idx > 0))
            for sec in secrets_list:
                ts = str(int(time.time()))
                sig_raw = f"trackgetFileUrlformat_id{format_id}intentstreamtrack_id{native_id}{ts}{sec}"
                sig = hashlib.md5(sig_raw.encode("utf-8")).hexdigest()
                try:
                    res = self._qobuz_call(
                        "track/getFileUrl",
                        {"request_ts": ts, "request_sig": sig, "track_id": str(native_id), "format_id": str(format_id), "intent": "stream"},
                        auth_required=True,
                        count_usage=True,
                    )
                except Exception as err:
                    last_err = err
                    if "signature" in str(err).lower() or "400" in str(err):
                        continue
                    raise
                sess = self._load_qobuz_session()
                if sess.get("secret") != sec:
                    sess["secret"] = sec
                    self._save_qobuz_session(sess)
                url = str(res.get("url") or "")
                if not url or res.get("sample"):
                    raise RuntimeError("Qobuz 仅返回试听片段或无版权，请检查订阅状态")
                mime = str(res.get("mime_type") or "audio/flac").lower()
                ext = "flac" if "flac" in mime else "mp3"
                bd = int(res.get("bit_depth") or (16 if ext == "flac" else 0))
                sr = int(round(float(res.get("sampling_rate") or 44.1) * 1000))
                res_label = f"Qobuz {ext.upper()} · {bd} bit / {sr / 1000:g} kHz" if bd else f"Qobuz {ext.upper()}"
                return {
                    "kind": "direct",
                    "url": url,
                    "mime": mime,
                    "ext": ext,
                    "bitDepth": bd,
                    "sampleRate": sr,
                    "resolution": res_label,
                    "overseas": True,
                }
        raise RuntimeError(f"Qobuz 签名密钥失效: {last_err}")

    # ─── 3. NetEase Cloud Music Integration (Direct Domestic) ─────────────

    def _load_netease_session(self) -> dict:
        try:
            return json.loads(self.store.get_kv("netease_session", "{}") or "{}")
        except Exception:
            return {}

    def _save_netease_session(self, data: dict):
        self.store.set_kv("netease_session", json.dumps(data, ensure_ascii=False))

    def netease_logout(self) -> dict:
        self._save_netease_session({})
        self._netease_qr_grant = None
        return self.status_summary()

    def _netease_get(self, endpoint: str, params: dict | None = None, extra_headers: dict | None = None) -> dict:
        sess = self._load_netease_session()
        headers = {"Accept": "application/json"}
        if sess.get("session"):
            headers["X-Netease-Session"] = sess["session"]
        if extra_headers:
            headers.update(extra_headers)
        url = f"{self.netease_gateway}/{endpoint.lstrip('/')}"
        resp = self.direct_session.get(url, params=params or {}, headers=headers, timeout=(8, 15))
        if resp.status_code >= 400:
            msg = ""
            try:
                msg = resp.json().get("error") or ""
            except Exception:
                pass
            raise RuntimeError(f"网易云请求失败 (HTTP {resp.status_code}){': ' + msg if msg else ''}")
        return resp.json()

    def netease_qr_start(self) -> dict:
        res = self._netease_get("login/qr/start")
        qr_raw = str(res.get("qr") or "")
        proof = str(res.get("proof") or "")
        if not qr_raw or not proof:
            raise RuntimeError("获取网易云登录二维码失败")
        unikey = proof.split(".", 1)[0]
        if qr_raw.startswith("data:image/"):
            qr_img = qr_raw
            qr_url = f"https://music.163.com/login?codekey={unikey}"
        else:
            qr_img = ""
            qr_url = qr_raw
        self._netease_qr_grant = {"proof": proof, "qr": qr_url, "created_at": time.time()}
        return {"qrUrl": qr_url, "qrImg": qr_img}

    def netease_qr_poll(self) -> dict:
        grant = self._netease_qr_grant
        if not grant or time.time() - grant["created_at"] > 300:
            self._netease_qr_grant = None
            raise RuntimeError("二维码已过期，请重新获取")
        res = self._netease_get("login/qr/poll", extra_headers={"X-Netease-QR-Proof": grant["proof"]})
        code = int(res.get("code") or 0)
        session_val = str(res.get("session") or "")
        if code == 803 and session_val:
            self._netease_qr_grant = None
            return self.netease_login_cookie(session_val)
        if code == 800:
            self._netease_qr_grant = None
            raise RuntimeError("二维码已失效，请重新获取")
        return {"pending": True, "code": code}

    def netease_login_cookie(self, raw_cookie: str) -> dict:
        raw = raw_cookie.strip()
        m = re.search(r"MUSIC_U=([A-Za-z0-9._~%+-]+)", raw)
        music_u = m.group(1) if m else raw
        if not re.fullmatch(r"[A-Za-z0-9._~%+-]{16,4096}", music_u):
            raise ValueError("请输入有效的网易云 MUSIC_U 值或完整 Cookie")
        sess = {"session": music_u, "uid": "", "nickname": "网易云已登录"}
        self._save_netease_session(sess)
        try:
            acc = self._netease_get("user/account")
            uid = str((acc.get("account") or {}).get("id") or "")
            nick = str((acc.get("profile") or {}).get("nickname") or "").strip()
            sess["uid"] = uid
            sess["nickname"] = nick or (f"UID {uid}" if uid else "网易云会员")
            self._save_netease_session(sess)
        except Exception:
            pass
        return {"pending": False, "status": self.status_summary()}

    @staticmethod
    def _format_netease_track(s: dict) -> dict | None:
        raw_id = int(s.get("id") or 0)
        if raw_id <= 0:
            return None
        nid = NETEASE_ID_BASE + raw_id
        artists = s.get("ar") or s.get("artists") or []
        artist_name = " / ".join(str(a.get("name") or "") for a in artists if a and a.get("name"))
        alb = s.get("al") or s.get("album") or {}
        cover = str(alb.get("picUrl") or "")
        dur_ms = int(s.get("dt") or s.get("duration") or 0)
        has_hr = bool(s.get("hr"))
        has_sq = bool(s.get("sq")) or has_hr
        return {
            "id": nid,
            "kind": "netease",
            "source": "网易云",
            "isNetease": True,
            "isLocal": False,
            "title": str(s.get("name") or ""),
            "artist": artist_name,
            "album": str(alb.get("name") or ""),
            "cover": cover,
            "duration": round(dur_ms / 1000) if dur_ms > 1000 else dur_ms,
            "trackNumber": int(s.get("no") or 0),
            "discNumber": int(str(s.get("cd") or "1").split("/")[0] or 1) if str(s.get("cd") or "1").split("/")[0].isdigit() else 1,
            "lossless": has_sq,
            "qualityLabel": "Hi-Res" if has_hr else ("SQ" if has_sq else ""),
            "streamUrl": f"/api/stream/{nid}",
        }

    @staticmethod
    def _format_netease_collection(c: dict, kind: str) -> dict | None:
        raw_id = str(c.get("id") or "")
        if not raw_id:
            return None
        k = kind.upper()
        title = str(c.get("name") or "")
        cover = str(c.get("picUrl") or c.get("coverImgUrl") or c.get("img1v1Url") or "")
        artist_obj = c.get("artist") or c.get("creator") or {}
        author = str(artist_obj.get("name") or artist_obj.get("nickname") or "")
        return {
            "id": raw_id,
            "uuid": raw_id if k == "PLAYLIST" else "",
            "kind": "netease",
            "source": "netease",
            "sourceName": "网易云",
            "title": title,
            "name": title,
            "artist": author,
            "subtitle": author or "网易云精选",
            "cover": cover,
        }

    def netease_recommended(self) -> dict:
        sess = self._load_netease_session()
        cols = []
        if sess.get("uid"):
            try:
                up = self._netease_get("user/playlist", {"uid": sess["uid"], "limit": 30, "offset": 0})
                for p in (up.get("playlist") or []):
                    fc = self._format_netease_collection(p, "PLAYLIST")
                    if fc:
                        cols.append(fc)
            except Exception:
                pass
        res = self._netease_get("personalized", {"limit": 24})
        for p in (res.get("result") or []):
            fc = self._format_netease_collection(p, "PLAYLIST")
            if fc:
                cols.append(fc)
        return {"collections": cols}

    def netease_search_tracks(self, query: str, offset: int = 0) -> list[dict]:
        res = self._netease_get("cloudsearch", {"keywords": query, "type": "1", "limit": 50, "offset": offset})
        songs = (res.get("result") or {}).get("songs") or []
        return [t for t in (self._format_netease_track(s) for s in songs) if t]

    def netease_collections(self, kind: str, query: str, offset: int = 0) -> list[dict]:
        k = (kind or "ALBUM").upper()
        tmap = {"ALBUM": ("10", "albums"), "ARTIST": ("100", "artists"), "PLAYLIST": ("1000", "playlists")}
        stype, key = tmap.get(k, ("10", "albums"))
        res = self._netease_get("cloudsearch", {"keywords": query, "type": stype, "limit": 40, "offset": offset})
        items = (res.get("result") or {}).get(key) or []
        return [c for c in (self._format_netease_collection(x, k) for x in items) if c]

    def netease_collection_tracks(self, kind: str, cid: str, offset: int = 0) -> list[dict]:
        clean_id = re.sub(r"^netease:", "", str(cid))
        k = (kind or "ALBUM").upper()
        if k == "ALBUM":
            res = self._netease_get("album", {"id": clean_id})
            alb = res.get("album") or {}
            songs = res.get("songs") or []
            out = []
            for s in songs:
                if alb and not s.get("al"):
                    s = {**s, "al": alb}
                ft = self._format_netease_track(s)
                if ft:
                    out.append(ft)
            return out
        if k == "ARTIST":
            res = self._netease_get("artists", {"id": clean_id})
            songs = res.get("hotSongs") or []
            return [t for t in (self._format_netease_track(s) for s in songs) if t]
        res = self._netease_get("playlist/track/all", {"id": clean_id, "limit": 50, "offset": offset})
        songs = res.get("songs") or []
        return [t for t in (self._format_netease_track(s) for s in songs) if t]

    def netease_artist_albums(self, cid: str) -> list[dict]:
        clean_id = re.sub(r"^netease:", "", str(cid))
        res = self._netease_get("artist/album", {"id": clean_id, "limit": 50, "offset": 0})
        items = res.get("hotAlbums") or []
        return [c for c in (self._format_netease_collection(x, "ALBUM") for x in items) if c]

    def netease_lyrics(self, track_id: int) -> dict:
        _, native_id = classify_online_track_id(track_id)
        try:
            res = self._netease_get("lyric", {"id": str(native_id)})
            lrc = str((res.get("lrc") or {}).get("lyric") or "").strip()
            tlyric = str((res.get("tlyric") or {}).get("lyric") or "").strip()
            merged = f"{lrc}\n{tlyric}".strip() if (lrc and tlyric) else (lrc or tlyric)
            return {"lyrics": merged, "subtitles": merged}
        except Exception:
            return {"lyrics": "", "subtitles": ""}

    def netease_resolve_stream(self, track_id: int, level: str = "hires") -> dict:
        _, native_id = classify_online_track_id(track_id)
        res = self._netease_get("song/url/v1", {"id": str(native_id), "level": level})
        data = (res.get("data") or [{}])[0]
        url = str(data.get("url") or "")
        if not url or data.get("freeTrialInfo"):
            if data.get("freeTrialInfo"):
                raise RuntimeError("网易云仅返回试听片段，请登录黑胶 VIP 账号")
            raise RuntimeError("网易云暂无该曲目音源版权")
        ext = str(data.get("type") or "flac").lower()
        br = int(data.get("br") or 0)
        sr = int(data.get("sr") or 44100)
        mime = "audio/flac" if ext == "flac" else ("audio/mpeg" if ext == "mp3" else f"audio/{ext}")
        lvl_actual = str(data.get("level") or level)
        res_label = f"网易云 {lvl_actual.upper()} · {ext.upper()} {round(br / 1000)}kbps"
        return {
            "kind": "direct",
            "url": url,
            "mime": mime,
            "ext": ext,
            "bitDepth": 24 if lvl_actual in ("hires", "jymaster") else (16 if ext == "flac" else 0),
            "sampleRate": sr,
            "bitrate": br,
            "resolution": res_label,
            "overseas": False,
        }
