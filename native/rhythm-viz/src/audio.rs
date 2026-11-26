//! Audio capture ring buffer + analysis.
//!
//! PCM arrives from the player's audio sink *before* it is played (ExoPlayer
//! decodes ahead of the AudioTrack). Every chunk is stamped with its media
//! presentation time, so at render time we can read the samples that are
//! audible *right now* (given the player's current position) instead of
//! whatever was decoded most recently.

use realfft::{RealFftPlanner, RealToComplex};
use std::sync::{Arc, Mutex, OnceLock};

pub const WAVE_SAMPLES: usize = 576; // MilkDrop waveform array length
pub const SPECTRUM_BINS: usize = 512; // MilkDrop spectrum length (0..~11kHz)
const FFT_N: usize = 1024;
const RING_SECONDS: usize = 3;

/// Stereo ring of recent PCM (normalised to -1..1) indexed by media time.
pub struct AudioRing {
    l: Vec<f32>,
    r: Vec<f32>,
    cap: usize,
    /// total frames ever written
    written: u64,
    /// media timestamp (µs) of the frame *after* the last written frame
    head_pts_us: i64,
    pub sample_rate: u32,
    has_clock: bool,
}

impl AudioRing {
    fn new(sample_rate: u32) -> Self {
        let cap = (sample_rate as usize * RING_SECONDS).next_power_of_two();
        AudioRing { l: vec![0.0; cap], r: vec![0.0; cap], cap, written: 0, head_pts_us: 0, sample_rate, has_clock: false }
    }

    fn ensure_rate(&mut self, sr: u32) {
        if sr != self.sample_rate && sr > 0 {
            *self = AudioRing::new(sr);
        }
    }

    fn stamp(&mut self, frames: usize, pts_us: i64) {
        if pts_us >= 0 {
            self.has_clock = true;
            self.head_pts_us = pts_us + (frames as i64 * 1_000_000) / self.sample_rate.max(1) as i64;
        } else {
            self.head_pts_us += (frames as i64 * 1_000_000) / self.sample_rate.max(1) as i64;
        }
    }

    pub fn push_i16(&mut self, data: &[i16], channels: usize, sr: u32, pts_us: i64) {
        if channels == 0 {
            return;
        }
        self.ensure_rate(sr);
        let frames = data.len() / channels;
        let mask = self.cap - 1;
        const K: f32 = 1.0 / 32768.0;
        for f in 0..frames {
            let i = (self.written as usize + f) & mask;
            let a = data[f * channels] as f32 * K;
            let b = if channels > 1 { data[f * channels + 1] as f32 * K } else { a };
            self.l[i] = a;
            self.r[i] = b;
        }
        self.written += frames as u64;
        self.stamp(frames, pts_us);
    }

    pub fn push_f32(&mut self, data: &[f32], channels: usize, sr: u32, pts_us: i64) {
        if channels == 0 {
            return;
        }
        self.ensure_rate(sr);
        let frames = data.len() / channels;
        let mask = self.cap - 1;
        for f in 0..frames {
            let i = (self.written as usize + f) & mask;
            let a = data[f * channels];
            let b = if channels > 1 { data[f * channels + 1] } else { a };
            self.l[i] = a;
            self.r[i] = b;
        }
        self.written += frames as u64;
        self.stamp(frames, pts_us);
    }

    /// (frames written, newest pts µs, sample rate, has clock) for diagnostics
    pub fn stats(&self) -> (u64, i64, u32, bool) {
        (self.written, self.head_pts_us, self.sample_rate, self.has_clock)
    }

    pub fn clear(&mut self) {
        self.written = 0;
        self.has_clock = false;
        self.l.iter_mut().for_each(|v| *v = 0.0);
        self.r.iter_mut().for_each(|v| *v = 0.0);
    }

    /// Copy `n` frames ending at media time `at_us` (or at the write head when
    /// no clock is known). `step` decimates (1 = every frame).
    pub fn read(&self, at_us: Option<i64>, n: usize, step: usize, out_l: &mut [f32], out_r: &mut [f32]) {
        let need = (n * step) as u64;
        if self.written < need {
            out_l[..n].iter_mut().for_each(|v| *v = 0.0);
            out_r[..n].iter_mut().for_each(|v| *v = 0.0);
            return;
        }
        let mut end = self.written;
        if let (Some(t), true) = (at_us, self.has_clock) {
            let behind_us = (self.head_pts_us - t).max(0);
            let behind = (behind_us as u128 * self.sample_rate as u128 / 1_000_000) as u64;
            // never read further back than what the ring still holds
            let max_back = (self.cap as u64).saturating_sub(need + 1).min(self.written - need);
            end = self.written - behind.min(max_back);
        }
        let mask = self.cap - 1;
        let start = end - need;
        for k in 0..n {
            let mut a = 0.0;
            let mut b = 0.0;
            for s in 0..step {
                let i = (start as usize + k * step + s) & mask;
                a += self.l[i];
                b += self.r[i];
            }
            let inv = 1.0 / step as f32;
            out_l[k] = a * inv;
            out_r[k] = b * inv;
        }
    }
}

