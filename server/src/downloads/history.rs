//! Bounded diagnostic history. Never retain raw errors, request parameters or response bodies.
use super::*;

const KEEP: usize = 64;
const EVENTS: usize = 64;
type Job = Map<String, Value>;

pub(super) fn start(j: &mut Job) {
    let serial = util::py_int(jget(j, "historySerial"), 0)
        .saturating_add(1)
        .max(util::py_int(jget(j, "attempts"), 1));
    j.insert("historySerial".into(), json!(serial));
    if !jget(j, "history").is_array() {
        j.insert("history".into(), json!([]));
    }
    let list = j.get_mut("history").unwrap().as_array_mut().unwrap();
    if list.len() >= KEEP {
        list.drain(..list.len() + 1 - KEEP);
    }
    list.push(json!({"number":serial,"started":util::now_ms(),"events":[]}));
    note(j, "开始", None);
}

pub(super) fn note(j: &mut Job, event: &str, offset: Option<i64>) {
    let bytes = offset.unwrap_or_else(|| util::py_int(jget(j, "bytes"), 0));
    let total = util::py_int(jget(j, "total"), 0);
    let stage = match jget(j, "stage").as_str() {
        Some("resolving") => "地址解析",
        Some("downloading") => "音频传输",
        Some("remuxing") => "封装",
        Some("tagging") => "标签与校验",
        Some("uploading") => "存储写入",
        Some("sidecars") => "封面与歌词",
        Some("database" | "indexing") => "媒体库入库",
        _ => "任务",
    };
    let Some(last) = j
        .get_mut("history")
        .and_then(Value::as_array_mut)
        .and_then(|l| l.last_mut())
    else {
        return;
    };
    let Some(events) = last.get_mut("events").and_then(Value::as_array_mut) else {
        return;
    };
    if let Some(prev) = events.last_mut() {
        if event.starts_with("HTTP 2") && prev["event"] == event {
            prev["count"] = json!(util::i(prev, "count", 1) + 1);
            prev["bytes"] = json!(bytes);
            prev["total"] = json!(total);
            return;
        }
    }
    if events.len() >= EVENTS {
        events.remove(1);
        last["truncated"] = json!(true);
    }
    last["events"]
        .as_array_mut()
        .unwrap()
        .push(json!({"at":util::now_ms(),"stage":stage,"event":event,"bytes":bytes,"total":total}));
}

pub(super) fn reason(error: &str) -> String {
    let msg = inventory::evidence(error);
    if msg != "原因待核实" {
        return msg;
    }
    let low = error.to_lowercase();
    for (pattern, text) in [
        ("http 410", "HTTP 410"),
        ("connection reset", "连接重置"),
        ("连接提前断开", "连接提前断开"),
        ("connection refused", "连接被拒绝"),
        ("permission denied", "写入权限不足"),
        ("分片返回空数据", "分片返回空数据"),
        ("unexpected eof", "连接提前关闭"),
        ("已取消", "任务取消"),
    ] {
        if low.contains(pattern) {
            return text.into();
        }
    }
    msg
}

impl Downloads {
    pub(super) fn trace_event(&self, id: &str, event: &str, offset: Option<i64>) {
        let mut i = self.inner.lock();
        if let Some(j) = i.jobs.get_mut(id) {
            if matches!(jstate(j).as_str(), "preparing" | "transferring") {
                note(j, event, offset);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn history_survives_restart_and_separates_retries() {
        let mut j = json!({"id":"demo","attempts":25,"state":"failed","stage":"downloading"})
            .as_object()
            .unwrap()
            .clone();
        assert!(j.get("history").is_none());
        for _ in 0..66 {
            start(&mut j);
            note(&mut j, "HTTP 403", Some(123));
            note(
                &mut j,
                &reason("仅返回试听片段 / 返回空地址 https://invalid.example/token?secret=123"),
                None,
            );
        }
        let mut i = Inner::default();
        i.restore(j);
        let snap = i.snapshot().unwrap();
        assert!(!snap.contains("secret"));
        let job = &serde_json::from_str::<Value>(&snap).unwrap()[0];
        assert_eq!(job["history"].as_array().unwrap().len(), 64);
        assert_eq!(job["history"][63]["number"], 90);
        assert_eq!(job["history"][63]["events"][1]["bytes"], 123);
        assert_eq!(
            job["history"][63]["events"][2]["event"],
            "仅返回试听片段 / 返回空地址"
        );
    }
}
