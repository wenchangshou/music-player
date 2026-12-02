#!/usr/bin/env python3
"""Unified multi-source music storage engine (WebDAV, Samba/SMB, Local/FUSE).

Provides:
- WebDavDriver (HTTP PROPFIND Depth:1, Range reads, zero-copy HTTP 206 streaming)
- SmbDriver (SMB2/SMB3 via smbprotocol/smbclient, byte-offset Range streaming)
- LocalDriver (Local/FUSE filesystem with HTTP 206 streaming)
- NetworkLibraryStore:
  * Standard ('standard') vs Classical ('classical') dual-source isolation
  * Anti-rate-limit two-stage indexing for cloud drives (e.g. CloudDrive2 Baidu Netdisk)
  * Seed tag cache import (instant full Vorbis/ID3/STREAMINFO tags when matching filename+size)
  * On-demand Range header tag enrichment & Pillow cover thumbnail caching
  * Playlists, favorites, recent plays, .lrc lyrics & liner notes support
"""
from __future__ import annotations

import concurrent.futures
import hashlib
import io
import json
import os
import posixpath
import re
import sqlite3
import struct
import threading
import time
import uuid
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import quote, unquote, urlsplit, urlunsplit

import requests
from requests.adapters import HTTPAdapter

import audio_probe
from library_mirror import LibraryMirror, MAX_MIRROR_ARTWORK

DEVICE_ID = "web_local"

COVER_NAMES_PRIORITY = (
    "cover.jpg", "cover.jpeg", "folder.jpg", "folder.jpeg",
    "front.jpg", "front.jpeg", "album.jpg", "album.jpeg",
    "cover.png", "folder.png", "front.png",
)

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".webp"}


@dataclass
class DirEntry:
    name: str
    rel_path: str
    is_dir: bool
    size: int = 0
    etag: str = ""
    mtime: str = ""


def stable_track_id(identity: str) -> int:
    digest = hashlib.sha256(identity.encode("utf-8")).digest()
    bits = struct.unpack(">Q", digest[:8])[0]
    # Negative 52-bit integer (100% exact in IEEE-754 JS Number & matches Android LocalLibrary)
    return -1 - (bits & ((1 << 52) - 1))


def parse_http_range(range_header: str | None, total_size: int) -> tuple[int, int] | None:
    """Parse 'bytes=start-end' into inclusive (start, end). Returns None if no valid Range."""
    if not range_header or not range_header.startswith("bytes=") or total_size <= 0:
        return None
    spec = range_header[6:].split(",", 1)[0].strip()
    if "-" not in spec:
        return None
    left, right = spec.split("-", 1)
    left, right = left.strip(), right.strip()
    try:
        if left == "":
            suffix = int(right)
            if suffix <= 0:
                return None
            start = max(0, total_size - suffix)
            end = total_size - 1
        else:
            start = int(left)
            end = int(right) if right else total_size - 1
    except ValueError:
        return None
    if start < 0 or start >= total_size:
        return (total_size, -1)  # Unsatisfiable
    end = min(end, total_size - 1)
    if end < start:
        return None
    return (start, end)


def normalize_rel_path(path: str) -> str:
    if not path:
        return ""
    cleaned = path.replace("\\", "/").strip("/")
    if not cleaned or cleaned == ".":
        return ""
    parts = [p for p in cleaned.split("/") if p and p != "."]
    if any(p == ".." for p in parts):
        raise ValueError("非法相对路径")
    return "/".join(parts)


