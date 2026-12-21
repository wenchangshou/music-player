//! OpenAI-compatible chat completions: the admin-configured AI (stored in `ai_config`), the
//! relay-style managed gateway with per-account hourly limits (former `ai_gateway.py`), and
//! background AI jobs polled by the web remote.

use crate::sources::Store;
use crate::util::{self, ApiError, ApiResult};
use parking_lot::Mutex;
use reqwest::blocking::Client;
use serde_json::{json, Map, Value};
use std::collections::HashMap;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

pub const CHINESE: &str = "语言要求：无论你平时使用什么语言，所有回答、说明和推荐理由一律用简体中文书写。歌曲、专辑、艺人名称保持原文，不要翻译；要求输出 JSON 时，键名和格式照旧，名称字段只写原文。";

/// The messages with the language rule added to the first system message, or prepended.
pub fn in_chinese(messages: Vec<Value>) -> Vec<Value> {
    let mut out = messages;
    if let Some(i) = out.iter().position(|m| m.get("role").and_then(Value::as_str) == Some("system")) {
        let content = util::py_str(out[i].get("content").unwrap_or(&Value::Null));
        out[i] = json!({"role": "system", "content": format!("{content}\n\n{CHINESE}")});
        return out;
    }
    let mut v = vec![json!({"role": "system", "content": CHINESE})];
    v.extend(out);
    v
}

/// The assistant text of an OpenAI-compatible chat completion, or "".
pub fn reply_text(data: &Value) -> String {
    let choice = util::as_arr(data.get("choices")).first().cloned().unwrap_or(json!({}));
    let message = choice.get("message").cloned().unwrap_or(json!({}));
    let content = match message.get("content") {
        Some(Value::Array(parts)) => parts
            .iter()
            .map(|p| match p {
                Value::String(s) => s.clone(),
                other => other.get("text").map(util::py_str).unwrap_or_default(),
            })
            .collect::<String>(),
        Some(Value::String(s)) => s.clone(),
        _ => String::new(),
    };
    let mut text = content.trim().to_string();
    if text.is_empty() {
        if let Some(Value::String(r)) = message.get("reasoning_content") {
            text = r.trim().to_string();
        }
    }
    if text.is_empty() {
        if let Some(Value::String(t)) = choice.get("text") {
            text = t.trim().to_string();
        }
    }
    text
}

fn is_reasoner(model: &str) -> bool {
    ["reasoner", "r1", "o1", "o3"].iter().any(|m| model.contains(m))
}

pub struct Ai {
    store: Arc<Store>,
    client: Client,
    proxy_cache: Mutex<(String, Option<Client>)>,
    jobs: Mutex<HashMap<String, Value>>,
    /// Managed gateway (relay config / TIDAL_AI_* env): per-owner call history and slots.
    managed: Option<ManagedGateway>,
}

struct ManagedGateway {
    endpoint: String,
    key: String,
    model: String,
    calls: Mutex<HashMap<String, Vec<Instant>>>,
    slots: AtomicUsize,
}

impl Ai {
    pub fn new(store: Arc<Store>, managed_cfg: &Value) -> anyhow::Result<Arc<Self>> {
        let client = Client::builder().no_proxy().connect_timeout(Duration::from_secs(12)).timeout(Duration::from_secs(70)).build()?;
        let pick = |k: &str, env: &str| {
            let v = util::st(managed_cfg, k);
            if v.is_empty() { std::env::var(env).unwrap_or_default().trim().to_string() } else { v }
        };
        let mut endpoint = pick("endpoint", "TIDAL_AI_ENDPOINT").trim_end_matches('/').to_string();
        let model = pick("model", "TIDAL_AI_MODEL");
        let key = pick("api_key", "TIDAL_AI_KEY");
        if !endpoint.is_empty() && !endpoint.starts_with("https://") {
            anyhow::bail!("AI endpoint must use HTTPS");
        }
        if !endpoint.is_empty() && !endpoint.ends_with("/chat/completions") {
            endpoint.push_str("/chat/completions");
        }
        let managed = (!endpoint.is_empty() && !model.is_empty()).then(|| ManagedGateway {
            endpoint,
            key,
            model,
            calls: Mutex::new(HashMap::new()),
            slots: AtomicUsize::new(0),
        });
        Ok(Arc::new(Self {
            store,
            client,
            proxy_cache: Mutex::new((String::new(), None)),
            jobs: Mutex::new(HashMap::new()),
            managed,
        }))
    }

