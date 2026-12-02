//! Dev tool: probe the first 64 KB of each file listed on stdin; print one JSON line per file.
use listening_room_server::probe;
use std::io::{BufRead, Read};
fn main() {
    for line in std::io::stdin().lock().lines().map_while(Result::ok) {
        let mut f = std::fs::File::open(&line).unwrap();
        let size = f.metadata().unwrap().len() as i64;
        let mut buf = Vec::new();
        (&mut f).take(65536).read_to_end(&mut buf).unwrap();
        let name = line.rsplit('/').next().unwrap();
        let parts: Vec<&str> = line.split('/').collect();
        let rel = parts[parts.len().saturating_sub(4)..].join("/");
        let out = serde_json::json!({
            "probe": probe::probe_header_bytes(&buf, name, size),
            "path": probe::parse_path_heuristics(&rel, name, false),
        });
        println!("{}", serde_json::to_string(&out).unwrap());
    }
}
