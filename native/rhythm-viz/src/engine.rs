//! CPU side of the MilkDrop pipeline: runs the preset's equations each frame
//! and produces a renderer-agnostic `FrameOut` (warp mesh UVs, draw batches,
//! shader uniforms). Mirrors MilkDrop 2's `RenderFrame` ordering.

use crate::audio::{AudioFrame, MilkAnalyzer, SPECTRUM_BINS, WAVE_SAMPLES};
use crate::eel::{self, Context, Globals, Program};
use crate::hlsl::{self, ShaderKind, Translated};
use crate::preset::{Preset, MAX_SHAPES, MAX_WAVES};

const NUM_Q: usize = 32;
const NUM_T: usize = 8;
const NUM_WAVEFORM_SAMPLES: usize = 480;

#[derive(Clone, Copy, Default, Debug)]
pub struct Vert {
    pub x: f32,
    pub y: f32,
    pub u: f32,
    pub v: f32,
    pub r: f32,
    pub g: f32,
    pub b: f32,
    pub a: f32,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Prim {
    TriFan,
    LineStrip,
    Lines,
    Points,
}

#[derive(Clone, Debug)]
pub struct Batch {
    pub prim: Prim,
    pub additive: bool,
    /// sample the previous frame (textured custom shapes)
    pub textured: bool,
    /// MilkDrop "thick": redraw offset by 1 texel in 3 directions
    pub thick: bool,
    pub point_size: f32,
    pub verts: Vec<Vert>,
}

#[derive(Clone, Default)]
pub struct Uniforms {
    pub c: [[f32; 4]; 14],
    pub q: [f32; NUM_Q],
    pub rand_frame: [f32; 4],
    pub rand_preset: [f32; 4],
    /// 24 HLSL float4x3 matrices stored column-major as GLSL mat3x4 (12 floats)
    pub rot: [[f32; 12]; 24],
    pub aspect: [f32; 2],
}

#[derive(Clone, Default)]
pub struct FrameOut {
    pub grid_w: usize,
    pub grid_h: usize,
    /// draw positions (D-space) of the warp mesh, xy pairs, row-major (grid_h+1)*(grid_w+1)
    pub mesh_pos: Vec<f32>,
    /// warped texcoords, same layout
    pub mesh_uv: Vec<f32>,
    /// original texcoords, same layout
    pub mesh_uv_orig: Vec<f32>,
    pub decay: f32,
    pub wrap: bool,
    pub pre_draws: Vec<Batch>,
    pub draws: Vec<Batch>,
    pub uniforms: Uniforms,
    pub hue_corners: [[f32; 3]; 4],
    pub blur_min: [f32; 3],
    pub blur_max: [f32; 3],
    pub blur1_edge_darken: f32,
    /// MD1 composite: echo alpha, 1/zoom, orient x, orient y
    pub echo: [f32; 4],
    /// gamma, hue-shader amount, decay, unused
    pub md1: [f32; 4],
    /// brighten, darken, solarize, invert
    pub md1f: [f32; 4],
    /// bumps whenever a new preset is loaded (renderer rebuilds programs)
    pub generation: u64,
}

/// Variable slots in the main per-frame context.
#[derive(Default, Clone)]
struct PfSlots {
    names: Vec<(&'static str, u32)>,
    q: [u32; NUM_Q],
}

impl PfSlots {
    fn get(&self, n: &str) -> u32 {
        self.names.iter().find(|(k, _)| *k == n).map(|(_, s)| *s).expect(n)
    }
}

const PF_VARS: &[&str] = &[
    "zoom", "zoomexp", "rot", "warp", "cx", "cy", "dx", "dy", "sx", "sy", "time", "fps", "bass", "mid", "treb",
    "bass_att", "mid_att", "treb_att", "vol", "vol_att", "frame", "progress", "decay", "wave_a", "wave_r", "wave_g",
    "wave_b", "wave_x", "wave_y", "wave_mystery", "wave_mode", "ob_size", "ob_r", "ob_g", "ob_b", "ob_a", "ib_size",
    "ib_r", "ib_g", "ib_b", "ib_a", "mv_x", "mv_y", "mv_dx", "mv_dy", "mv_l", "mv_r", "mv_g", "mv_b", "mv_a",
    "echo_zoom", "echo_alpha", "echo_orient", "wave_usedots", "wave_thick", "wave_additive", "wave_brighten",
    "darken_center", "gamma", "wrap", "invert", "brighten", "darken", "solarize", "meshx", "meshy", "pixelsx",
    "pixelsy", "aspectx", "aspecty", "blur1_min", "blur2_min", "blur3_min", "blur1_max", "blur2_max", "blur3_max",
    "blur1_edge_darken", "monitor",
];

const PV_VARS: &[&str] = &[
    "x", "y", "rad", "ang", "zoom", "zoomexp", "rot", "warp", "cx", "cy", "dx", "dy", "sx", "sy", "time", "fps",
    "frame", "progress", "bass", "mid", "treb", "bass_att", "mid_att", "treb_att", "vol", "vol_att", "meshx", "meshy",
    "pixelsx", "pixelsy", "aspectx", "aspecty",
];

fn slots(ctx: &mut Context, names: &[&'static str]) -> Vec<(&'static str, u32)> {
    names.iter().map(|n| (*n, ctx.slot(n))).collect()
}

fn qslots(ctx: &mut Context, prefix: &str, n: usize) -> Vec<u32> {
    (1..=n).map(|i| ctx.slot(&format!("{prefix}{i}"))).collect()
}

struct WaveRt {
    enabled: bool,
    def: crate::preset::WaveDef,
    pf: Context,
    pp: Context,
    init: Program,
    per_frame: Program,
    per_point: Program,
    t_after_init: [f64; NUM_T],
    pf_q: Vec<u32>,
    pf_t: Vec<u32>,
    pp_q: Vec<u32>,
    pp_t: Vec<u32>,
    pf_s: Vec<(&'static str, u32)>,
    pp_s: Vec<(&'static str, u32)>,
}

struct ShapeRt {
    enabled: bool,
    def: crate::preset::ShapeDef,
    pf: Context,
    init: Program,
    per_frame: Program,
    t_after_init: [f64; NUM_T],
    q: Vec<u32>,
    t: Vec<u32>,
    s: Vec<(&'static str, u32)>,
}

fn sget(s: &[(&'static str, u32)], n: &str) -> u32 {
    s.iter().find(|(k, _)| *k == n).map(|(_, v)| *v).expect(n)
}

const WAVE_PF: &[&str] = &[
    "time", "fps", "frame", "progress", "bass", "mid", "treb", "bass_att", "mid_att", "treb_att", "vol", "vol_att",
    "r", "g", "b", "a", "samples",
];
const WAVE_PP: &[&str] = &[
    "time", "fps", "frame", "progress", "bass", "mid", "treb", "bass_att", "mid_att", "treb_att", "vol", "vol_att",
    "sample", "value1", "value2", "x", "y", "r", "g", "b", "a",
];
const SHAPE_PF: &[&str] = &[
    "time", "fps", "frame", "progress", "bass", "mid", "treb", "bass_att", "mid_att", "treb_att", "vol", "vol_att",
    "x", "y", "rad", "ang", "tex_zoom", "tex_ang", "sides", "additive", "textured", "instances", "num_inst",
    "instance", "thick", "r", "g", "b", "a", "r2", "g2", "b2", "a2", "border_r", "border_g", "border_b", "border_a",
];

/// A loaded, compiled preset.
pub struct PresetRt {
    pub preset: Preset,
    pf: Context,
    pv: Context,
    pf_s: PfSlots,
    pv_s: Vec<(&'static str, u32)>,
    pv_q: Vec<u32>,
    init: Program,
    per_frame: Program,
    per_pixel: Program,
    q_after_init: [f64; NUM_Q],
    monitor_after_init: f64,
    waves: Vec<WaveRt>,
    shapes: Vec<ShapeRt>,
    pub warp: Translated,
    pub comp: Translated,
    /// true when `warp`/`comp` came from the preset (MilkDrop 2), false when generated defaults
    pub warp_is_custom: bool,
    pub comp_is_custom: bool,
    pub warnings: Vec<String>,
    param_slots: Vec<(u32, f64)>,
    rand_preset: [f32; 4],
    rot_base: [[f32; 3]; 20],
    rot_speed: [[f32; 3]; 20],
    rot_xlate: [[f32; 3]; 20],
    started: bool,
    start_time: f64,
}

fn compile_or_warn(src: &str, ctx: &mut Context, what: &str, warnings: &mut Vec<String>) -> Program {
    match eel::compile(src, ctx) {
        Ok(p) => p,
        Err(e) => {
            warnings.push(format!("{what}: {e}"));
            // MilkDrop drops the whole block on error; try line-by-line to salvage what we can
            let mut ok = String::new();
            for line in src.split(['\n', ';']) {
                let mut scratch = ctx.clone();
                if eel::compile(line, &mut scratch).is_ok() {
                    ok.push_str(line);
                    ok.push(';');
                }
            }
            eel::compile(&ok, ctx).unwrap_or_default()
        }
    }
}

struct Lcg(u64);
impl Lcg {
    fn next(&mut self) -> f32 {
        self.0 = self.0.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
        ((self.0 >> 40) as f32) / ((1u64 << 24) as f32)
    }
}

impl PresetRt {
    pub fn new(preset: Preset, seed: u64) -> PresetRt {
        let mut warnings = Vec::new();
        let mut pf = Context::new();
        let mut pf_s = PfSlots { names: slots(&mut pf, PF_VARS), q: [0; NUM_Q] };
        for (i, s) in qslots(&mut pf, "q", NUM_Q).into_iter().enumerate() {
            pf_s.q[i] = s;
        }
        let mut pv = Context::new();
        let pv_s = slots(&mut pv, PV_VARS);
        let pv_q = qslots(&mut pv, "q", NUM_Q);

        let init = compile_or_warn(&preset.per_frame_init, &mut pf, "per_frame_init", &mut warnings);
        let per_frame = compile_or_warn(&preset.per_frame, &mut pf, "per_frame", &mut warnings);
        let per_pixel = compile_or_warn(&preset.per_pixel, &mut pv, "per_pixel", &mut warnings);

        let mut waves = Vec::new();
        for (i, w) in preset.waves.iter().enumerate().take(MAX_WAVES) {
            let mut wpf = Context::new();
            let pf_s = slots(&mut wpf, WAVE_PF);
            let pf_q = qslots(&mut wpf, "q", NUM_Q);
            let pf_t = qslots(&mut wpf, "t", NUM_T);
            let mut wpp = Context::new();
            let pp_s = slots(&mut wpp, WAVE_PP);
            let pp_q = qslots(&mut wpp, "q", NUM_Q);
            let pp_t = qslots(&mut wpp, "t", NUM_T);
            let winit = compile_or_warn(&w.init, &mut wpf, &format!("wave{i}_init"), &mut warnings);
            let wpfp = compile_or_warn(&w.per_frame, &mut wpf, &format!("wave{i}_per_frame"), &mut warnings);
            let wppp = compile_or_warn(&w.per_point, &mut wpp, &format!("wave{i}_per_point"), &mut warnings);
            waves.push(WaveRt {
                enabled: w.enabled,
                def: w.clone(),
                pf: wpf,
                pp: wpp,
                init: winit,
                per_frame: wpfp,
                per_point: wppp,
                t_after_init: [0.0; NUM_T],
                pf_q,
                pf_t,
                pp_q,
                pp_t,
                pf_s,
                pp_s,
            });
        }
        let mut shapes = Vec::new();
        for (i, s) in preset.shapes.iter().enumerate().take(MAX_SHAPES) {
            let mut c = Context::new();
            let ss = slots(&mut c, SHAPE_PF);
            let q = qslots(&mut c, "q", NUM_Q);
            let t = qslots(&mut c, "t", NUM_T);
            let sinit = compile_or_warn(&s.init, &mut c, &format!("shape{i}_init"), &mut warnings);
            let spf = compile_or_warn(&s.per_frame, &mut c, &format!("shape{i}_per_frame"), &mut warnings);
            shapes.push(ShapeRt { enabled: s.enabled, def: s.clone(), pf: c, init: sinit, per_frame: spf, t_after_init: [0.0; NUM_T], q, t, s: ss });
        }

        // shaders
        let p = &preset;
        let gen_warp = hlsl::default_warp;
        let gen_comp = hlsl::default_comp;
        let (warp, warp_is_custom) = if p.warp_ps_version > 0 && p.warp_shader.contains("shader_body") {
            match hlsl::translate(&p.warp_shader, ShaderKind::Warp) {
                Ok(t) => (t, true),
                Err(e) => {
                    warnings.push(format!("warp shader: {e}"));
                    (hlsl::translate(&gen_warp(), ShaderKind::Warp).unwrap(), false)
                }
            }
        } else {
            (hlsl::translate(&gen_warp(), ShaderKind::Warp).unwrap(), false)
        };
        let (comp, comp_is_custom) = if p.comp_ps_version > 0 && p.comp_shader.contains("shader_body") {
            match hlsl::translate(&p.comp_shader, ShaderKind::Comp) {
                Ok(t) => (t, true),
                Err(e) => {
                    warnings.push(format!("comp shader: {e}"));
                    (hlsl::translate(&gen_comp(), ShaderKind::Comp).unwrap(), false)
                }
            }
        } else {
            (hlsl::translate(&gen_comp(), ShaderKind::Comp).unwrap(), false)
        };

        let param_slots: Vec<(u32, f64)> =
            preset.params.iter().filter(|(n, _)| !n.starts_with('_')).map(|(n, v)| (pf.slot(n), *v)).collect();
        let mut rng = Lcg(seed ^ 0xA5A5_5A5A_1234_5678);
        let rand_preset = [rng.next(), rng.next(), rng.next(), rng.next()];
        let mut rot_base = [[0.0; 3]; 20];
        let mut rot_speed = [[0.0; 3]; 20];
        let mut rot_xlate = [[0.0; 3]; 20];
        for i in 0..20 {
            let speed_scale = [0.0, 0.05, 0.2, 0.8, 3.0][i / 4];
            for k in 0..3 {
                rot_base[i][k] = rng.next() * 6.28;
                rot_speed[i][k] = (rng.next() * 2.0 - 1.0) * speed_scale;
                rot_xlate[i][k] = (rng.next() * 2.0 - 1.0) * 0.5;
            }
        }

        PresetRt {
            preset,
            pf,
            pv,
            pf_s,
            pv_s,
            pv_q,
            init,
            per_frame,
            per_pixel,
            q_after_init: [0.0; NUM_Q],
            monitor_after_init: 0.0,
            waves,
            shapes,
            warp,
            comp,
            warp_is_custom,
            comp_is_custom,
            warnings,
            param_slots,
            rand_preset,
            rot_base,
            rot_speed,
            rot_xlate,
            started: false,
            start_time: 0.0,
        }
    }

    /// Replace a shader that failed to compile on the GPU with the generated default.
    /// Current value of a per-frame variable (after the last frame ran).
    pub fn pf_var(&self, name: &str) -> f64 {
        self.pf_s.names.iter().find(|(k, _)| *k == name).map(|(_, s)| self.pf.get_slot(*s)).unwrap_or(0.0)
    }

    /// Enabled custom waves and shapes.
    pub fn enabled_counts(&self) -> (usize, usize) {
        (self.waves.iter().filter(|w| w.enabled).count(), self.shapes.iter().filter(|s| s.enabled).count())
    }

    pub fn fall_back_shader(&mut self, kind: ShaderKind) {
        match kind {
            ShaderKind::Warp => {
                self.warp = hlsl::translate(&hlsl::default_warp(), kind).unwrap();
                self.warp_is_custom = false;
            }
            ShaderKind::Comp => {
                self.comp = hlsl::translate(&hlsl::default_comp(), kind).unwrap();
                self.comp_is_custom = false;
            }
        }
    }
}

/// Engine settings that come from the host app.
#[derive(Clone, Copy)]
pub struct EngineConfig {
    pub mesh_w: usize,
    pub mesh_h: usize,
}

impl Default for EngineConfig {
    fn default() -> Self {
        EngineConfig { mesh_w: 32, mesh_h: 24 }
    }
}

pub struct Engine {
    pub cfg: EngineConfig,
    pub analyzer: MilkAnalyzer,
    pub globals: Globals,
    pub current: Option<PresetRt>,
    pub time: f64,
    pub frame: u64,
    pub fps: f32,
    pub out: FrameOut,
    tex_w: usize,
    tex_h: usize,
    rng: Lcg,
    vert_rad: Vec<f32>,
    vert_ang: Vec<f32>,
    vert_x: Vec<f32>,
    vert_y: Vec<f32>,
    wave_smoothed: [[f32; WAVE_SAMPLES]; 2],
    preset_duration: f64,
    preset_start: f64,
    seed: u64,
}

fn d(v: f64) -> f32 {
    if v.is_finite() {
        v as f32
    } else {
        0.0
    }
}

impl Engine {
    pub fn new(cfg: EngineConfig) -> Engine {
        Engine {
            cfg,
            analyzer: MilkAnalyzer::new(),
            globals: Globals::default(),
            current: None,
            time: 0.0,
            frame: 0,
            fps: 60.0,
            out: FrameOut::default(),
            tex_w: 0,
            tex_h: 0,
            rng: Lcg(0x1234_5678),
            vert_rad: Vec::new(),
            vert_ang: Vec::new(),
            vert_x: Vec::new(),
            vert_y: Vec::new(),
            wave_smoothed: [[0.0; WAVE_SAMPLES]; 2],
            preset_duration: 30.0,
            preset_start: 0.0,
            seed: 1,
        }
    }

    pub fn set_preset_duration(&mut self, secs: f64) {
        self.preset_duration = secs.max(1.0);
    }

    /// Compile and switch to `preset`. Returns warnings (non-fatal).
    pub fn load(&mut self, preset: Preset) -> Vec<String> {
        self.seed = self.seed.wrapping_mul(0x5851_F42D_4C95_7F2D).wrapping_add(self.frame + 7);
        let rt = PresetRt::new(preset, self.seed);
        let w = rt.warnings.clone();
        self.current = Some(rt);
        self.preset_start = self.time;
        self.out.generation += 1;
        // EEL2 globals (regNN / gmegabuf) are shared across presets like in MilkDrop
        w
    }

    fn setup_grid(&mut self, tw: usize, th: usize) {
        let (gw, gh) = if th > tw { (self.cfg.mesh_h, self.cfg.mesh_w) } else { (self.cfg.mesh_w, self.cfg.mesh_h) };
        if self.tex_w == tw && self.tex_h == th && self.out.grid_w == gw && self.out.grid_h == gh && !self.vert_x.is_empty() {
            return;
        }
        self.tex_w = tw;
        self.tex_h = th;
        let (ax, ay) = aspect(tw, th);
        let n = (gw + 1) * (gh + 1);
        self.out.grid_w = gw;
        self.out.grid_h = gh;
        self.vert_x.clear();
        self.vert_y.clear();
        self.vert_rad.clear();
        self.vert_ang.clear();
        self.out.mesh_pos = Vec::with_capacity(n * 2);
        self.out.mesh_uv_orig = Vec::with_capacity(n * 2);
        for y in 0..=gh {
            for x in 0..=gw {
                let vx = x as f32 / gw as f32 * 2.0 - 1.0;
                let vy = y as f32 / gh as f32 * 2.0 - 1.0;
                self.vert_x.push(vx);
                self.vert_y.push(vy);
                self.vert_rad.push((vx * vx * ax * ax + vy * vy * ay * ay).sqrt());
                self.vert_ang.push(if y == gh / 2 && x == gw / 2 { 0.0 } else { (vy * ay).atan2(vx * ax) });
                self.out.mesh_pos.extend_from_slice(&[vx, -vy]);
                self.out.mesh_uv_orig.extend_from_slice(&[vx * 0.5 + 0.5, -vy * 0.5 + 0.5]);
            }
        }
        self.out.mesh_uv = self.out.mesh_uv_orig.clone();
    }

    /// Advance one frame. `at_us` is the player's current media position (for A/V sync).
    pub fn step(&mut self, dt: f64, at_us: Option<i64>, playing: bool, tex_w: usize, tex_h: usize) {
        self.step_with(dt, at_us, playing, tex_w, tex_h, None);
    }

    /// Like [`step`], but layers can share one analysed [`AudioFrame`] instead of each running the FFT.
    pub fn step_with(&mut self, dt: f64, at_us: Option<i64>, playing: bool, tex_w: usize, tex_h: usize, audio: Option<&AudioFrame>) {
        let dt = dt.clamp(0.0005, 0.25);
        self.time += dt;
        let inst_fps = (1.0 / dt) as f32;
        self.fps = if self.frame < 2 { inst_fps } else { self.fps * 0.93 + inst_fps * 0.07 };
        match audio {
            Some(a) => self.analyzer.frame = a.clone(),
            None => self.analyzer.update(at_us, playing, self.fps),
        }
        self.setup_grid(tex_w.max(16), tex_h.max(16));
        self.out.pre_draws.clear();
        self.out.draws.clear();

        let Some(mut rt) = self.current.take() else {
            self.frame += 1;
            return;
        };
        self.run_frame(&mut rt);
        self.current = Some(rt);
        self.frame += 1;
    }

    fn run_frame(&mut self, rt: &mut PresetRt) {
        let a: AudioFrame = self.analyzer.frame.clone();
        let (ax, ay) = aspect(self.tex_w, self.tex_h);
        let (iax, iay) = (1.0 / ax, 1.0 / ay);
        let warp_anim_speed = rt.preset.param("_warp_anim_speed");
        let warp_scale = rt.preset.param("_warp_scale");
        let shader_amt = (rt.preset.param("_shader") as f32).clamp(0.0, 1.0);
        let g = &mut self.globals;
        let time = if rt.started { self.time - rt.start_time } else { 0.0 };
        let progress = ((self.time - self.preset_start) / self.preset_duration).clamp(0.0, 1.0);
        let bass = a.imm_rel[0] as f64;
        let mid = a.imm_rel[1] as f64;
        let treb = a.imm_rel[2] as f64;
        let bass_att = a.avg_rel[0] as f64;
        let mid_att = a.avg_rel[1] as f64;
        let treb_att = a.avg_rel[2] as f64;
        let vol = (bass + mid + treb) / 3.0;
        let vol_att = (bass_att + mid_att + treb_att) / 3.0;

        // ---- per-frame variables (reset to preset values every frame)
        {
            let s = &rt.pf_s;
            let c = &mut rt.pf;
            for &(slot, v) in &rt.param_slots {
                c.set_slot(slot, v);
            }
            let set = |c: &mut Context, n: &str, v: f64| c.set_slot(s.get(n), v);
            set(c, "time", time);
            set(c, "fps", self.fps as f64);
            set(c, "frame", self.frame as f64);
            set(c, "progress", progress);
            set(c, "bass", bass);
            set(c, "mid", mid);
            set(c, "treb", treb);
            set(c, "bass_att", bass_att);
            set(c, "mid_att", mid_att);
            set(c, "treb_att", treb_att);
            set(c, "vol", vol);
            set(c, "vol_att", vol_att);
            set(c, "meshx", self.out.grid_w as f64);
            set(c, "meshy", self.out.grid_h as f64);
            set(c, "pixelsx", self.tex_w as f64);
            set(c, "pixelsy", self.tex_h as f64);
            set(c, "aspectx", iax as f64);
            set(c, "aspecty", iay as f64);
        }
        if !rt.started {
            // per_frame_init runs once, after the base values are loaded
            rt.init.run(&mut rt.pf, g);
            for i in 0..NUM_Q {
                rt.q_after_init[i] = rt.pf.get_slot(rt.pf_s.q[i]);
            }
            rt.monitor_after_init = rt.pf.get_slot(rt.pf_s.get("monitor"));
            for w in rt.waves.iter_mut() {
                for i in 0..NUM_Q {
                    w.pf.set_slot(w.pf_q[i], rt.q_after_init[i]);
                }
                w.init.run(&mut w.pf, g);
                for i in 0..NUM_T {
                    w.t_after_init[i] = w.pf.get_slot(w.pf_t[i]);
                }
            }
            for s in rt.shapes.iter_mut() {
                for i in 0..NUM_Q {
                    s.pf.set_slot(s.q[i], rt.q_after_init[i]);
                }
                s.init.run(&mut s.pf, g);
                for i in 0..NUM_T {
                    s.t_after_init[i] = s.pf.get_slot(s.t[i]);
                }
            }
            rt.started = true;
            rt.start_time = self.time;
        }
        for i in 0..NUM_Q {
            rt.pf.set_slot(rt.pf_s.q[i], rt.q_after_init[i]);
        }
        let mon = rt.pf_s.get("monitor");
        rt.pf.set_slot(mon, rt.monitor_after_init);
        rt.per_frame.run(&mut rt.pf, g);
        rt.monitor_after_init = rt.pf.get_slot(mon);

        let snap: Vec<(&'static str, f32)> = rt.pf_s.names.iter().map(|(n, s)| (*n, d(rt.pf.get_slot(*s)))).collect();
        let pfv = |n: &str| snap.iter().find(|(k, _)| *k == n).map(|(_, v)| *v).unwrap_or(0.0);
        let q: [f64; NUM_Q] = std::array::from_fn(|i| rt.pf.get_slot(rt.pf_s.q[i]));

        // ---- per-vertex warp mesh
        let zoom = pfv("zoom");
        let zoomexp = pfv("zoomexp");
        let rot = pfv("rot");
        let warp = pfv("warp");
        let cx = pfv("cx");
        let cy = pfv("cy");
        let dx = pfv("dx");
        let dy = pfv("dy");
        let sx = pfv("sx");
        let sy = pfv("sy");
        let warp_time = (self.time * warp_anim_speed) as f32;
        let warp_scale_inv = 1.0 / (warp_scale as f32).max(0.0001);
        let f = [
            11.68 + 4.0 * (warp_time * 1.413 + 10.0).cos(),
            8.77 + 3.0 * (warp_time * 1.113 + 7.0).cos(),
            10.54 + 3.0 * (warp_time * 1.233 + 3.0).cos(),
            11.49 + 4.0 * (warp_time * 0.933 + 5.0).cos(),
        ];
        let has_pp = !rt.per_pixel.is_empty();
        if has_pp {
            let c = &mut rt.pv;
            let s = &rt.pv_s;
            let set = |c: &mut Context, n: &str, v: f64| c.set_slot(sget(s, n), v);
            set(c, "time", time);
            set(c, "fps", self.fps as f64);
            set(c, "frame", self.frame as f64);
            set(c, "progress", progress);
            set(c, "bass", bass);
            set(c, "mid", mid);
            set(c, "treb", treb);
            set(c, "bass_att", bass_att);
            set(c, "mid_att", mid_att);
            set(c, "treb_att", treb_att);
            set(c, "vol", vol);
            set(c, "vol_att", vol_att);
            set(c, "meshx", self.out.grid_w as f64);
            set(c, "meshy", self.out.grid_h as f64);
            set(c, "pixelsx", self.tex_w as f64);
            set(c, "pixelsy", self.tex_h as f64);
            set(c, "aspectx", iax as f64);
            set(c, "aspecty", iay as f64);
            for i in 0..NUM_Q {
                c.set_slot(rt.pv_q[i], q[i]);
            }
        }
        let pvs: [u32; 14] = if has_pp {
            ["x", "y", "rad", "ang", "zoom", "zoomexp", "rot", "warp", "cx", "cy", "dx", "dy", "sx", "sy"].map(|n| sget(&rt.pv_s, n))
        } else {
            [0; 14]
        };
        let n = self.vert_x.len();
        let mesh_uv = &mut self.out.mesh_uv;
        mesh_uv.resize(n * 2, 0.0);
        for i in 0..n {
            let (vx, vy) = (self.vert_x[i], self.vert_y[i]);
            let (mut fz, mut fze, mut fr, mut fw, mut fcx, mut fcy, mut fdx, mut fdy, mut fsx, mut fsy) =
                (zoom, zoomexp, rot, warp, cx, cy, dx, dy, sx, sy);
            if has_pp {
                let c = &mut rt.pv;
                c.set_slot(pvs[0], (vx * 0.5 * ax + 0.5) as f64);
                c.set_slot(pvs[1], (vy * -0.5 * ay + 0.5) as f64);
                c.set_slot(pvs[2], self.vert_rad[i] as f64);
                c.set_slot(pvs[3], self.vert_ang[i] as f64);
                let vals = [zoom, zoomexp, rot, warp, cx, cy, dx, dy, sx, sy];
                for k in 0..10 {
                    c.set_slot(pvs[4 + k], vals[k] as f64);
                }
                rt.per_pixel.run(c, g);
                fz = d(c.get_slot(pvs[4]));
                fze = d(c.get_slot(pvs[5]));
                fr = d(c.get_slot(pvs[6]));
                fw = d(c.get_slot(pvs[7]));
                fcx = d(c.get_slot(pvs[8]));
                fcy = d(c.get_slot(pvs[9]));
                fdx = d(c.get_slot(pvs[10]));
                fdy = d(c.get_slot(pvs[11]));
                fsx = d(c.get_slot(pvs[12]));
                fsy = d(c.get_slot(pvs[13]));
            }
            let mut zoom2 = fz.powf(fze.powf(self.vert_rad[i] * 2.0 - 1.0));
            if !zoom2.is_finite() || zoom2.abs() < 1e-6 {
                zoom2 = 1.0;
            }
            let zinv = 1.0 / zoom2;
            let mut u = vx * ax * 0.5 * zinv + 0.5;
            let mut v = -vy * ay * 0.5 * zinv + 0.5;
            if fsx.abs() > 1e-6 {
                u = (u - fcx) / fsx + fcx;
            }
            if fsy.abs() > 1e-6 {
                v = (v - fcy) / fsy + fcy;
            }
            u += fw * 0.0035 * (warp_time * 0.333 + warp_scale_inv * (vx * f[0] - vy * f[3])).sin();
            v += fw * 0.0035 * (warp_time * 0.375 - warp_scale_inv * (vx * f[2] + vy * f[1])).cos();
            u += fw * 0.0035 * (warp_time * 0.753 - warp_scale_inv * (vx * f[1] - vy * f[2])).cos();
            v += fw * 0.0035 * (warp_time * 0.825 + warp_scale_inv * (vx * f[0] + vy * f[3])).sin();
            let (u2, v2) = (u - fcx, v - fcy);
            let (cr, sr) = (fr.cos(), fr.sin());
            u = u2 * cr - v2 * sr + fcx;
            v = u2 * sr + v2 * cr + fcy;
            u -= fdx;
            v -= fdy;
            u = (u - 0.5) * iax + 0.5;
            v = (v - 0.5) * iay + 0.5;
            mesh_uv[i * 2] = if u.is_finite() { u } else { 0.5 };
            mesh_uv[i * 2 + 1] = if v.is_finite() { v } else { 0.5 };
        }

        // ---- outputs from per-frame
        self.out.decay = pfv("decay").clamp(0.0, 1.0);
        self.out.wrap = pfv("wrap") > 0.5;
        let gamma = pfv("gamma").clamp(0.0, 8.0);
        let echo_zoom = pfv("echo_zoom").clamp(0.001, 1000.0);
        let echo_alpha = pfv("echo_alpha");
        let echo_orient = (pfv("echo_orient") as i32).rem_euclid(4);
        self.out.echo = [
            echo_alpha.clamp(0.0, 1.0),
            1.0 / echo_zoom,
            if echo_orient % 2 != 0 { -1.0 } else { 1.0 },
            if echo_orient >= 2 { -1.0 } else { 1.0 },
        ];
        self.out.md1 = [gamma, shader_amt, self.out.decay, 0.0];
        self.out.md1f = [
            (pfv("brighten") != 0.0) as i32 as f32,
            (pfv("darken") != 0.0) as i32 as f32,
            (pfv("solarize") != 0.0) as i32 as f32,
            (pfv("invert") != 0.0) as i32 as f32,
        ];

        // motion vectors (drawn onto the previous frame before warping)
        self.motion_vectors(rt, &pfv);

        // custom shapes, custom waves, main wave, sprites
        let aud = Aud { bass, mid, treb, bass_att, mid_att, treb_att, vol, vol_att, time, fps: self.fps as f64, frame: self.frame as f64, progress };
        self.shapes(rt, &aud, &q, ax, ay);
        self.custom_waves(rt, &aud, &q, &a, iax, iay);
        self.main_wave(rt, &pfv, &a, ax, ay);
        self.sprites(&pfv, ay);

        // ---- shader uniforms
        let u = &mut self.out.uniforms;
        let (asp_x, asp_y) = if self.tex_w > self.tex_h { (1.0, self.tex_h as f32 / self.tex_w as f32) } else { (self.tex_w as f32 / self.tex_h as f32, 1.0) };
        u.aspect = [ax, ay];
        let bmin = [pfv("blur1_min"), pfv("blur2_min"), pfv("blur3_min")];
        let bmax = [pfv("blur1_max"), pfv("blur2_max"), pfv("blur3_max")];
        let (bmin, bmax) = safe_blur(bmin, bmax);
        self.out.blur_min = bmin;
        self.out.blur_max = bmax;
        self.out.blur1_edge_darken = pfv("blur1_edge_darken");
        let t = time as f32;
        let tsp = (time % 10000.0) as f32;
        let mip_x = (self.tex_w as f32).log2();
        u.c[0] = [asp_x, asp_y, 1.0 / asp_x, 1.0 / asp_y];
        u.c[1] = [0.0; 4];
        u.c[2] = [tsp, self.fps, self.frame as f32, progress as f32];
        u.c[3] = [bass as f32, mid as f32, treb as f32, vol as f32];
        u.c[4] = [bass_att as f32, mid_att as f32, treb_att as f32, vol_att as f32];
        u.c[5] = [bmax[0] - bmin[0], bmin[0], bmax[1] - bmin[1], bmin[1]];
        u.c[6] = [bmax[2] - bmin[2], bmin[2], bmin[0], bmax[0]];
        u.c[7] = [self.tex_w as f32, self.tex_h as f32, 1.0 / self.tex_w as f32, 1.0 / self.tex_h as f32];
        let rc = |f: f32, ph: f32| 0.5 + 0.5 * (t * f + ph).cos();
        let rs = |f: f32, ph: f32| 0.5 + 0.5 * (t * f + ph).sin();
        u.c[8] = [rc(0.329, 1.2), rc(1.293, 3.9), rc(5.070, 2.5), rc(20.051, 5.4)];
        u.c[9] = [rs(0.329, 1.2), rs(1.293, 3.9), rs(5.070, 2.5), rs(20.051, 5.4)];
        u.c[10] = [rc(0.0050, 2.7), rc(0.0085, 5.3), rc(0.0133, 4.5), rc(0.0217, 3.8)];
        u.c[11] = [rs(0.0050, 2.7), rs(0.0085, 5.3), rs(0.0133, 4.5), rs(0.0217, 3.8)];
        u.c[12] = [mip_x, mip_x, mip_x, 0.0];
        u.c[13] = [bmin[1], bmax[1], bmin[2], bmax[2]];
        for i in 0..NUM_Q {
            u.q[i] = d(q[i]);
        }
        u.rand_frame = [self.rng.next(), self.rng.next(), self.rng.next(), self.rng.next()];
        u.rand_preset = rt.rand_preset;
        for i in 0..24 {
            let (base, speed, xl) = if i < 20 {
                (rt.rot_base[i], rt.rot_speed[i], rt.rot_xlate[i])
            } else {
                ([self.rng.next() * 6.28, self.rng.next() * 6.28, self.rng.next() * 6.28], [0.0; 3], [self.rng.next(), self.rng.next(), self.rng.next()])
            };
            u.rot[i] = rot_matrix(
                [base[0] + speed[0] * t, base[1] + speed[1] * t, base[2] + speed[2] * t],
                xl,
            );
        }
        // hue shader corner colours
        let tt = self.time as f32;
        for i in 0..4 {
            let fi = i as f32;
            let mut sh = [
                0.6 + 0.3 * (tt * 30.0 * 0.0143 + 3.0 + fi * 21.0 + rt.rand_preset[3]).sin(),
                0.6 + 0.3 * (tt * 30.0 * 0.0107 + 1.0 + fi * 13.0 + rt.rand_preset[1]).sin(),
                0.6 + 0.3 * (tt * 30.0 * 0.0129 + 6.0 + fi * 9.0 + rt.rand_preset[2]).sin(),
            ];
            let m = sh[0].max(sh[1]).max(sh[2]);
            for v in sh.iter_mut() {
                *v = 0.5 + 0.5 * (*v / m);
            }
            self.out.hue_corners[i] = sh;
        }
    }

    fn motion_vectors(&mut self, _rt: &PresetRt, pfv: &dyn Fn(&str) -> f32) {
        let mv_a = pfv("mv_a");
        if mv_a < 0.001 {
            return;
        }
        let mvx = pfv("mv_x");
        let mvy = pfv("mv_y");
        let mut nx = mvx as i32;
        let mut ny = mvy as i32;
        let mut fdx = mvx - nx as f32;
        let mut fdy = mvy - ny as f32;
        if nx > 64 {
            nx = 64;
            fdx = 0.0;
        }
        if ny > 48 {
            ny = 48;
            fdy = 0.0;
        }
        if nx <= 0 || ny <= 0 {
            return;
        }
        let (dx2, dy2) = (pfv("mv_dx"), pfv("mv_dy"));
        let len_mult = pfv("mv_l");
        let fdx = fdx.clamp(0.0, 1.0);
        let fdy = fdy.clamp(0.0, 1.0);
        let min_len = 1.0 / self.tex_w.max(1) as f32;
        let col = (pfv("mv_r"), pfv("mv_g"), pfv("mv_b"), mv_a);
        let mut verts = Vec::new();
        for y in 0..ny {
            let mut fy = (y as f32 + 0.25) / (ny as f32 + fdy + 0.25 - 1.0);
            fy -= dy2;
            if !(0.0001..0.9999).contains(&fy) {
                continue;
            }
            for x in 0..nx {
                let mut fx = (x as f32 + 0.25) / (nx as f32 + fdx + 0.25 - 1.0);
                fx += dx2;
                if !(0.0001..0.9999).contains(&fx) {
                    continue;
                }
                let (fx2, fy2) = self.reverse_propagate(fx, fy);
                let (mut ddx, mut ddy) = ((fx2 - fx) * len_mult, (fy2 - fy) * len_mult);
                let len = (ddx * ddx + ddy * ddy).sqrt();
                if len <= min_len {
                    if len > 1e-8 {
                        let k = min_len / len;
                        ddx *= k;
                        ddy *= k;
                    } else {
                        ddx = min_len;
                        ddy = min_len;
                    }
                }
                let mk = |px: f32, py: f32| Vert { x: px * 2.0 - 1.0, y: py * 2.0 - 1.0, u: 0.0, v: 0.0, r: col.0, g: col.1, b: col.2, a: col.3 };
                verts.push(mk(fx, fy));
                verts.push(mk(fx + ddx, fy + ddy));
            }
        }
        if !verts.is_empty() {
            self.out.pre_draws.push(Batch { prim: Prim::Lines, additive: false, textured: false, thick: false, point_size: 1.0, verts });
        }
    }

    /// Look up the warp mesh: where does screen point (fx, fy) (uv space) sample from?
    fn reverse_propagate(&self, fx: f32, fy: f32) -> (f32, f32) {
        let gw = self.out.grid_w;
        let gh = self.out.grid_h;
        let gx = (fx * gw as f32).clamp(0.0, gw as f32 - 0.001);
        let gy = ((1.0 - fy) * gh as f32).clamp(0.0, gh as f32 - 0.001);
        let (ix, iy) = (gx as usize, gy as usize);
        let (tx, ty) = (gx - ix as f32, gy - iy as f32);
        let at = |x: usize, y: usize| {
            let i = (y * (gw + 1) + x) * 2;
            (self.out.mesh_uv[i], self.out.mesh_uv[i + 1])
        };
        let (a, b, c, e) = (at(ix, iy), at(ix + 1, iy), at(ix, iy + 1), at(ix + 1, iy + 1));
        let lerp = |p: f32, q: f32, t: f32| p + (q - p) * t;
        let u = lerp(lerp(a.0, b.0, tx), lerp(c.0, e.0, tx), ty);
        let v = lerp(lerp(a.1, b.1, tx), lerp(c.1, e.1, tx), ty);
        (u, v)
    }

    fn shapes(&mut self, rt: &mut PresetRt, aud: &Aud, q: &[f64; NUM_Q], ax: f32, ay: f32) {
        let g = &mut self.globals;
        let (xinc, yinc) = (2.0 / self.tex_w.max(1) as f32, 2.0 / self.tex_h.max(1) as f32);
        for s in rt.shapes.iter_mut() {
            if !s.enabled {
                continue;
            }
            let instances = s.def.instances.clamp(1, 1024);
            for inst in 0..instances {
                let c = &mut s.pf;
                let ss = &s.s;
                let set = |c: &mut Context, n: &str, v: f64| c.set_slot(sget(ss, n), v);
                aud.load(c, ss);
                for i in 0..NUM_Q {
                    c.set_slot(s.q[i], q[i]);
                }
                for i in 0..NUM_T {
                    c.set_slot(s.t[i], s.t_after_init[i]);
                }
                let dd = &s.def;
                set(c, "x", dd.x);
                set(c, "y", dd.y);
                set(c, "rad", dd.rad);
                set(c, "ang", dd.ang);
                set(c, "tex_zoom", dd.tex_zoom);
                set(c, "tex_ang", dd.tex_ang);
                set(c, "sides", dd.sides as f64);
                set(c, "additive", dd.additive as i32 as f64);
                set(c, "textured", dd.textured as i32 as f64);
                set(c, "instances", instances as f64);
                set(c, "num_inst", instances as f64);
                set(c, "instance", inst as f64);
                set(c, "thick", dd.thick as i32 as f64);
                set(c, "r", dd.r);
                set(c, "g", dd.g);
                set(c, "b", dd.b);
                set(c, "a", dd.a);
                set(c, "r2", dd.r2);
                set(c, "g2", dd.g2);
                set(c, "b2", dd.b2);
                set(c, "a2", dd.a2);
                set(c, "border_r", dd.border_r);
                set(c, "border_g", dd.border_g);
                set(c, "border_b", dd.border_b);
                set(c, "border_a", dd.border_a);
                s.per_frame.run(c, g);
                let gv = |n: &str| d(c.get_slot(sget(ss, n)));
                let sides = (gv("sides") as i32).clamp(3, 100);
                let additive = gv("additive") as i32 != 0;
                let textured = gv("textured") as i32 != 0;
                let thick = gv("thick") as i32 != 0;
                let (x, y, rad, ang) = (gv("x"), gv("y"), gv("rad"), gv("ang"));
                let (tz, ta) = (gv("tex_zoom"), gv("tex_ang"));
                let tz = if tz.abs() < 1e-6 { 1.0 } else { tz };
                let cx = x * 2.0 - 1.0;
                let cy = y * -2.0 + 1.0;
                let col1 = (gv("r"), gv("g"), gv("b"), gv("a"));
                let col2 = (gv("r2"), gv("g2"), gv("b2"), gv("a2"));
                let mut fan = Vec::with_capacity(sides as usize + 2);
                fan.push(Vert { x: cx, y: cy, u: 0.5, v: 0.5, r: col1.0, g: col1.1, b: col1.2, a: col1.3 });
                let pi = std::f32::consts::PI;
                for j in 0..=sides {
                    let t = (j % sides) as f32 / sides as f32;
                    let a1 = t * pi * 2.0 + ang + pi * 0.25;
                    let a2 = t * pi * 2.0 + ta + pi * 0.25;
                    // MilkDrop only corrects x by aspectY (landscape); also correct y by aspectX so
                    // shapes stay round in portrait. Identical to MilkDrop in landscape (ax == 1).
                    fan.push(Vert {
                        x: cx + rad * a1.cos() * ay,
                        y: cy + rad * a1.sin() * ax,
                        u: 0.5 + 0.5 * a2.cos() / tz * ay,
                        v: 0.5 + 0.5 * a2.sin() / tz * ax,
                        r: col2.0,
                        g: col2.1,
                        b: col2.2,
                        a: col2.3,
                    });
                }
                let border = (gv("border_r"), gv("border_g"), gv("border_b"), gv("border_a"));
                let outline: Vec<Vert> = if border.3 > 0.0 {
                    fan[1..].iter().map(|v| Vert { r: border.0, g: border.1, b: border.2, a: border.3, ..*v }).collect()
                } else {
                    Vec::new()
                };
                self.out.draws.push(Batch { prim: Prim::TriFan, additive, textured, thick: false, point_size: 1.0, verts: fan });
                if !outline.is_empty() {
                    self.out.draws.push(Batch { prim: Prim::LineStrip, additive, textured: false, thick, point_size: 1.0, verts: outline });
                }
            }
        }
        let _ = (xinc, yinc);
    }

    fn custom_waves(&mut self, rt: &mut PresetRt, aud: &Aud, q: &[f64; NUM_Q], a: &AudioFrame, iax: f32, iay: f32) {
        let g = &mut self.globals;
        let wave_scale = rt.preset.param("_wave_scale") as f32;
        let big = self.tex_w >= 1024;
        for w in rt.waves.iter_mut() {
            if !w.enabled {
                continue;
            }
            let max_samples = if w.def.spectrum { 512 } else { NUM_WAVEFORM_SAMPLES as i32 };
            // per-frame
            {
                let c = &mut w.pf;
                aud.load(c, &w.pf_s);
                for i in 0..NUM_Q {
                    c.set_slot(w.pf_q[i], q[i]);
                }
                for i in 0..NUM_T {
                    c.set_slot(w.pf_t[i], w.t_after_init[i]);
                }
                c.set_slot(sget(&w.pf_s, "r"), w.def.r);
                c.set_slot(sget(&w.pf_s, "g"), w.def.g);
                c.set_slot(sget(&w.pf_s, "b"), w.def.b);
                c.set_slot(sget(&w.pf_s, "a"), w.def.a);
                c.set_slot(sget(&w.pf_s, "samples"), w.def.samples as f64);
                w.per_frame.run(c, g);
            }
            let pf = &w.pf;
            let mut n_samples = (pf.get_slot(sget(&w.pf_s, "samples")) as i32).min(512).min(max_samples);
            let sep = w.def.sep;
            let dots = w.def.use_dots;
            if !(n_samples >= 2 || (dots && n_samples >= 1)) {
                continue;
            }
            n_samples = n_samples.max(1);
            let ns = n_samples as usize;
            let mult = (if w.def.spectrum { 0.15 } else { 0.004 }) * w.def.scaling as f32 * wave_scale;
            let (d1, d2): (&[f32], &[f32]) = if w.def.spectrum { (&a.spec[0], &a.spec[1]) } else { (&a.wave[0], &a.wave[1]) };
            let j0 = if w.def.spectrum { 0 } else { ((max_samples - n_samples) / 2 - sep / 2).max(0) } as usize;
            let j1 = if w.def.spectrum { 0 } else { ((max_samples - n_samples) / 2 + sep / 2).max(0) } as usize;
            let tstep = if w.def.spectrum { (max_samples - sep) as f32 / n_samples as f32 } else { 1.0 };
            let mix1 = (w.def.smoothing as f32 * 0.98).max(0.0).powf(0.5);
            let mix2 = 1.0 - mix1;
            let lim = if w.def.spectrum { SPECTRUM_BINS } else { WAVE_SAMPLES };
            let at = |arr: &[f32], k: usize| arr[k.min(lim - 1)];
            let mut t0 = vec![0.0f32; ns];
            let mut t1 = vec![0.0f32; ns];
            t0[0] = at(d1, j0);
            t1[0] = at(d2, j1);
            for j in 1..ns {
                let k = (j as f32 * tstep) as usize;
                t0[j] = at(d1, k + j0) * mix2 + t0[j - 1] * mix1;
                t1[j] = at(d2, k + j1) * mix2 + t1[j - 1] * mix1;
            }
            for j in (0..ns.saturating_sub(1)).rev() {
                t0[j] = t0[j] * mix2 + t0[j + 1] * mix1;
                t1[j] = t1[j] * mix2 + t1[j + 1] * mix1;
            }
            // per-point
            let c = &mut w.pp;
            aud.load(c, &w.pp_s);
            for i in 0..NUM_Q {
                c.set_slot(w.pp_q[i], w.pf.get_slot(w.pf_q[i]));
            }
            for i in 0..NUM_T {
                c.set_slot(w.pp_t[i], w.pf.get_slot(w.pf_t[i]));
            }
            let (sr, sg, sb, sa) = (
                w.pf.get_slot(sget(&w.pf_s, "r")),
                w.pf.get_slot(sget(&w.pf_s, "g")),
                w.pf.get_slot(sget(&w.pf_s, "b")),
                w.pf.get_slot(sget(&w.pf_s, "a")),
            );
            let sl: [u32; 9] = ["sample", "value1", "value2", "x", "y", "r", "g", "b", "a"].map(|n| sget(&w.pp_s, n));
            let jm = if ns > 1 { 1.0 / (ns - 1) as f32 } else { 0.0 };
            let mut verts = Vec::with_capacity(ns);
            for j in 0..ns {
                let v1 = t0[j] * mult;
                let v2 = t1[j] * mult;
                c.set_slot(sl[0], (j as f32 * jm) as f64);
                c.set_slot(sl[1], v1 as f64);
                c.set_slot(sl[2], v2 as f64);
                c.set_slot(sl[3], 0.5 + v1 as f64);
                c.set_slot(sl[4], 0.5 + v2 as f64);
                c.set_slot(sl[5], sr);
                c.set_slot(sl[6], sg);
                c.set_slot(sl[7], sb);
                c.set_slot(sl[8], sa);
                w.per_point.run(c, g);
                verts.push(Vert {
                    x: (d(c.get_slot(sl[3])) * 2.0 - 1.0) * iax,
                    y: (d(c.get_slot(sl[4])) * -2.0 + 1.0) * iay,
                    u: 0.0,
                    v: 0.0,
                    r: d(c.get_slot(sl[5])).clamp(0.0, 1.0),
                    g: d(c.get_slot(sl[6])).clamp(0.0, 1.0),
                    b: d(c.get_slot(sl[7])).clamp(0.0, 1.0),
                    a: d(c.get_slot(sl[8])).clamp(0.0, 1.0),
                });
            }
            let verts = if dots { verts } else { smooth_wave(&verts) };
            let ptsize = (if big { 2.0 } else { 1.0 }) + if w.def.thick { 1.0 } else { 0.0 };
            self.out.draws.push(Batch {
                prim: if dots { Prim::Points } else { Prim::LineStrip },
                additive: w.def.additive,
                textured: false,
                thick: w.def.thick && !dots,
                point_size: ptsize,
                verts,
            });
        }
    }

    fn main_wave(&mut self, rt: &PresetRt, pfv: &dyn Fn(&str) -> f32, a: &AudioFrame, ax: f32, ay: f32) {
        let p = &rt.preset;
        // smooth & scale the audio data (RenderFrame)
        let scale = p.param("_wave_scale") as f32 / 128.0;
        let sm = p.param("_wave_smoothing") as f32;
        let m1 = scale * (1.0 - sm);
        for ch in 0..2 {
            let src = &a.wave[ch];
            let dst = &mut self.wave_smoothed[ch];
            dst[0] = src[0] * scale;
            for i in 1..WAVE_SAMPLES {
                dst[i] = src[i] * m1 + dst[i - 1] * sm;
            }
        }
        let fl = &self.wave_smoothed[0];
        let fr = &self.wave_smoothed[1];
        let mut cr = pfv("wave_r").clamp(0.0, 1.0);
        let mut cg = pfv("wave_g").clamp(0.0, 1.0);
        let mut cb = pfv("wave_b").clamp(0.0, 1.0);
        if pfv("wave_brighten") != 0.0 {
            let m = cr.max(cg).max(cb);
            if m > 0.01 {
                cr /= m;
                cg /= m;
                cb /= m;
            }
        }
        let pos_x = pfv("wave_x") * 2.0 - 1.0;
        let pos_y = pfv("wave_y") * 2.0 - 1.0;
        let wave_param = pfv("wave_mystery");
        let tex_w = self.tex_w;
        let alpha_scale = |a: f32| -> f32 {
            match tex_w {
                0..=383 => a * 0.07,
                384..=767 => a * 0.09,
                768..=1535 => a * 0.11,
                _ => a * 0.13,
            }
        };
        let imm = a.imm;
        let rel = a.imm_rel;
        let mod_by_vol = p.param("_mod_wave_alpha_by_volume") != 0.0;
        let (ms, me) = (p.param("_mod_wave_alpha_start") as f32, p.param("_mod_wave_alpha_end") as f32);
        let modv = |alpha: f32| -> f32 {
            let mut a = alpha;
            if mod_by_vol {
                let den = me - ms;
                a *= if den.abs() > 1e-6 { ((rel[0] + rel[1] + rel[2]) * 0.333 - ms) / den } else { 1.0 };
            }
            a.clamp(0.0, 1.0)
        };
        let wave = (pfv("wave_mode") as i32).rem_euclid(9);
        let mut wp2 = wave_param;
        if (wave == 0 || wave == 1 || wave == 4) && !(-1.0..=1.0).contains(&wp2) {
            wp2 = wp2 * 0.5 + 0.5;
            wp2 -= wp2.floor();
            wp2 = wp2.abs() * 2.0 - 1.0;
        }
        let mut alpha = pfv("wave_a");
        let mut nverts = NUM_WAVEFORM_SAMPLES;
        let mut nbreak: Option<usize> = None;
        let mut v: Vec<(f32, f32)> = Vec::with_capacity(NUM_WAVEFORM_SAMPLES * 2);
        let t = self.time as f32;
        let fl_at = |i: usize| fl[i.min(WAVE_SAMPLES - 1)];
        let fr_at = |i: usize| fr[i.min(WAVE_SAMPLES - 1)];
        match wave {
            0 => {
                nverts /= 2;
                let off = (NUM_WAVEFORM_SAMPLES - nverts) / 2;
                alpha = modv(alpha);
                let inv = 1.0 / (nverts - 1) as f32;
                for i in 0..nverts {
                    let mut rad = 0.5 + 0.4 * fr_at(i + off) + wp2;
                    let ang = i as f32 * inv * 6.28 + t * 0.2;
                    if i < nverts / 10 {
                        let mut mix = i as f32 / (nverts as f32 * 0.1);
                        mix = 0.5 - 0.5 * (mix * 3.1416).cos();
                        let rad2 = 0.5 + 0.4 * fr_at(i + nverts + off) + wp2;
                        rad = rad2 * (1.0 - mix) + rad * mix;
                    }
                    v.push((rad * ang.cos() * ay + pos_x, rad * ang.sin() * ax + pos_y));
                }
                v.push(v[0]);
            }
            1 => {
                alpha = modv(alpha * 1.25);
                nverts /= 2;
                for i in 0..nverts {
                    let rad = 0.53 + 0.43 * fr_at(i) + wp2;
                    let ang = fl_at(i + 32) * 1.57 + t * 2.3;
                    v.push((rad * ang.cos() * ay + pos_x, rad * ang.sin() * ax + pos_y));
                }
            }
            2 => {
                alpha = modv(alpha_scale(alpha));
                for i in 0..nverts {
                    v.push((fr_at(i) * ay + pos_x, fl_at(i + 32) * ax + pos_y));
                }
            }
            3 => {
                let base = match tex_w {
                    0..=383 => 0.075,
                    384..=767 => 0.150,
                    768..=1535 => 0.220,
                    _ => 0.330,
                };
                alpha = modv(base * 1.3 * rel[2].powi(2));
                for i in 0..nverts {
                    v.push((fr_at(i) * ay + pos_x, fl_at(i + 32) * ax + pos_y));
                }
            }
            4 => {
                if nverts > tex_w / 3 {
                    nverts = (tex_w / 3).max(2);
                }
                let off = (NUM_WAVEFORM_SAMPLES - nverts) / 2;
                alpha = modv(alpha);
                let w1 = 0.45 + 0.5 * (wp2 * 0.5 + 0.5);
                let w2 = 1.0 - w1;
                let inv = 1.0 / nverts as f32;
                for i in 0..nverts {
                    let mut x = -1.0 + 2.0 * (i as f32 * inv) + pos_x + fr_at(i + 25 + off) * 0.44;
                    let mut y = fl_at(i + off) * 0.47 + pos_y;
                    if i > 1 {
                        x = x * w2 + w1 * (v[i - 1].0 * 2.0 - v[i - 2].0);
                        y = y * w2 + w1 * (v[i - 1].1 * 2.0 - v[i - 2].1);
                    }
                    v.push((x, y));
                }
            }
            5 => {
                alpha = modv(alpha_scale(alpha));
                let (cr2, sr2) = ((t * 0.3).cos(), (t * 0.3).sin());
                for i in 0..nverts {
                    let x0 = fr_at(i) * fl_at(i + 32) + fl_at(i) * fr_at(i + 32);
                    let y0 = fr_at(i) * fr_at(i) - fl_at(i + 32) * fl_at(i + 32);
                    v.push(((x0 * cr2 - y0 * sr2) * ay + pos_x, (x0 * sr2 + y0 * cr2) * ax + pos_y));
                }
            }
            _ => {
                // 6, 7, 8
                nverts /= 2;
                if nverts > tex_w / 3 {
                    nverts = (tex_w / 3).max(2);
                }
                let off = if wave == 8 {
                    nverts = 256;
                    0
                } else {
                    (NUM_WAVEFORM_SAMPLES - nverts) / 2
                };
                alpha = modv(alpha);
                let ang = 1.57 * wp2;
                let (mut dx, mut dy) = (ang.cos(), ang.sin());
                let mut ex = [pos_x * (ang + 1.57).cos() - dx * 3.0, pos_x * (ang + 1.57).cos() + dx * 3.0];
                let mut ey = [pos_x * (ang + 1.57).sin() - dy * 3.0, pos_x * (ang + 1.57).sin() + dy * 3.0];
                for i in 0..2 {
                    for j in 0..4 {
                        let (clip, tt) = match j {
                            0 if ex[i] > 1.1 => (true, (1.1 - ex[1 - i]) / (ex[i] - ex[1 - i])),
                            1 if ex[i] < -1.1 => (true, (-1.1 - ex[1 - i]) / (ex[i] - ex[1 - i])),
                            2 if ey[i] > 1.1 => (true, (1.1 - ey[1 - i]) / (ey[i] - ey[1 - i])),
                            3 if ey[i] < -1.1 => (true, (-1.1 - ey[1 - i]) / (ey[i] - ey[1 - i])),
                            _ => (false, 0.0),
                        };
                        if clip {
                            let (ddx, ddy) = (ex[i] - ex[1 - i], ey[i] - ey[1 - i]);
                            ex[i] = ex[1 - i] + ddx * tt;
                            ey[i] = ey[1 - i] + ddy * tt;
                        }
                    }
                }
                dx = (ex[1] - ex[0]) / nverts as f32;
                dy = (ey[1] - ey[0]) / nverts as f32;
                let ang2 = dy.atan2(dx);
                let (pdx, pdy) = ((ang2 + 1.57).cos(), (ang2 + 1.57).sin());
                if wave == 6 {
                    for i in 0..nverts {
                        let s = 0.25 * fl_at(i + off);
                        v.push((ex[0] + dx * i as f32 + pdx * s, ey[0] + dy * i as f32 + pdy * s));
                    }
                } else if wave == 8 {
                    for i in 0..nverts {
                        let f = 0.1 * (a.spec[0][(i * 2).min(SPECTRUM_BINS - 1)] + a.spec[0][(i * 2 + 1).min(SPECTRUM_BINS - 1)] + 1e-6).ln();
                        v.push((ex[0] + dx * i as f32 + pdx * f, ey[0] + dy * i as f32 + pdy * f));
                    }
                } else {
                    let sep = (pos_y * 0.5 + 0.5).powi(2);
                    for i in 0..nverts {
                        let s = 0.25 * fl_at(i + off) + sep;
                        v.push((ex[0] + dx * i as f32 + pdx * s, ey[0] + dy * i as f32 + pdy * s));
                    }
                    for i in 0..nverts {
                        let s = 0.25 * fr_at(i + off) - sep;
                        v.push((ex[0] + dx * i as f32 + pdx * s, ey[0] + dy * i as f32 + pdy * s));
                    }
                    nbreak = Some(nverts);
                }
            }
        }
        let _ = imm;
        if alpha < 0.004 || v.len() < 2 {
            return;
        }
        let col = |x: f32, y: f32| Vert { x, y: -y, u: 0.0, v: 0.0, r: cr, g: cg, b: cb, a: alpha };
        let dots = pfv("wave_usedots") != 0.0;
        let thick = (pfv("wave_thick") != 0.0 || dots) && tex_w >= 512;
        let additive = pfv("wave_additive") != 0.0;
        let segs: Vec<Vec<Vert>> = match nbreak {
            Some(b) => vec![v[..b].iter().map(|p| col(p.0, p.1)).collect(), v[b..].iter().map(|p| col(p.0, p.1)).collect()],
            None => vec![v.iter().map(|p| col(p.0, p.1)).collect()],
        };
        for s in segs {
            let verts = smooth_wave(&s);
            self.out.draws.push(Batch {
                prim: if dots { Prim::Points } else { Prim::LineStrip },
                additive,
                textured: false,
                thick,
                point_size: if tex_w >= 1024 { 2.0 } else { 1.0 },
                verts,
            });
        }
    }

    fn sprites(&mut self, pfv: &dyn Fn(&str) -> f32, ay: f32) {
        if pfv("darken_center") != 0.0 {
            let h = 0.05;
            let c = |x: f32, y: f32, a: f32| Vert { x, y, u: 0.0, v: 0.0, r: 0.0, g: 0.0, b: 0.0, a };
            let verts = vec![c(0.0, 0.0, 3.0 / 32.0), c(-h * ay, 0.0, 0.0), c(0.0, -h, 0.0), c(h * ay, 0.0, 0.0), c(0.0, h, 0.0), c(-h * ay, 0.0, 0.0)];
            self.out.draws.push(Batch { prim: Prim::TriFan, additive: false, textured: false, thick: false, point_size: 1.0, verts });
        }
        let ob = pfv("ob_size");
        let ib = pfv("ib_size");
        for it in 0..2 {
            let (r, g, b, a) = if it == 0 {
                (pfv("ob_r"), pfv("ob_g"), pfv("ob_b"), pfv("ob_a"))
            } else {
                (pfv("ib_r"), pfv("ib_g"), pfv("ib_b"), pfv("ib_a"))
            };
            if a <= 0.001 {
                continue;
            }
            let inner = if it == 0 { 1.0 - ob } else { 1.0 - ob - ib };
            let outer = if it == 0 { 1.0 } else { 1.0 - ob };
            let mut q = [(inner, inner), (outer, outer), (outer, -outer), (inner, -inner)];
            for _ in 0..4 {
                let verts = q.iter().map(|&(x, y)| Vert { x, y, u: 0.0, v: 0.0, r, g, b, a }).collect();
                self.out.draws.push(Batch { prim: Prim::TriFan, additive: false, textured: false, thick: false, point_size: 1.0, verts });
                for p in q.iter_mut() {
                    *p = (-p.1, p.0); // rotate 90 degrees
                }
            }
        }
    }
}

struct Aud {
    bass: f64,
    mid: f64,
    treb: f64,
    bass_att: f64,
    mid_att: f64,
    treb_att: f64,
    vol: f64,
    vol_att: f64,
    time: f64,
    fps: f64,
    frame: f64,
    progress: f64,
}

impl Aud {
    fn load(&self, c: &mut Context, s: &[(&'static str, u32)]) {
        let vals = [
            ("time", self.time),
            ("fps", self.fps),
            ("frame", self.frame),
            ("progress", self.progress),
            ("bass", self.bass),
            ("mid", self.mid),
            ("treb", self.treb),
            ("bass_att", self.bass_att),
            ("mid_att", self.mid_att),
            ("treb_att", self.treb_att),
            ("vol", self.vol),
            ("vol_att", self.vol_att),
        ];
        for (n, v) in vals {
            c.set_slot(sget(s, n), v);
        }
    }
}

/// MilkDrop's aspect factors for a render target of size w x h.
pub fn aspect(w: usize, h: usize) -> (f32, f32) {
    let ax = if h > w { w as f32 / h as f32 } else { 1.0 };
    let ay = if w > h { h as f32 / w as f32 } else { 1.0 };
    (ax, ay)
}

fn safe_blur(mut mn: [f32; 3], mut mx: [f32; 3]) -> ([f32; 3], [f32; 3]) {
    // MilkDrop GetSafeBlurMinMax: blurN range must nest inside blur(N-1), min gap 0.1
    const MIN_DIST: f32 = 0.1;
    for i in 0..3 {
        if mx[i] - mn[i] < MIN_DIST {
            let avg = (mn[i] + mx[i]) * 0.5;
            mn[i] = avg - MIN_DIST * 0.5;
            mx[i] = avg + MIN_DIST * 0.5;
        }
    }
    for i in 1..3 {
        mn[i] = mn[i].max(mn[i - 1]);
        mx[i] = mx[i].min(mx[i - 1]);
        if mx[i] - mn[i] < MIN_DIST {
            let avg = (mn[i] + mx[i]) * 0.5;
            mn[i] = avg - MIN_DIST * 0.5;
            mx[i] = avg + MIN_DIST * 0.5;
        }
    }
    (mn, mx)
}

/// Better-than-linear wave smoothing (doubles the vertex count).
fn smooth_wave(vi: &[Vert]) -> Vec<Vert> {
    let n = vi.len();
    if n < 3 {
        return vi.to_vec();
    }
    const C1: f32 = -0.15;
    const C2: f32 = 1.15;
    const C3: f32 = 1.15;
    const C4: f32 = -0.15;
    let inv = 1.0 / (C1 + C2 + C3 + C4);
    let mut vo = Vec::with_capacity(n * 2);
    let mut below = 0;
    let mut above2 = 1;
    for i in 0..n - 1 {
        let above = above2;
        above2 = (i + 2).min(n - 1);
        vo.push(vi[i]);
        let x = (C1 * vi[below].x + C2 * vi[i].x + C3 * vi[above].x + C4 * vi[above2].x) * inv;
        let y = (C1 * vi[below].y + C2 * vi[i].y + C3 * vi[above].y + C4 * vi[above2].y) * inv;
        vo.push(Vert { x, y, ..vi[i] });
        below = i;
    }
    vo.push(vi[n - 1]);
    vo
}

/// Build an HLSL float4x3 rotation*translation matrix (MilkDrop ApplyShaderParams order),
/// returned as GLSL mat3x4 column-major data (3 columns of 4).
fn rot_matrix(ang: [f32; 3], xl: [f32; 3]) -> [f32; 12] {
    // D3DX row-vector matrices: temp = Rx * T * Rz * Ry
    type M = [[f32; 4]; 4];
    let id = || -> M { [[1.0, 0.0, 0.0, 0.0], [0.0, 1.0, 0.0, 0.0], [0.0, 0.0, 1.0, 0.0], [0.0, 0.0, 0.0, 1.0]] };
    let mul = |a: &M, b: &M| -> M {
        let mut r = [[0.0; 4]; 4];
        for i in 0..4 {
            for j in 0..4 {
                r[i][j] = (0..4).map(|k| a[i][k] * b[k][j]).sum();
            }
        }
        r
    };
    let (sx, cx) = ang[0].sin_cos();
    let (sy, cy) = ang[1].sin_cos();
    let (sz, cz) = ang[2].sin_cos();
    let mut rx = id();
    rx[1][1] = cx;
    rx[1][2] = sx;
    rx[2][1] = -sx;
    rx[2][2] = cx;
    let mut ry = id();
    ry[0][0] = cy;
    ry[0][2] = -sy;
    ry[2][0] = sy;
    ry[2][2] = cy;
    let mut rz = id();
    rz[0][0] = cz;
    rz[0][1] = sz;
    rz[1][0] = -sz;
    rz[1][1] = cz;
    let mut t = id();
    t[3][0] = xl[0];
    t[3][1] = xl[1];
    t[3][2] = xl[2];
    let m = mul(&mul(&mul(&rx, &t), &rz), &ry);
    // HLSL float4x3 = rows 0..4, cols 0..3. GLSL mat3x4 column j = HLSL column j (4 rows).
    let mut out = [0.0; 12];
    for col in 0..3 {
        for row in 0..4 {
            out[col * 4 + row] = m[row][col];
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::preset;

    #[test]
    fn runs_a_preset_frame() {
        let t = "[preset00]\nfDecay=0.95\nzoom=1.05\nnWaveMode=3\nper_frame_1=rot = 0.1*sin(time); q1 = bass;\n\
                 per_pixel_1=zoom = zoom + rad*0.01*q1;\n\
                 wavecode_0_enabled=1\nwavecode_0_samples=100\nwave_0_per_point1=x = sample; y = 0.5 + value1;\n\
                 shapecode_0_enabled=1\nshapecode_0_num_inst=3\nshape_0_per_frame1=x = 0.2 + instance*0.3;\n";
        let mut e = Engine::new(EngineConfig::default());
        let w = e.load(preset::parse("t", t));
        assert!(w.is_empty(), "{w:?}");
        for _ in 0..3 {
            e.step(1.0 / 60.0, None, false, 640, 360);
        }
        let o = &e.out;
        assert_eq!(o.mesh_uv.len(), (o.grid_w + 1) * (o.grid_h + 1) * 2);
        // centre vertex of a zoom>1 mesh stays near the centre
        assert!((o.decay - 0.95).abs() < 1e-6);
        // 3 shape instances (fan + outline each) + 1 custom wave + main wave
        assert!(o.draws.len() >= 4, "draws {}", o.draws.len());
        assert!(o.draws.iter().any(|b| b.prim == Prim::LineStrip));
    }
}