    fn http_client(&self) -> Client {
        let proxy_url = crate::streaming::resolve_proxy_url_for(&self.store, "ai");
        if proxy_url.is_empty() {
            return self.client.clone();
        }
        let mut cache = self.proxy_cache.lock();
        if cache.0 == proxy_url {
            if let Some(c) = &cache.1 {
                return c.clone();
            }
        }
        let mut b = Client::builder().no_proxy().connect_timeout(Duration::from_secs(12)).timeout(Duration::from_secs(70));
        if let Ok(p) = reqwest::Proxy::all(&proxy_url) {
            b = b.proxy(p);
        }
        let built = b.build().unwrap_or_else(|_| self.client.clone());
        *cache = (proxy_url, Some(built.clone()));
        built
    }

    fn stored_config(&self) -> Value {
        match self.store.get_kv_json("ai_config") {
            v @ Value::Object(_) => v,
            _ => json!({}),
        }
    }

    /// `_handle_ai_config`: read or (with `save`) update the admin AI configuration.
    pub fn handle_config(&self, body: &Value) -> Value {
        if let Some(cfg) = body.get("save").filter(|v| util::truthy(v)) {
            let old = self.stored_config();
            let pick = |k: &str, d: &str| {
                let v = util::s(cfg, k);
                let v = if v.is_empty() { util::s(&old, k) } else { v };
                if v.is_empty() { d.to_string() } else { v }
            };
            let merged = json!({
                "provider": pick("provider", "deepseek"),
                "endpoint": pick("endpoint", "https://api.deepseek.com/v1").trim(),
                "model": pick("model", "deepseek-chat").trim(),
                "apiKey": pick("apiKey", "").trim(),
            });
            self.store.set_kv("ai_config", &util::to_json(&merged));
            return json!({
                "configured": util::b(&merged, "endpoint") && util::b(&merged, "apiKey") && util::b(&merged, "model"),
                "provider": merged["provider"], "endpoint": merged["endpoint"], "model": merged["model"],
                "hasKey": util::b(&merged, "apiKey"),
            });
        }
        let cfg = self.stored_config();
        if !util::b(&cfg, "endpoint") && !util::b(&cfg, "model") {
            if let Some(m) = &self.managed {
                // Server-side managed AI (relay config) is usable even without an admin config.
                return json!({"configured": true, "provider": "managed", "endpoint": "", "model": m.model, "hasKey": !m.key.is_empty()});
            }
        }
        json!({
            "configured": util::b(&cfg, "endpoint") && util::b(&cfg, "apiKey") && util::b(&cfg, "model"),
            "provider": util::or(util::s(&cfg, "provider"), "deepseek"),
            "endpoint": util::s(&cfg, "endpoint"), "model": util::s(&cfg, "model"), "hasKey": util::b(&cfg, "apiKey"),
        })
    }

