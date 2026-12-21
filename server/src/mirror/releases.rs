//! Offline discography. Bind to the raw release before translating artist names.
//! Never write an inferred label or a recording date to the user's tags.
use super::MTrack;
use serde::Deserialize;
use std::collections::HashMap;
use std::sync::{Arc, LazyLock};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Release {
    pub id: String,
    album: String,
    artists: Vec<String>,
    #[serde(default)]
    year_tag: String,
    #[serde(default)]
    title_marker: String,
    pub label: String,
}

type Directory = HashMap<String, Vec<Release>>;
static DIRECTORY: LazyLock<Directory> = LazyLock::new(|| {
    let rows: Vec<Release> = serde_json::from_str(include_str!(
        "../../../android/app/src/main/assets/classical/releases.json"
    ))
    .expect("classical discography");
    let mut directory = Directory::new();
    for row in rows {
        directory.entry(fold(&row.album)).or_default().push(row);
    }
    directory
});

fn fold(s: &str) -> String {
    s.split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
}

fn identify<'a>(directory: &'a Directory, track: &MTrack) -> Option<&'a Release> {
    let rows = directory.get(&fold(&track.album))?;
    let artist = fold(&track.artist);
    let album_artist = fold(&track.album_artist);
    let mut matches = rows.iter().filter(|row| {
        let year = track.year.trim();
        let year_ok = match row.year_tag.as_str() {
            "" => true,
            "-" => year.is_empty(),
            tag => year == tag,
        };
        year_ok
            && track.title.contains(&row.title_marker)
            && row.artists.iter().any(|name| {
                let name = fold(name);
                !name.is_empty() && (name == artist || name == album_artist)
            })
    });
    let row = matches.next()?;
    if matches.next().is_some()
        || (!track.label.trim().is_empty() && fold(&track.label) != fold(&row.label))
    {
        return None;
    }
    Some(row)
}

pub(super) fn known_id(track: &MTrack) -> Option<&'static str> {
    identify(&DIRECTORY, track).map(|disc| disc.id.as_str())
}

// A single, conflicting credit or pressing tag disqualifies a mixed release.
// Keep library grouping, playback identities and the original years intact.
pub(super) fn index<'a>(
    tracks: &[Arc<MTrack>],
    keys: &'a HashMap<i64, String>,
) -> HashMap<&'a str, &'static Release> {
    let mut hits = HashMap::new();
    for track in tracks {
        let Some(key) = keys.get(&track.id) else {
            continue;
        };
        let found = identify(&DIRECTORY, track);
        hits.entry(key.as_str())
            .and_modify(|entry: &mut Option<&Release>| {
                if entry.map(|r| &r.id) != found.map(|r| &r.id) {
                    *entry = None;
                }
            })
            .or_insert(found);
    }
    hits.into_iter()
        .filter_map(|(k, r)| Some((k, r?)))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn same_named_discs_require_exact_credit_and_matching_tag() {
        let rows = serde_json::from_str(
            r#"[
            {"id":"a","album":"Symphonies","artists":["Artist A"],"yearTag":"-","label":"Label"},
            {"id":"b","album":"Symphonies","artists":["Artist A"],"yearTag":"2014","label":"Label"}
        ]"#,
        )
        .unwrap();
        let directory = HashMap::from([("symphonies".to_string(), rows)]);
        let mut track = MTrack {
            album: "SYMPHONIES".into(),
            artist: "Artist A & friends".into(),
            ..MTrack::default()
        };
        assert!(identify(&directory, &track).is_none());
        track.album_artist = "artist a".into();
        assert_eq!(identify(&directory, &track).unwrap().id, "a");
        track.year = "2014".into();
        assert_eq!(identify(&directory, &track).unwrap().id, "b");
        track.year = "2025".into();
        assert!(identify(&directory, &track).is_none());
        track.year.clear();
        track.label = "Another label".into();
        assert!(identify(&directory, &track).is_none());
        track.label.clear();
        track.album = "Symphonies (Live)".into();
        assert!(identify(&directory, &track).is_none());
    }

    #[test]
    fn conflicting_track_disables_the_whole_release_without_modifying_tracks() {
        let disc = DIRECTORY.values().flatten().next().unwrap();
        let mut track = MTrack {
            id: 1,
            title: disc.title_marker.clone(),
            album: disc.album.clone(),
            artist: disc.artists[0].clone(),
            ..MTrack::default()
        };
        if disc.year_tag != "-" {
            track.year.clone_from(&disc.year_tag);
        }
        let keys = HashMap::from([(1, "group".into()), (2, "group".into())]);
        let mut tracks = vec![Arc::new(track.clone())];
        assert_eq!(index(&tracks, &keys)["group"].id, disc.id);
        assert!(tracks[0].label.is_empty());
        track.id = 2;
        track.artist = "unrelated".into();
        tracks.push(Arc::new(track));
        assert!(index(&tracks, &keys).is_empty());
    }
}
