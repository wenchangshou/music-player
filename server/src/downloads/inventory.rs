//! Album manifests contain catalogue metadata only. Never contact a provider during an audit.
use super::*;

pub(super) fn diagnosis(error: &str) -> &'static str {
    let s = error.to_lowercase();
    if s.contains("user_blocked") || s.contains("account is blocked") {
        "平台报告账号受限"
    } else if s.contains("各区账号均仅返回") {
        "旧记录，权限或资源原因未明"
    } else if s.contains("试听") && s.contains("空地址") {
        "试听与空地址并存，原因未明"
    } else if s.contains("完整性校验失败") || s.contains("音频文件为空或损坏") {
        "文件校验未通过"
    } else if s.contains("重封装失败") {
        "音频封装失败"
    } else if s.contains("no space left") || s.contains("空间不足") {
        "存储空间不足"
    } else if s.contains("会员已到期") || s.contains("subscription expired") {
        "会员到期"
    } else if s.contains("http 401") || s.contains("令牌过期") {
        "授权失效"
    } else if s.contains("http 429") {
        "请求限流"
    } else if s.contains("http 403") {
        "访问被拒，封禁未确认"
    } else if s.contains("http 404") {
        "资源未找到，可能已下架"
    } else if s.contains("试听") {
        "仅返回试听片段"
    } else if s.contains("空地址") {
        "未返回资源地址"
    } else if s.contains("连接 qobuz 失败") || transient(&s) {
        "临时连接或服务异常"
    } else {
        "原因待核实"
    }
}

pub(super) fn transient(s: &str) -> bool {
    let s = s.to_lowercase();
    [
        "database is locked",
        "database is busy",
        "sqlite_busy",
        "超时",
        "timeout",
        "timed out",
        "connection reset",
        "http 502",
        "http 503",
        "http 504",
    ]
    .iter()
    .any(|k| s.contains(k))
}

fn entry(t: &Value, id: i64, title: &str) -> Value {
    json!({"id":id,"title":title,"streamable":t["streamable"].as_bool(),"quality":t["qualityLabel"],"disc":util::i(t,"discNumber",1).max(1),"number":util::i(t,"trackNumber",0)})
}

pub(super) fn manifest(tracks: &[Value]) -> Value {
    let first = tracks.first().unwrap_or(&Value::Null);
    let rows: Vec<_> = tracks
        .iter()
        .map(|t| entry(t, util::i(t, "id", 0), &util::s(t, "title")))
        .collect();
    json!({"album":first["album"],"artist":first["albumArtist"],"total":util::i(first,"albumTotal",0),"rows":rows})
}

#[derive(Default)]
struct Index {
    ids: HashSet<i64>,
    paths: HashSet<(String, String)>,
    jobs: HashMap<i64, Value>,
    states: HashMap<i64, (String, String)>,
}

