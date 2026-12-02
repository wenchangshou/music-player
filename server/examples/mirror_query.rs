//! Dev tool: run a mirror query against a mirror DB and print the JSON result.
//! usage: mirror_query <db> <device> <local|classical|lyrics> '<command json>'
use listening_room_server::mirror::LibraryMirror;
fn main() {
    let a: Vec<String> = std::env::args().collect();
    let m = LibraryMirror::open_with(std::path::Path::new(&a[1]), Some(std::path::Path::new("/tmp/claude-1000/mirror_art_scratch"))).unwrap();
    let cmd: serde_json::Value = serde_json::from_str(&a[4]).unwrap();
    let out = match a[3].as_str() {
        "local" => m.query_local(&a[2], &cmd),
        "classical" => m.query_classical(&a[2], &cmd),
        _ => m.query_lyrics_missing(&a[2], &cmd),
    };
    println!("{}", serde_json::to_string(&out).unwrap());
}
