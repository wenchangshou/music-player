//! Dev tool: open a data dir with the Rust store, then run mirror queries (one JSON per line on stdin).
use listening_room_server::sources::{stable_track_id, Store, DEVICE_ID};
use std::io::BufRead;
fn main() {
    let dir = std::env::args().nth(1).unwrap();
    let store = Store::open(std::path::Path::new(&dir)).unwrap();
    println!("{}", stable_track_id("src_x:a/b.flac"));
    for line in std::io::stdin().lock().lines().map_while(Result::ok) {
        let (kind, cmd) = line.split_once(' ').unwrap();
        let cmd: serde_json::Value = serde_json::from_str(cmd).unwrap();
        let mut out = match kind {
            "classical" => store.mirror.query_classical(DEVICE_ID, &cmd).unwrap(),
            "stats" => store.get_listening_stats(30, ""),
            _ => store.mirror.query_local(DEVICE_ID, &cmd).unwrap(),
        };
        if let Some(o) = out.as_object_mut() { o.remove("shuffledTracks"); }
        println!("{}", serde_json::to_string(&out).unwrap());
    }
}
