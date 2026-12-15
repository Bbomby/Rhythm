//! Song structure analysis for phrase-timed visualizer changes.
//!
//! Features are extracted from the same PCM the visualizer taps (no second
//! decode / download). Each 512-sample hop at ~22 kHz (~23 ms) yields:
//!   * a spectral-flux onset value (drums / note attacks)
//!   * 12 log-spaced band energies (timbre, for section novelty)
//!   * RMS loudness
//!
//! [`SongAnalyzer`] runs live (beat/bar tracking + "something changed" events),
//! and keeps every frame in a song-time indexed buffer. [`analyze`] then runs an
//! offline pass over the whole song: tempo, beat grid (dynamic programming),
//! downbeats, phrases and section boundaries from a self-similarity novelty
//! curve, so later plays can schedule changes exactly on phrase boundaries.

use realfft::{RealFftPlanner, RealToComplex};
use std::sync::Arc;

pub const HOP: usize = 512;
const WIN: usize = 1024;
pub const NB: usize = 12;
/// Chroma (pitch class) analysis uses a longer window for semitone resolution.
const CWIN: usize = 4096;
const CHOP: usize = 2048;

/// Feature frame (song time = index * hop_secs).
#[derive(Clone, Copy, Default, Debug)]
pub struct Frame {
    pub onset: f32,
    pub bands: [f32; NB],
    pub rms: f32,
    pub valid: bool,
    /// pitch-class energy (C..B) from the most recent chroma window, L1-normalised
    pub chroma: [f32; 12],
    /// strongest sub-bass partial (30..130 Hz) in the most recent chroma window, and its magnitude
    pub sub_hz: f32,
    pub sub_mag: f32,
}

pub struct FeatureExtractor {
    sr: f32,
    decim: usize,
    buf: Vec<f32>,
    acc: f32,
    acc_n: usize,
    fft: Arc<dyn RealToComplex<f32>>,
    inp: Vec<f32>,
    out: Vec<realfft::num_complex::Complex<f32>>,
    scratch: Vec<realfft::num_complex::Complex<f32>>,
    window: Vec<f32>,
    prev_mag: Vec<f32>,
    edges: [usize; NB + 1],
    // chroma
    cbuf: Vec<f32>,
    cfft: Arc<dyn RealToComplex<f32>>,
    cinp: Vec<f32>,
    cout: Vec<realfft::num_complex::Complex<f32>>,
    cscratch: Vec<realfft::num_complex::Complex<f32>>,
    cwindow: Vec<f32>,
    /// (fft bin, pitch class) for bins between ~110 Hz and 2 kHz
    cbins: Vec<(usize, u8)>,
    chroma: [f32; 12],
    sub: (f32, f32),
}

impl FeatureExtractor {
    pub fn new(sample_rate: u32) -> Self {
        let decim = ((sample_rate as f32 / 22050.0).round() as usize).max(1);
        let sr = sample_rate as f32 / decim as f32;
        let mut p = RealFftPlanner::<f32>::new();
        let fft = p.plan_fft_forward(WIN);
        let window = (0..WIN).map(|i| 0.5 - 0.5 * (std::f32::consts::TAU * i as f32 / WIN as f32).cos()).collect();
        // 12 log bands 40Hz .. 10kHz
        let mut edges = [0usize; NB + 1];
        for (i, e) in edges.iter_mut().enumerate() {
            let f = 40.0 * (10000.0f32 / 40.0).powf(i as f32 / NB as f32);
            *e = ((f / sr * WIN as f32).round() as usize).clamp(1, WIN / 2);
        }
        for i in 1..=NB {
            if edges[i] <= edges[i - 1] {
                edges[i] = edges[i - 1] + 1;
            }
        }
        let cfft = p.plan_fft_forward(CWIN);
        let cwindow = (0..CWIN).map(|i| 0.5 - 0.5 * (std::f32::consts::TAU * i as f32 / CWIN as f32).cos()).collect();
        let mut cbins = Vec::new();
        for k in 1..CWIN / 2 {
            let f = k as f32 * sr / CWIN as f32;
            if (110.0..2000.0).contains(&f) {
                let midi = 69.0 + 12.0 * (f / 440.0).log2();
                cbins.push((k, (midi.round() as i32).rem_euclid(12) as u8));
            }
        }
        FeatureExtractor {
            cbuf: Vec::with_capacity(CWIN * 2),
            cinp: cfft.make_input_vec(),
            cout: cfft.make_output_vec(),
            cscratch: cfft.make_scratch_vec(),
            cfft,
            cwindow,
            cbins,
            chroma: [0.0; 12],
            sub: (0.0, 0.0),
            sr,
            decim,
            buf: Vec::with_capacity(WIN * 2),
            acc: 0.0,
            acc_n: 0,
            inp: fft.make_input_vec(),
            out: fft.make_output_vec(),
            scratch: fft.make_scratch_vec(),
            fft,
            window,
            prev_mag: vec![0.0; WIN / 2 + 1],
            edges,
        }
    }

    pub fn hop_secs(&self) -> f32 {
        HOP as f32 / self.sr
    }

    /// Feed mono samples at the native rate; calls `emit` for every hop.
    pub fn push(&mut self, mono: &[f32], mut emit: impl FnMut(Frame)) {
        for &s in mono {
            self.acc += s;
            self.acc_n += 1;
            if self.acc_n < self.decim {
                continue;
            }
            let x = self.acc / self.acc_n as f32;
            self.buf.push(x);
            self.cbuf.push(x);
            self.acc = 0.0;
            self.acc_n = 0;
            if self.cbuf.len() >= CWIN {
                self.update_chroma();
                self.cbuf.drain(..CHOP);
            }
            if self.buf.len() >= WIN {
                emit(self.frame());
                self.buf.drain(..HOP);
            }
        }
    }

    fn update_chroma(&mut self) {
        let mut sq = 0.0;
        for i in 0..CWIN {
            let x = self.cbuf[i];
            sq += x * x;
            self.cinp[i] = x * self.cwindow[i];
        }
        let mut c = [0f32; 12];
        self.sub = (0.0, 0.0);
        // near-silence carries no pitch information
        if (sq / CWIN as f32).sqrt() > 0.003 && self.cfft.process_with_scratch(&mut self.cinp, &mut self.cout, &mut self.cscratch).is_ok() {
            // sub-bass note: the strongest partial between 30 and 130 Hz, refined between bins
            let bin_hz = self.sr / CWIN as f32;
            let (lo, hi) = (((30.0 / bin_hz) as usize).max(2), ((130.0 / bin_hz) as usize).min(CWIN / 2 - 2));
            let mag = |k: usize| {
                let v = self.cout[k];
                (v.re * v.re + v.im * v.im).sqrt()
            };
            let mut best = (lo, 0f32);
            for k in lo..=hi {
                let m = mag(k);
                if m > best.1 {
                    best = (k, m);
                }
            }
            if best.1 > 0.0 {
                let (a, b, cc) = (mag(best.0 - 1), best.1, mag(best.0 + 1));
                let den = a - 2.0 * b + cc;
                let off = if den.abs() > 1e-9 { (0.5 * (a - cc) / den).clamp(-0.5, 0.5) } else { 0.0 };
                self.sub = ((best.0 as f32 + off) * bin_hz, best.1 / CWIN as f32);
            }
            for &(k, pc) in &self.cbins {
                let v = self.cout[k];
                c[pc as usize] += (v.re * v.re + v.im * v.im).sqrt();
            }
            let sum: f32 = c.iter().sum();
            if sum > 1e-6 {
                c.iter_mut().for_each(|x| *x /= sum);
            }
        }
        self.chroma = c;
    }

    pub fn reset(&mut self) {
        self.cbuf.clear();
        self.chroma = [0.0; 12];
        self.sub = (0.0, 0.0);
        self.buf.clear();
        self.prev_mag.iter_mut().for_each(|v| *v = 0.0);
    }

