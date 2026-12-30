//! Bounded mono analysis. No decoded samples are written to disk.
//! 100 envelope frames per second. BPM is an estimate, zero means unknown.
use super::Feature;

const FRAME: usize = 120;
const RATE: usize = FRAME * 100;

pub(super) fn decode(
    path: &std::path::Path,
    start: f64,
    duration: f64,
    busy: &impl Fn() -> bool,
) -> Option<(Feature, super::dna::Feature)> {
    use std::{
        io::Read,
        process::{Command, Stdio},
        time::{Duration, Instant},
    };
    let format = match path.extension()?.to_str()?.to_ascii_lowercase().as_str() {
        "flac" => "flac",
        "wav" => "wav",
        "mp3" => "mp3",
        "m4a" | "mp4" | "alac" => "mov",
        "ogg" | "opus" => "ogg",
        "aac" => "aac",
        "aiff" | "aif" => "aiff",
        "ape" => "ape",
        "wv" => "wv",
        "dsf" => "dsf",
        "dff" => "iff",
        _ => return None,
    };
    if !start.is_finite() || start < 0. || !(6.0..=86400.).contains(&duration) {
        return None;
    }
    let n = if duration >= 42. { 3 } else { 1 };
    let span = (duration - 0.5).min(12.);
    let mut parts = Vec::new();
    for i in 0..n {
        if busy() {
            return None;
        }
        let pos = start + (duration - span) * (if n == 1 { 0.5 } else { [0.10, 0.5, 0.90][i] });
        let mut cmd = Command::new("ffmpeg");
        cmd.args([
            "-hide_banner",
            "-loglevel",
            "error",
            "-nostdin",
            "-threads",
            "1",
            "-filter_threads",
            "1",
            "-protocol_whitelist",
            "file,pipe",
            "-f",
            format,
            "-ss",
            &format!("{pos:.3}"),
            "-i",
        ])
        .arg(path)
        .args([
            "-map",
            "0:a:0",
            "-t",
            &format!("{span:.3}"),
            "-ac",
            "1",
            "-ar",
            "12000",
            "-f",
            "s16le",
            "pipe:1",
        ])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .stdout(Stdio::piped());
        #[cfg(unix)]
        {
            use std::os::unix::process::CommandExt;
            // Best effort. Avoid allocating or taking locks between fork/exec.
            unsafe {
                cmd.pre_exec(|| {
                    libc::nice(12);
                    Ok(())
                });
            }
        }
        let mut child = cmd.spawn().ok()?;
        let out = child.stdout.take()?;
        let reader = std::thread::spawn(move || {
            let mut bytes = Vec::new();
            out.take((RATE * 26) as u64).read_to_end(&mut bytes).ok()?;
            Some(bytes)
        });
        let limit = Instant::now() + Duration::from_secs(18);
        let ok = loop {
            match child.try_wait() {
                Ok(Some(status)) => break status.success(),
                Ok(None) if Instant::now() < limit && !busy() => std::thread::sleep(Duration::from_millis(60)),
                _ => {
                    let _ = child.kill();
                    let _ = child.wait();
                    break false;
                }
            }
        };
        let bytes = reader.join().ok()??;
        if !ok {
            return None;
        }
        let samples = bytes
            .chunks_exact(2)
            .map(|p| i16::from_le_bytes([p[0], p[1]]) as f32 / 32768.)
            .collect::<Vec<_>>();
        if samples.len() >= 4 * RATE {
            parts.push(samples)
        }
    }
    let base = measure(&parts)?;
    Some((base, super::dna::measure(&parts, base)))
}

fn pct(x: f32) -> u8 {
    x.round().clamp(0., 100.) as u8
}

