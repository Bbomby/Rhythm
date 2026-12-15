//! Final compositor for layered visualizers: each layer renders its composite
//! into its own texture; the mixer stacks them on screen with a blend mode,
//! opacity and an optional audio gate (layer fades with bass / mids / treble).

use glow::HasContext;

pub const BLEND_NORMAL: i32 = 0;
pub const BLEND_ADD: i32 = 1;
pub const BLEND_SCREEN: i32 = 2;
pub const BLEND_MULTIPLY: i32 = 3;
pub const BLEND_LIGHTEN: i32 = 4;
pub const BLEND_DARKEN: i32 = 5;
/// luma key: only the layer's bright features show (dark/flat background is transparent)
pub const BLEND_KEY: i32 = 6;

const VS: &str = r#"#version 300 es
layout(location=0) in vec2 a_pos;
out vec2 v_uv;
void main() {
    v_uv = a_pos * 0.5 + 0.5;
    gl_Position = vec4(a_pos, 0.0, 1.0);
}
"#;

/// Largest parallax shift of the top layer, as a share of the screen, at strength 1.
const PARALLAX_SHIFT: f32 = 0.04;

const FS_HEAD: &str = r#"#version 300 es
precision highp float;
in vec2 v_uv;
uniform sampler2D u_tex;
uniform sampler2D u_rd;  // reaction-diffusion state (mapping 15)
uniform int u_map;       // layer mapping (render::mapping), 0 = none
uniform vec4 u_mp;       // x detail 1..6, y time, z beat envelope, w target aspect
uniform vec3 u_ab;       // bass, mids, treble 0..1
uniform vec2 u_mk;       // shared mapping controls: x twist -1..1, y depth (zoom) 0.5..2
uniform float u_g;       // effective opacity (opacity * audio gate)
uniform int u_mode;
uniform float u_auto;    // 1 = auto exposure for overlays
uniform float u_budget;  // 1/sqrt(overlay count) for accumulating modes
uniform int u_video;     // 1 = layer is a video clip
uniform vec3 u_par;      // motion parallax: xy shift of this layer, z zoom that hides the edges
out vec4 o_color;
const vec3 W = vec3(0.299, 0.587, 0.114);
"#;

const FS_MAIN: &str = r#"
void main() {
    vec2 uv = (v_uv - 0.5) * u_par.z + 0.5 + u_par.xy;
    vec3 c = u_map > 0 ? mapped(uv) : texture(u_tex, uv).rgb;
    if (u_video == 1 && u_mode == 6) {
        // video luma key. Footage is often bright across the whole frame (neon tunnels),
        // where the preset key would hide it completely. Never darken the clip, lift dark
        // clips, key relative to the clip's own average, and add a little vibrance so
        // stacked clips keep their colour instead of averaging to grey.
        float avgL = dot(textureLod(u_tex, vec2(0.5), 16.0).rgb, W);
        float gain = clamp(0.3 / max(avgL, 0.04), 1.0, 1.6);
        c = min(c * gain, vec3(1.0));
        float l = dot(c, W);
        float lo = min(avgL * gain + 0.05, 0.85);
        c = clamp(vec3(l) + (c - vec3(l)) * 1.25, 0.0, 1.0);
        o_color = vec4(c, smoothstep(lo, lo + 0.2, l) * u_g);
        return;
    }
    if (u_auto > 0.5) {
        // average brightness of the whole layer from its smallest mip level
        float avgL = dot(textureLod(u_tex, vec2(0.5), 16.0).rgb, W);
        c *= clamp(0.2 / max(avgL, 0.04), 0.35, 1.5);
    }
    if (u_mode == 6) {
        // luma key: bright detail over, background transparent
        float l = dot(c, W);
        float avgL = dot(textureLod(u_tex, vec2(0.5), 16.0).rgb, W);
        float key = clamp(avgL * 1.1 + 0.08, 0.12, 0.6);
        o_color = vec4(c, smoothstep(key, key + 0.25, l) * u_g);
    } else if (u_mode == 0) {
        o_color = vec4(c, u_g);                                             // normal
    } else if (u_mode == 3 || u_mode == 5) {
        o_color = vec4(mix(vec3(1.0), c, u_g), 1.0);                        // multiply / darken
    } else {
        o_color = vec4(c * u_g * u_budget, 1.0);                            // add / screen / lighten
    }
}
"#;