    fn frame(&mut self) -> Frame {
        let mut sq = 0.0;
        for i in 0..WIN {
            let x = self.buf[i];
            sq += x * x;
            self.inp[i] = x * self.window[i];
        }
        let _ = self.fft.process_with_scratch(&mut self.inp, &mut self.out, &mut self.scratch);
        let mut flux = 0.0;
        let mut bands = [0f32; NB];
        for k in 0..=WIN / 2 {
            let c = self.out[k];
            let m = (1.0 + 100.0 * (c.re * c.re + c.im * c.im).sqrt()).ln();
            let d = m - self.prev_mag[k];
            if d > 0.0 {
                flux += d;
            }
            self.prev_mag[k] = m;
        }
        for b in 0..NB {
            let (s, e) = (self.edges[b], self.edges[b + 1]);
            let mut acc = 0.0;
            for k in s..e {
                acc += self.prev_mag[k];
            }
            bands[b] = acc / (e - s) as f32;
        }
        Frame { onset: flux, bands, rms: (sq / WIN as f32).sqrt(), valid: true, chroma: self.chroma, sub_hz: self.sub.0, sub_mag: self.sub.1 }
    }
}

// ------------------------------------------------------------------ offline analysis

#[derive(Clone, Debug, Default)]
pub struct Section {
    pub start: f32,
    pub end: f32,
    /// mean loudness relative to the song (0..1)
    pub energy: f32,
    /// "intro" | "build" | "drop" | "break" | "outro" | "section"
    pub kind: &'static str,
}

#[derive(Clone, Debug, Default)]
pub struct SongMap {
    pub bpm: f32,
    pub beats: Vec<f32>,
    pub downbeats: Vec<f32>,
    /// start of every 4-bar phrase
    pub phrases: Vec<f32>,
    pub sections: Vec<Section>,
    pub duration: f32,
    /// overall key (None when the song has no clear tonal centre)
    pub key: Option<Key>,
    /// key over time: (start, key); one entry unless the key changes mid-song
    pub keys: Vec<(f32, Key)>,
    /// tempo over time: (start, bpm); one entry unless the tempo drifts or shifts
    pub tempos: Vec<(f32, f32)>,
    /// mean loudness (linear RMS), spectral-flux rate and high-band share: raw inputs for an energy rating
    pub rms: f32,
    pub flux: f32,
    pub bright: f32,
    /// what the loud parts of the song are made of, for pairing songs in a mix
    pub mix: MixProfile,
}

/// Frequency bands a mix is judged in: sub, bass, low-mid, mid, high-mid, high.
pub const MB: usize = 6;
/// Rhythm grid resolution: 16th notes of a bar.
pub const STEPS: usize = 16;
/// The 12 analysis bands (40 Hz..10 kHz, log spaced) grouped into the [MB] mix bands:
/// 40-63 | 63-159 | 159-400 | 400-1592 | 1592-4000 | 4000-10000 Hz.
const MIX_GROUP: [usize; NB] = [0, 1, 1, 2, 2, 3, 3, 3, 4, 4, 5, 5];
const GROUP_SIZE: [f32; MB] = [1.0, 2.0, 2.0, 3.0, 2.0, 2.0];

/// How the loud sections of a song (its drops) use the spectrum and the bar.
#[derive(Clone, Debug, Default)]
pub struct MixProfile {
    /// balance between the mix bands (sums to 1), from log-compressed levels so that the
    /// sub does not swamp everything: 1/6 each would be a flat, pink-ish spectrum
    pub bands: [f32; MB],
    /// where in the bar each range is busy (0..1 per 16th): low = sub+bass, mid = low-mid+mid, high = the rest
    pub low: [f32; STEPS],
    pub mid: [f32; STEPS],
    pub high: [f32; STEPS],
    /// how alike consecutive bars are (0..1)
    pub repetition: f32,
    /// share of 16ths in a bar where the bass and mids are nearly silent (0..1)
    pub sparse: f32,
    /// MIDI note of the most common sub-bass note, or -1
    pub sub_note: i32,
    /// share of the loud sections spent on that note or a semitone either side (0..1)
    pub sub_steady: f32,
    /// how sharply the bass and mids switch between hit and gap in the average bar (0..1):
    /// high only when the same stabs land on the same 16ths bar after bar
    pub stab: f32,
    /// how evenly the loud sections spread over the 12 pitch classes (0 = one note, 1 = noise-like):
    /// chords and melodies sit low, growls and atonal bass sit high
    pub atonal: f32,
    /// share of the snare-range hits that land on beat 3 (half-time feel), 0..1
    pub halftime: f32,
    /// share of the level above 1.6 kHz in the loud sections
    pub bright: f32,
    /// number of bars measured; 0 means the profile is empty
    pub bars: u32,
    /// 0..1: how much the song behaves like riddim (see [riddim_score])
    pub riddim: f32,
}

/// A musical key: tonic pitch class (0 = C) and mode.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Key {
    pub tonic: u8,
    pub minor: bool,
    /// how clearly this key beats the runner-up (0..1)
    pub conf: f32,
}

impl Key {
    pub fn name(&self) -> String {
        const N: [&str; 12] = ["C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B"];
        format!("{}{}", N[self.tonic as usize % 12], if self.minor { "m" } else { "" })
    }

    /// Camelot wheel code ("8A" = A minor, "8B" = C major).
    pub fn camelot(&self) -> String {
        let major_tonic = if self.minor { (self.tonic + 3) % 12 } else { self.tonic % 12 };
        let n = (major_tonic as u32 * 7 % 12 + 7) % 12 + 1;
        format!("{n}{}", if self.minor { "A" } else { "B" })
    }

    fn same(&self, o: &Key) -> bool {
        self.tonic == o.tonic && self.minor == o.minor
    }
}

// Krumhansl-Kessler key profiles
const KK_MAJOR: [f32; 12] = [6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88];
const KK_MINOR: [f32; 12] = [6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17];

fn pearson(a: &[f32; 12], b: &[f32; 12]) -> f32 {
    let (ma, mb) = (a.iter().sum::<f32>() / 12.0, b.iter().sum::<f32>() / 12.0);
    let (mut n, mut da, mut db) = (0.0, 0.0, 0.0);
    for i in 0..12 {
        let (x, y) = (a[i] - ma, b[i] - mb);
        n += x * y;
        da += x * x;
        db += y * y;
    }
    n / (da * db).sqrt().max(1e-9)
}

/// Correlation of a chroma vector with each of the 24 keys (index = tonic, +12 for minor).
fn key_scores(chroma: &[f32; 12]) -> [f32; 24] {
    let mut out = [0f32; 24];
    for tonic in 0..12 {
        let mut rot = [0f32; 12];
        for i in 0..12 {
            rot[i] = chroma[(i + tonic) % 12];
        }
        out[tonic] = pearson(&rot, &KK_MAJOR);
        out[tonic + 12] = pearson(&rot, &KK_MINOR);
    }
    out
}

fn sum_chroma(frames: &[Frame]) -> ([f32; 12], usize) {
    let mut c = [0f32; 12];
    let mut n = 0;
    // chroma only changes every CHOP samples; frames in between repeat it
    for f in frames.iter().step_by(CHOP / HOP) {
        if f.valid && f.chroma.iter().any(|&x| x > 0.0) {
            for i in 0..12 {
                c[i] += f.chroma[i];
            }
            n += 1;
        }
    }
    (c, n)
}

/// Best key for a span of frames; None when there is too little pitched material.
pub fn detect_key(frames: &[Frame]) -> Option<Key> {
    let (c, n) = sum_chroma(frames);
    if n < 20 {
        return None;
    }
    let s = key_scores(&c);
    let best = (0..24).max_by(|&a, &b| s[a].partial_cmp(&s[b]).unwrap())?;
    let second = (0..24).filter(|&k| k != best).map(|k| s[k]).fold(f32::MIN, f32::max);
    if s[best] < 0.3 {
        return None;
    }
    Some(Key { tonic: (best % 12) as u8, minor: best >= 12, conf: (s[best] - second).clamp(0.0, 1.0) })
}

