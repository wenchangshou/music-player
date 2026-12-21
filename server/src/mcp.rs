//! MCP (Model Context Protocol) Streamable HTTP server over JSON-RPC 2.0 at `/mcp`
//! (port of `web_mcp.py`): playback, unified search, downloads, sources and streaming accounts.

use crate::engine::{Engine, DEFAULT_SESSION_KEY};
use crate::util::{self, ApiError, ApiResult};
use serde_json::{json, Value};
use std::sync::{Arc, LazyLock};

const SUPPORTED: &[&str] = &["2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"];
const DEFAULT_VERSION: &str = "2025-06-18";
const ONLINE: &[&str] = &["local", "tidal", "qobuz", "netease"];

static TOOLS: LazyLock<Vec<Value>> = LazyLock::new(|| serde_json::from_str(include_str!("../data/mcp_tools.json")).expect("mcp tools"));

pub fn tools() -> &'static [Value] {
    &TOOLS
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

/// Returns (http status, optional JSON body).
pub fn handle_payload(eng: &Arc<Engine>, payload: &Value) -> (u16, Option<Value>) {
    if let Value::Array(items) = payload {
        if items.is_empty() {
            return (400, Some(err(&Value::Null, -32600, "Invalid empty batch")));
        }
        let replies: Vec<Value> = items.iter().filter_map(|i| handle_one(eng, i)).collect();
        return if replies.is_empty() { (202, None) } else { (200, Some(Value::Array(replies))) };
    }
    match handle_one(eng, payload) {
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

fn handle_one(eng: &Arc<Engine>, req: &Value) -> Option<Value> {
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
            ok(&id, json!({
                "protocolVersion": ver, "capabilities": {"tools": {"listChanged": false}},
                "serverInfo": {"name": "listening-room-web", "title": "听音室 · 无损流媒体与多存储源中心", "version": "2.0.0"},
            }))
        }
        "ping" => ok(&id, json!({})),
        "tools/list" => ok(&id, json!({"tools": *TOOLS})),
        "resources/list" => ok(&id, json!({"resources": []})),
        "prompts/list" => ok(&id, json!({"prompts": []})),
        "tools/call" => {
            let name = util::st(&params, "name");
            let args = params.get("arguments").filter(|a| a.is_object()).cloned().unwrap_or(json!({}));
            if name.is_empty() {
                return Some(err(&id, -32602, "Missing tool name"));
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
    Ok(eng.handle_control(&body, DEFAULT_SESSION_KEY, "", true, None)?)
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
                "seek" => ctl(eng, json!({"op": "seek", "ms": util::py_int(&val, 0), "slim": true})),
                "volume" => ctl(eng, json!({"op": "volume", "value": n(80), "slim": true})),
                "quality" => ctl(eng, json!({"op": "quality", "value": n(3), "slim": true})),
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
            if query.is_empty() {
                return Err(inv("query 不能为空".into()));
            }
            let dict_pairs = eng.store.zh_dict_pairs();
            let one = |plat: &str| -> Result<Vec<Value>, ToolErr> {
                if plat == "local" {
                    if kind == "TRACK" {
                        let r = ctl(eng, json!({"op": "library", "action": "local", "query": query, "offset": offset, "includeClassical": true}))?;
                        let mut hits = util::as_arr(r.get("tracks")).to_vec();
                        // If track title/artist/album search still empty, fall back to quick-search (includes lyrics FTS & broad recall)
                        if hits.is_empty() && offset == 0 {
                            if let Ok(qs) = ctl(eng, json!({"op": "library", "action": "quick-search", "query": query})) {
                                hits = util::as_arr(qs.get("tracks")).to_vec();
                                if hits.is_empty() {
                                    hits = util::as_arr(qs.get("lyrics")).to_vec();
                                }
                            }
                        }
                        return Ok(hits);
                    }
                    let cat = match kind.as_str() {
                        "ALBUM" => 1,
                        "ARTIST" => 3,
                        _ => 0,
                    };
                    let r = ctl(eng, json!({"op": "library", "action": "local", "category": cat, "query": query, "offset": offset, "includeClassical": true}))?;
                    return Ok(if cat != 0 {
                        let mut groups = util::as_arr(r.get("groups")).to_vec();
                        if groups.is_empty() && offset == 0 {
                            if let Ok(qs) = ctl(eng, json!({"op": "library", "action": "quick-search", "query": query})) {
                                let qs_key = if cat == 1 { "albums" } else { "artists" };
                                groups = util::as_arr(qs.get(qs_key)).to_vec();
                            }
                        }
                        groups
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
                            .collect()
                    });
                }
                let act = if kind == "TRACK" { format!("{plat}-search") } else { format!("{plat}-collections") };
                let r = ctl(eng, json!({"op": "library", "action": act, "kind": kind, "query": query, "offset": offset}))?;
                let items = if kind == "TRACK" { r.get("tracks") } else { r.get("collections") };
                let mut out: Vec<Value> = util::as_arr(items).iter().take(25).cloned().collect();
                // Cross-language fallback for online platforms (e.g., Chinese query on TIDAL/Qobuz -> retry with English alias;
                // or English query on NetEase -> retry with Chinese alias)
                if out.is_empty() && offset == 0 {
                    if let Some(alt_q) = crate::text::alternate_script_query(&query, plat != "netease", &dict_pairs) {
                        if let Ok(r2) = ctl(eng, json!({"op": "library", "action": act, "kind": kind, "query": alt_q, "offset": 0})) {
                            let items2 = if kind == "TRACK" { r2.get("tracks") } else { r2.get("collections") };
                            out = util::as_arr(items2).iter().take(25).cloned().collect();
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
                        res.insert(p.into(), Value::Array(items.into_iter().take(15).collect()));
                    }
                    Err(ToolErr::Invalid(m) | ToolErr::Failed(m)) => {
                        errs.insert(p.into(), json!(m));
                    }
                }
            }
            Ok(json!({"source": "all", "kind": kind, "results": res, "errors": errs}))
        }
        "music_album_tracks" => {
            let src = util::s(a, "source").to_lowercase();
            let aid = util::st(a, "album_id");
            let kind = util::or(util::s(a, "kind"), "ALBUM").to_uppercase();
            if !ONLINE.contains(&src.as_str()) || aid.is_empty() {
                return Err(inv("需要有效的 source 与 album_id".into()));
            }
            if src == "local" {
                if kind == "PLAYLIST" {
                    return ctl(eng, json!({"op": "library", "action": "local", "playlist": aid, "includeClassical": true}));
                }
                if kind == "ARTIST" {
                    let res = ctl(eng, json!({"op": "library", "action": "local", "category": 3, "group": aid, "limit": 500, "includeClassical": true}))?;
                    if util::as_arr(res.get("tracks")).is_empty() {
                        return ctl(eng, json!({"op": "library", "action": "local", "artist": aid, "limit": 500, "includeClassical": true}));
                    }
                    return Ok(res);
                }
                return ctl(eng, json!({"op": "library", "action": "local", "category": 1, "group": aid, "limit": 500, "includeClassical": true}));
            }
            ctl(eng, json!({"op": "library", "action": format!("{src}-collection"), "kind": kind, "collection": aid}))
        }
        "classical_hall_browse" => {
            let mut body = json!({"op": "library", "action": "classical"});
            if util::b(a, "album_key") {
                body["albumKey"] = json!(util::s(a, "album_key"));
            }
            if util::b(a, "query") {
                body["query"] = json!(util::s(a, "query"));
            }
            ctl(eng, body)
        }
        "music_lyrics" => {
            let tid = a.get("track_id").map(|v| util::py_int(v, 0)).ok_or_else(|| ToolErr::Failed("'track_id'".into()))?;
            if util::b(a, "guide") {
                return ctl(eng, json!({"op": "library", "action": "listening-guide", "id": tid}));
            }
            ctl(eng, json!({"op": "library", "action": "lyrics", "id": tid}))
        }
        "music_download" => {
            let src = util::s(a, "source").to_lowercase();
            if !["tidal", "qobuz", "netease"].contains(&src.as_str()) {
                return Err(inv("source 必须为 tidal、qobuz 或 netease".into()));
            }
            let mut body = json!({"op": "download", "source": src, "quality": "BEST"});
            if util::b(a, "target_source_id") {
                body["targetSourceId"] = json!(util::st(a, "target_source_id"));
            }
            match (a.get("tracks").filter(|t| util::truthy(t)), a.get("track_ids").filter(|t| util::truthy(t))) {
                (Some(Value::Array(tracks)), _) => {
                    if src == "netease" {
                        body["netease"] = json!(tracks);
                    } else {
                        body["ids"] = json!(tracks.iter().filter(|t| t.get("id").is_some()).map(|t| util::py_int(&t["id"], 0)).collect::<Vec<_>>());
                    }
                }
                (_, Some(Value::Array(ids))) => body["ids"] = json!(ids.iter().map(|x| util::py_int(x, 0)).collect::<Vec<_>>()),
                _ if util::b(a, "album_id") => body["album"] = json!(util::st(a, "album_id")),
                _ if util::b(a, "playlist_id") => body["playlist"] = json!(util::st(a, "playlist_id")),
                _ => return Err(inv("请至少提供 track_ids、tracks、album_id 或 playlist_id 之一".into())),
            }
            Ok(eng.downloads.enqueue_request(&body)?)
        }
        "download_tasks" => {
            let act = util::or(util::s(a, "action"), "list");
            let limit = util::i(a, "limit", 100);
            match act.as_str() {
                "list" => Ok(eng.downloads.list_jobs(limit)),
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
                "scan" => ctl(eng, json!({"op": "sources", "action": "scan", "id": util::s(a, "id"), "full": util::b(a, "full")})),
                "refresh_paths" => ctl(eng, json!({
                    "op": "sources",
                    "action": "refresh_paths",
                    "id": util::s(a, "id"),
                    "paths": a.get("paths").cloned().unwrap_or(json!([])),
                    "trackIds": a.get("track_ids").cloned().unwrap_or(json!([])),
                    "probeTags": a.get("probe_tags").map(util::truthy).unwrap_or(true),
                })),
                "delete" => ctl(eng, json!({"op": "sources", "action": "delete", "id": util::s(a, "id")})),
                "webdav_list" => ctl(eng, json!({"op": "sources", "action": "webdav-list"})),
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
                    "rateLimited": util::b(a, "rate_limited"), "keepPassword": true, "scanNow": true,
                    "config": a.get("config").filter(|c| util::truthy(c)).cloned().unwrap_or(json!({})),
                })),
                _ => Err(inv(format!("未知 storage_sources action: {act}"))),
            }
        }
        "streaming_manage" => {
            let hub = &eng.hub;
            let act = util::or(util::s(a, "action"), "status");
            match act.as_str() {
                "status" => Ok(hub.status_summary()),
                "set_proxy" => {
                    let url = util::s(a, "proxy_url");
                    let en = a.get("proxy_enabled").map(util::truthy).unwrap_or(!url.is_empty());
                    let cfg = hub.save_proxy_config(en, &url, a.get("scopes"))?;
                    Ok(json!({"proxy": cfg, "status": hub.status_summary()}))
                }
                "test_proxy" => {
                    let cur = hub.get_proxy_config();
                    let url = if a.get("proxy_url").is_some() { util::py_str(&a["proxy_url"]) } else { util::s(&cur, "url") };
                    let en = if a.get("proxy_enabled").is_some() { util::b(a, "proxy_enabled") } else { util::b(&cur, "enabled") };
                    Ok(hub.test_proxy(&url, en, a.get("scopes"))?)
                }
                "qobuz_login" => {
                    let st = hub.qobuz_login("", "", &util::s(a, "credential"), "")?;
                    Ok(json!({"status": st, "addedCount": st.get("addedCount").cloned().unwrap_or(json!(1)), "resumedDownloads": eng.downloads.on_platform_reauthenticated("qobuz")}))
                }
                "qobuz_remove" => Ok(json!({"status": hub.qobuz_remove_account(&util::or(util::s(a, "credential"), "__dead__"))})),
                "tidal_token" => {
                    let st = hub.tidal_login_token(&util::s(a, "credential"), &util::s(a, "refresh_token"))?;
                    Ok(json!({"status": st, "resumedDownloads": eng.downloads.on_platform_reauthenticated("tidal")}))
                }
                "netease_cookie" => {
                    let mut r = hub.netease_login_cookie(&util::s(a, "credential"))?;
                    r["resumedDownloads"] = json!(eng.downloads.on_platform_reauthenticated("netease"));
                    Ok(r)
                }
                _ => Err(inv(format!("未知 streaming_manage action: {act}"))),
            }
        }
        "central_relay_manage" => {
            let act = util::or(util::s(a, "action"), "status");
            match act.as_str() {
                "status" => ctl(eng, json!({"op": "central-relay", "action": "status"})),
                "login" => ctl(eng, json!({
                    "op": "central-relay", "action": "login", "origin": util::or(util::s(a, "origin"), "https://music.5ifly.art"),
                    "deviceName": util::or(util::s(a, "device_name"), "家庭无损音乐服务器"), "username": util::s(a, "username"), "password": util::s(a, "password"),
                })),
                "disconnect" => ctl(eng, json!({"op": "central-relay", "action": "disconnect"})),
                _ => Err(inv(format!("未知 central_relay_manage action: {act}"))),
            }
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
                "issues" => Ok(z.issues_checked(&json!({
                    "status": util::or(util::s(a, "status"), "review"),
                    "limit": util::i(a, "limit", 200),
                    "artistId": artist_id,
                    "jobId": job_id,
                }))?),
                "rollback" => Ok(z.rollback(&json!({
                    "jobId": job_id,
                    "artistId": artist_id,
                    "confirm": util::b(a, "confirm"),
                }), "MCP")?),
                _ => Err(inv(format!("未知 library_zh_names action: {act}"))),
            }
        }
        _ => Err(inv(format!("Unknown tool: {name}"))),
    }
}

/// Unused helper kept for API symmetry with other modules.
pub fn _api_result_marker(_: ApiResult<()>) {}
