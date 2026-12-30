//! Catalog measurements only. A separate revision allows backfill on upgrade.
use super::*;
use serde::{Deserialize, Serialize};
pub(super) fn install(db: &Connection) -> rusqlite::Result<()> {
    db.execute_batch(
        "CREATE TABLE IF NOT EXISTS dna_features(
        recording TEXT PRIMARY KEY, value TEXT NOT NULL, updated_at INTEGER NOT NULL, local INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS dna_jobs(
        track_id INTEGER PRIMARY KEY, stamp TEXT NOT NULL, retry INTEGER NOT NULL, recording TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS dna_control(id INTEGER PRIMARY KEY,revision INTEGER NOT NULL);
        INSERT OR IGNORE INTO dna_control VALUES(1,0);
        CREATE TABLE IF NOT EXISTS dna_changes(recording TEXT PRIMARY KEY, revision INTEGER NOT NULL);
        CREATE INDEX IF NOT EXISTS dna_revision ON dna_changes(revision);",
    )?;
    for (action, field) in [("INSERT", "NEW"), ("UPDATE", "NEW"), ("DELETE", "OLD")] {
        db.execute_batch(&format!(
            "CREATE TRIGGER IF NOT EXISTS dna_{action} AFTER {action} ON dna_features BEGIN
            UPDATE dna_control SET revision=revision+1 WHERE id=1;
            INSERT INTO dna_changes SELECT {field}.recording, revision FROM dna_control WHERE id=1
            ON CONFLICT(recording) DO UPDATE SET revision=excluded.revision; END;"
        ))?;
    }
    Ok(())
}

impl Store {
    pub(super) fn dna_revision(&self) -> i64 {
        self.read_db()
            .query_row("SELECT revision FROM dna_control WHERE id=1", [], |r| r.get(0))
            .unwrap_or_default()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Feature {
    pub v: u8,
    pub warmth: u8,
    pub clarity: u8,
    pub texture: u8,
    pub attack: u8,
    pub variation: u8,
    pub vocals: u8,
    pub instrument: u8,
    pub mood: u8,
}
impl Feature {
    pub fn valid(self) -> bool {
        self.v == 1
            && [self.warmth, self.clarity, self.texture, self.attack, self.variation]
                .iter()
                .all(|&x| x <= 100)
            && self.vocals <= 2
            && self.instrument <= 3
            && self.mood <= 4
    }
    pub fn tone(self) -> &'static str {
        match self.warmth {
            0..=34 => "明亮",
            65.. => "温暖",
            _ => "均衡",
        }
    }
    pub fn quality(self) -> &'static str {
        match self.instrument {
            1 => "打击感",
            2 => "拨弦感",
            3 => "持续长音",
            _ if self.texture >= 55 => "层次丰富",
            _ if self.attack >= 50 => "起音鲜明",
            _ if self.clarity >= 60 => "音色清透",
            _ => "起音柔和",
        }
    }
    pub fn render(self) -> Value {
        let mut tags = vec![self.tone(), self.quality()];
        if self.vocals > 0 {
            tags.push(["", "低声区人声感", "高声区人声感"][self.vocals as usize])
        }
        if self.mood > 0 {
            tags.push(["", "静谧", "轻快", "激昂", "舒缓"][self.mood as usize])
        }
        if self.variation >= 65 {
            tags.push("音色变化丰富")
        }
        json!({"tags":tags})
    }
}
pub(super) fn valid_feature(key: &str, value: &str) -> bool {
    sound::valid_hash(key) && value.len() <= 256 && serde_json::from_str::<Feature>(value).is_ok_and(|f| f.valid())
}

// 40 ms Hann windows, 25 Hz bins. Recurrences avoid FFT dependencies on NAS.
// Compare adjacent spectra within one excerpt only. Timbre labels describe
// resemblance rather than speaker identity or isolated source detection.
pub(super) fn measure(parts: &[Vec<f32>], base: sound::Feature) -> Feature {
    const N: usize = 480;
    const B: usize = 144;
    let tau = std::f32::consts::TAU / N as f32;
    let window: [f32; N] = std::array::from_fn(|i| 0.5 - 0.5 * (tau * i as f32).cos());
    let coeff: [f32; B] = std::array::from_fn(|i| 2. * (tau * (i + 2) as f32).cos());
    let (mut count, mut low, mut clear, mut spread, mut flux, mut attacks) = (0f32, 0., 0., 0., 0., 0.);
    let mut voiced = [0f32; 2];
    for clip in parts {
        let mut prev = None::<[f32; B]>;
        let mut level = 0.;
        for frame in clip.chunks_exact(N) {
            let x: [f32; N] = std::array::from_fn(|i| frame[i] * window[i]);
            let mut band = coeff.map(|c| {
                let (mut a, mut b) = (0., 0.);
                for &s in &x {
                    let next = s + c * a - b;
                    b = a;
                    a = next;
                }
                (a * a + b * b - c * a * b).max(0.)
            });
            let total = band.iter().sum::<f32>();
            if total < 0.005 {
                prev = None;
                continue;
            }
            for y in &mut band {
                *y /= total
            }
            count += 1.;
            low += band[..14].iter().sum::<f32>();
            clear += band[14..100].iter().sum::<f32>();
            spread += 1. - band.iter().map(|x| x * x).sum::<f32>().sqrt();
            if let Some(p) = prev {
                flux += band.iter().zip(p).map(|(a, b)| (a - b).max(0.)).sum::<f32>();
                if total > level * 2.3 {
                    attacks += 1.;
                }
            }
            prev = Some(band);
            level = total;
            // Require several harmonics and energy in the formant band.
            let root = (2..=11).max_by(|&a, &b| band[a].total_cmp(&band[b])).unwrap();
            if band[root] > 0.07
                && (2..=5).filter(|k| band[(root + 2) * k - 2] > 0.012).count() >= 3
                && band[18..95].iter().sum::<f32>() > 0.16
            {
                voiced[usize::from(root >= 6)] += 1.;
            }
        }
    }
    let n = count.max(1.);
    let pct = |v: f32| (100. * v / n).round().clamp(0., 100.) as u8;
    let (warmth, clarity, texture, attack, variation) =
        (pct(low), pct(clear), pct(spread), pct(4. * attacks), pct(1.5 * flux));
    let vocals = if count < 60. || variation < 16 {
        0
    } else if voiced[0] > n * 0.42 {
        1
    } else if voiced[1] > n * 0.42 {
        2
    } else {
        0
    };
    let instrument = match (attack, texture, variation) {
        (55.., 65.., 50..) => 1,
        (42.., 0..=48, 36..) => 2,
        (0..=14, 0..=55, 0..=22) => 3,
        _ => 0,
    };
    let mood = match (base.energy, base.bpm, attack) {
        (0..=32, _, 0..=25) => 1,
        (65.., _, 52..) => 3,
        (_, 124.., 30..) => 2,
        (_, 45..=85, 0..=30) => 4,
        _ => 0,
    };
    Feature {
        v: 1,
        warmth,
        clarity,
        texture,
        attack,
        variation,
        vocals,
        instrument,
        mood,
    }
}
