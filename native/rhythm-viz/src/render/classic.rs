//! "Classic" visualizers: lightweight single-pass GPU styles in the spirit of
//! the bar / scope / ambient visualizers of desktop media players (original
//! designs). Each renders straight into a layer target, so they mix with
//! MilkDrop layers, scenes and phrase timing like any other layer.

use crate::audio::{AudioFrame, SPECTRUM_BINS, WAVE_SAMPLES};
use glow::HasContext;

pub const STYLE_COUNT: i32 = 20;

/// Raymarched scenes: far heavier per pixel than the flat styles, so they render at a reduced,
/// self-adjusting resolution (see `scene_scale` in jni_api).
pub fn is_heavy(style: i32) -> bool {
    (10..=16).contains(&style)
}
pub const STYLE_NAMES: [&str; 20] = [
    "Bars", "LED bars", "Scope", "Dual scope", "Radial", "Waterfall", "Meters", "Starfield", "Plasma", "Aurora",
    "Gullet", "Carcass", "Catacomb", "Reliquary", "Bound heart", "Chain hall", "Flesh engine", "Watcher", "Bleed", "Razor line",
];

/// Styles from index 10 on: original biomechanical-horror scenes. Most are raymarched
/// (they share `scenes/lib.glsl` + `scenes/main.glsl`); the last three are flat.
const SCENE_EXTRA: &str = include_str!("scenes/extra.glsl");
const SCENE_LIB: &str = include_str!("scenes/lib.glsl");
const SCENE_MAIN: &str = include_str!("scenes/main.glsl");
const SCENES: [&str; 10] = [
    include_str!("scenes/gullet.glsl"),
    include_str!("scenes/carcass.glsl"),
    include_str!("scenes/catacomb.glsl"),
    include_str!("scenes/reliquary.glsl"),
    include_str!("scenes/boundheart.glsl"),
    include_str!("scenes/chainhall.glsl"),
    include_str!("scenes/fleshengine.glsl"),
    include_str!("scenes/eye.glsl"),
    include_str!("scenes/bleed.glsl"),
    include_str!("scenes/wire.glsl"),
];

/// Full fragment shader for a style.
pub fn style_source(style: usize) -> String {
    if style < STYLES.len() {
        return format!("{HEAD}\n{SCENE_EXTRA}\n{}", STYLES[style]);
    }
    let s = SCENES[(style - STYLES.len()).min(SCENES.len() - 1)];
    if s.contains("//@lib") {
        format!("{HEAD}\n{SCENE_EXTRA}\n{}\n{SCENE_MAIN}", s.replace("//@lib", SCENE_LIB))
    } else {
        format!("{HEAD}\n{SCENE_EXTRA}\n{s}")
    }
}

const NB: usize = 64;
const NW: usize = 256;

const VS: &str = r#"#version 300 es
layout(location=0) in vec2 a_pos;
out vec2 v_uv;
void main() { v_uv = a_pos * 0.5 + 0.5; gl_Position = vec4(a_pos, 0.0, 1.0); }
"#;

/// Shared header: band/peak/wave arrays + palette + helpers.
const HEAD: &str = r#"#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 o_color;
uniform float u_spec[64];
uniform float u_peak[64];
uniform float u_wave[256];
uniform float u_wave2[256];
uniform vec4 u_lvl;      // bass, mid, treble, overall (0..1, transient-normalised)
uniform vec2 u_meter;    // left, right level
uniform vec2 u_hold;     // peak hold L, R
uniform vec3 u_c1;       // palette (theme primary)
uniform vec3 u_c2;       // palette (theme secondary)
uniform float u_time;
uniform vec2 u_res;
uniform sampler2D u_prev; // previous frame (waterfall history)
float spec(float x) { float f = clamp(x, 0.0, 1.0) * 63.0; int i = int(f); return mix(u_spec[i], u_spec[min(i + 1, 63)], fract(f)); }
float wave(float x) { float f = clamp(x, 0.0, 1.0) * 255.0; int i = int(f); return mix(u_wave[i], u_wave[min(i + 1, 255)], fract(f)); }
float wave2(float x) { float f = clamp(x, 0.0, 1.0) * 255.0; int i = int(f); return mix(u_wave2[i], u_wave2[min(i + 1, 255)], fract(f)); }
vec3 pal(float t) { return mix(u_c1, u_c2, clamp(t, 0.0, 1.0)); }
float hash(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }
float noise(vec2 p) { vec2 i = floor(p), f = fract(p); f = f * f * (3.0 - 2.0 * f);
  return mix(mix(hash(i), hash(i + vec2(1, 0)), f.x), mix(hash(i + vec2(0, 1)), hash(i + vec2(1, 1)), f.x), f.y); }
