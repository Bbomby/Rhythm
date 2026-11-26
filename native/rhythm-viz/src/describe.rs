//! Preset descriptors for the scene seeder: a cheap, headless "what does this preset
//! look like" summary. The preset runs for a couple of seconds of synthetic music
//! (no GPU), and its per-frame motion and colour variables are measured.

use crate::audio::AudioFrame;
use crate::engine::{Engine, EngineConfig};
use crate::preset;

/// All values are 0..1 except `hue` (0..360).
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Descriptor {
    /// how much the picture moves (zoom, rotation, warp, translation)
    pub motion: f32,
    /// how much the motion changes with the beat
    pub react: f32,
    /// visual density: custom waves/shapes, shaders, code size
    pub busy: f32,
    /// rough overall brightness
    pub bright: f32,
    /// dominant hue of the preset's own colours (waves, borders, motion vectors)
    pub hue: f32,
    pub sat: f32,
}

impl Descriptor {
    pub fn to_array(&self) -> [f32; 6] {
        [self.motion, self.react, self.busy, self.bright, self.hue, self.sat]
    }

    /// Tab-separated, for descriptor index files.
    pub fn to_tsv(&self) -> String {
        format!("{:.3}\t{:.3}\t{:.3}\t{:.3}\t{:.0}\t{:.3}", self.motion, self.react, self.busy, self.bright, self.hue, self.sat)
    }
}

const FRAMES: usize = 72;
const FPS: f64 = 30.0;

/// Synthetic audio for frame `i`: a 128 BPM kick on bass, offbeat hats on treble.
fn audio_at(i: usize) -> AudioFrame {
    let t = i as f32 / FPS as f32;
    let beat = (t * 128.0 / 60.0).fract();
    let kick = (-beat * 9.0).exp();
    let hat = (-((beat + 0.5).fract()) * 14.0).exp();
    let mut a = AudioFrame::default();
    a.imm_rel = [0.6 + 1.6 * kick, 0.9 + 0.3 * (t * 1.3).sin().abs(), 0.7 + 1.0 * hat];
    a.avg_rel = [1.0 + 0.4 * kick, 1.0, 1.0 + 0.3 * hat];
    a.imm = [a.imm_rel[0] * 0.5, a.imm_rel[1] * 0.3, a.imm_rel[2] * 0.2];
    for ch in a.wave.iter_mut() {
        for (k, w) in ch.iter_mut().enumerate() {
            *w = 60.0 * kick * ((k as f32) * 0.05 + t * 7.0).sin() + 15.0 * hat * ((k as f32) * 0.9).sin();
        }
    }
    a
}

fn rgb_to_hue_sat(r: f32, g: f32, b: f32) -> (f32, f32) {
    let mx = r.max(g).max(b);
    let mn = r.min(g).min(b);
    if mx <= 1e-4 {
        return (0.0, 0.0);
    }
    let d = mx - mn;
    let sat = d / mx;
    if d <= 1e-4 {
        return (0.0, 0.0);
    }
    let h = if mx == r {
        ((g - b) / d).rem_euclid(6.0)
    } else if mx == g {
        (b - r) / d + 2.0
    } else {
        (r - g) / d + 4.0
    };
    (h * 60.0, sat)
}

