//! MCP (Model Context Protocol) Streamable HTTP server over JSON-RPC 2.0 at `/mcp`:
//! playback, unified search, playlist health/management/link-repair, deterministic genre
//! organization, credential-safe backup & per-batch rollback, downloads, storage sources,
//! streaming accounts, classical governance, file ops, users, archive and multi-zone control.

use crate::engine::{Engine, DEFAULT_SESSION_KEY};
use crate::sources::store::redact_json_secrets;
use crate::util::{self, ApiError, ApiResult};
use serde_json::{json, Value};
use std::sync::{Arc, LazyLock};

const SUPPORTED: &[&str] = &["2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"];
const DEFAULT_VERSION: &str = "2025-06-18";
const ONLINE: &[&str] = &["local", "tidal", "qobuz", "netease"];

const MCP_INSTRUCTIONS: &str = "\
听音室云端无损音乐中心 MCP 管理接口。\
操作规范：1) 遵循「先检查与预览，再按单个或批量执行」原则：歌单管理优先调用 playlist_manage(health/detail) 体检与 backup_rollback(export_playlists) 导出备份，再通过 preview 模式或 playlist_links(preview) 预览后传 confirm=true 执行；\
2) 流派整理优先调用 genre_manage(list / preview_synonyms / preview_set)，严禁对未知流派做自动猜测，无法判断请保持「未知」；\
3) 批量修改会自动记录变更批次(batchId)，可通过 backup_rollback(batches_list / batch_detail / rollback_preview / rollback) 审计与按批次回滚；\
4) 曲目 ID 约定：负数为本地/云端曲库索引曲目，正数为在线平台曲目；\
5) 所有 MCP 返回与日志均自动剔除凭据与令牌。";

static TOOLS: LazyLock<Vec<Value>> =
    LazyLock::new(|| serde_json::from_str(include_str!("../data/mcp_tools.json")).expect("mcp tools"));

static RESOURCES: LazyLock<Vec<Value>> = LazyLock::new(|| {
    vec![
        json!({
            "uri": "listening-room://overview",
            "name": "服务器运维总览",
            "description": "版本、运行时间、曲库与古典馆统计、活跃播放端、存储分布、下载与中枢状态（已自动脱敏，不含凭据）",
            "mimeType": "application/json",
        }),
        json!({
            "uri": "listening-room://playlists/health",
            "name": "云端歌单健康体检",
            "description": "全部歌单的保存条目数、当前可解析曲目数、失效引用数与健康状态摘要",
            "mimeType": "application/json",
        }),
        json!({
            "uri": "listening-room://genres",
            "name": "曲库流派分布",
            "description": "展示流派、原始标签变体、曲目数/专辑数及未知流派统计",
            "mimeType": "application/json",
        }),
        json!({
            "uri": "listening-room://sources",
            "name": "存储源与扫描状态",
            "description": "已挂载存储源、共享 WebDAV 连接、扫描进度与定时扫描配置（已脱敏）",
            "mimeType": "application/json",
        }),
        json!({
            "uri": "listening-room://downloads",
            "name": "无损下载设置与活跃任务",
            "description": "当前默认落盘设置、并发策略以及进行中/失败下载任务摘要",
            "mimeType": "application/json",
        }),
        json!({
            "uri": "listening-room://streaming",
            "name": "流媒体平台与代理状态",
            "description": "TIDAL / Qobuz / 网易云登录状态与海外代理配置摘要（已脱敏）",
            "mimeType": "application/json",
        }),
    ]
});

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum McpAccess {
    Admin,
    ReadOnly,
}

impl McpAccess {
    pub fn as_str(self) -> &'static str {
        match self {
            McpAccess::Admin => "admin",
            McpAccess::ReadOnly => "readonly",
        }
    }
}

pub fn tools() -> &'static [Value] {
    &TOOLS
}

pub fn resources() -> &'static [Value] {
    &RESOURCES
}

/// Tools advertised to a given access level. Read-only tokens exclude pure-mutation tools.
pub fn tools_for_access(access: McpAccess) -> Vec<Value> {
    if access == McpAccess::Admin {
        return TOOLS.clone();
    }
    const PURE_WRITE_TOOLS: &[&str] = &["player_control", "player_select_track"];
    TOOLS
        .iter()
        .filter(|t| {
            let name = t.get("name").and_then(Value::as_str).unwrap_or("");
            !PURE_WRITE_TOOLS.contains(&name)
        })
        .cloned()
        .collect()
}

/// Strictly determine whether a tool call is read-only (query/audit/preview/export only).
pub fn is_readonly_call(name: &str, a: &Value) -> bool {
    let act = util::st(a, "action").to_lowercase();
    match name {
        "player_status" | "music_search" | "music_album_tracks" => true,
        "classical_hall_browse" => matches!(act.as_str(), "" | "browse" | "insights"),
        "player_control" | "player_select_track" => false,
        "music_lyrics" => matches!(act.as_str(), "" | "read" | "candidates" | "missing" | "guide_job"),
        "music_download" => util::b(a, "preview"),
        "download_tasks" => matches!(act.as_str(), "" | "list" | "marks" | "settings"),
        "storage_sources" => matches!(act.as_str(), "" | "list" | "webdav_list" | "webdav_browse" | "auto_scan_get"),
        "streaming_manage" => matches!(act.as_str(), "" | "status"),
        "central_relay_manage" => matches!(act.as_str(), "" | "status"),
        "library_zh_names" => match act.as_str() {
            "" | "preview" | "status" | "jobs" | "issues" => true,
            "display_mode" => util::st(a, "mode").is_empty(),
            _ => false,
        },
        "playlist_links" => matches!(act.as_str(), "" | "preview"),
        "playlist_manage" => match act.as_str() {
            "" | "health" | "list" | "detail" | "links_preview" | "export" | "restore_preview" => true,
            "create" | "update_meta" | "add_tracks" | "remove_tracks" | "reorder" | "batch" => util::b(a, "preview"),
            _ => false,
        },
        "genre_manage" => matches!(act.as_str(), "" | "list" | "preview_synonyms" | "preview_set"),
        "backup_rollback" => matches!(
            act.as_str(),
            "" | "export_playlists"
                | "restore_playlists_preview"
                | "export_backup"
                | "batches_list"
                | "batch_detail"
                | "rollback_preview"
        ),
        "server_admin" => match act.as_str() {
            "" | "overview" | "storage" | "runtime" | "logs" | "ai_config_get" | "backup_export" => true,
            "cache_pins" => matches!(util::st(a, "op").to_lowercase().as_str(), "" | "list"),
            "alert_webhook" => matches!(util::st(a, "op").to_lowercase().as_str(), "" | "get"),
            _ => false,
        },
        "library_tracks" => match act.as_str() {
            "" | "stats" | "list" | "album_versions" => true,
            "tags" => matches!(util::st(a, "sub_op").to_lowercase().as_str(), "" | "all" | "get"),
            _ => false,
        },
        "library_governance" => matches!(
            act.as_str(),
            "" | "health_scan" | "albums_audit" | "cover_search" | "artist_merges" | "rules_get" | "batch_enrich_status"
        ),
        "classical_manage" => matches!(
            act.as_str(),
            "" | "audit" | "suggest_fixes" | "directory_preview" | "physical_sources" | "physical_status"
        ),
        "classical_guide_manage" => match act.as_str() {
            "" | "list" | "get" | "preview" => true,
            "rollback" => util::b(a, "preview"),
            _ => false,
        },
        "files_manage" => matches!(act.as_str(), "" | "roots" | "browse" | "list_dirs"),
        "users_manage" => matches!(act.as_str(), "" | "list"),
        "archive_manage" => matches!(act.as_str(), "" | "status"),
        "playback_devices" => matches!(
            act.as_str(),
            "" | "zones_list"
                | "dlna_discover"
                | "dlna_status"
                | "share_list"
                | "listening_stats"
                | "listening_history"
                | "release_radar"
        ),
        _ => false,
    }
}

fn ok(id: &Value, result: Value) -> Value {
    json!({"jsonrpc": "2.0", "id": id, "result": result})
}

fn err(id: &Value, code: i64, message: &str) -> Value {
    json!({"jsonrpc": "2.0", "id": id, "error": {"code": code, "message": message}})
}

fn tool_content(v: Value, is_error: bool) -> Value {
    json!({"content": [{"type": "text", "text": util::to_json(&v)}], "structuredContent": v, "isError": is_error})
}

/// Returns (http status, optional JSON body) with full admin MCP access.
pub fn handle_payload(eng: &Arc<Engine>, payload: &Value) -> (u16, Option<Value>) {
    handle_payload_with_access(eng, payload, McpAccess::Admin)
}

/// Returns (http status, optional JSON body) enforcing the caller's MCP access tier.
pub fn handle_payload_with_access(eng: &Arc<Engine>, payload: &Value, access: McpAccess) -> (u16, Option<Value>) {
    if let Value::Array(items) = payload {
        if items.is_empty() {
            return (400, Some(err(&Value::Null, -32600, "Invalid empty batch")));
        }
        let replies: Vec<Value> = items.iter().filter_map(|i| handle_one(eng, i, access)).collect();
        return if replies.is_empty() { (202, None) } else { (200, Some(Value::Array(replies))) };
    }
    match handle_one(eng, payload, access) {
        Some(r) => (200, Some(r)),
        None => (202, None),
    }
}

enum ToolErr {
    Invalid(String),
    Failed(String),
}

impl From<ApiError> for ToolErr {
    fn from(e: ApiError) -> Self {
        ToolErr::Failed(e.message)
    }
}

fn sanitized_overview(eng: &Arc<Engine>) -> Value {
    let mut ov = eng.build_admin_overview("MCP");
    if let Some(mcp) = ov.get_mut("mcp").and_then(Value::as_object_mut) {
        mcp.remove("token");
        mcp.remove("readonlyToken");
        mcp.insert("configured".into(), json!(true));
    }
    redact_json_secrets(&mut ov);
    ov
}

fn read_resource(eng: &Arc<Engine>, uri: &str) -> Result<Value, ToolErr> {
    let data = match uri {
        "listening-room://overview" => sanitized_overview(eng),
        "listening-room://playlists/health" => eng.store.playlist_health_list(false, "", 0, 200),
        "listening-room://genres" => eng.store.genre_list("", "", "", 0, 200),
        "listening-room://sources" => {
            let mut v = json!({
                "sources": eng.store.list_sources(true),
                "webdavConnections": eng.store.list_webdav_connections(true),
                "scan": eng.store.scan_snapshot(),
                "autoScan": eng.auto_scan_config(),
            });
            redact_json_secrets(&mut v);
            v
        }
        "listening-room://downloads" => json!({
            "settings": eng.downloads.get_settings(),
            "active": eng.downloads.list_jobs_in(100, "active"),
            "failed": eng.downloads.list_jobs_in(100, "failed"),
        }),
        "listening-room://streaming" => {
            let mut st = eng.hub.status_summary();
            redact_json_secrets(&mut st);
            st
        }
        _ => return Err(ToolErr::Invalid(format!("Unknown resource URI: {uri}"))),
    };
    Ok(json!({
        "contents": [{
            "uri": uri,
            "mimeType": "application/json",
            "text": util::to_json(&data),
        }]
    }))
}