"#;

const STYLES: [&str; 10] = [
    // 0 bars with peak caps + reflection
    r#"void main() {
  vec2 uv = v_uv; float n = 48.0;
  bool refl = uv.y < 0.18; float y = refl ? (0.18 - uv.y) * 1.6 : (uv.y - 0.18) / 0.82;
  float bi = floor(uv.x * n); float bx = fract(uv.x * n);
  float v = spec((bi + 0.5) / n); float pk = u_peak[int((bi + 0.5) / n * 63.0)];
  float gap = step(0.12, bx) * step(bx, 0.88);
  vec3 c = vec3(0.0);
  if (y < v) c = pal(y) * (0.55 + 0.45 * y / max(v, 0.01)) * gap;
  if (abs(y - pk) < 0.008) c = mix(u_c2, vec3(1.0), 0.5) * gap;
  if (refl) c *= 0.28;
  o_color = vec4(c, 1.0);
}"#,
    // 1 segmented LED bars
    r#"void main() {
  vec2 uv = v_uv; float n = 32.0, segs = 24.0;
  float bi = floor(uv.x * n); float bx = fract(uv.x * n);
  float v = spec((bi + 0.5) / n); float pk = u_peak[int((bi + 0.5) / n * 63.0)];
  float si = floor(uv.y * segs); float sy = fract(uv.y * segs);
  float on = step((si + 0.5) / segs, v);
  float cell = step(0.1, bx) * step(bx, 0.9) * step(0.18, sy) * step(sy, 0.86);
  float t = si / segs;
  vec3 led = t < 0.6 ? u_c1 : (t < 0.85 ? mix(u_c1, u_c2, 0.6) : vec3(1.0, 0.25, 0.2));
  vec3 c = led * cell * (on > 0.5 ? 1.0 : 0.08);
  if (abs((si + 0.5) / segs - pk) < 0.5 / segs) c = max(c, vec3(0.9) * cell);
  o_color = vec4(c, 1.0);
}"#,
    // 2 glowing oscilloscope
    r#"void main() {
  vec2 uv = v_uv; float w = 0.5 + wave(uv.x) * 0.42;
  float d = abs(uv.y - w);
  float th = 2.5 / u_res.y;
  vec3 c = pal(uv.x) * (smoothstep(th * 3.0, 0.0, d) + 0.35 * exp(-d * 40.0) * (0.5 + u_lvl.w));
  c += u_c1 * 0.04 * step(abs(fract(uv.y * 8.0) - 0.5), 0.004);
  o_color = vec4(c, 1.0);
}"#,
    // 3 dual scope (L top, R bottom)
    r#"void main() {
  vec2 uv = v_uv; bool top = uv.y > 0.5; float yy = top ? (uv.y - 0.5) * 2.0 : uv.y * 2.0;
  float w = 0.5 + (top ? wave(uv.x) : wave2(uv.x)) * 0.4;
  float d = abs(yy - w); float th = 5.0 / u_res.y;
  vec3 c = (top ? u_c1 : u_c2) * (smoothstep(th * 3.0, 0.0, d) + 0.3 * exp(-d * 30.0));
  c += vec3(0.08) * step(abs(uv.y - 0.5), 1.0 / u_res.y);
  o_color = vec4(c, 1.0);
}"#,
    // 4 radial spectrum + waveform ring
    r#"void main() {
  vec2 p = (v_uv - 0.5) * u_res / min(u_res.x, u_res.y);
  float r = length(p); float a = atan(p.y, p.x) / 6.2831853 + 0.5;
  float m = a < 0.5 ? a * 2.0 : (1.0 - a) * 2.0;
  float v = spec(m);
  float base = 0.22 + 0.03 * u_lvl.x;
  vec3 c = vec3(0.0);
  float bar = step(base, r) * step(r, base + v * 0.28) * step(0.25, fract(a * 96.0)) ;
  c += pal(v) * bar * (0.6 + 0.4 * v);
  float ring = 0.16 + wave(a) * 0.05;
  c += u_c2 * smoothstep(0.006, 0.0, abs(r - ring));
  c += u_c1 * 0.25 * exp(-r * 6.0) * u_lvl.x;
  o_color = vec4(c, 1.0);
}"#,
    // 5 waterfall spectrogram (scrolls up, history in u_prev)
    r#"void main() {
  vec2 uv = v_uv; float dy = 2.0 / u_res.y;
  vec3 c;
  if (uv.y < dy) { float v = spec(uv.x); c = pal(v) * pow(v, 0.8) * 1.4; }
  else { c = texture(u_prev, vec2(uv.x, uv.y - dy)).rgb * 0.996; }
  o_color = vec4(c, 1.0);
}"#,
    // 6 stereo level meters with peak hold
    r#"void main() {
  vec2 uv = v_uv; bool left = uv.y > 0.5; float y = left ? (uv.y - 0.5) * 2.0 : uv.y * 2.0;
  float lane = step(0.3, y) * step(y, 0.7);
  float lvl = left ? u_meter.x : u_meter.y; float hold = left ? u_hold.x : u_hold.y;
  float segs = 40.0; float si = floor(uv.x * segs); float sx = fract(uv.x * segs);
  float on = step((si + 0.5) / segs, lvl);
  float t = si / segs;
  vec3 led = t < 0.7 ? u_c1 : (t < 0.9 ? u_c2 : vec3(1.0, 0.25, 0.2));
  float cell = lane * step(0.12, sx) * step(sx, 0.88);
  vec3 c = led * cell * (on > 0.5 ? 1.0 : 0.07);
  if (abs((si + 0.5) / segs - hold) < 0.5 / segs) c = max(c, vec3(1.0) * cell);
  o_color = vec4(c, 1.0);
}"#,
    // 7 starfield tunnel, speed follows bass
    r#"void main() {
  vec2 p = (v_uv - 0.5) * u_res / min(u_res.x, u_res.y);
  vec3 c = vec3(0.0);
  float speed = u_time * (0.6 + 2.5 * u_lvl.x);
  for (int layer = 0; layer < 4; layer++) {
    float depth = fract(float(layer) * 0.25 + speed * 0.12);
    float scale = mix(18.0, 0.6, depth);
    vec2 q = p * scale + float(layer) * 7.3;
    vec2 id = floor(q); vec2 f = fract(q) - 0.5;
    float h = hash(id + float(layer));
    vec2 off = vec2(hash(id + 3.1), hash(id + 5.7)) - 0.5;
    float d = length(f - off * 0.6);
    float star = smoothstep(0.06 * depth + 0.01, 0.0, d) * step(0.75, h);
    c += pal(h) * star * depth * (1.0 + 2.0 * u_lvl.z);
  }
  o_color = vec4(c, 1.0);
}"#,
    // 8 plasma field
    r#"void main() {
  vec2 p = (v_uv - 0.5) * u_res / min(u_res.x, u_res.y) * 3.0;
  float t = u_time * (0.25 + 0.6 * u_lvl.y);
  float v = sin(p.x * 1.7 + t) + sin(p.y * 1.3 - t * 1.1) + sin((p.x + p.y) * 1.1 + t * 0.7) + sin(length(p) * (2.0 + 2.0 * u_lvl.x) - t * 1.5);
  float k = 0.5 + 0.5 * sin(v * 1.5);
  float ridge = pow(k, 3.0);
  vec3 c = pal(k) * ridge * (0.55 + 0.6 * u_lvl.w);
  o_color = vec4(c, 1.0);
}"#,
    // 9 aurora drift
    r#"void main() {
  vec2 uv = v_uv; vec3 c = vec3(0.0);
  for (int i = 0; i < 4; i++) {
    float fi = float(i);
    float x = uv.x * (1.5 + fi * 0.4) + u_time * (0.03 + fi * 0.01);
    float n = noise(vec2(x * 3.0, fi * 4.0 + u_time * 0.1));
    float y = 0.35 + 0.12 * fi + 0.12 * n + 0.05 * spec(fract(uv.x + fi * 0.21));
    float band = exp(-pow((uv.y - y) * (26.0 - 8.0 * u_lvl.y), 2.0));
    c += pal(fi / 3.0) * band * (0.18 + 0.4 * spec(fi / 4.0 + 0.1));
  }
  o_color = vec4(c, 1.0);
}"#,
];