/// Final chromatic-aberration pass: each colour channel jitters with its own band
/// (red = bass, green = mids, blue = treble). No glitch effects.
const CA_FS: &str = r#"#version 300 es
precision mediump float;
in vec2 v_uv;
uniform sampler2D u_tex;
uniform vec3 u_amp;   // pixel displacement r, g, b
uniform vec2 u_px;    // 1 / target size
uniform float u_time;
out vec4 o_color;
void main() {
    vec2 d = v_uv - 0.5;
    float len = length(d);
    vec2 dir = len > 0.0001 ? d / len : vec2(1.0, 0.0);
    vec2 perp = vec2(-dir.y, dir.x);
    float edge = 0.4 + len * 2.2;
    vec2 sway = vec2(cos(u_time * 1.7), sin(u_time * 1.3)) * 0.35;
    float r = texture(u_tex, v_uv + (dir * edge + sway) * u_amp.x * u_px).r;
    float g = texture(u_tex, v_uv + perp * edge * u_amp.y * u_px).g;
    float b = texture(u_tex, v_uv - (dir * edge - sway) * u_amp.z * u_px).b;
    o_color = vec4(r, g, b, 1.0);
}
"#;

/// Blend-effect pass, mirroring the echo and reverb a song is being mixed out through.
/// Mode 0 writes the feedback picture (what trails or smears), mode 1 lays it over the frame.
const FX_FS: &str = r#"#version 300 es
precision mediump float;
in vec2 v_uv;
uniform sampler2D u_cur;
uniform sampler2D u_fb;
uniform int u_mode;
uniform vec4 u_k;     // mode 0: frame gain, feedback gain, feedback zoom, blur radius (uv)
                      // mode 1: smear mix, trail gain
uniform vec2 u_px;
out vec4 o_color;
void main() {
    vec3 cur = texture(u_cur, v_uv).rgb;
    if (u_mode == 0) {
        vec2 q = (v_uv - 0.5) / u_k.z + 0.5;
        vec2 r = u_px * u_k.w;
        vec3 f = texture(u_fb, q).rgb * 0.4
            + (texture(u_fb, q + r).rgb + texture(u_fb, q - r).rgb
            + texture(u_fb, q + vec2(r.x, -r.y)).rgb + texture(u_fb, q + vec2(-r.x, r.y)).rgb) * 0.15;
        // a repeat that has grown past the frame is gone, not smeared along the edge
        vec2 in01 = step(vec2(0.0), q) * step(q, vec2(1.0));
        f *= in01.x * in01.y;
        o_color = vec4(min(cur * u_k.x + f * u_k.y, vec3(1.0)), 1.0);
    } else {
        vec3 f = texture(u_fb, v_uv).rgb;
        vec3 c = mix(cur, f, u_k.x);
        // lighten only: a repeat shows where it is brighter than the frame, so the picture
        // keeps its contrast instead of washing out
        c = max(c, f * u_k.y);
        o_color = vec4(c, 1.0);
    }
}
"#;

/// What the blend-effect pass should draw this frame (all 0 = pass skipped).
#[derive(Clone, Copy, Default)]
pub struct BlendVis {
    /// 0..1 echo strength: how bright the repeating trails are
    pub echo: f32,
    /// true on the frame a new repeat is taken
    pub snap: bool,
    /// 1 right after a repeat, falling until the next one
    pub pulse: f32,
    /// 0..1 reverb amount: how far the picture smears
    pub reverb: f32,
}

fn make_target(gl: &glow::Context, old: Option<LayerTarget>, w: i32, h: i32) -> Option<LayerTarget> {
    if let Some(p) = old {
        if p.w == w && p.h == h {
            return old;
        }
    }
    unsafe {
        let (tex, fbo) = match old {
            Some(t) => (t.tex, t.fbo),
            None => (gl.create_texture().ok()?, gl.create_framebuffer().ok()?),
        };
        gl.bind_texture(glow::TEXTURE_2D, Some(tex));
        gl.tex_image_2d(glow::TEXTURE_2D, 0, glow::RGBA8 as i32, w, h, 0, glow::RGBA, glow::UNSIGNED_BYTE, glow::PixelUnpackData::Slice(None));
        gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MIN_FILTER, glow::LINEAR as i32);
        gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MAG_FILTER, glow::LINEAR as i32);
        gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE as i32);
        gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE as i32);
        gl.bind_framebuffer(glow::FRAMEBUFFER, Some(fbo));
        gl.framebuffer_texture_2d(glow::FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, Some(tex), 0);
        Some(LayerTarget { tex, fbo, w, h })
    }
}