fn report(key: &str, m: &Value, idx: &Index) -> Value {
    let mut rows = util::as_arr(m.get("rows")).to_vec();
    rows.sort_by_key(|t| (util::i(t, "disc", 1), util::i(t, "number", 0)));
    let mut slots = HashSet::new();
    let mut ids = HashSet::new();
    let mut complete = 0;
    let mut active = 0;
    let mut missing = vec![];
    let mut ambiguous = false;
    for t in &rows {
        let id = util::i(t, "id", 0);
        let d = util::i(t, "disc", 1);
        let n = util::i(t, "number", 0);
        if id == 0 || n <= 0 || !slots.insert((d, n)) || !ids.insert(id) {
            ambiguous = true;
        }
        if id != 0 && idx.ids.contains(&id) {
            complete += 1;
            continue;
        }
        let (state, error) = idx.states.get(&id).cloned().unwrap_or_default();
        let reason = match state.as_str() {
            "queued" | "preparing" | "transferring" | "waiting" => {
                active += 1;
                continue;
            }
            "failed" => diagnosis(&error),
            "cancelled" => "已取消",
            "complete" => "完成记录未匹配到库内文件",
            _ => "未找到入库记录",
        };
        missing.push(format!(
            "CD{d} · {}  {}  · {} · ID {}",
            if n > 0 { n.to_string() } else { "?".into() },
            util::s(t, "title"),
            reason,
            classify_online_track_id(id).1
        ));
    }
    let total = util::i(m, "total", 0);
    let unknown = total <= 0
        || total != rows.len() as i64
        || ambiguous
        || slots.iter().any(|&(d, n)| {
            (n > 1 && !slots.contains(&(d, n - 1))) || (d > 1 && !slots.contains(&(d - 1, 1)))
        });
    let ok = !unknown && active == 0 && missing.is_empty();
    let count = if total > 0 {
        total.to_string()
    } else {
        "?".into()
    };
    let line = format!(
        "已入库 {complete}/{count} · 缺失 {} · 进行中 {active}{}",
        missing.len(),
        if unknown {
            " · 清单待核实"
        } else if ok {
            " · 曲目齐全"
        } else {
            ""
        }
    );
    let mut summary = line.clone();
    if total > rows.len() as i64 {
        summary += &format!("\n另有 {} 首未取得曲目信息", total - rows.len() as i64);
    }
    if !missing.is_empty() {
        summary += "\n";
        summary += &missing.join("\n");
    }
    json!({"batch":key,"album":m["album"],"artist":m["artist"],"ok":ok,"unknown":unknown,"total":total,"active":active,"complete":complete,"missing":missing,"line":line,"summary":summary,"repairable":false})
}

// Keep provider URLs, account identifiers and local paths out of exported reports.
pub(super) fn evidence(error: &str) -> String {
    let s = error.to_lowercase();
    if s.contains("各区账号均仅返回") {
        return "旧记录未区分试听、空地址和访问错误".into();
    }
    let mut facts = Vec::new();
    for code in [400, 401, 403, 404, 408, 429, 500, 502, 503, 504] {
        let needle = format!("http {code}");
        if s.match_indices(&needle)
            .any(|(i, _)| !s[i + needle.len()..].starts_with(|c: char| c.is_ascii_digit()))
        {
            facts.push(format!("HTTP {code}"));
        }
    }
    if s.contains("试听") {
        facts.push("仅返回试听片段".into());
    }
    if s.contains("空地址") {
        facts.push("返回空地址".into());
    }
    if s.contains("user_blocked") {
        facts.push("USER_BLOCKED".into());
    }
    if s.contains("database is locked") || s.contains("sqlite_busy") {
        facts.push("本地数据库忙".into());
    }
    if s.contains("timeout") || s.contains("超时") || s.contains("timed out") {
        facts.push("请求超时".into());
    }
    if facts.is_empty() {
        diagnosis(error).into()
    } else {
        facts.join(" / ")
    }
}

