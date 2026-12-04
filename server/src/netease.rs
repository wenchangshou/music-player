//! In-process NetEase Cloud Music client, replacing the Node sidecar (`netease_upstream.cjs`,
//! a wrapper around `@neteasecloudmusicapienhanced/api` 4.41). Implements the three request
//! encodings the used endpoints need — `weapi` (web), `eapi` (desktop) and `xeapi` (Android,
//! X25519 + AES) — plus guest registration and QR login. Only the catalogue endpoints the
//! gateway exposes are implemented; responses are returned unfiltered (the gateway filters).

use crate::util;
use aes::cipher::{BlockDecrypt, BlockEncrypt, KeyInit};
use base64::engine::general_purpose::{STANDARD as B64, URL_SAFE_NO_PAD as B64URL};
use base64::Engine as _;
use hmac::{Hmac, Mac};
use num_bigint::BigUint;
use parking_lot::{Mutex, RwLock};
use rand::{Rng, RngCore};
use reqwest::blocking::Client;
use serde_json::{json, Map, Value};
use sha2::Sha256;
use std::time::Duration;

const IV: &[u8; 16] = b"0102030405060708";
const PRESET_KEY: &[u8; 16] = b"0CoJUm6Qyw8W8jud";
const EAPI_KEY: &[u8; 16] = b"e82ckenh8dichen8";
const BASE62: &[u8] = b"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
const RSA_MODULUS: &str = "E0B509F6259DF8642DBC35662901477DF22677EC152B5FF68ACE615BB7B725152B3AB17A876AEA8A5AA76D2E417629EC4EE341F56135FCCF695280104E0312ECBDA92557C93870114AF6C9D05C4F7F0C3685B7A46BEE255932575CCE10B424D813CFE4875D3E82047B97DDEF52741D546B8E289DC6935B3ECE0462DB0A22B8E7";
const XEAPI_STATIC_KEY_HEX: &str = "ab1d5a430f6bb04a3f01e81ddd72bd916d5ce591248ac128714806d7f8fb1b84";
const XEAPI_SIGN_KEY: &str = "mUHCwVNWJbunMqAHf5MImuirT6plvs6VSFW62MGHstFQxhBGdEoIhLItH3djc4+FB/OKty3+lL2rGeoFBpVe5g==";
const ID_XOR_KEY: &[u8] = b"3go8&$8*3*3h0k(2)2";

const DOMAIN: &str = "https://music.163.com";
const API_DOMAIN: &str = "https://interface.music.163.com";
const EAPI_DOMAIN: &str = "https://interfacepc.music.163.com";
const XEAPI_DOMAIN: &str = "https://interface3.music.163.com";

const UA_WEAPI: &str = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36 Edg/124.0.0.0";
const UA_IPHONE: &str = "NeteaseMusic 9.0.90/5038 (iPhone; iOS 16.2; zh_CN)";
const UA_ANDROID: &str = "NeteaseMusic/9.5.61.260802021928(9005061);Dalvik/2.1.0 (Linux; U; Android 12; HBN-AL00 Build/cd737a2.0)";

// The default "pc" client profile of the library.
const PC_OS: &str = "pc";
const PC_APPVER: &str = "3.1.17.204416";
const PC_OSVER: &str = "Microsoft-Windows-10-Professional-build-19045-64bit";
const PC_CHANNEL: &str = "netease";

type HmacSha256 = Hmac<Sha256>;

// ------------------------------------------------------------------------------- crypto

fn pkcs7(data: &[u8]) -> Vec<u8> {
    let pad = 16 - data.len() % 16;
    let mut v = data.to_vec();
    v.extend(std::iter::repeat_n(pad as u8, pad));
    v
}

fn unpkcs7(mut v: Vec<u8>) -> Option<Vec<u8>> {
    let pad = *v.last()? as usize;
    if pad == 0 || pad > 16 || pad > v.len() || !v[v.len() - pad..].iter().all(|&b| b as usize == pad) {
        return None;
    }
    v.truncate(v.len() - pad);
    Some(v)
}

macro_rules! with_aes {
    ($key:expr, $c:ident => $body:expr) => {
        match $key.len() {
            16 => { let $c = aes::Aes128::new_from_slice($key).ok()?; Some($body) }
            24 => { let $c = aes::Aes192::new_from_slice($key).ok()?; Some($body) }
            32 => { let $c = aes::Aes256::new_from_slice($key).ok()?; Some($body) }
            _ => None,
        }
    };
}

/// AES-ECB with PKCS#7 padding (key of 16, 24 or 32 bytes).
pub fn aes_ecb_encrypt(key: &[u8], data: &[u8]) -> Option<Vec<u8>> {
    let mut buf = pkcs7(data);
    with_aes!(key, c => {
        for chunk in buf.chunks_mut(16) {
            c.encrypt_block(chunk.into());
        }
        buf
    })
}

pub fn aes_ecb_decrypt(key: &[u8], data: &[u8]) -> Option<Vec<u8>> {
    if data.is_empty() || data.len() % 16 != 0 {
        return None;
    }
    let mut buf = data.to_vec();
    with_aes!(key, c => {
        for chunk in buf.chunks_mut(16) {
            c.decrypt_block(chunk.into());
        }
    })?;
    unpkcs7(buf)
}