#[derive(Clone, Copy)]
pub struct LayerTarget {
    pub tex: glow::NativeTexture,
    pub fbo: glow::NativeFramebuffer,
    pub w: i32,
    pub h: i32,
}

pub struct Mixer {
    gl: glow::Context,
    prog: glow::NativeProgram,
    vao: glow::NativeVertexArray,
    _vbo: glow::NativeBuffer,
    l_tex: Option<glow::NativeUniformLocation>,
    l_g: Option<glow::NativeUniformLocation>,
    l_mode: Option<glow::NativeUniformLocation>,
    l_auto: Option<glow::NativeUniformLocation>,
    l_budget: Option<glow::NativeUniformLocation>,
    l_video: Option<glow::NativeUniformLocation>,
    l_rd: Option<glow::NativeUniformLocation>,
    l_map: Option<glow::NativeUniformLocation>,
    l_mp: Option<glow::NativeUniformLocation>,
    l_ab: Option<glow::NativeUniformLocation>,
    l_par: Option<glow::NativeUniformLocation>,
    l_mk: Option<glow::NativeUniformLocation>,
    /// Motion parallax: tilt x, y in -1..1 and strength (0 = off). Layers further up the stack
    /// shift more than the base, which is what gives the stack its depth.
    pub parallax: [f32; 3],
    rd: Option<crate::render::mapping::ReactionDiffusion>,
    rd_failed: bool,
    /// set when an optional feature could not start (logged by the caller)
    pub last_error: Option<String>,
    pub targets: Vec<LayerTarget>,
    ca_prog: glow::NativeProgram,
    ca_tex: Option<glow::NativeUniformLocation>,
    ca_amp: Option<glow::NativeUniformLocation>,
    ca_px: Option<glow::NativeUniformLocation>,
    ca_time: Option<glow::NativeUniformLocation>,
    post: Option<LayerTarget>,
    fx_prog: glow::NativeProgram,
    fx_cur: Option<glow::NativeUniformLocation>,
    fx_fb: Option<glow::NativeUniformLocation>,
    fx_mode: Option<glow::NativeUniformLocation>,
    fx_k: Option<glow::NativeUniformLocation>,
    fx_px: Option<glow::NativeUniformLocation>,
    /// second full-size target, used when the blend pass is followed by the chromatic pass
    post2: Option<LayerTarget>,
    /// half-size feedback pair holding the trails / smear, and which of the two is current
    fb: [Option<LayerTarget>; 2],
    fb_at: usize,
    fb_live: bool,
    /// Set by the caller before [draw]: the echo / reverb picture for this frame.
    pub blend_vis: BlendVis,
}

/// What the mixer needs to know about one layer this frame.
#[derive(Clone, Copy)]
pub struct LayerMix {
    /// index of the layer's texture in `targets`
    pub target: usize,
    pub blend: i32,
    pub opacity: f32,
    pub auto_exposure: bool,
    /// video clip: uses the video luma key (see FS)
    pub video: bool,
    /// mapping (render::mapping::MAP_*), its 1..6 detail and its clock
    pub map: i32,
    pub detail: i32,
    pub map_time: f32,
    /// shared mapping controls: swirl -1..1 (0 = none) and zoom 0.5..2 (1 = none)
    pub twist: f32,
    pub depth: f32,
}

/// Music for the mappings this frame.
#[derive(Clone, Copy, Default)]
pub struct MapAudio {
    /// bass, mids, treble 0..1
    pub bands: [f32; 3],
    /// beat envelope 0..1
    pub beat: f32,
}