/// Spectrum / meter analysis for the classic styles (from the shared audio frame).
pub struct ClassicAudio {
    pub spec: [f32; NB],
    pub peak: [f32; NB],
    peak_vel: [f32; NB],
    floor: [f32; NB],
    top: [f32; NB],
    pub wave: [f32; NW],
    pub wave2: [f32; NW],
    pub meter: [f32; 2],
    pub hold: [f32; 2],
    hold_t: [f32; 2],
    pub lvl: [f32; 4],
    /// travel (time weighted by bass), beat phase, kick envelope, beat count: the last three are set by the caller
    pub sync: [f32; 4],
    edges: [usize; NB + 1],
}

impl Default for ClassicAudio {
    fn default() -> Self {
        Self::new()
    }
}

impl ClassicAudio {
    pub fn new() -> Self {
        let mut edges = [0usize; NB + 1];
        for (i, e) in edges.iter_mut().enumerate() {
            *e = (1.5 * (480.0f32 / 1.5).powf(i as f32 / NB as f32)).round() as usize;
        }
        for i in 1..=NB {
            if edges[i] <= edges[i - 1] {
                edges[i] = edges[i - 1] + 1;
            }
        }
        ClassicAudio {
            spec: [0.0; NB],
            peak: [0.0; NB],
            peak_vel: [0.0; NB],
            floor: [0.0; NB],
            top: [0.2; NB],
            wave: [0.0; NW],
            wave2: [0.0; NW],
            meter: [0.0; 2],
            hold: [0.0; 2],
            hold_t: [0.0; 2],
            lvl: [0.0; 4],
            sync: [0.0; 4],
            edges,
        }
    }