fn compare(m: &Value, idx: &Index, check: &Value) -> Value {
    let mut rows = util::as_arr(m.get("rows")).to_vec();
    rows.sort_by_key(|r| (util::i(r, "disc", 1), util::i(r, "number", 0)));
    let mut lines = Vec::new();
    let mut failed = 0;
    let mut success = 0;
    let mut success_available = 0;
    let mut unavailable = 0;
    let mut local_failures = 0;
    let mut mixed = false;
    let mut preview = false;
    let mut codes = HashSet::new();
    let mut details = Vec::new();
    for r in rows {
        let id = util::i(&r, "id", 0);
        let (source, native) = classify_online_track_id(id);
        let job = idx.jobs.get(&id).unwrap_or(&Value::Null);
        let state = util::s(job, "state");
        let stored = id != 0 && idx.ids.contains(&id);
        let flag = job["streamable"]
            .as_bool()
            .or_else(|| r["streamable"].as_bool());
        let availability = match flag {
            Some(true) => "目录可播",
            Some(false) => "目录不可播",
            None => "目录未标注",
        };
        let status = match state.as_str() {
            "failed" => "失败",
            "cancelled" => "已取消",
            "complete" if stored => "成功",
            "complete" => "完成但未匹配入库",
            "queued" | "preparing" | "waiting" | "transferring" => "进行中",
            _ if stored => "已入库，无该专辑任务",
            _ => "无任务记录",
        };
        let stage = match job["stage"].as_str() {
            Some("resolving") => "解析地址",
            Some("downloading") => "传输",
            Some("tagging") => "校验与标签",
            Some("remuxing") => "封装",
            Some("uploading") => "写入目标存储",
            Some("sidecars") => "保存附属文件",
            Some("database" | "indexing") => "媒体库入库",
            _ => "",
        };
        let facts = if state == "failed" {
            failed += 1;
            if flag == Some(false) {
                unavailable += 1;
            }
            let err = util::s(job, "error");
            let e = evidence(&err);
            if matches!(
                job["stage"].as_str(),
                Some("uploading" | "tagging" | "remuxing" | "database" | "indexing" | "sidecars")
            ) {
                local_failures += 1;
            }
            preview |= e.contains("仅返回试听片段");
            mixed |= e.contains("仅返回试听片段") && e.contains("返回空地址");
            codes.insert(e.clone());
            e
        } else {
            if state == "complete" && stored {
                success += 1;
                if flag == Some(true) {
                    success_available += 1;
                }
            }
            String::new()
        };
        let disc = util::i(&r, "disc", 1);
        let number = util::i(&r, "number", 0);
        let title = util::s(&r, "title");
        let quality = util::or(util::s(job, "quality"), &util::s(&r, "quality"));
        let attempts = job["attempts"].as_i64();
        let mut info = vec![format!("{source} · ID {native}"), availability.into()];
        if !quality.is_empty() {
            info.push(format!("标注音质 {quality}"));
        }
        if state == "failed" && !stage.is_empty() {
            info.push(format!("失败阶段：{stage}"));
        }
        if state == "complete" && !util::s(job, "resolution").is_empty() {
            info.push(format!("实际音质 {}", util::s(job, "resolution")));
        }
        if let Some(n) = attempts {
            info.push(format!("尝试 {n} 次"));
        }
        if stored && status != "成功" {
            info.push("库内已有".into());
        }
        if !facts.is_empty() {
            info.push(facts.clone());
        }
        let meta = info.join(" · ");
        let pos = format!(
            "CD{disc} · {}",
            if number > 0 {
                number.to_string()
            } else {
                "?".into()
            }
        );
        lines.push(format!("{pos}  {title}\n{status} · {meta}"));
        details.push(json!({"position":pos,"title":title,"status":status,"meta":meta,"evidence":facts,"failureStage":if state=="failed"{stage}else{""},"nativeId":native,"stored":stored,"streamable":flag}));
    }
    let mut notes = vec![format!(
        "本专辑各曲最近记录 · 成功并入库 {success} 首 · 失败 {failed} 首"
    )];
    if util::b(check, "unknown") {
        notes.push("清单不全或编号有疑点，只比较已知曲目。".into());
    }
    if failed == 1 && success > 0 && success + failed == details.len() && !util::b(check, "unknown")
    {
        notes.push("仅一首失败，其余均已入库。未记录各次使用的账号，不能据此判断会员状态。".into());
    } else if failed > 0 && success == 0 {
        notes.push("缺少本专辑的成功样本，无法判断是否仅个别曲目受影响。".into());
    }
    if success_available > 0 && unavailable > 0 {
        notes.push(format!("目录标记存在差异：{unavailable} 首失败曲目标为不可播，{success_available} 首成功曲目标为可播。标记来自入队时的目录。"));
    }
    if local_failures > 0 {
        notes.push(format!(
            "{local_failures} 首在传输后的处理或入库阶段失败，请优先检查文件校验与目标存储。"
        ));
    }
    if codes.iter().any(|s| s.contains("HTTP 403")) {
        notes.push("403 表示请求被拒，单凭此代码不能确认封号。".into());
    }
    if codes.iter().any(|s| s.contains("HTTP 404")) {
        notes.push("404 表示该次请求未找到资源，不能确认曲目已永久下架。".into());
    }
    if mixed {
        notes.push("同一曲目的不同响应分别出现试听片段和空地址。未取得完整地址，无法区分单曲授权、资源配置或临时接口异常。".into());
    } else if preview {
        notes.push("试听标记只说明该次返回了片段，无法确认会员过期或版权限制。".into());
    }
    if failed > 1 && codes.len() == 1 && !codes.contains("原因待核实") {
        notes.push("多首曲目有相同的返回信号，不能仅凭这一点确定共同原因。".into());
    }
    let summary = notes.join("\n");
    json!({"overview":summary,"tracks":details,"text":format!("{summary}\n\n{}",lines.join("\n\n"))})
}