/// Key per section, reported only where a section clearly leaves the song's main key.
fn key_track(frames: &[Frame], hop: f32, sections: &[Section], main: Option<Key>) -> Vec<(f32, Key)> {
    let Some(main) = main else { return Vec::new() };
    let mut out = vec![(0.0, main)];
    // an uncertain main key says the chroma is ambiguous: section keys would be noise
    if main.conf < 0.1 {
        return out;
    }
    for s in sections {
        if s.start < 1.0 || s.end - s.start < 30.0 {
            continue;
        }
        let (a, b) = (((s.start / hop) as usize).min(frames.len()), ((s.end / hop) as usize).min(frames.len()));
        let (c, n) = sum_chroma(&frames[a..b]);
        if n < 40 {
            continue;
        }
        let sc = key_scores(&c);
        let best = (0..24).max_by(|&x, &y| sc[x].partial_cmp(&sc[y]).unwrap()).unwrap();
        let cur = out.last().unwrap().1;
        let cur_idx = cur.tonic as usize + if cur.minor { 12 } else { 0 };
        // a change must be clear: the new key has to fit this section much better than the current one
        if best != cur_idx && sc[best] > 0.6 && sc[best] - sc[cur_idx] > 0.35 {
            let second = (0..24).filter(|&k| k != best).map(|k| sc[k]).fold(f32::MIN, f32::max);
            let k = Key { tonic: (best % 12) as u8, minor: best >= 12, conf: (sc[best] - second).clamp(0.0, 1.0) };
            if !k.same(&cur) {
                out.push((s.start, k));
            }
        }
    }
    out
}

/// Tempo of the beats inside `[from, to]`. Beats sit on whole analysis frames, so single
/// intervals are coarse (one frame is ~5 BPM at 125); their mean is not. Intervals far from
/// the median (a skipped or doubled beat) are left out.
fn beats_bpm(beats: &[f32], from: f32, to: f32) -> Option<f32> {
    let iv: Vec<f32> = beats.windows(2).filter(|w| w[0] >= from && w[1] <= to).map(|w| w[1] - w[0]).collect();
    if iv.len() < 16 {
        return None;
    }
    let mut sorted = iv.clone();
    sorted.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let med = sorted[sorted.len() / 2];
    let good: Vec<f32> = iv.into_iter().filter(|&d| (d / med - 1.0).abs() < 0.3).collect();
    Some(60.0 / mean(&good).max(1e-3))
}

/// Produced music is almost always at a whole BPM: snap when within measurement error.
fn snap_bpm(bpm: f32) -> f32 {
    if (bpm - bpm.round()).abs() < 0.25 { bpm.round() } else { bpm }
}

/// Local tempo from the tracked beats, one value per section, merged while it stays within 1.5%.
fn tempo_track(beats: &[f32], sections: &[Section], bpm: f32) -> Vec<(f32, f32)> {
    let mut out: Vec<(f32, f32)> = vec![(0.0, bpm)];
    if bpm <= 0.0 {
        return out;
    }
    let mut first = true;
    for s in sections {
        if s.end - s.start < 30.0 {
            continue;
        }
        let Some(local) = beats_bpm(beats, s.start, s.end).map(snap_bpm) else { continue };
        if first {
            // the opening tempo is the song tempo unless this section clearly disagrees
            if (local / bpm - 1.0).abs() > 0.03 {
                out[0].1 = local;
            }
            first = false;
        } else if (local / out.last().unwrap().1 - 1.0).abs() > 0.03 {
            out.push((s.start, local));
        }
    }
    out
}

fn mean(v: &[f32]) -> f32 {
    if v.is_empty() {
        0.0
    } else {
        v.iter().sum::<f32>() / v.len() as f32
    }
}

/// Normalised onset envelope (local mean removed, half-wave rectified).
fn onset_env(frames: &[Frame]) -> Vec<f32> {
    let raw: Vec<f32> = frames.iter().map(|f| if f.valid { f.onset } else { 0.0 }).collect();
    let w = 16;
    let mut out = vec![0.0; raw.len()];
    for i in 0..raw.len() {
        let a = i.saturating_sub(w);
        let b = (i + w).min(raw.len());
        let m = mean(&raw[a..b]);
        out[i] = (raw[i] - m).max(0.0);
    }
    let sd = (out.iter().map(|x| x * x).sum::<f32>() / out.len().max(1) as f32).sqrt().max(1e-6);
    out.iter_mut().for_each(|x| *x /= sd);
    out
}

/// Tempo by autocorrelation with a log-normal prior around 120 BPM. Returns period in frames.
fn tempo_period(env_raw: &[f32], hop: f32) -> f32 {
    // smooth so onsets that land on alternating integer frames still correlate
    let k = [0.1f32, 0.2, 0.4, 0.2, 0.1];
    let env: Vec<f32> = (0..env_raw.len())
        .map(|i| (0..5).map(|j| env_raw.get((i + j).wrapping_sub(2)).copied().unwrap_or(0.0) * k[j]).sum())
        .collect();
    let env = &env[..];
    let min_bpm = 70.0;
    let max_bpm = 180.0;
    let lo = (60.0 / max_bpm / hop).floor() as usize;
    let hi = (60.0 / min_bpm / hop).ceil() as usize;
    let mut best = (0.0f32, lo.max(1));
    for lag in lo.max(1)..=hi.min(env.len().saturating_sub(1)) {
        let mut s = 0.0;
        for i in lag..env.len() {
            s += env[i] * env[i - lag];
        }
        // also reward the 2x lag (bar-level periodicity)
        if 2 * lag < env.len() {
            for i in 2 * lag..env.len() {
                s += 0.5 * env[i] * env[i - 2 * lag];
            }
        }
        let bpm = 60.0 / (lag as f32 * hop);
        let prior = (-0.5 * ((bpm / 120.0).log2() / 0.9).powi(2)).exp();
        let score = s * prior;
        if score > best.0 {
            best = (score, lag);
        }
    }
    // parabolic refinement
    best.1 as f32
}

/// Refine a whole-frame beat period to a fraction of a frame. One frame is ~5 BPM at
/// 125 BPM, far too coarse to keep a beat grid in phase over a whole song, so follow the
/// autocorrelation peak out to many beats: the peak near `k` periods gives the period to 1/k frame.
fn refine_period(env: &[f32], period: f32) -> f32 {
    let acf = |lag: usize| -> f32 {
        if lag == 0 || lag >= env.len() {
            return 0.0;
        }
        let mut s = 0.0;
        for i in lag..env.len() {
            s += env[i] * env[i - lag];
        }
        s / (env.len() - lag) as f32
    };
    let mut p = period;
    for k in [4usize, 16, 64] {
        let centre = p * k as f32;
        // the search window covers the uncertainty left by the previous step
        let half = if k == 4 { (k as f32 * 0.6).ceil() } else { 3.0 };
        let (lo, hi) = (((centre - half).floor().max(2.0)) as usize, (centre + half).ceil() as usize);
        if hi + 1 >= env.len() / 2 {
            break;
        }
        let vals: Vec<f32> = (lo - 1..=hi + 1).map(acf).collect();
        let Some(best) = (1..vals.len() - 1).max_by(|&a, &b| vals[a].partial_cmp(&vals[b]).unwrap()) else { break };
        let (y0, y1, y2) = (vals[best - 1], vals[best], vals[best + 1]);
        let denom = y0 - 2.0 * y1 + y2;
        let frac = if denom.abs() > 1e-9 { (0.5 * (y0 - y2) / denom).clamp(-0.5, 0.5) } else { 0.0 };
        p = ((lo - 1 + best) as f32 + frac) / k as f32;
    }
    // never wander off the coarse estimate
    if (p / period - 1.0).abs() < 0.04 { p } else { period }
}

/// Ellis-style dynamic-programming beat tracker.
fn track_beats(env: &[f32], period: f32) -> Vec<usize> {
    let n = env.len();
    if n == 0 {
        return vec![];
    }
    let alpha = 100.0;
    let mut score = vec![0f32; n];
    let mut back = vec![usize::MAX; n];
    let lo = (period * 0.5).round() as usize;
    let hi = (period * 2.0).round() as usize;
    for t in 0..n {
        let mut best = 0.0f32;
        let mut arg = usize::MAX;
        if t > lo {
            let start = t.saturating_sub(hi);
            for p in start..t - lo {
                let d = (t - p) as f32;
                let pen = -alpha * (d / period).ln().powi(2);
                let s = score[p] + pen;
                if arg == usize::MAX || s > best {
                    best = s;
                    arg = p;
                }
            }
        }
        score[t] = env[t] + if arg == usize::MAX { 0.0 } else { best };
        back[t] = arg;
    }
    // start from the best score in the last period
    let tail = n.saturating_sub(period.ceil() as usize).min(n - 1);
    let mut t = (tail..n).max_by(|&a, &b| score[a].partial_cmp(&score[b]).unwrap()).unwrap_or(n - 1);
    let mut beats = vec![t];
    while back[t] != usize::MAX {
        t = back[t];
        beats.push(t);
    }
    beats.reverse();
    beats
}

