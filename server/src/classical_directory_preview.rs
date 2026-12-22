//! Read-only directory review based on the existing SQLite index.
//!
//! This module never opens a music source. A directory is a source ID plus the
//! indexed relative parent path; it is not a proposed destination or an album.

use crate::health::generic_composer;
use crate::sources::Store;
use crate::util::{self, ApiResult};
use rusqlite::Connection;
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Default)]
struct Directory {
    source_id: String,
    source_name: String,
    path: String,
    tracks: usize,
    files: BTreeSet<String>,
    albums: BTreeSet<String>,
    composers: BTreeSet<String>,
    missing_composer: usize,
    generic_composer: usize,
    cue_tracks: usize,
}

fn parent_path(path: &str) -> String {
    let normalized = path.replace('\\', "/");
    normalized
        .rsplit_once('/')
        .map(|(parent, _)| parent.to_owned())
        .unwrap_or_default()
}

type IndexedRow = (String, String, String, String);

fn read_rows(db: &Connection) -> ApiResult<Vec<IndexedRow>> {
    let mut stmt = db.prepare(
        "SELECT t.source_id, s.name, t.rel_path, t.meta_json \
         FROM source_tracks t JOIN sources s ON s.id=t.source_id \
         WHERE s.enabled=1 AND s.library_type='classical'",
    )?;
    let rows = stmt.query_map([], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, String>(2)?,
            row.get::<_, String>(3)?,
        ))
    })?;
    Ok(rows.collect::<Result<Vec<_>, _>>()?)
}

/// Review directories in the existing index. No files are opened or modified.
pub fn directory_preview(store: &Store, body: &Value) -> ApiResult<Value> {
    let rows = {
        let db = store.read_db();
        read_rows(&db)?
    };
    preview_rows(rows, body)
}