/// Process-wide ring: the audio tap pushes here whether or not a visualizer is open.
pub fn ring() -> &'static Arc<Mutex<AudioRing>> {
    static RING: OnceLock<Arc<Mutex<AudioRing>>> = OnceLock::new();
    RING.get_or_init(|| Arc::new(Mutex::new(AudioRing::new(48_000))))
}

/// Shared FFT helper (Hann/MilkDrop envelope, zero padded to 1024).
pub struct Fft {
    plan: Arc<dyn RealToComplex<f32>>,
    input: Vec<f32>,
    output: Vec<realfft::num_complex::Complex<f32>>,
    scratch: Vec<realfft::num_complex::Complex<f32>>,
    envelope: Vec<f32>,
    equalize: Vec<f32>,
}

impl Fft {
    pub fn new(samples_in: usize) -> Self {
        let mut planner = RealFftPlanner::<f32>::new();
        let plan = planner.plan_fft_forward(FFT_N);
        let input = plan.make_input_vec();
        let output = plan.make_output_vec();
        let scratch = plan.make_scratch_vec();
        let mult = std::f32::consts::TAU / samples_in as f32;
        let envelope = (0..samples_in).map(|i| 0.5 + 0.5 * (i as f32 * mult - std::f32::consts::FRAC_PI_2).sin()).collect();
        let half = SPECTRUM_BINS as f32;
        let equalize = (0..SPECTRUM_BINS).map(|i| -0.02 * ((SPECTRUM_BINS - i) as f32 / half).ln()).collect();
        Fft { plan, input, output, scratch, envelope, equalize }
    }

    /// MilkDrop-style magnitude spectrum (512 bins, equalized) of `wave`.
    pub fn spectrum(&mut self, wave: &[f32], out: &mut [f32], equalize: bool) {
        let n = wave.len().min(self.envelope.len());
        self.input.iter_mut().for_each(|v| *v = 0.0);
        for i in 0..n {
            self.input[i] = wave[i] * self.envelope[i];
        }
        let _ = self.plan.process_with_scratch(&mut self.input, &mut self.output, &mut self.scratch);
        for i in 0..SPECTRUM_BINS.min(out.len()) {
            let c = self.output[i];
            let m = (c.re * c.re + c.im * c.im).sqrt();
            out[i] = if equalize { m * self.equalize[i] } else { m };
        }
    }
}

/// Everything a MilkDrop frame needs from the audio.
#[derive(Clone)]
pub struct AudioFrame {
    /// raw waveform in MilkDrop units (±128 full scale), L / R
    pub wave: [[f32; WAVE_SAMPLES]; 2],
    /// spectrum, L / R
    pub spec: [[f32; SPECTRUM_BINS]; 2],
    pub imm: [f32; 3],
    pub imm_rel: [f32; 3],
    pub avg_rel: [f32; 3],
}

impl Default for AudioFrame {
    fn default() -> Self {
        AudioFrame {
            wave: [[0.0; WAVE_SAMPLES]; 2],
            spec: [[0.0; SPECTRUM_BINS]; 2],
            imm: [0.0; 3],
            imm_rel: [1.0; 3],
            avg_rel: [1.0; 3],
        }
    }
}

/// MilkDrop's bass/mid/treb analysis with its attack/decay rates.
pub struct MilkAnalyzer {
    fft: Fft,
    avg: [f32; 3],
    long_avg: [f32; 3],
    frames: u64,
    tmp_l: Vec<f32>,
    tmp_r: Vec<f32>,
    pub frame: AudioFrame,
}

impl Default for MilkAnalyzer {
    fn default() -> Self {
        Self::new()
    }
}

impl MilkAnalyzer {
    pub fn new() -> Self {
        MilkAnalyzer {
            fft: Fft::new(WAVE_SAMPLES),
            avg: [0.0; 3],
            long_avg: [0.0; 3],
            frames: 0,
            tmp_l: vec![0.0; WAVE_SAMPLES],
            tmp_r: vec![0.0; WAVE_SAMPLES],
            frame: AudioFrame::default(),
        }
    }

