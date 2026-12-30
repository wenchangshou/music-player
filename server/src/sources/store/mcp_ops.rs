//! MCP-oriented library operations: playlist health audit, scoped broken-link repair
//! with per-item reasons, single & batch playlist management with per-item results,
//! deterministic genre organization (no auto-guessing), sanitized backup export, and
//! persistent change manifests with per-batch rollback.

use super::{ids_json, mjson, parse_meta, Store};
use crate::util::{self, ApiError, ApiResult};
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Map, Value};
use std::collections::{BTreeMap, HashMap, HashSet};

const FAVORITES_PLAYLIST: &str = "♥ 我喜欢的音乐";

fn new_batch_id(prefix: &str) -> String {
    let ts = chrono::Utc::now().format("%Y%m%d_%H%M%S");
    format!("{prefix}_{ts}_{}", util::token_hex(4))
}

pub(super) fn next_batch_id_pub(prefix: &str) -> String {
    new_batch_id(prefix)
}

pub fn is_unknown_genre(raw: &str) -> bool {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return true;
    }
    matches!(
        trimmed.to_lowercase().as_str(),
        "未知" | "未知流派" | "unknown" | "none" | "n/a" | "null" | "-"
    )
}

pub fn display_genre_label(raw: &str) -> String {
    if is_unknown_genre(raw) {
        "未知".to_string()
    } else {
        crate::mirror::heur::canonical_genre(raw)
    }
}

pub fn normalize_genre_for_storage(raw: &str) -> String {
    if is_unknown_genre(raw) {
        String::new()
    } else {
        util::clip(raw.trim(), 64)
    }
}

fn playlist_exists_locked(db: &Connection, name: &str) -> bool {
    db.query_row("SELECT 1 FROM playlists WHERE name = ?", [name], |r| r.get::<_, i64>(0))
        .optional()
        .ok()
        .flatten()
        .is_some()
}

fn playlist_snapshot_locked(db: &Connection, name: &str) -> Value {
    let existed = playlist_exists_locked(db, name);
    if !existed {
        return json!({
            "name": name,
            "existed": false,
            "description": "",
            "coverUrl": "",
            "items": [],
        });
    }
    let (desc, cover, items) = Store::load_hybrid_items_locked(db, name);
    json!({
        "name": name,
        "existed": true,
        "description": desc,
        "coverUrl": cover,
        "items": items,
    })
}

fn record_batch_locked(
    db: &Connection,
    batch_id: &str,
    kind: &str,
    summary: &str,
    actor: &str,
    manifest: &Value,
    rollback: &Value,
) -> ApiResult<()> {
    db.execute(
        "INSERT INTO mcp_change_batches (batch_id, kind, summary, actor, status, manifest_json, rollback_json, created_at, rolled_back_at)
         VALUES (?, ?, ?, ?, 'applied', ?, ?, ?, 0)",
        params![
            batch_id,
            kind,
            summary,
            actor,
            util::to_json(manifest),
            util::to_json(rollback),
            util::now_secs(),
        ],
    )?;
    Ok(())
}

pub fn is_sensitive_kv_key(key: &str) -> bool {
    let k = key.trim().to_lowercase();
    if matches!(
        k.as_str(),
        "mcp_api_token"
            | "mcp_readonly_api_token"
            | "lan_pair_token"
            | "ai_config"
            | "tidal_session"
            | "qobuz_session"
            | "qobuz_accounts"
            | "netease_session"
            | "central_relay_config"
            | "streaming_proxy"
            | "alert_webhook_url"
    ) {
        return true;
    }
    if k.starts_with("share_link:") {
        return true;
    }
    const SENSITIVE_PARTS: &[&str] = &[
        "token",
        "secret",
        "password",
        "passwd",
        "cookie",
        "apikey",
        "api_key",
        "credential",
        "music_u",
        "authorization",
    ];
    SENSITIVE_PARTS.iter().any(|p| k.contains(p))
}

fn is_sensitive_field_name(key: &str) -> bool {
    let k = key.trim().to_lowercase();
    matches!(
        k.as_str(),
        "token"
            | "apikey"
            | "api_key"
            | "password"
            | "passwd"
            | "secret"
            | "accesstoken"
            | "access_token"
            | "refreshtoken"
            | "refresh_token"
            | "cookie"
            | "music_u"
            | "authorization"
            | "credential"
            | "credentials"
            | "mcp_api_token"
            | "lan_pair_token"
            | "sessionkey"
            | "session_token"
    ) || k.ends_with("_token")
        || k.ends_with("_secret")
        || k.ends_with("_password")
        || k.ends_with("_apikey")
        || k.ends_with("apikey")
        || k.ends_with("password")
}

fn redact_url_credentials(s: &str) -> Option<String> {
    if !s.contains("://") || !s.contains('@') {
        return None;
    }
    let mut parsed = url::Url::parse(s.trim()).ok()?;
    if parsed.username().is_empty() && parsed.password().is_none() {
        return None;
    }
    let _ = parsed.set_username("REDACTED");
    let _ = parsed.set_password(None);
    Some(parsed.to_string())
}

/// Recursively scrub secret-looking fields and embedded URL credentials from JSON values returned through MCP.
pub fn redact_json_secrets(val: &mut Value) {
    match val {
        Value::Object(map) => {
            for (k, v) in map.iter_mut() {
                if is_sensitive_field_name(k) {
                    if !v.is_null() && v != &json!("") && v != &json!(false) {
                        *v = json!("[REDACTED]");
                    }
                } else {
                    redact_json_secrets(v);
                }
            }
        }
        Value::Array(arr) => {
            for item in arr.iter_mut() {
                redact_json_secrets(item);
            }
        }
        Value::String(s) => {
            if let Some(cleaned) = redact_url_credentials(s) {
                *s = cleaned;
            }
        }
        _ => {}
    }
}

pub(crate) fn value_contains_secret(val: &Value) -> bool {
    match val {
        Value::Object(map) => map.iter().any(|(k, v)| {
            (is_sensitive_field_name(k) && !v.is_null() && v != &json!("")) || value_contains_secret(v)
        }),
        Value::Array(arr) => arr.iter().any(value_contains_secret),
        Value::String(s) => {
            let low = s.to_lowercase();
            low.contains("music_u=") || low.contains("bearer ") || low.contains("sk-")
        }
        _ => false,
    }
}

fn playlist_status_label(stored: usize, resolvable: usize, missing: usize) -> &'static str {
    if stored == 0 {
        "empty"
    } else if missing == 0 {
        "healthy"
    } else if resolvable == 0 {
        "broken"
    } else {
        "degraded"
    }
}

impl Store {
    // ------------------------------------------------------------------ 1. Playlist health audit

    pub fn playlist_health_list(
        &self,
        only_broken: bool,
        query: &str,
        offset: usize,
        limit: usize,
    ) -> Value {
        let mirror = self.mirror_entry();
        let db = self.read_db();
        let names: Vec<String> = db
            .prepare("SELECT name FROM playlists ORDER BY updated_at DESC, name ASC")
            .and_then(|mut s| s.query_map([], |r| r.get::<_, String>(0)).map(|it| it.flatten().collect()))
            .unwrap_or_default();
        let q = query.trim().to_lowercase();
        let mut all = Vec::new();
        let mut total_stored = 0usize;
        let mut total_resolvable = 0usize;
        let mut total_missing = 0usize;
        let mut broken_playlists = 0usize;

        for name in names {
            let (desc, cov, items) = Self::load_hybrid_items_locked(&db, &name);
            let stored = items.len();
            let local_n = items
                .iter()
                .filter(|v| {
                    let id = util::i(v, "id", 0);
                    id < 0 && mirror.as_ref().and_then(|entry| entry.track(id)).is_some()
                })
                .count();
            let online_n = items.iter().filter(|v| util::i(v, "id", 0) > 0).count();
            let resolvable = local_n + online_n;
            let missing = stored.saturating_sub(resolvable);
            let status = playlist_status_label(stored, resolvable, missing);

            total_stored += stored;
            total_resolvable += resolvable;
            total_missing += missing;
            if missing > 0 {
                broken_playlists += 1;
            }
            if only_broken && missing == 0 {
                continue;
            }
            if !q.is_empty()
                && !name.to_lowercase().contains(&q)
                && !desc.to_lowercase().contains(&q)
            {
                continue;
            }
            all.push(json!({
                "name": name,
                "description": desc,
                "coverUrl": cov,
                "storedCount": stored,
                "resolvableCount": resolvable,
                "count": resolvable,
                "localCount": local_n,
                "onlineCount": online_n,
                "missingCount": missing,
                "status": status,
            }));
        }
        let filtered_total = all.len();
        let limit = limit.clamp(1, 200);
        let page: Vec<Value> = all.into_iter().skip(offset).take(limit).collect();
        let has_more = offset + page.len() < filtered_total;
        let favs = self.favorite_track_ids();

        json!({
            "ok": true,
            "totalPlaylists": filtered_total,
            "brokenPlaylists": broken_playlists,
            "totalStored": total_stored,
            "totalResolvable": total_resolvable,
            "totalMissing": total_missing,
            "favoritesCount": favs.len(),
            "offset": offset,
            "limit": limit,
            "hasMore": has_more,
            "playlists": page,
        })
    }

    pub fn playlist_health_detail(
        &self,
        name: &str,
        offset: usize,
        limit: usize,
        include_missing: bool,
    ) -> ApiResult<Value> {
        let clean = name.trim();
        if clean.is_empty() {
            return util::fail(400, "歌单名称不能为空");
        }
        let limit = limit.clamp(1, 500);
        if clean == FAVORITES_PLAYLIST {
            let favs = self.favorite_track_ids();
            let all_tracks: Vec<Value> = favs.iter().filter_map(|id| self.get_remote_track(*id)).collect();
            let total = all_tracks.len();
            let page: Vec<Value> = all_tracks.into_iter().skip(offset).take(limit).collect();
            let has_more = offset + page.len() < total;
            return Ok(json!({
                "ok": true,
                "name": clean,
                "isSystem": true,
                "description": "你标星喜爱的云端曲库曲目",
                "coverUrl": "",
                "storedCount": total,
                "resolvableCount": total,
                "total": total,
                "localCount": total,
                "onlineCount": 0,
                "missingCount": 0,
                "status": if total == 0 { "empty" } else { "healthy" },
                "offset": offset,
                "limit": limit,
                "hasMore": has_more,
                "tracks": page,
                "missingItems": [],
            }));
        }
        let (desc, cover_url, items) = {
            let db = self.read_db();
            if !playlist_exists_locked(&db, clean) {
                return util::fail(404, format!("歌单「{clean}」不存在"));
            }
            Self::load_hybrid_items_locked(&db, clean)
        };
        let local_index: HashMap<(String, String), i64> = self
            .mirror_entry()
            .map(|e| {
                let mut map = HashMap::with_capacity(e.tracks.len());
                for t in &e.tracks {
                    let tk = crate::text::to_simplified(&t.title).to_lowercase().trim().to_string();
                    let ak = crate::text::to_simplified(&t.artist).to_lowercase().trim().to_string();
                    if !tk.is_empty() {
                        map.entry((tk, ak)).or_insert(t.id);
                    }
                }
                map
            })
            .unwrap_or_default();

        let stored_count = items.len();
        let mut resolvable_tracks = Vec::with_capacity(stored_count);
        let mut missing_items = Vec::new();
        let mut local_count = 0usize;
        let mut online_count = 0usize;

        for (pos, item) in items.into_iter().enumerate() {
            let id = util::i(&item, "id", 0);
            if id < 0 {
                if let Some(mut tr) = self.get_remote_track(id) {
                    if let Some(obj) = tr.as_object_mut() {
                        obj.insert("playlistIndex".into(), json!(pos));
                    }
                    resolvable_tracks.push(tr);
                    local_count += 1;
                } else {
                    let title = util::st(&item, "title");
                    let artist = util::st(&item, "artist");
                    let album = util::st(&item, "album");
                    let duration = util::i(&item, "duration", 0);
                    let has_snap = duration > 0 && !title.is_empty() && !artist.is_empty() && !album.is_empty();
                    missing_items.push(json!({
                        "playlistIndex": pos,
                        "id": id,
                        "kind": "local",
                        "title": title,
                        "artist": artist,
                        "album": album,
                        "duration": duration,
                        "hasSnapshot": has_snap,
                    }));
                }
            } else if id > 0 {
                let mut tr = item.clone();
                let tk = crate::text::to_simplified(&util::st(&tr, "title")).to_lowercase().trim().to_string();
                let ak = crate::text::to_simplified(&util::st(&tr, "artist")).to_lowercase().trim().to_string();
                if let Some(&archived_id) = local_index.get(&(tk, ak)) {
                    if let Some(mut local_tr) = self.get_remote_track(archived_id) {
                        if let Some(obj) = local_tr.as_object_mut() {
                            obj.insert("playlistIndex".into(), json!(pos));
                        }
                        resolvable_tracks.push(local_tr);
                        local_count += 1;
                        continue;
                    }
                }
                if let Some(obj) = tr.as_object_mut() {
                    obj.insert("isLocal".into(), json!(false));
                    obj.insert("hybridOnline".into(), json!(true));
                    obj.insert("playlistIndex".into(), json!(pos));
                }
                resolvable_tracks.push(tr);
                online_count += 1;
            }
        }
        let resolvable_count = resolvable_tracks.len();
        let missing_count = missing_items.len();
        let status = playlist_status_label(stored_count, resolvable_count, missing_count);
        let page: Vec<Value> = resolvable_tracks.into_iter().skip(offset).take(limit).collect();
        let has_more = offset + page.len() < resolvable_count;

        Ok(json!({
            "ok": true,
            "name": clean,
            "description": desc,
            "coverUrl": cover_url,
            "storedCount": stored_count,
            "resolvableCount": resolvable_count,
            "total": resolvable_count,
            "localCount": local_count,
            "onlineCount": online_count,
            "missingCount": missing_count,
            "status": status,
            "offset": offset,
            "limit": limit,
            "hasMore": has_more,
            "tracks": page,
            "missingItems": if include_missing { Value::Array(missing_items) } else { json!([]) },
        }))
    }