    fn effective_config(&self, body: &Value) -> (String, String, String) {
        let cfg = self.stored_config();
        let (stored_ep, stored_model, stored_key) = (util::st(&cfg, "endpoint"), util::st(&cfg, "model"), util::st(&cfg, "apiKey"));
        let (mut endpoint, mut model, mut key) = (stored_ep.clone(), stored_model, stored_key);
        if let Some(tc) = body.get("testConfig").filter(|v| util::truthy(v)) {
            let tc_ep = util::st(tc, "endpoint");
            let tc_model = util::st(tc, "model");
            let tc_key = util::st(tc, "apiKey");
            let ep_changed = !tc_ep.is_empty() && tc_ep.trim_end_matches('/') != stored_ep.trim_end_matches('/');
            if !tc_ep.is_empty() {
                endpoint = tc_ep;
            }
            if !tc_model.is_empty() {
                model = tc_model;
            }
            // Never forward the stored admin API key to a different user-supplied endpoint.
            if !tc_key.is_empty() {
                key = tc_key;
            } else if ep_changed {
                key.clear();
            }
        } else if endpoint.is_empty() || model.is_empty() {
            if let Some(m) = &self.managed {
                return (m.endpoint.clone(), m.model.clone(), m.key.clone());
            }
        }
        (endpoint, model, key)
    }

    /// `_execute_ai_completion`: one synchronous completion with the admin configuration.
    pub fn complete(&self, body: &Value) -> ApiResult<Value> {
        let (endpoint, model, key) = self.effective_config(body);
        if endpoint.is_empty() || model.is_empty() {
            return util::fail(503, "AI 大模型尚未配置，请联系管理员在管理后台 (/admin) 完成设置");
        }
        let parsed_ep = url::Url::parse(&endpoint).map_err(|_| ApiError::bad("AI 接口地址格式无效"))?;
        if !matches!(parsed_ep.scheme(), "http" | "https") || parsed_ep.host_str().is_none() {
            return util::fail(400, "AI 接口地址必须为有效的 HTTP(S) URL");
        }
        let messages = match body.get("messages") {
            Some(Value::Array(a)) if !a.is_empty() => a.clone(),
            None | Some(Value::Null) => vec![json!({"role": "user", "content": "你好"})],
            _ => return util::fail(400, "AI 请求内容无效"),
        };
        let clean: Vec<Value> = messages
            .iter()
            .filter(|m| m.is_object())
            .filter_map(|m| {
                let role = { let r = util::s(m, "role"); if r.is_empty() { "user".to_string() } else { r } };
                ["system", "user", "assistant"].contains(&role.as_str()).then(|| json!({"role": role, "content": util::s(m, "content")}))
            })
            .collect();
        if clean.is_empty() {
            return util::fail(400, "AI 请求内容无效");
        }
        let mut endpoint = endpoint.trim_end_matches('/').to_string();
        if !endpoint.ends_with("/chat/completions") {
            endpoint.push_str("/chat/completions");
        }
        let mut payload = Map::new();
        payload.insert("model".into(), json!(model));
        // Name translation asks for Chinese names itself; every other caller keeps names as written.
        let messages = if util::b(body, "keepLanguage") { clean } else { in_chinese(clean) };
        payload.insert("messages".into(), Value::Array(messages));
        if let Some(Value::Number(n)) = body.get("max_tokens") {
            if let Some(mt) = n.as_i64().filter(|v| *v > 0) {
                payload.insert("max_tokens".into(), json!(mt.min(4096)));
            }
        }
        let reasoner = is_reasoner(&model.to_lowercase());
        let temp = match body.get("temperature") {
            None => Some(0.7),
            Some(Value::Number(n)) => n.as_f64(),
            _ => None,
        };
        if let Some(t) = temp {
            if !reasoner {
                payload.insert("temperature".into(), util::jf(t.clamp(0.0, 1.5)));
            }
        }
        if endpoint.contains("volces.com") && !reasoner {
            payload.insert("thinking".into(), json!({"type": "disabled"}));
        }
        let mut rb = self.http_client().post(&endpoint).header("User-Agent", "ListeningRoomWeb/2.0").json(&Value::Object(payload));
        if !key.is_empty() {
            rb = rb.bearer_auth(&key);
        }
        let resp = rb.send().map_err(|e| ApiError::new(502, format!("连接 AI 接口失败：{e}")))?;
        let status = resp.status().as_u16();
        let text = resp.text().unwrap_or_default();
        if status >= 400 {
            let detail = match serde_json::from_str::<Value>(&text) {
                Ok(j) => match j.get("error") {
                    Some(e @ Value::Object(_)) => util::s(e, "message"),
                    Some(e) if util::truthy(e) => util::py_str(e),
                    _ => util::s(&j, "message"),
                },
                Err(_) => util::clip(&text, 160).trim().to_string(),
            };
            return util::fail(502, format!("AI 服务返回 HTTP {status}{}", if detail.is_empty() { String::new() } else { format!("：{detail}") }));
        }
        let data: Value = serde_json::from_str(&text).map_err(|_| ApiError::new(502, "AI 服务返回了非 JSON 响应"))?;
        let content = reply_text(&data);
        let finish = util::as_arr(data.get("choices")).first().map(|c| util::s(c, "finish_reason")).unwrap_or_default();
        Ok(json!({"content": content, "reply": content, "finish": finish}))
    }