    pub fn update(&mut self, at_us: Option<i64>, playing: bool, fps: f32) {
        let f = &mut self.frame;
        if playing {
            let ring = ring().lock().unwrap();
            // waveform at native rate (~12ms); spectrum on a 2x decimated window (~0-11kHz like Winamp)
            let [wl, wr] = &mut f.wave;
            ring.read(at_us, WAVE_SAMPLES, 1, wl, wr);
            ring.read(at_us, WAVE_SAMPLES, 2, &mut self.tmp_l, &mut self.tmp_r);
        } else {
            f.wave.iter_mut().for_each(|w| w.iter_mut().for_each(|v| *v = 0.0));
            self.tmp_l.iter_mut().for_each(|v| *v = 0.0);
            self.tmp_r.iter_mut().for_each(|v| *v = 0.0);
        }
        for ch in 0..2 {
            for v in f.wave[ch].iter_mut() {
                *v *= 128.0;
            }
        }
        for v in self.tmp_l.iter_mut().chain(self.tmp_r.iter_mut()) {
            *v *= 128.0;
        }
        self.fft.spectrum(&self.tmp_l, &mut f.spec[0], true);
        self.fft.spectrum(&self.tmp_r, &mut f.spec[1], true);

        let fps = fps.clamp(5.0, 240.0);
        let adj = |rate: f32| rate.powf(30.0 / fps);
        for i in 0..3 {
            let start = SPECTRUM_BINS * i / 6;
            let end = SPECTRUM_BINS * (i + 1) / 6;
            let imm: f32 = (start..end).map(|j| 0.5 * (f.spec[0][j] + f.spec[1][j])).sum();
            f.imm[i] = imm;
            let rate = adj(if imm > self.avg[i] { 0.2 } else { 0.5 });
            self.avg[i] = self.avg[i] * rate + imm * (1.0 - rate);
            let lrate = adj(if self.frames < 50 { 0.9 } else { 0.992 });
            self.long_avg[i] = self.long_avg[i] * lrate + imm * (1.0 - lrate);
            if self.long_avg[i].abs() < 0.001 {
                f.imm_rel[i] = 1.0;
                f.avg_rel[i] = 1.0;
            } else {
                f.imm_rel[i] = imm / self.long_avg[i];
                f.avg_rel[i] = self.avg[i] / self.long_avg[i];
            }
        }
        self.frames += 1;
    }
}

pub const UI_BANDS: usize = 32;

/// Smoothed, log-spaced 0..1 bands for UI effects (album art pulse, bars),
/// plus overall level and a beat pulse. Cheap enough to call at 60-120Hz.
pub struct UiAnalyzer {
    fft: Fft,
    l: Vec<f32>,
    r: Vec<f32>,
    mono: Vec<f32>,
    spec: Vec<f32>,
    bands: [f32; UI_BANDS],
    peak: [f32; UI_BANDS],
    floor: [f32; UI_BANDS],
    bass_avg: f32,
    beat: f32,
    level: f32,
    edges: [usize; UI_BANDS + 1],
}

impl Default for UiAnalyzer {
    fn default() -> Self {
        Self::new()
    }
}

impl UiAnalyzer {
    pub fn new() -> Self {
        // 2048 frames decimated by 2 -> 1024-sample window, bins 0..512 span 0..sr/4
        let n = 1024;
        let mut edges = [0usize; UI_BANDS + 1];
        // log spacing from bin 1 (~23Hz @48k/2) to bin 480
        for (i, e) in edges.iter_mut().enumerate() {
            let t = i as f32 / UI_BANDS as f32;
            *e = (1.0 * (480.0f32).powf(t)).round() as usize;
        }
        for i in 1..=UI_BANDS {
            if edges[i] <= edges[i - 1] {
                edges[i] = edges[i - 1] + 1;
            }
        }
        UiAnalyzer {
            fft: Fft::new(n),
            l: vec![0.0; n],
            r: vec![0.0; n],
            mono: vec![0.0; n],
            spec: vec![0.0; SPECTRUM_BINS],
            bands: [0.0; UI_BANDS],
            peak: [0.05; UI_BANDS],
            floor: [0.0; UI_BANDS],
            bass_avg: 0.0,
            beat: 0.0,
            level: 0.0,
            edges,
        }
    }