    pub fn update(&mut self, a: &AudioFrame, dt: f32) {
        let dt = dt.clamp(0.001, 0.1);
        let att = 1.0 - (-dt / 0.03).exp();
        let rel = 1.0 - (-dt / 0.2).exp();
        for b in 0..NB {
            let (s, e) = (self.edges[b].min(SPECTRUM_BINS - 1), self.edges[b + 1].min(SPECTRUM_BINS));
            let mut m = 0.0f32;
            for j in s..e.max(s + 1) {
                m = m.max(0.5 * (a.spec[0][j.min(SPECTRUM_BINS - 1)] + a.spec[1][j.min(SPECTRUM_BINS - 1)]));
            }
            let v = ((20.0 * (m + 1e-4).log10() + 20.0) / 50.0).clamp(0.0, 1.0);
            // gentle auto-range so quiet and loud masters both fill the display
            self.floor[b] += (v - self.floor[b]) * (1.0 - (-dt / 4.0).exp());
            self.top[b] = (self.top[b] * (-dt / 6.0).exp()).max(v).max(self.floor[b] * 0.5 + 0.25);
            let lo = self.floor[b] * 0.5;
            let target = ((v - lo) / (self.top[b] - lo)).clamp(0.0, 1.0);
            let k = if target > self.spec[b] { att } else { rel };
            self.spec[b] += (target - self.spec[b]) * k;
            // falling peak caps with gravity
            if self.spec[b] >= self.peak[b] {
                self.peak[b] = self.spec[b];
                self.peak_vel[b] = 0.0;
            } else {
                self.peak_vel[b] += dt * 1.2;
                self.peak[b] = (self.peak[b] - self.peak_vel[b] * dt).max(self.spec[b]);
            }
        }
        let step = WAVE_SAMPLES as f32 / NW as f32;
        for i in 0..NW {
            let j = ((i as f32 * step) as usize).min(WAVE_SAMPLES - 1);
            self.wave[i] = (a.wave[0][j] / 128.0).clamp(-1.0, 1.0);
            self.wave2[i] = (a.wave[1][j] / 128.0).clamp(-1.0, 1.0);
        }
        for ch in 0..2 {
            let rms = (a.wave[ch].iter().map(|v| (v / 128.0) * (v / 128.0)).sum::<f32>() / WAVE_SAMPLES as f32).sqrt();
            let db = 20.0 * (rms + 1e-5).log10();
            let v = ((db + 42.0) / 42.0).clamp(0.0, 1.0);
            let k = if v > self.meter[ch] { att } else { rel };
            self.meter[ch] += (v - self.meter[ch]) * k;
            if self.meter[ch] >= self.hold[ch] {
                self.hold[ch] = self.meter[ch];
                self.hold_t[ch] = 1.2;
            } else {
                self.hold_t[ch] -= dt;
                if self.hold_t[ch] < 0.0 {
                    self.hold[ch] = (self.hold[ch] - dt * 0.6).max(self.meter[ch]);
                }
            }
        }
        let avg = |a: usize, b: usize, s: &[f32]| s[a..b].iter().sum::<f32>() / (b - a) as f32;
        self.lvl = [avg(0, 10, &self.spec), avg(10, 36, &self.spec), avg(36, NB, &self.spec), avg(0, NB, &self.spec)];
        self.sync[0] += dt * (0.35 + 1.3 * self.lvl[0]);
    }
}