/// Checkerboard-kernel novelty over beat-synchronous features.
#[allow(dead_code)]
fn novelty(feat: &[[f32; NB + 1]], half: usize) -> Vec<f32> {
    let n = feat.len();
    let mut nov = vec![0f32; n];
    let sim = |a: &[f32; NB + 1], b: &[f32; NB + 1]| -> f32 {
        let mut dot = 0.0;
        let mut na = 0.0;
        let mut nb = 0.0;
        for k in 0..NB + 1 {
            dot += a[k] * b[k];
            na += a[k] * a[k];
            nb += b[k] * b[k];
        }
        dot / (na.sqrt() * nb.sqrt()).max(1e-9)
    };
    for i in half..n.saturating_sub(half) {
        let mut s = 0.0;
        for a in i - half..i + half {
            for b in i - half..i + half {
                let same_side = (a < i) == (b < i);
                let g = {
                    let da = (a as f32 - i as f32 + 0.5) / half as f32;
                    let db = (b as f32 - i as f32 + 0.5) / half as f32;
                    (-2.0 * (da * da + db * db)).exp()
                };
                let v = sim(&feat[a], &feat[b]);
                s += if same_side { v * g } else { -v * g };
            }
        }
        nov[i] = s.max(0.0);
    }
    nov
}

/// Phrase-level section segmentation tuned for produced music (club / pop):
/// sections change on 8/16-bar boundaries and differ mostly in loudness, kick
/// presence and brightness (breakdowns drop the kick, drops bring it back).
fn segment_sections(frames: &[Frame], hop: f32, phrases: &[f32], duration: f32) -> Vec<Section> {
    let n_frames = frames.len();
    let mut bounds_t: Vec<f32> = phrases.to_vec();
    let plen = if phrases.len() > 1 { phrases[1] - phrases[0] } else { 8.0 };
    match bounds_t.first().copied() {
        // first phrase starts just after 0: extend it to the start instead of a sliver section
        Some(t) if t < plen * 0.5 => bounds_t[0] = 0.0,
        _ => bounds_t.insert(0, 0.0),
    }
    bounds_t.push(duration);
    // per-phrase raw features: rms, kick, hi, 12 bands
    let mut feats: Vec<[f32; 3 + NB]> = Vec::new();
    let mut valid: Vec<bool> = Vec::new();
    for w in bounds_t.windows(2) {
        let (a, b) = (((w[0] / hop) as usize).min(n_frames), ((w[1] / hop) as usize).min(n_frames));
        let fr: Vec<&Frame> = frames[a..b.max(a)].iter().filter(|f| f.valid).collect();
        let mut f = [0f32; 3 + NB];
        if fr.len() < 8 {
            feats.push(f);
            valid.push(false);
            continue;
        }
        let n = fr.len() as f32;
        f[0] = fr.iter().map(|x| x.rms).sum::<f32>() / n;
        let mut kick = 0.0;
        for k in 1..fr.len() {
            let d = (fr[k].bands[0] + fr[k].bands[1]) - (fr[k - 1].bands[0] + fr[k - 1].bands[1]);
            if d > 0.0 {
                kick += d;
            }
        }
        f[1] = kick / n;
        f[2] = fr.iter().map(|x| x.bands[8..].iter().sum::<f32>()).sum::<f32>() / n;
        for k in 0..NB {
            f[3 + k] = fr.iter().map(|x| x.bands[k]).sum::<f32>() / n;
        }
        feats.push(f);
        valid.push(true);
    }
    let np = feats.len();
    if np < 3 {
        return vec![Section { start: 0.0, end: duration, energy: 1.0, kind: "section" }];
    }
    // z-normalise each dimension over the valid, non-silent phrases (silent tails
    // would otherwise inflate the spread and hide real changes)
    let dims = 3 + NB;
    let loudest = (0..np).filter(|&i| valid[i]).map(|i| feats[i][0]).fold(0.0, f32::max);
    let stat = |i: usize| valid[i] && feats[i][0] > loudest * 0.15;
    let mut z = feats.clone();
    for d in 0..dims {
        let vals: Vec<f32> = (0..np).filter(|&i| stat(i)).map(|i| feats[i][d]).collect();
        let m = mean(&vals);
        let sd = (vals.iter().map(|v| (v - m) * (v - m)).sum::<f32>() / vals.len().max(1) as f32).sqrt().max(1e-6);
        for i in 0..np {
            z[i][d] = if valid[i] { (feats[i][d] - m) / sd } else { 0.0 };
        }
    }
    // weights: loudness and kick dominate, brightness next, timbre a little
    let wgt = |d: usize| match d {
        0 => 1.6,
        1 => 1.8,
        2 => 1.0,
        _ => 0.25,
    };
    let window = |a: usize, b: usize| -> Vec<f32> {
        let idx: Vec<usize> = (a..b).filter(|&i| i < np && valid[i]).collect();
        (0..dims).map(|d| if idx.is_empty() { 0.0 } else { idx.iter().map(|&i| z[i][d]).sum::<f32>() / idx.len() as f32 }).collect()
    };
    // boundary score before phrase i: before-window (2 phrases) vs after-window (2 phrases)
    let mut score = vec![0f32; np];
    for i in 1..np {
        if !valid[i] || !valid[i - 1] {
            continue;
        }
        let bw = window(i.saturating_sub(2), i);
        let aw = window(i, (i + 2).min(np));
        let mut d2 = 0.0;
        for d in 0..dims {
            d2 += wgt(d) * (aw[d] - bw[d]).powi(2);
        }
        score[i] = d2.sqrt();
    }
    let vals: Vec<f32> = (1..np).filter(|&i| stat(i) && stat(i - 1) && score[i] > 0.0).map(|i| score[i]).collect();
    let m = mean(&vals);
    let sd = (vals.iter().map(|v| (v - m) * (v - m)).sum::<f32>() / vals.len().max(1) as f32).sqrt();
    let thresh = m + 0.35 * sd;
    // candidates: local maxima above threshold; small preference for 8-bar alignment
    let mut cands: Vec<(usize, f32)> = (1..np.saturating_sub(1))
        .filter(|&i| score[i] > thresh && score[i] >= score[i - 1] && score[i] >= score[i + 1])
        .map(|i| (i, score[i] * if i % 2 == 0 { 1.1 } else { 1.0 }))
        .collect();
    cands.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap());
    let mut chosen: Vec<usize> = Vec::new();
    for (i, _) in cands {
        if chosen.iter().all(|&c| (c as i64 - i as i64).abs() >= 2) {
            chosen.push(i);
        }
    }
    chosen.sort();
    let mut starts = vec![0usize];
    starts.extend(chosen.into_iter().filter(|&i| i > 0));
    // describe each section
    let max_rms = (0..np).filter(|&i| valid[i]).map(|i| feats[i][0]).fold(0.0, f32::max).max(1e-6);
    let mut secs: Vec<(usize, usize, f32, f32)> = Vec::new(); // start phrase, end phrase, energy z, kick z
    for (k, &a) in starts.iter().enumerate() {
        let b = starts.get(k + 1).copied().unwrap_or(np);
        let w = window(a, b);
        secs.push((a, b, w[0], w[1]));
    }
    let n = secs.len();
    let mut out = Vec::with_capacity(n);
    for k in 0..n {
        let (a, b, e, kick) = secs[k];
        let prev = if k > 0 { Some(secs[k - 1]) } else { None };
        let next = secs.get(k + 1).copied();
        let rms_rel = {
            let idx: Vec<usize> = (a..b).filter(|&i| valid[i]).collect();
            if idx.is_empty() { 0.0 } else { idx.iter().map(|&i| feats[i][0]).sum::<f32>() / idx.len() as f32 / max_rms }
        };
        let is_drop = |e: f32, kick: f32, rel: f32| e > 0.45 && (kick > -0.2 || rel > 0.85);
        let next_rel = next.map(|nx| {
            let idx: Vec<usize> = (nx.0..nx.1).filter(|&i| valid[i]).collect();
            if idx.is_empty() { 0.0 } else { idx.iter().map(|&i| feats[i][0]).sum::<f32>() / idx.len() as f32 / max_rms }
        });
        let next_is_drop = next.map(|nx| is_drop(nx.2, nx.3, next_rel.unwrap_or(0.0))).unwrap_or(false);
        let kind = if is_drop(e, kick, rms_rel) {
            "drop"
        } else if k == n - 1 && (rms_rel < 0.75 || bounds_t[b.min(bounds_t.len() - 1)] - bounds_t[a] < 45.0) {
            "outro"
        } else if next_is_drop && next.map(|nx| nx.2 > e + 0.3).unwrap_or(false) && k > 0 {
            "build"
        } else if k == 0 && (rms_rel < 0.75 || bounds_t[b.min(bounds_t.len() - 1)] - bounds_t[a] < 45.0) {
            "intro"
        } else if kick < -0.6 || e < -0.5 || prev.map(|p| p.2 > e + 0.8).unwrap_or(false) {
            "break"
        } else {
            "section"
        };
        out.push(Section { start: bounds_t[a], end: bounds_t[b.min(bounds_t.len() - 1)], energy: rms_rel, kind });
    }
    if let Some(last) = out.last_mut() {
        last.end = duration;
    }
    // merge neighbours with the same label (e.g. two halves of one breakdown)
    let mut merged: Vec<Section> = Vec::with_capacity(out.len());
    for s in out {
        match merged.last_mut() {
            Some(p) if p.kind == s.kind => {
                let (da, db) = (p.end - p.start, s.end - s.start);
                p.energy = (p.energy * da + s.energy * db) / (da + db).max(1e-3);
                p.end = s.end;
            }
            _ => merged.push(s),
        }
    }
    merged
}