/// AES-128-CBC + PKCS#7, base64 output (CryptoJS default formatting).
fn aes_cbc_b64(text: &[u8], key: &[u8]) -> String {
    let c = aes::Aes128::new_from_slice(key).expect("16-byte key");
    let mut buf = pkcs7(text);
    let mut prev = *IV;
    for chunk in buf.chunks_mut(16) {
        for (b, p) in chunk.iter_mut().zip(prev.iter()) {
            *b ^= p;
        }
        c.encrypt_block(chunk.into());
        prev.copy_from_slice(chunk);
    }
    B64.encode(buf)
}

fn rsa_no_padding_hex(msg: &[u8]) -> String {
    let n = BigUint::parse_bytes(RSA_MODULUS.as_bytes(), 16).expect("modulus");
    let m = BigUint::from_bytes_be(msg);
    format!("{:0>256}", m.modpow(&BigUint::from(65537u32), &n).to_str_radix(16))
}

pub fn weapi_encrypt(text: &str, secret: &[u8; 16]) -> (String, String) {
    let params = aes_cbc_b64(aes_cbc_b64(text.as_bytes(), PRESET_KEY).as_bytes(), secret);
    let mut rev = *secret;
    rev.reverse();
    (params, rsa_no_padding_hex(&rev))
}

pub fn eapi_encrypt(uri: &str, text: &str) -> String {
    let digest = util::md5_hex(format!("nobody{uri}use{text}md5forencrypt").as_bytes());
    let data = format!("{uri}-36cd479b6b5-{text}-36cd479b6b5-{digest}");
    hex::encode_upper(aes_ecb_encrypt(EAPI_KEY, data.as_bytes()).unwrap_or_default())
}

fn xeapi_static_key() -> Vec<u8> {
    hex::decode(XEAPI_STATIC_KEY_HEX).expect("static key")
}

fn xeapi_sign(timestamp: &str, nonce: &str) -> String {
    let mut m = <HmacSha256 as Mac>::new_from_slice(XEAPI_SIGN_KEY.as_bytes()).expect("hmac");
    m.update(format!("{timestamp}{nonce}").as_bytes());
    B64.encode(m.finalize().into_bytes())
}

fn hmac256(key: &[u8], data: &[u8]) -> Vec<u8> {
    let mut m = <HmacSha256 as Mac>::new_from_slice(key).expect("hmac");
    m.update(data);
    m.finalize().into_bytes().to_vec()
}

fn xeapi_mid_transform(ct: &[u8]) -> Vec<u8> {
    let mut random = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut random);
    let xored: Vec<u8> = ct.iter().enumerate().map(|(i, b)| b ^ random[i & 0x0f]).collect();
    let rot = if xored.is_empty() { 0 } else { (random[0] & 0x0f) as usize % xored.len() };
    [&random[..], &xored[rot..], &xored[..rot]].concat()
}

/// The `S` field: X25519 ECDH with the server key, HMAC-derived AES-128-GCM sealing the dynamic key.
fn xeapi_encrypt_s(dynamic_key: &[u8], peer_raw: &[u8], sk: &str, os: &str) -> Option<Vec<u8>> {
    use aes_gcm::aead::Aead;
    let peer: [u8; 32] = peer_raw.try_into().ok()?;
    let secret = x25519_dalek::EphemeralSecret::random_from_rng(rand::rngs::OsRng);
    let eph = x25519_dalek::PublicKey::from(&secret);
    let shared = secret.diffie_hellman(&x25519_dalek::PublicKey::from(peer));
    let prk = hmac256(&[0u8; 32], shared.as_bytes());
    let aes_key = hmac256(&prk, &[eph.as_bytes().as_slice(), &[1u8]].concat());
    let cipher = aes_gcm::Aes128Gcm::new_from_slice(&aes_key[..16]).ok()?;
    let mut iv = [0u8; 12];
    rand::thread_rng().fill_bytes(&mut iv);
    let plain = format!("{}|{os}|{sk}", B64.encode(dynamic_key));
    let sealed = cipher.encrypt((&iv).into(), plain.as_bytes()).ok()?; // ciphertext || tag
    Some([eph.as_bytes().as_slice(), &iv, &sealed].concat())
}

fn form(pairs: &[(String, String)]) -> String {
    let mut s = url::form_urlencoded::Serializer::new(String::new());
    for (k, v) in pairs {
        s.append_pair(k, v);
    }
    s.finish()
}

/// `String(v)` for a JSON value, as URLSearchParams would stringify it.
fn js_str(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Null => "null".into(),
        other => other.to_string(),
    }
}

fn pairs_of(data: &Map<String, Value>) -> Vec<(String, String)> {
    data.iter().filter(|(k, _)| k.as_str() != "e_r").map(|(k, v)| (k.clone(), js_str(v))).collect()
}

fn enc(s: &str) -> String {
    // encodeURIComponent
    percent_encoding::utf8_percent_encode(s, &COMPONENT).to_string()
}

const COMPONENT: percent_encoding::AsciiSet = percent_encoding::NON_ALPHANUMERIC
    .remove(b'-').remove(b'_').remove(b'.').remove(b'!').remove(b'~').remove(b'*').remove(b'\'').remove(b'(').remove(b')');

fn cookie_string(pairs: &[(&str, String)]) -> String {
    pairs.iter().map(|(k, v)| format!("{}={}", enc(k), enc(v))).collect::<Vec<_>>().join("; ")
}