fn measure(parts: &[Vec<f32>]) -> Option<Feature> {
    let (mut energy, mut bass, mut treble) = (0., 0., 0.);
    let mut levels = Vec::new();
    let mut shape = Vec::new();
    let mut beats = [0f32; 151];
    let mut windows = 0;
    for samples in parts {
        let (mut low, mut high, mut prev) = (0., 0., 0.);
        let mut envelope = Vec::new();
        let mut part = Vec::new();
        for frame in samples.chunks_exact(FRAME) {
            let (mut rms, mut lo, mut hi) = (0., 0., 0.);
            for &x in frame {
                // Two one-pole bands around 155 Hz and 2.2 kHz.
                low += 0.078 * (x - low);
                high += 0.684 * (x - high);
                rms += x * x;
                lo += low * low;
                hi += (x - high) * (x - high);
            }
            energy += rms;
            bass += lo;
            treble += hi;
            let db = 10. * (rms / FRAME as f32 + 1e-10).log10();
            if db > -70. {
                levels.push(db)
            }
            part.push(db.max(-70.));
            let current = rms.sqrt() + lo.sqrt() * 0.35 + hi.sqrt() * 2.;
            envelope.push((current - prev).max(0.));
            prev = current;
        }
        for chunk in part.chunks_exact(200) {
            shape.push(chunk.iter().sum::<f32>() / 200.)
        }
        if envelope.len() < 400 {
            continue;
        }
        envelope[0] = 0.;
        let mean = envelope.iter().sum::<f32>() / envelope.len() as f32;
        for v in &mut envelope {
            *v -= mean
        }
        let var = envelope.iter().map(|x| x * x).sum::<f32>();
        if var < 0.001 {
            continue;
        }
        windows += 1;
        for (lag, val) in beats.iter_mut().enumerate().skip(29) {
            let corr = envelope[lag..].iter().zip(&envelope).map(|(a, b)| a * b).sum::<f32>();
            *val += corr / var;
        }
    }
    if energy <= 0. || levels.len() < 300 {
        return None;
    }
    let range = |samples: &mut Vec<f32>| {
        samples.sort_unstable_by(f32::total_cmp);
        let n = samples.len();
        if n < 2 {
            0.
        } else {
            samples[n * 95 / 100] - samples[n * 5 / 100]
        }
    };
    let dynamics = range(&mut levels);
    let contour = range(&mut shape);
    let median = levels[levels.len() / 2];
    let mut best = (0usize, 0f32);
    for lag in 29..=150 {
        // Prefer the first strong fundamental to its slower multiples.
        let score = beats[lag] / windows.max(1) as f32;
        if score > best.1 + 0.012 {
            best = (lag, score)
        }
    }
    let pulse = 100. * best.1.sqrt();
    let bpm = if best.1 < 0.23 || dynamics < 1.8 {
        0
    } else {
        (6000. / best.0 as f32).round() as u8
    };
    let brightness = pct((treble / energy).sqrt() * 350.);
    Some(Feature {
        v: 1,
        bpm,
        energy: pct((median + 42.) * 2.0 + pulse * 0.27 + brightness as f32 * 0.16),
        brightness,
        bass: pct((bass / energy).sqrt() * 106.),
        dynamics: pct(dynamics * 4.0),
        pulse: pct(if dynamics < 1.8 { 0. } else { pulse }),
        shape: pct(contour * 5.),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    fn tone(hz: f32, pulse: bool) -> Vec<f32> {
        (0..RATE * 10)
            .map(|i| {
                let gain = if pulse && i % (RATE / 2) > RATE / 10 {
                    0.015
                } else {
                    0.34
                };
                (std::f32::consts::TAU * hz * i as f32 / RATE as f32).sin() * gain
            })
            .collect()
    }
    #[test]
    fn silence_and_synthetic_pulses() {
        assert!(measure(&[vec![0.; RATE * 6]]).is_none());
        let low = measure(&[tone(80., true)]).unwrap();
        let high = measure(&[tone(3500., false)]).unwrap();
        assert_eq!(low.bpm, 120);
        assert_eq!(high.bpm, 0);
        assert!(low.bass > high.bass + 40 && high.brightness > low.brightness + 40);
        assert!(low.pulse > high.pulse && low.dynamics > high.dynamics);
    }
}