#[derive(Clone)]
struct StyleProg {
    p: glow::NativeProgram,
    spec: Option<glow::NativeUniformLocation>,
    peak: Option<glow::NativeUniformLocation>,
    wave: Option<glow::NativeUniformLocation>,
    wave2: Option<glow::NativeUniformLocation>,
    lvl: Option<glow::NativeUniformLocation>,
    sync: Option<glow::NativeUniformLocation>,
    meter: Option<glow::NativeUniformLocation>,
    hold: Option<glow::NativeUniformLocation>,
    c1: Option<glow::NativeUniformLocation>,
    c2: Option<glow::NativeUniformLocation>,
    time: Option<glow::NativeUniformLocation>,
    res: Option<glow::NativeUniformLocation>,
    prev: Option<glow::NativeUniformLocation>,
}

/// GPU side of one classic layer (programs compiled lazily per style).
pub struct ClassicRenderer {
    gl: glow::Context,
    vs: glow::NativeShader,
    vao: glow::NativeVertexArray,
    progs: Vec<Option<StyleProg>>,
    hist: [Option<(glow::NativeTexture, glow::NativeFramebuffer, i32, i32)>; 2],
    pub log: Vec<String>,
}

impl ClassicRenderer {
    /// # Safety
    /// GLES 3 context current.
    pub unsafe fn new(gl: glow::Context) -> Result<Self, String> {
        let vs = gl.create_shader(glow::VERTEX_SHADER)?;
        gl.shader_source(vs, VS);
        gl.compile_shader(vs);
        if !gl.get_shader_compile_status(vs) {
            return Err(gl.get_shader_info_log(vs));
        }
        let vao = gl.create_vertex_array()?;
        let vbo = gl.create_buffer()?;
        gl.bind_vertex_array(Some(vao));
        gl.bind_buffer(glow::ARRAY_BUFFER, Some(vbo));
        let quad: [f32; 8] = [-1.0, -1.0, 1.0, -1.0, -1.0, 1.0, 1.0, 1.0];
        gl.buffer_data_u8_slice(glow::ARRAY_BUFFER, std::slice::from_raw_parts(quad.as_ptr() as *const u8, 32), glow::STATIC_DRAW);
        gl.enable_vertex_attrib_array(0);
        gl.vertex_attrib_pointer_f32(0, 2, glow::FLOAT, false, 8, 0);
        gl.bind_vertex_array(None);
        Ok(ClassicRenderer { gl, vs, vao, progs: (0..STYLE_COUNT).map(|_| None).collect(), hist: [None, None], log: Vec::new() })
    }

    unsafe fn prog(&mut self, style: usize) -> Option<&StyleProg> {
        if self.progs[style].is_none() {
            let gl = &self.gl;
            let src = style_source(style);
            let fs = gl.create_shader(glow::FRAGMENT_SHADER).ok()?;
            gl.shader_source(fs, &src);
            gl.compile_shader(fs);
            if !gl.get_shader_compile_status(fs) {
                self.log.push(format!("classic style {style} failed: {}", gl.get_shader_info_log(fs)));
                return None;
            }
            let p = gl.create_program().ok()?;
            gl.attach_shader(p, self.vs);
            gl.attach_shader(p, fs);
            gl.link_program(p);
            gl.delete_shader(fs);
            if !gl.get_program_link_status(p) {
                self.log.push(format!("classic style {style} link failed: {}", gl.get_program_info_log(p)));
                return None;
            }
            let l = |n: &str| gl.get_uniform_location(p, n);
            self.progs[style] = Some(StyleProg {
                spec: l("u_spec"),
                peak: l("u_peak"),
                wave: l("u_wave"),
                wave2: l("u_wave2"),
                lvl: l("u_lvl"),
                sync: l("u_sync"),
                meter: l("u_meter"),
                hold: l("u_hold"),
                c1: l("u_c1"),
                c2: l("u_c2"),
                time: l("u_time"),
                res: l("u_res"),
                prev: l("u_prev"),
                p,
            });
        }
        self.progs[style].as_ref()
    }