fn random_hex(n: usize) -> String {
    let mut b = vec![0u8; n];
    rand::thread_rng().fill_bytes(&mut b);
    hex::encode(b)
}

fn gen_device_id() -> String {
    const HEX: &[u8] = b"0123456789ABCDEF";
    let mut r = rand::thread_rng();
    (0..52).map(|_| HEX[r.gen_range(0..16)] as char).collect()
}

fn encode_device_id(id: &str) -> String {
    use md5::{Digest, Md5};
    let xored: Vec<u8> = id.bytes().enumerate().map(|(i, b)| b ^ ID_XOR_KEY[i % ID_XOR_KEY.len()]).collect();
    // CryptoJS parses the XOR-ed JS string as UTF-8; code points < 0x80 stay single bytes.
    let utf8: Vec<u8> = String::from_utf8_lossy(&xored).chars().flat_map(|c| { let mut b = [0u8; 4]; c.encode_utf8(&mut b).as_bytes().to_vec() }).collect();
    B64.encode(Md5::digest(&utf8))
}

fn set_cookie_value(cookies: &[String], name: &str) -> Option<String> {
    cookies.iter().find_map(|c| {
        c.split(';').find_map(|part| {
            let (k, v) = part.trim().split_once('=')?;
            (k.trim() == name && !v.trim().is_empty()).then(|| v.trim().to_string())
        })
    })
}

// ------------------------------------------------------------------------------- client

#[derive(Clone)]
struct XKey {
    version: String,
    public_key: Vec<u8>,
    sk: String,
}

#[derive(Default)]
struct State {
    music_a: String,
    xkey: Option<XKey>,
    ss_id: String,
    ss_key: String,
    nmtid: String,
    nmtid_tries: u8,
    key_failed_at: f64,
    guest_failed_at: f64,
}

enum Crypto {
    Weapi,
    Eapi,
    Xeapi,
}

pub struct NeteaseClient {
    http: RwLock<Client>,
    device_id: String,
    nuid: String,
    nnid: String,
    wnmcid: String,
    st: Mutex<State>,
    init: Mutex<()>,
    qr_secret: [u8; 32],
    guest_file: Option<std::path::PathBuf>,
}

pub struct Answer {
    pub body: Value,
    pub cookies: Vec<String>,
}

impl NeteaseClient {
    /// `state_dir`: where the guest session (device id + `MUSIC_A`) is kept across restarts,
    /// because NetEase rate-limits guest registration per IP.
    pub fn new(state_dir: Option<&std::path::Path>) -> anyhow::Result<Self> {
        let guest_file = state_dir.map(|d| d.join("netease_guest.json"));
        let saved: Value = guest_file.as_ref().and_then(|f| std::fs::read(f).ok()).and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or(Value::Null);
        let saved_dev = util::s(&saved, "deviceId");
        let saved_a = util::s(&saved, "MUSIC_A");
        let (device_id, music_a) = if saved_dev.len() == 52 { (saved_dev, saved_a) } else { (gen_device_id(), String::new()) };
        let xkey = saved.get("xeapiKey").and_then(|k| {
            let public_key = B64.decode(util::s(k, "publicKey")).ok().filter(|p| p.len() == 32)?;
            let sk = util::s(k, "sk");
            (!sk.is_empty()).then(|| XKey { version: util::s(k, "version"), public_key, sk })
        });
        let nuid = random_hex(32);
        let now = util::now_ms();
        let mut r = rand::thread_rng();
        let wnmcid: String = (0..6).map(|_| (b'a' + r.gen_range(0..26)) as char).collect();
        let mut qr_secret = [0u8; 32];
        r.fill_bytes(&mut qr_secret);
        Ok(Self {
            http: RwLock::new(Self::build_http("")?),
            device_id,
            nnid: format!("{nuid},{now}"),
            nuid,
            wnmcid: format!("{wnmcid}.{now}.01.0"),
            st: Mutex::new(State { nmtid_tries: 3, music_a, xkey, ..Default::default() }),
            init: Mutex::new(()),
            qr_secret,
            guest_file,
        })
    }

