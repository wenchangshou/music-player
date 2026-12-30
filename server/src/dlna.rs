//! Pure-Rust LAN DLNA / UPnP MediaRenderer discovery (SSDP) and lossless AVTransport casting.
use std::collections::HashSet;
use std::net::{Ipv4Addr, SocketAddrV4, UdpSocket};
use std::time::{Duration, Instant};

use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DlnaDevice {
    pub id: String,
    pub name: String,
    pub manufacturer: String,
    pub model: String,
    pub location: String,
    pub av_transport_url: String,
    pub rendering_control_url: String,
    #[serde(default)]
    pub connection_manager_url: String,
    #[serde(default)]
    pub supports_dsd: bool,
}

fn xml_escape(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&apos;")
}

fn extract_xml_tag(xml: &str, tag: &str) -> String {
    let pat = format!(r"(?is)<(?:[a-z0-9_]+:)?{tag}[^>]*>(.*?)</(?:[a-z0-9_]+:)?{tag}>");
    Regex::new(&pat)
        .ok()
        .and_then(|re| re.captures(xml))
        .and_then(|c| c.get(1))
        .map(|m| m.as_str().trim().to_string())
        .unwrap_or_default()
}

fn extract_service_control_url(xml: &str, service_needle: &str, base: &url::Url) -> String {
    let Ok(re) = Regex::new(r"(?is)<service>(.*?)</service>") else {
        return String::new();
    };
    for cap in re.captures_iter(xml) {
        let block = cap.get(1).map(|m| m.as_str()).unwrap_or("");
        let stype = extract_xml_tag(block, "serviceType");
        if stype.to_lowercase().contains(&service_needle.to_lowercase()) {
            let ctrl = extract_xml_tag(block, "controlURL");
            if !ctrl.is_empty() {
                if let Ok(joined) = base.join(&ctrl) {
                    return joined.to_string();
                }
                return ctrl;
            }
        }
    }
    String::new()
}

/// Detect the local machine's primary LAN IPv4 address for LAN renderer reachability.
pub fn detect_lan_ipv4() -> Option<String> {
    let sock = UdpSocket::bind("0.0.0.0:0").ok()?;
    sock.connect("8.8.8.8:80").ok()?;
    match sock.local_addr().ok()?.ip() {
        std::net::IpAddr::V4(ip) if !ip.is_loopback() => Some(ip.to_string()),
        _ => None,
    }
}

/// Discover UPnP/DLNA MediaRenderers on the local network via SSDP M-SEARCH.
pub fn discover(timeout_ms: u64) -> Vec<DlnaDevice> {
    let mut locations: HashSet<String> = HashSet::new();
    if let Ok(sock) = UdpSocket::bind(SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, 0)) {
        let _ = sock.set_read_timeout(Some(Duration::from_millis(250)));
        let _ = sock.set_multicast_ttl_v4(4);
        let target = SocketAddrV4::new(Ipv4Addr::new(239, 255, 255, 250), 1900);
        let queries = [
            "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n",
            "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:service:AVTransport:1\r\n\r\n",
        ];
        for q in queries {
            let _ = sock.send_to(q.as_bytes(), target);
        }
        let deadline = Instant::now() + Duration::from_millis(timeout_ms.clamp(600, 4000));
        let mut buf = [0u8; 4096];
        while Instant::now() < deadline {
            match sock.recv_from(&mut buf) {
                Ok((n, _)) if n > 0 => {
                    let resp = String::from_utf8_lossy(&buf[..n]);
                    for line in resp.lines() {
                        if let Some((k, v)) = line.split_once(':') {
                            if k.trim().eq_ignore_ascii_case("location") {
                                let loc = v.trim().to_string();
                                if loc.starts_with("http://") || loc.starts_with("https://") {
                                    locations.insert(loc);
                                }
                            }
                        }
                    }
                }
                _ => {}
            }
        }
    }

    let client = match reqwest::blocking::Client::builder()
        .timeout(Duration::from_millis(2200))
        .no_proxy()
        .build()
    {
        Ok(c) => c,
        Err(_) => return vec![],
    };

    let mut devices: Vec<DlnaDevice> = Vec::new();
    let mut seen_av: HashSet<String> = HashSet::new();
    for loc in locations {
        let Ok(base) = url::Url::parse(&loc) else { continue };
        let Ok(resp) = client.get(&loc).send() else { continue };
        if !resp.status().is_success() {
            continue;
        }
        let Ok(xml) = resp.text() else { continue };
        let av_url = extract_service_control_url(&xml, "AVTransport", &base);
        if av_url.is_empty() || !seen_av.insert(av_url.clone()) {
            continue;
        }
        let rc_url = extract_service_control_url(&xml, "RenderingControl", &base);
        let cm_url = extract_service_control_url(&xml, "ConnectionManager", &base);
        let supports_dsd = if !cm_url.is_empty() {
            sink_supports_dsd(&cm_url)
        } else {
            false
        };
        let name = {
            let n = extract_xml_tag(&xml, "friendlyName");
            if n.is_empty() {
                base.host_str().unwrap_or("DLNA 渲染器").to_string()
            } else {
                n
            }
        };
        let manufacturer = extract_xml_tag(&xml, "manufacturer");
        let model = extract_xml_tag(&xml, "modelName");
        let id = crate::util::sha1_hex(&av_url);
        devices.push(DlnaDevice {
            id,
            name,
            manufacturer,
            model,
            location: loc,
            av_transport_url: av_url,
            rendering_control_url: rc_url,
            connection_manager_url: cm_url,
            supports_dsd,
        });
    }
    devices.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
    devices
}