fn handle_one(eng: &Arc<Engine>, req: &Value, access: McpAccess) -> Option<Value> {
    if !req.is_object() {
        return Some(err(&Value::Null, -32600, "Invalid Request"));
    }
    let id = req.get("id").cloned().unwrap_or(Value::Null);
    if req.get("jsonrpc").and_then(Value::as_str) != Some("2.0") || !req.get("method").map(Value::is_string).unwrap_or(false) {
        return Some(err(&id, -32600, "Invalid JSON-RPC 2.0 request"));
    }
    if id.is_null() {
        return None;
    }
    let method = req["method"].as_str().unwrap_or("");
    let params = req.get("params").filter(|p| p.is_object()).cloned().unwrap_or(json!({}));
    Some(match method {
        "initialize" => {
            let cv = util::s(&params, "protocolVersion");
            let ver = if SUPPORTED.contains(&cv.as_str()) { cv } else { DEFAULT_VERSION.to_string() };
            let instr = match access {
                McpAccess::Admin => MCP_INSTRUCTIONS.to_string(),
                McpAccess::ReadOnly => format!("【当前为只读 MCP Token：仅允许查询、体检、预览与脱敏导出，禁止一切写操作】\n{MCP_INSTRUCTIONS}"),
            };
            ok(&id, json!({
                "protocolVersion": ver,
                "capabilities": {
                    "tools": {"listChanged": false},
                    "resources": {"subscribe": false, "listChanged": false},
                },
                "serverInfo": {
                    "name": "listening-room-web",
                    "title": "听音室 · 无损流媒体与多存储源中心",
                    "version": crate::BUILD_VERSION,
                },
                "instructions": instr,
            }))
        }
        "ping" => ok(&id, json!({})),
        "tools/list" => ok(&id, json!({"tools": tools_for_access(access)})),
        "resources/list" => ok(&id, json!({"resources": *RESOURCES})),
        "resources/read" => {
            let uri = util::st(&params, "uri");
            if uri.is_empty() {
                return Some(err(&id, -32602, "Missing resource uri"));
            }
            match read_resource(eng, &uri) {
                Ok(v) => ok(&id, v),
                Err(ToolErr::Invalid(m)) => err(&id, -32602, &m),
                Err(ToolErr::Failed(m)) => err(&id, -32000, &m),
            }
        }
        "prompts/list" => ok(&id, json!({"prompts": []})),
        "tools/call" => {
            let name = util::st(&params, "name");
            let args = params.get("arguments").filter(|a| a.is_object()).cloned().unwrap_or(json!({}));
            if name.is_empty() {
                return Some(err(&id, -32602, "Missing tool name"));
            }
            if access == McpAccess::ReadOnly && !is_readonly_call(&name, &args) {
                return Some(err(&id, -32003, "只读 MCP Token 无权执行写操作（仅允许查询、体检、预览与脱敏导出）"));
            }
            match dispatch(eng, &name, &args) {
                Ok(v) => ok(&id, tool_content(v, false)),
                Err(ToolErr::Invalid(m)) => err(&id, -32602, &m),
                Err(ToolErr::Failed(m)) => ok(&id, tool_content(json!({"error": m}), true)),
            }
        }
        m => err(&id, -32601, &format!("Method not found: {m}")),
    })
}

fn ctl(eng: &Arc<Engine>, body: Value) -> Result<Value, ToolErr> {
    Ok(eng.handle_control(&body, DEFAULT_SESSION_KEY, "MCP", true, None)?)
}

fn ctl_user(eng: &Arc<Engine>, body: Value, username: &str) -> Result<Value, ToolErr> {
    let u = if username.trim().is_empty() { "MCP" } else { username.trim() };
    Ok(eng.handle_control(&body, DEFAULT_SESSION_KEY, u, true, None)?)
}

fn adm(eng: &Arc<Engine>, body: Value) -> Result<Value, ToolErr> {
    Ok(eng.handle_admin_action(&body, "MCP")?)
}

fn collect_playlist_scope(a: &Value) -> Option<Vec<String>> {
    let mut out: Vec<String> = Vec::new();
    let single = util::st(a, "name");
    if !single.is_empty() {
        out.push(single);
    }
    for v in util::as_arr(a.get("playlists")) {
        let s = util::py_str(v).trim().to_string();
        if !s.is_empty() && !out.contains(&s) {
            out.push(s);
        }
    }
    if out.is_empty() { None } else { Some(out) }
}

