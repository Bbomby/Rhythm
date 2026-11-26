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

/// Feature frame (song time = index * hop_secs).
#[derive(Clone, Copy, Default, Debug)]
pub struct Frame {
    pub onset: f32,
    pub bands: [f32; NB],
    pub rms: f32,
    pub valid: bool,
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
        FeatureExtractor {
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
            self.buf.push(self.acc / self.acc_n as f32);
            self.acc = 0.0;
            self.acc_n = 0;
            if self.buf.len() >= WIN {
                emit(self.frame());
                self.buf.drain(..HOP);
            }
        }
    }

    pub fn reset(&mut self) {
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
        Frame { onset: flux, bands, rms: (sq / WIN as f32).sqrt(), valid: true }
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
    let period = tempo_period(&env, hop);
    let beats_f = track_beats(&env, period);
    let bpm = 60.0 / (period * hop);
    let beats: Vec<f32> = beats_f.iter().map(|&b| b as f32 * hop).collect();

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
    SongMap { bpm, beats, downbeats, phrases, sections, duration }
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
        format!(
            "{{\"version\":2,\"bpm\":{:.2},\"duration\":{:.2},\"beats\":[{}],\"downbeats\":[{}],\"phrases\":[{}],\"sections\":[{}]}}",
            self.bpm,
            self.duration,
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
}