impl Downloads {
    pub(super) fn audit(&self, batch: &str, all: bool) -> ApiResult<Value> {
        if !all && batch.is_empty() {
            return util::fail(400, "请选择专辑");
        }
        let mut albums = BTreeMap::new();
        let mut idx = Index::default();
        let mut read = || -> rusqlite::Result<()> {
            let db = self.store.read_db();
            let mut q=db.prepare("SELECT key,value FROM kv_store WHERE key GLOB 'album_manifest:alb:*' AND (?1 OR key=?2)")?;
            for row in q.query_map(
                rusqlite::params![all, format!("album_manifest:{batch}")],
                |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
            )? {
                let (k, v) = row?;
                if let Ok(m) = serde_json::from_str::<Value>(&v) {
                    albums.insert(k["album_manifest:".len()..].to_owned(), m);
                }
            }
            let mut q=db.prepare("SELECT source_id,rel_path,CASE WHEN instr(meta_json,'libraryOriginTrack')>0 THEN CASE WHEN json_valid(meta_json) THEN CAST(json_extract(meta_json,'$.libraryOriginTrack') AS INTEGER) END END FROM source_tracks WHERE file_size>0")?;
            let mut rows = q.query([])?;
            while let Some(r) = rows.next()? {
                if let Some(id) = r.get::<_, Option<i64>>(2)? {
                    idx.ids.insert(id);
                } else {
                    idx.paths.insert((r.get(0)?, r.get(1)?));
                }
            }
            Ok(())
        };
        read().map_err(|_| util::ApiError::bad("曲库索引读取失败，请稍后重试"))?;
        let mut legacy = BTreeMap::new();
        let mut seen = HashSet::new();
        {
            let i = self.inner.lock();
            for jid in &i.order {
                let Some(j) = i.jobs.get(jid) else { continue };
                let id = jtrack(j);
                let state = jstate(j);
                let s = |k| util::py_str(jget(j, k));
                if state == "complete" && idx.paths.contains(&(s("targetSourceId"), s("savedPath")))
                {
                    idx.ids.insert(id);
                }
                let key = s("batch");
                if !all && key == batch {
                    let tm = jget(j, "trackMeta");
                    let job = json!({"state":state,"error":s("error"),"streamable":tm["streamable"].as_bool(),
                        "stage":jget(j,"failureStage"),"resolution":jget(j,"resolution"),"quality":tm["qualityLabel"],"attempts":jget(j,"attempts"),"createdAt":jget(j,"createdAt")});
                    if idx.jobs.get(&id).is_none_or(|old| {
                        util::i(old, "createdAt", 0) <= util::i(&job, "createdAt", 0)
                    }) {
                        idx.jobs.insert(id, job);
                    }
                }
                idx.states.insert(id, (state, s("error")));
                if (if all {
                    !key.starts_with("alb:")
                } else {
                    key != batch
                }) || albums.contains_key(&key)
                {
                    continue;
                }
                let m = legacy
                    .entry(key)
                    .or_insert_with(|| json!({"album":s("album"),"artist":s("artist"),"rows":[]}));
                let rows = m["rows"].as_array_mut().unwrap();
                if seen.insert((s("batch"), id)) {
                    rows.push(entry(jget(j, "trackMeta"), id, &s("title")));
                }
            }
        }
        albums.extend(legacy);
        if !all {
            let m = albums.get(batch).unwrap_or(&Value::Null);
            for (id, job) in &idx.jobs {
                idx.states
                    .insert(*id, (util::s(job, "state"), util::s(job, "error")));
            }
            let mut check = report(batch, m, &idx);
            check["comparison"] = compare(m, &idx, &check);
            return Ok(json!({"check":check}));
        }
        let mut reports: Vec<_> = albums.iter().map(|(k, m)| report(k, m, &idx)).collect();
        reports.sort_by_key(|m| {
            (
                util::b(m, "ok"),
                std::cmp::Reverse(util::as_arr(m.get("missing")).len()),
            )
        });
        Ok(json!({"albums":reports}))
    }
}