fn dispatch(eng: &Arc<Engine>, name: &str, a: &Value) -> Result<Value, ToolErr> {
    let inv = |m: String| ToolErr::Invalid(m);
    match name {
        "player_status" => {
            let mut st = eng.build_state(!util::b(a, "include_queue"), DEFAULT_SESSION_KEY, "");
            st["downloadSettings"] = eng.downloads.get_settings();
            Ok(st)
        }
        "player_control" => {
            let act = util::s(a, "action");
            let val = a.get("value").cloned().unwrap_or(Value::Null);
            let n = |d: i64| if val.is_null() { d } else { util::py_int(&val, d) };
            match act.as_str() {
                "toggle" => ctl(eng, json!({"op": "toggle", "slim": true})),
                "play_index" => ctl(eng, json!({"op": "play", "index": util::py_int(&val, 0), "slim": true})),
                "next" | "previous" | "shuffle" | "repeat" | "clear" => ctl(eng, json!({"op": act, "slim": true})),
                "auto_dj" => ctl(eng, json!({"op": "auto-dj", "slim": true})),
                "seek" => ctl(eng, json!({"op": "seek", "ms": util::py_int(&val, 0), "slim": true})),
                "volume" => ctl(eng, json!({"op": "volume", "value": n(80), "slim": true})),
                "quality" => ctl(eng, json!({"op": "quality", "value": n(3), "slim": true})),
                "remove" => ctl(eng, json!({"op": "remove", "index": util::py_int(&val, -1), "slim": true})),
                "move" => ctl(eng, json!({"op": "move", "from": util::i(a, "from", -1), "to": util::i(a, "to", -1), "slim": true})),
                _ => Err(inv(format!("Unsupported player_control action: {act}"))),
            }
        }
        "player_select_track" => {
            let mode = util::or(util::s(a, "mode"), "play");
            if let Some(Value::Array(tracks)) = a.get("tracks").filter(|t| util::truthy(t)) {
                if mode == "play" {
                    return ctl(eng, json!({"op": "library", "action": "play-list", "tracks": tracks, "index": util::i(a, "start_index", 0)}));
                }
                return ctl(eng, json!({"op": "add", "tracks": tracks, "next": mode == "next", "slim": true}));
            }
            let Some(single) = a.get("track").filter(|t| t.get("id").is_some()) else {
                return Err(inv("必须提供包含 id 的 track 对象或 tracks 数组".into()));
            };
            if mode == "add" {
                return ctl(eng, json!({"op": "add", "tracks": [single], "next": false, "slim": true}));
            }
            ctl(eng, json!({"op": "library", "action": "song", "mode": mode, "id": util::py_int(&single["id"], 0), "track": single}))
        }
        "music_search" => {
            let src = util::or(util::s(a, "source"), "all").to_lowercase();
            let kind = util::or(util::s(a, "kind"), "TRACK").to_uppercase();
            let query = util::st(a, "query");
            let offset = util::i(a, "offset", 0).max(0);
            let include_classical = a.get("include_classical").map(util::truthy).unwrap_or(true);
            let single_limit = util::i(a, "limit", 25).clamp(1, 100) as usize;
            let all_limit = util::i(a, "limit", 15).clamp(1, 100) as usize;
            if query.is_empty() {
                return Err(inv("query 不能为空".into()));
            }
            let dict_pairs = eng.store.zh_dict_pairs();
            let one = |plat: &str| -> Result<Vec<Value>, ToolErr> {
                if plat == "local" {
                    if kind == "TRACK" {
                        let r = ctl(eng, json!({"op": "library", "action": "local", "query": query, "offset": offset, "limit": single_limit, "includeClassical": include_classical}))?;
                        let mut hits = util::as_arr(r.get("tracks")).to_vec();
                        if hits.is_empty() && offset == 0 {
                            if let Ok(qs) = ctl(eng, json!({"op": "library", "action": "quick-search", "query": query})) {
                                hits = util::as_arr(qs.get("tracks")).to_vec();
                                if hits.is_empty() {
                                    hits = util::as_arr(qs.get("lyrics")).to_vec();
                                }
                            }
                        }
                        return Ok(hits.into_iter().take(single_limit).collect());
                    }
                    let cat = match kind.as_str() {
                        "ALBUM" => 1,
                        "ARTIST" => 3,
                        _ => 0,
                    };
                    let r = ctl(eng, json!({"op": "library", "action": "local", "category": cat, "query": query, "offset": offset, "limit": single_limit, "includeClassical": include_classical}))?;
                    return Ok(if cat != 0 {
                        let mut groups = util::as_arr(r.get("groups")).to_vec();
                        if groups.is_empty() && offset == 0 {
                            if let Ok(qs) = ctl(eng, json!({"op": "library", "action": "quick-search", "query": query})) {
                                let qs_key = if cat == 1 { "albums" } else { "artists" };
                                groups = util::as_arr(qs.get(qs_key)).to_vec();
                            }
                        }
                        groups.into_iter().take(single_limit).collect()
                    } else {
                        let bq = crate::text::BroadQuery::parse(&query, &dict_pairs);
                        util::as_arr(r.get("playlists"))
                            .iter()
                            .filter(|p| {
                                let pn = crate::text::search_norm(&util::py_str(p));
                                let pc: String = pn.chars().filter(|c| !c.is_whitespace()).collect();
                                bq.matches_strict(&pn, &pc) || bq.broad_score(&pn, &pc) > 0
                            })
                            .map(|p| json!({"id": p, "title": p, "source": "local"}))
                            .take(single_limit)
                            .collect()
                    });
                }
                let act = if kind == "TRACK" { format!("{plat}-search") } else { format!("{plat}-collections") };
                let r = ctl(eng, json!({"op": "library", "action": act, "kind": kind, "query": query, "offset": offset}))?;
                let items = if kind == "TRACK" { r.get("tracks") } else { r.get("collections") };
                let mut out: Vec<Value> = util::as_arr(items).iter().take(single_limit).cloned().collect();
                if out.is_empty() && offset == 0 {
                    if let Some(alt_q) = crate::text::alternate_script_query(&query, plat != "netease", &dict_pairs) {
                        if let Ok(r2) = ctl(eng, json!({"op": "library", "action": act, "kind": kind, "query": alt_q, "offset": 0})) {
                            let items2 = if kind == "TRACK" { r2.get("tracks") } else { r2.get("collections") };
                            out = util::as_arr(items2).iter().take(single_limit).cloned().collect();
                        }
                    }
                }
                Ok(out)
            };
            if src != "all" {
                if !ONLINE.contains(&src.as_str()) {
                    return Err(inv(format!("无效的 source: {src}")));
                }
                let items = one(&src)?;
                let key = if kind == "TRACK" { "tracks" } else { "collections" };
                let mut out = json!({"source": src, "kind": kind});
                out[key] = Value::Array(items);
                return Ok(out);
            }
            let st = eng.hub.status_summary();
            let mut plats = vec!["local", "netease"];
            if util::b(&st["tidal"], "loggedIn") {
                plats.push("tidal");
            }
            if util::b(&st["qobuz"], "loggedIn") {
                plats.push("qobuz");
            }
            let results: Vec<(&str, Result<Vec<Value>, ToolErr>)> = std::thread::scope(|s| {
                let hs: Vec<_> = plats.iter().map(|p| (*p, s.spawn(|| one(p)))).collect();
                hs.into_iter().map(|(p, h)| (p, h.join().unwrap_or_else(|_| Err(ToolErr::Failed("panic".into()))))).collect()
            });
            let (mut res, mut errs) = (serde_json::Map::new(), serde_json::Map::new());
            for (p, r) in results {
                match r {
                    Ok(items) => {
                        res.insert(p.into(), Value::Array(items.into_iter().take(all_limit).collect()));
                    }
                    Err(ToolErr::Invalid(m) | ToolErr::Failed(m)) => {
                        errs.insert(p.into(), json!(m));
                    }
                }
            }
            Ok(json!({"source": "all", "kind": kind, "results": res, "errors": errs}))
        }
        "playlist_links" => {
            let scope = collect_playlist_scope(a);
            match util::or(util::s(a, "action"), "preview").as_str() {
                "preview" => Ok(eng.store.repair_playlist_links_scoped(scope.as_deref(), false, "MCP")?),
                "repair" | "apply" if util::b(a, "confirm") => {
                    let res = eng.store.repair_playlist_links_scoped(scope.as_deref(), true, "MCP")?;
                    let relinked = util::i(&res, "relinked", 0);
                    let bid = util::st(&res, "batchId");
                    if relinked > 0 {
                        eng.logs.add("INFO", "playlists", &format!("MCP 修复歌单失效引用 {relinked} 首 (batch={bid})"), "MCP");
                    }
                    Ok(res)
                }
                "repair" | "apply" => Err(inv("执行修复需要 confirm=true".into())),
                _ => Err(inv("action 必须为 preview、apply 或 repair".into())),
            }
        }
        "music_album_tracks" => {
            let src = util::s(a, "source").to_lowercase();
            let aid = util::st(a, "album_id");
            let kind = util::or(util::s(a, "kind"), "ALBUM").to_uppercase();
            let offset = util::i(a, "offset", 0).max(0);
            let limit = util::i(a, "limit", 500).clamp(1, 500);
            if !ONLINE.contains(&src.as_str()) || aid.is_empty() {
                return Err(inv("需要有效的 source 与 album_id".into()));
            }
            if src == "local" {
                if kind == "PLAYLIST" {
                    return ctl(eng, json!({"op": "library", "action": "local", "playlist": aid, "offset": offset, "limit": limit, "includeClassical": true}));
                }
                if kind == "ARTIST" || kind == "ARTIST_ALBUMS" {
                    let res = ctl(eng, json!({"op": "library", "action": "local", "category": 3, "group": aid, "offset": offset, "limit": limit, "includeClassical": true}))?;
                    if util::as_arr(res.get("tracks")).is_empty() {
                        return ctl(eng, json!({"op": "library", "action": "local", "artist": aid, "offset": offset, "limit": limit, "includeClassical": true}));
                    }
                    return Ok(res);
                }
                return ctl(eng, json!({"op": "library", "action": "local", "category": 1, "group": aid, "offset": offset, "limit": limit, "includeClassical": true}));
            }
            if kind == "ARTIST_ALBUMS" {
                return ctl(eng, json!({"op": "library", "action": format!("{src}-artist-albums"), "collection": aid, "offset": offset}));
            }
            ctl(eng, json!({"op": "library", "action": format!("{src}-collection"), "kind": kind, "collection": aid, "offset": offset}))
        }
        "classical_hall_browse" => {
            let act = util::or(util::st(a, "action"), "browse").to_lowercase();
            match act.as_str() {
                "insights" => ctl(eng, json!({"op": "library", "action": "classical-insights"})),
                "set_preferred" => {
                    let wk = util::st(a, "work_key");
                    if wk.is_empty() {
                        return Err(inv("set_preferred 必须提供 work_key".into()));
                    }
                    ctl(eng, json!({
                        "op": "library",
                        "action": "classical-prefer",
                        "workKey": wk,
                        "recordingKey": util::st(a, "recording_key"),
                        "albumKey": util::st(a, "album_key"),
                    }))
                }
                "set_note" => {
                    let wk = util::st(a, "work_key");
                    let rk = util::or(util::st(a, "recording_key"), &util::st(a, "album_key"));
                    if wk.is_empty() || rk.is_empty() {
                        return Err(inv("set_note 必须提供 work_key 和 recording_key（或 album_key）".into()));
                    }
                    ctl(eng, json!({
                        "op": "library",
                        "action": "classical-recording-note",
                        "workKey": wk,
                        "recordingKey": rk,
                        "note": util::s(a, "note"),
                        "rating": util::i(a, "rating", 0),
                    }))
                }
                "browse" => {
                    let mut body = json!({
                        "op": "library",
                        "action": "classical",
                        "compact": a.get("compact").map(util::truthy).unwrap_or(true),
                    });
                    for (src_k, dst_k) in [
                        ("tab", "tab"),
                        ("query", "query"),
                        ("composer_key", "composerKey"),
                        ("performer_key", "performerKey"),
                        ("work_key", "workKey"),
                        ("album_key", "albumKey"),
                        ("era", "era"),
                        ("form", "form"),
                        ("label", "label"),
                    ] {
                        if util::b(a, src_k) {
                            body[dst_k] = json!(util::s(a, src_k));
                        }
                    }
                    if util::b(a, "hi_res") { body["hiRes"] = json!(true); }
                    if util::b(a, "multi_only") { body["multiOnly"] = json!(true); }
                    if util::b(a, "include_recordings") { body["includeRecordings"] = json!(true); }
                    ctl(eng, body)
                }
                other => Err(inv(format!("未知 classical_hall_browse action: {other}"))),
            }
        }
        "music_lyrics" => {
            let act = util::or(util::st(a, "action"), "read").to_lowercase();
            match act.as_str() {
                "missing" => ctl(eng, json!({
                    "op": "library",
                    "action": "lyrics-missing",
                    "query": util::s(a, "query"),
                    "offset": util::i(a, "offset", 0).max(0),
                    "limit": util::i(a, "limit", 50).clamp(1, 200),
                })),
                "guide_job" => {
                    let jid = util::st(a, "job_id");
                    if jid.is_empty() {
                        return Err(inv("guide_job 必须提供 job_id".into()));
                    }
                    ctl(eng, json!({"op": "library", "action": "listening-guide", "job": jid}))
                }
                _ => {
                    let tid = a.get("track_id").map(|v| util::py_int(v, 0)).filter(|&v| v != 0)
                        .ok_or_else(|| ToolErr::Invalid("必须提供非零 track_id".into()))?;
                    match act.as_str() {
                        "read" => {
                            if util::b(a, "guide") {
                                ctl(eng, json!({"op": "library", "action": "listening-guide", "id": tid}))
                            } else {
                                ctl(eng, json!({"op": "library", "action": "lyrics", "id": tid}))
                            }
                        }
                        "generate_guide" => ctl(eng, json!({"op": "library", "action": "listening-guide", "id": tid, "generate": true})),
                        "translate" => ctl(eng, json!({
                            "op": "library",
                            "action": "lyrics-translate",
                            "id": tid,
                            "lyrics": util::s(a, "lyrics"),
                            "force": util::b(a, "force"),
                        })),
                        "save" => {
                            let lyr = util::st(a, "lyrics");
                            if lyr.is_empty() {
                                return Err(inv("save 必须提供 lyrics 内容".into()));
                            }
                            ctl(eng, json!({"op": "library", "action": "lyrics-save", "id": tid, "lyrics": lyr}))
                        }
                        "candidates" => ctl(eng, json!({
                            "op": "library",
                            "action": "lyrics-candidates",
                            "id": tid,
                            "query": util::s(a, "query"),
                            "auto": util::st(a, "query").is_empty(),
                        })),
                        other => Err(inv(format!("未知 music_lyrics action: {other}"))),
                    }
                }
            }
        }
        "music_download" => {
            let src = util::s(a, "source").to_lowercase();
            if !["tidal", "qobuz", "netease"].contains(&src.as_str()) {
                return Err(inv("source 必须为 tidal、qobuz 或 netease".into()));
            }
            let quality = util::or(util::st(a, "quality"), "BEST");
            let mut body = json!({"op": "download", "source": src, "quality": quality});
            if util::b(a, "target_source_id") {
                body["targetSourceId"] = json!(util::st(a, "target_source_id"));
            }
            match (
                a.get("tracks").filter(|t| util::truthy(t)),
                a.get("track_ids").filter(|t| util::truthy(t)),
                a.get("album_ids").filter(|t| util::truthy(t)),
            ) {
                (Some(Value::Array(tracks)), _, _) => {
                    if src == "netease" {
                        body["netease"] = json!(tracks);
                    } else {
                        body["ids"] = json!(tracks.iter().filter(|t| t.get("id").is_some()).map(|t| util::py_int(&t["id"], 0)).collect::<Vec<_>>());
                    }
                }
                (_, Some(Value::Array(ids)), _) => body["ids"] = json!(ids.iter().map(|x| util::py_int(x, 0)).collect::<Vec<_>>()),
                (_, _, Some(Value::Array(albs))) => body["albums"] = json!(albs),
                _ if util::b(a, "album_id") => body["album"] = json!(util::st(a, "album_id")),
                _ if util::b(a, "playlist_id") => body["playlist"] = json!(util::st(a, "playlist_id")),
                _ => return Err(inv("请至少提供 track_ids、tracks、album_id、album_ids 或 playlist_id 之一".into())),
            }
            if util::b(a, "preview") {
                body["action"] = json!("preview");
                return Ok(eng.downloads.handle_action(&body)?);
            }
            Ok(eng.downloads.enqueue_request(&body)?)
        }
        "download_tasks" => {
            let act = util::or(util::s(a, "action"), "list");
            let limit = util::i(a, "limit", 100);
            match act.as_str() {
                "list" => {
                    let group_raw = util::st(a, "group");
                    let group = match group_raw.as_str() {
                        g @ ("active" | "complete" | "failed") => g,
                        _ => "",
                    };
                    Ok(eng.downloads.list_jobs_in(limit, group))
                }
                "marks" => Ok(eng.downloads.handle_action(&json!({"action": "marks"}))?),
                "settings" => Ok(json!({"settings": eng.downloads.get_settings()})),
                "set_target" => {
                    let mut upd = json!({});
                    if util::b(a, "target_source_id") {
                        upd["targetSourceId"] = json!(util::s(a, "target_source_id"));
                    }
                    if a.get("auto_route_classical").is_some() {
                        upd["autoRouteClassical"] = json!(util::b(a, "auto_route_classical"));
                    }
                    if a.get("parallel").is_some() {
                        upd["parallel"] = json!(util::py_int(&a["parallel"], 2));
                    }
                    if a.get("qobuz_safe_mode").is_some() {
                        upd["qobuzSafeMode"] = json!(util::s(a, "qobuz_safe_mode"));
                    }
                    Ok(json!({"settings": eng.downloads.save_settings(&upd)}))
                }
                _ => {
                    let mut ids: Vec<String> = util::as_arr(a.get("job_ids")).iter().map(util::py_str).collect();
                    if act == "retry" && ids.is_empty() {
                        ids = util::as_arr(eng.downloads.list_jobs(500).get("jobs"))
                            .iter()
                            .filter(|j| ["failed", "cancelled"].contains(&util::s(j, "state").as_str()))
                            .map(|j| util::s(j, "id"))
                            .collect();
                    }
                    Ok(eng.downloads.handle_action(&json!({"action": act, "ids": ids, "limit": limit}))?)
                }
            }
        }
        "storage_sources" => {
            let act = util::or(util::s(a, "action"), "list");
            match act.as_str() {
                "list" => ctl(eng, json!({"op": "sources", "action": "list"})),
                "enable" => ctl(eng, json!({"op": "sources", "action": "enable", "id": util::s(a, "id")})),
                "disable" => ctl(eng, json!({"op": "sources", "action": "disable", "id": util::s(a, "id")})),
                "scan" => ctl(eng, json!({"op": "sources", "action": "scan", "id": util::s(a, "id"), "full": util::b(a, "full")})),
                "refresh_paths" => ctl(eng, json!({
                    "op": "sources",
                    "action": "refresh_paths",
                    "id": util::s(a, "id"),
                    "paths": a.get("paths").cloned().unwrap_or(json!([])),
                    "trackIds": a.get("track_ids").cloned().unwrap_or(json!([])),
                    "probeTags": a.get("probe_tags").map(util::truthy).unwrap_or(true),
                })),
                "refresh_openlist" => adm(eng, json!({"action": "source-refresh-openlist", "sourceId": util::s(a, "id")})),
                "delete" => ctl(eng, json!({"op": "sources", "action": "delete", "id": util::s(a, "id")})),
                "webdav_list" => ctl(eng, json!({"op": "sources", "action": "webdav-list"})),
                "webdav_test" => {
                    let cfg = a.get("config").filter(|c| c.is_object()).cloned().unwrap_or(json!({}));
                    ctl(eng, json!({
                        "op": "sources",
                        "action": "webdav-test",
                        "id": util::s(a, "id"),
                        "url": util::or(util::s(a, "url"), &util::s(&cfg, "url")),
                        "username": util::or(util::s(a, "username"), &util::s(&cfg, "username")),
                        "password": util::or(util::s(a, "password"), &util::s(&cfg, "password")),
                    }))
                }
                "webdav_save" => {
                    let cfg = a.get("config").filter(|c| c.is_object()).cloned().unwrap_or(json!({}));
                    ctl(eng, json!({
                        "op": "sources",
                        "action": "webdav-save",
                        "id": util::s(a, "id"),
                        "name": util::s(a, "name"),
                        "url": util::or(util::s(a, "url"), &util::s(&cfg, "url")),
                        "username": util::or(util::s(a, "username"), &util::s(&cfg, "username")),
                        "password": util::or(util::s(a, "password"), &util::s(&cfg, "password")),
                        "direct302": a.get("direct302").or_else(|| cfg.get("direct302")).map(util::truthy).unwrap_or(true),
                        "rateLimited": a.get("rate_limited").map(util::truthy).unwrap_or(true),
                        "notes": util::s(a, "notes"),
                        "keepPassword": true,
                    }))
                }
                "webdav_delete" => ctl(eng, json!({"op": "sources", "action": "webdav-delete", "id": util::s(a, "id")})),
                "webdav_browse" => ctl(eng, json!({"op": "sources", "action": "webdav-browse", "id": util::s(a, "id"), "path": util::s(a, "path")})),
                "test" => ctl(eng, json!({"op": "sources", "action": "test", "id": util::s(a, "id"), "kind": util::or(util::s(a, "kind"), "webdav"), "config": a.get("config").filter(|c| util::truthy(c)).cloned().unwrap_or(json!({}))})),
                "save" => ctl(eng, json!({
                    "op": "sources", "action": "save", "id": util::s(a, "id"), "name": util::s(a, "name"),
                    "kind": util::or(util::s(a, "kind"), "webdav"), "libraryType": util::or(util::s(a, "library_type"), "standard"),
                    "rateLimited": util::b(a, "rate_limited"), "keepPassword": true,
                    "scanNow": a.get("scan_now").map(util::truthy).unwrap_or(true),
                    "config": a.get("config").filter(|c| util::truthy(c)).cloned().unwrap_or(json!({})),
                })),
                "auto_scan_get" => adm(eng, json!({"action": "auto-scan-get"})),
                "auto_scan_save" => {
                    let mut body = json!({"action": "auto-scan-save"});
                    if a.get("enabled").is_some() { body["enabled"] = json!(util::b(a, "enabled")); }
                    if a.get("interval_minutes").is_some() { body["intervalMinutes"] = json!(util::i(a, "interval_minutes", 60)); }
                    if a.get("refresh_openlist").is_some() { body["refreshOpenlist"] = json!(util::b(a, "refresh_openlist")); }
                    if a.get("watch_enabled").is_some() { body["watchEnabled"] = json!(util::b(a, "watch_enabled")); }
                    if let Some(sids) = a.get("source_ids") { body["sourceIds"] = sids.clone(); }
                    adm(eng, body)
                }
                "auto_scan_run" => {
                    let mut body = json!({
                        "action": "auto-scan-run-now",
                        "refreshOpenlist": a.get("refresh_openlist").map(util::truthy).unwrap_or(true),
                    });
                    if let Some(sids) = a.get("source_ids") { body["sourceIds"] = sids.clone(); }
                    adm(eng, body)
                }
                _ => Err(inv(format!("未知 storage_sources action: {act}"))),
            }
        }
        "streaming_manage" => {
            let hub = &eng.hub;
            let act = util::or(util::s(a, "action"), "status");
            let mut out = match act.as_str() {
                "status" => hub.status_summary(),
                "set_proxy" => {
                    let url = util::s(a, "proxy_url");
                    let en = a.get("proxy_enabled").map(util::truthy).unwrap_or(!url.is_empty());
                    let cfg = hub.save_proxy_config(en, &url, a.get("scopes"))?;
                    json!({"proxy": cfg, "status": hub.status_summary()})
                }
                "test_proxy" => {
                    let cur = hub.get_proxy_config();
                    let url = if a.get("proxy_url").is_some() { util::py_str(&a["proxy_url"]) } else { util::s(&cur, "url") };
                    let en = if a.get("proxy_enabled").is_some() { util::b(a, "proxy_enabled") } else { util::b(&cur, "enabled") };
                    hub.test_proxy(&url, en, a.get("scopes"))?
                }
                "qobuz_login" => {
                    let st = hub.qobuz_login(&util::s(a, "email"), &util::s(a, "password"), &util::s(a, "credential"), &util::s(a, "user_id"))?;
                    json!({"status": st, "addedCount": st.get("addedCount").cloned().unwrap_or(json!(1)), "resumedDownloads": eng.downloads.on_platform_reauthenticated("qobuz")})
                }
                "qobuz_oauth_url" => hub.qobuz_oauth_url()?,
                "qobuz_remove" => json!({"status": hub.qobuz_remove_account(&util::or(util::s(a, "credential"), "__dead__"))}),
                "qobuz_logout" => json!({"status": hub.qobuz_logout()}),
                "tidal_token" => {
                    let st = hub.tidal_login_token(&util::s(a, "credential"), &util::s(a, "refresh_token"))?;
                    json!({"status": st, "resumedDownloads": eng.downloads.on_platform_reauthenticated("tidal")})
                }
                "tidal_device_start" => hub.tidal_device_start()?,
                "tidal_device_poll" => {
                    let mut r = hub.tidal_device_poll()?;
                    if !util::b(&r, "pending") {
                        r["resumedDownloads"] = json!(eng.downloads.on_platform_reauthenticated("tidal"));
                    }
                    r
                }
                "tidal_logout" => json!({"status": hub.tidal_logout()}),
                "netease_cookie" => {
                    let mut r = hub.netease_login_cookie(&util::s(a, "credential"))?;
                    r["resumedDownloads"] = json!(eng.downloads.on_platform_reauthenticated("netease"));
                    r
                }
                "netease_qr_start" => hub.netease_qr_start()?,
                "netease_qr_poll" => {
                    let mut r = hub.netease_qr_poll()?;
                    if !util::b(&r, "pending") {
                        r["resumedDownloads"] = json!(eng.downloads.on_platform_reauthenticated("netease"));
                    }
                    r
                }
                "netease_logout" => json!({"status": hub.netease_logout()}),
                _ => return Err(inv(format!("未知 streaming_manage action: {act}"))),
            };
            redact_json_secrets(&mut out);
            Ok(out)
        }
        "central_relay_manage" => {
            let act = util::or(util::s(a, "action"), "status");
            let mut out = match act.as_str() {
                "status" => ctl(eng, json!({"op": "central-relay", "action": "status"}))?,
                "login" => ctl(eng, json!({
                    "op": "central-relay", "action": "login", "origin": util::or(util::s(a, "origin"), "https://music.5ifly.art"),
                    "deviceName": util::or(util::s(a, "device_name"), "家庭无损音乐服务器"), "username": util::s(a, "username"), "password": util::s(a, "password"),
                }))?,
                "disconnect" => ctl(eng, json!({"op": "central-relay", "action": "disconnect"}))?,
                _ => return Err(inv(format!("未知 central_relay_manage action: {act}"))),
            };
            redact_json_secrets(&mut out);
            Ok(out)
        }
        "library_zh_names" => {
            let z = &eng.zh_names;
            let act = util::or(util::s(a, "action"), "status");
            let artist_id = util::s(a, "artist_id");
            let job_id = util::s(a, "job_id");
            match act.as_str() {
                "preview" => Ok(z.preview(&json!({"artistId": artist_id}))?),
                "claim" => Ok(z.claim(&json!({
                    "limit": util::i(a, "limit", 60),
                    "kind": util::s(a, "kind"),
                    "artistId": artist_id,
                    "jobId": job_id,
                    "fresh": util::b(a, "fresh"),
                }))?),
                "submit" => Ok(z.submit(&json!({
                    "items": a.get("items").cloned().unwrap_or(json!([])),
                    "source": "mcp",
                    "artistId": artist_id,
                    "jobId": job_id,
                }), "MCP")?),
                "apply" => Ok(z.start(&json!({
                    "confirm": util::b(a, "confirm"),
                    "external": true,
                    "fresh": util::b(a, "fresh"),
                    "artistId": artist_id,
                    "jobId": job_id,
                }), "MCP")?),
                "pause" => Ok(z.pause()),
                "cancel" => Ok(z.cancel(&json!({"jobId": job_id, "artistId": artist_id}))?),
                "status" => Ok(z.status_checked(&json!({"jobId": job_id, "artistId": artist_id}))?),
                "jobs" => Ok(z.jobs()),
                "issues" => Ok(z.issues_checked(&json!({
                    "status": util::or(util::s(a, "status"), "review"),
                    "limit": util::i(a, "limit", 200),
                    "artistId": artist_id,
                    "jobId": job_id,
                }))?),
                "resolve" => Ok(z.resolve(&json!({
                    "kind": util::s(a, "kind"),
                    "original": util::s(a, "original"),
                    "value": util::s(a, "value"),
                    "keep": util::b(a, "keep"),
                    "artistId": artist_id,
                }), "MCP")?),
                "display_mode" => adm(eng, json!({"action": "zh-names-display-mode", "mode": util::s(a, "mode")})),
                "rollback" => Ok(z.rollback(&json!({
                    "jobId": job_id,
                    "artistId": artist_id,
                    "confirm": util::b(a, "confirm"),
                }), "MCP")?),
                _ => Err(inv(format!("未知 library_zh_names action: {act}"))),
            }
        }
        "playlist_manage" => {
            let act = util::or(util::st(a, "action"), "health").to_lowercase();
            let preview = util::b(a, "preview");
            match act.as_str() {
                "health" | "list" => Ok(eng.store.playlist_health_list(
                    util::b(a, "only_broken"),
                    &util::s(a, "query"),
                    util::i(a, "offset", 0).max(0) as usize,
                    util::i(a, "limit", 50).clamp(1, 200) as usize,
                )),
                "detail" => Ok(eng.store.playlist_health_detail(
                    &util::s(a, "name"),
                    util::i(a, "offset", 0).max(0) as usize,
                    util::i(a, "limit", 100).clamp(1, 500) as usize,
                    a.get("include_missing").map(util::truthy).unwrap_or(true),
                )?),
                "links_preview" => {
                    let scope = collect_playlist_scope(a);
                    Ok(eng.store.repair_playlist_links_scoped(scope.as_deref(), false, "MCP")?)
                }
                "links_apply" | "links_repair" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("执行失效引用修复必须传 confirm=true".into()));
                    }
                    let scope = collect_playlist_scope(a);
                    let res = eng.store.repair_playlist_links_scoped(scope.as_deref(), true, "MCP")?;
                    let relinked = util::i(&res, "relinked", 0);
                    let bid = util::st(&res, "batchId");
                    if relinked > 0 {
                        eng.logs.add("INFO", "playlists", &format!("MCP 修复歌单失效引用 {relinked} 首 (batch={bid})"), "MCP");
                    }
                    Ok(res)
                }
                "create" | "update_meta" | "add_tracks" | "remove_tracks" | "reorder" => {
                    let res = eng.store.playlist_ops_mcp(std::slice::from_ref(a), preview, "MCP")?;
                    if !preview {
                        if let Some(bid) = res.get("batchId").and_then(Value::as_str) {
                            eng.logs.add("INFO", "playlists", &format!("MCP 歌单操作 ({act}) name={} (batch={bid})", util::st(a, "name")), "MCP");
                        }
                    }
                    Ok(res)
                }
                "delete" => {
                    if !preview && !util::b(a, "confirm") {
                        return Err(inv("删除歌单必须传 confirm=true（或传 preview=true 先预览）".into()));
                    }
                    let res = eng.store.playlist_ops_mcp(std::slice::from_ref(a), preview, "MCP")?;
                    if !preview {
                        if let Some(bid) = res.get("batchId").and_then(Value::as_str) {
                            eng.logs.add("WARN", "playlists", &format!("MCP 删除歌单 {} (batch={bid})", util::st(a, "name")), "MCP");
                        }
                    }
                    Ok(res)
                }
                "batch" => {
                    let ops = util::as_arr(a.get("operations"));
                    if ops.is_empty() {
                        return Err(inv("batch 必须提供非空 operations 数组".into()));
                    }
                    let has_delete = ops.iter().any(|o| util::st(o, "action").eq_ignore_ascii_case("delete"));
                    if !preview && has_delete && !util::b(a, "confirm") {
                        return Err(inv("包含 delete 操作的批量歌单修改必须传 confirm=true".into()));
                    }
                    let res = eng.store.playlist_ops_mcp(ops, preview, "MCP")?;
                    if !preview {
                        if let Some(bid) = res.get("batchId").and_then(Value::as_str) {
                            eng.logs.add("INFO", "playlists", &format!("MCP 批量歌单操作 {} 项 (batch={bid})", ops.len()), "MCP");
                        }
                    }
                    Ok(res)
                }
                "export" => {
                    let scope = collect_playlist_scope(a);
                    Ok(eng.store.export_playlists_complete(scope.as_deref()))
                }
                "restore_preview" => {
                    let list = util::as_arr(a.get("backup_playlists"));
                    Ok(eng.store.restore_playlists_complete(list, true, "MCP")?)
                }
                "restore" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("恢复歌单备份必须传 confirm=true".into()));
                    }
                    let list = util::as_arr(a.get("backup_playlists"));
                    let res = eng.store.restore_playlists_complete(list, false, "MCP")?;
                    if let Some(bid) = res.get("batchId").and_then(Value::as_str) {
                        eng.logs.add("INFO", "playlists", &format!("MCP 恢复歌单备份 {} 个 (batch={bid})", list.len()), "MCP");
                    }
                    Ok(res)
                }
                "mood_generate" => ctl(eng, json!({
                    "op": "library",
                    "action": "mood-playlist",
                    "prompt": util::s(a, "prompt"),
                    "scope": util::or(util::s(a, "scope"), "hybrid"),
                    "count": util::i(a, "count", 18),
                })),
                other => Err(inv(format!("未知 playlist_manage action: {other}"))),
            }
        }
        "genre_manage" => {
            let act = util::or(util::st(a, "action"), "list").to_lowercase();
            match act.as_str() {
                "list" => Ok(eng.store.genre_list(
                    &util::s(a, "query"),
                    &util::s(a, "source_id"),
                    &util::s(a, "library_type"),
                    util::i(a, "offset", 0).max(0) as usize,
                    util::i(a, "limit", 100).clamp(1, 300) as usize,
                )),
                "preview_synonyms" => {
                    let custom = a.get("mappings").and_then(Value::as_array).map(Vec::as_slice);
                    Ok(eng.store.genre_preview_synonyms(custom))
                }
                "apply_synonyms" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("执行流派同义合并必须传 confirm=true".into()));
                    }
                    let custom = a.get("mappings").and_then(Value::as_array).map(Vec::as_slice);
                    let res = eng.store.genre_apply_synonyms(custom, util::b(a, "persist_rules"), "MCP")?;
                    let n = util::i(&res, "totalUpdated", 0);
                    if n > 0 {
                        let bid = util::st(&res, "batchId");
                        eng.logs.add("INFO", "library", &format!("MCP 流派同义合并更新 {n} 首曲目 (batch={bid})"), "MCP");
                    }
                    Ok(res)
                }
                "preview_set" => Ok(eng.store.genre_batch_set(a, true, "MCP")?),
                "set" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("执行批量修改展示流派必须传 confirm=true".into()));
                    }
                    let res = eng.store.genre_batch_set(a, false, "MCP")?;
                    let n = util::i(&res, "totalUpdated", 0);
                    if n > 0 {
                        let bid = util::st(&res, "batchId");
                        eng.logs.add("INFO", "library", &format!("MCP 批量修改展示流派更新 {n} 首曲目 (batch={bid})"), "MCP");
                    }
                    Ok(res)
                }
                other => Err(inv(format!("未知 genre_manage action: {other}"))),
            }
        }
        "backup_rollback" => {
            let act = util::or(util::st(a, "action"), "batches_list").to_lowercase();
            match act.as_str() {
                "export_playlists" => {
                    let scope = collect_playlist_scope(a);
                    Ok(eng.store.export_playlists_complete(scope.as_deref()))
                }
                "restore_playlists_preview" => {
                    let list = util::as_arr(a.get("backup_playlists"));
                    Ok(eng.store.restore_playlists_complete(list, true, "MCP")?)
                }
                "restore_playlists" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("恢复歌单备份必须传 confirm=true".into()));
                    }
                    let list = util::as_arr(a.get("backup_playlists"));
                    let res = eng.store.restore_playlists_complete(list, false, "MCP")?;
                    if let Some(bid) = res.get("batchId").and_then(Value::as_str) {
                        eng.logs.add("INFO", "backup", &format!("MCP 恢复歌单备份 {} 个 (batch={bid})", list.len()), "MCP");
                    }
                    Ok(res)
                }
                "export_backup" => {
                    eng.logs.add("INFO", "backup", "MCP 导出已脱敏用户资产备份（不含凭据）", "MCP");
                    Ok(eng.store.export_user_backup_sanitized())
                }
                "restore_backup" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("恢复用户资产备份必须传 confirm=true".into()));
                    }
                    let Some(data) = a.get("backup_data").filter(|v| v.is_object()) else {
                        return Err(inv("restore_backup 必须提供 backup_data 对象".into()));
                    };
                    let res = eng.store.import_user_backup_sanitized(data);
                    eng.logs.add("INFO", "backup", &format!("MCP 恢复脱敏用户资产备份: {}", util::to_json(&res["restored"])), "MCP");
                    Ok(res)
                }
                "batches_list" => Ok(eng.store.mcp_batches_list(
                    &util::s(a, "kind"),
                    &util::s(a, "status"),
                    util::i(a, "offset", 0).max(0) as usize,
                    util::i(a, "limit", 50).clamp(1, 200) as usize,
                )),
                "batch_detail" => Ok(eng.store.mcp_batch_detail(&util::s(a, "batch_id"))?),
                "rollback_preview" => Ok(eng.store.mcp_batch_rollback(&util::s(a, "batch_id"), true, util::b(a, "force"))?),
                "rollback" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("执行按批次回滚必须传 confirm=true".into()));
                    }
                    let bid = util::st(a, "batch_id");
                    let res = eng.store.mcp_batch_rollback(&bid, false, util::b(a, "force"))?;
                    eng.logs.add("WARN", "rollback", &format!("MCP 回滚变更批次 {bid}: 恢复 {} 项", util::i(&res, "restored", 0)), "MCP");
                    Ok(res)
                }
                other => Err(inv(format!("未知 backup_rollback action: {other}"))),
            }
        }
        "server_admin" => {
            let act = util::or(util::st(a, "action"), "overview").to_lowercase();
            match act.as_str() {
                "overview" => Ok(sanitized_overview(eng)),
                "storage" => Ok(eng.storage_breakdown()),
                "runtime" => Ok(eng.runtime_stats()),
                "logs" => {
                    let mut res = adm(eng, json!({
                        "action": "logs",
                        "level": util::s(a, "level"),
                        "limit": util::i(a, "limit", 100).clamp(1, 500),
                    }))?;
                    redact_json_secrets(&mut res);
                    Ok(res)
                }
                "cache_clear" => adm(eng, json!({"action": "cache-clear", "target": util::or(util::st(a, "target"), "audio")})),
                "cache_pins" => adm(eng, json!({
                    "action": "cache-pins",
                    "op": util::or(util::st(a, "op"), "list"),
                    "trackId": util::i(a, "track_id", 0),
                })),
                "alert_webhook" => {
                    let mut res = adm(eng, json!({
                        "action": "alert-webhook",
                        "op": util::or(util::st(a, "op"), "get"),
                        "url": util::s(a, "url"),
                    }))?;
                    redact_json_secrets(&mut res);
                    Ok(res)
                }
                "backup_export" => {
                    eng.logs.add("INFO", "backup", "MCP 导出已脱敏用户资产备份（不含凭据）", "MCP");
                    Ok(eng.store.export_user_backup_sanitized())
                }
                "backup_restore" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("恢复用户资产备份必须传 confirm=true".into()));
                    }
                    let Some(data) = a.get("backup_data").filter(|v| v.is_object()) else {
                        return Err(inv("backup_restore 必须提供 backup_data 对象".into()));
                    };
                    let res = eng.store.import_user_backup_sanitized(data);
                    eng.logs.add("INFO", "backup", &format!("MCP 恢复脱敏用户资产备份: {}", util::to_json(&res["restored"])), "MCP");
                    Ok(res)
                }
                "ai_config_get" => {
                    let mut cfg = eng.ai.handle_config(&json!({}));
                    redact_json_secrets(&mut cfg);
                    Ok(cfg)
                }
                "ai_config_save" => {
                    let mut save_obj = serde_json::Map::new();
                    if util::b(a, "provider") { save_obj.insert("provider".into(), json!(util::s(a, "provider"))); }
                    if util::b(a, "endpoint") { save_obj.insert("endpoint".into(), json!(util::s(a, "endpoint"))); }
                    if util::b(a, "model") { save_obj.insert("model".into(), json!(util::s(a, "model"))); }
                    if util::b(a, "api_key") { save_obj.insert("apiKey".into(), json!(util::s(a, "api_key"))); }
                    let mut cfg = eng.ai.handle_config(&json!({"save": Value::Object(save_obj)}));
                    eng.logs.add("INFO", "ai", &format!("MCP 更新云端 AI 配置 (provider={}, model={})", util::s(&cfg, "provider"), util::s(&cfg, "model")), "MCP");
                    redact_json_secrets(&mut cfg);
                    Ok(cfg)
                }
                other => Err(inv(format!("未知 server_admin action: {other}"))),
            }
        }
        "library_tracks" => {
            let act = util::or(util::st(a, "action"), "stats").to_lowercase();
            match act.as_str() {
                "stats" => adm(eng, json!({"action": "library-stats"})),
                "list" => adm(eng, json!({
                    "action": "library-tracks",
                    "query": util::s(a, "query"),
                    "sourceId": util::s(a, "source_id"),
                    "libraryType": util::s(a, "library_type"),
                    "format": util::s(a, "format"),
                    "genre": util::s(a, "genre"),
                    "country": util::s(a, "country"),
                    "missingLyrics": util::b(a, "missing_lyrics"),
                    "offset": util::i(a, "offset", 0).max(0),
                    "limit": util::i(a, "limit", 50).clamp(1, 200),
                })),
                "edit" => {
                    let tid = util::i(a, "track_id", 0);
                    if tid == 0 {
                        return Err(inv("edit 必须提供非零 track_id".into()));
                    }
                    const EDIT_FIELDS: &[&str] = &[
                        "title", "artist", "album", "albumArtist", "genre", "country", "year",
                        "composer", "work", "part", "conductor", "ensemble",
                    ];
                    let before = eng.store.snapshot_track_fields(&[tid], EDIT_FIELDS);
                    let mut body = json!({"action": "library-edit-track", "id": tid});
                    for (src_k, dst_k) in [
                        ("title", "title"),
                        ("artist", "artist"),
                        ("album", "album"),
                        ("album_artist", "albumArtist"),
                        ("genre", "genre"),
                        ("country", "country"),
                        ("year", "year"),
                        ("composer", "composer"),
                        ("work", "work"),
                        ("part", "part"),
                        ("conductor", "conductor"),
                        ("ensemble", "ensemble"),
                    ] {
                        if let Some(v) = a.get(src_k).filter(|v| !v.is_null()) {
                            body[dst_k] = v.clone();
                        }
                    }
                    if let Some(exp) = a.get("expected") {
                        body["expected"] = exp.clone();
                    }
                    let mut res = adm(eng, body)?;
                    if let Ok(Some(bid)) = eng.store.record_track_fields_batch("meta", "library_track_edit", &format!("单曲元数据修订 #{tid}"), "MCP", &before, EDIT_FIELDS) {
                        res["batchId"] = json!(bid);
                    }
                    Ok(res)
                }
                "batch_meta" => {
                    const META_FIELDS: &[&str] = &["genre", "country"];
                    let ids: Vec<i64> = util::as_arr(a.get("track_ids")).iter().map(|v| util::py_int(v, 0)).filter(|&i| i != 0).collect();
                    let before = eng.store.snapshot_track_fields(&ids, META_FIELDS);
                    let mut body = json!({
                        "action": "library-batch-meta",
                        "ids": a.get("track_ids").cloned().unwrap_or(json!([])),
                    });
                    if let Some(g) = a.get("genre") { body["genre"] = g.clone(); }
                    if let Some(c) = a.get("country") { body["country"] = c.clone(); }
                    let mut res = adm(eng, body)?;
                    if let Ok(Some(bid)) = eng.store.record_track_fields_batch("meta", "library_batch_meta", "批量修改曲目流派/地区", "MCP", &before, META_FIELDS) {
                        res["batchId"] = json!(bid);
                    }
                    Ok(res)
                }
                "delete" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("删除曲目必须传 confirm=true".into()));
                    }
                    let ids = a.get("track_ids").cloned().unwrap_or(json!([]));
                    if util::b(a, "delete_files") {
                        ctl(eng, json!({"op": "library", "action": "delete-tracks", "ids": ids, "deleteFiles": true}))
                    } else {
                        adm(eng, json!({"action": "library-delete-tracks", "ids": ids}))
                    }
                }
                "verify_lossless" => adm(eng, json!({
                    "action": "library-verify-lossless",
                    "ids": a.get("track_ids").cloned().unwrap_or(json!([])),
                })),
                "album_versions" => ctl(eng, json!({
                    "op": "library",
                    "action": "album-versions",
                    "subOp": "list",
                    "album": util::s(a, "album"),
                    "artist": util::s(a, "artist"),
                    "group": util::s(a, "group"),
                })),
                "set_primary_album" => ctl(eng, json!({
                    "op": "library",
                    "action": "album-versions",
                    "subOp": "set-primary",
                    "normKey": util::s(a, "norm_key"),
                    "groupId": util::s(a, "group"),
                })),
                "tags" => ctl(eng, json!({
                    "op": "library",
                    "action": "local-tags",
                    "subOp": util::or(util::st(a, "sub_op"), "all"),
                    "entityKey": util::s(a, "entity_key"),
                    "tag": util::s(a, "tag"),
                })),
                "favorite" => {
                    let tid = util::i(a, "track_id", 0);
                    if tid == 0 {
                        return Err(inv("favorite 必须提供 track_id".into()));
                    }
                    let mut body = json!({"op": "library", "action": "local-favorite", "id": tid});
                    if let Some(f) = a.get("favorite") { body["favorite"] = f.clone(); }
                    ctl(eng, body)
                }
                other => Err(inv(format!("未知 library_tracks action: {other}"))),
            }
        }
        "library_governance" => {
            let act = util::or(util::st(a, "action"), "health_scan").to_lowercase();
            match act.as_str() {
                "health_scan" => adm(eng, json!({"action": "library-health-scan"})),
                "dedupe_delete" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("去重删除必须传 confirm=true".into()));
                    }
                    adm(eng, json!({
                        "action": "library-dedupe-delete",
                        "ids": a.get("track_ids").cloned().unwrap_or(json!([])),
                        "deleteFiles": util::b(a, "delete_files"),
                    }))
                }
                "albums_audit" => adm(eng, json!({
                    "action": "library-albums-audit",
                    "filter": util::s(a, "filter"),
                    "sourceId": util::s(a, "source_id"),
                    "q": util::s(a, "query"),
                    "offset": util::i(a, "offset", 0).max(0),
                    "limit": util::i(a, "limit", 60).clamp(1, 200),
                })),
                "cover_search" => adm(eng, json!({
                    "action": "library-cover-search",
                    "album": util::s(a, "album"),
                    "artist": util::s(a, "artist"),
                    "query": util::s(a, "query"),
                })),
                "cover_apply" => adm(eng, json!({
                    "action": "library-cover-apply",
                    "trackIds": a.get("track_ids").cloned().unwrap_or(json!([])),
                    "coverUrl": util::s(a, "cover_url"),
                    "title": util::s(a, "title"),
                })),
                "cover_batch_fill" => adm(eng, json!({
                    "action": "library-cover-batch-fill",
                    "albums": a.get("albums").cloned().unwrap_or(json!([])),
                })),
                "artist_merges" => adm(eng, json!({"action": "artist-merges-overview"})),
                "artist_merge" => {
                    let before = eng.store.snapshot_artist_merges();
                    let mut res = adm(eng, json!({
                        "action": "artist-merge",
                        "canonicalName": util::s(a, "canonical_name"),
                        "aliases": a.get("aliases").cloned().unwrap_or(json!([])),
                    }))?;
                    if let Ok(Some(bid)) = eng.store.record_artist_merges_batch("artist_merge", &format!("合并歌手别名至「{}」", util::st(a, "canonical_name")), "MCP", &before) {
                        res["batchId"] = json!(bid);
                    }
                    Ok(res)
                }
                "artist_merge_batch" => {
                    let before = eng.store.snapshot_artist_merges();
                    let mut res = adm(eng, json!({
                        "action": "artist-merge-batch",
                        "groups": a.get("groups").cloned().unwrap_or(json!([])),
                    }))?;
                    if let Ok(Some(bid)) = eng.store.record_artist_merges_batch("artist_merge_batch", "批量合并歌手别名", "MCP", &before) {
                        res["batchId"] = json!(bid);
                    }
                    Ok(res)
                }
                "artist_unmerge" => {
                    let before = eng.store.snapshot_artist_merges();
                    let mut res = adm(eng, json!({
                        "action": "artist-unmerge",
                        "aliasKey": util::s(a, "alias_key"),
                        "canonicalName": util::s(a, "canonical_name"),
                    }))?;
                    if let Ok(Some(bid)) = eng.store.record_artist_merges_batch("artist_unmerge", "撤销歌手别名合并规则", "MCP", &before) {
                        res["batchId"] = json!(bid);
                    }
                    Ok(res)
                }
                "artist_merge_ignore" => adm(eng, json!({
                    "action": "artist-merge-ignore",
                    "sigs": a.get("sigs").cloned().unwrap_or(json!([])),
                    "restoreAll": util::b(a, "restore_all"),
                })),
                "artist_ai_suggest" => adm(eng, json!({"action": "artist-ai-suggest"})),
                "ai_diagnose" => adm(eng, json!({"action": "library-ai-diagnose"})),
                "apply_tag_mappings" => {
                    const TAG_FIELDS: &[&str] = &["genre", "country"];
                    let before = eng.store.snapshot_track_fields(&[], TAG_FIELDS);
                    let mut res = adm(eng, json!({
                        "action": "library-apply-tag-mappings",
                        "genreMappings": a.get("genre_mappings").cloned().unwrap_or(json!([])),
                        "countryMappings": a.get("country_mappings").cloned().unwrap_or(json!([])),
                        "persistRules": a.get("persist_rules").map(util::truthy).unwrap_or(true),
                    }))?;
                    if let Ok(Some(bid)) = eng.store.record_track_fields_batch("tags", "tag_mappings", "批量规范化流派/地区标签", "MCP", &before, TAG_FIELDS) {
                        res["batchId"] = json!(bid);
                    }
                    Ok(res)
                }
                "ai_enrich_preview" => adm(eng, json!({
                    "action": "library-ai-enrich-selected",
                    "ids": a.get("track_ids").cloned().unwrap_or(json!([])),
                })),
                "ai_enrich_apply" => {
                    const ENRICH_FIELDS: &[&str] = &["genre", "country", "year", "composer", "work", "part", "conductor", "ensemble"];
                    let items = util::as_arr(a.get("items"));
                    let ids: Vec<i64> = items.iter().map(|it| util::py_int(it.get("id").unwrap_or(&Value::Null), 0)).filter(|&i| i != 0).collect();
                    let before = eng.store.snapshot_track_fields(&ids, ENRICH_FIELDS);
                    let mut res = adm(eng, json!({
                        "action": "library-apply-ai-enrich",
                        "items": a.get("items").cloned().unwrap_or(json!([])),
                    }))?;
                    if let Ok(Some(bid)) = eng.store.record_track_fields_batch("enrich", "ai_enrich_apply", "应用 AI 元数据补全", "MCP", &before, ENRICH_FIELDS) {
                        res["batchId"] = json!(bid);
                    }
                    Ok(res)
                }
                "rules_get" => adm(eng, json!({"action": "library-governance-rules-get"})),
                "rules_save" => {
                    let mut body = json!({
                        "action": "library-governance-rules-save",
                        "merge": util::b(a, "merge"),
                        "applyNow": util::b(a, "apply_now"),
                    });
                    if a.get("auto_apply_on_ingest").is_some() { body["autoApplyOnIngest"] = json!(util::b(a, "auto_apply_on_ingest")); }
                    if let Some(g) = a.get("genre_rules") { body["genreRules"] = g.clone(); }
                    if let Some(c) = a.get("country_rules") { body["countryRules"] = c.clone(); }
                    adm(eng, body)
                }
                "rules_apply" => adm(eng, json!({"action": "library-governance-rules-apply"})),
                "batch_enrich_start" => adm(eng, json!({
                    "action": "library-batch-enrich",
                    "mode": util::or(util::st(a, "mode"), "lyrics"),
                    "limit": util::i(a, "limit", 80).clamp(1, 500),
                })),
                "batch_enrich_status" => adm(eng, json!({"action": "library-batch-enrich-status"})),
                "batch_enrich_stop" => adm(eng, json!({"action": "library-batch-enrich-stop"})),
                other => Err(inv(format!("未知 library_governance action: {other}"))),
            }
        }
        "classical_manage" => {
            let act = util::or(util::st(a, "action"), "audit").to_lowercase();
            match act.as_str() {
                "audit" => adm(eng, json!({
                    "action": "classical-governance-audit",
                    "issue": util::s(a, "issue"),
                    "query": util::s(a, "query"),
                    "offset": util::i(a, "offset", 0).max(0),
                    "limit": util::i(a, "limit", 50).clamp(1, 200),
                })),
                "suggest_fixes" => adm(eng, json!({
                    "action": "classical-governance-suggest",
                    "issue": util::s(a, "issue"),
                    "query": util::s(a, "query"),
                    "sourceId": util::s(a, "source_id"),
                    "offset": util::i(a, "offset", 0).max(0),
                    "limit": util::i(a, "limit", 50).clamp(1, 200),
                })),
                "apply_edits" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("apply_edits 执行写入必须传 confirm=true".into()));
                    }
                    adm(eng, json!({
                        "action": "classical-governance-apply",
                        "items": a.get("items").cloned().unwrap_or(json!([])),
                    }))
                }
                "batch_edit" => {
                    const CLS_FIELDS: &[&str] = &["composer", "work", "part", "album", "albumArtist", "conductor", "ensemble"];
                    let items = util::as_arr(a.get("items"));
                    let ids: Vec<i64> = items.iter().map(|it| util::py_int(it.get("id").unwrap_or(&Value::Null), 0)).filter(|&i| i != 0).collect();
                    let before = eng.store.snapshot_track_fields(&ids, CLS_FIELDS);
                    let mut res = adm(eng, json!({
                        "action": "classical-batch-edit-index",
                        "items": a.get("items").cloned().unwrap_or(json!([])),
                    }))?;
                    if let Ok(Some(bid)) = eng.store.record_track_fields_batch("cls", "classical_batch_edit", "批量修订古典曲目索引", "MCP", &before, CLS_FIELDS) {
                        res["batchId"] = json!(bid);
                    }
                    Ok(res)
                }
                "directory_preview" => adm(eng, json!({
                    "action": "classical-directory-preview",
                    "issue": util::s(a, "issue"),
                    "query": util::s(a, "query"),
                    "sourceId": util::s(a, "source_id"),
                    "offset": util::i(a, "offset", 0).max(0),
                    "limit": util::i(a, "limit", 50).clamp(1, 200),
                })),
                "physical_sources" => adm(eng, json!({"action": "classical-physical-manifest-sources"})),
                "physical_start" => adm(eng, json!({
                    "action": "classical-physical-manifest-start",
                    "sourceId": util::s(a, "source_id"),
                })),
                "physical_status" => {
                    let mut body = json!({
                        "action": "classical-physical-manifest-status",
                        "sourceId": util::s(a, "source_id"),
                    });
                    if util::b(a, "collection") { body["collection"] = json!(util::s(a, "collection")); }
                    if a.get("offset").is_some() { body["offset"] = json!(util::i(a, "offset", 0).max(0)); }
                    if a.get("limit").is_some() { body["limit"] = json!(util::i(a, "limit", 50).clamp(1, 100)); }
                    adm(eng, body)
                }
                "physical_cancel" => adm(eng, json!({
                    "action": "classical-physical-manifest-cancel",
                    "sourceId": util::s(a, "source_id"),
                })),
                other => Err(inv(format!("未知 classical_manage action: {other}"))),
            }
        }
        "classical_guide_manage" => {
            let act = util::or(util::st(a, "action"), "list").to_lowercase();
            let collect_items = || -> Result<Vec<Value>, ToolErr> {
                if let Some(arr) = a.get("items").and_then(Value::as_array) {
                    return Ok(arr.clone());
                }
                let ck = util::st(a, "composer_key");
                let code = util::st(a, "code");
                let Some(intro) = a.get("introduction") else {
                    return Err(inv("请提供 items 数组，或提供单条 composer_key + code + introduction".into()));
                };
                let mut item = json!({
                    "composerKey": ck,
                    "code": code,
                    "introduction": intro,
                });
                if let Some(ir) = a.get("expected_item_revision").and_then(Value::as_i64) {
                    item["expectedRevision"] = json!(ir);
                }
                Ok(vec![item])
            };
            let exp_global = match a.get("expected_revision") {
                None | Some(Value::Null) => None,
                Some(v) => match v.as_i64() {
                    Some(n) if n >= 0 => Some(n),
                    _ => return Err(inv("expected_revision 必须为非负整数".into())),
                },
            };
            let actor = {
                let op = util::st(a, "operator");
                if op.is_empty() { "MCP".to_string() } else { format!("MCP:{}", util::clip(&op, 48)) }
            };
            match act.as_str() {
                "list" => Ok(eng.store.classical_guide_list(
                    &util::st(a, "composer_key"),
                    &util::st(a, "code"),
                    &util::st(a, "query"),
                    util::b(a, "only_persisted"),
                    util::b(a, "only_missing"),
                    util::i(a, "offset", 0).max(0) as usize,
                    util::i(a, "limit", 50).clamp(1, 200) as usize,
                )),
                "get" => eng
                    .store
                    .classical_guide_get(&util::st(a, "composer_key"), &util::st(a, "code"))
                    .map_err(ToolErr::from),
                "preview" => {
                    let items = collect_items()?;
                    eng.store
                        .classical_guide_preview(&items, exp_global)
                        .map_err(ToolErr::from)
                }
                "apply" => {
                    if !util::b(a, "confirm") {
                        return Err(inv(
                            "apply 必须显式传入 confirm=true（建议先调用 preview 核对变更与 revision）".into(),
                        ));
                    }
                    let items = collect_items()?;
                    let res = eng
                        .store
                        .classical_guide_apply(&items, exp_global, &actor)
                        .map_err(ToolErr::from)?;
                    if let Some(bid) = res.get("batchId").and_then(Value::as_str) {
                        eng.logs.add(
                            "INFO",
                            "classical",
                            &format!(
                                "MCP 更新古典作品介绍：新增 {} 条，修改 {} 条 (rev={}, batch={bid})",
                                util::i(&res, "added", 0),
                                util::i(&res, "updated", 0),
                                util::i(&res, "guideRevision", 0),
                            ),
                            &actor,
                        );
                    }
                    Ok(res)
                }
                "rollback" => {
                    let preview = util::b(a, "preview");
                    if !preview && !util::b(a, "confirm") {
                        return Err(inv(
                            "正式回滚必须传入 confirm=true（或先传 preview=true 预览回滚影响）".into(),
                        ));
                    }
                    let bid = {
                        let given = util::st(a, "batch_id");
                        if given.is_empty() {
                            eng.store.latest_classical_guide_batch_id().map_err(ToolErr::from)?
                        } else {
                            given
                        }
                    };
                    let detail = eng.store.mcp_batch_detail(&bid).map_err(ToolErr::from)?;
                    if util::s(&detail, "kind") != "classical_guide_introductions" {
                        return Err(inv(format!(
                            "批次 {bid} 类型为 {}，不是古典作品介绍批次（如需回滚其他批次请使用 backup_rollback）",
                            util::s(&detail, "kind")
                        )));
                    }
                    let res = eng
                        .store
                        .mcp_batch_rollback(&bid, preview, util::b(a, "force"))
                        .map_err(ToolErr::from)?;
                    if !preview {
                        eng.logs.add(
                            "WARN",
                            "classical",
                            &format!(
                                "MCP 回滚古典作品介绍批次 {bid}：恢复 {} 项，冲突 {} 项",
                                util::i(&res, "restored", 0),
                                util::i(&res, "conflicts", 0),
                            ),
                            &actor,
                        );
                    }
                    Ok(res)
                }
                other => Err(inv(format!("未知 classical_guide_manage action: {other}"))),
            }
        }
        "files_manage" => {
            let act = util::or(util::st(a, "action"), "roots").to_lowercase();
            match act.as_str() {
                "roots" => ctl(eng, json!({"op": "files"})),
                "browse" => ctl(eng, json!({"op": "file-directory", "root": util::s(a, "root"), "path": util::s(a, "path")})),
                "list_dirs" => ctl(eng, json!({"op": "file-ops", "action": "list-dirs", "root": util::s(a, "root"), "path": util::s(a, "path")})),
                "mkdir" => ctl(eng, json!({"op": "file-ops", "action": "mkdir", "root": util::s(a, "root"), "path": util::s(a, "path"), "name": util::s(a, "name")})),
                "rename" => ctl(eng, json!({
                    "op": "file-ops",
                    "action": "rename",
                    "root": util::s(a, "root"),
                    "from": util::s(a, "from"),
                    "newName": util::s(a, "new_name"),
                    "isDir": util::b(a, "is_dir"),
                })),
                "move" => ctl(eng, json!({
                    "op": "file-ops",
                    "action": "move",
                    "root": util::s(a, "root"),
                    "targetDir": util::s(a, "target_dir"),
                    "items": a.get("items").cloned().unwrap_or(json!([])),
                })),
                "delete" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("删除文件或目录必须传 confirm=true".into()));
                    }
                    ctl(eng, json!({
                        "op": "file-ops",
                        "action": "delete",
                        "root": util::s(a, "root"),
                        "items": a.get("items").cloned().unwrap_or(json!([])),
                    }))
                }
                other => Err(inv(format!("未知 files_manage action: {other}"))),
            }
        }
        "users_manage" => {
            let act = util::or(util::st(a, "action"), "list").to_lowercase();
            let mut out = match act.as_str() {
                "list" => adm(eng, json!({"action": "users-list"}))?,
                "create" => ctl(eng, json!({
                    "op": "web-users",
                    "action": "create",
                    "username": util::s(a, "username"),
                    "password": util::s(a, "password"),
                    "role": util::or(util::st(a, "role"), "user"),
                    "permissions": a.get("permissions").cloned().unwrap_or(Value::Null),
                }))?,
                "set_role" => adm(eng, json!({"action": "user-role", "username": util::s(a, "username"), "role": util::s(a, "role")}))?,
                "set_disabled" => adm(eng, json!({"action": "user-disable", "username": util::s(a, "username"), "disabled": util::b(a, "disabled")}))?,
                "set_permissions" => adm(eng, json!({"action": "user-permissions", "username": util::s(a, "username"), "permissions": a.get("permissions").cloned().unwrap_or(Value::Null)}))?,
                "approve" => adm(eng, json!({"action": "user-approve", "username": util::s(a, "username"), "permissions": a.get("permissions").cloned().unwrap_or(Value::Null)}))?,
                "reject" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("拒绝并删除待审核用户必须传 confirm=true".into()));
                    }
                    adm(eng, json!({"action": "user-reject", "username": util::s(a, "username")}))?
                }
                "delete" => {
                    if !util::b(a, "confirm") {
                        return Err(inv("删除用户账号必须传 confirm=true".into()));
                    }
                    ctl(eng, json!({"op": "web-users", "action": "delete", "username": util::s(a, "username")}))?
                }
                "revoke_session" => adm(eng, json!({"action": "session-revoke", "sessionId": util::s(a, "session_id")}))?,
                "registration_config" => {
                    let mut body = a.get("registration").filter(|v| v.is_object()).cloned().unwrap_or(json!({}));
                    body["action"] = json!("registration-config");
                    adm(eng, body)?
                }
                "invite_create" => adm(eng, json!({
                    "action": "invite-create",
                    "note": util::s(a, "note"),
                    "maxUses": util::i(a, "max_uses", 1),
                    "expiresDays": util::i(a, "expires_days", 7),
                    "autoApprove": a.get("auto_approve").map(util::truthy).unwrap_or(true),
                    "permissions": a.get("permissions").cloned().unwrap_or(Value::Null),
                }))?,
                "invite_revoke" => adm(eng, json!({"action": "invite-revoke", "code": util::s(a, "code")}))?,
                "invite_delete" => adm(eng, json!({"action": "invite-delete", "code": util::s(a, "code")}))?,
                other => return Err(inv(format!("未知 users_manage action: {other}"))),
            };
            redact_json_secrets(&mut out);
            Ok(out)
        }
        "archive_manage" => {
            let act = util::or(util::st(a, "action"), "status").to_lowercase();
            match act.as_str() {
                "status" => adm(eng, json!({"action": "archive-status", "sourceId": util::s(a, "source_id")})),
                "config" => {
                    let mut body = json!({"action": "archive-config"});
                    if a.get("enabled").is_some() { body["enabled"] = json!(util::b(a, "enabled")); }
                    if a.get("source_id").is_some() { body["sourceId"] = json!(util::s(a, "source_id")); }
                    if a.get("target_source_id").is_some() { body["targetSourceId"] = json!(util::s(a, "target_source_id")); }
                    if a.get("start_hour").is_some() { body["startHour"] = json!(util::i(a, "start_hour", 1)); }
                    if a.get("end_hour").is_some() { body["endHour"] = json!(util::i(a, "end_hour", 7)); }
                    if a.get("max_mbps").is_some() { body["maxMbps"] = json!(util::f(a, "max_mbps", 0.0)); }
                    if a.get("delete_local").is_some() { body["deleteLocal"] = json!(util::b(a, "delete_local")); }
                    adm(eng, body)
                }
                "start" => {
                    let del_local = util::b(a, "delete_local");
                    if del_local && !util::b(a, "confirm") {
                        return Err(inv("archive start 启用 delete_local=true 时必须传 confirm=true".into()));
                    }
                    adm(eng, json!({
                        "action": "archive-start",
                        "sourceId": util::s(a, "source_id"),
                        "targetSourceId": util::s(a, "target_source_id"),
                        "folders": a.get("folders").cloned().unwrap_or(json!([])),
                        "trackIds": a.get("track_ids").cloned().unwrap_or(json!([])),
                        "maxMbps": util::f(a, "max_mbps", 0.0),
                        "deleteLocal": del_local,
                    }))
                }
                "cancel" => adm(eng, json!({"action": "archive-cancel"})),
                other => Err(inv(format!("未知 archive_manage action: {other}"))),
            }
        }
        "playback_devices" => {
            let act = util::or(util::st(a, "action"), "zones_list").to_lowercase();
            let uname = util::st(a, "username");
            match act.as_str() {
                "zones_list" => ctl_user(eng, json!({"op": "zones", "action": "list"}), &uname),
                "zone_control" => ctl_user(eng, json!({
                    "op": "zones",
                    "action": "control",
                    "target": util::or(util::st(a, "target"), "browser"),
                    "cmd": util::s(a, "cmd"),
                    "value": a.get("value").cloned().unwrap_or(Value::Null),
                }), &uname),
                "zone_transfer" => ctl_user(eng, json!({
                    "op": "zones",
                    "action": "transfer",
                    "from": util::or(util::st(a, "from"), "browser"),
                    "to": util::s(a, "to"),
                }), &uname),
                "dlna_discover" => ctl_user(eng, json!({"op": "dlna", "action": "discover"}), &uname),
                "dlna_cast" => ctl_user(eng, json!({
                    "op": "dlna",
                    "action": "cast",
                    "avTransportUrl": util::s(a, "av_transport_url"),
                    "trackId": util::i(a, "track_id", 0),
                    "origin": util::s(a, "origin"),
                }), &uname),
                "dlna_control" => {
                    let cmd = util::st(a, "cmd").to_lowercase();
                    let mut body = json!({
                        "op": "dlna",
                        "action": cmd,
                        "avTransportUrl": util::s(a, "av_transport_url"),
                        "renderingControlUrl": util::s(a, "rendering_control_url"),
                    });
                    if cmd == "seek" {
                        body["sec"] = json!(util::i(a, "value", 0));
                    } else if cmd == "volume" {
                        body["volume"] = json!(util::i(a, "value", 50));
                    }
                    ctl_user(eng, body, &uname)
                }
                "dlna_status" => ctl_user(eng, json!({
                    "op": "dlna",
                    "action": "status",
                    "avTransportUrl": util::s(a, "av_transport_url"),
                }), &uname),
                "share_create" => ctl_user(eng, json!({
                    "op": "share-link",
                    "action": "create",
                    "trackIds": a.get("track_ids").cloned().unwrap_or(json!([])),
                    "title": util::s(a, "title"),
                    "subtitle": util::s(a, "subtitle"),
                    "ttlHours": util::i(a, "ttl_hours", 24),
                }), &uname),
                "share_list" => ctl_user(eng, json!({"op": "share-link", "action": "list"}), &uname),
                "share_revoke" => ctl_user(eng, json!({
                    "op": "share-link",
                    "action": "revoke",
                    "token": util::s(a, "token"),
                }), &uname),
                "listening_stats" => adm(eng, json!({
                    "action": "listening-stats",
                    "days": util::i(a, "days", 30),
                    "username": uname,
                })),
                "listening_history" => ctl_user(eng, json!({
                    "op": "library",
                    "action": "history-insights",
                    "days": util::i(a, "days", 30),
                    "offset": util::i(a, "offset", 0).max(0),
                    "limit": util::i(a, "limit", 80).clamp(1, 200),
                }), &uname),
                "release_radar" => adm(eng, json!({"action": "release-radar"})),
                "release_radar_scan" => adm(eng, json!({
                    "action": "release-radar-scan",
                    "artists": a.get("watchlist").cloned().unwrap_or(Value::Null),
                    "sync": util::b(a, "sync"),
                })),
                "release_radar_config" => adm(eng, json!({
                    "action": "release-radar-watchlist",
                    "watchlist": a.get("watchlist").cloned().unwrap_or(Value::Null),
                    "autoScanHours": a.get("auto_scan_hours").cloned().unwrap_or(Value::Null),
                })),
                other => Err(inv(format!("未知 playback_devices action: {other}"))),
            }
        }
        _ => Err(inv(format!("Unknown tool: {name}"))),
    }
}

/// Unused helper kept for API symmetry with other modules.
pub fn _api_result_marker(_: ApiResult<()>) {}