    /// The processed request cookie (`processCookieObject`).
    fn base_cookie(&self, music_u: Option<&str>, crypto: &Crypto) -> Vec<(&'static str, String)> {
        let mut st = self.st.lock();
        let mut c: Vec<(&'static str, String)> = Vec::new();
        match music_u {
            Some(u) => c.push(("MUSIC_U", u.to_string())),
            None if !st.music_a.is_empty() => c.push(("MUSIC_A", st.music_a.clone())),
            None => {}
        }
        c.extend([
            ("__remember_me", "true".to_string()),
            ("ntes_kaola_ad", "1".into()),
            ("_ntes_nuid", self.nuid.clone()),
            ("_ntes_nnid", self.nnid.clone()),
            ("WNMCID", self.wnmcid.clone()),
            ("WEVNSM", "1.0.0".into()),
            ("osver", PC_OSVER.into()),
            ("deviceId", self.device_id.clone()),
            ("os", PC_OS.into()),
            ("channel", PC_CHANNEL.into()),
            ("appver", PC_APPVER.into()),
        ]);
        if !st.nmtid.is_empty() {
            c.push(("NMTID", st.nmtid.clone()));
        } else if st.nmtid_tries == 0 || !matches!(crypto, Crypto::Eapi) {
            c.push(("NMTID", format!("00O{}", random_hex(19))));
        } else {
            st.nmtid_tries -= 1;
        }
        c
    }

    fn build_http(proxy: &str) -> anyhow::Result<Client> {
        let mut b = Client::builder().no_proxy().connect_timeout(Duration::from_secs(10)).timeout(Duration::from_secs(25)).gzip(true);
        if !proxy.is_empty() {
            if let Ok(p) = reqwest::Proxy::all(proxy) {
                b = b.proxy(p);
            }
        }
        Ok(b.build()?)
    }

    pub fn set_proxy(&self, proxy: &str) {
        if let Ok(c) = Self::build_http(proxy) {
            *self.http.write() = c;
        }
    }

    fn post(&self, url: &str, headers: &[(&str, String)], body: String) -> Result<(u16, reqwest::header::HeaderMap, Vec<u8>), String> {
        let http = self.http.read().clone();
        let mut rb = http.post(url).body(body);
        let mut has_ct = false;
        for (k, v) in headers {
            has_ct |= k.eq_ignore_ascii_case("content-type");
            rb = rb.header(*k, v);
        }
        if !has_ct {
            rb = rb.header("Content-Type", "application/x-www-form-urlencoded");
        }
        let req = rb.build().map_err(|e| e.to_string())?;
        let resp = match http.execute(req.try_clone().ok_or("request not clonable")?) {
            Ok(r) => r,
            // A pooled keep-alive connection may have been closed by the server: retry once.
            Err(e) if e.is_connect() || e.is_request() => http.execute(req).map_err(|e| format!("{e:?}"))?,
            Err(e) => return Err(format!("{e:?}")),
        };
        let status = resp.status().as_u16();
        let headers = resp.headers().clone();
        let bytes = resp.bytes().map_err(|e| e.to_string())?.to_vec();
        Ok((status, headers, bytes))
    }

    /// `createRequest`: encode, send and decode one API call.
    fn request(&self, uri: &str, mut data: Map<String, Value>, crypto: Crypto, music_u: Option<&str>) -> Result<Answer, String> {
        let cookie = self.base_cookie(music_u, &crypto);
        let get = |k: &str| cookie.iter().find(|(n, _)| *n == k).map(|(_, v)| v.clone());
        data.insert("e_r".into(), json!(false));
        let buildver = (util::now_secs()).to_string();
        let (url, headers, body) = match crypto {
            Crypto::Weapi => {
                data.insert("csrf_token".into(), json!(""));
                let mut secret = [0u8; 16];
                let mut r = rand::thread_rng();
                for b in secret.iter_mut() {
                    *b = BASE62[r.gen_range(0..62)];
                }
                let (params, key) = weapi_encrypt(&Value::Object(data).to_string(), &secret);
                (
                    format!("{DOMAIN}/weapi/{}", &uri[5..]),
                    vec![("Referer", DOMAIN.to_string()), ("User-Agent", UA_WEAPI.into()), ("Cookie", cookie_string(&cookie))],
                    form(&[("params".into(), params), ("encSecKey".into(), key)]),
                )
            }
            Crypto::Eapi => {
                let mut header: Vec<(&str, String)> = vec![
                    ("osver", PC_OSVER.into()),
                    ("deviceId", self.device_id.clone()),
                    ("os", PC_OS.into()),
                    ("appver", PC_APPVER.into()),
                    ("versioncode", "140".into()),
                    ("mobilename", String::new()),
                    ("buildver", buildver.clone()),
                    ("resolution", "1920x1080".into()),
                    ("__csrf", String::new()),
                    ("channel", PC_CHANNEL.into()),
                    ("requestId", format!("{}_{:04}", util::now_ms(), rand::thread_rng().gen_range(0..1000))),
                ];
                if let Some(u) = get("MUSIC_U") {
                    header.push(("MUSIC_U", u));
                }
                if let Some(a) = get("MUSIC_A") {
                    header.push(("MUSIC_A", a));
                }
                if let Some(n) = get("NMTID") {
                    header.push(("NMTID", n));
                }
                let hobj: Map<String, Value> = header.iter().map(|(k, v)| (k.to_string(), json!(v))).collect();
                data.insert("header".into(), Value::Object(hobj));
                let params = eapi_encrypt(uri, &Value::Object(data).to_string());
                (
                    format!("{EAPI_DOMAIN}/eapi/{}", &uri[5..]),
                    vec![("Cookie", cookie_string(&header)), ("User-Agent", UA_IPHONE.into())],
                    form(&[("params".into(), params)]),
                )
            }
            Crypto::Xeapi => {
                let xkey = self.st.lock().xkey.clone().ok_or("xeapi public key is missing")?;
                let (ss_id, ss_key) = { let s = self.st.lock(); (s.ss_id.clone(), s.ss_key.clone()) };
                let mut xc: Vec<(&str, String)> = cookie.iter().filter(|(k, _)| !["os", "osver", "appver"].contains(k)).cloned().collect();
                xc.extend([("os", "android".to_string()), ("osver", "16".into()), ("appver", "9.1.65".into()), ("buildver", buildver.clone()), ("sDeviceId", self.device_id.clone())]);
                let mut headers: Vec<(&str, String)> = vec![
                    ("User-Agent", UA_ANDROID.into()),
                    ("X-Client-Enc-State", "ENCRYPTED".into()),
                    ("x-aeapi", "true".into()),
                    ("content-type", "application/x-www-form-urlencoded;charset=utf-8".into()),
                    ("x-deviceid", self.device_id.clone()),
                    ("x-os", "android".into()),
                    ("x-osver", "16".into()),
                    ("x-appver", "9.1.65".into()),
                    ("x-sdeviceid", self.device_id.clone()),
                    ("x-buildver", buildver),
                ];
                if let Some(u) = music_u {
                    headers.push(("x-music-u", u.to_string()));
                }
                headers.push(("Cookie", cookie_string(&xc)));
                // Plaintext envelope (buildXeapiPlaintext).
                let content = form(&pairs_of(&data));
                let mut env = Map::new();
                if !content.is_empty() {
                    env.insert("content".into(), json!(content));
                }
                env.insert("queryString".into(), json!("e_r=true"));
                let session = (!ss_key.is_empty() && matches!(ss_key.len(), 16 | 24 | 32)).then_some(ss_key);
                let dynamic: Vec<u8> = match &session {
                    Some(k) => k.as_bytes().to_vec(),
                    None => {
                        let mut k = vec![0u8; 16];
                        rand::thread_rng().fill_bytes(&mut k);
                        k
                    }
                };
                let sk = xeapi_static_key();
                let inner = aes_ecb_encrypt(&sk, Value::Object(env).to_string().as_bytes()).ok_or("aes")?;
                let c = aes_ecb_encrypt(&dynamic, &xeapi_mid_transform(&inner)).ok_or("aes")?;
                let s = xeapi_encrypt_s(&dynamic, &xkey.public_key, &xkey.sk, "android").ok_or("xeapi key exchange failed")?;
                let r = aes_ecb_encrypt(&sk, format!("{}|{}", xkey.version, if session.is_some() { ss_id } else { String::new() }).as_bytes()).ok_or("aes")?;
                (
                    format!("{XEAPI_DOMAIN}/xeapi/{}", &uri[5..]),
                    headers,
                    form(&[("C".into(), B64URL.encode(c)), ("S".into(), B64.encode(s)), ("R".into(), B64.encode(r))]),
                )
            }
        };
        let (status, rh, raw) = self.post(&url, &headers, body)?;
        let cookies: Vec<String> = rh.get_all("set-cookie").iter().filter_map(|v| v.to_str().ok().map(String::from)).collect();
        if matches!(crypto, Crypto::Eapi) {
            if let Some(n) = set_cookie_value(&cookies, "NMTID") {
                let mut st = self.st.lock();
                if st.nmtid.is_empty() {
                    st.nmtid = n;
                }
            }
        }
        let mut body: Value = if matches!(crypto, Crypto::Xeapi) {
            if let (Some(id), Some(key)) = (rh.get("x-encr-ssid").and_then(|v| v.to_str().ok()), rh.get("x-encr-sskey").and_then(|v| v.to_str().ok())) {
                let mut st = self.st.lock();
                st.ss_id = id.to_string();
                st.ss_key = key.to_string();
            }
            match aes_ecb_decrypt(EAPI_KEY, &raw) {
                Some(p) => {
                    let p = if p.starts_with(&[0x1f, 0x8b]) { util::gunzip_bytes(&p).map_err(|e| e.to_string())? } else { p };
                    serde_json::from_slice(&p).map_err(|e| e.to_string())?
                }
                None => serde_json::from_slice(&raw).map_err(|_| format!("HTTP {status}: undecodable xeapi response"))?,
            }
        } else {
            serde_json::from_slice(&raw).map_err(|_| format!("HTTP {status}: invalid JSON ({} bytes: {})", raw.len(), String::from_utf8_lossy(&raw[..raw.len().min(120)])))?
        };
        if let Some(c) = body.get("code").cloned() {
            if let Some(n) = c.as_str().and_then(|s| s.parse::<i64>().ok()) {
                body["code"] = json!(n);
            }
        }
        Ok(Answer { body, cookies })
    }

    // -------------------------------------------------------------- guest session

    fn fetch_xeapi_key(&self, current: &str) -> Result<XKey, String> {
        let mut r = rand::thread_rng();
        let nonce: String = (0..16).map(|_| char::from(b'0' + r.gen_range(0..10))).collect();
        let ts = util::now_ms().to_string();
        let fields = [
            ("appVersion", "9.5.61".to_string()),
            ("currentKeyVersion", current.to_string()),
            ("deviceId", self.device_id.clone()),
            ("nonce", nonce.clone()),
            ("os", "android".into()),
            ("requestType", "active".into()),
            ("signature", xeapi_sign(&ts, &nonce)),
            ("t1", String::new()),
            ("t2", String::new()),
            ("timestamp", ts),
            ("uid", String::new()),
        ];
        let body = form(&fields.iter().map(|(k, v)| (k.to_string(), v.clone())).collect::<Vec<_>>());
        let (_, _, raw) = self.post(&format!("{API_DOMAIN}/api/bsr/sk/get"), &[("User-Agent", UA_ANDROID.into()), ("Cookie", format!("deviceId={}", enc(&self.device_id)))], body)?;
        let res: Value = serde_json::from_slice(&raw).map_err(|e| e.to_string())?;
        let d = res.get("data").cloned().unwrap_or(Value::Null);
        let encrypted = util::s(&d, "encryptedData");
        if res.get("code") != Some(&json!(200)) || encrypted.is_empty() {
            return Err("xeapi public key request failed".into());
        }
        if util::s(&d, "signature") != xeapi_sign(&js_str(d.get("timestamp").unwrap_or(&Value::Null)), &nonce) {
            return Err("xeapi public key response signature mismatch".into());
        }
        let plain = aes_ecb_decrypt(&xeapi_static_key(), &B64.decode(encrypted).map_err(|e| e.to_string())?).ok_or("xeapi key decrypt failed")?;
        let k: Value = serde_json::from_slice(&plain).map_err(|e| e.to_string())?;
        let sk = util::s(&k, "sk");
        let public_key = B64.decode(util::s(&k, "publicKey")).map_err(|e| e.to_string())?;
        if sk.is_empty() || public_key.len() != 32 {
            return Err("xeapi public key response missing sk".into());
        }
        Ok(XKey { version: js_str(k.get("version").unwrap_or(&Value::Null)), public_key, sk })
    }

    fn save_state(&self) {
        let Some(f) = &self.guest_file else { return };
        let st = self.st.lock();
        let key = st.xkey.as_ref().map(|k| json!({"version": k.version, "publicKey": B64.encode(&k.public_key), "sk": k.sk})).unwrap_or(Value::Null);
        let body = json!({"deviceId": self.device_id, "MUSIC_A": st.music_a, "xeapiKey": key}).to_string();
        drop(st);
        let _ = util::atomic_write(f, body.as_bytes());
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(f, std::fs::Permissions::from_mode(0o600));
        }
    }

