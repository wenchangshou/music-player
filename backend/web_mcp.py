#!/usr/bin/env python3
"""MCP (Model Context Protocol) Streamable HTTP Server for Listening Room Web.

Exposes playback, unified search (Local / Classical / TIDAL / Qobuz / NetEase),
multi-target lossless downloading (Local Folder / WebDAV / OpenList 115 & Baidu / Samba),
storage source management, and overseas proxy management over JSON-RPC 2.0 (`/mcp`).
"""
from __future__ import annotations

import concurrent.futures
import json
from typing import TYPE_CHECKING, Any

if TYPE_CHECKING:
    from web_player_server import WebPlayerEngine

SUPPORTED_VERSIONS = ("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
DEFAULT_VERSION = "2025-06-18"
ONLINE_SOURCES = ("local", "tidal", "qobuz", "netease")


def _schema(properties: dict[str, Any], required: list[str] | None = None) -> dict[str, Any]:
    out: dict[str, Any] = {
        "type": "object",
        "properties": properties,
        "additionalProperties": False,
    }
    if required:
        out["required"] = required
    return out


def _tool_def(
    name: str,
    description: str,
    properties: dict[str, Any],
    required: list[str] | None = None,
    read_only: bool = False,
) -> dict[str, Any]:
    return {
        "name": name,
        "description": description,
        "inputSchema": _schema(properties, required),
        "annotations": {
            "readOnlyHint": read_only,
            "destructiveHint": False,
        },
    }


MCP_TOOLS: list[dict[str, Any]] = [
    _tool_def(
        "player_status",
        "读取听音室当前播放状态、正在播放曲目、队列概览、曲库统计、下载状态、存储源与流媒体登录状态。",
        {
            "include_queue": {"type": "boolean", "description": "是否返回队列列表（最多100首），默认 false"},
        },
        read_only=True,
    ),
    _tool_def(
        "player_control",
        "控制播放器：播放/暂停切换、上下首、进度跳转、音量调节、随机/循环切换、切换无损音质档位或清空队列。",
        {
            "action": {
                "type": "string",
                "enum": ["toggle", "play_index", "next", "previous", "seek", "volume", "shuffle", "repeat", "quality", "clear"],
                "description": "控制动作",
            },
            "value": {
                "type": "integer",
                "description": "参数值：play_index 为队列下标；seek 为毫秒位置；volume 为 0-100；quality 为 3(Hi-Res原盘)/0(48k稳流FLAC)/1(320k AAC)",
            },
        },
        required=["action"],
    ),
    _tool_def(
        "player_select_track",
        "立即播放、设为下一首或加入队列（支持本地/WebDAV/SMB 曲目及 TIDAL / Qobuz / 网易云 在线无损曲目）。",
        {
            "mode": {
                "type": "string",
                "enum": ["play", "next", "add"],
                "description": "play=立即播放, next=下一首播放, add=追加到队尾",
            },
            "track": {
                "type": "object",
                "description": "music_search 或 music_album_tracks 返回的单首曲目对象（至少包含 id）",
            },
            "tracks": {
                "type": "array",
                "items": {"type": "object"},
                "description": "批量播放或入队的多首曲目对象数组（可选，传入时可批量替换播放列表或入队）",
            },
            "start_index": {
                "type": "integer",
                "description": "当传入 tracks 且 mode='play' 时，从第几首开始播放（默认 0）",
            },
        },
        required=["mode"],
    ),
    _tool_def(
        "music_search",
        "在本地/云端媒体库、TIDAL、Qobuz、网易云音乐中搜索歌曲、专辑、歌单或艺人；source 传 'all' 可跨全平台并发检索。",
        {
            "source": {
                "type": "string",
                "enum": ["all", "local", "tidal", "qobuz", "netease"],
                "description": "搜索平台（all=跨全部已登录音源联合搜索）",
            },
            "kind": {
                "type": "string",
                "enum": ["TRACK", "ALBUM", "PLAYLIST", "ARTIST"],
                "description": "搜索类型：TRACK(单曲)、ALBUM(专辑)、PLAYLIST(歌单)、ARTIST(艺人)",
            },
            "query": {
                "type": "string",
                "minLength": 1,
                "maxLength": 160,
                "description": "搜索关键词（歌名、专辑名、歌手、作曲家等）",
            },
            "offset": {"type": "integer", "minimum": 0, "description": "分页偏移量，默认 0"},
        },
        required=["source", "kind", "query"],
        read_only=True,
    ),
    _tool_def(
        "music_album_tracks",
        "读取指定专辑、歌单或艺人的曲目列表（兼容 local / tidal / qobuz / netease）。",
        {
            "source": {
                "type": "string",
                "enum": list(ONLINE_SOURCES),
                "description": "音源平台",
            },
            "album_id": {
                "type": "string",
                "minLength": 1,
                "maxLength": 160,
                "description": "专辑 ID、歌单 ID 或艺人 ID（music_search 返回的 id 或 uuid）",
            },
            "kind": {
                "type": "string",
                "enum": ["ALBUM", "PLAYLIST", "ARTIST"],
                "description": "集合类型，默认 ALBUM",
            },
        },
        required=["source", "album_id"],
        read_only=True,
    ),
    _tool_def(
        "classical_hall_browse",
        "检索与浏览 4D 古典音乐馆（作曲家、作品与多版本对比、指挥/乐团/独奏家、古典唱片）。",
        {
            "query": {"type": "string", "description": "可选过滤词（如 贝多芬、卡拉扬、BWV 988）"},
            "album_key": {"type": "string", "description": "传入具体古典专辑 key 以读取完整分乐章曲目"},
        },
        read_only=True,
    ),
    _tool_def(
        "music_lyrics",
        "读取任意本地或在线曲目的 LRC 动态歌词或聆听指南。",
        {
            "track_id": {"type": "integer", "description": "曲目 ID（本地为负数，在线为正数）"},
            "guide": {"type": "boolean", "description": "是否读取 AI 导聆指南，默认 false"},
        },
        required=["track_id"],
        read_only=True,
    ),
    _tool_def(
        "music_download",
        "将 TIDAL / Qobuz / 网易云 的无损/Hi-Res 单曲、整张专辑或歌单加入后台归档下载队列，自动内嵌 1000x1000 封面与歌词，直接写入指定的本地文件夹、WebDAV（如 /115/音乐下载）或 Samba 存储源并秒级入库。",
        {
            "source": {
                "type": "string",
                "enum": ["tidal", "qobuz", "netease"],
                "description": "音源平台",
            },
            "track_ids": {
                "type": "array",
                "items": {"type": "integer"},
                "description": "要下载的单曲 ID 数组（TIDAL / Qobuz / 网易云 曲目 ID）",
            },
            "tracks": {
                "type": "array",
                "items": {"type": "object"},
                "description": "可选：直接传入搜索返回的完整曲目对象数组（网易云单曲推荐传此字段以保留完整封面与歌手元数据）",
            },
            "album_id": {
                "type": "string",
                "description": "整张专辑下载：传入专辑 ID（如 qobuz:xxx 或数字 ID）",
            },
            "playlist_id": {
                "type": "string",
                "description": "整个歌单下载：传入歌单 ID 或 UUID",
            },
            "target_source_id": {
                "type": "string",
                "description": "可选：指定落盘的目标存储源 ID（留空则使用当前默认目标源，如 src_115_music_dl 对应 /115/音乐下载）",
            },
        },
        required=["source"],
    ),
    _tool_def(
        "download_tasks",
        "查询和管理无损下载队列及默认落盘存储设置（查看进度、修改默认落盘目录/WebDAV/Samba、重试失败任务、取消、置顶、清理已完成记录）。",
        {
            "action": {
                "type": "string",
                "enum": ["list", "settings", "set_target", "retry", "cancel", "remove", "prioritize", "clear"],
                "description": "操作类型",
            },
            "job_ids": {
                "type": "array",
                "items": {"type": "string"},
                "description": "任务 ID 列表（retry 不传 job_ids 时将自动重试所有失败/已取消任务）",
            },
            "target_source_id": {
                "type": "string",
                "description": "action='set_target' 时设置默认落盘存储源 ID（可通过 storage_sources 查看所有可用 ID）",
            },
            "auto_route_classical": {
                "type": "boolean",
                "description": "action='set_target' 时设置是否将古典专辑自动分流至古典馆目录",
            },
            "parallel": {
                "type": "integer",
                "minimum": 1,
                "maximum": 4,
                "description": "action='set_target' 时设置并发下载线程数 (1-4)",
            },
            "qobuz_safe_mode": {
                "type": "string",
                "enum": ["balanced", "strict", "fast"],
                "description": "action='set_target' 时设置 Qobuz 防封策略：balanced(默认均衡防封 90首/h)、strict(严格拟人保号 45首/h)、fast(极速小批量)",
            },
            "limit": {"type": "integer", "minimum": 1, "maximum": 500, "description": "返回任务条数上限，默认 100"},
        },
        required=["action"],
    ),
    _tool_def(
        "storage_sources",
        "管理听音室挂载的存储源（支持本地文件夹 local、WebDAV 网盘 webdav、局域网 Samba smb）：查看列表、新增/修改存储目录、测试连接或触发增量扫描。",
        {
            "action": {
                "type": "string",
                "enum": ["list", "save", "test", "scan", "delete"],
                "description": "操作类型",
            },
            "id": {"type": "string", "description": "存储源 ID（修改、扫描单个源或删除时传入；新增可留空自动生成）"},
            "name": {"type": "string", "description": "save 时的显示名称（如 '115网盘 · 音乐下载' 或 'NAS 无损库'）"},
            "kind": {
                "type": "string",
                "enum": ["local", "webdav", "smb"],
                "description": "存储协议类型",
            },
            "library_type": {
                "type": "string",
                "enum": ["standard", "classical"],
                "description": "归属曲库分区：standard(标准曲库) 或 classical(古典音乐馆)",
            },
            "rate_limited": {
                "type": "boolean",
                "description": "网盘防风控模式（百度/115挂载建议 true，纯本地或局域网 NAS 可设 false）",
            },
            "config": {
                "type": "object",
                "description": "连接参数：local 传 {path}；webdav 传 {url, subpath, username, password}；smb 传 {host, port, share, subpath, username, password}",
            },
        },
        required=["action"],
    ),
    _tool_def(
        "streaming_manage",
        "管理 TIDAL / Qobuz / 网易云 账号状态与海外代理（仅 TIDAL/Qobuz 走代理，网易云与国内网盘直连）。",
        {
            "action": {
                "type": "string",
                "enum": ["status", "set_proxy", "test_proxy", "qobuz_login", "qobuz_remove", "tidal_token", "netease_cookie"],
                "description": "操作类型",
            },
            "proxy_enabled": {"type": "boolean", "description": "set_proxy / test_proxy：是否启用海外代理"},
            "proxy_url": {
                "type": "string",
                "description": "set_proxy / test_proxy：代理地址，如 http://127.0.0.1:7890 或 socks5://192.168.11.210:1082",
            },
            "credential": {
                "type": "string",
                "description": "qobuz_login 传 localuser JSON 或 token；tidal_token 传 Access Token；netease_cookie 传 MUSIC_U",
            },
            "refresh_token": {"type": "string", "description": "tidal_token 可选传入 Refresh Token 以派生 24-bit Max 令牌"},
        },
        required=["action"],
    ),
    _tool_def(
        "central_relay_manage",
        "将当前听音室无损音乐服务器接入 music.5ifly.art 多端云控中枢（查询在线状态、登录上线以同步全量曲库并支持远程搜歌/播放/下载控制，或断开连接）。",
        {
            "action": {
                "type": "string",
                "enum": ["status", "login", "disconnect"],
                "description": "操作类型",
            },
            "origin": {"type": "string", "description": "云中枢地址，默认 https://music.5ifly.art"},
            "device_name": {"type": "string", "description": "在 music.5ifly.art 设备列表中显示的名称，如 '家庭无损音乐服务器'"},
            "username": {"type": "string", "description": "login 时的 music.5ifly.art 账号用户名"},
            "password": {"type": "string", "description": "login 时的 music.5ifly.art 账号密码"},
        },
        required=["action"],
    ),
]


class WebPlayerMcpHandler:
    """Stateless JSON-RPC 2.0 MCP handler bound to WebPlayerEngine."""

    def __init__(self, engine: "WebPlayerEngine"):
        self.engine = engine

    def handle_payload(self, payload: Any) -> tuple[int, Any | None]:
        """Process decoded JSON-RPC request or batch. Returns (http_status, json_response_or_None)."""
        if isinstance(payload, list):
            if not payload:
                return 400, self._err(None, -32600, "Invalid empty batch")
            replies = []
            for item in payload:
                rep = self._handle_one(item)
                if rep is not None:
                    replies.append(rep)
            if not replies:
                return 202, None
            return 200, replies

        rep = self._handle_one(payload)
        if rep is None:
            return 202, None
        return 200, rep

    def _handle_one(self, req: Any) -> dict[str, Any] | None:
        if not isinstance(req, dict):
            return self._err(None, -32600, "Invalid Request")
        if req.get("jsonrpc") != "2.0" or not isinstance(req.get("method"), str):
            return self._err(req.get("id"), -32600, "Invalid JSON-RPC 2.0 request")

        method = req["method"]
        has_id = "id" in req and req["id"] is not None
        req_id = req.get("id")
        params = req.get("params") if isinstance(req.get("params"), dict) else {}

        # Notifications (e.g. notifications/initialized) produce 202 with no body
        if not has_id:
            return None

        if method == "initialize":
            client_ver = str(params.get("protocolVersion") or "")
            ver = client_ver if client_ver in SUPPORTED_VERSIONS else DEFAULT_VERSION
            return self._ok(
                req_id,
                {
                    "protocolVersion": ver,
                    "capabilities": {"tools": {"listChanged": False}},
                    "serverInfo": {
                        "name": "listening-room-web",
                        "title": "听音室 · 无损流媒体与多存储源中心",
                        "version": "2.0.0",
                    },
                },
            )

        if method == "ping":
            return self._ok(req_id, {})

        if method == "tools/list":
            return self._ok(req_id, {"tools": MCP_TOOLS})

        if method == "resources/list":
            return self._ok(req_id, {"resources": []})

        if method == "prompts/list":
            return self._ok(req_id, {"prompts": []})

        if method == "tools/call":
            tool_name = str(params.get("name") or "").strip()
            arguments = params.get("arguments") if isinstance(params.get("arguments"), dict) else {}
            if not tool_name:
                return self._err(req_id, -32602, "Missing tool name")
            try:
                result_obj = self._dispatch_tool(tool_name, arguments)
                return self._ok(req_id, self._tool_content(result_obj, is_error=False))
            except ValueError as ve:
                return self._err(req_id, -32602, str(ve))
            except Exception as exc:
                return self._ok(req_id, self._tool_content({"error": str(exc)}, is_error=True))

        return self._err(req_id, -32601, f"Method not found: {method}")

    def _dispatch_tool(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        eng = self.engine

        if name == "player_status":
            slim = not bool(args.get("include_queue", False))
            st = eng.build_state(slim=slim)
            st["downloadSettings"] = eng.downloads.get_settings()
            return st

        if name == "player_control":
            act = str(args.get("action") or "")
            val = args.get("value")
            if act == "toggle":
                return eng.handle_control({"op": "toggle", "slim": True})
            if act == "play_index":
                return eng.handle_control({"op": "play", "index": int(val or 0), "slim": True})
            if act in ("next", "previous", "shuffle", "repeat", "clear"):
                return eng.handle_control({"op": act, "slim": True})
            if act == "seek":
                return eng.handle_control({"op": "seek", "ms": int(val or 0), "slim": True})
            if act == "volume":
                return eng.handle_control({"op": "volume", "value": int(val if val is not None else 80), "slim": True})
            if act == "quality":
                return eng.handle_control({"op": "quality", "value": int(val if val is not None else 3), "slim": True})
            raise ValueError(f"Unsupported player_control action: {act}")

        if name == "player_select_track":
            mode = str(args.get("mode") or "play")
            tracks_arr = args.get("tracks")
            single_tr = args.get("track")
            if isinstance(tracks_arr, list) and tracks_arr:
                if mode == "play":
                    return eng.handle_control({
                        "op": "library",
                        "action": "play-list",
                        "tracks": tracks_arr,
                        "index": int(args.get("start_index", 0) or 0),
                    })
                return eng.handle_control({
                    "op": "add",
                    "tracks": tracks_arr,
                    "next": mode == "next",
                    "slim": True,
                })
            if not isinstance(single_tr, dict) or "id" not in single_tr:
                raise ValueError("必须提供包含 id 的 track 对象或 tracks 数组")
            if mode == "add":
                return eng.handle_control({"op": "add", "tracks": [single_tr], "next": False, "slim": True})
            return eng.handle_control({
                "op": "library",
                "action": "song",
                "mode": mode,
                "id": int(single_tr["id"]),
                "track": single_tr,
            })

        if name == "music_search":
            src = str(args.get("source") or "all").lower()
            kind = str(args.get("kind") or "TRACK").upper()
            query = str(args.get("query") or "").strip()
            offset = max(0, int(args.get("offset", 0) or 0))
            if not query:
                raise ValueError("query 不能为空")

            def _search_one(plat: str) -> tuple[str, dict[str, Any]]:
                if plat == "local":
                    if kind == "TRACK":
                        r = eng.handle_control({"op": "library", "action": "local", "query": query, "offset": offset})
                        return plat, {"items": r.get("tracks", []), "total": r.get("total", 0)}
                    cat = 1 if kind == "ALBUM" else (3 if kind == "ARTIST" else 0)
                    r = eng.handle_control({"op": "library", "action": "local", "category": cat, "query": query, "offset": offset})
                    items = r.get("groups", []) if cat else [{"id": p, "title": p, "source": "local"} for p in r.get("playlists", []) if query.lower() in p.lower()]
                    return plat, {"items": items, "total": len(items)}
                act = f"{plat}-search" if kind == "TRACK" else f"{plat}-collections"
                r = eng.handle_control({"op": "library", "action": act, "kind": kind, "query": query, "offset": offset})
                items = r.get("tracks") if kind == "TRACK" else r.get("collections")
                return plat, {"items": (items or [])[:25]}

            if src != "all":
                if src not in ONLINE_SOURCES:
                    raise ValueError(f"无效的 source: {src}")
                _, data = _search_one(src)
                key = "tracks" if kind == "TRACK" else "collections"
                return {"source": src, "kind": kind, key: data["items"]}

            # Parallel cross-platform search across local + logged-in cloud platforms + netease
            st = eng.hub.status_summary()
            active_plats = ["local", "netease"]
            if st.get("tidal", {}).get("loggedIn"):
                active_plats.append("tidal")
            if st.get("qobuz", {}).get("loggedIn"):
                active_plats.append("qobuz")

            results: dict[str, Any] = {}
            errors: dict[str, str] = {}
            with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
                futs = {pool.submit(_search_one, p): p for p in active_plats}
                for fut in concurrent.futures.as_completed(futs):
                    p = futs[fut]
                    try:
                        _, d = fut.result()
                        results[p] = d["items"][:15]
                    except Exception as e:
                        errors[p] = str(e)
            return {"source": "all", "kind": kind, "results": results, "errors": errors}

        if name == "music_album_tracks":
            src = str(args.get("source") or "").lower()
            aid = str(args.get("album_id") or "").strip()
            kind = str(args.get("kind") or "ALBUM").upper()
            if src not in ONLINE_SOURCES or not aid:
                raise ValueError("需要有效的 source 与 album_id")
            if src == "local":
                if kind == "PLAYLIST":
                    return eng.handle_control({"op": "library", "action": "local", "playlist": aid})
                return eng.handle_control({"op": "library", "action": "local", "category": 1, "group": aid, "limit": 500})
            return eng.handle_control({"op": "library", "action": f"{src}-collection", "kind": kind, "collection": aid})

        if name == "classical_hall_browse":
            body: dict[str, Any] = {"op": "library", "action": "classical"}
            if args.get("album_key"):
                body["albumKey"] = str(args["album_key"])
            if args.get("query"):
                body["query"] = str(args["query"])
            return eng.handle_control(body)

        if name == "music_lyrics":
            tid = int(args["track_id"])
            if args.get("guide"):
                return eng.handle_control({"op": "library", "action": "listening-guide", "id": tid})
            return eng.handle_control({"op": "library", "action": "lyrics", "id": tid})

        if name == "music_download":
            src = str(args.get("source") or "").lower()
            if src not in ("tidal", "qobuz", "netease"):
                raise ValueError("source 必须为 tidal、qobuz 或 netease")
            req_body: dict[str, Any] = {"op": "download", "source": src, "quality": "BEST"}
            if args.get("target_source_id"):
                req_body["targetSourceId"] = str(args["target_source_id"]).strip()
            if isinstance(args.get("tracks"), list) and args["tracks"]:
                if src == "netease":
                    req_body["netease"] = args["tracks"]
                else:
                    req_body["ids"] = [int(t["id"]) for t in args["tracks"] if isinstance(t, dict) and "id" in t]
            elif isinstance(args.get("track_ids"), list) and args["track_ids"]:
                tids = [int(x) for x in args["track_ids"]]
                if src == "netease":
                    # Resolve full track metadata via search/song detail if possible, or pass IDs
                    req_body["ids"] = tids
                else:
                    req_body["ids"] = tids
            elif args.get("album_id"):
                req_body["album"] = str(args["album_id"]).strip()
            elif args.get("playlist_id"):
                req_body["playlist"] = str(args["playlist_id"]).strip()
            else:
                raise ValueError("请至少提供 track_ids、tracks、album_id 或 playlist_id 之一")
            return eng.downloads.enqueue_request(req_body)

        if name == "download_tasks":
            act = str(args.get("action") or "list")
            limit = int(args.get("limit", 100) or 100)
            if act == "list":
                return eng.downloads.list_jobs(limit=limit)
            if act == "settings":
                return {"settings": eng.downloads.get_settings()}
            if act == "set_target":
                upd: dict[str, Any] = {}
                if "target_source_id" in args and args["target_source_id"]:
                    upd["targetSourceId"] = str(args["target_source_id"])
                if "auto_route_classical" in args:
                    upd["autoRouteClassical"] = bool(args["auto_route_classical"])
                if "parallel" in args:
                    upd["parallel"] = int(args["parallel"])
                if "qobuz_safe_mode" in args:
                    upd["qobuzSafeMode"] = str(args["qobuz_safe_mode"])
                return {"settings": eng.downloads.save_settings(upd)}
            job_ids = [str(x) for x in (args.get("job_ids") or [])]
            if act == "retry" and not job_ids:
                cur = eng.downloads.list_jobs(limit=500)["jobs"]
                job_ids = [j["id"] for j in cur if j.get("state") in ("failed", "cancelled")]
            return eng.downloads.handle_action({"action": act, "ids": job_ids, "limit": limit})

        if name == "storage_sources":
            act = str(args.get("action") or "list")
            if act == "list":
                return eng.handle_control({"op": "sources", "action": "list"})
            if act == "scan":
                return eng.handle_control({"op": "sources", "action": "scan", "id": str(args.get("id") or "")})
            if act == "delete":
                return eng.handle_control({"op": "sources", "action": "delete", "id": str(args.get("id") or "")})
            if act == "test":
                return eng.handle_control({
                    "op": "sources",
                    "action": "test",
                    "id": str(args.get("id") or ""),
                    "kind": str(args.get("kind") or "webdav"),
                    "config": args.get("config") or {},
                })
            if act == "save":
                return eng.handle_control({
                    "op": "sources",
                    "action": "save",
                    "id": str(args.get("id") or ""),
                    "name": str(args.get("name") or ""),
                    "kind": str(args.get("kind") or "webdav"),
                    "libraryType": str(args.get("library_type") or "standard"),
                    "rateLimited": bool(args.get("rate_limited", False)),
                    "keepPassword": True,
                    "scanNow": True,
                    "config": args.get("config") or {},
                })
            raise ValueError(f"未知 storage_sources action: {act}")

        if name == "streaming_manage":
            act = str(args.get("action") or "status")
            if act == "status":
                return eng.hub.status_summary()
            if act == "set_proxy":
                p_url = str(args.get("proxy_url") or "")
                p_en = bool(args.get("proxy_enabled", bool(p_url)))
                cfg = eng.hub.save_proxy_config(p_en, p_url)
                return {"proxy": cfg, "status": eng.hub.status_summary()}
            if act == "test_proxy":
                cur_p = eng.hub.get_proxy_config()
                p_url = str(args.get("proxy_url") if "proxy_url" in args else cur_p["url"])
                p_en = bool(args.get("proxy_enabled") if "proxy_enabled" in args else cur_p["enabled"])
                return eng.hub.test_proxy(p_url, enabled=p_en)
            if act == "qobuz_login":
                st = eng.hub.qobuz_login(user_auth_token=str(args.get("credential") or ""))
                return {
                    "status": st,
                    "addedCount": st.get("addedCount", 1),
                    "resumedDownloads": eng.downloads.on_platform_reauthenticated("qobuz"),
                }
            if act == "qobuz_remove":
                return {"status": eng.hub.qobuz_remove_account(str(args.get("credential") or "__dead__"))}
            if act == "tidal_token":
                st = eng.hub.tidal_login_token(str(args.get("credential") or ""), str(args.get("refresh_token") or ""))
                return {"status": st, "resumedDownloads": eng.downloads.on_platform_reauthenticated("tidal")}
            if act == "netease_cookie":
                res = eng.hub.netease_login_cookie(str(args.get("credential") or ""))
                res["resumedDownloads"] = eng.downloads.on_platform_reauthenticated("netease")
                return res
            raise ValueError(f"未知 streaming_manage action: {act}")

        if name == "central_relay_manage":
            act = str(args.get("action") or "status")
            if act == "status":
                return eng.handle_control({"op": "central-relay", "action": "status"})
            if act == "login":
                return eng.handle_control({
                    "op": "central-relay",
                    "action": "login",
                    "origin": str(args.get("origin") or "https://music.5ifly.art"),
                    "deviceName": str(args.get("device_name") or "家庭无损音乐服务器"),
                    "username": str(args.get("username") or ""),
                    "password": str(args.get("password") or ""),
                })
            if act == "disconnect":
                return eng.handle_control({"op": "central-relay", "action": "disconnect"})
            raise ValueError(f"未知 central_relay_manage action: {act}")

        raise ValueError(f"Unknown tool: {name}")

    @staticmethod
    def _tool_content(value: dict[str, Any], is_error: bool = False) -> dict[str, Any]:
        text = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
        return {
            "content": [{"type": "text", "text": text}],
            "structuredContent": value,
            "isError": is_error,
        }

    @staticmethod
    def _ok(req_id: Any, result: dict[str, Any]) -> dict[str, Any]:
        return {"jsonrpc": "2.0", "id": req_id, "result": result}

    @staticmethod
    def _err(req_id: Any, code: int, message: str) -> dict[str, Any]:
        return {"jsonrpc": "2.0", "id": req_id, "error": {"code": code, "message": message}}