    // ------------------------------------------------------------------ 2. Scoped broken link repair

    pub fn repair_playlist_links_scoped(
        &self,
        target_names: Option<&[String]>,
        apply: bool,
        actor: &str,
    ) -> ApiResult<Value> {
        fn key(title: &str, artist: &str, album: &str) -> Option<(String, String, String)> {
            let norm = |s: &str| crate::text::to_simplified(s.trim()).to_lowercase();
            let k = (norm(title), norm(artist), norm(album));
            (!k.0.is_empty() && !k.1.is_empty() && !k.2.is_empty()).then_some(k)
        }
        let entry = self
            .mirror_entry()
            .ok_or_else(|| ApiError::new(503, "曲库索引尚未就绪"))?;
        let mut candidates: HashMap<(String, String, String), Vec<(i64, i64)>> = HashMap::new();
        for t in &entry.tracks {
            if t.duration > 0 {
                if let Some(k) = key(&t.title, &t.artist, &t.album) {
                    candidates.entry(k).or_default().push((t.id, t.duration));
                }
            }
        }
        let mut db = self.db();
        let tx = db.transaction()?;
        {
            let mut st = tx.prepare("SELECT id, meta_json FROM source_tracks")?;
            let rows = st.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))?;
            for row in rows {
                let (id, raw) = row?;
                if entry.track(id).is_none() {
                    continue;
                }
                let meta = util::parse_json_or(&raw, json!({}));
                let duration = util::i(&meta, "duration", 0);
                if duration <= 0 {
                    continue;
                }
                if let Some(k) = key(
                    &util::st(&meta, "title"),
                    &util::st(&meta, "artist"),
                    &util::st(&meta, "album"),
                ) {
                    candidates.entry(k).or_default().push((id, duration));
                }
            }
        }
        let mut history: HashMap<i64, (String, String, String, i64)> = HashMap::new();
        {
            let mut st = tx.prepare(
                "SELECT track_id, title, artist, album, duration_ms FROM play_events ORDER BY played_at DESC, id DESC",
            )?;
            let rows = st.query_map([], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, i64>(4)?,
                ))
            })?;
            for row in rows {
                let (id, title, artist, album, duration_ms) = row?;
                if id < 0 && duration_ms >= 1000 && key(&title, &artist, &album).is_some() {
                    history.entry(id).or_insert((title, artist, album, duration_ms / 1000));
                }
            }
        }

        let mut not_found: Vec<String> = Vec::new();
        let names: Vec<String> = match target_names {
            Some(list) if !list.is_empty() => {
                let mut seen = HashSet::new();
                let mut existing = Vec::new();
                for raw in list {
                    let clean = raw.trim().to_string();
                    if clean.is_empty() || !seen.insert(clean.clone()) {
                        continue;
                    }
                    if playlist_exists_locked(&tx, &clean) {
                        existing.push(clean);
                    } else {
                        not_found.push(clean);
                    }
                }
                if existing.is_empty() && !not_found.is_empty() {
                    return util::fail(404, format!("指定歌单不存在: {}", not_found.join(", ")));
                }
                existing
            }
            _ => {
                let mut st = tx.prepare("SELECT name FROM playlists ORDER BY name")?;
                let rows = st.query_map([], |r| r.get::<_, String>(0))?;
                rows.collect::<rusqlite::Result<Vec<_>>>()?
            }
        };

        let mut report = Vec::new();
        let mut total_missing = 0usize;
        let mut total_relinked = 0usize;
        let mut total_ambiguous = 0usize;
        let mut total_unmatched = 0usize;
        let mut rollback_snapshots: Vec<Value> = Vec::new();
        let mut manifest_changes: Vec<Value> = Vec::new();

        for name in names {
            let pre_snapshot = if apply { Some(playlist_snapshot_locked(&tx, &name)) } else { None };
            let (desc, cover, mut items) = Self::load_hybrid_items_locked(&tx, &name);
            let mut present: HashSet<i64> = items.iter().map(|v| util::i(v, "id", 0)).collect();
            let mut missing = 0usize;
            let mut relinked = 0usize;
            let mut ambiguous = 0usize;
            let mut unmatched = 0usize;
            let mut item_details = Vec::new();
            let mut samples = Vec::new();

            for (pos, item) in items.iter_mut().enumerate() {
                let id = util::i(item, "id", 0);
                if id >= 0 {
                    continue;
                }
                if let Some(t) = entry.track(id) {
                    if apply {
                        *item = json!({"id":id, "kind":"local", "title":t.title, "artist":t.artist, "album":t.album, "duration":t.duration});
                    }
                    continue;
                }
                missing += 1;
                let snap_title = util::st(item, "title");
                let snap_artist = util::st(item, "artist");
                let snap_album = util::st(item, "album");
                let snap_duration = util::i(item, "duration", 0);
                let (snapshot, matched_by) = if snap_duration > 0 && key(&snap_title, &snap_artist, &snap_album).is_some() {
                    (Some((snap_title.clone(), snap_artist.clone(), snap_album.clone(), snap_duration)), "snapshot")
                } else if let Some(h) = history.get(&id).cloned() {
                    (Some(h), "play_history")
                } else {
                    (None, "")
                };

                let Some((title, artist, album, duration)) = snapshot else {
                    unmatched += 1;
                    item_details.push(json!({
                        "playlistIndex": pos,
                        "fromId": id,
                        "status": "unmatched",
                        "reason": "no_snapshot_or_history",
                        "reasonText": "缺少完整的曲目快照（曲名/艺人/专辑/时长）且播放历史中无记录，已保留原引用",
                        "title": snap_title,
                        "artist": snap_artist,
                        "album": snap_album,
                        "duration": snap_duration,
                    }));
                    continue;
                };
                let Some(k) = key(&title, &artist, &album) else {
                    unmatched += 1;
                    item_details.push(json!({
                        "playlistIndex": pos,
                        "fromId": id,
                        "status": "unmatched",
                        "reason": "no_snapshot_or_history",
                        "reasonText": "曲目快照信息不完整，已保留原引用",
                        "title": title,
                        "artist": artist,
                        "album": album,
                        "duration": duration,
                    }));
                    continue;
                };
                let Some(raw_cands) = candidates.get(&k) else {
                    unmatched += 1;
                    item_details.push(json!({
                        "playlistIndex": pos,
                        "fromId": id,
                        "status": "unmatched",
                        "reason": "not_in_index",
                        "reasonText": "在当前曲库索引中未找到同曲名/艺人/专辑的曲目，已保留原引用",
                        "matchedBy": matched_by,
                        "title": title,
                        "artist": artist,
                        "album": album,
                        "duration": duration,
                    }));
                    continue;
                };
                let found: HashSet<i64> = raw_cands
                    .iter()
                    .filter(|(_, seconds)| (*seconds - duration).abs() <= 3)
                    .map(|(cid, _)| *cid)
                    .collect();
                if found.is_empty() {
                    unmatched += 1;
                    item_details.push(json!({
                        "playlistIndex": pos,
                        "fromId": id,
                        "status": "unmatched",
                        "reason": "duration_mismatch",
                        "reasonText": "索引中存在同曲名/艺人/专辑曲目，但时长相差超过 3 秒，已保留原引用",
                        "matchedBy": matched_by,
                        "title": title,
                        "artist": artist,
                        "album": album,
                        "duration": duration,
                    }));
                    continue;
                }
                if found.len() > 1 {
                    ambiguous += 1;
                    let mut cand_ids: Vec<i64> = found.into_iter().collect();
                    cand_ids.sort_unstable();
                    cand_ids.truncate(5);
                    item_details.push(json!({
                        "playlistIndex": pos,
                        "fromId": id,
                        "status": "ambiguous",
                        "reason": "multiple_candidates",
                        "reasonText": "索引中存在多个同曲名/艺人/专辑且时长相近的候选曲目，无法唯一确认，已保留原引用",
                        "matchedBy": matched_by,
                        "candidateIds": cand_ids,
                        "title": title,
                        "artist": artist,
                        "album": album,
                        "duration": duration,
                    }));
                    continue;
                }
                let new_id = *found.iter().next().unwrap();
                if present.contains(&new_id) {
                    ambiguous += 1;
                    item_details.push(json!({
                        "playlistIndex": pos,
                        "fromId": id,
                        "status": "ambiguous",
                        "reason": "duplicate_in_playlist",
                        "reasonText": "唯一匹配到的目标曲目已存在于该歌单中，为避免重复已保留原引用",
                        "matchedBy": matched_by,
                        "candidateIds": [new_id],
                        "title": title,
                        "artist": artist,
                        "album": album,
                        "duration": duration,
                    }));
                    continue;
                }
                let Some(t) = entry.track(new_id) else {
                    unmatched += 1;
                    continue;
                };
                if samples.len() < 5 {
                    samples.push(json!({"title": title, "artist": artist, "album": album}));
                }
                present.insert(new_id);
                relinked += 1;
                let entry_rec = json!({
                    "playlist": name,
                    "playlistIndex": pos,
                    "fromId": id,
                    "toId": new_id,
                    "status": if apply { "relinked" } else { "recoverable" },
                    "matchedBy": matched_by,
                    "title": title,
                    "artist": artist,
                    "album": album,
                    "duration": duration,
                });
                item_details.push(entry_rec.clone());
                if apply {
                    manifest_changes.push(entry_rec);
                    *item = json!({"id":new_id, "kind":"local", "title":t.title, "artist":t.artist, "album":t.album, "duration":t.duration});
                }
            }
            if apply {
                if relinked > 0 {
                    if let Some(snap) = pre_snapshot {
                        rollback_snapshots.push(snap);
                    }
                }
                Self::save_hybrid_playlist_locked(&tx, &name, &desc, &cover, &items)?;
            }
            total_missing += missing;
            total_relinked += relinked;
            total_ambiguous += ambiguous;
            total_unmatched += unmatched;
            report.push(json!({
                "name": name,
                "missing": missing,
                "recoverable": relinked,
                "relinked": if apply { relinked } else { 0 },
                "ambiguous": ambiguous,
                "unmatched": unmatched,
                "remaining": missing.saturating_sub(relinked),
                "samples": samples,
                "items": item_details,
            }));
        }

        let batch_id = if apply && !rollback_snapshots.is_empty() {
            let bid = new_batch_id("plfix");
            let summary = format!(
                "歌单失效引用修复：{} 个歌单共修复 {} 首",
                rollback_snapshots.len(),
                total_relinked
            );
            record_batch_locked(
                &tx,
                &bid,
                "playlist_links_repair",
                &summary,
                actor,
                &json!({"changes": manifest_changes, "relinked": total_relinked, "ambiguous": total_ambiguous, "unmatched": total_unmatched}),
                &json!({"type": "playlists", "snapshots": rollback_snapshots}),
            )?;
            Some(bid)
        } else {
            None
        };

        tx.commit()?;
        drop(db);
        if apply {
            self.sync_mirror_from_db();
        }
        Ok(json!({
            "ok": true,
            "applied": apply,
            "batchId": batch_id,
            "missing": total_missing,
            "recoverable": total_relinked,
            "relinked": if apply { total_relinked } else { 0 },
            "ambiguous": total_ambiguous,
            "unmatched": total_unmatched,
            "remaining": total_missing.saturating_sub(total_relinked),
            "notFound": not_found,
            "playlists": report,
        }))
    }

    // ------------------------------------------------------------------ 3. Playlist management (single & batch)

    fn prepare_add_item(&self, raw: &Value) -> Result<Value, (&'static str, String)> {
        let id = util::py_int(raw.get("id").unwrap_or(raw), 0);
        if id == 0 {
            return Err(("invalid", "缺少有效的非零曲目 ID".into()));
        }
        if id < 0 {
            if let Some(track) = self.get_remote_track(id) {
                if let Some(norm) = Self::normalize_hybrid_item(&track) {
                    return Ok(norm);
                }
            }
            return Err(("not_found", format!("当前曲库索引中未找到本地曲目 ID {id}，已跳过以免写入失效引用")));
        }
        let item_obj = if raw.is_object() { raw.clone() } else { json!({"id": id}) };
        Self::normalize_hybrid_item(&item_obj).ok_or_else(|| ("invalid", format!("无法规范化在线曲目 ID {id}")))
    }

    fn execute_single_playlist_op_locked(
        &self,
        db: &Connection,
        op: &Value,
        preview: bool,
        snapshots: &mut HashMap<String, Value>,
        created_names: &mut HashSet<String>,
        changes: &mut Vec<Value>,
    ) -> Value {
        let action = util::st(op, "action").to_lowercase();
        let name = util::clip(util::or(util::st(op, "name"), &util::st(op, "playlist")).trim(), 64);
        if name.is_empty() {
            return json!({"action": action, "name": "", "ok": false, "error": "歌单名称不能为空"});
        }
        if name == FAVORITES_PLAYLIST {
            return json!({"action": action, "name": name, "ok": false, "error": "系统红心收藏歌单请使用 favorite 接口管理"});
        }
        let capture_snapshot = |db: &Connection, target: &str, snapshots: &mut HashMap<String, Value>| {
            snapshots
                .entry(target.to_string())
                .or_insert_with(|| playlist_snapshot_locked(db, target));
        };

        match action.as_str() {
            "create" => {
                if playlist_exists_locked(db, &name) {
                    return json!({"action": "create", "name": name, "ok": false, "error": format!("歌单「{name}」已存在")});
                }
                let desc = util::clip(util::s(op, "description").trim(), 300);
                let cover = util::clip(util::s(op, "cover_url").trim(), 500);
                let raw_items = collect_track_inputs(op);
                let mut cur: Vec<Value> = Vec::new();
                let mut seen: HashSet<i64> = HashSet::new();
                let mut item_results = Vec::new();
                let (mut added, mut skipped, mut failed) = (0usize, 0usize, 0usize);
                for (idx, raw) in raw_items.iter().enumerate() {
                    let raw_id = util::py_int(raw.get("id").unwrap_or(raw), 0);
                    match self.prepare_add_item(raw) {
                        Ok(item) => {
                            let id = util::i(&item, "id", 0);
                            if !seen.insert(id) {
                                skipped += 1;
                                item_results.push(json!({"index": idx, "id": id, "status": "duplicate", "reason": "批次内重复，已自动去重"}));
                            } else {
                                added += 1;
                                let title = util::st(&item, "title");
                                cur.push(item);
                                item_results.push(json!({"index": idx, "id": id, "title": title, "status": "added"}));
                            }
                        }
                        Err((st, reason)) => {
                            failed += 1;
                            item_results.push(json!({"index": idx, "id": raw_id, "status": st, "reason": reason}));
                        }
                    }
                }
                if !preview {
                    capture_snapshot(db, &name, snapshots);
                    created_names.insert(name.clone());
                    if let Err(e) = Self::save_hybrid_playlist_locked(db, &name, &desc, &cover, &cur) {
                        return json!({"action": "create", "name": name, "ok": false, "error": e.message});
                    }
                    changes.push(json!({"action": "create", "name": name, "added": added}));
                }
                json!({
                    "action": "create",
                    "name": name,
                    "ok": true,
                    "preview": preview,
                    "description": desc,
                    "coverUrl": cover,
                    "storedCount": cur.len(),
                    "added": added,
                    "skipped": skipped,
                    "failed": failed,
                    "results": item_results,
                })
            }
            "update_meta" | "rename" => {
                if !playlist_exists_locked(db, &name) {
                    return json!({"action": action, "name": name, "ok": false, "error": format!("歌单「{name}」不存在")});
                }
                let new_name_raw = util::clip(util::st(op, "new_name").trim(), 64);
                let target_name = if new_name_raw.is_empty() { name.clone() } else { new_name_raw };
                if target_name != name && playlist_exists_locked(db, &target_name) {
                    return json!({"action": action, "name": name, "ok": false, "error": format!("目标歌单名「{target_name}」已存在")});
                }
                let (mut desc, mut cov, items) = Self::load_hybrid_items_locked(db, &name);
                let old_desc = desc.clone();
                let old_cov = cov.clone();
                if let Some(d) = op.get("description").and_then(Value::as_str) {
                    desc = util::clip(d.trim(), 300);
                }
                if let Some(c) = op.get("cover_url").or_else(|| op.get("coverUrl")).and_then(Value::as_str) {
                    cov = util::clip(c.trim(), 500);
                }
                let changed = target_name != name || desc != old_desc || cov != old_cov;
                if !preview && changed {
                    capture_snapshot(db, &name, snapshots);
                    if target_name != name {
                        capture_snapshot(db, &target_name, snapshots);
                        created_names.insert(target_name.clone());
                        if let Err(e) = db.execute("DELETE FROM playlists WHERE name = ?", [&name]) {
                            return json!({"action": action, "name": name, "ok": false, "error": e.to_string()});
                        }
                        let _ = db.execute("DELETE FROM playlist_meta WHERE name = ?", [&name]);
                    }
                    if let Err(e) = Self::save_hybrid_playlist_locked(db, &target_name, &desc, &cov, &items) {
                        return json!({"action": action, "name": name, "ok": false, "error": e.message});
                    }
                    changes.push(json!({
                        "action": "update_meta",
                        "fromName": name,
                        "toName": target_name,
                        "descriptionChanged": desc != old_desc,
                        "coverChanged": cov != old_cov,
                        "preservedItems": items.len(),
                    }));
                }
                json!({
                    "action": "update_meta",
                    "name": target_name,
                    "previousName": name,
                    "ok": true,
                    "preview": preview,
                    "changed": changed,
                    "description": desc,
                    "coverUrl": cov,
                    "storedCount": items.len(),
                })
            }
            "delete" => {
                if !playlist_exists_locked(db, &name) {
                    return json!({"action": "delete", "name": name, "ok": false, "error": format!("歌单「{name}」不存在")});
                }
                let (_, _, items) = Self::load_hybrid_items_locked(db, &name);
                if !preview {
                    capture_snapshot(db, &name, snapshots);
                    if let Err(e) = db.execute("DELETE FROM playlists WHERE name = ?", [&name]) {
                        return json!({"action": "delete", "name": name, "ok": false, "error": e.to_string()});
                    }
                    let _ = db.execute("DELETE FROM playlist_meta WHERE name = ?", [&name]);
                    changes.push(json!({"action": "delete", "name": name, "removedEntries": items.len()}));
                }
                json!({
                    "action": "delete",
                    "name": name,
                    "ok": true,
                    "preview": preview,
                    "removedEntries": items.len(),
                })
            }
            "add_tracks" | "remove_tracks" => {
                let is_add = action == "add_tracks";
                let existed = playlist_exists_locked(db, &name);
                if !existed {
                    if !is_add || !util::b(op, "create_if_missing") {
                        return json!({"action": action, "name": name, "ok": false, "error": format!("歌单「{name}」不存在")});
                    }
                }
                let raw_items = collect_track_inputs(op);
                if raw_items.is_empty() {
                    return json!({"action": action, "name": name, "ok": false, "error": "请提供 track_id、track_ids 或 items"});
                }
                let (mut desc, mut cov, mut cur) = if existed {
                    Self::load_hybrid_items_locked(db, &name)
                } else {
                    (String::new(), String::new(), Vec::new())
                };
                let old_desc = desc.clone();
                let old_cov = cov.clone();
                if let Some(d) = op.get("description").and_then(Value::as_str) {
                    desc = util::clip(d.trim(), 300);
                }
                if let Some(c) = op.get("cover_url").or_else(|| op.get("coverUrl")).and_then(Value::as_str) {
                    cov = util::clip(c.trim(), 500);
                }
                let mut item_results = Vec::with_capacity(raw_items.len());
                let (mut succeeded, mut skipped, mut failed) = (0usize, 0usize, 0usize);
                let mut mutated_ids = Vec::new();

                if is_add {
                    let mut seen: HashSet<i64> = cur.iter().map(|v| util::i(v, "id", 0)).collect();
                    for (idx, raw) in raw_items.iter().enumerate() {
                        let raw_id = util::py_int(raw.get("id").unwrap_or(raw), 0);
                        if raw_id != 0 && seen.contains(&raw_id) {
                            skipped += 1;
                            item_results.push(json!({"index": idx, "id": raw_id, "status": "duplicate", "reason": "曲目已存在于歌单中，已自动去重"}));
                            continue;
                        }
                        match self.prepare_add_item(raw) {
                            Ok(item) => {
                                let id = util::i(&item, "id", 0);
                                let title = util::st(&item, "title");
                                seen.insert(id);
                                cur.push(item);
                                succeeded += 1;
                                mutated_ids.push(id);
                                item_results.push(json!({"index": idx, "id": id, "title": title, "status": "added"}));
                            }
                            Err((st, reason)) => {
                                failed += 1;
                                item_results.push(json!({"index": idx, "id": raw_id, "status": st, "reason": reason}));
                            }
                        }
                    }
                } else {
                    let mut remove_set: HashSet<i64> = HashSet::new();
                    let present: HashSet<i64> = cur.iter().map(|v| util::i(v, "id", 0)).collect();
                    let mut seen_req: HashSet<i64> = HashSet::new();
                    for (idx, raw) in raw_items.iter().enumerate() {
                        let id = util::py_int(raw.get("id").unwrap_or(raw), 0);
                        if id == 0 {
                            failed += 1;
                            item_results.push(json!({"index": idx, "id": 0, "status": "invalid", "reason": "缺少有效的非零曲目 ID"}));
                            continue;
                        }
                        if !seen_req.insert(id) {
                            skipped += 1;
                            item_results.push(json!({"index": idx, "id": id, "status": "duplicate", "reason": "请求中重复指定该曲目"}));
                            continue;
                        }
                        if !present.contains(&id) {
                            skipped += 1;
                            item_results.push(json!({"index": idx, "id": id, "status": "not_in_playlist", "reason": "歌单中不存在该曲目 ID"}));
                            continue;
                        }
                        remove_set.insert(id);
                        succeeded += 1;
                        mutated_ids.push(id);
                        item_results.push(json!({"index": idx, "id": id, "status": "removed"}));
                    }
                    cur.retain(|x| !remove_set.contains(&util::i(x, "id", 0)));
                }

                let meta_changed = desc != old_desc || cov != old_cov || !existed;
                let changed = succeeded > 0 || meta_changed;
                if !preview && changed {
                    capture_snapshot(db, &name, snapshots);
                    if !existed {
                        created_names.insert(name.clone());
                    }
                    if let Err(e) = Self::save_hybrid_playlist_locked(db, &name, &desc, &cov, &cur) {
                        return json!({"action": action, "name": name, "ok": false, "error": e.message});
                    }
                    changes.push(json!({
                        "action": action,
                        "name": name,
                        "succeeded": succeeded,
                        "skipped": skipped,
                        "failed": failed,
                        "trackIds": mutated_ids,
                    }));
                }
                let local_n = cur.iter().filter(|v| util::i(v, "id", 0) < 0).count();
                let online_n = cur.len().saturating_sub(local_n);
                json!({
                    "action": action,
                    "name": name,
                    "ok": failed == 0 || succeeded > 0,
                    "preview": preview,
                    "changed": changed,
                    "requested": raw_items.len(),
                    "succeeded": succeeded,
                    "skipped": skipped,
                    "failed": failed,
                    "storedCount": cur.len(),
                    "localStoredCount": local_n,
                    "onlineCount": online_n,
                    "results": item_results,
                })
            }
            "reorder" => {
                if !playlist_exists_locked(db, &name) {
                    return json!({"action": "reorder", "name": name, "ok": false, "error": format!("歌单「{name}」不存在")});
                }
                let ordered_ids: Vec<i64> = util::as_arr(op.get("track_ids").or_else(|| op.get("ids")))
                    .iter()
                    .map(|x| util::py_int(x, 0))
                    .filter(|&i| i != 0)
                    .collect();
                if ordered_ids.is_empty() {
                    return json!({"action": "reorder", "name": name, "ok": false, "error": "请提供 track_ids 排序数组"});
                }
                let (desc, cov, cur) = Self::load_hybrid_items_locked(db, &name);
                let old_order: Vec<i64> = cur.iter().map(|v| util::i(v, "id", 0)).collect();
                let mut order_pos: HashMap<i64, usize> = HashMap::with_capacity(cur.len());
                let mut by_id: HashMap<i64, Value> = HashMap::with_capacity(cur.len());
                for (idx, v) in cur.into_iter().enumerate() {
                    let id = util::i(&v, "id", 0);
                    order_pos.entry(id).or_insert(idx);
                    by_id.insert(id, v);
                }
                let mut next = Vec::with_capacity(by_id.len());
                let mut missing_ids = Vec::new();
                for &id in &ordered_ids {
                    if let Some(v) = by_id.remove(&id) {
                        next.push(v);
                    } else {
                        missing_ids.push(id);
                    }
                }
                let mut rest: Vec<(usize, Value)> = by_id
                    .into_iter()
                    .map(|(k, v)| (order_pos.get(&k).copied().unwrap_or(usize::MAX), v))
                    .collect();
                rest.sort_by_key(|(pos, _)| *pos);
                for (_, v) in rest {
                    next.push(v);
                }
                let new_order: Vec<i64> = next.iter().map(|v| util::i(v, "id", 0)).collect();
                let changed = new_order != old_order;
                if !preview && changed {
                    capture_snapshot(db, &name, snapshots);
                    if let Err(e) = Self::save_hybrid_playlist_locked(db, &name, &desc, &cov, &next) {
                        return json!({"action": "reorder", "name": name, "ok": false, "error": e.message});
                    }
                    changes.push(json!({"action": "reorder", "name": name, "count": next.len()}));
                }
                json!({
                    "action": "reorder",
                    "name": name,
                    "ok": true,
                    "preview": preview,
                    "changed": changed,
                    "storedCount": next.len(),
                    "notInPlaylist": missing_ids,
                })
            }
            other => json!({"action": other, "name": name, "ok": false, "error": format!("不支持的歌单操作: {other}")}),
        }
    }

    pub fn playlist_ops_mcp(
        &self,
        operations: &[Value],
        preview: bool,
        actor: &str,
    ) -> ApiResult<Value> {
        if operations.is_empty() {
            return util::fail(400, "operations 不能为空");
        }
        if operations.len() > 100 {
            return util::fail(400, "单次批量操作最多支持 100 项");
        }
        let mut snapshots: HashMap<String, Value> = HashMap::new();
        let mut created_names: HashSet<String> = HashSet::new();
        let mut changes: Vec<Value> = Vec::new();
        let mut results: Vec<Value> = Vec::with_capacity(operations.len());

        let batch_id = {
            let mut db = self.db();
            let tx = db.transaction()?;
            for (idx, op) in operations.iter().enumerate() {
                let mut res = self.execute_single_playlist_op_locked(
                    &tx,
                    op,
                    preview,
                    &mut snapshots,
                    &mut created_names,
                    &mut changes,
                );
                if let Some(obj) = res.as_object_mut() {
                    obj.insert("opIndex".into(), json!(idx));
                }
                results.push(res);
            }
            let bid = if !preview && !changes.is_empty() {
                let bid = new_batch_id("pl");
                let snap_list: Vec<Value> = snapshots.into_values().collect();
                let summary = format!("歌单变更：{} 项操作，影响 {} 个歌单", changes.len(), snap_list.len());
                record_batch_locked(
                    &tx,
                    &bid,
                    "playlist_manage",
                    &summary,
                    actor,
                    &json!({"changes": changes}),
                    &json!({"type": "playlists", "snapshots": snap_list}),
                )?;
                Some(bid)
            } else {
                None
            };
            tx.commit()?;
            bid
        };
        if !preview && batch_id.is_some() {
            self.sync_mirror_from_db();
        }
        let ok_count = results.iter().filter(|r| util::b(r, "ok")).count();
        let fail_count = results.len().saturating_sub(ok_count);
        Ok(json!({
            "ok": fail_count == 0,
            "preview": preview,
            "batchId": batch_id,
            "total": results.len(),
            "succeeded": ok_count,
            "failed": fail_count,
            "changes": changes,
            "results": results,
        }))
    }

    // ------------------------------------------------------------------ 4. Genre organization (no guessing)

    pub fn genre_list(
        &self,
        query: &str,
        source_id: &str,
        library_type: &str,
        offset: usize,
        limit: usize,
    ) -> Value {
        let db = self.read_db();

        let mut total_tracks = 0usize;
        let mut unknown_count = 0usize;
        let mut raw_set: HashSet<String> = HashSet::new();
        // display_genre -> (track_count, album_keys, raw_variants_map, is_unknown)
        let mut by_display: HashMap<String, (usize, HashSet<String>, BTreeMap<String, usize>, bool)> =
            HashMap::new();

        let lt_filter = {
            let v = library_type.trim().to_lowercase();
            if v == "standard" || v == "classical" { v } else { String::new() }
        };
        let sid_filter = source_id.trim();

        // Aggregate directly in SQLite using json_extract + expression index without
        // deserializing full meta_json blobs in Rust.
        let rows: Vec<(String, String, usize)> = db
            .prepare(
                "SELECT
                   trim(COALESCE(CAST(json_extract(st.meta_json, '$.genre') AS TEXT), '')) AS raw_genre,
                   lower(trim(COALESCE(CAST(json_extract(st.meta_json, '$.album') AS TEXT), ''))) || char(0) ||
                   lower(trim(COALESCE(
                     NULLIF(trim(COALESCE(CAST(json_extract(st.meta_json, '$.albumArtist') AS TEXT), '')), ''),
                     COALESCE(CAST(json_extract(st.meta_json, '$.artist') AS TEXT), '')
                   ))) AS album_key,
                   COUNT(*) AS cnt
                 FROM source_tracks st
                 LEFT JOIN sources s ON s.id = st.source_id
                 WHERE (?1 = '' OR st.source_id = ?1)
                   AND (?2 = '' OR COALESCE(s.library_type, 'standard') = ?2)
                 GROUP BY raw_genre, album_key",
            )
            .and_then(|mut s| {
                s.query_map(params![sid_filter, lt_filter], |r| {
                    Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, i64>(2)?.max(0) as usize))
                })
                .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();

        for (raw_genre, album_key, cnt) in rows {
            total_tracks += cnt;
            let is_unk = is_unknown_genre(&raw_genre);
            if is_unk {
                unknown_count += cnt;
            } else {
                raw_set.insert(raw_genre.clone());
            }
            let disp = display_genre_label(&raw_genre);
            let entry = by_display
                .entry(disp)
                .or_insert_with(|| (0, HashSet::new(), BTreeMap::new(), is_unk));
            entry.0 += cnt;
            entry.1.insert(album_key);
            *entry.2.entry(raw_genre).or_insert(0) += cnt;
        }

        let q = query.trim().to_lowercase();
        let mut items: Vec<(usize, bool, String, Value)> = by_display
            .into_iter()
            .filter(|(disp, (_, _, variants, _))| {
                if q.is_empty() {
                    return true;
                }
                disp.to_lowercase().contains(&q)
                    || variants.keys().any(|r| r.to_lowercase().contains(&q))
            })
            .map(|(disp, (tc, albs, variants, is_unk))| {
                let raw_variants: Vec<Value> = variants
                    .into_iter()
                    .map(|(r, c)| json!({"raw": r, "count": c}))
                    .collect();
                let v = json!({
                    "genre": disp,
                    "trackCount": tc,
                    "albumCount": albs.len(),
                    "isUnknown": is_unk,
                    "rawVariants": raw_variants,
                });
                (tc, is_unk, disp, v)
            })
            .collect();
        items.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.2.cmp(&b.2)));

        let distinct_display = items.len();
        let limit = limit.clamp(1, 300);
        let page: Vec<Value> = items.into_iter().skip(offset).take(limit).map(|x| x.3).collect();
        let has_more = offset + page.len() < distinct_display;

        json!({
            "ok": true,
            "totalTracks": total_tracks,
            "unknownCount": unknown_count,
            "distinctRawGenres": raw_set.len(),
            "distinctDisplayGenres": distinct_display,
            "offset": offset,
            "limit": limit,
            "hasMore": has_more,
            "genres": page,
        })
    }

    fn resolve_deterministic_genre_synonym(
        raw: &str,
        saved_rules: &HashMap<String, String>,
    ) -> Option<String> {
        if is_unknown_genre(raw) {
            return None;
        }
        let trimmed = raw.trim();
        if let Some(target) = saved_rules.get(trimmed).or_else(|| saved_rules.get(&trimmed.to_lowercase())) {
            let t = target.trim();
            if !t.is_empty() && !is_unknown_genre(t) && t != trimmed {
                return Some(t.to_string());
            }
        }
        let canon = crate::mirror::heur::canonical_genre(trimmed);
        if canon != trimmed && !is_unknown_genre(&canon) {
            return Some(canon);
        }
        None
    }

    pub fn genre_preview_synonyms(&self, custom_mappings: Option<&[Value]>) -> Value {
        let mut explicit_map: HashMap<String, String> = HashMap::new();
        let mut rejected_mappings: Vec<Value> = Vec::new();
        let has_custom = custom_mappings.map(|m| !m.is_empty()).unwrap_or(false);
        if let Some(list) = custom_mappings {
            for m in list {
                let from = util::st(m, "from");
                let to = util::clip(util::st(m, "to").trim(), 64);
                if is_unknown_genre(&from) {
                    rejected_mappings.push(json!({
                        "from": from,
                        "to": to,
                        "reason": "禁止对“未知/空流派”执行自动同义合并；请对指定曲目或专辑手动设置，或保持未知",
                    }));
                    continue;
                }
                if to.is_empty() || is_unknown_genre(&to) || from == to {
                    rejected_mappings.push(json!({
                        "from": from,
                        "to": to,
                        "reason": "目标流派无效或与源流派相同",
                    }));
                    continue;
                }
                explicit_map.insert(from, to);
            }
        }

        let saved_rules: HashMap<String, String> = {
            let rules = self.get_governance_rules();
            util::as_map(rules.get("genreRules").unwrap_or(&Value::Null))
                .iter()
                .map(|(k, v)| (k.trim().to_string(), util::py_str(v).trim().to_string()))
                .filter(|(k, v)| !k.is_empty() && !v.is_empty())
                .collect()
        };

        // Count unknown/empty tracks directly via idx_st_meta_genre and fetch only
        // non-empty genre rows (or exact custom `from` genres) without parsing full meta_json.
        let (mut unknown_preserved, rows): (usize, Vec<(i64, String, String, String, String)>) = {
            let db = self.read_db();
            let unk: i64 = db
                .query_row(
                    "SELECT COUNT(*) FROM source_tracks
                     WHERE lower(trim(COALESCE(CAST(json_extract(meta_json, '$.genre') AS TEXT), '')))
                       IN ('', '未知', '未知流派', 'unknown', 'none', 'n/a', 'null', '-')",
                    [],
                    |r| r.get(0),
                )
                .unwrap_or(0);
            let list = if has_custom {
                let mut wanted: Vec<String> = explicit_map.keys().map(|k| k.trim().to_lowercase()).collect();
                wanted.sort();
                wanted.dedup();
                let mut acc = Vec::new();
                for chunk in wanted.chunks(400) {
                    let ph = vec!["?"; chunk.len()].join(",");
                    let sql = format!(
                        "SELECT id,
                           trim(COALESCE(CAST(json_extract(meta_json, '$.genre') AS TEXT), '')),
                           trim(COALESCE(CAST(json_extract(meta_json, '$.album') AS TEXT), '')),
                           trim(COALESCE(CAST(json_extract(meta_json, '$.title') AS TEXT), '')),
                           trim(COALESCE(CAST(json_extract(meta_json, '$.artist') AS TEXT), ''))
                         FROM source_tracks
                         WHERE lower(trim(COALESCE(CAST(json_extract(meta_json, '$.genre') AS TEXT), ''))) IN ({ph})
                         ORDER BY id ASC"
                    );
                    if let Ok(mut st) = db.prepare(&sql) {
                        let p: Vec<&dyn rusqlite::ToSql> = chunk.iter().map(|s| s as &dyn rusqlite::ToSql).collect();
                        if let Ok(it) = st.query_map(p.as_slice(), |r| {
                            Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))
                        }) {
                            acc.extend(it.flatten());
                        }
                    }
                }
                acc.sort_by_key(|r| r.0);
                acc
            } else {
                db.prepare(
                    "SELECT id,
                       trim(COALESCE(CAST(json_extract(meta_json, '$.genre') AS TEXT), '')),
                       trim(COALESCE(CAST(json_extract(meta_json, '$.album') AS TEXT), '')),
                       trim(COALESCE(CAST(json_extract(meta_json, '$.title') AS TEXT), '')),
                       trim(COALESCE(CAST(json_extract(meta_json, '$.artist') AS TEXT), ''))
                     FROM source_tracks
                     WHERE lower(trim(COALESCE(CAST(json_extract(meta_json, '$.genre') AS TEXT), '')))
                       NOT IN ('', '未知', '未知流派', 'unknown', 'none', 'n/a', 'null', '-')
                     ORDER BY id ASC",
                )
                .and_then(|mut s| {
                    s.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)))
                        .map(|it| it.flatten().collect())
                })
                .unwrap_or_default()
            };
            (unk.max(0) as usize, list)
        };
        // target -> (raw -> (track_count, album_set), samples)
        let mut groups: BTreeMap<String, (BTreeMap<String, (usize, HashSet<String>)>, Vec<Value>)> =
            BTreeMap::new();

        for (tid, raw, alb, title, artist) in rows {
            if is_unknown_genre(&raw) {
                unknown_preserved += 1;
                continue;
            }
            let target = if has_custom {
                explicit_map.get(&raw).cloned()
            } else {
                Self::resolve_deterministic_genre_synonym(&raw, &saved_rules)
            };
            let Some(target) = target else { continue };
            let entry = groups
                .entry(target)
                .or_insert_with(|| (BTreeMap::new(), Vec::new()));
            let src_entry = entry
                .0
                .entry(raw.clone())
                .or_insert_with(|| (0, HashSet::new()));
            src_entry.0 += 1;
            if !alb.is_empty() {
                src_entry.1.insert(alb.to_lowercase());
            }
            if entry.1.len() < 5 {
                entry.1.push(json!({
                    "id": tid,
                    "title": title,
                    "artist": artist,
                    "album": alb,
                    "currentGenre": raw,
                }));
            }
        }

        let mut total_affected = 0usize;
        let mut flat_mappings = Vec::new();
        let group_list: Vec<Value> = groups
            .into_iter()
            .map(|(target, (sources_map, samples))| {
                let mut affected = 0usize;
                let sources: Vec<Value> = sources_map
                    .into_iter()
                    .map(|(raw, (tc, albs))| {
                        affected += tc;
                        flat_mappings.push(json!({"from": raw, "to": target, "trackCount": tc}));
                        json!({"raw": raw, "trackCount": tc, "albumCount": albs.len()})
                    })
                    .collect();
                total_affected += affected;
                json!({
                    "target": target,
                    "affectedTracks": affected,
                    "sources": sources,
                    "sampleTracks": samples,
                })
            })
            .collect();

        json!({
            "ok": true,
            "preview": true,
            "totalAffectedTracks": total_affected,
            "unknownPreservedCount": unknown_preserved,
            "groups": group_list,
            "mappings": flat_mappings,
            "rejectedMappings": rejected_mappings,
        })
    }

    pub fn genre_apply_synonyms(
        &self,
        custom_mappings: Option<&[Value]>,
        persist_rules: bool,
        actor: &str,
    ) -> ApiResult<Value> {
        let preview = self.genre_preview_synonyms(custom_mappings);
        let mut mapping_pairs: Vec<(String, String)> = Vec::new();
        let mut results: Vec<Value> = Vec::new();

        if let Some(list) = custom_mappings.filter(|m| !m.is_empty()) {
            for m in list {
                let from = util::st(m, "from");
                let to = util::clip(util::st(m, "to").trim(), 64);
                if is_unknown_genre(&from) {
                    results.push(json!({"from": from, "to": to, "updatedTracks": 0, "status": "rejected", "reason": "禁止对未知/空流派执行同义合并"}));
                    continue;
                }
                if to.is_empty() || is_unknown_genre(&to) || from == to {
                    results.push(json!({"from": from, "to": to, "updatedTracks": 0, "status": "rejected", "reason": "目标流派无效或与源流派相同"}));
                    continue;
                }
                mapping_pairs.push((from, to));
            }
        } else {
            for m in util::as_arr(preview.get("mappings")) {
                let from = util::st(m, "from");
                let to = util::st(m, "to");
                if !from.is_empty() && !to.is_empty() && from != to {
                    mapping_pairs.push((from, to));
                }
            }
        }

        let lookup: HashMap<String, String> = mapping_pairs.iter().cloned().collect();
        let mut counts_by_from: HashMap<String, usize> = HashMap::new();
        let mut rollback_items: Vec<Value> = Vec::new();
        let mut to_write: Vec<(i64, String)> = Vec::new();

        if !lookup.is_empty() {
            // Index-accelerated lookup via idx_st_meta_genre: only fetch tracks whose genre is in `lookup`.
            let mut wanted_lower: Vec<String> = lookup.keys().map(|k| k.trim().to_lowercase()).collect();
            wanted_lower.sort();
            wanted_lower.dedup();
            let mut rows: Vec<(i64, String)> = Vec::new();
            {
                let db = self.read_db();
                for chunk in wanted_lower.chunks(400) {
                    let ph = vec!["?"; chunk.len()].join(",");
                    let sql = format!(
                        "SELECT id, meta_json FROM source_tracks
                         WHERE lower(trim(COALESCE(CAST(json_extract(meta_json, '$.genre') AS TEXT), ''))) IN ({ph})
                         ORDER BY id ASC"
                    );
                    if let Ok(mut st) = db.prepare(&sql) {
                        let p: Vec<&dyn rusqlite::ToSql> = chunk.iter().map(|s| s as &dyn rusqlite::ToSql).collect();
                        if let Ok(it) = st.query_map(p.as_slice(), |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?))) {
                            rows.extend(it.flatten());
                        }
                    }
                }
            }
            rows.sort_by_key(|r| r.0);
            rows.dedup_by_key(|r| r.0);
            for (tid, mj) in rows {
                let mut meta = parse_meta(&mj);
                let old_g = meta.get("genre").and_then(Value::as_str).unwrap_or("").trim().to_string();
                if is_unknown_genre(&old_g) {
                    continue;
                }
                if let Some(new_g) = lookup.get(&old_g) {
                    meta.insert("genre".into(), json!(new_g));
                    to_write.push((tid, mjson(&meta)));
                    *counts_by_from.entry(old_g.clone()).or_insert(0) += 1;
                    rollback_items.push(json!({"trackId": tid, "oldGenre": old_g, "newGenre": new_g}));
                }
            }
        }

        for (from, to) in &mapping_pairs {
            let n = counts_by_from.get(from).copied().unwrap_or(0);
            results.push(json!({
                "from": from,
                "to": to,
                "updatedTracks": n,
                "status": if n > 0 { "applied" } else { "unchanged" },
                "reason": if n == 0 { "当前曲库中没有匹配该流派的曲目" } else { "" },
            }));
        }

        let total_updated = to_write.len();
        let batch_id = if total_updated > 0 {
            let bid = new_batch_id("genre_syn");
            let mut db = self.db();
            let tx = db.transaction()?;
            for (tid, mj) in &to_write {
                tx.execute("UPDATE source_tracks SET meta_json = ? WHERE id = ?", params![mj, tid])?;
            }
            let summary = format!("流派同义合并：更新 {total_updated} 首曲目");
            record_batch_locked(
                &tx,
                &bid,
                "genre_synonyms",
                &summary,
                actor,
                &json!({"results": results, "totalUpdated": total_updated}),
                &json!({"type": "track_genres", "items": rollback_items}),
            )?;
            tx.commit()?;
            drop(db);
            self.sync_mirror_from_db();
            Some(bid)
        } else {
            None
        };

        let mut persisted = 0usize;
        if persist_rules && !lookup.is_empty() {
            let g_obj: Map<String, Value> = lookup.iter().map(|(k, v)| (k.clone(), json!(v))).collect();
            persisted = g_obj.len();
            self.save_governance_rules(None, Some(&g_obj), None, true);
        }

        Ok(json!({
            "ok": true,
            "applied": true,
            "batchId": batch_id,
            "totalUpdated": total_updated,
            "persistedRules": persisted,
            "results": results,
        }))
    }

    pub fn genre_batch_set(
        &self,
        body: &Value,
        preview: bool,
        actor: &str,
    ) -> ApiResult<Value> {
        let default_genre_raw = body.get("genre").and_then(Value::as_str);
        let track_ids_raw = util::as_arr(body.get("track_ids"));
        let tracks_raw = util::as_arr(body.get("tracks"));
        let albums_raw = util::as_arr(body.get("albums"));

        if track_ids_raw.is_empty() && tracks_raw.is_empty() && albums_raw.is_empty() {
            return util::fail(400, "请至少提供 track_ids、tracks 或 albums 之一");
        }

        // Index-accelerated selective fetch: PK lookup for track IDs + idx_st_meta_album for album names.
        let mut wanted_ids: Vec<i64> = Vec::new();
        for raw_id in track_ids_raw {
            let tid = util::py_int(raw_id, 0);
            if tid != 0 { wanted_ids.push(tid); }
        }
        for item in tracks_raw {
            let tid = util::py_int(item.get("id").unwrap_or(&Value::Null), 0);
            if tid != 0 { wanted_ids.push(tid); }
        }
        wanted_ids.sort_unstable();
        wanted_ids.dedup();

        let mut wanted_albums: Vec<String> = Vec::new();
        for item in albums_raw {
            let alb = match item {
                Value::String(s) => s.trim().to_lowercase(),
                Value::Object(m) => m.get("album").and_then(Value::as_str).unwrap_or("").trim().to_lowercase(),
                _ => String::new(),
            };
            if !alb.is_empty() { wanted_albums.push(alb); }
        }
        wanted_albums.sort();
        wanted_albums.dedup();

        let mut rows: Vec<(i64, Map<String, Value>)> = Vec::new();
        {
            let db = self.read_db();
            let mut seen_ids: HashSet<i64> = HashSet::new();
            for chunk in wanted_ids.chunks(400) {
                let ph = vec!["?"; chunk.len()].join(",");
                let sql = format!("SELECT id, meta_json FROM source_tracks WHERE id IN ({ph}) ORDER BY id ASC");
                if let Ok(mut st) = db.prepare(&sql) {
                    let p: Vec<&dyn rusqlite::ToSql> = chunk.iter().map(|id| id as &dyn rusqlite::ToSql).collect();
                    if let Ok(it) = st.query_map(p.as_slice(), |r| Ok((r.get::<_, i64>(0)?, parse_meta(&r.get::<_, String>(1)?)))) {
                        for (tid, meta) in it.flatten() {
                            if seen_ids.insert(tid) {
                                rows.push((tid, meta));
                            }
                        }
                    }
                }
            }
            for chunk in wanted_albums.chunks(400) {
                let ph = vec!["?"; chunk.len()].join(",");
                let sql = format!(
                    "SELECT id, meta_json FROM source_tracks
                     WHERE lower(trim(COALESCE(CAST(json_extract(meta_json, '$.album') AS TEXT), ''))) IN ({ph})
                     ORDER BY id ASC"
                );
                if let Ok(mut st) = db.prepare(&sql) {
                    let p: Vec<&dyn rusqlite::ToSql> = chunk.iter().map(|s| s as &dyn rusqlite::ToSql).collect();
                    if let Ok(it) = st.query_map(p.as_slice(), |r| Ok((r.get::<_, i64>(0)?, parse_meta(&r.get::<_, String>(1)?)))) {
                        for (tid, meta) in it.flatten() {
                            if seen_ids.insert(tid) {
                                rows.push((tid, meta));
                            }
                        }
                    }
                }
            }
        }
        rows.sort_by_key(|r| r.0);
        let mut by_id: HashMap<i64, usize> = HashMap::with_capacity(rows.len());
        let mut by_album: HashMap<String, Vec<usize>> = HashMap::new();
        for (idx, (tid, meta)) in rows.iter().enumerate() {
            by_id.insert(*tid, idx);
            let alb = meta.get("album").and_then(Value::as_str).unwrap_or("").trim().to_lowercase();
            if !alb.is_empty() {
                by_album.entry(alb).or_default().push(idx);
            }
        }

        // Track-level planned changes: tid -> (old_genre, new_genre)
        let mut planned: HashMap<i64, (String, String)> = HashMap::new();
        let mut results: Vec<Value> = Vec::new();

        // 1. track_ids with default_genre
        if !track_ids_raw.is_empty() {
            let target_raw = default_genre_raw.unwrap_or("");
            let stored_target = normalize_genre_for_storage(target_raw);
            let disp_target = display_genre_label(&stored_target);
            for raw_id in track_ids_raw {
                let tid = util::py_int(raw_id, 0);
                let Some(&idx) = by_id.get(&tid) else {
                    results.push(json!({"kind": "track", "target": tid, "status": "not_found", "matchedTracks": 0, "updatedTracks": 0, "reason": "曲库中未找到该曲目 ID"}));
                    continue;
                };
                let old_g = rows[idx].1.get("genre").and_then(Value::as_str).unwrap_or("").trim().to_string();
                let title = rows[idx].1.get("title").and_then(Value::as_str).unwrap_or("").to_string();
                if old_g == stored_target {
                    results.push(json!({"kind": "track", "target": tid, "title": title, "status": "unchanged", "previousGenre": display_genre_label(&old_g), "newGenre": stored_target, "displayGenre": disp_target, "matchedTracks": 1, "updatedTracks": 0}));
                } else {
                    planned.insert(tid, (old_g.clone(), stored_target.clone()));
                    results.push(json!({"kind": "track", "target": tid, "title": title, "status": if preview { "will_update" } else { "updated" }, "previousGenre": display_genre_label(&old_g), "newGenre": stored_target, "displayGenre": disp_target, "matchedTracks": 1, "updatedTracks": 1}));
                }
            }
        }

        // 2. tracks: [{id, genre?}]
        for item in tracks_raw {
            let tid = util::py_int(item.get("id").unwrap_or(&Value::Null), 0);
            let target_raw = item.get("genre").and_then(Value::as_str).or(default_genre_raw).unwrap_or("");
            let stored_target = normalize_genre_for_storage(target_raw);
            let disp_target = display_genre_label(&stored_target);
            let Some(&idx) = by_id.get(&tid) else {
                results.push(json!({"kind": "track", "target": tid, "status": "not_found", "matchedTracks": 0, "updatedTracks": 0, "reason": "曲库中未找到该曲目 ID"}));
                continue;
            };
            let old_g = rows[idx].1.get("genre").and_then(Value::as_str).unwrap_or("").trim().to_string();
            let title = rows[idx].1.get("title").and_then(Value::as_str).unwrap_or("").to_string();
            if old_g == stored_target {
                results.push(json!({"kind": "track", "target": tid, "title": title, "status": "unchanged", "previousGenre": display_genre_label(&old_g), "newGenre": stored_target, "displayGenre": disp_target, "matchedTracks": 1, "updatedTracks": 0}));
            } else {
                planned.insert(tid, (old_g.clone(), stored_target.clone()));
                results.push(json!({"kind": "track", "target": tid, "title": title, "status": if preview { "will_update" } else { "updated" }, "previousGenre": display_genre_label(&old_g), "newGenre": stored_target, "displayGenre": disp_target, "matchedTracks": 1, "updatedTracks": 1}));
            }
        }

        // 3. albums: ["Album"] or [{album, artist?, genre?}]
        for item in albums_raw {
            let (album_name, artist_filter, target_raw) = if let Some(s) = item.as_str() {
                (s.trim().to_string(), String::new(), default_genre_raw.unwrap_or(""))
            } else {
                (
                    util::st(item, "album"),
                    util::st(item, "artist"),
                    item.get("genre").and_then(Value::as_str).or(default_genre_raw).unwrap_or(""),
                )
            };
            if album_name.is_empty() {
                results.push(json!({"kind": "album", "target": "", "status": "invalid", "matchedTracks": 0, "updatedTracks": 0, "reason": "专辑名不能为空"}));
                continue;
            }
            let stored_target = normalize_genre_for_storage(target_raw);
            let disp_target = display_genre_label(&stored_target);
            let key = album_name.to_lowercase();
            let Some(indices) = by_album.get(&key) else {
                results.push(json!({"kind": "album", "target": album_name, "artist": artist_filter, "status": "not_found", "matchedTracks": 0, "updatedTracks": 0, "reason": "曲库中未找到该专辑"}));
                continue;
            };
            let af_low = artist_filter.to_lowercase();
            let matched: Vec<usize> = indices
                .iter()
                .copied()
                .filter(|&idx| {
                    if af_low.is_empty() {
                        return true;
                    }
                    let a = rows[idx].1.get("artist").and_then(Value::as_str).unwrap_or("").to_lowercase();
                    let aa = rows[idx].1.get("albumArtist").and_then(Value::as_str).unwrap_or("").to_lowercase();
                    a.contains(&af_low) || aa.contains(&af_low)
                })
                .collect();
            if matched.is_empty() {
                results.push(json!({"kind": "album", "target": album_name, "artist": artist_filter, "status": "not_found", "matchedTracks": 0, "updatedTracks": 0, "reason": "未找到匹配该艺人的专辑曲目"}));
                continue;
            }
            let mut upd = 0usize;
            let mut unch = 0usize;
            let mut samples = Vec::new();
            for idx in &matched {
                let (tid, meta) = &rows[*idx];
                let old_g = meta.get("genre").and_then(Value::as_str).unwrap_or("").trim().to_string();
                if old_g == stored_target {
                    unch += 1;
                } else {
                    upd += 1;
                    planned.insert(*tid, (old_g.clone(), stored_target.clone()));
                    if samples.len() < 5 {
                        samples.push(json!({
                            "id": tid,
                            "title": meta.get("title").and_then(Value::as_str).unwrap_or(""),
                            "previousGenre": display_genre_label(&old_g),
                            "newGenre": disp_target,
                        }));
                    }
                }
            }
            results.push(json!({
                "kind": "album",
                "target": album_name,
                "artist": artist_filter,
                "status": if upd == 0 { "unchanged" } else if preview { "will_update" } else { "updated" },
                "newGenre": stored_target,
                "displayGenre": disp_target,
                "matchedTracks": matched.len(),
                "updatedTracks": upd,
                "unchangedTracks": unch,
                "sampleChanges": samples,
            }));
        }

        let total_updated = planned.len();
        let mut rollback_items: Vec<Value> = Vec::with_capacity(total_updated);
        let batch_id = if !preview && total_updated > 0 {
            let bid = new_batch_id("genre_set");
            let mut db = self.db();
            let tx = db.transaction()?;
            let mut sorted_ids: Vec<i64> = planned.keys().copied().collect();
            sorted_ids.sort_unstable();
            for tid in sorted_ids {
                let (old_g, new_g) = &planned[&tid];
                let idx = by_id[&tid];
                let mut meta = rows[idx].1.clone();
                meta.insert("genre".into(), json!(new_g));
                tx.execute(
                    "UPDATE source_tracks SET meta_json = ? WHERE id = ?",
                    params![mjson(&meta), tid],
                )?;
                rollback_items.push(json!({"trackId": tid, "oldGenre": old_g, "newGenre": new_g}));
            }
            let summary = format!("批量修改展示流派：更新 {total_updated} 首曲目");
            record_batch_locked(
                &tx,
                &bid,
                "genre_batch_set",
                &summary,
                actor,
                &json!({"results": results, "totalUpdated": total_updated}),
                &json!({"type": "track_genres", "items": rollback_items}),
            )?;
            tx.commit()?;
            drop(db);
            self.sync_mirror_from_db();
            Some(bid)
        } else {
            None
        };

        Ok(json!({
            "ok": true,
            "preview": preview,
            "batchId": batch_id,
            "totalUpdated": total_updated,
            "results": results,
        }))
    }

    // ------------------------------------------------------------------ 5. Complete playlist export/restore, sanitized backup & batch rollback

    pub fn export_playlists_complete(&self, target_names: Option<&[String]>) -> Value {
        let mirror = self.mirror_entry();
        let db = self.read_db();
        let mut not_found = Vec::new();
        let rows: Vec<(String, String, i64)> = match target_names {
            Some(list) if !list.is_empty() => {
                let mut seen = HashSet::new();
                let mut out = Vec::new();
                for raw in list {
                    let clean = raw.trim().to_string();
                    if clean.is_empty() || !seen.insert(clean.clone()) {
                        continue;
                    }
                    let row: Option<(String, i64)> = db
                        .query_row(
                            "SELECT ids_json, updated_at FROM playlists WHERE name = ?",
                            [&clean],
                            |r| Ok((r.get(0)?, r.get(1)?)),
                        )
                        .optional()
                        .ok()
                        .flatten();
                    match row {
                        Some((ids_s, upd)) => out.push((clean, ids_s, upd)),
                        None => not_found.push(clean),
                    }
                }
                out
            }
            _ => db
                .prepare("SELECT name, ids_json, updated_at FROM playlists ORDER BY name ASC")
                .and_then(|mut s| {
                    s.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, i64>(2)?)))
                        .map(|it| it.flatten().collect())
                })
                .unwrap_or_default(),
        };

        let mut playlists = Vec::with_capacity(rows.len());
        for (name, _ids_s, updated_at) in rows {
            let (desc, cover, items) = Self::load_hybrid_items_locked(&db, &name);
            let local_ids: Vec<i64> = items
                .iter()
                .map(|v| util::i(v, "id", 0))
                .filter(|&i| i < 0)
                .collect();
            let resolvable_local = items
                .iter()
                .filter(|v| {
                    let id = util::i(v, "id", 0);
                    id < 0 && mirror.as_ref().and_then(|e| e.track(id)).is_some()
                })
                .count();
            let online_n = items.iter().filter(|v| util::i(v, "id", 0) > 0).count();
            let missing_n = items.len().saturating_sub(resolvable_local + online_n);
            playlists.push(json!({
                "name": name,
                "description": desc,
                "coverUrl": cover,
                "updatedAt": updated_at,
                "ids": local_ids,
                "items": items,
                "storedCount": items.len(),
                "resolvableCount": resolvable_local + online_n,
                "onlineCount": online_n,
                "missingCount": missing_n,
            }));
        }

        json!({
            "ok": true,
            "format": "listening-room-playlists-v1",
            "exportedAt": util::now_secs(),
            "containsCredentials": false,
            "count": playlists.len(),
            "notFound": not_found,
            "playlists": playlists,
        })
    }

    pub fn restore_playlists_complete(
        &self,
        playlists: &[Value],
        preview: bool,
        actor: &str,
    ) -> ApiResult<Value> {
        if playlists.is_empty() {
            return util::fail(400, "playlists 不能为空");
        }
        let mut results = Vec::with_capacity(playlists.len());
        let mut snapshots = Vec::new();
        let mut changes = Vec::new();

        let batch_id = {
            let mut db = self.db();
            let tx = db.transaction()?;
            let mut seen = HashSet::new();
            for (idx, p) in playlists.iter().enumerate() {
                let name = util::clip(util::st(p, "name").trim(), 64);
                if name.is_empty() || name == FAVORITES_PLAYLIST {
                    results.push(json!({"index": idx, "name": name, "ok": false, "reason": "无效的歌单名称"}));
                    continue;
                }
                if !seen.insert(name.clone()) {
                    results.push(json!({"index": idx, "name": name, "ok": false, "reason": "导入数据中存在重复歌单名"}));
                    continue;
                }
                let desc = util::clip(util::s(p, "description").trim(), 300);
                let cover = util::clip(util::or(util::s(p, "coverUrl"), &util::s(p, "cover_url")).trim(), 500);
                let mut items: Vec<Value> = util::as_arr(p.get("items"))
                    .iter()
                    .filter_map(Self::normalize_hybrid_item)
                    .collect();
                let mut seen_ids: HashSet<i64> = items.iter().map(|v| util::i(v, "id", 0)).collect();
                for raw_id in util::as_arr(p.get("ids")) {
                    let id = util::py_int(raw_id, 0);
                    if id < 0 && seen_ids.insert(id) {
                        items.push(json!({"id": id, "kind": "local"}));
                    }
                }
                let existed = playlist_exists_locked(&tx, &name);
                if !preview {
                    snapshots.push(playlist_snapshot_locked(&tx, &name));
                    Self::save_hybrid_playlist_locked(&tx, &name, &desc, &cover, &items)?;
                    changes.push(json!({"name": name, "existed": existed, "restoredEntries": items.len()}));
                }
                results.push(json!({
                    "index": idx,
                    "name": name,
                    "ok": true,
                    "existed": existed,
                    "restoredEntries": items.len(),
                }));
            }
            let bid = if !preview && !snapshots.is_empty() {
                let bid = new_batch_id("plrestore");
                let summary = format!("恢复完整歌单备份：{} 个歌单", snapshots.len());
                record_batch_locked(
                    &tx,
                    &bid,
                    "playlist_restore",
                    &summary,
                    actor,
                    &json!({"changes": changes}),
                    &json!({"type": "playlists", "snapshots": snapshots}),
                )?;
                Some(bid)
            } else {
                None
            };
            tx.commit()?;
            bid
        };
        if !preview && batch_id.is_some() {
            self.sync_mirror_from_db();
        }
        Ok(json!({
            "ok": true,
            "preview": preview,
            "batchId": batch_id,
            "total": results.len(),
            "results": results,
        }))
    }

    /// Credential-safe backup export for MCP: preserves complete playlists (broken refs,
    /// online tracks, order, description, cover), favorites, user tags, dictionaries and
    /// non-sensitive KV entries, while stripping all tokens/cookies/passwords/API keys.
    pub fn export_user_backup_sanitized(&self) -> Value {
        let mut raw = self.export_user_backup();
        let mut redacted_keys: Vec<String> = util::as_arr(raw.get("redactedKvKeys"))
            .iter()
            .filter_map(|v| v.as_str().map(String::from))
            .collect();
        if let Some(kv_arr) = raw.get("kv").and_then(Value::as_array) {
            let mut safe_kv = Vec::with_capacity(kv_arr.len());
            for item in kv_arr {
                let k = util::st(item, "key");
                let v_str = util::s(item, "value");
                if is_sensitive_kv_key(&k) {
                    redacted_keys.push(k);
                    continue;
                }
                let parsed = serde_json::from_str::<Value>(&v_str).unwrap_or_else(|_| Value::String(v_str.clone()));
                if value_contains_secret(&parsed) {
                    redacted_keys.push(k);
                    continue;
                }
                safe_kv.push(item.clone());
            }
            let safe_len = safe_kv.len();
            raw["kv"] = Value::Array(safe_kv);
            if let Some(counts) = raw.get_mut("counts").and_then(Value::as_object_mut) {
                counts.insert("kv".into(), json!(safe_len));
            }
        }
        if let Some(obj) = raw.as_object_mut() {
            obj.insert("sanitized".into(), json!(true));
            obj.insert("containsCredentials".into(), json!(false));
            obj.insert("redactedKvCount".into(), json!(redacted_keys.len()));
            obj.insert("redactedKvKeys".into(), json!(redacted_keys));
        }
        raw
    }

    /// Credential-safe backup import for MCP: ignores any sensitive KV keys so
    /// restoring a backup via MCP cannot inject or overwrite auth tokens / API keys.
    pub fn import_user_backup_sanitized(&self, data: &Value) -> Value {
        let mut clean = data.clone();
        let mut skipped_kv = 0usize;
        if let Some(obj) = clean.as_object_mut() {
            if let Some(kv_arr) = obj.get("kv").and_then(Value::as_array) {
                let mut safe_kv = Vec::with_capacity(kv_arr.len());
                for item in kv_arr {
                    let k = util::st(item, "key");
                    let v_str = util::s(item, "value");
                    let parsed = serde_json::from_str::<Value>(&v_str).unwrap_or_else(|_| Value::String(v_str.clone()));
                    if is_sensitive_kv_key(&k) || value_contains_secret(&parsed) {
                        skipped_kv += 1;
                        continue;
                    }
                    safe_kv.push(item.clone());
                }
                obj.insert("kv".into(), Value::Array(safe_kv));
            }
        }
        let mut res = self.import_user_backup(&clean);
        if let Some(obj) = res.as_object_mut() {
            obj.insert("skippedSensitiveKv".into(), json!(skipped_kv));
        }
        res
    }

    pub fn mcp_batches_list(
        &self,
        kind: &str,
        status: &str,
        offset: usize,
        limit: usize,
    ) -> Value {
        let db = self.read_db();
        let k_filter = kind.trim();
        let s_filter = status.trim();
        let rows: Vec<(String, String, String, String, String, i64, i64)> = db
            .prepare(
                "SELECT batch_id, kind, summary, actor, status, created_at, rolled_back_at
                 FROM mcp_change_batches ORDER BY created_at DESC",
            )
            .and_then(|mut s| {
                s.query_map([], |r| {
                    Ok((
                        r.get(0)?,
                        r.get(1)?,
                        r.get(2)?,
                        r.get(3)?,
                        r.get(4)?,
                        r.get(5)?,
                        r.get(6)?,
                    ))
                })
                .map(|it| it.flatten().collect())
            })
            .unwrap_or_default();

        let filtered: Vec<Value> = rows
            .into_iter()
            .filter(|(_, k, _, _, st, _, _)| {
                (k_filter.is_empty() || k == k_filter) && (s_filter.is_empty() || st == s_filter)
            })
            .map(|(bid, k, sum, act, st, ca, rba)| {
                json!({
                    "batchId": bid,
                    "kind": k,
                    "summary": sum,
                    "actor": act,
                    "status": st,
                    "createdAt": ca,
                    "rolledBackAt": rba,
                })
            })
            .collect();
        let total = filtered.len();
        let limit = limit.clamp(1, 200);
        let page: Vec<Value> = filtered.into_iter().skip(offset).take(limit).collect();
        let has_more = offset + page.len() < total;
        json!({
            "ok": true,
            "total": total,
            "offset": offset,
            "limit": limit,
            "hasMore": has_more,
            "batches": page,
        })
    }

    pub fn mcp_batch_detail(&self, batch_id: &str) -> ApiResult<Value> {
        let bid = batch_id.trim();
        if bid.is_empty() {
            return util::fail(400, "缺少 batch_id");
        }
        let db = self.read_db();
        let row: Option<(String, String, String, String, String, String, i64, i64)> = db
            .query_row(
                "SELECT kind, summary, actor, status, manifest_json, rollback_json, created_at, rolled_back_at
                 FROM mcp_change_batches WHERE batch_id = ?",
                [bid],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?)),
            )
            .optional()?;
        let Some((kind, summary, actor, status, manifest_s, rollback_s, created_at, rolled_back_at)) = row else {
            return util::fail(404, format!("未找到变更批次: {bid}"));
        };
        let manifest = util::parse_json_or(&manifest_s, json!({}));
        let rollback = util::parse_json_or(&rollback_s, json!({}));
        let rollback_type = util::st(&rollback, "type");
        let rollback_count = match rollback_type.as_str() {
            "playlists" => util::as_arr(rollback.get("snapshots")).len(),
            "track_genres" | "track_fields" => util::as_arr(rollback.get("items")).len(),
            "artist_merges" => util::as_arr(rollback.get("changes")).len(),
            _ => 0,
        };
        Ok(json!({
            "ok": true,
            "batchId": bid,
            "kind": kind,
            "summary": summary,
            "actor": actor,
            "status": status,
            "createdAt": created_at,
            "rolledBackAt": rolled_back_at,
            "rollbackType": rollback_type,
            "rollbackTargetCount": rollback_count,
            "manifest": manifest,
        }))
    }

    pub fn mcp_batch_rollback(
        &self,
        batch_id: &str,
        preview: bool,
        force: bool,
    ) -> ApiResult<Value> {
        let bid = batch_id.trim();
        if bid.is_empty() {
            return util::fail(400, "缺少 batch_id");
        }
        let mut db = self.db();
        let tx = db.transaction()?;
        let row: Option<(String, String, String, String)> = tx
            .query_row(
                "SELECT kind, summary, status, rollback_json FROM mcp_change_batches WHERE batch_id = ?",
                [bid],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()?;
        let Some((kind, summary, status, rollback_s)) = row else {
            return util::fail(404, format!("未找到变更批次: {bid}"));
        };
        if status == "rolled_back" {
            return util::fail(409, format!("批次 {bid} 已回滚过，不能重复回滚"));
        }
        let rollback = util::parse_json_or(&rollback_s, json!({}));
        let rtype = util::st(&rollback, "type");
        let mut results = Vec::new();
        let mut restored = 0usize;
        let mut conflicts = 0usize;

        match rtype.as_str() {
            "playlists" => {
                let snaps = util::as_arr(rollback.get("snapshots"));
                for snap in snaps {
                    let name = util::st(snap, "name");
                    let existed = util::b(snap, "existed");
                    if !existed {
                        let currently_exists = playlist_exists_locked(&tx, &name);
                        if !preview && currently_exists {
                            tx.execute("DELETE FROM playlists WHERE name = ?", [&name])?;
                            tx.execute("DELETE FROM playlist_meta WHERE name = ?", [&name])?;
                        }
                        restored += 1;
                        results.push(json!({
                            "target": name,
                            "action": "delete_created_playlist",
                            "status": if preview { "will_restore" } else { "restored" },
                        }));
                    } else {
                        let desc = util::s(snap, "description");
                        let cov = util::s(snap, "coverUrl");
                        let items = util::as_arr(snap.get("items"));
                        if !preview {
                            Self::save_hybrid_playlist_locked(&tx, &name, &desc, &cov, items)?;
                        }
                        restored += 1;
                        results.push(json!({
                            "target": name,
                            "action": "restore_playlist_snapshot",
                            "entries": items.len(),
                            "status": if preview { "will_restore" } else { "restored" },
                        }));
                    }
                }
            }
            "track_genres" => {
                let items = util::as_arr(rollback.get("items"));
                for it in items {
                    let tid = util::i(it, "trackId", 0);
                    let old_g = util::s(it, "oldGenre");
                    let expected_cur = util::s(it, "newGenre");
                    let raw_meta: Option<String> = tx
                        .query_row("SELECT meta_json FROM source_tracks WHERE id = ?", [tid], |r| r.get(0))
                        .optional()?;
                    let Some(mj) = raw_meta else {
                        conflicts += 1;
                        results.push(json!({
                            "trackId": tid,
                            "status": "missing",
                            "reason": "曲目已不存在于当前索引中",
                        }));
                        continue;
                    };
                    let mut meta = parse_meta(&mj);
                    let cur_g = meta.get("genre").and_then(Value::as_str).unwrap_or("").trim().to_string();
                    if cur_g != expected_cur && !force {
                        conflicts += 1;
                        results.push(json!({
                            "trackId": tid,
                            "status": "conflict",
                            "currentGenre": display_genre_label(&cur_g),
                            "expectedGenre": display_genre_label(&expected_cur),
                            "restoreGenre": display_genre_label(&old_g),
                            "reason": "该曲目流派在批次后已被再次修改（如需强制覆盖请传 force=true）",
                        }));
                        continue;
                    }
                    if !preview {
                        meta.insert("genre".into(), json!(old_g));
                        tx.execute(
                            "UPDATE source_tracks SET meta_json = ? WHERE id = ?",
                            params![mjson(&meta), tid],
                        )?;
                    }
                    restored += 1;
                    results.push(json!({
                        "trackId": tid,
                        "status": if preview { "will_restore" } else { "restored" },
                        "restoredGenre": display_genre_label(&old_g),
                    }));
                }
            }
            "track_fields" => {
                let items = util::as_arr(rollback.get("items"));
                for it in items {
                    let tid = util::i(it, "trackId", 0);
                    let Some(fields_obj) = it.get("fields").and_then(Value::as_object) else { continue };
                    let raw_meta: Option<String> = tx
                        .query_row("SELECT meta_json FROM source_tracks WHERE id = ?", [tid], |r| r.get(0))
                        .optional()?;
                    let Some(mj) = raw_meta else {
                        conflicts += 1;
                        results.push(json!({
                            "trackId": tid,
                            "status": "missing",
                            "reason": "曲目已不存在于当前索引中",
                        }));
                        continue;
                    };
                    let mut meta = parse_meta(&mj);
                    let mut conflicted_fields: Vec<String> = Vec::new();
                    for (field, pair) in fields_obj {
                        let expected_cur = pair.get("new").and_then(Value::as_str).unwrap_or("");
                        let cur_val = meta.get(field).and_then(Value::as_str).unwrap_or("");
                        if cur_val != expected_cur && !force {
                            conflicted_fields.push(field.clone());
                        }
                    }
                    if !conflicted_fields.is_empty() {
                        conflicts += 1;
                        results.push(json!({
                            "trackId": tid,
                            "status": "conflict",
                            "conflictedFields": conflicted_fields,
                            "reason": "曲目字段在批次后已被再次修改（如需强制覆盖请传 force=true）",
                        }));
                        continue;
                    }
                    if !preview {
                        for (field, pair) in fields_obj {
                            match pair.get("old") {
                                Some(Value::Null) | None => {
                                    meta.remove(field);
                                }
                                Some(v) => {
                                    meta.insert(field.clone(), v.clone());
                                }
                            }
                        }
                        tx.execute(
                            "UPDATE source_tracks SET meta_json = ? WHERE id = ?",
                            params![mjson(&meta), tid],
                        )?;
                    }
                    restored += 1;
                    results.push(json!({
                        "trackId": tid,
                        "fields": fields_obj.keys().cloned().collect::<Vec<_>>(),
                        "status": if preview { "will_restore" } else { "restored" },
                    }));
                }
            }
            "artist_merges" => {
                let changes = util::as_arr(rollback.get("changes"));
                for ch in changes {
                    let alias_key = util::st(ch, "aliasKey");
                    if alias_key.is_empty() {
                        continue;
                    }
                    let before = ch.get("before").filter(|v| v.is_object());
                    if !preview {
                        if let Some(b) = before {
                            tx.execute(
                                "INSERT INTO artist_merges (alias_key, alias_name, canonical_name, created_at)
                                 VALUES (?, ?, ?, ?)
                                 ON CONFLICT(alias_key) DO UPDATE SET alias_name=excluded.alias_name, canonical_name=excluded.canonical_name, created_at=excluded.created_at",
                                params![
                                    alias_key,
                                    util::s(b, "aliasName"),
                                    util::s(b, "canonicalName"),
                                    util::i(b, "createdAt", util::now_secs()),
                                ],
                            )?;
                        } else {
                            tx.execute("DELETE FROM artist_merges WHERE alias_key = ?", [&alias_key])?;
                        }
                    }
                    restored += 1;
                    results.push(json!({
                        "target": alias_key,
                        "action": if before.is_some() { "restore_alias_rule" } else { "delete_added_alias_rule" },
                        "status": if preview { "will_restore" } else { "restored" },
                    }));
                }
            }
            "classical_guide_introductions" => {
                for ch in util::as_arr(rollback.get("items")) {
                    let ck = util::st(ch, "composerKey");
                    let code = util::st(ch, "code");
                    if ck.is_empty() || code.is_empty() {
                        continue;
                    }
                    let target = format!("{ck}::{code}");
                    let after_rev = util::i(ch, "afterRevision", 0);
                    let cur_rev: i64 = tx
                        .query_row(
                            "SELECT revision FROM classical_guide_introductions WHERE composer_key = ? AND code = ?",
                            params![ck, code],
                            |r| r.get(0),
                        )
                        .optional()?
                        .unwrap_or(0);
                    if cur_rev != after_rev && !force {
                        conflicts += 1;
                        results.push(json!({
                            "target": target,
                            "composerKey": ck,
                            "code": code,
                            "status": "conflict",
                            "reason": format!("该作品介绍在批次后已被再次修改（当前 revision={cur_rev}，批次后为 {after_rev}），未覆盖（可传 force=true 强制回滚）"),
                        }));
                        continue;
                    }
                    let before_exists = util::b(ch, "beforeExists");
                    if !preview {
                        if before_exists {
                            tx.execute(
                                "INSERT INTO classical_guide_introductions (composer_key, code, introduction, revision, updated_at, updated_by)
                                 VALUES (?, ?, ?, ?, ?, ?)
                                 ON CONFLICT(composer_key, code) DO UPDATE SET
                                   introduction=excluded.introduction,
                                   revision=excluded.revision,
                                   updated_at=excluded.updated_at,
                                   updated_by=excluded.updated_by",
                                params![
                                    ck,
                                    code,
                                    util::s(ch, "beforeIntroduction"),
                                    util::i(ch, "beforeRevision", 1),
                                    util::i(ch, "beforeUpdatedAt", util::now_secs()),
                                    util::s(ch, "beforeUpdatedBy"),
                                ],
                            )?;
                        } else {
                            tx.execute(
                                "DELETE FROM classical_guide_introductions WHERE composer_key = ? AND code = ?",
                                params![ck, code],
                            )?;
                        }
                    }
                    restored += 1;
                    results.push(json!({
                        "target": target,
                        "composerKey": ck,
                        "code": code,
                        "action": if before_exists { "restore_introduction" } else { "delete_added_introduction" },
                        "status": if preview { "will_restore" } else { "restored" },
                    }));
                }
                if !preview && restored > 0 {
                    super::classical_guide::bump_guide_revision_tx(&tx)?;
                }
            }
            _ => return util::fail(400, format!("不支持回滚的批次类型: {rtype}")),
        }

        if !preview {
            tx.execute(
                "UPDATE mcp_change_batches SET status = 'rolled_back', rolled_back_at = ? WHERE batch_id = ?",
                params![util::now_secs(), bid],
            )?;
        }
        tx.commit()?;
        drop(db);
        if !preview && restored > 0 && rtype != "classical_guide_introductions" {
            self.sync_mirror_from_db();
        }
        Ok(json!({
            "ok": true,
            "preview": preview,
            "batchId": bid,
            "kind": kind,
            "summary": summary,
            "restored": restored,
            "conflicts": conflicts,
            "results": results,
        }))
    }

    // ------------------------------------------------------------------ 6. Unified metadata & artist-merge batch recording

    pub fn snapshot_track_fields(&self, ids: &[i64], fields: &[&str]) -> HashMap<i64, Map<String, Value>> {
        let mut out = HashMap::new();
        let db = self.read_db();
        if ids.is_empty() {
            if let Ok(mut st) = db.prepare("SELECT id, meta_json FROM source_tracks") {
                if let Ok(rows) = st.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?))) {
                    for (tid, mj) in rows.flatten() {
                        let meta = parse_meta(&mj);
                        let mut picked = Map::new();
                        for &f in fields {
                            picked.insert(f.to_string(), meta.get(f).cloned().unwrap_or(Value::Null));
                        }
                        out.insert(tid, picked);
                    }
                }
            }
            return out;
        }
        for &tid in ids {
            if tid == 0 || out.contains_key(&tid) {
                continue;
            }
            if let Ok(Some(mj)) = db
                .query_row("SELECT meta_json FROM source_tracks WHERE id = ?", [tid], |r| r.get::<_, String>(0))
                .optional()
            {
                let meta = parse_meta(&mj);
                let mut picked = Map::new();
                for &f in fields {
                    picked.insert(f.to_string(), meta.get(f).cloned().unwrap_or(Value::Null));
                }
                out.insert(tid, picked);
            }
        }
        out
    }

    pub fn record_track_fields_batch(
        &self,
        prefix: &str,
        kind: &str,
        summary_prefix: &str,
        actor: &str,
        before: &HashMap<i64, Map<String, Value>>,
        fields: &[&str],
    ) -> ApiResult<Option<String>> {
        if before.is_empty() {
            return Ok(None);
        }
        let mut diff_items: Vec<Value> = Vec::new();
        let mut manifest_samples: Vec<Value> = Vec::new();
        let mut sorted_ids: Vec<i64> = before.keys().copied().collect();
        sorted_ids.sort_unstable();
        {
            let db = self.read_db();
            for tid in sorted_ids {
                let Some(old_map) = before.get(&tid) else { continue };
                let Some(mj) = db
                    .query_row("SELECT meta_json FROM source_tracks WHERE id = ?", [tid], |r| r.get::<_, String>(0))
                    .optional()?
                else {
                    continue;
                };
                let cur = parse_meta(&mj);
                let mut changed_fields = Map::new();
                for &f in fields {
                    let old_v = old_map.get(f).cloned().unwrap_or(Value::Null);
                    let new_v = cur.get(f).cloned().unwrap_or(Value::Null);
                    let old_s = old_v.as_str().unwrap_or("");
                    let new_s = new_v.as_str().unwrap_or("");
                    if old_s != new_s {
                        changed_fields.insert(f.to_string(), json!({"old": old_v, "new": new_v}));
                    }
                }
                if !changed_fields.is_empty() {
                    let entry = json!({"trackId": tid, "fields": changed_fields});
                    if manifest_samples.len() < 80 {
                        manifest_samples.push(json!({
                            "trackId": tid,
                            "title": cur.get("title").and_then(Value::as_str).unwrap_or(""),
                            "fields": entry["fields"],
                        }));
                    }
                    diff_items.push(entry);
                }
            }
        }
        if diff_items.is_empty() {
            return Ok(None);
        }
        let bid = new_batch_id(prefix);
        let summary = format!("{summary_prefix}：更新 {} 首曲目", diff_items.len());
        let db = self.db();
        record_batch_locked(
            &db,
            &bid,
            kind,
            &summary,
            actor,
            &json!({"updatedTracks": diff_items.len(), "changes": manifest_samples}),
            &json!({"type": "track_fields", "items": diff_items}),
        )?;
        Ok(Some(bid))
    }

    pub fn snapshot_artist_merges(&self) -> HashMap<String, Value> {
        let db = self.read_db();
        db.prepare("SELECT alias_key, alias_name, canonical_name, created_at FROM artist_merges")
            .and_then(|mut s| {
                s.query_map([], |r| {
                    let ak: String = r.get(0)?;
                    Ok((
                        ak.clone(),
                        json!({
                            "aliasKey": ak,
                            "aliasName": r.get::<_, String>(1)?,
                            "canonicalName": r.get::<_, String>(2)?,
                            "createdAt": r.get::<_, i64>(3)?,
                        }),
                    ))
                })
                .map(|it| it.flatten().collect())
            })
            .unwrap_or_default()
    }

    pub fn record_artist_merges_batch(
        &self,
        kind: &str,
        summary_prefix: &str,
        actor: &str,
        before: &HashMap<String, Value>,
    ) -> ApiResult<Option<String>> {
        let after = self.snapshot_artist_merges();
        let mut all_keys: HashSet<&String> = before.keys().collect();
        all_keys.extend(after.keys());
        let mut keys: Vec<&String> = all_keys.into_iter().collect();
        keys.sort();
        let mut changes = Vec::new();
        for k in keys {
            let b = before.get(k);
            let a = after.get(k);
            if b != a {
                changes.push(json!({
                    "aliasKey": k,
                    "before": b.cloned().unwrap_or(Value::Null),
                    "after": a.cloned().unwrap_or(Value::Null),
                }));
            }
        }
        if changes.is_empty() {
            return Ok(None);
        }
        let bid = new_batch_id("amrg");
        let summary = format!("{summary_prefix}：变更 {} 条别名规则", changes.len());
        let db = self.db();
        record_batch_locked(
            &db,
            &bid,
            kind,
            &summary,
            actor,
            &json!({"changedRules": changes.len(), "changes": changes}),
            &json!({"type": "artist_merges", "changes": changes}),
        )?;
        Ok(Some(bid))
    }
}

fn collect_track_inputs(op: &Value) -> Vec<Value> {
    let mut out = Vec::new();
    if let Some(arr) = op.get("items").and_then(Value::as_array) {
        out.extend(arr.iter().cloned());
    }
    if let Some(arr) = op.get("tracks").and_then(Value::as_array) {
        out.extend(arr.iter().cloned());
    }
    if let Some(arr) = op.get("track_ids").or_else(|| op.get("ids")).and_then(Value::as_array) {
        for v in arr {
            out.push(json!({"id": util::py_int(v, 0)}));
        }
    }
    if let Some(tr) = op.get("track").filter(|v| v.is_object()) {
        out.push(tr.clone());
    }
    if let Some(id_v) = op.get("track_id").or_else(|| op.get("id")).filter(|v| !v.is_null()) {
        out.push(json!({"id": util::py_int(id_v, 0)}));
    }
    out
}

/// Also expose `ids_json` usage check if needed.
#[allow(dead_code)]
fn _keep_ids_json_ref(ids: &[i64]) -> String {
    ids_json(ids)
}