fn soap_post(control_url: &str, service_urn: &str, action: &str, body_inner: &str) -> Result<String, String> {
    let envelope = format!(
        r#"<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:{action} xmlns:u="{service_urn}">
      {body_inner}
    </u:{action}>
  </s:Body>
</s:Envelope>"#
    );
    let client = reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(6))
        .no_proxy()
        .build()
        .map_err(|e| e.to_string())?;
    let resp = client
        .post(control_url)
        .header("Content-Type", "text/xml; charset=\"utf-8\"")
        .header("SOAPACTION", format!("\"{service_urn}#{action}\""))
        .body(envelope)
        .send()
        .map_err(|e| format!("DLNA 通信失败: {e}"))?;
    let code = resp.status().as_u16();
    let txt = resp.text().unwrap_or_default();
    if !(200..300).contains(&code) {
        return Err(format!("DLNA 设备返回 HTTP {code}"));
    }
    Ok(txt)
}

fn fmt_hms(sec: u64) -> String {
    let h = sec / 3600;
    let m = (sec % 3600) / 60;
    let s = sec % 60;
    format!("{h:02}:{m:02}:{s:02}")
}

fn parse_hms(s: &str) -> u64 {
    let parts: Vec<u64> = s.split(':').filter_map(|p| p.trim().split('.').next()?.parse::<u64>().ok()).collect();
    match parts.as_slice() {
        [h, m, sec] => h * 3600 + m * 60 + sec,
        [m, sec] => m * 60 + sec,
        [sec] => *sec,
        _ => 0,
    }
}

pub fn query_sink_protocols(cm_url: &str) -> Result<String, String> {
    let resp = soap_post(cm_url, "urn:schemas-upnp-org:service:ConnectionManager:1", "GetProtocolInfo", "")?;
    Ok(extract_xml_tag(&resp, "Sink"))
}

pub fn sink_supports_dsd(cm_url: &str) -> bool {
    let Ok(sink) = query_sink_protocols(cm_url) else {
        return false;
    };
    let low = sink.to_lowercase();
    low.contains("audio/x-dsf") || low.contains("audio/dsd") || low.contains("audio/x-dsd") || low.contains("audio/dsf")
}