    /// Fills `out` with: [0..32) bands, [32] level, [33] bass, [34] mid, [35] treble, [36] beat pulse.
    pub fn update(&mut self, at_us: Option<i64>, playing: bool, dt: f32, out: &mut [f32]) {
        let n = self.l.len();
        if playing {
            ring().lock().unwrap().read(at_us, n, 2, &mut self.l, &mut self.r);
        } else {
            self.l.iter_mut().for_each(|v| *v = 0.0);
            self.r.iter_mut().for_each(|v| *v = 0.0);
        }
        let mut sq = 0.0;
        for i in 0..n {
            let m = 0.5 * (self.l[i] + self.r[i]);
            self.mono[i] = m;
            sq += m * m;
        }
        let rms = (sq / n as f32).sqrt();
        self.fft.spectrum(&self.mono, &mut self.spec, false);

        let dt = dt.clamp(0.001, 0.1);
        let attack = 1.0 - (-dt / 0.03).exp();
        let release = 1.0 - (-dt / 0.25).exp();
        for b in 0..UI_BANDS {
            let (s, e) = (self.edges[b], self.edges[b + 1].min(SPECTRUM_BINS));
            let mut m = 0.0f32;
            for j in s..e.max(s + 1) {
                m = m.max(self.spec[j.min(SPECTRUM_BINS - 1)]);
            }
            // dB scale, then normalise between a slow per-band floor (the band's recent
            // average) and a decaying peak: sustained sound settles low, hits jump high
            let db = 20.0 * (m + 1e-6).log10();
            let v = ((db + 10.0) / 60.0).clamp(0.0, 1.0);
            self.floor[b] += (v - self.floor[b]) * (1.0 - (-dt / 1.5).exp());
            let floor = self.floor[b] * 0.85;
            self.peak[b] = (self.peak[b] * (-dt / 2.5).exp()).max(v).max(floor + 0.12);
            let target = ((v - floor) / (self.peak[b] - floor)).clamp(0.0, 1.0);
            let k = if target > self.bands[b] { attack } else { release };
            self.bands[b] += (target - self.bands[b]) * k;
        }
        let avg = |a: usize, b: usize, bands: &[f32]| bands[a..b].iter().sum::<f32>() / (b - a) as f32;
        let bass = avg(0, 8, &self.bands);
        let mid = avg(8, 20, &self.bands);
        let treb = avg(20, UI_BANDS, &self.bands);
        // beat: bass rising well above its running average
        self.bass_avg += (bass - self.bass_avg) * (1.0 - (-dt / 0.4).exp());
        if bass > self.bass_avg * 1.25 + 0.06 && bass > 0.25 {
            self.beat = self.beat.max(((bass - self.bass_avg) * 2.5).clamp(0.0, 1.0));
        }
        self.beat *= (-dt / 0.18).exp();
        let lvl = (rms * 4.0).clamp(0.0, 1.0);
        let lk = if lvl > self.level { attack } else { release };
        self.level += (lvl - self.level) * lk;

        let m = out.len().min(UI_BANDS);
        out[..m].copy_from_slice(&self.bands[..m]);
        let extra = [self.level, bass, mid, treb, self.beat];
        for (i, v) in extra.iter().enumerate() {
            if UI_BANDS + i < out.len() {
                out[UI_BANDS + i] = *v;
            }
        }
    }
}

pub fn ui_analyzer() -> &'static Mutex<UiAnalyzer> {
    static UI: OnceLock<Mutex<UiAnalyzer>> = OnceLock::new();
    UI.get_or_init(|| Mutex::new(UiAnalyzer::new()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ring_reads_at_media_time() {
        let mut r = AudioRing::new(1000);
        // 1000 frames per second; write 2000 frames where L = frame index
        let data: Vec<f32> = (0..2000).flat_map(|i| [i as f32, 0.0]).collect();
        r.push_f32(&data, 2, 1000, 0);
        let mut l = vec![0.0; 10];
        let mut rr = vec![0.0; 10];
        // at t=1.0s we should get frames 990..1000
        r.read(Some(1_000_000), 10, 1, &mut l, &mut rr);
        assert_eq!(l[0], 990.0);
        assert_eq!(l[9], 999.0);
    }

    #[test]
    fn analyzer_reacts_to_bass() {
        let mut a = MilkAnalyzer::new();
        {
            let mut r = ring().lock().unwrap();
            r.clear();
            let sr = 44100;
            let data: Vec<f32> = (0..sr).flat_map(|i| {
                let v = (i as f32 * 100.0 * std::f32::consts::TAU / sr as f32).sin() * 0.8;
                [v, v]
            }).collect();
            r.push_f32(&data, 2, sr as u32, -1);
        }
        a.update(None, true, 60.0);
        assert!(a.frame.imm[0] > a.frame.imm[2], "bass {:?}", a.frame.imm);
    }
}