/// Full offline analysis of a song's feature frames.
pub fn analyze(frames: &[Frame], hop: f32) -> SongMap {
    let n = frames.len();
    let duration = n as f32 * hop;
    if n < 200 {
        return SongMap { duration, ..Default::default() };
    }
    let env = onset_env(frames);
    let period = refine_period(&env, tempo_period(&env, hop));
    let beats_f = track_beats(&env, period);
    let beats: Vec<f32> = beats_f.iter().map(|&b| b as f32 * hop).collect();
    // the refined period is the most precise tempo we have; the beat mean is the cross-check
    let bpm_period = 60.0 / (period * hop);
    let bpm_beats = beats_bpm(&beats, 0.0, duration + 1.0).unwrap_or(bpm_period);
    let bpm = snap_bpm(if (bpm_period / bpm_beats - 1.0).abs() < 0.01 { bpm_period } else { bpm_beats });

    // downbeat phase: low-band (kick) onset strength at every 4th beat
    let low = |i: usize| -> f32 {
        let a = i.saturating_sub(2);
        let b = (i + 3).min(n);
        frames[a..b].iter().map(|f| f.bands[0] + f.bands[1] + f.bands[2]).fold(0.0, f32::max)
    };
    let mut phase_score = [0f32; 4];
    for (k, &b) in beats_f.iter().enumerate() {
        phase_score[k % 4] += low(b) + env[b];
    }
    let phase = (0..4).max_by(|&a, &b| phase_score[a].partial_cmp(&phase_score[b]).unwrap()).unwrap();
    let down_idx: Vec<usize> = (phase..beats_f.len()).step_by(4).collect();
    let downbeats: Vec<f32> = down_idx.iter().map(|&k| beats[k]).collect();
    let phrases: Vec<f32> = down_idx.iter().step_by(4).map(|&k| beats[k]).collect();

    let sections = segment_sections(frames, hop, &phrases, duration);
    let key = detect_key(frames);
    let keys = key_track(frames, hop, &sections, key);
    let tempos = tempo_track(&beats, &sections, bpm);
    let valid: Vec<&Frame> = frames.iter().filter(|f| f.valid).collect();
    let nv = valid.len().max(1) as f32;
    let rms = valid.iter().map(|f| f.rms).sum::<f32>() / nv;
    let flux = valid.iter().map(|f| f.onset).sum::<f32>() / nv;
    let (mut hi, mut all) = (0.0, 0.0);
    for f in &valid {
        hi += f.bands[8..].iter().sum::<f32>();
        all += f.bands.iter().sum::<f32>();
    }
    let bright = hi / all.max(1e-6);
    let mut mix = mix_profile(frames, hop, &downbeats, &sections);
    mix.riddim = riddim_score(&mix, bpm, key.map(|k| k.conf).unwrap_or(0.0));
    SongMap { bpm, beats, downbeats, phrases, sections, duration, key, keys, tempos, rms, flux, bright, mix }
}

