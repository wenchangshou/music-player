//! Online maintenance of Classical Guide work introductions (`composerKey` + `code`).
//!
//! - Canonical work catalog is loaded from `android/app/src/main/assets/classical/guide.json`.
//! - Persisted introductions live in SQLite table `classical_guide_introductions` with
//!   per-work `revision` and a monotonic global `classical_guide_revision` in `kv_store`.
//! - Existing `note` (listening tips) and library track metadata (`source_tracks`) are
//!   never modified by this module.
//! - Every `apply` runs inside a single `BEGIN IMMEDIATE` transaction (all-or-nothing)
//!   and records an auditable, rollbackable batch in `mcp_change_batches`.

use super::{Store, Value};
use crate::util::{self, ApiResult};
use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use serde::Deserialize;
use serde_json::{json, Map};
use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

const GUIDE_REV_KV_KEY: &str = "classical_guide_revision";
const MAX_BATCH_ITEMS: usize = 200;
const MAX_INTRO_CHARS: usize = 4000;

#[derive(Debug, Clone)]
pub struct CatalogWork {
    pub composer_key: String,
    pub composer_name: String,
    pub era: String,
    pub code: String,
    pub title: String,
    pub english: String,
    pub form: String,
    pub note: String,
    pub static_introduction: String,
}

struct GuideCatalog {
    works: Vec<CatalogWork>,
    by_key: HashMap<(String, String), Vec<usize>>,
}

#[derive(Deserialize)]
struct RawGuide {
    #[serde(default)]
    composers: Vec<RawComposer>,
}

#[derive(Deserialize)]
struct RawComposer {
    key: String,
    #[serde(default)]
    name: String,
    #[serde(default)]
    era: String,
    #[serde(default)]
    works: Vec<RawWork>,
}

#[derive(Deserialize)]
struct RawWork {
    #[serde(default)]
    code: String,
    #[serde(default)]
    title: String,
    #[serde(default)]
    english: String,
    #[serde(default)]
    form: String,
    #[serde(default)]
    note: String,
    #[serde(default)]
    introduction: String,
}

static CATALOG: LazyLock<GuideCatalog> = LazyLock::new(|| {
    let raw: RawGuide = serde_json::from_str(include_str!(
        "../../../../android/app/src/main/assets/classical/guide.json"
    ))
    .expect("classical guide.json");
    let mut works = Vec::new();
    let mut by_key: HashMap<(String, String), Vec<usize>> = HashMap::new();
    for c in raw.composers {
        let ck = c.key.trim().to_string();
        for w in c.works {
            let code = w.code.trim().to_string();
            let idx = works.len();
            works.push(CatalogWork {
                composer_key: ck.clone(),
                composer_name: c.name.clone(),
                era: c.era.clone(),
                code: code.clone(),
                title: w.title,
                english: w.english,
                form: w.form,
                note: w.note,
                static_introduction: w.introduction,
            });
            if !ck.is_empty() && !code.is_empty() {
                by_key.entry((ck.clone(), code)).or_default().push(idx);
            }
        }
    }
    GuideCatalog { works, by_key }
});

impl GuideCatalog {
    fn lookup_unique(&self, composer_key: &str, code: &str) -> Result<&CatalogWork, &'static str> {
        let key = (composer_key.to_string(), code.to_string());
        match self.by_key.get(&key) {
            Some(indices) if indices.len() == 1 => Ok(&self.works[indices[0]]),
            Some(_) => Err("目录中存在重复的 composerKey + code，拒绝模糊匹配"),
            None => Err("目录中未找到匹配的 composerKey + code"),
        }
    }
}

#[derive(Debug, Clone)]
struct PersistedIntro {
    introduction: String,
    revision: i64,
    updated_at: i64,
    updated_by: String,
}

fn read_guide_revision(conn: &Connection) -> i64 {
    conn.query_row("SELECT value FROM kv_store WHERE key = ?", [GUIDE_REV_KV_KEY], |r| r.get::<_, String>(0))
        .optional()
        .ok()
        .flatten()
        .and_then(|s| s.trim().parse::<i64>().ok())
        .unwrap_or(0)
}