class _ProgressFileReader:
    """File-like wrapper with known __len__ so requests streams with Content-Length, reports upload progress, and optionally rate-limits."""

    def __init__(self, fh, total_size: int, on_progress=None, max_bps: int = 0):
        self._fh = fh
        self._total = int(total_size)
        self._sent = 0
        self._on_progress = on_progress
        self._max_bps = max(0, int(max_bps or 0))
        self._start_ts = time.monotonic()

    def __len__(self) -> int:
        return self._total

    def read(self, size: int = -1) -> bytes:
        chunk_sz = 131072 if size is None or size < 0 else min(int(size), 262144)
        if self._max_bps > 0:
            chunk_sz = min(chunk_sz, max(16384, self._max_bps // 4))
        data = self._fh.read(chunk_sz)
        if data:
            self._sent += len(data)
            if self._max_bps > 0:
                expected = self._sent / float(self._max_bps)
                elapsed = time.monotonic() - self._start_ts
                if expected > elapsed + 0.005:
                    time.sleep(min(1.0, expected - elapsed))
            if self._on_progress:
                try:
                    self._on_progress(self._sent, self._total)
                except Exception:
                    pass
        return data


class WebDavDriver:
    PROPFIND_BODY = (
        b'<?xml version="1.0" encoding="utf-8"?>'
        b'<D:propfind xmlns:D="DAV:"><D:prop>'
        b"<D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:getetag/><D:displayname/>"
        b"</D:prop></D:propfind>"
    )

    def __init__(self, config: dict):
        raw_url = str(config.get("url") or "").strip()
        if not raw_url:
            raise ValueError("WebDAV 地址不能为空")
        if not raw_url.startswith(("http://", "https://")):
            raw_url = "http://" + raw_url
        sp = urlsplit(raw_url)
        self.scheme = sp.scheme
        self.netloc = sp.netloc
        base_path = unquote(sp.path or "/").rstrip("/")
        subpath = normalize_rel_path(str(config.get("subpath") or ""))
        self.root_path = (f"{base_path}/{subpath}" if subpath else base_path) or "/"
        if not self.root_path.startswith("/"):
            self.root_path = "/" + self.root_path
        self.username = str(config.get("username") or "").strip()
        self.password = str(config.get("password") or "")

        self.session = requests.Session()
        self.session.trust_env = False
        adapter = HTTPAdapter(pool_connections=16, pool_maxsize=24, max_retries=1)
        self.session.mount("http://", adapter)
        self.session.mount("https://", adapter)
        self._alist_session = requests.Session()
        self._alist_session.trust_env = False
        self._alist_session.mount("http://", HTTPAdapter(pool_connections=8, pool_maxsize=16, max_retries=1))
        self._alist_session.mount("https://", HTTPAdapter(pool_connections=8, pool_maxsize=16, max_retries=1))
        combined_hint = f"{raw_url}/{subpath}".lower()
        if any(k in combined_hint for k in ("baidu", "百度", ":5244", ":19798")):
            # Required so 302 redirects to *.baidupcs.com from OpenList/AList stream at full CDN speed
            self.session.headers["User-Agent"] = "pan.baidu.com"
        else:
            self.session.headers["User-Agent"] = "ListeningRoomWeb/1.0"
        if self.username:
            self.session.auth = (self.username, self.password)
        self._use_alist_api = False
        self._alist_token = ""
        self._alist_token_exp = 0.0
        self._alist_lock = threading.Lock()
        self._is_baidu_path = any(k in combined_hint for k in ("/baidu", "百度"))
        self.direct_302 = bool(config.get("direct302", True))
        self._redirect_cache: dict[tuple[str, str], tuple[float, str]] = {}

    def _full_path(self, rel_path: str = "", is_dir: bool = False) -> str:
        rel = normalize_rel_path(rel_path)
        full = f"{self.root_path.rstrip('/')}/{rel}" if rel else self.root_path
        if not full.startswith("/"):
            full = "/" + full
        if is_dir and not full.endswith("/"):
            full += "/"
        return full

    def _build_url(self, rel_path: str = "", is_dir: bool = False) -> str:
        full_unquoted = self._full_path(rel_path, is_dir=is_dir)
        encoded_path = quote(full_unquoted, safe="/")
        return urlunsplit((self.scheme, self.netloc, encoded_path, "", ""))

    def test_connection(self) -> None:
        url = self._build_url("", is_dir=True)
        resp = self.session.request(
            "PROPFIND",
            url,
            data=self.PROPFIND_BODY,
            headers={"Depth": "0", "Content-Type": "application/xml; charset=utf-8"},
            timeout=(8, 15),
        )
        try:
            if resp.status_code in (200, 207):
                return
            if resp.status_code == 401:
                raise RuntimeError("WebDAV 认证失败，请检查用户名和密码")
            if resp.status_code == 404:
                raise RuntimeError(f"WebDAV 路径不存在: {self.root_path}")
            raise RuntimeError(f"WebDAV 连接失败 (HTTP {resp.status_code})")
        finally:
            resp.close()

    def list_dir(self, rel_path: str = "") -> list[DirEntry]:
        req_unquoted = self._full_path(rel_path, is_dir=True)
        url = self._build_url(rel_path, is_dir=True)
        resp = self.session.request(
            "PROPFIND",
            url,
            data=self.PROPFIND_BODY,
            headers={"Depth": "1", "Content-Type": "application/xml; charset=utf-8"},
            timeout=(10, 30),
        )
        try:
            if resp.status_code == 401:
                raise RuntimeError("WebDAV 认证失败")
            if resp.status_code == 404:
                raise FileNotFoundError(f"目录不存在: {rel_path or '/'}")
            if resp.status_code not in (200, 207):
                raise RuntimeError(f"WebDAV 读取目录失败 (HTTP {resp.status_code})")
            xml_bytes = resp.content
        finally:
            resp.close()

        return self._parse_multistatus(xml_bytes, req_unquoted)

    def _parse_multistatus(self, xml_bytes: bytes, req_unquoted: str) -> list[DirEntry]:
        root = ET.fromstring(xml_bytes)
        req_clean = req_unquoted.rstrip("/") or "/"
        root_clean = self.root_path.rstrip("/")
        entries: list[DirEntry] = []

        def local_tag(tag: str) -> str:
            return tag.rsplit("}", 1)[-1].lower() if "}" in tag else tag.lower()

        for response in root.iter():
            if local_tag(response.tag) != "response":
                continue
            href_text = ""
            is_dir = False
            size = 0
            etag = ""
            mtime = ""
            ok_prop = False

            for child in response:
                ctag = local_tag(child.tag)
                if ctag == "href" and child.text:
                    href_text = child.text.strip()
                elif ctag == "propstat":
                    status_ok = True
                    for sub in child:
                        if local_tag(sub.tag) == "status" and sub.text:
                            status_ok = " 200 " in sub.text or sub.text.endswith(" 200")
                    if not status_ok:
                        continue
                    ok_prop = True
                    for sub in child:
                        if local_tag(sub.tag) != "prop":
                            continue
                        for p in sub:
                            ptag = local_tag(p.tag)
                            if ptag == "resourcetype":
                                for rt in p:
                                    if local_tag(rt.tag) == "collection":
                                        is_dir = True
                            elif ptag == "getcontentlength" and p.text:
                                try:
                                    size = max(0, int(p.text.strip()))
                                except ValueError:
                                    pass
                            elif ptag == "getetag" and p.text:
                                etag = p.text.strip().strip('"')
                            elif ptag == "getlastmodified" and p.text:
                                mtime = p.text.strip()

            if not href_text or not ok_prop:
                continue
            href_path = unquote(urlsplit(href_text).path or "")
            if href_path.endswith("/"):
                is_dir = True
            href_clean = href_path.rstrip("/") or "/"
            if href_clean == req_clean:
                continue
            name = posixpath.basename(href_clean)
            if not name or name.startswith("."):
                continue
            if root_clean and href_clean.startswith(root_clean + "/"):
                child_rel = href_clean[len(root_clean) + 1:]
            else:
                parent_rel = normalize_rel_path(req_clean[len(root_clean):] if href_clean.startswith(root_clean) else "")
                child_rel = f"{parent_rel}/{name}".strip("/")
            entries.append(DirEntry(
                name=name,
                rel_path=child_rel,
                is_dir=is_dir,
                size=size,
                etag=etag,
                mtime=mtime,
            ))

        entries.sort(key=lambda e: (not e.is_dir, e.name.lower()))
        return entries

    def read_range(self, rel_path: str, start: int = 0, length: int = 65536) -> bytes:
        url = self._build_url(rel_path, is_dir=False)
        end = start + max(1, length) - 1
        resp = self.session.get(
            url,
            headers={"Range": f"bytes={start}-{end}"},
            stream=True,
            timeout=(10, 25),
        )
        try:
            if resp.status_code not in (200, 206):
                raise IOError(f"WebDAV 读取失败 (HTTP {resp.status_code})")
            buf = bytearray()
            for chunk in resp.iter_content(chunk_size=16384):
                if not chunk:
                    break
                buf.extend(chunk)
                if len(buf) >= length:
                    break
            return bytes(buf[:length])
        finally:
            resp.close()

    def read_bytes(self, rel_path: str, max_bytes: int = 8 * 1024 * 1024) -> bytes:
        url = self._build_url(rel_path, is_dir=False)
        resp = self.session.get(url, stream=True, timeout=(10, 30))
        try:
            if resp.status_code == 404:
                raise FileNotFoundError(rel_path)
            if resp.status_code not in (200, 206):
                raise IOError(f"WebDAV 读取失败 (HTTP {resp.status_code})")
            buf = bytearray()
            for chunk in resp.iter_content(chunk_size=32768):
                if not chunk:
                    break
                buf.extend(chunk)
                if len(buf) > max_bytes:
                    raise IOError("文件超出大小限制")
            return bytes(buf)
        finally:
            resp.close()

    def _can_use_alist_fallback(self) -> bool:
        return bool(self.username and (self.root_path == "/dav" or self.root_path.startswith("/dav/")))

    def _alist_fs_path(self, rel_path: str = "") -> str:
        sub_root = self.root_path[4:] if self.root_path.startswith("/dav") else self.root_path
        sub_root = sub_root.rstrip("/")
        rel = normalize_rel_path(rel_path)
        joined = f"{sub_root}/{rel}".strip("/")
        return "/" + joined if joined else "/"

    def _get_alist_token(self, force: bool = False) -> str:
        with self._alist_lock:
            now = time.time()
            if not force and self._alist_token and now < self._alist_token_exp:
                return self._alist_token
            login_url = urlunsplit((self.scheme, self.netloc, "/api/auth/login", "", ""))
            resp = self._alist_session.post(
                login_url,
                json={"username": self.username, "password": self.password},
                timeout=(10, 20),
            )
            data = resp.json() if resp.content else {}
            tok = str((data.get("data") or {}).get("token") or "")
            if resp.status_code != 200 or data.get("code") != 200 or not tok:
                raise IOError(f"OpenList/AList 登录失败: {data.get('message') or resp.status_code}")
            self._alist_token = tok
            self._alist_token_exp = now + 3600 * 12
            return tok

    def _alist_refresh_ancestors(self, fs_dir: str, token: str) -> None:
        list_url = urlunsplit((self.scheme, self.netloc, "/api/fs/list", "", ""))
        cur = ""
        for part in [p for p in fs_dir.split("/") if p]:
            cur = f"{cur}/{part}"
            try:
                self._alist_session.post(
                    list_url,
                    json={"path": cur, "page": 1, "per_page": 1, "refresh": True},
                    headers={"Authorization": token},
                    timeout=(10, 20),
                )
            except Exception:
                pass

    def _alist_put(self, rel_path: str, payload: bytes | Path, content_type: str, on_progress=None, max_bps: int = 0) -> None:
        fs_path = self._alist_fs_path(rel_path)
        put_url = urlunsplit((self.scheme, self.netloc, "/api/fs/put", "", ""))
        size = payload.stat().st_size if isinstance(payload, Path) else len(payload)

        for attempt in range(2):
            tok = self._get_alist_token(force=(attempt > 0))
            headers = {
                "Authorization": tok,
                "File-Path": quote(fs_path, safe="/"),
                "Content-Type": content_type,
                "Content-Length": str(size),
            }
            if isinstance(payload, Path):
                with open(payload, "rb") as fh:
                    body = _ProgressFileReader(fh, size, on_progress, max_bps=max_bps) if (on_progress or max_bps) else fh
                    resp = self._alist_session.put(put_url, data=body, headers=headers, timeout=(15, 600))
            else:
                resp = self._alist_session.put(put_url, data=payload, headers=headers, timeout=(15, 60))
            try:
                j = resp.json() if resp.content else {}
                code = int(j.get("code") or resp.status_code)
                msg = str(j.get("message") or "")
                if resp.status_code == 200 and code == 200:
                    return
                if attempt == 0 and ("already exists" in msg or "已存在" in msg or "20004" in msg):
                    self._alist_refresh_ancestors(posixpath.dirname(fs_path), tok)
                    continue
                if attempt == 0 and code == 401:
                    continue
                raise IOError(f"WebDAV/OpenList 上传失败 ({code}): {msg or resp.status_code}")
            finally:
                resp.close()

    def write_text(self, rel_path: str, text: str) -> None:
        raw_bytes = text.encode("utf-8")
        if self._use_alist_api and self._can_use_alist_fallback():
            self._alist_put(rel_path, raw_bytes, "text/plain; charset=utf-8")
            return
        parent = posixpath.dirname(normalize_rel_path(rel_path))
        if parent:
            self.ensure_dir(parent)
        url = self._build_url(rel_path, is_dir=False)
        resp = self.session.put(
            url,
            data=raw_bytes,
            headers={"Content-Type": "text/plain; charset=utf-8"},
            timeout=(10, 25),
        )
        try:
            if resp.status_code in (200, 201, 204):
                return
            if resp.status_code == 403 and self._can_use_alist_fallback():
                self._use_alist_api = True
                self._alist_put(rel_path, raw_bytes, "text/plain; charset=utf-8")
                return
            raise IOError(f"WebDAV 写入失败 (HTTP {resp.status_code})")
        finally:
            resp.close()

    def ensure_dir(self, rel_dir: str) -> None:
        if self._use_alist_api:
            return
        clean = normalize_rel_path(rel_dir)
        if not clean:
            return
        known = getattr(self, "_known_dirs", None)
        if known is None:
            known = set()
            self._known_dirs = known
        if clean in known:
            return
        cur = ""
        for part in clean.split("/"):
            cur = f"{cur}/{part}".strip("/")
            if cur in known:
                continue
            url = self._build_url(cur, is_dir=True)
            resp = self.session.request("MKCOL", url, timeout=(10, 25))
            try:
                # 201 Created, 405 Method Not Allowed (already exists), 200/204 OK
                if resp.status_code in (200, 201, 204, 301, 405):
                    known.add(cur)
                elif resp.status_code == 403 and self._can_use_alist_fallback():
                    self._use_alist_api = True
                    return
                elif resp.status_code == 409:
                    raise IOError(f"WebDAV 创建父目录失败: {cur}")
            finally:
                resp.close()

    def upload_file(self, rel_path: str, local_path: Path, content_type: str = "application/octet-stream", on_progress=None, max_bps: int = 0) -> None:
        clean = normalize_rel_path(rel_path)
        if self._use_alist_api and self._can_use_alist_fallback():
            self._alist_put(clean, local_path, content_type, on_progress=on_progress, max_bps=max_bps)
            return
        parent = posixpath.dirname(clean)
        if parent:
            self.ensure_dir(parent)
        if self._use_alist_api and self._can_use_alist_fallback():
            self._alist_put(clean, local_path, content_type, on_progress=on_progress, max_bps=max_bps)
            return
        url = self._build_url(clean, is_dir=False)
        size = local_path.stat().st_size
        with open(local_path, "rb") as fh:
            body = _ProgressFileReader(fh, size, on_progress, max_bps=max_bps) if (on_progress or max_bps) else fh
            resp = self.session.put(
                url,
                data=body,
                headers={"Content-Type": content_type, "Content-Length": str(size)},
                timeout=(15, 600),
            )
            try:
                if resp.status_code in (200, 201, 204):
                    return
                if resp.status_code == 403 and self._can_use_alist_fallback():
                    self._use_alist_api = True
                    self._alist_put(clean, local_path, content_type, on_progress=on_progress, max_bps=max_bps)
                    return
                raise IOError(f"WebDAV 上传文件失败 (HTTP {resp.status_code})")
            finally:
                resp.close()

    def file_size(self, rel_path: str) -> int:
        clean = normalize_rel_path(rel_path)
        try:
            url = self._build_url(clean, is_dir=False)
            resp = self.session.head(url, timeout=(10, 20), allow_redirects=True)
            try:
                if resp.status_code in (200, 206):
                    cl = resp.headers.get("Content-Length")
                    if cl and cl.isdigit():
                        return int(cl)
            finally:
                resp.close()
        except Exception:
            pass
        try:
            parent = posixpath.dirname(clean)
            base = posixpath.basename(clean)
            for e in self.list_dir(parent):
                if not e.is_dir and e.name == base:
                    return int(e.size or 0)
        except Exception:
            pass
        return -1

    def delete_file(self, rel_path: str) -> bool:
        clean = normalize_rel_path(rel_path)
        try:
            url = self._build_url(clean, is_dir=False)
            resp = self.session.delete(url, timeout=(10, 30))
            try:
                if resp.status_code in (200, 202, 204, 404):
                    return True
            finally:
                resp.close()
        except Exception:
            pass
        return False

    @staticmethod
    def _is_browser_direct_cdn_url(target_url: str, require_https: bool = False) -> bool:
        if not target_url:
            return False
        sp = urlsplit(target_url)
        if sp.scheme not in ("https", "http"):
            return False
        if require_https and sp.scheme != "https":
            return False
        host = (sp.hostname or "").lower()
        if not host or host in ("127.0.0.1", "localhost", "::1"):
            return False
        # Baidu PCS CDN enforces User-Agent: pan.baidu.com and returns 403 to standard browsers
        if host.endswith("baidupcs.com") or host.endswith("baidu.com"):
            return False
        return True

    def resolve_direct_redirect(self, rel_path: str, client_ua: str = "", require_https: bool = False) -> str | None:
        """Resolve an OpenList / WebDAV 302 direct cloud-CDN URL so browsers stream straight from the cloud drive."""
        if not self.direct_302 or self._is_baidu_path:
            return None
        eff_ua = (client_ua or "").strip() or "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/131.0 Safari/537.36"
        cache_key = (normalize_rel_path(rel_path), f"{eff_ua[:64]}:{int(require_https)}")
        now = time.time()
        cached = self._redirect_cache.get(cache_key)
        if cached and cached[0] > now:
            return cached[1] or None

        loc = ""
        blocked_host = False
        url = self._build_url(rel_path, is_dir=False)
        try:
            resp = self.session.get(
                url,
                headers={"User-Agent": eff_ua, "Range": "bytes=0-1"},
                allow_redirects=False,
                stream=True,
                timeout=(5, 8),
            )
            try:
                if resp.status_code in (301, 302, 303, 307, 308):
                    cand = (resp.headers.get("Location") or "").strip()
                    if cand.startswith("/"):
                        cand = urlunsplit((self.scheme, self.netloc, cand, "", ""))
                    if self._is_browser_direct_cdn_url(cand, require_https=require_https):
                        loc = cand
                    elif cand:
                        blocked_host = True
            finally:
                resp.close()
        except Exception:
            pass

        # Fallback: query OpenList /api/fs/get raw_url if WebDAV endpoint didn't emit 302 directly
        if not loc and not blocked_host and self._can_use_alist_fallback():
            try:
                tok = self._get_alist_token(force=False)
                fs_url = urlunsplit((self.scheme, self.netloc, "/api/fs/get", "", ""))
                r = self._alist_session.post(
                    fs_url,
                    json={"path": self._alist_fs_path(rel_path)},
                    headers={"Authorization": tok, "User-Agent": eff_ua},
                    timeout=(5, 8),
                )
                try:
                    if r.status_code == 200:
                        raw_u = str(((r.json().get("data") or {}).get("raw_url")) or "").strip()
                        if self._is_browser_direct_cdn_url(raw_u, require_https=require_https):
                            loc = raw_u
                finally:
                    r.close()
            except Exception:
                pass

        if len(self._redirect_cache) > 512:
            self._redirect_cache.clear()
        if loc:
            self._redirect_cache[cache_key] = (now + 180.0, loc)
            return loc
        self._redirect_cache[cache_key] = (now + 300.0, "")
        return None

    def open_stream(self, rel_path: str, range_header: str | None = None, known_size: int = 0):
        url = self._build_url(rel_path, is_dir=False)
        req_headers = {}
        if range_header:
            req_headers["Range"] = range_header
        resp = self.session.get(url, headers=req_headers, stream=True, timeout=(10, 45))
        if resp.status_code == 416:
            resp.close()
            return 416, {"Content-Range": f"bytes */{known_size}"}, iter(())
        if resp.status_code not in (200, 206):
            code = resp.status_code
            resp.close()
            raise IOError(f"上游音频流打开失败 (HTTP {code})")

        out_headers = {"Accept-Ranges": "bytes"}
        for h in ("Content-Length", "Content-Range", "ETag", "Last-Modified"):
            val = resp.headers.get(h)
            if val:
                out_headers[h] = val

        def _iter():
            try:
                for chunk in resp.iter_content(chunk_size=262144):
                    if chunk:
                        yield chunk
            finally:
                resp.close()

        return resp.status_code, out_headers, _iter()


class SmbDriver:
    def __init__(self, config: dict):
        self.host = str(config.get("host") or "").strip()
        if self.host.lower().startswith("smb://"):
            self.host = self.host[6:].split("/", 1)[0]
        if ":" in self.host:
            h, p = self.host.rsplit(":", 1)
            self.host = h
            self.port = int(p)
        else:
            self.port = int(config.get("port") or 445)
        self.share = str(config.get("share") or "").strip().strip("/\\")
        if not self.host or not self.share:
            raise ValueError("SMB 主机地址和共享名称不能为空")
        self.subpath = normalize_rel_path(str(config.get("subpath") or ""))
        self.username = str(config.get("username") or "").strip()
        self.password = str(config.get("password") or "")
        self.domain = str(config.get("domain") or "").strip()
        self._registered = False
        self._lock = threading.Lock()

    def _ensure_session(self):
        import smbclient
        with self._lock:
            if not self._registered:
                user = f"{self.domain}\\{self.username}" if (self.domain and self.username and "\\" not in self.username) else self.username
                kwargs = {"port": self.port, "connection_timeout": 8}
                if user:
                    kwargs["username"] = user
                    kwargs["password"] = self.password
                smbclient.register_session(self.host, **kwargs)
                self._registered = True
        return smbclient

    def _unc(self, rel_path: str = "") -> str:
        rel = normalize_rel_path(rel_path)
        combined = "/".join(p for p in (self.subpath, rel) if p)
        win_tail = combined.replace("/", "\\")
        if win_tail:
            return f"\\\\{self.host}\\{self.share}\\{win_tail}"
        return f"\\\\{self.host}\\{self.share}"

    def test_connection(self) -> None:
        smbclient = self._ensure_session()
        unc = self._unc("")
        # Iterate at least one entry to validate share & credentials
        for _ in smbclient.scandir(unc):
            break

    def list_dir(self, rel_path: str = "") -> list[DirEntry]:
        smbclient = self._ensure_session()
        unc = self._unc(rel_path)
        parent = normalize_rel_path(rel_path)
        entries: list[DirEntry] = []
        for item in smbclient.scandir(unc):
            name = item.name
            if not name or name in (".", "..") or name.startswith("."):
                continue
            is_dir = item.is_dir(follow_symlinks=False)
            st = item.stat(follow_symlinks=False)
            size = 0 if is_dir else int(getattr(st, "st_size", 0) or 0)
            mtime = str(int(getattr(st, "st_mtime", 0) or 0))
            child_rel = f"{parent}/{name}".strip("/")
            entries.append(DirEntry(
                name=name,
                rel_path=child_rel,
                is_dir=is_dir,
                size=size,
                mtime=mtime,
            ))
        entries.sort(key=lambda e: (not e.is_dir, e.name.lower()))
        return entries

    def read_range(self, rel_path: str, start: int = 0, length: int = 65536) -> bytes:
        smbclient = self._ensure_session()
        with smbclient.open_file(self._unc(rel_path), mode="rb") as fh:
            if start > 0:
                fh.seek(start)
            return fh.read(length)

    def read_bytes(self, rel_path: str, max_bytes: int = 8 * 1024 * 1024) -> bytes:
        smbclient = self._ensure_session()
        with smbclient.open_file(self._unc(rel_path), mode="rb") as fh:
            data = fh.read(max_bytes + 1)
            if len(data) > max_bytes:
                raise IOError("文件超出大小限制")
            return data

    def write_text(self, rel_path: str, text: str) -> None:
        smbclient = self._ensure_session()
        with smbclient.open_file(self._unc(rel_path), mode="wb") as fh:
            fh.write(text.encode("utf-8"))

    def open_stream(self, rel_path: str, range_header: str | None = None, known_size: int = 0):
        smbclient = self._ensure_session()
        unc = self._unc(rel_path)
        fh = smbclient.open_file(unc, mode="rb")
        try:
            total = known_size
            if total <= 0:
                fh.seek(0, os.SEEK_END)
                total = fh.tell()
                fh.seek(0)
            rng = parse_http_range(range_header, total)
            if rng is not None:
                start, end = rng
                if end < start:
                    fh.close()
                    return 416, {"Content-Range": f"bytes */{total}"}, iter(())
                fh.seek(start)
                rem = end - start + 1
                headers = {
                    "Accept-Ranges": "bytes",
                    "Content-Range": f"bytes {start}-{end}/{total}",
                    "Content-Length": str(rem),
                }

                def _iter_range():
                    nonlocal rem
                    try:
                        while rem > 0:
                            chunk = fh.read(min(65536, rem))
                            if not chunk:
                                break
                            rem -= len(chunk)
                            yield chunk
                    finally:
                        fh.close()

                return 206, headers, _iter_range()

            headers = {"Accept-Ranges": "bytes", "Content-Length": str(total)}

            def _iter_all():
                try:
                    while True:
                        chunk = fh.read(65536)
                        if not chunk:
                            break
                        yield chunk
                finally:
                    fh.close()

            return 200, headers, _iter_all()
        except Exception:
            fh.close()
            raise

    def ensure_dir(self, rel_dir: str) -> None:
        clean = normalize_rel_path(rel_dir)
        if not clean:
            return
        smbclient = self._ensure_session()
        smbclient.makedirs(self._unc(clean), exist_ok=True)

    def upload_file(self, rel_path: str, local_path: Path, content_type: str = "application/octet-stream", on_progress=None, max_bps: int = 0) -> None:
        clean = normalize_rel_path(rel_path)
        parent = posixpath.dirname(clean)
        if parent:
            self.ensure_dir(parent)
        smbclient = self._ensure_session()
        unc = self._unc(clean)
        size = local_path.stat().st_size
        sent = 0
        t0 = time.monotonic()
        with open(local_path, "rb") as src_fh, smbclient.open_file(unc, mode="wb") as dst_fh:
            while True:
                buf = src_fh.read(262144)
                if not buf:
                    break
                dst_fh.write(buf)
                sent += len(buf)
                if max_bps > 0:
                    expected = sent / float(max_bps)
                    elapsed = time.monotonic() - t0
                    if expected > elapsed + 0.005:
                        time.sleep(min(1.0, expected - elapsed))
                if on_progress:
                    try:
                        on_progress(sent, size)
                    except Exception:
                        pass

    def file_size(self, rel_path: str) -> int:
        try:
            smbclient = self._ensure_session()
            return int(smbclient.stat(self._unc(normalize_rel_path(rel_path))).st_size)
        except Exception:
            return -1

    def delete_file(self, rel_path: str) -> bool:
        try:
            smbclient = self._ensure_session()
            smbclient.remove(self._unc(normalize_rel_path(rel_path)))
            return True
        except Exception:
            return False


class LocalDriver:
    def __init__(self, config: dict):
        raw_path = str(config.get("path") or "").strip()
        if not raw_path:
            raise ValueError("本地目录路径不能为空")
        self.root = Path(raw_path)

    def _target(self, rel_path: str = "") -> Path:
        rel = normalize_rel_path(rel_path)
        return (self.root / rel) if rel else self.root

    def _resolve(self, rel_path: str = "") -> Path:
        return self._target(rel_path)

    def test_connection(self) -> None:
        if not self.root.is_dir():
            raise RuntimeError(f"目录不存在或不可访问: {self.root}")
        # Check readability
        it = os.scandir(self.root)
        try:
            next(it, None)
        finally:
            it.close()

    def list_dir(self, rel_path: str = "") -> list[DirEntry]:
        target = self._target(rel_path)
        parent = normalize_rel_path(rel_path)
        entries: list[DirEntry] = []
        with os.scandir(target) as it:
            for item in it:
                name = item.name
                if not name or name.startswith("."):
                    continue
                is_dir = item.is_dir(follow_symlinks=False)
                try:
                    st = item.stat(follow_symlinks=False)
                    size = 0 if is_dir else int(st.st_size)
                    mtime = str(int(st.st_mtime))
                except OSError:
                    size = 0
                    mtime = ""
                child_rel = f"{parent}/{name}".strip("/")
                entries.append(DirEntry(
                    name=name,
                    rel_path=child_rel,
                    is_dir=is_dir,
                    size=size,
                    mtime=mtime,
                ))
        entries.sort(key=lambda e: (not e.is_dir, e.name.lower()))
        return entries

    def read_range(self, rel_path: str, start: int = 0, length: int = 65536) -> bytes:
        with open(self._target(rel_path), "rb") as fh:
            if start > 0:
                fh.seek(start)
            return fh.read(length)

    def read_bytes(self, rel_path: str, max_bytes: int = 8 * 1024 * 1024) -> bytes:
        target = self._target(rel_path)
        with open(target, "rb") as fh:
            data = fh.read(max_bytes + 1)
            if len(data) > max_bytes:
                raise IOError("文件超出大小限制")
            return data

    def write_text(self, rel_path: str, text: str) -> None:
        target = self._target(rel_path)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding="utf-8")

    def ensure_dir(self, rel_dir: str) -> None:
        clean = normalize_rel_path(rel_dir)
        if clean:
            self._target(clean).mkdir(parents=True, exist_ok=True)

    def upload_file(self, rel_path: str, local_path: Path, content_type: str = "application/octet-stream", on_progress=None, max_bps: int = 0) -> None:
        import shutil
        target = self._target(rel_path)
        target.parent.mkdir(parents=True, exist_ok=True)
        path_low = str(target).lower()
        size = local_path.stat().st_size

        def _copy_with_progress(src: Path, dst: Path) -> None:
            if not on_progress and not max_bps:
                shutil.copyfile(src, dst)
                return
            sent = 0
            t0 = time.monotonic()
            with open(src, "rb") as rf, open(dst, "wb") as wf:
                while True:
                    buf = rf.read(262144)
                    if not buf:
                        break
                    wf.write(buf)
                    sent += len(buf)
                    if max_bps > 0:
                        expected = sent / float(max_bps)
                        elapsed = time.monotonic() - t0
                        if expected > elapsed + 0.005:
                            time.sleep(min(1.0, expected - elapsed))
                    if on_progress:
                        try:
                            on_progress(sent, size)
                        except Exception:
                            pass

        # FUSE cloud mounts (CloudDrive2 / rclone / 115open) can fail with Errno 131 on hidden .tmp atomic renames
        if any(k in path_low for k in ("clouddrive", "rclone", "115", "alist", "openlist", "fuse")):
            _copy_with_progress(local_path, target)
            return
        tmp = target.parent / f".{target.name}.{uuid.uuid4().hex[:8]}.tmp"
        try:
            _copy_with_progress(local_path, tmp)
            os.replace(tmp, target)
        except OSError:
            tmp.unlink(missing_ok=True)
            _copy_with_progress(local_path, target)
        finally:
            tmp.unlink(missing_ok=True)

    def file_size(self, rel_path: str) -> int:
        try:
            t = self._target(rel_path)
            return int(t.stat().st_size) if t.is_file() else -1
        except Exception:
            return -1

    def delete_file(self, rel_path: str) -> bool:
        try:
            t = self._target(rel_path)
            if t.exists():
                t.unlink()
            return True
        except Exception:
            return False

    def open_stream(self, rel_path: str, range_header: str | None = None, known_size: int = 0):
        target = self._target(rel_path)
        fh = open(target, "rb")
        try:
            total = os.fstat(fh.fileno()).st_size
            rng = parse_http_range(range_header, total)
            if rng is not None:
                start, end = rng
                if end < start:
                    fh.close()
                    return 416, {"Content-Range": f"bytes */{total}"}, iter(())
                fh.seek(start)
                rem = end - start + 1
                headers = {
                    "Accept-Ranges": "bytes",
                    "Content-Range": f"bytes {start}-{end}/{total}",
                    "Content-Length": str(rem),
                }

                def _iter_range():
                    nonlocal rem
                    try:
                        while rem > 0:
                            chunk = fh.read(min(65536, rem))
                            if not chunk:
                                break
                            rem -= len(chunk)
                            yield chunk
                    finally:
                        fh.close()

                return 206, headers, _iter_range()

            headers = {"Accept-Ranges": "bytes", "Content-Length": str(total)}

            def _iter_all():
                try:
                    while True:
                        chunk = fh.read(65536)
                        if not chunk:
                            break
                        yield chunk
                finally:
                    fh.close()

            return 200, headers, _iter_all()
        except Exception:
            fh.close()
            raise


def build_driver(kind: str, config: dict):
    k = (kind or "").lower().strip()
    if k == "webdav":
        return WebDavDriver(config)
    if k == "smb":
        return SmbDriver(config)
    if k == "local":
        return LocalDriver(config)
    raise ValueError(f"不支持的音源类型: {kind}")


def resize_cover_jpeg(raw_bytes: bytes, max_dim: int = 540) -> bytes | None:
    """Convert raw image bytes into a compact RGB JPEG <= MAX_MIRROR_ARTWORK (96 KB)."""
    if not raw_bytes:
        return None
    try:
        from PIL import Image
        with Image.open(io.BytesIO(raw_bytes)) as img:
            img = img.convert("RGB")
            if img.width > max_dim or img.height > max_dim:
                img.thumbnail((max_dim, max_dim), Image.Resampling.LANCZOS)
            for quality in (84, 74, 64, 52):
                out = io.BytesIO()
                img.save(out, format="JPEG", quality=quality, optimize=True)
                data = out.getvalue()
                if len(data) <= MAX_MIRROR_ARTWORK:
                    return data
            # Shrink further if still above 96 KB
            img.thumbnail((380, 380), Image.Resampling.LANCZOS)
            out = io.BytesIO()
            img.save(out, format="JPEG", quality=68, optimize=True)
            data = out.getvalue()
            return data if len(data) <= MAX_MIRROR_ARTWORK else None
    except Exception:
        if raw_bytes.startswith(b"\xff\xd8\xff") and len(raw_bytes) <= MAX_MIRROR_ARTWORK:
            return raw_bytes
        return None


class NetworkLibraryStore:
    """Manages network/local music sources, SQLite metadata cache, artwork & LibraryMirror."""

    def __init__(self, data_dir: str | Path):
        self.data_dir = Path(data_dir)
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.db_path = self.data_dir / "web_player.sqlite3"
        self.mirror = LibraryMirror(
            self.data_dir / "library_mirror.sqlite3",
            artwork_dir=self.data_dir / "mirror_artwork",
        )
        self.lock = threading.RLock()
        self.conn = sqlite3.connect(str(self.db_path), check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA journal_mode=WAL")
        self.conn.execute("PRAGMA synchronous=NORMAL")
        self._init_schema()

        self._drivers: dict[str, object] = {}
        self._art_semaphores: dict[str, threading.Semaphore] = {}
        self._art_inflight: dict[str, threading.Event] = {}
        self._enrich_inflight: set[int] = set()
        self._active_streams = 0
        self._scan_lock = threading.Lock()
        self._mirror_sync_lock = threading.Lock()
        self.scan_status = {
            "active": False,
            "sourceId": "",
            "sourceName": "",
            "discovered": 0,
            "processed": 0,
            "total": 0,
            "message": "",
            "updatedAt": 0,
        }
        self.files_revision = int(time.time())
        self._sync_mirror_from_db()

    def _init_schema(self):
        self.conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS sources (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                kind TEXT NOT NULL,
                library_type TEXT NOT NULL DEFAULT 'standard',
                rate_limited INTEGER NOT NULL DEFAULT 0,
                enabled INTEGER NOT NULL DEFAULT 1,
                config_json TEXT NOT NULL,
                last_scan_at INTEGER NOT NULL DEFAULT 0,
                track_count INTEGER NOT NULL DEFAULT 0,
                last_error TEXT NOT NULL DEFAULT ''
            );
            CREATE TABLE IF NOT EXISTS source_tracks (
                id INTEGER PRIMARY KEY,
                source_id TEXT NOT NULL,
                rel_path TEXT NOT NULL,
                file_name TEXT NOT NULL,
                file_size INTEGER NOT NULL DEFAULT 0,
                fingerprint TEXT NOT NULL DEFAULT '',
                cover_rel_path TEXT NOT NULL DEFAULT '',
                lrc_rel_path TEXT NOT NULL DEFAULT '',
                guide_rel_path TEXT NOT NULL DEFAULT '',
                notes_rel_path TEXT NOT NULL DEFAULT '',
                tags_enriched INTEGER NOT NULL DEFAULT 0,
                favorite INTEGER NOT NULL DEFAULT 0,
                ord INTEGER NOT NULL DEFAULT 0,
                meta_json TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_source_tracks_source ON source_tracks(source_id, ord);
            CREATE TABLE IF NOT EXISTS tag_seed_cache (
                file_name_lower TEXT NOT NULL,
                file_size INTEGER NOT NULL,
                meta_json TEXT NOT NULL,
                PRIMARY KEY (file_name_lower, file_size)
            );
            CREATE TABLE IF NOT EXISTS playlists (
                name TEXT PRIMARY KEY,
                ids_json TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS recent_plays (
                track_id INTEGER PRIMARY KEY,
                played_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS play_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                track_id INTEGER NOT NULL,
                title TEXT NOT NULL DEFAULT '',
                artist TEXT NOT NULL DEFAULT '',
                composer TEXT NOT NULL DEFAULT '',
                album TEXT NOT NULL DEFAULT '',
                genre TEXT NOT NULL DEFAULT '',
                duration_ms INTEGER NOT NULL DEFAULT 0,
                played_ms INTEGER NOT NULL DEFAULT 0,
                sample_rate INTEGER NOT NULL DEFAULT 0,
                bit_depth INTEGER NOT NULL DEFAULT 0,
                fmt TEXT NOT NULL DEFAULT '',
                device TEXT NOT NULL DEFAULT '',
                username TEXT NOT NULL DEFAULT '',
                played_at INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_play_events_time ON play_events(played_at DESC);
            CREATE TABLE IF NOT EXISTS kv_store (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
            """
        )
        self.conn.commit()

    def close(self):
        with self.lock:
            self.conn.close()
        self.mirror.close()

    # ─── KV Settings & Notes ──────────────────────────────────────────────

    def get_kv(self, key: str, default: str = "") -> str:
        with self.lock:
            row = self.conn.execute("SELECT value FROM kv_store WHERE key = ?", (key,)).fetchone()
            return row["value"] if row else default

    def set_kv(self, key: str, value: str) -> None:
        with self.lock:
            self.conn.execute(
                "INSERT INTO kv_store (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                (key, value),
            )
            self.conn.commit()

    # ─── Seed Cache Import (Zero-Download Metadata Hydration) ─────────────

    def import_m7_seed_json(self, json_path: str | Path) -> int:
        path = Path(json_path)
        if not path.is_file():
            return 0
        raw = json.loads(path.read_text(encoding="utf-8"))
        tracks = raw.get("tracks") or []
        descriptions = raw.get("descriptions") or []
        rows = []
        by_name_counts: dict[str, int] = {}
        by_name_meta: dict[str, str] = {}

        for item in tracks:
            if not isinstance(item, dict):
                continue
            fname = str(item.get("file_name") or "").strip()
            fsize = int(item.get("scan_size") or 0)
            if not fname:
                continue
            artist_obj = item.get("artist")
            artist_name = artist_obj.get("name", "") if isinstance(artist_obj, dict) else str(artist_obj or "")
            album_obj = item.get("album")
            album_title = album_obj.get("title", "") if isinstance(album_obj, dict) else str(album_obj or "")
            sr = int(item.get("sampleRate") or 0)
            bd = int(item.get("bitDepth") or 0)
            br = int(item.get("bitrate") or 0)
            lossless = bool(item.get("lossless", True))
            codec = str(item.get("codec") or item.get("mime") or "")
            ext_fmt = audio_probe.FORMAT_BY_EXT.get(os.path.splitext(fname)[1].lower(), ("FLAC", lossless))[0]
            fmt, badge, summary = audio_probe.format_audio_spec(codec or ext_fmt, sr, bd, br, lossless)
            desc = str(item.get("description") or "")
            if not desc and "desc_ref" in item:
                idx = int(item.get("desc_ref") or -1)
                if 0 <= idx < len(descriptions):
                    desc = str(descriptions[idx] or "")

            meta = {
                "title": str(item.get("title") or os.path.splitext(fname)[0]),
                "artist": artist_name,
                "album": album_title,
                "albumArtist": str(item.get("album_artist") or ""),
                "genre": str(item.get("genre") or ""),
                "year": str(item.get("year") or ""),
                "duration": int(item.get("duration") or 0),
                "trackNumber": audio_probe._parse_int_slash(str(item.get("track_number") or "")),
                "discNumber": audio_probe._parse_int_slash(str(item.get("disc_number") or "")),
                "lossless": lossless,
                "audioFormat": fmt,
                "audioBadge": badge,
                "audioSummary": summary,
                "bitDepth": bd,
                "sampleRate": sr,
                "bitrate": br,
                "composer": str(item.get("composer") or ""),
                "work": str(item.get("work") or ""),
                "part": str(item.get("part") or ""),
                "conductor": str(item.get("conductor") or ""),
                "ensemble": str(item.get("ensemble") or ""),
                "discSubtitle": str(item.get("disc_subtitle") or ""),
                "description": desc[:2000],
            }
            mjson = json.dumps(meta, ensure_ascii=False, separators=(",", ":"))
            fl = fname.lower()
            if fsize > 0:
                rows.append((fl, fsize, mjson))
            by_name_counts[fl] = by_name_counts.get(fl, 0) + 1
            by_name_meta[fl] = mjson

        # Also store size=0 fallback when filename is unique across the library
        for fl, cnt in by_name_counts.items():
            if cnt == 1:
                rows.append((fl, 0, by_name_meta[fl]))

        with self.lock:
            with self.conn:
                self.conn.executemany(
                    """INSERT INTO tag_seed_cache (file_name_lower, file_size, meta_json)
                       VALUES (?, ?, ?)
                       ON CONFLICT(file_name_lower, file_size) DO UPDATE SET meta_json=excluded.meta_json""",
                    rows,
                )
        return len(tracks)

    def _lookup_seed(self, file_name: str, file_size: int) -> dict | None:
        fl = file_name.lower()
        with self.lock:
            if file_size > 0:
                row = self.conn.execute(
                    "SELECT meta_json FROM tag_seed_cache WHERE file_name_lower = ? AND file_size = ?",
                    (fl, file_size),
                ).fetchone()
                if row:
                    return json.loads(row["meta_json"])
            row = self.conn.execute(
                "SELECT meta_json FROM tag_seed_cache WHERE file_name_lower = ? AND file_size = 0",
                (fl,),
            ).fetchone()
            return json.loads(row["meta_json"]) if row else None

    # ─── Source CRUD ──────────────────────────────────────────────────────

    def list_sources(self, redact_secrets: bool = True) -> list[dict]:
        with self.lock:
            rows = self.conn.execute("SELECT * FROM sources ORDER BY rowid ASC").fetchall()
        out = []
        for r in rows:
            cfg = json.loads(r["config_json"])
            if redact_secrets and "password" in cfg:
                cfg = dict(cfg)
                cfg["hasPassword"] = bool(cfg.pop("password"))
            out.append({
                "id": r["id"],
                "name": r["name"],
                "kind": r["kind"],
                "libraryType": r["library_type"],
                "rateLimited": bool(r["rate_limited"]),
                "enabled": bool(r["enabled"]),
                "config": cfg,
                "lastScanAt": r["last_scan_at"],
                "trackCount": r["track_count"],
                "lastError": r["last_error"],
            })
        return out

    def get_source_raw(self, source_id: str) -> dict | None:
        with self.lock:
            r = self.conn.execute("SELECT * FROM sources WHERE id = ?", (source_id,)).fetchone()
            if not r:
                return None
            return {
                "id": r["id"],
                "name": r["name"],
                "kind": r["kind"],
                "library_type": r["library_type"],
                "rate_limited": bool(r["rate_limited"]),
                "enabled": bool(r["enabled"]),
                "config": json.loads(r["config_json"]),
            }

    def get_driver(self, source_id: str):
        with self.lock:
            drv = self._drivers.get(source_id)
            if drv is not None:
                return drv
            src = self.get_source_raw(source_id)
            if not src:
                raise KeyError(f"音源不存在: {source_id}")
            drv = build_driver(src["kind"], src["config"])
            self._drivers[source_id] = drv
            self._art_semaphores[source_id] = threading.Semaphore(4 if src["rate_limited"] else 8)
            return drv

    def test_source_config(self, kind: str, config: dict, existing_id: str = "") -> dict:
        cfg = dict(config or {})
        if existing_id and not cfg.get("password"):
            old = self.get_source_raw(existing_id)
            if old and old["config"].get("password"):
                cfg["password"] = old["config"]["password"]
        drv = build_driver(kind, cfg)
        drv.test_connection()
        entries = drv.list_dir("")
        dirs = sum(1 for e in entries if e.is_dir)
        audios = sum(1 for e in entries if not e.is_dir and audio_probe.is_audio_filename(e.name))
        return {"ok": True, "directories": dirs, "audioFiles": audios}

    def save_source(self, payload: dict) -> dict:
        sid = str(payload.get("id") or "").strip() or f"src_{uuid.uuid4().hex[:10]}"
        name = str(payload.get("name") or "").strip()[:80]
        kind = str(payload.get("kind") or "webdav").lower().strip()
        if kind not in ("webdav", "smb", "local"):
            raise ValueError("不支持的音源协议")
        lib_type = "classical" if str(payload.get("libraryType") or "") == "classical" else "standard"
        rate_limited = 1 if payload.get("rateLimited") else 0
        cfg = dict(payload.get("config") or {})

        with self.lock:
            old = self.get_source_raw(sid)
            if old and not cfg.get("password") and old["config"].get("password") and payload.get("keepPassword", True):
                cfg["password"] = old["config"]["password"]
        if "enabled" in payload:
            enabled = 1 if payload.get("enabled") else 0
        else:
            enabled = 1 if (not old or old["enabled"]) else 0

        # Validate driver construction
        build_driver(kind, cfg)
        if not name:
            if kind == "webdav":
                name = cfg.get("subpath") or cfg.get("url") or "WebDAV 音源"
            elif kind == "smb":
                name = f"SMB · {cfg.get('host')}/{cfg.get('share')}"
            else:
                name = Path(cfg.get("path") or "/").name or "本地音源"

        with self.lock:
            self._drivers.pop(sid, None)
            self._art_semaphores.pop(sid, None)
            with self.conn:
                self.conn.execute(
                    """INSERT INTO sources (id, name, kind, library_type, rate_limited, enabled, config_json)
                       VALUES (?, ?, ?, ?, ?, ?, ?)
                       ON CONFLICT(id) DO UPDATE SET
                         name=excluded.name,
                         kind=excluded.kind,
                         library_type=excluded.library_type,
                         rate_limited=excluded.rate_limited,
                         enabled=excluded.enabled,
                         config_json=excluded.config_json""",
                    (sid, name, kind, lib_type, rate_limited, enabled, json.dumps(cfg, ensure_ascii=False)),
                )
                # Update classical flag on existing tracks if library_type changed
                if old and old["library_type"] != lib_type:
                    cflag = 1 if lib_type == "classical" else 0
                    rows = self.conn.execute("SELECT id, meta_json FROM source_tracks WHERE source_id = ?", (sid,)).fetchall()
                    updates = []
                    for r in rows:
                        m = json.loads(r["meta_json"])
                        m["classical"] = cflag
                        updates.append((json.dumps(m, ensure_ascii=False, separators=(",", ":")), r["id"]))
                    if updates:
                        self.conn.executemany("UPDATE source_tracks SET meta_json = ? WHERE id = ?", updates)
        if old:
            self._sync_mirror_from_db()
        return {"ok": True, "id": sid, "sources": self.list_sources()}

    def set_source_enabled(self, source_id: str, enabled: bool) -> dict:
        with self.lock:
            src = self.get_source_raw(source_id)
            if not src:
                raise ValueError(f"音源不存在: {source_id}")
            flag = 1 if enabled else 0
            if not flag:
                self._drivers.pop(source_id, None)
                self._art_semaphores.pop(source_id, None)
            with self.conn:
                self.conn.execute("UPDATE sources SET enabled = ? WHERE id = ?", (flag, source_id))
        self._sync_mirror_from_db()
        return {"ok": True, "id": source_id, "enabled": bool(flag), "sources": self.list_sources()}

    def delete_source(self, source_id: str) -> dict:
        with self.lock:
            self._drivers.pop(source_id, None)
            self._art_semaphores.pop(source_id, None)
            with self.conn:
                self.conn.execute("DELETE FROM source_tracks WHERE source_id = ?", (source_id,))
                self.conn.execute("DELETE FROM sources WHERE id = ?", (source_id,))
        self._sync_mirror_from_db()
        return {"ok": True, "sources": self.list_sources()}

    # ─── Scanning & Mirror Sync ───────────────────────────────────────────

    def start_scan(self, source_id: str = "") -> dict:
        if self.scan_status["active"]:
            return {"ok": True, "alreadyRunning": True, "scan": dict(self.scan_status)}

        def _worker():
            with self._scan_lock:
                try:
                    if source_id:
                        self.scan_source_sync(source_id)
                    else:
                        self.scan_all_sync()
                finally:
                    self.scan_status["active"] = False
                    self.scan_status["updatedAt"] = int(time.time())

        self.scan_status.update({
            "active": True,
            "sourceId": source_id,
            "sourceName": "",
            "discovered": 0,
            "processed": 0,
            "total": 0,
            "message": "正在启动扫描…",
            "updatedAt": int(time.time()),
        })
        threading.Thread(target=_worker, name="network-source-scan", daemon=True).start()
        return {"ok": True, "scan": dict(self.scan_status)}

    def scan_all_sync(self) -> dict:
        sources = [s for s in self.list_sources(redact_secrets=False) if s["enabled"]]
        total_tracks = 0
        for s in sources:
            res = self.scan_source_sync(s["id"])
            total_tracks += res.get("total", 0)
        return {"ok": True, "total": total_tracks}

    def scan_source_sync(self, source_id: str) -> dict:
        src = self.get_source_raw(source_id)
        if not src:
            raise ValueError(f"音源不存在: {source_id}")
        is_classical = src["library_type"] == "classical"
        rate_limited = src["rate_limited"]
        drv = self.get_driver(source_id)

        self.scan_status.update({
            "active": True,
            "sourceId": source_id,
            "sourceName": src["name"],
            "discovered": 0,
            "processed": 0,
            "total": 0,
            "message": f"正在遍历「{src['name']}」目录树…",
            "updatedAt": int(time.time()),
        })

        with self.lock:
            existing_rows = {
                r["id"]: dict(r)
                for r in self.conn.execute("SELECT * FROM source_tracks WHERE source_id = ?", (source_id,)).fetchall()
            }

        # Stage 1: Parallel BFS directory walk (PROPFIND / scandir only — zero file downloads!)
        audio_items: list[tuple[DirEntry, str, str, str, str]] = []
        visited_dirs = set()
        pending_dirs = [""]
        dir_workers = 4

        try:
            with concurrent.futures.ThreadPoolExecutor(max_workers=dir_workers) as dir_pool:
                while pending_dirs:
                    batch = []
                    while pending_dirs and len(batch) < dir_workers * 3:
                        d = pending_dirs.pop(0)
                        if d not in visited_dirs:
                            visited_dirs.add(d)
                            batch.append(d)
                    if not batch:
                        break
                    futs = {dir_pool.submit(drv.list_dir, d): d for d in batch}
                    for fut in concurrent.futures.as_completed(futs):
                        try:
                            entries = fut.result()
                        except Exception as err:
                            if futs[fut] == "":
                                raise err
                            continue
                        subdirs = []
                        files_by_lower = {}
                        image_candidates = []
                        audio_in_dir = []
                        for e in entries:
                            if e.is_dir:
                                subdirs.append(e.rel_path)
                            else:
                                low = e.name.lower()
                                files_by_lower[low] = e.rel_path
                                ext = os.path.splitext(low)[1]
                                if ext in IMAGE_EXTS:
                                    image_candidates.append((low, e.rel_path))
                                if audio_probe.is_audio_filename(e.name):
                                    audio_in_dir.append(e)
                        pending_dirs.extend(subdirs)
                        if not audio_in_dir:
                            continue

                        cover_rel = ""
                        for cname in COVER_NAMES_PRIORITY:
                            if cname in files_by_lower:
                                cover_rel = files_by_lower[cname]
                                break
                        if not cover_rel and image_candidates:
                            cover_rel = image_candidates[0][1]

                        notes_rel = files_by_lower.get("album.notes.txt", "")
                        for ae in audio_in_dir:
                            stem_low = os.path.splitext(ae.name)[0].lower()
                            lrc_rel = files_by_lower.get(f"{stem_low}.lrc", "")
                            guide_rel = files_by_lower.get(f"{stem_low}.guide.lrc", "")
                            audio_items.append((ae, cover_rel, lrc_rel, guide_rel, notes_rel))

                        self.scan_status["discovered"] = len(audio_items)
                        self.scan_status["message"] = f"正在遍历「{src['name']}」… 已发现 {len(audio_items)} 首"
                        self.scan_status["updatedAt"] = int(time.time())
        except Exception as err:
            with self.lock, self.conn:
                self.conn.execute("UPDATE sources SET last_error = ? WHERE id = ?", (str(err)[:300], source_id))
            self.scan_status["message"] = f"扫描失败：{err}"
            raise

        total = len(audio_items)
        self.scan_status["total"] = total
        self.scan_status["message"] = f"正在整理索引（共 {total} 首）…"

        # Stage 2: Build track rows (reuse unchanged -> seed cache -> LAN header probe or cloud heuristic)
        new_rows = []
        to_probe = []

        for ord_i, (ae, cover_rel, lrc_rel, guide_rel, notes_rel) in enumerate(audio_items):
            tid = stable_track_id(f"{source_id}:{ae.rel_path}")
            fp = f"{ae.size}:{ae.etag or ae.mtime}"
            old = existing_rows.get(tid)
            fav = int(old["favorite"]) if old else 0

            if old and old["fingerprint"] == fp and old["tags_enriched"] == 1:
                meta = json.loads(old["meta_json"])
                meta["classical"] = 1 if is_classical else 0
                meta["lyrics"] = "synced" if lrc_rel else meta.get("lyrics", "none")
                new_rows.append((
                    tid, source_id, ae.rel_path, ae.name, ae.size, fp,
                    cover_rel, lrc_rel, guide_rel, notes_rel, 1, fav, ord_i,
                    json.dumps(meta, ensure_ascii=False, separators=(",", ":")),
                ))
                continue

            base_meta = audio_probe.parse_path_heuristics(ae.rel_path, ae.name, classical=is_classical)
            base_meta["lyrics"] = "synced" if lrc_rel else "none"

            seeded = self._lookup_seed(ae.name, ae.size)
            if seeded:
                merged = dict(base_meta)
                for k, v in seeded.items():
                    if v not in ("", 0, None, False) or k == "lossless":
                        merged[k] = v
                merged["classical"] = 1 if is_classical else 0
                merged["lyrics"] = "synced" if lrc_rel else "none"
                new_rows.append((
                    tid, source_id, ae.rel_path, ae.name, ae.size, fp,
                    cover_rel, lrc_rel, guide_rel, notes_rel, 1, fav, ord_i,
                    json.dumps(merged, ensure_ascii=False, separators=(",", ":")),
                ))
                continue

            idx_in_new = len(new_rows)
            new_rows.append((
                tid, source_id, ae.rel_path, ae.name, ae.size, fp,
                cover_rel, lrc_rel, guide_rel, notes_rel, 0, fav, ord_i,
                json.dumps(base_meta, ensure_ascii=False, separators=(",", ":")),
            ))
            if not rate_limited:
                to_probe.append((idx_in_new, ae, base_meta))

        # For LAN (non-rate-limited) sources, probe headers right away with 4 threads
        if to_probe:
            done_cnt = 0
            with concurrent.futures.ThreadPoolExecutor(max_workers=4) as probe_pool:
                def _probe_one(item):
                    idx_row, ae_item, bmeta = item
                    header = drv.read_range(ae_item.rel_path, 0, 65536)
                    probed = audio_probe.probe_header_bytes(header, ae_item.name, ae_item.size)
                    merged = dict(bmeta)
                    for k, v in probed.items():
                        if v not in ("", 0, None):
                            merged[k] = v
                    merged["classical"] = 1 if is_classical else 0
                    return idx_row, merged

                for fut in concurrent.futures.as_completed([probe_pool.submit(_probe_one, it) for it in to_probe]):
                    done_cnt += 1
                    self.scan_status["processed"] = done_cnt
                    self.scan_status["message"] = f"正在读取音频标签… {done_cnt} / {len(to_probe)}"
                    try:
                        idx_row, merged = fut.result()
                        row_t = list(new_rows[idx_row])
                        row_t[10] = 1  # tags_enriched = 1
                        row_t[13] = json.dumps(merged, ensure_ascii=False, separators=(",", ":"))
                        new_rows[idx_row] = tuple(row_t)
                    except Exception:
                        pass

        now = int(time.time())
        with self.lock:
            with self.conn:
                self.conn.execute("DELETE FROM source_tracks WHERE source_id = ?", (source_id,))
                self.conn.executemany(
                    """INSERT INTO source_tracks
                       (id, source_id, rel_path, file_name, file_size, fingerprint,
                        cover_rel_path, lrc_rel_path, guide_rel_path, notes_rel_path,
                        tags_enriched, favorite, ord, meta_json)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    new_rows,
                )
                self.conn.execute(
                    "UPDATE sources SET last_scan_at = ?, track_count = ?, last_error = '' WHERE id = ?",
                    (now, len(new_rows), source_id),
                )
        self._sync_mirror_from_db()

        self.scan_status.update({
            "processed": total,
            "message": f"「{src['name']}」扫描完成，共 {len(new_rows)} 首",
            "updatedAt": now,
        })
        return {"ok": True, "sourceId": source_id, "total": len(new_rows)}

    def _sync_mirror_from_db(self):
        with self._mirror_sync_lock:
            with self.lock:
                rows = self.conn.execute(
                    """SELECT st.id, st.favorite, st.lrc_rel_path, st.meta_json, s.library_type
                       FROM source_tracks st
                       JOIN sources s ON s.id = st.source_id
                       WHERE s.enabled = 1
                       ORDER BY s.rowid ASC, st.ord ASC"""
                ).fetchall()
                pl_rows = self.conn.execute("SELECT name, ids_json FROM playlists ORDER BY updated_at DESC").fetchall()

            raw_tracks = []
            fav_ids = []
            for r in rows:
                tid = int(r["id"])
                meta = json.loads(r["meta_json"])
                meta["id"] = tid
                meta["classical"] = 1 if r["library_type"] == "classical" else 0
                if r["lrc_rel_path"]:
                    meta["lyrics"] = "synced"
                raw_tracks.append(meta)
                if r["favorite"]:
                    fav_ids.append(tid)

            playlists: dict[str, list[int]] = {}
            if fav_ids:
                playlists["♥ 我喜欢的音乐"] = fav_ids
            for pr in pl_rows:
                try:
                    playlists[pr["name"]] = [int(x) for x in json.loads(pr["ids_json"])]
                except Exception:
                    pass

            self.files_revision = int(time.time() * 1000)
            rev = f"v3:{self.files_revision}"
            self.mirror.sync(DEVICE_ID, rev, raw_tracks, playlists, persist_tracks=False)

    # ─── Track Lookup, Streaming & On-Demand Enrichment ───────────────────

    def get_track_record(self, track_id: int) -> dict | None:
        with self.lock:
            r = self.conn.execute(
                """SELECT st.*, s.kind AS source_kind, s.name AS source_name,
                          s.library_type, s.rate_limited
                   FROM source_tracks st
                   JOIN sources s ON s.id = st.source_id
                   WHERE st.id = ?""",
                (int(track_id),),
            ).fetchone()
            if not r:
                return None
            rec = dict(r)
            rec["meta"] = json.loads(rec["meta_json"])
            return rec

    def get_remote_track(self, track_id: int) -> dict | None:
        return self.mirror.track_by_id(DEVICE_ID, int(track_id)) if hasattr(self.mirror, "track_by_id") else self._mirror_track(int(track_id))

    def _mirror_track(self, track_id: int) -> dict | None:
        entry = self.mirror._load(DEVICE_ID)
        if not entry:
            return None
        t = entry["by_id"].get(int(track_id))
        if not t:
            return None
        from library_mirror import _to_remote_track
        return _to_remote_track(t, entry["art_secret"])

    def record_play(
        self,
        track_id: int,
        played_ms: int = 0,
        device: str = "",
        username: str = "",
        played_at: int = 0,
    ) -> None:
        now = int(played_at or time.time())
        tid = int(track_id)
        dev = str(device or "")[:64]
        user = str(username or "")[:64]
        with self.lock:
            self.conn.execute(
                """INSERT INTO recent_plays (track_id, played_at) VALUES (?, ?)
                   ON CONFLICT(track_id) DO UPDATE SET played_at=MAX(recent_plays.played_at, excluded.played_at)""",
                (tid, now),
            )
            row = self.conn.execute("SELECT meta_json FROM source_tracks WHERE id = ?", (tid,)).fetchone()
            meta = {}
            if row:
                try:
                    meta = json.loads(row["meta_json"] or "{}")
                except Exception:
                    meta = {}
            dur_ms = int(meta.get("duration") or 0) * 1000
            if dur_ms <= 0:
                dur_ms = int(meta.get("durationMs") or 0)
            eff_played_ms = int(played_ms) if int(played_ms or 0) > 0 else (dur_ms if dur_ms > 0 else 180000)
            # Deduplicate identical track+device within 90 seconds (update played_ms instead of double-counting)
            prev = self.conn.execute(
                """SELECT id, played_ms FROM play_events
                   WHERE track_id = ? AND device = ? AND ABS(played_at - ?) <= 90
                   ORDER BY played_at DESC LIMIT 1""",
                (tid, dev, now),
            ).fetchone()
            if prev:
                if eff_played_ms > int(prev["played_ms"] or 0):
                    self.conn.execute("UPDATE play_events SET played_ms = ? WHERE id = ?", (eff_played_ms, int(prev["id"])))
            else:
                self.conn.execute(
                    """INSERT INTO play_events (
                           track_id, title, artist, composer, album, genre,
                           duration_ms, played_ms, sample_rate, bit_depth, fmt,
                           device, username, played_at
                       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    (
                        tid,
                        str(meta.get("title") or "")[:180],
                        str(meta.get("artist") or "")[:180],
                        str(meta.get("composer") or "")[:180],
                        str(meta.get("album") or "")[:180],
                        str(meta.get("genre") or "")[:80],
                        dur_ms,
                        eff_played_ms,
                        int(meta.get("sampleRate") or 0),
                        int(meta.get("bitDepth") or 0),
                        str(meta.get("format") or "").upper()[:24],
                        dev,
                        user,
                        now,
                    ),
                )
            self.conn.commit()

    def get_listening_stats(self, days: int = 30, username: str = "") -> dict:
        import datetime as _dt
        now = int(time.time())
        days_int = max(0, int(days or 0))
        since = now - days_int * 86400 if days_int > 0 else 0
        with self.lock:
            params: list = []
            where = []
            if since > 0:
                where.append("played_at >= ?")
                params.append(since)
            if username:
                where.append("(username = ? OR username = '')")
                params.append(username)
            sql = "SELECT * FROM play_events"
            if where:
                sql += " WHERE " + " AND ".join(where)
            sql += " ORDER BY played_at DESC LIMIT 5000"
            events = [dict(r) for r in self.conn.execute(sql, params).fetchall()]

            # Graceful fallback from recent_plays if play_events is still empty (fresh upgrade)
            if not events:
                r_params: list = []
                r_sql = """SELECT rp.track_id, rp.played_at, st.meta_json
                           FROM recent_plays rp
                           LEFT JOIN source_tracks st ON st.id = rp.track_id"""
                if since > 0:
                    r_sql += " WHERE rp.played_at >= ?"
                    r_params.append(since)
                r_sql += " ORDER BY rp.played_at DESC LIMIT 500"
                for r in self.conn.execute(r_sql, r_params).fetchall():
                    try:
                        m = json.loads(r["meta_json"] or "{}")
                    except Exception:
                        m = {}
                    dur_ms = int(m.get("duration") or 0) * 1000 or 210000
                    events.append({
                        "track_id": int(r["track_id"]),
                        "title": str(m.get("title") or ""),
                        "artist": str(m.get("artist") or ""),
                        "composer": str(m.get("composer") or ""),
                        "album": str(m.get("album") or ""),
                        "genre": str(m.get("genre") or ""),
                        "duration_ms": dur_ms,
                        "played_ms": dur_ms,
                        "sample_rate": int(m.get("sampleRate") or 0),
                        "bit_depth": int(m.get("bitDepth") or 0),
                        "fmt": str(m.get("format") or "").upper(),
                        "device": "",
                        "played_at": int(r["played_at"] or 0),
                    })

        total_plays = len(events)
        total_ms = 0
        hires_plays = 0
        lossless_plays = 0
        uniq_tracks = set()
        uniq_artists = set()
        fmt_counts = {"Hi-Res (≥24bit / >48kHz)": 0, "CD 无损 (16bit/44.1-48kHz)": 0, "DSD": 0, "其他 / 未知": 0}
        artist_agg: dict[str, list] = {}
        composer_agg: dict[str, list] = {}
        album_agg: dict[tuple[str, str], list] = {}
        track_agg: dict[int, dict] = {}
        day_agg: dict[str, list] = {}

        for ev in events:
            pms = max(0, int(ev.get("played_ms") or ev.get("duration_ms") or 0))
            total_ms += pms
            tid = int(ev.get("track_id") or 0)
            if tid:
                uniq_tracks.add(tid)
            artist = str(ev.get("artist") or "").strip()
            composer = str(ev.get("composer") or "").strip()
            album = str(ev.get("album") or "").strip()
            title = str(ev.get("title") or "").strip()
            sr = int(ev.get("sample_rate") or 0)
            bd = int(ev.get("bit_depth") or 0)
            fmt = str(ev.get("fmt") or "").upper()

            if fmt in ("DSD", "DSF", "DFF") or sr >= 2822400:
                fmt_counts["DSD"] += 1
                hires_plays += 1
                lossless_plays += 1
            elif bd >= 24 or sr > 48000:
                fmt_counts["Hi-Res (≥24bit / >48kHz)"] += 1
                hires_plays += 1
                lossless_plays += 1
            elif fmt in ("FLAC", "ALAC", "WAV", "AIFF", "APE", "WV", "PCM") or bd == 16:
                fmt_counts["CD 无损 (16bit/44.1-48kHz)"] += 1
                lossless_plays += 1
            else:
                fmt_counts["其他 / 未知"] += 1

            if artist:
                uniq_artists.add(artist)
                a = artist_agg.setdefault(artist, [0, 0])
                a[0] += 1
                a[1] += pms
            if composer:
                c = composer_agg.setdefault(composer, [0, 0])
                c[0] += 1
                c[1] += pms
            if album:
                ak = (album, artist)
                al = album_agg.setdefault(ak, [0, 0])
                al[0] += 1
                al[1] += pms
            if tid and title:
                tr = track_agg.setdefault(tid, {"id": tid, "title": title, "artist": artist, "album": album, "plays": 0, "seconds": 0})
                tr["plays"] += 1
                tr["seconds"] += pms // 1000
            ts = int(ev.get("played_at") or 0)
            if ts > 0:
                dk = _dt.datetime.fromtimestamp(ts).strftime("%Y-%m-%d")
                da = day_agg.setdefault(dk, [0, 0])
                da[0] += 1
                da[1] += pms

        format_breakdown = [
            {"label": k, "count": v, "pct": round((v / total_plays) * 100, 1) if total_plays else 0.0}
            for k, v in fmt_counts.items()
            if v > 0
        ]
        top_artists = [
            {"name": k, "plays": v[0], "seconds": v[1] // 1000}
            for k, v in sorted(artist_agg.items(), key=lambda x: (-x[1][0], -x[1][1]))[:8]
        ]
        top_composers = [
            {"name": k, "plays": v[0], "seconds": v[1] // 1000}
            for k, v in sorted(composer_agg.items(), key=lambda x: (-x[1][0], -x[1][1]))[:6]
        ]
        top_albums = [
            {"album": k[0], "artist": k[1], "plays": v[0], "seconds": v[1] // 1000}
            for k, v in sorted(album_agg.items(), key=lambda x: (-x[1][0], -x[1][1]))[:6]
        ]
        top_tracks = sorted(track_agg.values(), key=lambda x: (-x["plays"], -x["seconds"]))[:8]

        trend_days = min(days_int if days_int > 0 else 30, 30)
        daily_trend = []
        today = _dt.date.today()
        for off in range(trend_days - 1, -1, -1):
            dstr = (today - _dt.timedelta(days=off)).strftime("%Y-%m-%d")
            dval = day_agg.get(dstr, [0, 0])
            daily_trend.append({"date": dstr, "plays": dval[0], "minutes": round(dval[1] / 60000.0, 1)})

        return {
            "ok": True,
            "rangeDays": days_int,
            "totalPlays": total_plays,
            "totalSeconds": total_ms // 1000,
            "uniqueTracks": len(uniq_tracks),
            "uniqueArtists": len(uniq_artists),
            "hiresPlays": hires_plays,
            "hiresRatio": round((hires_plays / total_plays) * 100, 1) if total_plays else 0.0,
            "losslessRatio": round((lossless_plays / total_plays) * 100, 1) if total_plays else 0.0,
            "formatBreakdown": format_breakdown,
            "topArtists": top_artists,
            "topComposers": top_composers,
            "topAlbums": top_albums,
            "topTracks": top_tracks,
            "dailyTrend": daily_trend,
        }

    def sync_profile(
        self,
        favorites_add: list[int] | None = None,
        favorites_remove: list[int] | None = None,
        playlists_in: dict[str, list[int]] | None = None,
        playlists_delete: list[str] | None = None,
        history_in: list[dict] | None = None,
        device: str = "",
        username: str = "",
    ) -> dict:
        """Bidirectional sync of favorites, custom playlists, and play history across Web / Android / M7."""
        now = int(time.time())
        changed = False
        with self.lock:
            add_ids = [int(x) for x in (favorites_add or []) if x is not None]
            rem_ids = [int(x) for x in (favorites_remove or []) if x is not None]
            with self.conn:
                if add_ids:
                    self.conn.executemany("UPDATE source_tracks SET favorite = 1 WHERE id = ?", [(i,) for i in add_ids])
                    changed = True
                if rem_ids:
                    self.conn.executemany("UPDATE source_tracks SET favorite = 0 WHERE id = ?", [(i,) for i in rem_ids])
                    changed = True
                for pname in (playlists_delete or []):
                    clean = str(pname or "").strip()
                    if clean:
                        self.conn.execute("DELETE FROM playlists WHERE name = ?", (clean,))
                        changed = True
                if isinstance(playlists_in, dict):
                    for pname, tids in playlists_in.items():
                        clean = str(pname or "").strip()[:64]
                        if not clean or not isinstance(tids, list):
                            continue
                        row = self.conn.execute("SELECT ids_json FROM playlists WHERE name = ?", (clean,)).fetchone()
                        existing = json.loads(row["ids_json"]) if row else []
                        merged = list(existing)
                        seen = {int(x) for x in merged}
                        for x in tids:
                            xi = int(x)
                            if xi not in seen:
                                merged.append(xi)
                                seen.add(xi)
                        self.conn.execute(
                            """INSERT INTO playlists (name, ids_json, updated_at) VALUES (?, ?, ?)
                               ON CONFLICT(name) DO UPDATE SET ids_json=excluded.ids_json, updated_at=excluded.updated_at""",
                            (clean, json.dumps(merged), now),
                        )
                        changed = True

        # Record any incoming history plays (outside lock because record_play acquires self.lock)
        for item in (history_in or [])[:200]:
            if not isinstance(item, dict):
                continue
            tid = int(item.get("trackId") or item.get("id") or 0)
            if tid:
                self.record_play(
                    tid,
                    played_ms=int(item.get("playedMs") or 0),
                    device=str(item.get("device") or device or ""),
                    username=username,
                    played_at=int(item.get("playedAt") or 0),
                )

        if changed:
            self._sync_mirror_from_db()

        with self.lock:
            fav_rows = self.conn.execute("SELECT id FROM source_tracks WHERE favorite = 1").fetchall()
            favorites = [int(r["id"]) for r in fav_rows]
            pl_rows = self.conn.execute("SELECT name, ids_json, updated_at FROM playlists ORDER BY name ASC").fetchall()
            playlists = {str(r["name"]): json.loads(r["ids_json"] or "[]") for r in pl_rows}
            rec_rows = self.conn.execute(
                "SELECT track_id, played_at FROM recent_plays ORDER BY played_at DESC LIMIT 200"
            ).fetchall()
            recent = [{"trackId": int(r["track_id"]), "playedAt": int(r["played_at"])} for r in rec_rows]

        return {
            "ok": True,
            "favorites": favorites,
            "playlists": playlists,
            "recent": recent,
            "revision": self.files_revision,
            "syncedAt": now,
        }

    def migrate_track_source(
        self,
        track_id: int,
        new_source_id: str,
        new_rel_path: str,
        new_cover_rel_path: str | None = None,
        new_lrc_rel_path: str | None = None,
    ) -> dict:
        """Zero-loss in-place migration of a track from one storage source to another (keeps ID, favorites, plays, tags, lyrics)."""
        clean_rel = normalize_rel_path(new_rel_path)
        fname = posixpath.basename(clean_rel)
        with self.lock:
            row = self.conn.execute(
                "SELECT id, cover_rel_path, lrc_rel_path, meta_json FROM source_tracks WHERE id = ?",
                (int(track_id),),
            ).fetchone()
            if not row:
                raise ValueError(f"曲目不存在: {track_id}")
            src = self.conn.execute("SELECT id, library_type FROM sources WHERE id = ?", (new_source_id,)).fetchone()
            if not src:
                raise ValueError(f"目标源不存在: {new_source_id}")
            cov = normalize_rel_path(new_cover_rel_path) if new_cover_rel_path is not None else str(row["cover_rel_path"] or "")
            lrc = normalize_rel_path(new_lrc_rel_path) if new_lrc_rel_path is not None else str(row["lrc_rel_path"] or "")
            meta = json.loads(row["meta_json"] or "{}")
            meta["classical"] = bool(src["library_type"] == "classical") or bool(meta.get("classical"))
            with self.conn:
                self.conn.execute(
                    """UPDATE source_tracks
                       SET source_id = ?, rel_path = ?, file_name = ?, cover_rel_path = ?, lrc_rel_path = ?, meta_json = ?
                       WHERE id = ?""",
                    (
                        new_source_id,
                        clean_rel,
                        fname,
                        cov,
                        lrc,
                        json.dumps(meta, ensure_ascii=False, separators=(",", ":")),
                        int(track_id),
                    ),
                )
                self.conn.execute(
                    "UPDATE sources SET track_count = (SELECT COUNT(*) FROM source_tracks WHERE source_id = sources.id)"
                )
        self._sync_mirror_from_db()
        return {"ok": True, "id": int(track_id), "sourceId": new_source_id, "relPath": clean_rel}

    def ingest_downloaded_track(
        self,
        source_id: str,
        rel_path: str,
        file_size: int,
        cover_rel_path: str,
        lrc_rel_path: str,
        meta: dict,
    ) -> int:
        """Immediately register a newly downloaded track into source_tracks & LibraryMirror without full rescan."""
        src = self.get_source_raw(source_id)
        if not src:
            raise ValueError(f"目标音源不存在: {source_id}")
        clean_rel = normalize_rel_path(rel_path)
        fname = posixpath.basename(clean_rel)
        tid = stable_track_id(f"{source_id}:{clean_rel}")
        is_cls = src["library_type"] == "classical"
        meta_clean = dict(meta)
        meta_clean["id"] = tid
        meta_clean["classical"] = 1 if is_cls else 0
        meta_clean["lyrics"] = "synced" if lrc_rel_path else meta_clean.get("lyrics", "none")
        mjson = json.dumps(meta_clean, ensure_ascii=False, separators=(",", ":"))
        fp = f"{int(file_size)}:{int(time.time())}"

        with self.lock:
            with self.conn:
                max_ord_row = self.conn.execute(
                    "SELECT COALESCE(MAX(ord), -1) FROM source_tracks WHERE source_id = ?",
                    (source_id,),
                ).fetchone()
                next_ord = int(max_ord_row[0]) + 1 if max_ord_row else 0
                self.conn.execute(
                    """INSERT INTO source_tracks
                       (id, source_id, rel_path, file_name, file_size, fingerprint,
                        cover_rel_path, lrc_rel_path, guide_rel_path, notes_rel_path,
                        tags_enriched, favorite, ord, meta_json)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, '', '', 1, 0, ?, ?)
                       ON CONFLICT(id) DO UPDATE SET
                        file_size=excluded.file_size,
                        fingerprint=excluded.fingerprint,
                        cover_rel_path=excluded.cover_rel_path,
                        lrc_rel_path=excluded.lrc_rel_path,
                        tags_enriched=1,
                        meta_json=excluded.meta_json""",
                    (
                        tid,
                        source_id,
                        clean_rel,
                        fname,
                        int(file_size),
                        fp,
                        normalize_rel_path(cover_rel_path) if cover_rel_path else "",
                        normalize_rel_path(lrc_rel_path) if lrc_rel_path else "",
                        next_ord,
                        mjson,
                    ),
                )
                if file_size > 0:
                    self.conn.execute(
                        """INSERT INTO tag_seed_cache (file_name_lower, file_size, meta_json)
                           VALUES (?, ?, ?)
                           ON CONFLICT(file_name_lower, file_size) DO UPDATE SET meta_json=excluded.meta_json""",
                        (fname.lower(), int(file_size), mjson),
                    )
                cnt = self.conn.execute(
                    "SELECT COUNT(*) FROM source_tracks WHERE source_id = ?", (source_id,)
                ).fetchone()[0]
                self.conn.execute(
                    "UPDATE sources SET track_count = ? WHERE id = ?", (int(cnt), source_id)
                )
        self._sync_mirror_from_db()
        return tid

    def enrich_from_header_bytes(self, track_id: int, header: bytes) -> bool:
        """Enrich track tags directly from already-fetched stream header bytes (zero extra network IO)."""
        if not header or len(header) < 32:
            return False
        rec = self.get_track_record(int(track_id))
        if not rec or rec["tags_enriched"] == 1:
            return False
        probed = audio_probe.probe_header_bytes(header[:65536], rec["file_name"], rec["file_size"])
        if not probed:
            return False
        meta = dict(rec["meta"])
        for k, v in probed.items():
            if v not in ("", 0, None):
                meta[k] = v
        meta["classical"] = 1 if rec["library_type"] == "classical" else 0
        mjson = json.dumps(meta, ensure_ascii=False, separators=(",", ":"))
        with self.lock, self.conn:
            self.conn.execute(
                "UPDATE source_tracks SET tags_enriched = 1, meta_json = ? WHERE id = ?",
                (mjson, int(track_id)),
            )
            if rec["file_size"] > 0:
                self.conn.execute(
                    """INSERT INTO tag_seed_cache (file_name_lower, file_size, meta_json)
                       VALUES (?, ?, ?)
                       ON CONFLICT(file_name_lower, file_size) DO UPDATE SET meta_json=excluded.meta_json""",
                    (rec["file_name"].lower(), rec["file_size"], mjson),
                )
        self._sync_mirror_from_db()
        return True

    def recent_tracks(self, limit: int = 100) -> list[dict]:
        with self.lock:
            rows = self.conn.execute(
                "SELECT track_id FROM recent_plays ORDER BY played_at DESC LIMIT ?", (limit,)
            ).fetchall()
        out = []
        for r in rows:
            rt = self._mirror_track(int(r["track_id"]))
            if rt:
                out.append(rt)
        return out

    def trigger_enrich_tracks(self, track_ids: list[int]) -> None:
        """Gently enrich uninspected tracks via 64KB Range header read when stream pipe is idle."""
        candidates = []
        with self.lock:
            for tid in track_ids[:24]:
                if tid in self._enrich_inflight:
                    continue
                row = self.conn.execute(
                    "SELECT id, tags_enriched FROM source_tracks WHERE id = ?", (int(tid),)
                ).fetchone()
                if row and row["tags_enriched"] == 0:
                    self._enrich_inflight.add(int(tid))
                    candidates.append(int(tid))
        if not candidates:
            return

        def _worker():
            updated_any = False
            for tid in candidates:
                try:
                    rec = self.get_track_record(tid)
                    if not rec or rec["tags_enriched"] == 1:
                        continue
                    # Yield completely to active audio streams so WebDAV/CloudDrive2 never stutters
                    waited = 0
                    while rec["rate_limited"] and self._active_streams > 0 and waited < 45:
                        time.sleep(1.0)
                        waited += 1
                    if rec["rate_limited"] and self._active_streams > 0:
                        continue
                    drv = self.get_driver(rec["source_id"])
                    header = drv.read_range(rec["rel_path"], 0, 65536)
                    probed = audio_probe.probe_header_bytes(header, rec["file_name"], rec["file_size"])
                    if probed:
                        meta = dict(rec["meta"])
                        for k, v in probed.items():
                            if v not in ("", 0, None):
                                meta[k] = v
                        meta["classical"] = 1 if rec["library_type"] == "classical" else 0
                        mjson = json.dumps(meta, ensure_ascii=False, separators=(",", ":"))
                        with self.lock, self.conn:
                            self.conn.execute(
                                "UPDATE source_tracks SET tags_enriched = 1, meta_json = ? WHERE id = ?",
                                (mjson, tid),
                            )
                            if rec["file_size"] > 0:
                                self.conn.execute(
                                    """INSERT INTO tag_seed_cache (file_name_lower, file_size, meta_json)
                                       VALUES (?, ?, ?)
                                       ON CONFLICT(file_name_lower, file_size) DO UPDATE SET meta_json=excluded.meta_json""",
                                    (rec["file_name"].lower(), rec["file_size"], mjson),
                                )
                        updated_any = True
                    if rec["rate_limited"]:
                        time.sleep(1.0)
                except Exception:
                    pass
                finally:
                    with self.lock:
                        self._enrich_inflight.discard(tid)
            if updated_any:
                self._sync_mirror_from_db()

        threading.Thread(target=_worker, name="tag-enrich", daemon=True).start()

    # ─── Artwork Fetching & Caching ───────────────────────────────────────

    def fetch_artwork_by_token(self, token: str) -> bytes | None:
        state, info = self.mirror.lookup_artwork(token)
        if state == "hit":
            return info
        if state == "none" or info is None:
            return None
        _dev, sample_track_id = info

        with self.lock:
            ev = self._art_inflight.get(token)
            if ev is not None:
                is_leader = False
            else:
                ev = threading.Event()
                self._art_inflight[token] = ev
                is_leader = True

        if not is_leader:
            ev.wait(timeout=20.0)
            st2, data2 = self.mirror.lookup_artwork(token)
            return data2 if st2 == "hit" else None

        try:
            jpeg = self._load_cover_for_track(sample_track_id)
            self.mirror.store_artwork(token, jpeg)
            return jpeg
        finally:
            with self.lock:
                self._art_inflight.pop(token, None)
                ev.set()

    def fetch_artwork_by_track(self, track_id: int) -> bytes | None:
        entry = self.mirror._load(DEVICE_ID)
        if entry:
            t = entry["by_id"].get(int(track_id))
            if t:
                from library_mirror import _album_artwork_token
                tok = _album_artwork_token(entry["art_secret"], t)
                return self.fetch_artwork_by_token(tok)
        return self._load_cover_for_track(int(track_id))

    def _load_cover_for_track(self, track_id: int) -> bytes | None:
        rec = self.get_track_record(track_id)
        if not rec:
            return None
        sid = rec["source_id"]
        drv = self.get_driver(sid)
        sem = self._art_semaphores.get(sid) or threading.Semaphore(4)
        with sem:
            # 1. Prefer sidecar cover.jpg in the album folder (small, fast, shared across whole album)
            cover_rel = rec.get("cover_rel_path") or ""
            if cover_rel:
                try:
                    raw = drv.read_bytes(cover_rel, max_bytes=10 * 1024 * 1024)
                    jpeg = resize_cover_jpeg(raw)
                    if jpeg:
                        return jpeg
                except Exception:
                    pass
            # 2. Fallback: embedded FLAC picture block in first 512 KB when no sidecar cover.jpg exists
            ext = os.path.splitext(rec["file_name"])[1].lower()
            if ext == ".flac" and not cover_rel:
                try:
                    head = drv.read_range(rec["rel_path"], 0, 524288)
                    pic = audio_probe.extract_flac_picture(head)
                    if pic:
                        return resize_cover_jpeg(pic)
                except Exception:
                    pass
        return None

    # ─── Lyrics, Playlists, Favorites & Folder Explorer ───────────────────

    def read_lyrics(self, track_id: int, guide: bool = False) -> dict:
        rec = self.get_track_record(track_id)
        if not rec:
            return {"lyrics": "", "subtitles": ""}
        kv_key = f"{'guide' if guide else 'lrc'}:{track_id}"
        saved = self.get_kv(kv_key, "")
        if saved:
            return {"lyrics": saved, "subtitles": saved}
        rel = rec["guide_rel_path"] if guide else rec["lrc_rel_path"]
        if not rel:
            return {"lyrics": "", "subtitles": ""}
        try:
            drv = self.get_driver(rec["source_id"])
            raw = drv.read_bytes(rel, max_bytes=512 * 1024)
            text = raw.decode("utf-8", errors="replace").strip()
            return {"lyrics": text, "subtitles": text}
        except Exception:
            return {"lyrics": "", "subtitles": ""}

    def save_lyrics(self, track_id: int, text: str, guide: bool = False) -> dict:
        rec = self.get_track_record(track_id)
        if not rec:
            raise ValueError("找不到该曲目")
        kv_key = f"{'guide' if guide else 'lrc'}:{track_id}"
        self.set_kv(kv_key, text)
        # Also attempt sidecar write if source supports it cleanly
        stem = os.path.splitext(rec["rel_path"])[0]
        target_rel = f"{stem}{'.guide.lrc' if guide else '.lrc'}"
        try:
            drv = self.get_driver(rec["source_id"])
            drv.write_text(target_rel, text)
        except Exception:
            pass
        if not guide:
            with self.lock, self.conn:
                meta = dict(rec["meta"])
                meta["lyrics"] = "synced"
                self.conn.execute(
                    "UPDATE source_tracks SET lrc_rel_path = ?, meta_json = ? WHERE id = ?",
                    (target_rel, json.dumps(meta, ensure_ascii=False, separators=(",", ":")), int(track_id)),
                )
            self._sync_mirror_from_db()
        return {"ok": True}

    def toggle_favorite(self, track_id: int, favorite: bool | None = None) -> dict:
        with self.lock:
            row = self.conn.execute("SELECT favorite FROM source_tracks WHERE id = ?", (int(track_id),)).fetchone()
            if not row:
                raise ValueError("找不到该曲目")
            next_val = (0 if row["favorite"] else 1) if favorite is None else (1 if favorite else 0)
            with self.conn:
                self.conn.execute("UPDATE source_tracks SET favorite = ? WHERE id = ?", (next_val, int(track_id)))
        self._sync_mirror_from_db()
        return {"ok": True, "favorite": bool(next_val)}

    def create_playlist(self, name: str) -> dict:
        clean = (name or "").strip()[:64]
        if not clean:
            raise ValueError("歌单名称不能为空")
        with self.lock, self.conn:
            self.conn.execute(
                "INSERT OR IGNORE INTO playlists (name, ids_json, updated_at) VALUES (?, '[]', ?)",
                (clean, int(time.time())),
            )
        self._sync_mirror_from_db()
        return {"ok": True, "name": clean}

    def delete_playlist(self, name: str) -> dict:
        with self.lock, self.conn:
            self.conn.execute("DELETE FROM playlists WHERE name = ?", (name,))
        self._sync_mirror_from_db()
        return {"ok": True}

    def playlist_modify(self, name: str, track_ids: list[int], add: bool = True) -> dict:
        with self.lock:
            row = self.conn.execute("SELECT ids_json FROM playlists WHERE name = ?", (name,)).fetchone()
            cur = json.loads(row["ids_json"]) if row else []
            if add:
                seen = set(cur)
                for tid in track_ids:
                    if int(tid) not in seen:
                        cur.append(int(tid))
                        seen.add(int(tid))
            else:
                drop = {int(x) for x in track_ids}
                cur = [x for x in cur if int(x) not in drop]
            with self.conn:
                self.conn.execute(
                    """INSERT INTO playlists (name, ids_json, updated_at) VALUES (?, ?, ?)
                       ON CONFLICT(name) DO UPDATE SET ids_json=excluded.ids_json, updated_at=excluded.updated_at""",
                    (name, json.dumps(cur), int(time.time())),
                )
        self._sync_mirror_from_db()
        return {"ok": True, "count": len(cur)}

    def update_genres(self, album_genres: dict | None, track_genres: dict | None) -> dict:
        updated = 0
        with self.lock:
            rows = self.conn.execute("SELECT id, meta_json FROM source_tracks").fetchall()
            updates = []
            ag_low = {str(k).lower(): str(v).strip() for k, v in (album_genres or {}).items() if str(v).strip()}
            tg_map = {int(k): str(v).strip() for k, v in (track_genres or {}).items() if str(k).lstrip("-").isdigit() and str(v).strip()}
            for r in rows:
                tid = int(r["id"])
                meta = json.loads(r["meta_json"])
                new_g = tg_map.get(tid) or ag_low.get(str(meta.get("album") or "").lower())
                if new_g and meta.get("genre") != new_g:
                    meta["genre"] = new_g
                    updates.append((json.dumps(meta, ensure_ascii=False, separators=(",", ":")), tid))
            if updates:
                with self.conn:
                    self.conn.executemany("UPDATE source_tracks SET meta_json = ? WHERE id = ?", updates)
                updated = len(updates)
        if updated:
            self._sync_mirror_from_db()
        return {"ok": True, "updated": updated}

    def list_roots_for_explorer(self) -> dict:
        sources = self.list_sources(redact_secrets=True)
        folders = []
        for s in sources:
            if not s["enabled"]:
                continue
            tag = "古典馆" if s["libraryType"] == "classical" else "标准库"
            proto = s["kind"].upper()
            folders.append({
                "id": s["id"],
                "name": f"[{proto} · {tag}] {s['name']}",
                "classical": s["libraryType"] == "classical",
                "kind": s["kind"],
            })
        return {"folders": folders}

    def browse_directory(
        self,
        source_id: str,
        path: str = "",
        preview: str = "",
        name: str = "",
        track_id: int = 0,
    ) -> dict:
        drv = self.get_driver(source_id)
        rel = normalize_rel_path(path)
        if preview == "cover" and track_id:
            import base64
            jpeg = self.fetch_artwork_by_track(int(track_id))
            if jpeg:
                thumb = resize_cover_jpeg(jpeg, max_dim=900) or jpeg
                return {"image": base64.b64encode(thumb).decode("ascii")}
            return {"text": "当前曲目未找到内嵌封面或同目录封面图片。"}
        if preview in ("lyrics", "guide", "notes") and track_id:
            if preview == "notes":
                rec = self.get_track_record(int(track_id))
                album_key = (rec["meta"].get("album") or str(track_id)).lower() if rec else str(track_id)
                saved = self.get_kv(f"album_notes:{album_key}", "")
                return {"text": saved or "暂无唱片手札。"}
            res = self.read_lyrics(int(track_id), guide=(preview == "guide"))
            txt = res.get("guide") if preview == "guide" else (res.get("lyrics") or res.get("subtitles") or "")
            return {"text": txt or ("暂无聆听导览。" if preview == "guide" else "当前曲目暂无歌词文件。")}
        if preview == "attachment" and name:
            target_rel = f"{rel}/{name}".strip("/")
            ext = os.path.splitext(name)[1].lower()
            raw = drv.read_bytes(target_rel, max_bytes=8 * 1024 * 1024)
            if ext in IMAGE_EXTS:
                import base64
                jpeg = resize_cover_jpeg(raw, max_dim=900) or raw
                return {"image": base64.b64encode(jpeg).decode("ascii")}
            return {"text": raw[:262144].decode("utf-8", errors="replace")}

        entries = drv.list_dir(rel)
        directories = []
        files = []
        with self.lock:
            track_map = {
                r["rel_path"]: int(r["id"])
                for r in self.conn.execute(
                    "SELECT id, rel_path FROM source_tracks WHERE source_id = ? AND rel_path LIKE ?",
                    (source_id, f"{rel}/%" if rel else "%"),
                ).fetchall()
            }
        for e in entries:
            if e.is_dir:
                directories.append({"name": e.name, "id": e.rel_path})
            elif audio_probe.is_audio_filename(e.name):
                tid = track_map.get(e.rel_path) or stable_track_id(f"{source_id}:{e.rel_path}")
                files.append({"id": tid, "name": e.name, "size": e.size})
            elif os.path.splitext(e.name)[1].lower() in (IMAGE_EXTS | {".lrc", ".txt", ".cue", ".log"}):
                files.append({"name": e.name, "attachment": True, "size": e.size})
        return {"directories": directories, "files": files}