    /// Fetch the xeapi server key (retried after 60 s on failure) and, separately, register a
    /// guest `MUSIC_A` session (retried after 5 min: NetEase rate-limits registration per IP).
    /// Requests proceed without a guest token while it is missing, as the Node library did.
    /// Returns whether xeapi (playback URLs) is usable.
    pub fn ensure_guest(&self) -> bool {
        {
            let st = self.st.lock();
            if st.xkey.is_some() && (!st.music_a.is_empty() || util::now_f64() - st.guest_failed_at < 300.0) {
                return true;
            }
        }
        let _g = self.init.lock();
        let now = util::now_f64();
        let (need_key, need_guest) = {
            let st = self.st.lock();
            (st.xkey.is_none() && now - st.key_failed_at >= 60.0, st.music_a.is_empty() && now - st.guest_failed_at >= 300.0)
        };
        if need_key {
            match self.fetch_xeapi_key("") {
                Ok(k) => {
                    self.st.lock().xkey = Some(k);
                    self.save_state();
                }
                Err(e) => {
                    tracing::warn!("NetEase xeapi key fetch failed: {e}");
                    self.st.lock().key_failed_at = now;
                }
            }
        }
        if need_guest && self.st.lock().xkey.is_some() {
            let res = (|| -> Result<String, String> {
                let encoded = B64.encode(format!("{} {}", self.device_id, encode_device_id(&self.device_id)));
                let mut data = Map::new();
                data.insert("username".into(), json!(encoded));
                let ans = self.request("/api/register/anonimous", data, Crypto::Xeapi, None)?;
                set_cookie_value(&ans.cookies, "MUSIC_A").ok_or_else(|| format!("no guest session issued ({})", ans.body))
            })();
            match res {
                Ok(token) => {
                    self.st.lock().music_a = token;
                    self.save_state();
                }
                Err(e) => {
                    tracing::warn!("NetEase guest registration failed (will retry in 5 min): {e}");
                    self.st.lock().guest_failed_at = now;
                }
            }
        }
        self.st.lock().xkey.is_some()
    }