pub(super) fn bump_guide_revision_tx(tx: &rusqlite::Transaction<'_>) -> rusqlite::Result<i64> {
    let next = read_guide_revision(tx) + 1;
    tx.execute(
        "INSERT INTO kv_store (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
        params![GUIDE_REV_KV_KEY, next.to_string()],
    )?;
    Ok(next)
}

fn load_persisted_map(conn: &Connection) -> HashMap<(String, String), PersistedIntro> {
    let mut out = HashMap::new();
    let Ok(mut st) = conn.prepare(
        "SELECT composer_key, code, introduction, revision, updated_at, updated_by FROM classical_guide_introductions",
    ) else {
        return out;
    };
    let Ok(rows) = st.query_map([], |r| {
        Ok((
            r.get::<_, String>(0)?,
            r.get::<_, String>(1)?,
            PersistedIntro {
                introduction: r.get(2)?,
                revision: r.get(3)?,
                updated_at: r.get(4)?,
                updated_by: r.get(5)?,
            },
        ))
    }) else {
        return out;
    };
    for row in rows.flatten() {
        out.insert((row.0, row.1), row.2);
    }
    out
}

fn load_one_persisted(conn: &Connection, composer_key: &str, code: &str) -> rusqlite::Result<Option<PersistedIntro>> {
    conn.query_row(
        "SELECT introduction, revision, updated_at, updated_by
         FROM classical_guide_introductions WHERE composer_key = ? AND code = ?",
        params![composer_key, code],
        |r| {
            Ok(PersistedIntro {
                introduction: r.get(0)?,
                revision: r.get(1)?,
                updated_at: r.get(2)?,
                updated_by: r.get(3)?,
            })
        },
    )
    .optional()
}

fn key_str(composer_key: &str, code: &str) -> String {
    format!("{composer_key}::{code}")
}

#[derive(Debug, Clone)]
struct ParsedInputItem {
    index: usize,
    composer_key: String,
    code: String,
    introduction: String,
    expected_revision: Option<i64>,
}

fn opt_i64(v: &Value, keys: &[&str]) -> Result<Option<i64>, String> {
    for &k in keys {
        if let Some(raw) = v.get(k) {
            if raw.is_null() {
                continue;
            }
            if let Some(n) = raw.as_i64() {
                return Ok(Some(n));
            }
            return Err(format!("{k} 必须为整数"));
        }
    }
    Ok(None)
}