    /// `_handle_ai_call`: start a background completion job, or poll one with `job`.
    pub fn call(self: &Arc<Self>, body: &Value) -> ApiResult<Value> {
        if let Some(job) = body.get("job") {
            return self.jobs.lock().get(&util::py_str(job)).cloned().ok_or_else(|| ApiError::not_found("AI 任务不存在"));
        }
        let (endpoint, model, _) = self.effective_config(body);
        if endpoint.is_empty() || model.is_empty() {
            return util::fail(400, "AI 大模型尚未配置，请联系管理员在管理后台 (/admin) 完成设置");
        }
        Ok(json!({"job": self.spawn_job(body.clone(), None)}))
    }

    /// Run a completion in the background; `on_done` sees the finished job record.
    pub fn spawn_job(self: &Arc<Self>, body: Value, on_done: Option<Box<dyn FnOnce(&mut Value) + Send>>) -> String {
        let id = util::token_hex(8);
        {
            let mut jobs = self.jobs.lock();
            if jobs.len() > 2000 {
                jobs.clear();
            }
            jobs.insert(id.clone(), json!({"pending": true}));
        }
        let me = self.clone();
        let jid = id.clone();
        std::thread::Builder::new()
            .name("web-ai-job".into())
            .spawn(move || {
                let mut rec = match me.complete(&body) {
                    Ok(out) => json!({"pending": false, "content": out["content"], "reply": out["reply"], "finish": out["finish"]}),
                    Err(e) => json!({"pending": false, "error": e.message}),
                };
                if let Some(f) = on_done {
                    f(&mut rec);
                }
                me.jobs.lock().insert(jid, rec);
            })
            .ok();
        id
    }

    pub fn job(&self, id: &str) -> Option<Value> {
        self.jobs.lock().get(id).cloned()
    }

    // ------------------------------------------------------------------ managed relay gateway

    pub fn managed_status(&self) -> Value {
        match &self.managed {
            Some(m) => json!({"configured": true, "managed": true, "model": m.model}),
            None => json!({"configured": false, "managed": true, "model": ""}),
        }
    }