    // -------------------------------------------------------------- QR login

    fn qr_sign(&self, payload: &str) -> String {
        B64URL.encode(hmac256(&self.qr_secret, payload.as_bytes()))
    }

    fn qr_key(&self, proof: &str) -> Option<String> {
        let parts: Vec<&str> = proof.split('.').collect();
        let [key, expires, mac] = parts.as_slice() else { return None };
        let key_ok = (8..=128).contains(&key.len()) && key.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-');
        let exp: i64 = expires.parse().ok().filter(|_| expires.len() == 13 && expires.bytes().all(|b| b.is_ascii_digit()))?;
        if !key_ok || util::now_ms() > exp || mac.len() != 43 {
            return None;
        }
        util::ct_eq(mac, &self.qr_sign(&format!("{key}.{expires}"))).then(|| key.to_string())
    }

    fn qr_png_data_url(text: &str) -> Option<String> {
        let code = qrcode::QrCode::with_error_correction_level(text.as_bytes(), qrcode::EcLevel::M).ok()?;
        let w = code.width();
        let (scale, margin) = (6usize, 4usize);
        let size = (w + 2 * margin) * scale;
        let colors = code.to_colors();
        let img = image::GrayImage::from_fn(size as u32, size as u32, |x, y| {
            let (mx, my) = ((x as usize / scale).wrapping_sub(margin), (y as usize / scale).wrapping_sub(margin));
            let dark = mx < w && my < w && colors[my * w + mx] == qrcode::Color::Dark;
            image::Luma([if dark { 0 } else { 255 }])
        });
        let mut png = std::io::Cursor::new(Vec::new());
        img.write_to(&mut png, image::ImageFormat::Png).ok()?;
        Some(format!("data:image/png;base64,{}", B64.encode(png.into_inner())))
    }