    unsafe fn ensure_hist(&mut self, w: i32, h: i32) {
        let gl = &self.gl;
        for slot in self.hist.iter_mut() {
            let ok = slot.map(|(_, _, tw, th)| tw == w && th == h).unwrap_or(false);
            if ok {
                continue;
            }
            let tex = gl.create_texture().unwrap();
            gl.bind_texture(glow::TEXTURE_2D, Some(tex));
            gl.tex_image_2d(glow::TEXTURE_2D, 0, glow::RGBA8 as i32, w, h, 0, glow::RGBA, glow::UNSIGNED_BYTE, glow::PixelUnpackData::Slice(None));
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MIN_FILTER, glow::LINEAR as i32);
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MAG_FILTER, glow::LINEAR as i32);
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE as i32);
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE as i32);
            let fbo = gl.create_framebuffer().unwrap();
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(fbo));
            gl.framebuffer_texture_2d(glow::FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, Some(tex), 0);
            gl.clear_color(0.0, 0.0, 0.0, 1.0);
            gl.clear(glow::COLOR_BUFFER_BIT);
            *slot = Some((tex, fbo, w, h));
        }
    }

    /// Render `style` into `target` (fbo, w, h) or the screen when None.
    pub fn render(&mut self, style: i32, au: &ClassicAudio, palette: [[f32; 3]; 2], time: f32, target: Option<(glow::NativeFramebuffer, i32, i32)>, screen: (i32, i32)) {
        let style = style.clamp(0, STYLE_COUNT - 1) as usize;
        let (w, h) = target.map(|t| (t.1, t.2)).unwrap_or(screen);
        unsafe {
            let waterfall = style == 5;
            if waterfall {
                self.ensure_hist(w.max(16), h.max(16));
            }
            let Some(sp) = self.prog(style).cloned() else { return };
            let gl = &self.gl;
            let draw = |gl: &glow::Context, fbo: Option<glow::NativeFramebuffer>, prev: Option<glow::NativeTexture>| {
                gl.bind_framebuffer(glow::FRAMEBUFFER, fbo);
                gl.viewport(0, 0, w, h);
                gl.disable(glow::BLEND);
                gl.use_program(Some(sp.p));
                gl.uniform_1_f32_slice(sp.spec.as_ref(), &au.spec);
                gl.uniform_1_f32_slice(sp.peak.as_ref(), &au.peak);
                gl.uniform_1_f32_slice(sp.wave.as_ref(), &au.wave);
                gl.uniform_1_f32_slice(sp.wave2.as_ref(), &au.wave2);
                gl.uniform_4_f32_slice(sp.lvl.as_ref(), &au.lvl);
                gl.uniform_4_f32_slice(sp.sync.as_ref(), &au.sync);
                gl.uniform_2_f32(sp.meter.as_ref(), au.meter[0], au.meter[1]);
                gl.uniform_2_f32(sp.hold.as_ref(), au.hold[0], au.hold[1]);
                gl.uniform_3_f32_slice(sp.c1.as_ref(), &palette[0]);
                gl.uniform_3_f32_slice(sp.c2.as_ref(), &palette[1]);
                gl.uniform_1_f32(sp.time.as_ref(), time);
                gl.uniform_2_f32(sp.res.as_ref(), w as f32, h as f32);
                gl.active_texture(glow::TEXTURE0);
                gl.bind_sampler(0, None);
                gl.bind_texture(glow::TEXTURE_2D, prev);
                gl.uniform_1_i32(sp.prev.as_ref(), 0);
                gl.bind_vertex_array(Some(self.vao));
                gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
            };
            if waterfall {
                // history ping-pong: draw into hist[1] reading hist[0], then copy to the target
                let (h0, h1) = (self.hist[0].unwrap(), self.hist[1].unwrap());
                draw(gl, Some(h1.1), Some(h0.0));
                gl.bind_framebuffer(glow::READ_FRAMEBUFFER, Some(h1.1));
                gl.bind_framebuffer(glow::DRAW_FRAMEBUFFER, target.map(|t| t.0));
                gl.blit_framebuffer(0, 0, w, h, 0, 0, w, h, glow::COLOR_BUFFER_BIT, glow::NEAREST);
                self.hist.swap(0, 1);
            } else {
                draw(gl, target.map(|t| t.0), None);
            }
            gl.bind_vertex_array(None);
        }
    }
}

/// GLSL sources for offline validation (milkcheck / tests).
pub fn all_sources() -> Vec<(String, String)> {
    let mut v = vec![("classic.vert".to_string(), VS.to_string())];
    for i in 0..STYLE_COUNT as usize {
        v.push((format!("classic_{i}.frag"), style_source(i)));
    }
    v
}
