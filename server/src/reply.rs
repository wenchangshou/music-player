//! Transport-neutral HTTP replies produced by the (blocking) engine and converted to axum
//! responses by the server. Streaming bodies are fed from worker threads through a bounded
//! channel; a send error means the client went away (the Python `BrokenPipeError` path).

use bytes::Bytes;
use serde_json::Value;
use tokio::sync::mpsc;

pub enum Body {
    Empty,
    Bytes(Vec<u8>),
    Stream(mpsc::Receiver<Result<Bytes, std::io::Error>>),
}

pub struct Reply {
    pub status: u16,
    pub headers: Vec<(String, String)>,
    pub body: Body,
}

/// Writer half of a streaming body.
pub struct BodyTx(mpsc::Sender<Result<Bytes, std::io::Error>>);

impl BodyTx {
    /// Send one chunk; `false` means the client disconnected.
    pub fn send(&self, data: &[u8]) -> bool {
        if data.is_empty() {
            return true;
        }
        self.0.blocking_send(Ok(Bytes::copy_from_slice(data))).is_ok()
    }

    pub fn closed(&self) -> bool {
        self.0.is_closed()
    }
}

impl Reply {
    pub fn new(status: u16) -> Self {
        Self { status, headers: vec![], body: Body::Empty }
    }

    pub fn header(mut self, k: &str, v: impl Into<String>) -> Self {
        self.headers.push((k.to_string(), v.into()));
        self
    }

    pub fn bytes(status: u16, content_type: &str, data: Vec<u8>, cache: &str) -> Self {
        Self::new(status)
            .header("Content-Type", content_type)
            .header("Cache-Control", cache)
            .header("Content-Length", data.len().to_string())
            .with_body(Body::Bytes(data))
    }

    /// `_send_json`: compact JSON, gzip when large and accepted, `no-store`.
    pub fn json(status: u16, data: &Value, accept_gzip: bool) -> Self {
        let raw = serde_json::to_vec(data).unwrap_or_else(|_| b"{}".to_vec());
        let mut r = Self::new(status)
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Cache-Control", "no-store")
            .header("Vary", "Accept-Encoding");
        let body = if raw.len() > 1024 && accept_gzip {
            r = r.header("Content-Encoding", "gzip");
            crate::util::gzip_bytes(&raw)
        } else {
            raw
        };
        r.header("Content-Length", body.len().to_string()).with_body(Body::Bytes(body))
    }

    pub fn error(status: u16, msg: &str) -> Self {
        Self::json(status, &serde_json::json!({ "error": msg }), false)
    }

    pub fn with_body(mut self, body: Body) -> Self {
        self.body = body;
        self
    }

    /// A streaming reply plus the writer to feed it from a worker thread.
    pub fn stream(status: u16) -> (Self, BodyTx) {
        let (tx, rx) = mpsc::channel(16);
        (Self::new(status).with_body(Body::Stream(rx)), BodyTx(tx))
    }

    pub fn has_header(&self, k: &str) -> bool {
        self.headers.iter().any(|(h, _)| h.eq_ignore_ascii_case(k))
    }

    /// Drop the body for HEAD requests while keeping headers.
    pub fn head_only(mut self) -> Self {
        self.body = Body::Empty;
        self
    }
}