#[test]
fn inventory_handles_missing_movements_and_partial_lists() {
    let mut idx = Index::default();
    idx.ids.insert(11);
    let mut m = manifest(&[
        json!({"albumTotal":2,"trackNumber":1,"id":11}),
        json!({"trackNumber":1,"discNumber":2,"id":12,"title":"Finale"}),
    ]);
    idx.states.insert(12, ("failed".into(), "HTTP 404".into()));
    let r = report("a", &m, &idx);
    assert_eq!(r["complete"], 1);
    assert!(r["summary"].as_str().unwrap().contains("CD2 · 1  Finale"));
    assert!(!util::b(&r, "ok"));
    idx.ids.insert(12);
    assert!(util::b(&report("a", &m, &idx), "ok"));
    m["total"] = json!(3);
    assert!(!util::b(&report("a", &m, &idx), "ok"));
    assert_ne!(diagnosis("HTTP 403"), diagnosis("USER_BLOCKED"));
}

#[test]
fn pending_unknown_and_duplicates_are_never_complete() {
    let mut idx = Index::default();
    let mut m = manifest(&[
        json!({"albumTotal":2,"trackNumber":1,"id":10}),
        json!({"trackNumber":1,"id":11}),
    ]);
    idx.ids.insert(10);
    idx.states.insert(11, ("queued".into(), String::new()));
    let a = report("a", &m, &idx);
    assert_eq!(a["active"], 1);
    assert_eq!(a["missing"], json!([]));
    idx.ids.insert(11);
    assert_eq!(report("a", &m, &idx)["ok"], false);
    m["rows"][1]["number"] = json!(2);
    m["total"] = json!(0);
    assert_eq!(report("a", &m, &idx)["unknown"], true);
    assert_eq!(report("empty", &Value::Null, &idx)["ok"], false);
    assert!(!transient("HTTP 403"));
}

#[test]
fn compare_keeps_conflicting_evidence_and_unknown_catalogue_values() {
    let mut idx = Index::default();
    idx.ids.insert(11);
    idx.jobs
        .insert(11, json!({"state":"complete","streamable":true}));
    idx.jobs.insert(12,json!({"state":"failed","error":"仅返回试听片段 / 返回空地址 https://private.invalid?token=demo"}));
    let m = manifest(&[
        json!({"id":12,"trackNumber":2,"albumTotal":2}),
        json!({"id":11,"trackNumber":1}),
    ]);
    let c = compare(&m, &idx, &report("album", &m, &idx));
    assert_eq!(c["tracks"][0]["nativeId"], 11);
    assert_eq!(c["tracks"][1]["evidence"], "仅返回试听片段 / 返回空地址");
    assert!(c["tracks"][1]["streamable"].is_null());
    assert!(c["overview"].as_str().unwrap().contains("仅一首失败"));
    assert!(!c.to_string().contains("private.invalid"));
    idx.jobs.get_mut(&12).unwrap()["streamable"] = json!(false);
    assert!(compare(&m, &idx, &report("album", &m, &idx))["overview"]
        .as_str()
        .unwrap()
        .contains("目录标记存在差异"));
    idx.jobs.remove(&11);
    assert!(!compare(&m, &idx, &report("album", &m, &idx))["overview"]
        .as_str()
        .unwrap()
        .contains("仅一首失败"));
    assert_eq!(evidence("HTTP 403 / HTTP 404"), "HTTP 403 / HTTP 404");
    assert_ne!(diagnosis("仅返回试听片段 / 返回空地址"), "仅有试听权限");
}