fn preview_rows(rows: Vec<IndexedRow>, body: &Value) -> ApiResult<Value> {
    let offset = util::i(body, "offset", 0).max(0) as usize;
    let limit = util::i(body, "limit", 50).clamp(1, 200) as usize;
    let filter = util::st(body, "issue");
    if ![
        "",
        "all",
        "mixedAlbums",
        "mixedComposers",
        "missingComposer",
        "genericComposer",
        "cue",
        "root",
    ]
    .contains(&filter.as_str())
    {
        return util::fail(400, "未知目录复核类型");
    }
    let query = util::st(body, "query").to_lowercase();
    let source_filter = util::st(body, "sourceId");
    let mut grouped: BTreeMap<(String, String), Directory> = BTreeMap::new();
    for row in rows {
        let (sid, name, rel_path, meta_json) = row;
        let meta = util::parse_json_or(&meta_json, json!({}));
        let path = parent_path(&rel_path);
        let dir = grouped
            .entry((sid.clone(), path.clone()))
            .or_insert_with(|| Directory {
                source_id: sid,
                source_name: name,
                path,
                ..Directory::default()
            });
        dir.tracks += 1;
        dir.files.insert(rel_path);
        let album = util::st(&meta, "album");
        if !album.is_empty() {
            dir.albums.insert(album);
        }
        let composer = util::st(&meta, "composer");
        if composer.is_empty() {
            dir.missing_composer += 1;
        } else if generic_composer(&composer) {
            dir.generic_composer += 1;
        } else {
            dir.composers.insert(composer);
        }
        if util::b(&meta, "isCue") || !util::st(&meta, "cueSheet").is_empty() {
            dir.cue_tracks += 1;
        }
    }
    let all_dirs = grouped.len();
    let mut directories = Vec::new();
    let (
        mut tracks,
        mut files,
        mut mixed_albums,
        mut mixed_composers,
        mut missing,
        mut generic,
        mut cue,
        mut root,
    ) = (
        0usize, 0usize, 0usize, 0usize, 0usize, 0usize, 0usize, 0usize,
    );
    for (_, dir) in grouped {
        tracks += dir.tracks;
        files += dir.files.len();
        let mut flags = Vec::new();
        if dir.albums.len() > 1 {
            mixed_albums += 1;
            flags.push("mixedAlbums");
        }
        if dir.composers.len() > 1 {
            mixed_composers += 1;
            flags.push("mixedComposers");
        }
        if dir.missing_composer > 0 {
            missing += 1;
            flags.push("missingComposer");
        }
        if dir.generic_composer > 0 {
            generic += 1;
            flags.push("genericComposer");
        }
        if dir.cue_tracks > 0 {
            cue += 1;
            flags.push("cue");
        }
        if dir.path.is_empty() {
            root += 1;
            flags.push("root");
        }
        let hay = format!(
            "{} {} {} {}",
            dir.source_name,
            dir.path,
            dir.albums.iter().cloned().collect::<Vec<_>>().join(" "),
            dir.composers.iter().cloned().collect::<Vec<_>>().join(" ")
        )
        .to_lowercase();
        if !source_filter.is_empty() && source_filter != dir.source_id {
            continue;
        }
        if !filter.is_empty() && filter != "all" && !flags.contains(&filter.as_str()) {
            continue;
        }
        if !query.is_empty() && !hay.contains(&query) {
            continue;
        }
        directories.push(json!({"sourceId":dir.source_id,"sourceName":dir.source_name,"relDir":dir.path,
            "trackCount":dir.tracks,"fileCount":dir.files.len(),"albums":dir.albums,"composers":dir.composers,
            "missingComposerTracks":dir.missing_composer,"genericComposerTracks":dir.generic_composer,
            "cueTracks":dir.cue_tracks,"flags":flags}));
    }
    let total = directories.len();
    let page: Vec<Value> = directories.into_iter().skip(offset).take(limit).collect();
    Ok(
        json!({"summary":{"directories":all_dirs,"tracks":tracks,"files":files,"mixedAlbums":mixed_albums,
        "mixedComposers":mixed_composers,"missingComposer":missing,"genericComposer":generic,"cue":cue,"root":root},
        "directories":page,"total":total,"offset":offset,"limit":limit,
        "scope":"existing index; enabled classical sources only; unfiltered summary",
        "countsMeaning":"tracks count indexed records; files and fileCount count distinct indexed relative audio paths, not all disk files or sidecars",
        "cueMeaning":"CUE is indicated only by existing indexed metadata; absence of the cue flag does not establish absence of a CUE file",
        "readOnly":true}),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    fn db() -> Connection {
        let db = Connection::open_in_memory().unwrap();
        db.execute_batch("CREATE TABLE sources(id TEXT, name TEXT, library_type TEXT, enabled INTEGER); CREATE TABLE source_tracks(source_id TEXT, rel_path TEXT, meta_json TEXT); INSERT INTO sources VALUES ('a','古典','classical',1),('b','标准','standard',1),('c','停用古典','classical',0),('d','另一个古典馆','classical',1);").unwrap();
        db
    }
    fn add(db: &Connection, source: &str, path: &str, meta: Value) {
        db.execute(
            "INSERT INTO source_tracks VALUES (?1,?2,?3)",
            rusqlite::params![source, path, meta.to_string()],
        )
        .unwrap();
    }
    fn preview(db: &Connection, body: &Value) -> ApiResult<Value> {
        preview_rows(read_rows(db)?, body)
    }
    #[test]
    fn groups_by_source_and_directory_and_preserves_cue_tracks() {
        let db = db();
        add(
            &db,
            "a",
            "Bach/edition/disc.flac",
            json!({"album":"First","composer":"Bach","cueSheet":"disc.cue"}),
        );
        add(
            &db,
            "a",
            "Bach/edition/disc.flac",
            json!({"album":"First","composer":"Bach","cueSheet":"disc.cue"}),
        );
        add(
            &db,
            "a",
            "Bach/edition/b.flac",
            json!({"album":"Second","composer":"Mozart"}),
        );
        add(
            &db,
            "a",
            "root.flac",
            json!({"album":"Unknown","composer":"Various Composers"}),
        );
        add(
            &db,
            "d",
            "Bach/edition/c.flac",
            json!({"album":"First","composer":"Bach","classical":false}),
        );
        add(&db, "b", "ignore.flac", json!({"album":"Pop"}));
        add(
            &db,
            "b",
            "flagged.flac",
            json!({"album":"Pop","classical":true}),
        );
        add(
            &db,
            "c",
            "disabled.flac",
            json!({"album":"Disabled","composer":"Bach"}),
        );
        add(
            &db,
            "orphan",
            "orphan.flac",
            json!({"album":"Orphan","classical":true}),
        );
        let out = preview(&db, &json!({})).unwrap();
        assert_eq!(out["summary"]["directories"], 3);
        assert_eq!(out["summary"]["tracks"], 5);
        assert_eq!(out["summary"]["files"], 4);
        assert_eq!(out["summary"]["cue"], 1);
        assert_eq!(out["summary"]["mixedAlbums"], 1);
        assert_eq!(out["summary"]["mixedComposers"], 1);
        assert_eq!(out["summary"]["genericComposer"], 1);
        let cue = preview(&db, &json!({"issue":"cue"})).unwrap();
        assert_eq!(cue["total"], 1);
        assert_eq!(cue["directories"][0]["trackCount"], 3);
        assert_eq!(cue["directories"][0]["fileCount"], 2);
        assert_eq!(cue["directories"][0]["cueTracks"], 2);
    }
    #[test]
    fn filtering_and_pagination_do_not_change_summary() {
        let db = db();
        add(&db, "a", "A/a.flac", json!({"composer":"Bach"}));
        add(&db, "a", "B/b.flac", json!({}));
        add(&db, "a", "C/c.flac", json!({"composer":"Unknown"}));
        let all = preview(&db, &json!({"limit":1,"offset":1})).unwrap();
        assert_eq!(all["total"], 3);
        assert_eq!(all["directories"].as_array().unwrap().len(), 1);
        let missing = preview(&db, &json!({"issue":"missingComposer","query":"B"})).unwrap();
        assert_eq!(missing["total"], 1);
        assert_eq!(missing["summary"]["directories"], 3);
        assert!(preview(&db, &json!({"issue":"delete"})).is_err());
    }

    #[test]
    fn missing_index_tables_return_error_instead_of_empty_report() {
        let db = Connection::open_in_memory().unwrap();
        assert!(read_rows(&db).is_err());
    }

    #[test]
    fn generic_composers_match_classical_track_audit() {
        let db = db();
        add(
            &db,
            "a",
            "A/a.flac",
            json!({"composer":"Unknown Composers"}),
        );
        add(&db, "a", "B/b.flac", json!({"composer":"匿名"}));
        add(&db, "a", "C/c.flac", json!({"composer":"Bach"}));
        let out = preview(&db, &json!({"issue":"genericComposer"})).unwrap();
        assert_eq!(out["total"], 2);
        assert_eq!(out["summary"]["genericComposer"], 2);
        for dir in out["directories"].as_array().unwrap() {
            assert_eq!(dir["genericComposerTracks"], 1);
            assert!(dir["flags"]
                .as_array()
                .unwrap()
                .contains(&json!("genericComposer")));
        }
    }
}