fn build_didl(media_url: &str, title: &str, artist: &str, album: &str, art_url: &str, mime: &str, duration_sec: u64, seekable: bool) -> String {
    let dur_attr = if duration_sec > 0 {
        format!(r#" duration="{}""#, fmt_hms(duration_sec))
    } else {
        String::new()
    };
    let art_tag = if !art_url.is_empty() {
        format!("<upnp:albumArtURI>{}</upnp:albumArtURI>", xml_escape(art_url))
    } else {
        String::new()
    };
    let dlna_op = if seekable { "01" } else { "00" };
    format!(
        r#"<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="1" parentID="0" restricted="1"><dc:title>{}</dc:title><upnp:artist>{}</upnp:artist><upnp:album>{}</upnp:album>{}<upnp:class>object.item.audioItem.musicTrack</upnp:class><res protocolInfo="http-get:*:{}:DLNA.ORG_OP={};DLNA.ORG_CI=0"{}>{}</res></item></DIDL-Lite>"#,
        xml_escape(title),
        xml_escape(artist),
        xml_escape(album),
        art_tag,
        xml_escape(mime),
        dlna_op,
        dur_attr,
        xml_escape(media_url),
    )
}

pub fn cast_track(
    av_url: &str,
    media_url: &str,
    title: &str,
    artist: &str,
    album: &str,
    art_url: &str,
    mime: &str,
    duration_sec: u64,
    seekable: bool,
) -> Result<(), String> {
    let didl = build_didl(media_url, title, artist, album, art_url, mime, duration_sec, seekable);
    let body = format!(
        "<InstanceID>0</InstanceID><CurrentURI>{}</CurrentURI><CurrentURIMetaData>{}</CurrentURIMetaData>",
        xml_escape(media_url),
        xml_escape(&didl),
    );
    let _ = soap_post(av_url, "urn:schemas-upnp-org:service:AVTransport:1", "Stop", "<InstanceID>0</InstanceID>");
    soap_post(av_url, "urn:schemas-upnp-org:service:AVTransport:1", "SetAVTransportURI", &body)?;
    soap_post(
        av_url,
        "urn:schemas-upnp-org:service:AVTransport:1",
        "Play",
        "<InstanceID>0</InstanceID><Speed>1</Speed>",
    )?;
    Ok(())
}

/// Queue the next track on a UPnP/DLNA renderer for gapless playback via SetNextAVTransportURI.
pub fn set_next_track(
    av_url: &str,
    media_url: &str,
    title: &str,
    artist: &str,
    album: &str,
    art_url: &str,
    mime: &str,
    duration_sec: u64,
    seekable: bool,
) -> Result<(), String> {
    let didl = build_didl(media_url, title, artist, album, art_url, mime, duration_sec, seekable);
    let body = format!(
        "<InstanceID>0</InstanceID><NextURI>{}</NextURI><NextURIMetaData>{}</NextURIMetaData>",
        xml_escape(media_url),
        xml_escape(&didl),
    );
    soap_post(av_url, "urn:schemas-upnp-org:service:AVTransport:1", "SetNextAVTransportURI", &body)?;
    Ok(())
}

pub fn transport_action(av_url: &str, action: &str) -> Result<(), String> {
    let body = if action == "Play" {
        "<InstanceID>0</InstanceID><Speed>1</Speed>"
    } else {
        "<InstanceID>0</InstanceID>"
    };
    soap_post(av_url, "urn:schemas-upnp-org:service:AVTransport:1", action, body)?;
    Ok(())
}

pub fn seek(av_url: &str, pos_sec: u64) -> Result<(), String> {
    let body = format!(
        "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>{}</Target>",
        fmt_hms(pos_sec)
    );
    soap_post(av_url, "urn:schemas-upnp-org:service:AVTransport:1", "Seek", &body)?;
    Ok(())
}

pub fn set_volume(rc_url: &str, volume: u8) -> Result<(), String> {
    let v = volume.min(100);
    let body = format!(
        "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>{v}</DesiredVolume>"
    );
    soap_post(rc_url, "urn:schemas-upnp-org:service:RenderingControl:1", "SetVolume", &body)?;
    Ok(())
}

pub fn get_status(av_url: &str) -> Result<Value, String> {
    let ti = soap_post(av_url, "urn:schemas-upnp-org:service:AVTransport:1", "GetTransportInfo", "<InstanceID>0</InstanceID>")?;
    let pi = soap_post(av_url, "urn:schemas-upnp-org:service:AVTransport:1", "GetPositionInfo", "<InstanceID>0</InstanceID>").unwrap_or_default();
    let state = extract_xml_tag(&ti, "CurrentTransportState");
    let rel = parse_hms(&extract_xml_tag(&pi, "RelTime"));
    let dur = parse_hms(&extract_xml_tag(&pi, "TrackDuration"));
    Ok(json!({
        "state": state,
        "relTimeSec": rel,
        "durationSec": dur,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_hms_and_xml_tags() {
        assert_eq!(fmt_hms(3725), "01:02:05");
        assert_eq!(parse_hms("01:02:05"), 3725);
        assert_eq!(parse_hms("04:19"), 259);
        let sample = r#"<root><device><friendlyName>客厅功放</friendlyName><serviceList><service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/upnp/control/AVTransport1</controlURL></service></serviceList></device></root>"#;
        let base = url::Url::parse("http://192.168.1.50:49152/description.xml").unwrap();
        assert_eq!(extract_xml_tag(sample, "friendlyName"), "客厅功放");
        assert_eq!(
            extract_service_control_url(sample, "AVTransport", &base),
            "http://192.168.1.50:49152/upnp/control/AVTransport1"
        );
    }
}