/// Describe a preset from its `.milk` text. `None` when it has no runnable code.
pub fn describe(name: &str, text: &str) -> Option<Descriptor> {
    let p = preset::parse(name, text);
    let has_pp = !p.per_pixel.trim().is_empty();
    let has_comp = !p.comp_shader.trim().is_empty();
    let mut e = Engine::new(EngineConfig { mesh_w: 16, mesh_h: 12 });
    e.load(p);
    e.current.as_ref()?;
    let mut motion = Vec::with_capacity(FRAMES);
    let (mut cr, mut cg, mut cb, mut cw) = (0f32, 0f32, 0f32, 0f32);
    let mut bright = 0f32;
    let mut counts = (0, 0);
    for i in 0..FRAMES {
        let a = audio_at(i);
        e.step_with(1.0 / FPS, None, true, 256, 192, Some(&a));
        let rt = e.current.as_ref()?;
        let v = |n: &str| {
            let x = rt.pf_var(n) as f32;
            if x.is_finite() { x } else { 0.0 }
        };
        let m = (v("zoom") - 1.0).abs() * 5.0
            + v("rot").abs() * 3.0
            + v("warp").abs() * 0.08
            + (v("dx").abs() + v("dy").abs()) * 10.0
            + ((v("sx") - 1.0).abs() + (v("sy") - 1.0).abs()) * 5.0;
        motion.push(m.min(6.0));
        // colour sources weighted by how visible they are
        let mut add = |r: f32, g: f32, b: f32, w: f32| {
            let w = w.clamp(0.0, 4.0);
            cr += r.clamp(0.0, 1.0) * w;
            cg += g.clamp(0.0, 1.0) * w;
            cb += b.clamp(0.0, 1.0) * w;
            cw += w;
        };
        add(v("wave_r"), v("wave_g"), v("wave_b"), v("wave_a") * 1.5);
        add(v("ob_r"), v("ob_g"), v("ob_b"), v("ob_a") * v("ob_size") * 25.0);
        add(v("ib_r"), v("ib_g"), v("ib_b"), v("ib_a") * v("ib_size") * 25.0);
        add(v("mv_r"), v("mv_g"), v("mv_b"), v("mv_a") * 0.6);
        let b = 0.25 + v("wave_a").clamp(0.0, 1.0) * 0.25 + (v("gamma") - 1.0).clamp(0.0, 3.0) * 0.08 + v("echo_alpha").clamp(0.0, 1.0) * 0.15
            + v("brighten") * 0.15
            - v("darken") * 0.15
            - (0.96 - v("decay").clamp(0.0, 1.0)).max(0.0) * 1.5;
        bright += b;
        counts = rt.enabled_counts();
    }
    let n = motion.len().max(1) as f32;
    // music that drives per-pixel code, shapes, waves or shaders (not visible in per-frame motion)
    let audio_refs = text
        .lines()
        .filter(|l| !l.trim_start().to_ascii_lowercase().starts_with("per_frame_"))
        .map(|l| {
            let l = l.to_ascii_lowercase();
            l.matches("bass").count() + l.matches("mid").count() + l.matches("treb").count()
        })
        .sum::<usize>() as f32;
    let audio_refs = (audio_refs * 0.04).min(0.45);
    let mean = motion.iter().sum::<f32>() / n;
    // reactivity: how much the motion moves frame to frame relative to its size
    let jitter = motion.windows(2).map(|w| (w[1] - w[0]).abs()).sum::<f32>() / (n - 1.0).max(1.0);
    let (r, g, b) = if cw > 0.0 { (cr / cw, cg / cw, cb / cw) } else { (0.5, 0.5, 0.5) };
    let (hue, sat) = rgb_to_hue_sat(r, g, b);
    // curves chosen so a large real-world collection spreads over 0..1 (see milkdesc --limit)
    let busy = (counts.0 + counts.1) as f32 / 8.0 * 0.55 + (text.len() as f32 / 40000.0).min(0.3) + if has_comp { 0.12 } else { 0.0 } + if has_pp { 0.05 } else { 0.0 };
    Some(Descriptor {
        motion: ((mean / 6.0).sqrt() + if has_pp { 0.05 } else { 0.0 }).clamp(0.0, 1.0),
        react: ((jitter * 30.0).sqrt() + audio_refs).clamp(0.0, 1.0),
        busy: busy.clamp(0.0, 1.0),
        bright: (bright / n).clamp(0.0, 1.0),
        hue,
        sat: sat.clamp(0.0, 1.0),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn spinning_preset_moves_more_than_static() {
        let still = "[preset00]\nzoom=1.0\nrot=0\nwarp=0\nwave_r=1\nwave_g=0\nwave_b=0\n";
        let spin = "[preset00]\nzoom=1.0\nwarp=0\nper_frame_1=rot = 0.2*bass; zoom = 1 + 0.05*bass;\nwave_r=0\nwave_g=0\nwave_b=1\n";
        let a = describe("still", still).unwrap();
        let b = describe("spin", spin).unwrap();
        assert!(b.motion > a.motion + 0.1, "{a:?} {b:?}");
        assert!(b.react > a.react, "{a:?} {b:?}");
        assert!((a.hue - 0.0).abs() < 1.0 || (a.hue - 360.0).abs() < 1.0, "red hue {a:?}");
        assert!((b.hue - 240.0).abs() < 1.0, "blue hue {b:?}");
    }
}