/// Measures the loud sections bar by bar: band balance, rhythm grid, repetition, gaps and sub note.
pub fn mix_profile(frames: &[Frame], hop: f32, downbeats: &[f32], sections: &[Section]) -> MixProfile {
    let n = frames.len();
    // loud sections: the drops; without a clear drop, whatever is close to the loudest section
    let drop_len: f32 = sections.iter().filter(|s| s.kind == "drop").map(|s| s.end - s.start).sum();
    let total = n as f32 * hop;
    let peak = sections.iter().map(|s| s.energy).fold(0.0, f32::max);
    let loud = |t: f32| -> bool {
        match sections.iter().find(|s| t >= s.start && t < s.end) {
            Some(s) if drop_len >= total * 0.15 => s.kind == "drop",
            Some(s) => s.energy >= peak * 0.85,
            None => false,
        }
    };
    // linear magnitude per mix band for one frame (bands hold ln(1 + 100 * |X|) means)
    let groups = |f: &Frame| -> [f32; MB] {
        let mut g = [0f32; MB];
        for b in 0..NB {
            g[MIX_GROUP[b]] += f.bands[b].exp() - 1.0;
        }
        g
    };
    let mut share = [0f64; MB];
    let (mut low, mut mid, mut high) = ([0f32; STEPS], [0f32; STEPS], [0f32; STEPS]);
    let mut body_avg = [0f32; STEPS];
    let mut bars: Vec<[f32; MB * STEPS]> = Vec::new();
    let mut bar_time: Vec<usize> = Vec::new();
    let mut sparse_sum = 0.0;
    let mut notes = [0f32; 128];
    let mut note_total = 0.0;
    let mut chroma = [0f64; 12];
    let (mut snare3, mut snare_all) = (0f32, 0f32);
    let (mut hi_sum, mut all_sum) = (0f64, 0f64);
    for (bi, w) in downbeats.windows(2).enumerate() {
        let (t0, t1) = (w[0], w[1]);
        if !loud(0.5 * (t0 + t1)) || t1 <= t0 {
            continue;
        }
        let mut grid = [0f32; MB * STEPS];
        let mut ok = true;
        for s in 0..STEPS {
            let a = ((t0 + (t1 - t0) * s as f32 / STEPS as f32) / hop) as usize;
            let b = (((t0 + (t1 - t0) * (s + 1) as f32 / STEPS as f32) / hop) as usize).max(a + 1);
            if b > n {
                ok = false;
                break;
            }
            let mut acc = [0f32; MB];
            for f in &frames[a..b] {
                let g = groups(f);
                for k in 0..MB {
                    acc[k] += g[k];
                }
                for (c, v) in chroma.iter_mut().zip(f.chroma.iter()) {
                    *c += *v as f64;
                }
                hi_sum += f.bands[8..].iter().sum::<f32>() as f64;
                all_sum += f.bands.iter().sum::<f32>() as f64;
                if f.sub_mag > 0.0 && f.sub_hz > 0.0 {
                    let note = (69.0 + 12.0 * (f.sub_hz / 440.0).log2()).round() as i32;
                    if (0..128).contains(&note) {
                        notes[note as usize] += f.sub_mag;
                        note_total += f.sub_mag;
                    }
                }
            }
            for k in 0..MB {
                grid[k * STEPS + s] = acc[k] / (b - a) as f32;
            }
        }
        if !ok {
            continue;
        }
        for k in 0..MB {
            for s in 0..STEPS {
                share[k] += ((1.0 + grid[k * STEPS + s] / GROUP_SIZE[k]) as f64).ln();
            }
        }
        // envelopes per range, scaled to the bar's own peak so quiet and loud bars count alike
        let mut env = |ks: &[usize], out: &mut [f32; STEPS]| -> [f32; STEPS] {
            let mut e = [0f32; STEPS];
            for s in 0..STEPS {
                e[s] = ks.iter().map(|&k| grid[k * STEPS + s]).sum();
            }
            let m = e.iter().cloned().fold(0.0, f32::max).max(1e-9);
            for s in 0..STEPS {
                e[s] /= m;
                out[s] += e[s];
            }
            e
        };
        env(&[0, 1], &mut low);
        env(&[2, 3], &mut mid);
        env(&[4, 5], &mut high);
        let body = env(&[1, 2, 3], &mut body_avg);
        // snare range (mid + high-mid): rise into each beat; beat 3 is step 8
        let hit = |st: usize| -> f32 {
            let cur = grid[3 * STEPS + st] + grid[4 * STEPS + st];
            let prev = grid[3 * STEPS + st - 1] + grid[4 * STEPS + st - 1];
            (cur - prev).max(0.0)
        };
        let (h2, h3, h4) = (hit(4), hit(8), hit(12));
        snare3 += h3;
        snare_all += h2 + h3 + h4;
        sparse_sum += body.iter().filter(|&&v| v < 0.35).count() as f32 / STEPS as f32;
        // compressed, mean-removed grid: the bar's fingerprint for the repetition measure
        let mut fp = [0f32; MB * STEPS];
        let mut m = 0.0;
        for i in 0..MB * STEPS {
            fp[i] = (1.0 + grid[i]).ln();
            m += fp[i];
        }
        m /= (MB * STEPS) as f32;
        fp.iter_mut().for_each(|v| *v -= m);
        bars.push(fp);
        bar_time.push(bi);
    }
    let nb = bars.len();
    if nb < 4 {
        return MixProfile { sub_note: -1, ..Default::default() };
    }
    let cos = |a: &[f32; MB * STEPS], b: &[f32; MB * STEPS]| -> f32 {
        let (mut ab, mut aa, mut bb) = (0.0, 0.0, 0.0);
        for i in 0..MB * STEPS {
            ab += a[i] * b[i];
            aa += a[i] * a[i];
            bb += b[i] * b[i];
        }
        if aa > 1e-9 && bb > 1e-9 { ab / (aa * bb).sqrt() } else { 0.0 }
    };
    // riddim loops are one or two bars long: take whichever lag repeats better
    let mut repetition = 0f32;
    for lag in [1usize, 2] {
        let (mut sum, mut cnt) = (0.0, 0);
        for i in 0..nb.saturating_sub(lag) {
            if bar_time[i + lag] == bar_time[i] + lag {
                sum += cos(&bars[i], &bars[i + lag]);
                cnt += 1;
            }
        }
        if cnt > 0 {
            repetition = repetition.max(sum / cnt as f32);
        }
    }
    let st: f64 = share.iter().sum::<f64>().max(1e-12);
    let mut bands = [0f32; MB];
    for k in 0..MB {
        bands[k] = (share[k] / st) as f32;
    }
    let norm = |v: &mut [f32; STEPS]| {
        let m = v.iter().cloned().fold(0.0, f32::max).max(1e-9);
        v.iter_mut().for_each(|x| *x /= m);
    };
    norm(&mut low);
    norm(&mut mid);
    norm(&mut high);
    let (mut sub_note, mut sub_steady) = (-1, 0.0);
    if note_total > 0.0 {
        let top = (0..128).max_by(|&a, &b| notes[a].partial_cmp(&notes[b]).unwrap()).unwrap();
        sub_note = top as i32;
        sub_steady = (notes[top.saturating_sub(1)] + notes[top] + notes[(top + 1).min(127)]) / note_total;
    }
    MixProfile {
        bands,
        low,
        mid,
        high,
        repetition: repetition.clamp(0.0, 1.0),
        sparse: sparse_sum / nb as f32,
        sub_note,
        sub_steady,
        stab: {
            // spread of the averaged (not re-normalised) body envelope: 0 flat, 0.5 half on / half off
            let m = body_avg.iter().sum::<f32>() / (STEPS as f32 * nb as f32);
            let var = body_avg.iter().map(|v| (v / nb as f32 - m).powi(2)).sum::<f32>() / STEPS as f32;
            (var.sqrt() * 2.0).clamp(0.0, 1.0)
        },
        atonal: {
            let t: f64 = chroma.iter().sum();
            if t > 1e-9 {
                let h: f64 = chroma.iter().map(|&c| if c > 0.0 { -(c / t) * (c / t).ln() } else { 0.0 }).sum();
                (h / (12f64).ln()) as f32
            } else {
                1.0
            }
        },
        halftime: if snare_all > 1e-9 { snare3 / snare_all } else { 0.0 },
        bright: (hi_sum / all_sum.max(1e-9)) as f32,
        bars: nb as u32,
        riddim: 0.0,
    }
}