fn parse_input_items(raw_items: &[Value]) -> (Vec<ParsedInputItem>, Vec<Value>) {
    let mut parsed = Vec::with_capacity(raw_items.len());
    let mut invalid = Vec::new();
    for (idx, item) in raw_items.iter().enumerate() {
        let Some(obj) = item.as_object() else {
            invalid.push(json!({"index": idx, "reason": "条目必须为对象"}));
            continue;
        };
        let ck = obj
            .get("composerKey")
            .or_else(|| obj.get("composer_key"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        let code = obj.get("code").and_then(Value::as_str).map(str::trim).unwrap_or("");
        let intro_raw = obj.get("introduction");
        let intro = match intro_raw.and_then(Value::as_str) {
            Some(s) => s.trim(),
            None => {
                invalid.push(json!({
                    "index": idx,
                    "composerKey": ck,
                    "code": code,
                    "reason": "introduction 必须为字符串",
                }));
                continue;
            }
        };
        if ck.is_empty() || code.is_empty() {
            invalid.push(json!({
                "index": idx,
                "composerKey": ck,
                "code": code,
                "reason": "缺少 composerKey 或 code",
            }));
            continue;
        }
        if intro.is_empty() {
            invalid.push(json!({
                "index": idx,
                "composerKey": ck,
                "code": code,
                "reason": "introduction 不能为空",
            }));
            continue;
        }
        if intro.chars().count() > MAX_INTRO_CHARS {
            invalid.push(json!({
                "index": idx,
                "composerKey": ck,
                "code": code,
                "reason": format!("introduction 长度超过上限 ({MAX_INTRO_CHARS} 字)"),
            }));
            continue;
        }
        let expected_revision = match opt_i64(item, &["expectedRevision", "expected_revision"]) {
            Ok(v) => v,
            Err(reason) => {
                invalid.push(json!({
                    "index": idx,
                    "composerKey": ck,
                    "code": code,
                    "reason": reason,
                }));
                continue;
            }
        };
        parsed.push(ParsedInputItem {
            index: idx,
            composer_key: ck.to_string(),
            code: code.to_string(),
            introduction: intro.to_string(),
            expected_revision,
        });
    }
    (parsed, invalid)
}

struct EvaluatedPlan {
    guide_revision: i64,
    added: Vec<Value>,
    updated: Vec<Value>,
    unchanged: Vec<Value>,
    duplicates: Vec<Value>,
    unmatched: Vec<Value>,
    conflicts: Vec<Value>,
    invalid: Vec<Value>,
    writes: Vec<PlannedWrite>,
}

struct PlannedWrite {
    composer_key: String,
    code: String,
    title: String,
    action: &'static str, // "added" | "updated"
    before_exists: bool,
    before_introduction: String,
    before_revision: i64,
    before_updated_at: i64,
    before_updated_by: String,
    after_introduction: String,
    after_revision: i64,
}

fn evaluate_plan(
    conn: &Connection,
    raw_items: &[Value],
    expected_global_revision: Option<i64>,
) -> EvaluatedPlan {
    let guide_revision = read_guide_revision(conn);
    let persisted = load_persisted_map(conn);
    let (parsed, invalid) = parse_input_items(raw_items);

    let mut added = Vec::new();
    let mut updated = Vec::new();
    let mut unchanged = Vec::new();
    let mut duplicates = Vec::new();
    let mut unmatched = Vec::new();
    let mut conflicts = Vec::new();
    let mut writes = Vec::new();

    if let Some(exp) = expected_global_revision {
        if exp != guide_revision {
            conflicts.push(json!({
                "scope": "global",
                "expectedRevision": exp,
                "actualRevision": guide_revision,
                "reason": format!("全局版本冲突：当前 revision 为 {guide_revision}，预期为 {exp}"),
            }));
        }
    }

    let mut seen: HashMap<(String, String), usize> = HashMap::new();
    let mut dup_keys: HashSet<(String, String)> = HashSet::new();
    for item in &parsed {
        let k = (item.composer_key.clone(), item.code.clone());
        if let Some(&first_idx) = seen.get(&k) {
            dup_keys.insert(k);
            duplicates.push(json!({
                "index": item.index,
                "firstIndex": first_idx,
                "composerKey": item.composer_key,
                "code": item.code,
                "reason": format!("批次中存在重复键 {} + {}（与第 {} 项重复）", item.composer_key, item.code, first_idx),
            }));
        } else {
            seen.insert(k, item.index);
        }
    }

    for item in parsed {
        let k = (item.composer_key.clone(), item.code.clone());
        if dup_keys.contains(&k) {
            continue;
        }
        let work = match CATALOG.lookup_unique(&item.composer_key, &item.code) {
            Ok(w) => w,
            Err(reason) => {
                unmatched.push(json!({
                    "index": item.index,
                    "composerKey": item.composer_key,
                    "code": item.code,
                    "reason": reason,
                }));
                continue;
            }
        };
        let cur = persisted.get(&k);
        let cur_rev = cur.map(|c| c.revision).unwrap_or(0);
        if let Some(exp) = item.expected_revision {
            if exp != cur_rev {
                conflicts.push(json!({
                    "scope": "item",
                    "index": item.index,
                    "composerKey": item.composer_key,
                    "code": item.code,
                    "title": work.title,
                    "expectedRevision": exp,
                    "actualRevision": cur_rev,
                    "reason": format!("作品版本冲突：当前 revision 为 {cur_rev}，预期为 {exp}"),
                }));
                continue;
            }
        }
        match cur {
            None => {
                let entry = json!({
                    "index": item.index,
                    "composerKey": item.composer_key,
                    "code": item.code,
                    "title": work.title,
                    "before": Value::Null,
                    "after": item.introduction,
                    "currentRevision": 0,
                    "nextRevision": 1,
                    "notePreserved": !work.note.is_empty(),
                });
                added.push(entry);
                writes.push(PlannedWrite {
                    composer_key: item.composer_key,
                    code: item.code,
                    title: work.title.clone(),
                    action: "added",
                    before_exists: false,
                    before_introduction: String::new(),
                    before_revision: 0,
                    before_updated_at: 0,
                    before_updated_by: String::new(),
                    after_introduction: item.introduction,
                    after_revision: 1,
                });
            }
            Some(prev) if prev.introduction == item.introduction => {
                unchanged.push(json!({
                    "index": item.index,
                    "composerKey": item.composer_key,
                    "code": item.code,
                    "title": work.title,
                    "currentRevision": prev.revision,
                    "introduction": prev.introduction,
                }));
            }
            Some(prev) => {
                let next_rev = prev.revision + 1;
                let entry = json!({
                    "index": item.index,
                    "composerKey": item.composer_key,
                    "code": item.code,
                    "title": work.title,
                    "before": prev.introduction,
                    "after": item.introduction,
                    "currentRevision": prev.revision,
                    "nextRevision": next_rev,
                    "notePreserved": !work.note.is_empty(),
                });
                updated.push(entry);
                writes.push(PlannedWrite {
                    composer_key: item.composer_key,
                    code: item.code,
                    title: work.title.clone(),
                    action: "updated",
                    before_exists: true,
                    before_introduction: prev.introduction.clone(),
                    before_revision: prev.revision,
                    before_updated_at: prev.updated_at,
                    before_updated_by: prev.updated_by.clone(),
                    after_introduction: item.introduction,
                    after_revision: next_rev,
                });
            }
        }
    }

    EvaluatedPlan {
        guide_revision,
        added,
        updated,
        unchanged,
        duplicates,
        unmatched,
        conflicts,
        invalid,
        writes,
    }
}

impl Store {
    /// Public/client payload for Classical Guide & Work Detail pages.
    /// Returns persisted server overrides merged over static baseline plus monotonic `guideRevision`.
    pub fn classical_guide_introductions_payload(&self) -> Value {
        let db = self.read_db();
        let guide_revision = read_guide_revision(&db);
        let persisted = load_persisted_map(&db);
        let mut introductions = Map::new();
        let mut persisted_out = Map::new();
        for w in &CATALOG.works {
            let k = (w.composer_key.clone(), w.code.clone());
            let ks = key_str(&w.composer_key, &w.code);
            if let Some(p) = persisted.get(&k) {
                introductions.insert(ks.clone(), json!(p.introduction));
                persisted_out.insert(
                    ks,
                    json!({
                        "composerKey": w.composer_key,
                        "code": w.code,
                        "introduction": p.introduction,
                        "revision": p.revision,
                        "updatedAt": p.updated_at,
                    }),
                );
            } else if !w.static_introduction.is_empty() {
                introductions.insert(ks, json!(w.static_introduction));
            }
        }
        json!({
            "ok": true,
            "guideRevision": guide_revision,
            "catalogCount": CATALOG.works.len(),
            "persistedCount": persisted.len(),
            "introductions": introductions,
            "persisted": persisted_out,
        })
    }

    /// MCP `list`: browse canonical guide works with persisted introduction & revision state.
    pub fn classical_guide_list(
        &self,
        composer_key: &str,
        code: &str,
        query: &str,
        only_persisted: bool,
        only_missing: bool,
        offset: usize,
        limit: usize,
    ) -> Value {
        let db = self.read_db();
        let guide_revision = read_guide_revision(&db);
        let persisted = load_persisted_map(&db);
        let ck_f = composer_key.trim();
        let code_f = code.trim();
        let q_f = query.trim().to_lowercase();
        let lim = limit.clamp(1, 200);

        let mut matched: Vec<Value> = Vec::new();
        for w in &CATALOG.works {
            if !ck_f.is_empty() && w.composer_key != ck_f {
                continue;
            }
            if !code_f.is_empty() && w.code != code_f {
                continue;
            }
            let p = persisted.get(&(w.composer_key.clone(), w.code.clone()));
            if only_persisted && p.is_none() {
                continue;
            }
            if only_missing && p.is_some() {
                continue;
            }
            let effective_intro = p.map(|x| x.introduction.as_str()).unwrap_or(w.static_introduction.as_str());
            if !q_f.is_empty() {
                let hay = format!(
                    "{} {} {} {} {} {} {}",
                    w.composer_key, w.composer_name, w.code, w.title, w.english, w.form, effective_intro
                )
                .to_lowercase();
                if !hay.contains(&q_f) {
                    continue;
                }
            }
            matched.push(json!({
                "composerKey": w.composer_key,
                "composerName": w.composer_name,
                "era": w.era,
                "code": w.code,
                "title": w.title,
                "english": w.english,
                "form": w.form,
                "note": w.note,
                "introduction": effective_intro,
                "persistedIntroduction": p.map(|x| json!(x.introduction)).unwrap_or(Value::Null),
                "hasPersisted": p.is_some(),
                "source": if p.is_some() { "persisted" } else if !w.static_introduction.is_empty() { "static" } else { "none" },
                "revision": p.map(|x| x.revision).unwrap_or(0),
                "updatedAt": p.map(|x| x.updated_at).unwrap_or(0),
                "updatedBy": p.map(|x| x.updated_by.as_str()).unwrap_or(""),
            }));
        }

        let total = matched.len();
        let items: Vec<Value> = matched.into_iter().skip(offset).take(lim).collect();
        json!({
            "ok": true,
            "guideRevision": guide_revision,
            "catalogCount": CATALOG.works.len(),
            "persistedCount": persisted.len(),
            "total": total,
            "offset": offset,
            "limit": lim,
            "items": items,
        })
    }

    /// MCP `get`: retrieve one canonical work by exact `composerKey` + `code`.
    pub fn classical_guide_get(&self, composer_key: &str, code: &str) -> ApiResult<Value> {
        let ck = composer_key.trim();
        let cd = code.trim();
        if ck.is_empty() || cd.is_empty() {
            return util::fail(400, "缺少 composerKey 或 code");
        }
        let w = CATALOG.lookup_unique(ck, cd).map_err(|m| util::ApiError::new(404, m))?;
        let db = self.read_db();
        let guide_revision = read_guide_revision(&db);
        let p = load_one_persisted(&db, ck, cd)?;
        let effective_intro = p.as_ref().map(|x| x.introduction.as_str()).unwrap_or(w.static_introduction.as_str());
        Ok(json!({
            "ok": true,
            "guideRevision": guide_revision,
            "item": {
                "composerKey": w.composer_key,
                "composerName": w.composer_name,
                "era": w.era,
                "code": w.code,
                "title": w.title,
                "english": w.english,
                "form": w.form,
                "note": w.note,
                "introduction": effective_intro,
                "persistedIntroduction": p.as_ref().map(|x| json!(x.introduction)).unwrap_or(Value::Null),
                "hasPersisted": p.is_some(),
                "source": if p.is_some() { "persisted" } else if !w.static_introduction.is_empty() { "static" } else { "none" },
                "revision": p.as_ref().map(|x| x.revision).unwrap_or(0),
                "updatedAt": p.as_ref().map(|x| x.updated_at).unwrap_or(0),
                "updatedBy": p.as_ref().map(|x| x.updated_by.as_str()).unwrap_or(""),
            },
        }))
    }

    /// MCP `preview`: dry-run validation & diff for 1..=200 work introductions.
    pub fn classical_guide_preview(
        &self,
        raw_items: &[Value],
        expected_global_revision: Option<i64>,
    ) -> ApiResult<Value> {
        if raw_items.is_empty() {
            return util::fail(400, "至少需要提供 1 条作品介绍");
        }
        if raw_items.len() > MAX_BATCH_ITEMS {
            return util::fail(400, format!("单批最多提交 {MAX_BATCH_ITEMS} 条作品介绍（当前 {} 条）", raw_items.len()));
        }
        let db = self.read_db();
        let plan = evaluate_plan(&db, raw_items, expected_global_revision);
        let has_errors = !plan.duplicates.is_empty()
            || !plan.unmatched.is_empty()
            || !plan.conflicts.is_empty()
            || !plan.invalid.is_empty();
        Ok(json!({
            "ok": true,
            "preview": true,
            "canApply": !has_errors && !plan.writes.is_empty(),
            "guideRevision": plan.guide_revision,
            "counts": {
                "submitted": raw_items.len(),
                "added": plan.added.len(),
                "updated": plan.updated.len(),
                "unchanged": plan.unchanged.len(),
                "duplicate": plan.duplicates.len(),
                "unmatched": plan.unmatched.len(),
                "conflict": plan.conflicts.len(),
                "invalid": plan.invalid.len(),
            },
            "added": plan.added,
            "updated": plan.updated,
            "unchanged": plan.unchanged,
            "duplicates": plan.duplicates,
            "unmatched": plan.unmatched,
            "conflicts": plan.conflicts,
            "invalid": plan.invalid,
        }))
    }

    /// MCP `apply`: atomic all-or-nothing batch upsert with optimistic locking & auditable `batchId`.
    pub fn classical_guide_apply(
        &self,
        raw_items: &[Value],
        expected_global_revision: Option<i64>,
        actor: &str,
    ) -> ApiResult<Value> {
        if raw_items.is_empty() {
            return util::fail(400, "至少需要提供 1 条作品介绍");
        }
        if raw_items.len() > MAX_BATCH_ITEMS {
            return util::fail(400, format!("单批最多提交 {MAX_BATCH_ITEMS} 条作品介绍（当前 {} 条）", raw_items.len()));
        }

        let actor_s = if actor.trim().is_empty() { "MCP" } else { actor.trim() };
        let mut db = self.db();
        let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let plan = evaluate_plan(&tx, raw_items, expected_global_revision);

        if !plan.invalid.is_empty() {
            return util::fail(
                400,
                format!("批次中存在 {} 条格式错误的作品介绍，已拒绝整批写入", plan.invalid.len()),
            );
        }
        if !plan.duplicates.is_empty() {
            return util::fail(
                400,
                format!("批次中存在 {} 处重复的 composerKey + code，已拒绝整批写入", plan.duplicates.len()),
            );
        }
        if !plan.unmatched.is_empty() {
            return util::fail(
                400,
                format!("批次中存在 {} 条目录未唯一匹配的作品，已拒绝整批写入", plan.unmatched.len()),
            );
        }
        if !plan.conflicts.is_empty() {
            return util::fail(
                409,
                format!(
                    "乐观锁版本冲突（{} 处），批次未写入；请先重新查询最新 revision 后重试",
                    plan.conflicts.len()
                ),
            );
        }

        if plan.writes.is_empty() {
            tx.commit()?;
            return Ok(json!({
                "ok": true,
                "applied": false,
                "batchId": Value::Null,
                "guideRevision": plan.guide_revision,
                "added": 0,
                "updated": 0,
                "unchanged": plan.unchanged.len(),
                "summary": format!("无实质变化（{} 条内容与当前一致）", plan.unchanged.len()),
            }));
        }

        let now = util::now_secs();
        let mut manifest_changes: Vec<Value> = Vec::with_capacity(plan.writes.len());
        let mut rollback_items: Vec<Value> = Vec::with_capacity(plan.writes.len());
        let mut added_n = 0usize;
        let mut updated_n = 0usize;

        for w in &plan.writes {
            tx.execute(
                "INSERT INTO classical_guide_introductions (composer_key, code, introduction, revision, updated_at, updated_by)
                 VALUES (?, ?, ?, ?, ?, ?)
                 ON CONFLICT(composer_key, code) DO UPDATE SET
                   introduction=excluded.introduction,
                   revision=excluded.revision,
                   updated_at=excluded.updated_at,
                   updated_by=excluded.updated_by",
                params![w.composer_key, w.code, w.after_introduction, w.after_revision, now, actor_s],
            )?;
            if w.action == "added" {
                added_n += 1;
            } else {
                updated_n += 1;
            }
            manifest_changes.push(json!({
                "composerKey": w.composer_key,
                "code": w.code,
                "title": w.title,
                "action": w.action,
                "before": if w.before_exists { json!(w.before_introduction) } else { Value::Null },
                "after": w.after_introduction,
                "beforeRevision": w.before_revision,
                "afterRevision": w.after_revision,
            }));
            rollback_items.push(json!({
                "composerKey": w.composer_key,
                "code": w.code,
                "title": w.title,
                "beforeExists": w.before_exists,
                "beforeIntroduction": w.before_introduction,
                "beforeRevision": w.before_revision,
                "beforeUpdatedAt": w.before_updated_at,
                "beforeUpdatedBy": w.before_updated_by,
                "afterRevision": w.after_revision,
            }));
        }

        let next_guide_rev = bump_guide_revision_tx(&tx)?;
        let batch_id = super::mcp_ops::next_batch_id_pub("cg");
        let summary = format!(
            "古典作品介绍更新：新增 {added_n} 条，修改 {updated_n} 条，无变化 {} 条（rev {} → {}）",
            plan.unchanged.len(),
            plan.guide_revision,
            next_guide_rev
        );
        let manifest = json!({
            "guideRevisionBefore": plan.guide_revision,
            "guideRevisionAfter": next_guide_rev,
            "actor": actor_s,
            "timestamp": now,
            "added": added_n,
            "updated": updated_n,
            "unchanged": plan.unchanged.len(),
            "changes": manifest_changes,
        });
        let rollback = json!({
            "type": "classical_guide_introductions",
            "guideRevisionBefore": plan.guide_revision,
            "guideRevisionAfter": next_guide_rev,
            "items": rollback_items,
        });
        tx.execute(
            "INSERT INTO mcp_change_batches (batch_id, kind, summary, actor, status, manifest_json, rollback_json, created_at, rolled_back_at)
             VALUES (?, 'classical_guide_introductions', ?, ?, 'applied', ?, ?, ?, 0)",
            params![
                batch_id,
                summary,
                actor_s,
                util::to_json(&manifest),
                util::to_json(&rollback),
                now,
            ],
        )?;
        tx.commit()?;

        Ok(json!({
            "ok": true,
            "applied": true,
            "batchId": batch_id,
            "guideRevision": next_guide_rev,
            "previousGuideRevision": plan.guide_revision,
            "added": added_n,
            "updated": updated_n,
            "unchanged": plan.unchanged.len(),
            "actor": actor_s,
            "timestamp": now,
            "summary": summary,
        }))
    }

    /// Resolve the latest `applied` classical guide introduction batch ID (used when `rollback` omits `batch_id`).
    pub fn latest_classical_guide_batch_id(&self) -> ApiResult<String> {
        let db = self.read_db();
        let bid: Option<String> = db
            .query_row(
                "SELECT batch_id FROM mcp_change_batches
                 WHERE kind = 'classical_guide_introductions' AND status = 'applied'
                 ORDER BY created_at DESC, rowid DESC LIMIT 1",
                [],
                |r| r.get(0),
            )
            .optional()?;
        bid.ok_or_else(|| util::ApiError::new(404, "没有可回滚的古典作品介绍修改批次"))
    }
}