impl Mixer {
    /// # Safety
    /// A GLES 3 context must be current.
    pub unsafe fn new(gl: glow::Context) -> Result<Mixer, String> {
        let vs = gl.create_shader(glow::VERTEX_SHADER)?;
        gl.shader_source(vs, VS);
        gl.compile_shader(vs);
        if !gl.get_shader_compile_status(vs) {
            return Err(gl.get_shader_info_log(vs));
        }
        let fs = gl.create_shader(glow::FRAGMENT_SHADER)?;
        let fs_src = format!("{FS_HEAD}{}{FS_MAIN}", crate::render::mapping::MAP_GLSL);
        gl.shader_source(fs, &fs_src);
        gl.compile_shader(fs);
        if !gl.get_shader_compile_status(fs) {
            return Err(gl.get_shader_info_log(fs));
        }
        let prog = gl.create_program()?;
        gl.attach_shader(prog, vs);
        gl.attach_shader(prog, fs);
        gl.link_program(prog);
        if !gl.get_program_link_status(prog) {
            return Err(gl.get_program_info_log(prog));
        }
        // chromatic aberration program (shares the vertex shader)
        let cfs = gl.create_shader(glow::FRAGMENT_SHADER)?;
        gl.shader_source(cfs, CA_FS);
        gl.compile_shader(cfs);
        if !gl.get_shader_compile_status(cfs) {
            return Err(gl.get_shader_info_log(cfs));
        }
        let ca_prog = gl.create_program()?;
        gl.attach_shader(ca_prog, vs);
        gl.attach_shader(ca_prog, cfs);
        gl.link_program(ca_prog);
        if !gl.get_program_link_status(ca_prog) {
            return Err(gl.get_program_info_log(ca_prog));
        }
        gl.delete_shader(cfs);
        let xfs = gl.create_shader(glow::FRAGMENT_SHADER)?;
        gl.shader_source(xfs, FX_FS);
        gl.compile_shader(xfs);
        if !gl.get_shader_compile_status(xfs) {
            return Err(gl.get_shader_info_log(xfs));
        }
        let fx_prog = gl.create_program()?;
        gl.attach_shader(fx_prog, vs);
        gl.attach_shader(fx_prog, xfs);
        gl.link_program(fx_prog);
        if !gl.get_program_link_status(fx_prog) {
            return Err(gl.get_program_info_log(fx_prog));
        }
        gl.delete_shader(xfs);
        gl.delete_shader(vs);
        gl.delete_shader(fs);
        let vao = gl.create_vertex_array()?;
        let vbo = gl.create_buffer()?;
        gl.bind_vertex_array(Some(vao));
        gl.bind_buffer(glow::ARRAY_BUFFER, Some(vbo));
        let quad: [f32; 8] = [-1.0, -1.0, 1.0, -1.0, -1.0, 1.0, 1.0, 1.0];
        let bytes = std::slice::from_raw_parts(quad.as_ptr() as *const u8, 32);
        gl.buffer_data_u8_slice(glow::ARRAY_BUFFER, bytes, glow::STATIC_DRAW);
        gl.enable_vertex_attrib_array(0);
        gl.vertex_attrib_pointer_f32(0, 2, glow::FLOAT, false, 8, 0);
        gl.bind_vertex_array(None);
        Ok(Mixer {
            l_tex: gl.get_uniform_location(prog, "u_tex"),
            l_g: gl.get_uniform_location(prog, "u_g"),
            l_mode: gl.get_uniform_location(prog, "u_mode"),
            l_auto: gl.get_uniform_location(prog, "u_auto"),
            l_budget: gl.get_uniform_location(prog, "u_budget"),
            l_video: gl.get_uniform_location(prog, "u_video"),
            l_rd: gl.get_uniform_location(prog, "u_rd"),
            l_map: gl.get_uniform_location(prog, "u_map"),
            l_mp: gl.get_uniform_location(prog, "u_mp"),
            l_ab: gl.get_uniform_location(prog, "u_ab"),
            l_par: gl.get_uniform_location(prog, "u_par"),
            l_mk: gl.get_uniform_location(prog, "u_mk"),
            parallax: [0.0; 3],
            rd: None,
            rd_failed: false,
            last_error: None,
            ca_tex: gl.get_uniform_location(ca_prog, "u_tex"),
            ca_amp: gl.get_uniform_location(ca_prog, "u_amp"),
            ca_px: gl.get_uniform_location(ca_prog, "u_px"),
            ca_time: gl.get_uniform_location(ca_prog, "u_time"),
            ca_prog,
            post: None,
            fx_cur: gl.get_uniform_location(fx_prog, "u_cur"),
            fx_fb: gl.get_uniform_location(fx_prog, "u_fb"),
            fx_mode: gl.get_uniform_location(fx_prog, "u_mode"),
            fx_k: gl.get_uniform_location(fx_prog, "u_k"),
            fx_px: gl.get_uniform_location(fx_prog, "u_px"),
            fx_prog,
            post2: None,
            fb: [None, None],
            fb_at: 0,
            fb_live: false,
            blend_vis: BlendVis::default(),
            gl,
            prog,
            vao,
            _vbo: vbo,
            targets: Vec::new(),
        })
    }