fn smoothstep(x: f32, a: f32, b: f32) -> f32 {
    let t = ((x - a) / (b - a)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

/// How much a song behaves like riddim, 0..1: half-time bass music around 140-150 BPM whose
/// drops are gapped stabs over a steady sub note, with little melody. Tuned on a small set of
/// reference songs; it also rates hard trap and minimal tearout highly, which mix alike.
pub fn riddim_score(m: &MixProfile, bpm: f32, key_conf: f32) -> f32 {
    if m.bars == 0 {
        return 0.0;
    }
    // the tempo may have been read at half speed
    let b = if bpm < 100.0 { bpm * 2.0 } else { bpm };
    let tempo = if b <= 130.0 || b >= 160.0 { 0.0 } else { ((b - 130.0) / 8.0).min((160.0 - b) / 8.0).min(1.0) };
    let gaps = smoothstep(m.sparse, 0.08, 0.32);
    let sub = smoothstep(m.sub_steady, 0.40, 0.68);
    let atonal = smoothstep(m.atonal, 0.978, 0.992);
    let keyless = 1.0 - smoothstep(key_conf, 0.12, 0.30);
    let bright = smoothstep(m.bright, 0.235, 0.275);
    tempo * (0.30 * gaps + 0.25 * sub + 0.20 * atonal + 0.10 * keyless + 0.15 * bright)
}

/// Per-phrase profile (start, rms, kick, brightness) for inspection / tuning.
pub fn phrase_profile(frames: &[Frame], hop: f32, map: &SongMap) -> Vec<(f32, f32, f32, f32)> {
    let mut out = Vec::new();
    let mut bounds = map.phrases.clone();
    bounds.push(map.duration);
    for w in bounds.windows(2) {
        let (a, b) = (((w[0] / hop) as usize).min(frames.len()), ((w[1] / hop) as usize).min(frames.len()));
        if b <= a {
            continue;
        }
        let fr = &frames[a..b];
        let n = fr.len() as f32;
        let rms = fr.iter().map(|f| f.rms).sum::<f32>() / n;
        // kick: positive changes in the lowest bands
        let mut kick = 0.0;
        for k in 1..fr.len() {
            let d = (fr[k].bands[0] + fr[k].bands[1]) - (fr[k - 1].bands[0] + fr[k - 1].bands[1]);
            if d > 0.0 {
                kick += d;
            }
        }
        let bright = fr.iter().map(|f| f.bands[8..].iter().sum::<f32>()).sum::<f32>() / n;
        out.push((w[0], rms, kick / n, bright));
    }
    out
}

impl SongMap {
    pub fn to_json(&self) -> String {
        let arr = |v: &[f32]| v.iter().map(|x| format!("{x:.3}")).collect::<Vec<_>>().join(",");
        let secs = self
            .sections
            .iter()
            .map(|s| format!("{{\"start\":{:.3},\"end\":{:.3},\"energy\":{:.3},\"kind\":\"{}\"}}", s.start, s.end, s.energy, s.kind))
            .collect::<Vec<_>>()
            .join(",");
        let key = match &self.key {
            Some(k) => format!("\"key\":\"{}\",\"camelot\":\"{}\",\"keyConf\":{:.3},", k.name(), k.camelot(), k.conf),
            None => String::new(),
        };
        let keys = self
            .keys
            .iter()
            .map(|(t, k)| format!("{{\"t\":{t:.3},\"key\":\"{}\",\"camelot\":\"{}\"}}", k.name(), k.camelot()))
            .collect::<Vec<_>>()
            .join(",");
        let tempos = self.tempos.iter().map(|(t, b)| format!("{{\"t\":{t:.3},\"bpm\":{b:.2}}}")).collect::<Vec<_>>().join(",");
        let m = &self.mix;
        let mix = if m.bars == 0 {
            String::new()
        } else {
            format!(
                "\"riddim\":{:.3},\"mix\":{{\"bands\":[{}],\"low\":[{}],\"mid\":[{}],\"high\":[{}],\"rep\":{:.3},\"sparse\":{:.3},\"stab\":{:.3},\"atonal\":{:.4},\"halftime\":{:.3},\"bright\":{:.4},\"sub\":{},\"subSteady\":{:.3},\"bars\":{}}},",
                m.riddim,
                arr(&m.bands),
                arr(&m.low),
                arr(&m.mid),
                arr(&m.high),
                m.repetition,
                m.sparse,
                m.stab,
                m.atonal,
                m.halftime,
                m.bright,
                m.sub_note,
                m.sub_steady,
                m.bars
            )
        };
        format!(
            "{{\"version\":4,\"bpm\":{:.2},\"duration\":{:.2},{}\"rms\":{:.5},\"flux\":{:.4},\"bright\":{:.4},{}\"keys\":[{}],\"tempos\":[{}],\"beats\":[{}],\"downbeats\":[{}],\"phrases\":[{}],\"sections\":[{}]}}",
            self.bpm,
            self.duration,
            key,
            self.rms,
            self.flux,
            self.bright,
            mix,
            keys,
            tempos,
            arr(&self.beats),
            arr(&self.downbeats),
            arr(&self.phrases),
            secs
        )
    }
}

// ------------------------------------------------------------------ live analyzer

/// Live per-song recorder + online beat/bar/phrase tracker.
pub struct SongAnalyzer {
    pub sample_rate: u32,
    fx: FeatureExtractor,
    pub frames: Vec<Frame>,
    /// sink pts (µs) that corresponds to song time 0
    offset_us: i64,
    next_index: Option<usize>,
    // online tracking
    env_hist: Vec<f32>,
    onset_mean: f32,
    onset_var: f32,
    beat_period: f32,
    last_beat: Option<usize>,
    beat_count: u64,
    energy_short: f32,
    energy_long: f32,
    feat_short: [f32; NB],
    feat_long: [f32; NB],
    pub events: Vec<LiveEvent>,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum LiveEvent {
    Beat { t: f32, bar_pos: u32 },
    /// a new 4-bar phrase starts
    Phrase { t: f32 },
    /// timbre/energy changed strongly (section change) — strength 0..1
    Change { t: f32, strength: f32, energy_up: bool },
}

/// Longest song the live analyser keeps a timeline for.
const MAX_SONG_SECS: f32 = 4.0 * 3600.0;

impl SongAnalyzer {
    pub fn new(sample_rate: u32) -> Self {
        SongAnalyzer {
            sample_rate,
            fx: FeatureExtractor::new(sample_rate),
            frames: Vec::new(),
            offset_us: 0,
            next_index: None,
            env_hist: Vec::new(),
            onset_mean: 0.0,
            onset_var: 1.0,
            beat_period: 0.0,
            last_beat: None,
            beat_count: 0,
            energy_short: 0.0,
            energy_long: 0.0,
            feat_short: [0.0; NB],
            feat_long: [0.0; NB],
            events: Vec::new(),
        }
    }

    pub fn hop_secs(&self) -> f32 {
        self.fx.hop_secs()
    }

    /// New song: `offset_us` = sink presentation time at song position 0.
    pub fn begin(&mut self, offset_us: i64) {
        self.frames.clear();
        self.offset_us = offset_us;
        self.next_index = None;
        self.fx.reset();
        self.env_hist.clear();
        self.last_beat = None;
        self.beat_count = 0;
        self.beat_period = 0.0;
        self.events.clear();
    }

    /// After a seek the feature stream restarts at the new position.
    pub fn resync(&mut self, offset_us: i64) {
        self.offset_us = offset_us;
        self.next_index = None;
        self.fx.reset();
        self.last_beat = None;
    }

    /// Fraction of the song (by `duration_s`) that has features.
    pub fn coverage(&self, duration_s: f32) -> f32 {
        let total = (duration_s / self.hop_secs()).max(1.0);
        self.frames.iter().filter(|f| f.valid).count() as f32 / total
    }

    pub fn push(&mut self, mono: &[f32], pts_us: i64) {
        let hop = self.fx.hop_secs();
        if self.next_index.is_none() {
            let t = (pts_us - self.offset_us) as f32 / 1e6;
            // a timestamp that is not a position in this song (audio from the other deck, or
            // an analyser that has not been given its offset yet) must not size the timeline:
            // the player's raw clock starts around a million seconds
            if !(-1.0..=MAX_SONG_SECS).contains(&t) {
                return;
            }
            self.next_index = Some((t / hop).max(0.0) as usize);
        }
        let mut new_frames = Vec::new();
        self.fx.push(mono, |f| new_frames.push(f));
        for f in new_frames {
            let idx = self.next_index.unwrap();
            if self.frames.len() <= idx {
                self.frames.resize(idx + 1, Frame::default());
            }
            self.frames[idx] = f;
            self.next_index = Some(idx + 1);
            self.online(idx, &f, hop);
        }
    }

    fn online(&mut self, idx: usize, f: &Frame, hop: f32) {
        let t = idx as f32 * hop;
        // onset z-score
        let k = 0.02;
        self.onset_mean += (f.onset - self.onset_mean) * k;
        let d = f.onset - self.onset_mean;
        self.onset_var += (d * d - self.onset_var) * k;
        let z = d / self.onset_var.sqrt().max(1e-6);
        self.env_hist.push(z.max(0.0));
        if self.env_hist.len() > 1024 {
            self.env_hist.drain(..256);
        }
        // re-estimate tempo every ~3s from the recent envelope
        if self.env_hist.len() >= 256 && idx % 128 == 0 {
            let p = tempo_period(&self.env_hist, hop);
            self.beat_period = if self.beat_period == 0.0 { p } else { self.beat_period * 0.7 + p * 0.3 };
        }
        // beat: strong onset near the expected time, or flywheel when the expected time passes
        if self.beat_period > 0.0 {
            let expected = self.last_beat.map(|b| b as f32 + self.beat_period);
            let is_beat = match expected {
                None => z > 2.0,
                Some(e) => {
                    let dist = idx as f32 - e;
                    (dist.abs() < self.beat_period * 0.2 && z > 1.0) || dist > self.beat_period * 0.25
                }
            };
            if is_beat {
                self.last_beat = Some(idx);
                let bar_pos = (self.beat_count % 4) as u32;
                self.events.push(LiveEvent::Beat { t, bar_pos });
                if self.beat_count % 16 == 0 {
                    self.events.push(LiveEvent::Phrase { t });
                }
                self.beat_count += 1;
            }
        }
        // section change: short-term timbre/energy diverging from the long-term average
        let (ks, kl) = (0.08, 0.004);
        self.energy_short += (f.rms - self.energy_short) * ks;
        self.energy_long += (f.rms - self.energy_long) * kl;
        let mut dist = 0.0;
        let mut norm = 0.0;
        for b in 0..NB {
            self.feat_short[b] += (f.bands[b] - self.feat_short[b]) * ks;
            self.feat_long[b] += (f.bands[b] - self.feat_long[b]) * kl;
            dist += (self.feat_short[b] - self.feat_long[b]).abs();
            norm += self.feat_long[b].abs();
        }
        let timbre = dist / norm.max(1e-6);
        let er = self.energy_short / self.energy_long.max(1e-6);
        let strength = ((timbre - 0.12) * 4.0).max(((er - 1.0).abs() - 0.35) * 1.5).clamp(0.0, 1.0);
        if strength > 0.5 && idx > 200 {
            self.events.push(LiveEvent::Change { t, strength, energy_up: er > 1.0 });
            // adapt so one change is reported once
            self.feat_long = self.feat_short;
            self.energy_long = self.energy_short;
        }
    }

    pub fn finish(&self) -> SongMap {
        analyze(&self.frames, self.hop_secs())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 120 BPM four-on-the-floor with a quiet first half and a loud second half.
    fn synth(sr: u32, secs: f32) -> Vec<f32> {
        let n = (sr as f32 * secs) as usize;
        let mut v = vec![0f32; n];
        for i in 0..n {
            let t = i as f32 / sr as f32;
            let beat_t = t % 0.5;
            let kick = (-beat_t * 30.0).exp() * (t * 60.0 * std::f32::consts::TAU).sin();
            let loud = if t > secs / 2.0 { 1.0 } else { 0.25 };
            let hat = if t > secs / 2.0 { 0.2 * ((t * 9000.0).sin() * (-(t % 0.25) * 60.0).exp()) } else { 0.0 };
            v[i] = (kick * 0.8 + hat) * loud;
        }
        v
    }

    #[test]
    fn finds_tempo_and_a_section_change() {
        let sr = 44100;
        let pcm = synth(sr, 64.0);
        let mut a = SongAnalyzer::new(sr);
        a.begin(0);
        for (k, chunk) in pcm.chunks(4096).enumerate() {
            a.push(chunk, (k * 4096) as i64 * 1_000_000 / sr as i64);
        }
        let m = a.finish();
        assert!((m.bpm - 120.0).abs() < 4.0, "bpm {}", m.bpm);
        assert!(m.beats.len() > 100, "beats {}", m.beats.len());
        assert!(m.sections.len() >= 2, "sections {:?}", m.sections);
        let boundary = m.sections[1].start;
        assert!((boundary - 32.0).abs() < 4.0, "boundary at {boundary}");
        assert!(a.events.iter().any(|e| matches!(e, LiveEvent::Change { energy_up: true, .. })));
        let j = m.to_json();
        assert!(j.contains("\"bpm\":"));
    }

    fn analyse(pcm: &[f32], sr: u32) -> SongMap {
        let mut a = SongAnalyzer::new(sr);
        a.begin(0);
        for (k, chunk) in pcm.chunks(4096).enumerate() {
            a.push(chunk, (k * 4096) as i64 * 1_000_000 / sr as i64);
        }
        a.finish()
    }

    /// Chords (as MIDI notes) played one per bar at 120 BPM over a kick.
    fn chords(sr: u32, bars: &[[i32; 3]]) -> Vec<f32> {
        let bar = 2.0;
        let n = (sr as f32 * bar * bars.len() as f32) as usize;
        (0..n)
            .map(|i| {
                let t = i as f32 / sr as f32;
                let notes = bars[((t / bar) as usize).min(bars.len() - 1)];
                let kick = (-(t % 0.5) * 30.0).exp() * (t * 60.0 * std::f32::consts::TAU).sin();
                let tone: f32 = notes
                    .iter()
                    .map(|&m| {
                        let f = 440.0 * 2f32.powf((m - 69) as f32 / 12.0);
                        (t * f * std::f32::consts::TAU).sin() + 0.4 * (t * 2.0 * f * std::f32::consts::TAU).sin()
                    })
                    .sum();
                kick * 0.4 + tone * 0.12
            })
            .collect()
    }

    #[test]
    fn detects_major_and_minor_keys() {
        let sr = 44100;
        // C major: C  F  G  Am
        let c_major = [[60, 64, 67], [65, 69, 72], [67, 71, 74], [57, 60, 64]];
        let bars: Vec<[i32; 3]> = (0..24).map(|i| c_major[i % 4]).collect();
        let m = analyse(&chords(sr, &bars), sr);
        let k = m.key.expect("key");
        assert_eq!((k.name().as_str(), k.camelot().as_str()), ("C", "8B"), "{k:?}");
        // A minor: Am  Dm  E  Am
        let a_minor = [[57, 60, 64], [62, 65, 69], [64, 68, 71], [57, 60, 64]];
        let bars: Vec<[i32; 3]> = (0..24).map(|i| a_minor[i % 4]).collect();
        let m = analyse(&chords(sr, &bars), sr);
        let k = m.key.expect("key");
        assert_eq!((k.name().as_str(), k.camelot().as_str()), ("Am", "8A"), "{k:?}");
        assert_eq!(m.keys.len(), 1, "no key change expected: {:?}", m.keys);
        assert_eq!(m.tempos.len(), 1, "steady tempo expected: {:?}", m.tempos);
        assert!(m.to_json().contains("\"camelot\":\"8A\""));
    }

    #[test]
    fn riddim_score_needs_the_tempo_and_the_character() {
        let riddim = MixProfile { sparse: 0.4, sub_steady: 0.8, atonal: 0.995, bright: 0.29, bars: 64, ..Default::default() };
        let melodic = MixProfile { sparse: 0.02, sub_steady: 0.3, atonal: 0.97, bright: 0.2, bars: 64, ..Default::default() };
        assert!(riddim_score(&riddim, 145.0, 0.02) > 0.9);
        // read at half speed, still the same song
        assert!(riddim_score(&riddim, 72.5, 0.02) > 0.9);
        // the same character at a house tempo is not riddim
        assert_eq!(riddim_score(&riddim, 126.0, 0.02), 0.0);
        assert!(riddim_score(&melodic, 145.0, 0.3) < 0.1);
        assert_eq!(riddim_score(&MixProfile::default(), 145.0, 0.0), 0.0);
    }

    #[test]
    fn mix_profile_finds_the_gaps_and_the_sub_note() {
        // 140 BPM: a 55 Hz (A1, MIDI 33) sub all the time, mid stabs on the beats only
        let sr = 22050u32;
        let beat = 60.0 / 140.0;
        let n = (sr as f32 * 60.0) as usize;
        let pcm: Vec<f32> = (0..n)
            .map(|i| {
                let t = i as f32 / sr as f32;
                let in_beat = (t % beat) / beat;
                let sub = 0.3 * (std::f32::consts::TAU * 55.0 * t).sin();
                let stab = if in_beat < 0.25 { 0.3 * (std::f32::consts::TAU * 400.0 * t).sin() * (1.0 - in_beat * 4.0) } else { 0.0 };
                let click = if in_beat < 0.02 { 0.5 } else { 0.0 };
                sub + stab + click
            })
            .collect();
        let m = analyse(&pcm, sr);
        assert!(m.mix.bars > 8, "bars {}", m.mix.bars);
        assert_eq!(m.mix.sub_note, 33);
        assert!(m.mix.sub_steady > 0.9);
        assert!(m.mix.repetition > 0.8, "repetition {}", m.mix.repetition);
        assert!((m.mix.bands.iter().sum::<f32>() - 1.0).abs() < 0.01);
        assert!(m.to_json().contains("\"version\":4"));
        assert!(m.to_json().contains("\"mix\":{"));
    }

    #[test]
    fn camelot_wheel() {
        let k = |tonic, minor| Key { tonic, minor, conf: 1.0 }.camelot();
        assert_eq!(k(7, false), "9B"); // G
        assert_eq!(k(11, false), "1B"); // B
        assert_eq!(k(5, false), "7B"); // F
        assert_eq!(k(4, true), "9A"); // Em
        assert_eq!(k(8, true), "1A"); // G#m
        assert_eq!(k(2, true), "7A"); // Dm
    }
}

#[cfg(test)]
mod timeline_guard_tests {
    use super::*;

    #[test]
    fn a_raw_player_timestamp_does_not_size_the_timeline() {
        let mut an = SongAnalyzer::new(44_100);
        // no offset given: the player's clock starts near 1e12 microseconds
        an.push(&vec![0.1f32; 44_100], 1_000_000_000_000);
        assert!(an.frames.len() < 1_000, "timeline grew to {}", an.frames.len());
        // once the offset is known the same audio is taken
        an.begin(1_000_000_000_000);
        an.push(&vec![0.1f32; 44_100], 1_000_000_000_000);
        assert!(!an.frames.is_empty());
    }
}