    /// `AiGateway.chat`: strict validation, hourly per-owner limit, 4 concurrent calls.
    pub fn managed_chat(&self, owner: &str, payload: &Value) -> ApiResult<Value> {
        let Some(m) = &self.managed else {
            // Fall back to the admin-configured AI so relay users keep working after the merge.
            // Strip any untrusted testConfig override from non-admin relay payloads.
            let mut safe_payload = payload.clone();
            if let Some(obj) = safe_payload.as_object_mut() {
                obj.remove("testConfig");
            }
            let out = self.complete(&safe_payload)?;
            if util::s(&out, "content").is_empty() {
                return util::fail(502, "AI 返回内容为空");
            }
            return Ok(json!({"content": out["content"], "finish": out["finish"]}));
        };
        let messages = match payload.get("messages") {
            Some(Value::Array(a)) if !a.is_empty() && a.len() <= 32 => a,
            _ => return util::fail(400, "AI 请求内容无效"),
        };
        let mut clean = Vec::new();
        let mut total = 0;
        for item in messages {
            let role = item.get("role").and_then(Value::as_str).unwrap_or("");
            let Some(content) = item.get("content").and_then(Value::as_str) else { return util::fail(400, "AI 请求内容无效") };
            if !["system", "user", "assistant"].contains(&role) {
                return util::fail(400, "AI 请求内容无效");
            }
            total += content.chars().count();
            clean.push(json!({"role": role, "content": content}));
        }
        if total > 48_000 {
            return util::fail(413, "AI 请求内容过长");
        }
        let mut body = Map::new();
        body.insert("model".into(), json!(m.model));
        body.insert("messages".into(), Value::Array(in_chinese(clean)));
        let tokens = match payload.get("max_tokens") {
            None => 2048,
            Some(Value::Number(n)) => n.as_i64().filter(|v| *v > 0).map(|v| v.min(4096)).unwrap_or(2048),
            _ => 2048,
        };
        body.insert("max_tokens".into(), json!(tokens));
        let reasoner = is_reasoner(&m.model);
        if let Some(Value::Number(n)) = payload.get("temperature") {
            if !reasoner {
                body.insert("temperature".into(), util::jf(n.as_f64().unwrap_or(0.7).clamp(0.0, 1.5)));
            }
        }
        if m.endpoint.contains("volces.com") && !reasoner {
            body.insert("thinking".into(), json!({"type": "disabled"}));
        }
        {
            let now = Instant::now();
            let mut calls = m.calls.lock();
            let recent: Vec<Instant> = calls.get(owner).cloned().unwrap_or_default().into_iter().filter(|t| now.duration_since(*t).as_secs() < 3600).collect();
            if recent.len() >= 120 {
                calls.insert(owner.to_string(), recent);
                return util::fail(429, "AI 调用过于频繁，请稍后再试");
            }
            let mut recent = recent;
            recent.push(now);
            calls.insert(owner.to_string(), recent);
        }
        if m.slots.fetch_add(1, Ordering::SeqCst) >= 4 {
            m.slots.fetch_sub(1, Ordering::SeqCst);
            return util::fail(429, "AI 服务繁忙，请稍后再试");
        }
        let res = (|| {
            let mut rb = self.http_client().post(&m.endpoint).timeout(Duration::from_secs(45)).json(&Value::Object(body));
            if !m.key.is_empty() {
                rb = rb.bearer_auth(&m.key);
            }
            let resp = rb.send().map_err(|_| ApiError::new(502, "AI 服务暂时不可用"))?;
            let status = resp.status().as_u16();
            let text = resp.text().unwrap_or_default();
            if status >= 400 {
                let detail = serde_json::from_str::<Value>(&text).ok().and_then(|j| j.get("error").map(|e| util::s(e, "message"))).unwrap_or_default();
                return util::fail(502, format!("AI 服务返回错误 ({status}) {detail}").trim().to_string());
            }
            serde_json::from_str::<Value>(&text).map_err(|_| ApiError::new(502, "AI 服务暂时不可用"))
        })();
        m.slots.fetch_sub(1, Ordering::SeqCst);
        let data = res?;
        let text = reply_text(&data);
        if text.is_empty() {
            return util::fail(502, "AI 返回内容为空");
        }
        let finish = util::as_arr(data.get("choices")).first().map(|c| util::s(c, "finish_reason")).unwrap_or_default();
        Ok(json!({"content": text, "finish": finish}))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn chinese_rule_and_reply() {
        let m = in_chinese(vec![json!({"role": "user", "content": "hi"})]);
        assert_eq!(m[0]["role"], "system");
        let m = in_chinese(vec![json!({"role": "system", "content": "S"}), json!({"role": "user", "content": "hi"})]);
        assert!(m[0]["content"].as_str().unwrap().starts_with("S\n\n"));
        assert_eq!(reply_text(&json!({"choices": [{"message": {"content": [{"text": "a"}, "b"]}}]})), "ab");
        assert_eq!(reply_text(&json!({"choices": [{"message": {"reasoning_content": " r "}}]})), "r");
    }
}