    pub fn qr_start(&self) -> Value {
        let mut d = Map::new();
        d.insert("type".into(), json!(3));
        let key = self.request("/api/login/qrcode/unikey", d, Crypto::Eapi, None).ok().map(|a| util::s(&a.body, "unikey")).unwrap_or_default();
        if !(8..=128).contains(&key.len()) || !key.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-') {
            return json!({"code": 502});
        }
        let Some(qr) = Self::qr_png_data_url(&format!("https://music.163.com/login?codekey={key}")) else { return json!({"code": 502}) };
        let payload = format!("{key}.{}", util::now_ms() + 180_000);
        json!({"code": 200, "proof": format!("{payload}.{}", self.qr_sign(&payload)), "qr": qr})
    }

    pub fn qr_poll(&self, proof: &str) -> Value {
        let Some(key) = self.qr_key(proof) else { return json!({"code": 800}) };
        let mut d = Map::new();
        d.insert("key".into(), json!(key));
        d.insert("type".into(), json!(3));
        let Ok(ans) = self.request("/api/login/qrcode/client/login", d, Crypto::Eapi, None) else { return json!({"code": 502}) };
        let code = ans.body.get("code").and_then(Value::as_i64).unwrap_or(0);
        if code != 803 {
            return json!({"code": if [800, 801, 802].contains(&code) { code } else { 502 }});
        }
        let session = set_cookie_value(&ans.cookies, "MUSIC_U").unwrap_or_default();
        let ok = (16..=4096).contains(&session.len()) && session.bytes().all(|b| b.is_ascii_alphanumeric() || b"._~%+-".contains(&b));
        if ok { json!({"code": 803, "session": session}) } else { json!({"code": 502}) }
    }

    // -------------------------------------------------------------- endpoints

    /// Run one gateway endpoint (already validated). `None` when NetEase is unreachable.
    pub fn call(&self, ep: &str, params: &[(String, String)], session: Option<&str>, proof: Option<&str>) -> Option<Value> {
        if ep == "login/qr/start" {
            return Some(self.qr_start());
        }
        if ep == "login/qr/poll" {
            return Some(self.qr_poll(proof.unwrap_or("")));
        }
        self.ensure_guest();
        let q = |k: &str| params.iter().find(|(n, _)| n == k).map(|(_, v)| v.clone());
        let qv = |k: &str, default: Value| q(k).map(Value::String).unwrap_or(default);
        let id = q("id").unwrap_or_default();
        let mut d = Map::new();
        macro_rules! put { ($($k:expr => $v:expr),* $(,)?) => { $( d.insert($k.to_string(), $v); )* }; }
        let (uri, crypto) = match ep {
            "cloudsearch" => {
                put!("s" => qv("keywords", Value::Null), "type" => qv("type", json!(1)), "limit" => qv("limit", json!(30)), "offset" => qv("offset", json!(0)), "total" => json!(true));
                ("/api/cloudsearch/pc".to_string(), Crypto::Eapi)
            }
            "album" => (format!("/api/v1/album/{id}"), Crypto::Weapi),
            "artists" => (format!("/api/v1/artist/{id}"), Crypto::Weapi),
            "artist/album" => {
                put!("limit" => qv("limit", json!(30)), "offset" => qv("offset", json!(0)), "total" => json!(true));
                (format!("/api/artist/albums/{id}"), Crypto::Weapi)
            }
            "artist/desc" => {
                put!("id" => json!(id));
                ("/api/artist/introduction".into(), Crypto::Weapi)
            }
            "lyric" => {
                put!("id" => json!(id), "tv" => json!(-1), "lv" => json!(-1), "rv" => json!(-1), "kv" => json!(-1), "_nmclfl" => json!(1));
                ("/api/song/lyric".into(), Crypto::Eapi)
            }
            "comment/music" => {
                put!("rid" => json!(id), "limit" => qv("limit", json!(20)), "offset" => qv("offset", json!(0)), "beforeTime" => qv("before", json!(0)));
                (format!("/api/v1/resource/comments/R_SO_4_{id}"), Crypto::Weapi)
            }
            "comment/floor" => {
                put!("parentCommentId" => qv("parentCommentId", Value::Null), "threadId" => json!(format!("R_SO_4_{id}")), "time" => qv("time", json!(-1)), "limit" => qv("limit", json!(20)));
                ("/api/resource/comment/floor/get".into(), Crypto::Weapi)
            }
            "song/red/count" => {
                put!("songId" => json!(id));
                ("/api/song/red/count".into(), Crypto::Eapi)
            }
            "recommend/songs" => ("/api/v3/discovery/recommend/songs".into(), Crypto::Weapi),
            "recommend/resource" => ("/api/v1/discovery/recommend/resource".into(), Crypto::Weapi),
            "personalized" => {
                put!("limit" => qv("limit", json!(30)), "total" => json!(true), "n" => json!(1000));
                ("/api/personalized/playlist".into(), Crypto::Weapi)
            }
            "top/playlist" => {
                put!("cat" => qv("cat", json!("全部")), "order" => json!("hot"), "limit" => qv("limit", json!(50)), "offset" => qv("offset", json!(0)), "total" => json!(true));
                ("/api/playlist/list".into(), Crypto::Weapi)
            }
            "user/account" => ("/api/nuser/account/get".into(), Crypto::Weapi),
            "user/playlist" => {
                put!("uid" => qv("uid", Value::Null), "limit" => qv("limit", json!(30)), "offset" => qv("offset", json!(0)), "includeVideo" => json!(true));
                ("/api/user/playlist".into(), Crypto::Weapi)
            }
            "song/url/v1" => {
                let level = q("level").unwrap_or_default();
                let mut music_u = session.map(String::from);
                put!("ids" => json!(format!("[{id}]")), "level" => json!(level), "encodeType" => json!(if level == "vivid" { "mp3" } else { "flac" }));
                if level == "sky" {
                    put!("immerseType" => json!("c51"));
                }
                let ans = self.request("/api/song/enhance/player/url/v1", d, Crypto::Xeapi, music_u.take().as_deref());
                return Some(ans.map(|a| a.body).unwrap_or_else(|_| json!({"code": 502})));
            }
            "playlist/track/all" => {
                put!("id" => json!(id), "n" => json!(100000), "s" => json!(8));
                let detail = self.request("/api/v6/playlist/detail", d, Crypto::Eapi, session).ok()?.body;
                if detail.get("code") != Some(&json!(200)) {
                    return Some(json!({"code": detail.get("code").cloned().unwrap_or(json!(502))}));
                }
                let limit = q("limit").and_then(|v| v.parse::<usize>().ok()).filter(|&n| n > 0).unwrap_or(1000);
                let offset = q("offset").and_then(|v| v.parse::<usize>().ok()).unwrap_or(0);
                let ids: Vec<String> = util::as_arr(detail.pointer("/playlist/trackIds")).iter().skip(offset).take(limit).map(|t| format!("{{\"id\":{}}}", t.get("id").cloned().unwrap_or(Value::Null))).collect();
                let mut d2 = Map::new();
                d2.insert("c".into(), json!(format!("[{}]", ids.join(","))));
                return self.request("/api/v3/song/detail", d2, Crypto::Eapi, session).ok().map(|a| a.body);
            }
            _ => return Some(json!({"code": 404})),
        };
        let signed_in = ["recommend/songs", "recommend/resource", "user/account", "user/playlist"].contains(&ep);
        let ans = self.request(&uri, d, crypto, if signed_in { session } else { None }).map_err(|e| tracing::warn!("NetEase {ep} failed: {e}")).ok()?;
        let mut body = ans.body;
        if ep == "top/playlist" {
            body = serde_json::from_str(&body.to_string().replace("avatarImgId_str", "avatarImgIdStr")).unwrap_or(body);
        }
        Some(body)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ecb_roundtrip_and_padding() {
        let ct = aes_ecb_encrypt(EAPI_KEY, b"hello").unwrap();
        assert_eq!(ct.len(), 16);
        assert_eq!(aes_ecb_decrypt(EAPI_KEY, &ct).unwrap(), b"hello");
        let k = xeapi_static_key();
        assert_eq!(aes_ecb_decrypt(&k, &aes_ecb_encrypt(&k, &[7u8; 32]).unwrap()).unwrap(), vec![7u8; 32]);
    }

    #[test]
    fn mid_transform_is_reversible() {
        let ct: Vec<u8> = (0..48u8).collect();
        let out = xeapi_mid_transform(&ct);
        let (rnd, rest) = out.split_at(16);
        let rot = (rnd[0] & 0x0f) as usize % ct.len();
        let mut xored = vec![0u8; ct.len()];
        xored[rot..].copy_from_slice(&rest[..ct.len() - rot]);
        xored[..rot].copy_from_slice(&rest[ct.len() - rot..]);
        let back: Vec<u8> = xored.iter().enumerate().map(|(i, b)| b ^ rnd[i & 15]).collect();
        assert_eq!(back, ct);
    }

    #[test]
    fn rsa_and_qr() {
        assert_eq!(rsa_no_padding_hex(b"a").len(), 256);
        let url = NeteaseClient::qr_png_data_url("https://music.163.com/login?codekey=abcdef0123").unwrap();
        assert!(url.starts_with("data:image/png;base64,"));
        let c = NeteaseClient::new(None).unwrap();
        let payload = format!("abcdefgh.{}", util::now_ms() + 10_000);
        let proof = format!("{payload}.{}", c.qr_sign(&payload));
        assert_eq!(c.qr_key(&proof).as_deref(), Some("abcdefgh"));
        assert!(c.qr_key(&proof.replace("abcdefgh", "abcdefgx")).is_none());
    }
}

#[cfg(test)]
mod live {
    /// Live registration loop against NetEase: `cargo test --release live_guest -- --ignored --nocapture`.
    #[test]
    #[ignore]
    fn live_guest() {
        use super::*;
        // Key only (no guest registration): playback URLs must still resolve.
        let c = NeteaseClient::new(None).unwrap();
        c.st.lock().xkey = Some(c.fetch_xeapi_key("").unwrap());
        c.st.lock().guest_failed_at = util::now_f64();
        let v = c.call("song/url/v1", &[("id".into(), "2668397359".into()), ("level".into(), "lossless".into())], None, None).unwrap();
        println!("song/url without MUSIC_A: {}", v.to_string().chars().take(140).collect::<String>());
        let v = c.call("album", &[("id".into(), "18915".into())], None, None).unwrap();
        println!("album without MUSIC_A: code {}", v["code"]);
    }
}