    /// Make sure target `i` exists with size `w` x `h`; returns it.
    pub fn target(&mut self, i: usize, w: i32, h: i32) -> Result<LayerTarget, String> {
        unsafe {
            let gl = &self.gl;
            while self.targets.len() <= i {
                let tex = gl.create_texture()?;
                let fbo = gl.create_framebuffer()?;
                self.targets.push(LayerTarget { tex, fbo, w: 0, h: 0 });
            }
            let t = &mut self.targets[i];
            if t.w != w || t.h != h {
                gl.bind_texture(glow::TEXTURE_2D, Some(t.tex));
                gl.tex_image_2d(glow::TEXTURE_2D, 0, glow::RGBA8 as i32, w, h, 0, glow::RGBA, glow::UNSIGNED_BYTE, glow::PixelUnpackData::Slice(None));
                // mipmapped so the mixer can read the layer's average brightness cheaply
                gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MIN_FILTER, glow::LINEAR_MIPMAP_NEAREST as i32);
                gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MAG_FILTER, glow::LINEAR as i32);
                gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE as i32);
                gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE as i32);
                gl.bind_framebuffer(glow::FRAMEBUFFER, Some(t.fbo));
                gl.framebuffer_texture_2d(glow::FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, Some(t.tex), 0);
                t.w = w;
                t.h = h;
            }
            Ok(*t)
        }
    }

    fn ensure_post(&mut self, w: i32, h: i32) -> Option<LayerTarget> {
        if let Some(p) = self.post {
            if p.w == w && p.h == h {
                return Some(p);
            }
        }
        unsafe {
            let gl = &self.gl;
            let (tex, fbo) = match self.post {
                Some(t) => (t.tex, t.fbo),
                None => (gl.create_texture().ok()?, gl.create_framebuffer().ok()?),
            };
            gl.bind_texture(glow::TEXTURE_2D, Some(tex));
            gl.tex_image_2d(glow::TEXTURE_2D, 0, glow::RGBA8 as i32, w, h, 0, glow::RGBA, glow::UNSIGNED_BYTE, glow::PixelUnpackData::Slice(None));
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MIN_FILTER, glow::LINEAR as i32);
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MAG_FILTER, glow::LINEAR as i32);
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE as i32);
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE as i32);
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(fbo));
            gl.framebuffer_texture_2d(glow::FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, Some(tex), 0);
            self.post = Some(LayerTarget { tex, fbo, w, h });
        }
        self.post
    }

    /// Composite the layers to the screen. With `chroma` = Some([amp_r, amp_g, amp_b, time])
    /// the stack is composited off-screen first and finished with the chromatic pass.
    pub fn draw(&mut self, layers: &[LayerMix], screen_w: i32, screen_h: i32, chroma: Option<[f32; 4]>, audio: MapAudio) {
        let vis = self.blend_vis;
        let mut use_fx = vis.echo > 0.002 || vis.reverb > 0.002;
        if use_fx {
            let (fw, fh) = ((screen_w / 2).max(2), (screen_h / 2).max(2));
            self.fb[0] = make_target(&self.gl, self.fb[0], fw, fh);
            self.fb[1] = make_target(&self.gl, self.fb[1], fw, fh);
            if chroma.is_some() {
                self.post2 = make_target(&self.gl, self.post2, screen_w, screen_h);
            }
            use_fx = self.fb[0].is_some() && self.fb[1].is_some() && (chroma.is_none() || self.post2.is_some());
        }
        if !use_fx {
            self.fb_live = false;
        }
        let post = if chroma.is_some() || use_fx { self.ensure_post(screen_w, screen_h) } else { None };
        let use_fx = use_fx && post.is_some();
        // reaction-diffusion only runs while some layer maps through it
        if layers.iter().any(|l| l.map == 15) && !self.rd_failed {
            if self.rd.is_none() {
                match unsafe { crate::render::mapping::ReactionDiffusion::new(&self.gl, VS) } {
                    Ok(r) => self.rd = Some(r),
                    Err(e) => {
                        self.last_error = Some(format!("reaction-diffusion unavailable: {e}"));
                        self.rd_failed = true;
                    }
                }
            }
            if let Some(r) = self.rd.as_mut() {
                unsafe { r.step(&self.gl, self.vao, audio.bands[0], audio.beat, 8) };
            }
        }
        unsafe {
            let gl = &self.gl;
            gl.bind_framebuffer(glow::FRAMEBUFFER, post.map(|p| p.fbo));
            gl.viewport(0, 0, screen_w, screen_h);
            gl.use_program(Some(self.prog));
            gl.bind_vertex_array(Some(self.vao));
            gl.active_texture(glow::TEXTURE0);
            gl.bind_sampler(0, None);
            gl.uniform_1_i32(self.l_tex.as_ref(), 0);
            gl.uniform_1_i32(self.l_rd.as_ref(), 1);
            if let Some(r) = self.rd.as_ref() {
                gl.active_texture(glow::TEXTURE1);
                gl.bind_texture(glow::TEXTURE_2D, Some(r.texture()));
                gl.active_texture(glow::TEXTURE0);
            }
            gl.uniform_3_f32(self.l_ab.as_ref(), audio.bands[0], audio.bands[1], audio.bands[2]);
            let aspect = screen_w.max(1) as f32 / screen_h.max(1) as f32;
            let overlays = layers.len().saturating_sub(1).max(1) as f32;
            gl.uniform_1_f32(self.l_budget.as_ref(), 1.0 / overlays.sqrt());
            for (i, l) in layers.iter().enumerate() {
                let Some(t) = self.targets.get(l.target) else { continue };
                let depth = if layers.len() <= 1 { 0.6 } else { 0.3 + 0.7 * i as f32 / (layers.len() - 1) as f32 };
                let shift = PARALLAX_SHIFT * self.parallax[2].clamp(0.0, 2.0) * depth;
                gl.uniform_3_f32(self.l_par.as_ref(), self.parallax[0] * shift, self.parallax[1] * shift, 1.0 - 2.0 * shift);
                gl.bind_texture(glow::TEXTURE_2D, Some(t.tex));
                gl.generate_mipmap(glow::TEXTURE_2D);
                gl.uniform_1_f32(self.l_auto.as_ref(), if i == 0 || !l.auto_exposure { 0.0 } else { 1.0 });
                gl.uniform_1_i32(self.l_video.as_ref(), if i > 0 && l.video { 1 } else { 0 });
                // reaction-diffusion unavailable on this GPU: use the warp mapping instead
                let map = if l.map == 15 && self.rd.is_none() { 7 } else { l.map };
                gl.uniform_1_i32(self.l_map.as_ref(), map.clamp(0, crate::render::mapping::MAP_COUNT - 1));
                gl.uniform_4_f32(self.l_mp.as_ref(), l.detail.clamp(1, 6) as f32, l.map_time, audio.beat, aspect);
                gl.uniform_2_f32(self.l_mk.as_ref(), l.twist.clamp(-1.0, 1.0), l.depth.clamp(0.5, 2.0));
                let g = l.opacity.clamp(0.0, 1.0);
                if i == 0 {
                    // base layer: opaque (opacity dims it towards black)
                    gl.disable(glow::BLEND);
                    gl.uniform_1_i32(self.l_mode.as_ref(), BLEND_ADD);
                    gl.uniform_1_f32(self.l_g.as_ref(), g);
                    gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
                    continue;
                }
                if g < 0.003 {
                    continue;
                }
                gl.enable(glow::BLEND);
                gl.blend_equation(glow::FUNC_ADD);
                match l.blend {
                    BLEND_ADD => gl.blend_func(glow::ONE, glow::ONE),
                    BLEND_SCREEN => gl.blend_func(glow::ONE, glow::ONE_MINUS_SRC_COLOR),
                    BLEND_MULTIPLY => gl.blend_func(glow::ZERO, glow::SRC_COLOR),
                    BLEND_LIGHTEN => {
                        gl.blend_equation(glow::MAX);
                        gl.blend_func(glow::ONE, glow::ONE);
                    }
                    BLEND_DARKEN => {
                        gl.blend_equation(glow::MIN);
                        gl.blend_func(glow::ONE, glow::ONE);
                    }
                    BLEND_KEY => gl.blend_func(glow::SRC_ALPHA, glow::ONE_MINUS_SRC_ALPHA),
                    _ => gl.blend_func(glow::SRC_ALPHA, glow::ONE_MINUS_SRC_ALPHA),
                }
                gl.uniform_1_i32(self.l_mode.as_ref(), l.blend.clamp(0, 6));
                gl.uniform_1_f32(self.l_g.as_ref(), g);
                gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
            }
            gl.blend_equation(glow::FUNC_ADD);
            gl.disable(glow::BLEND);
            // echo trails / reverb smear over the composited frame
            let mut post = post;
            if let (true, Some(p), Some(f0), Some(f1)) = (use_fx, post, self.fb[0], self.fb[1]) {
                let fb = [f0, f1];
                if !self.fb_live {
                    for t in fb {
                        gl.bind_framebuffer(glow::FRAMEBUFFER, Some(t.fbo));
                        gl.clear_color(0.0, 0.0, 0.0, 1.0);
                        gl.clear(glow::COLOR_BUFFER_BIT);
                    }
                    self.fb_live = true;
                }
                gl.use_program(Some(self.fx_prog));
                gl.uniform_1_i32(self.fx_cur.as_ref(), 0);
                gl.uniform_1_i32(self.fx_fb.as_ref(), 1);
                gl.active_texture(glow::TEXTURE0);
                gl.bind_texture(glow::TEXTURE_2D, Some(p.tex));
                let smear = vis.reverb > 0.002;
                if smear || vis.snap {
                    let (src, dst) = (fb[self.fb_at], fb[1 - self.fb_at]);
                    gl.bind_framebuffer(glow::FRAMEBUFFER, Some(dst.fbo));
                    gl.viewport(0, 0, dst.w, dst.h);
                    gl.active_texture(glow::TEXTURE1);
                    gl.bind_sampler(1, None);
                    gl.bind_texture(glow::TEXTURE_2D, Some(src.tex));
                    gl.uniform_1_i32(self.fx_mode.as_ref(), 0);
                    gl.uniform_2_f32(self.fx_px.as_ref(), 1.0 / dst.w as f32, 1.0 / dst.h as f32);
                    if smear {
                        // the more reverb, the less of each new frame gets in: a longer smear
                        let a = 0.30 - 0.22 * vis.reverb.min(1.0);
                        gl.uniform_4_f32(self.fx_k.as_ref(), a, 1.0 - a, 1.004, 1.6);
                    } else {
                        // each repeat keeps the ones before it, a little larger and dimmer
                        gl.uniform_4_f32(self.fx_k.as_ref(), 0.55, 0.42, 1.10, 0.0);
                    }
                    gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
                    self.fb_at = 1 - self.fb_at;
                }
                let out = if chroma.is_some() { self.post2 } else { None };
                gl.bind_framebuffer(glow::FRAMEBUFFER, out.map(|t| t.fbo));
                gl.viewport(0, 0, screen_w, screen_h);
                gl.active_texture(glow::TEXTURE1);
                gl.bind_sampler(1, None);
                gl.bind_texture(glow::TEXTURE_2D, Some(fb[self.fb_at].tex));
                gl.uniform_1_i32(self.fx_mode.as_ref(), 1);
                gl.uniform_4_f32(self.fx_k.as_ref(), vis.reverb.min(1.0) * 0.5, vis.echo.min(1.0) * (0.45 + 0.4 * vis.pulse), 0.0, 0.0);
                gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
                gl.active_texture(glow::TEXTURE0);
                post = out;
            }
            if let (Some(p), Some(c)) = (post, chroma) {
                gl.bind_framebuffer(glow::FRAMEBUFFER, None);
                gl.viewport(0, 0, screen_w, screen_h);
                gl.use_program(Some(self.ca_prog));
                gl.active_texture(glow::TEXTURE0);
                gl.bind_texture(glow::TEXTURE_2D, Some(p.tex));
                gl.uniform_1_i32(self.ca_tex.as_ref(), 0);
                gl.uniform_3_f32(self.ca_amp.as_ref(), c[0], c[1], c[2]);
                gl.uniform_2_f32(self.ca_px.as_ref(), 1.0 / screen_w.max(1) as f32, 1.0 / screen_h.max(1) as f32);
                gl.uniform_1_f32(self.ca_time.as_ref(), c[3]);
                gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
            }
            gl.bind_vertex_array(None);
        }
    }
}
