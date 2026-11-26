//! OpenGL ES 3.0 renderer for the MilkDrop pipeline.
//!
//! Per frame:
//!  1. motion vectors are drawn onto the previous frame (MilkDrop order)
//!  2. warp pass: prev frame -> current frame through the per-vertex mesh + warp shader
//!  3. blur chain (only levels the active shaders actually sample)
//!  4. custom shapes, custom waves, main wave, borders into the current frame
//!  5. composite shader -> screen (plus a fading snapshot of the previous preset)
//!  6. swap feedback buffers
//!
//! All internal textures use MilkDrop's convention directly: v = 0 is the top of
//! the image and draw-space y = +1 is the bottom, so preset maths needs no flips;
//! only the final composite quad maps MilkDrop's top to the screen's top.

use crate::engine::{Batch, Engine, FrameOut, Prim};
use crate::hlsl::{SamplerBinding, ShaderKind, TexSource, Translated, VS_WARP_COMP};
use glow::HasContext;

const DRAW_VS: &str = r#"#version 300 es
layout(location=0) in vec2 a_pos;
layout(location=1) in vec2 a_uv;
layout(location=2) in vec4 a_color;
uniform vec2 u_offset;
uniform float u_point_size;
out vec2 v_uv;
out vec4 v_color;
void main() {
    v_uv = a_uv;
    v_color = a_color;
    gl_PointSize = u_point_size;
    gl_Position = vec4(a_pos + u_offset, 0.0, 1.0);
}
"#;

const DRAW_FS: &str = r#"#version 300 es
precision mediump float;
in vec2 v_uv;
in vec4 v_color;
uniform sampler2D u_tex;
uniform float u_textured;
out vec4 o_color;
void main() {
    vec4 c = v_color;
    if (u_textured > 0.5) c *= texture(u_tex, v_uv);
    o_color = c;
}
"#;

const BLUR_FS: &str = r#"#version 300 es
precision highp float;
in vec2 v_uv;
in vec2 v_uv_orig;
in vec2 v_pos;
in vec4 v_color;
uniform sampler2D u_src;
uniform vec2 u_dir;
uniform vec2 u_in;
uniform vec2 u_out;
uniform float u_encode;
uniform float u_edge;
out vec4 o_color;
vec3 tap(vec2 p) { return texture(u_src, p).rgb; }
void main() {
    vec3 s = tap(v_uv) * 0.2270270270
           + (tap(v_uv + u_dir * 1.3846153846) + tap(v_uv - u_dir * 1.3846153846)) * 0.3162162162
           + (tap(v_uv + u_dir * 3.2307692308) + tap(v_uv - u_dir * 3.2307692308)) * 0.0702702703;
    s = s * u_in.x + u_in.y;
    if (u_encode > 0.5) {
        if (u_edge > 0.0) {
            float t = min(min(v_uv.x, v_uv.y), min(1.0 - v_uv.x, 1.0 - v_uv.y));
            s *= (1.0 - u_edge) + u_edge * clamp(sqrt(t) * 4.0, 0.0, 1.0);
        }
        s = (s - u_out.x) * u_out.y;
    }
    o_color = vec4(s, 1.0);
}
"#;

const BLIT_FS: &str = r#"#version 300 es
precision mediump float;
in vec2 v_uv;
in vec2 v_uv_orig;
in vec2 v_pos;
in vec4 v_color;
uniform sampler2D u_tex;
uniform float u_alpha;
out vec4 o_color;
void main() { o_color = vec4(texture(u_tex, v_uv).rgb, u_alpha); }
"#;

#[derive(Clone, Copy)]
struct Target {
    tex: glow::NativeTexture,
    fbo: glow::NativeFramebuffer,
    w: i32,
    h: i32,
}

struct Prog {
    p: glow::NativeProgram,
}

impl Prog {
    fn loc(&self, gl: &glow::Context, n: &str) -> Option<glow::NativeUniformLocation> {
        unsafe { gl.get_uniform_location(self.p, n) }
    }
    /// typed shaders expose vec4 uniforms as `<name>_u`
    fn loc_u(&self, gl: &glow::Context, n: &str) -> Option<glow::NativeUniformLocation> {
        self.loc(gl, &format!("{n}_u")).or_else(|| self.loc(gl, n))
    }
}

struct PresetProg {
    prog: Prog,
    c: Vec<Option<glow::NativeUniformLocation>>,
    q: Vec<Option<glow::NativeUniformLocation>>,
    rand_frame: Option<glow::NativeUniformLocation>,
    rand_preset: Option<glow::NativeUniformLocation>,
    aspect: Option<glow::NativeUniformLocation>,
    echo: Option<glow::NativeUniformLocation>,
    md1: Option<glow::NativeUniformLocation>,
    md1f: Option<glow::NativeUniformLocation>,
    samplers: Vec<(Option<glow::NativeUniformLocation>, SamplerBinding)>,
    texsizes: Vec<(Option<glow::NativeUniformLocation>, TexSource)>,
    rots: Vec<(Option<glow::NativeUniformLocation>, usize)>,
    custom: bool,
    max_blur: u8,
}

pub struct Renderer {
    gl: glow::Context,
    pub tex_w: i32,
    pub tex_h: i32,
    screen_w: i32,
    screen_h: i32,
    fb: [Option<Target>; 2],
    blur: [Option<Target>; 3],
    blur_tmp: [Option<Target>; 3],
    snapshot: Option<Target>,
    noise_lq: glow::NativeTexture,
    noise_lq_lite: glow::NativeTexture,
    noise_mq: glow::NativeTexture,
    noise_hq: glow::NativeTexture,
    noisevol_lq: glow::NativeTexture,
    noisevol_hq: glow::NativeTexture,
    user_tex: Option<(glow::NativeTexture, i32, i32)>,
    pending_art: Option<(Vec<u8>, i32, i32)>,
    samplers: [glow::NativeSampler; 4],
    draw_prog: Prog,
    blur_prog: Prog,
    blit_prog: Prog,
    vs: glow::NativeShader,
    warp: Option<PresetProg>,
    comp: Option<PresetProg>,
    mesh_vao: glow::NativeVertexArray,
    mesh_vbo: glow::NativeBuffer,
    mesh_ibo: glow::NativeBuffer,
    mesh_dims: (usize, usize),
    mesh_index_count: i32,
    mesh_scratch: Vec<f32>,
    dyn_vao: glow::NativeVertexArray,
    dyn_vbo: glow::NativeBuffer,
    dyn_scratch: Vec<f32>,
    quad_vao: glow::NativeVertexArray,
    quad_vbo: glow::NativeBuffer,
    generation: u64,
    fade: f32,
    pub fade_secs: f32,
    pub max_tex: i32,
    pub log: Vec<String>,
    /// render the composite into this framebuffer (layer mixing) instead of the screen
    pub output: Option<(glow::NativeFramebuffer, i32, i32)>,
}

fn f32_bytes(v: &[f32]) -> &[u8] {
    unsafe { std::slice::from_raw_parts(v.as_ptr() as *const u8, std::mem::size_of_val(v)) }
}

fn u32_bytes(v: &[u32]) -> &[u8] {
    unsafe { std::slice::from_raw_parts(v.as_ptr() as *const u8, std::mem::size_of_val(v)) }
}

unsafe fn compile(gl: &glow::Context, kind: u32, src: &str) -> Result<glow::NativeShader, String> {
    let s = gl.create_shader(kind)?;
    gl.shader_source(s, src);
    gl.compile_shader(s);
    if !gl.get_shader_compile_status(s) {
        let log = gl.get_shader_info_log(s);
        gl.delete_shader(s);
        return Err(log);
    }
    Ok(s)
}

unsafe fn link(gl: &glow::Context, vs: glow::NativeShader, fs_src: &str) -> Result<Prog, String> {
    let fs = compile(gl, glow::FRAGMENT_SHADER, fs_src)?;
    let p = gl.create_program()?;
    gl.attach_shader(p, vs);
    gl.attach_shader(p, fs);
    gl.link_program(p);
    gl.detach_shader(p, vs);
    gl.detach_shader(p, fs);
    gl.delete_shader(fs);
    if !gl.get_program_link_status(p) {
        let log = gl.get_program_info_log(p);
        gl.delete_program(p);
        return Err(log);
    }
    Ok(Prog { p })
}

/// Tileable value noise, `zoom` = lattice cell size in texels (1 = white noise).
fn noise_2d(size: usize, zoom: usize, seed: u64) -> Vec<u8> {
    let mut rng = seed | 1;
    let mut next = move || {
        rng ^= rng << 13;
        rng ^= rng >> 7;
        rng ^= rng << 17;
        (rng & 0xFF) as f32 / 255.0
    };
    let cells = (size / zoom.max(1)).max(1);
    let lattice: Vec<[f32; 4]> = (0..cells * cells).map(|_| [next(), next(), next(), next()]).collect();
    let mut out = vec![0u8; size * size * 4];
    let sm = |t: f32| t * t * (3.0 - 2.0 * t);
    for y in 0..size {
        for x in 0..size {
            let fx = x as f32 / zoom as f32;
            let fy = y as f32 / zoom as f32;
            let (x0, y0) = (fx as usize % cells, fy as usize % cells);
            let (x1, y1) = ((x0 + 1) % cells, (y0 + 1) % cells);
            let (tx, ty) = (sm(fx.fract()), sm(fy.fract()));
            for c in 0..4 {
                let a = lattice[y0 * cells + x0][c];
                let b = lattice[y0 * cells + x1][c];
                let cc = lattice[y1 * cells + x0][c];
                let d = lattice[y1 * cells + x1][c];
                let v = (a + (b - a) * tx) + ((cc + (d - cc) * tx) - (a + (b - a) * tx)) * ty;
                out[(y * size + x) * 4 + c] = (v * 255.0) as u8;
            }
        }
    }
    out
}

fn noise_3d(size: usize, zoom: usize, seed: u64) -> Vec<u8> {
    let mut rng = seed | 1;
    let mut next = move || {
        rng ^= rng << 13;
        rng ^= rng >> 7;
        rng ^= rng << 17;
        (rng & 0xFF) as f32 / 255.0
    };
    let cells = (size / zoom.max(1)).max(1);
    let lattice: Vec<[f32; 4]> = (0..cells * cells * cells).map(|_| [next(), next(), next(), next()]).collect();
    let mut out = vec![0u8; size * size * size * 4];
    let sm = |t: f32| t * t * (3.0 - 2.0 * t);
    let li = |x: usize, y: usize, z: usize| (z * cells + y) * cells + x;
    for z in 0..size {
        for y in 0..size {
            for x in 0..size {
                let f = [x as f32 / zoom as f32, y as f32 / zoom as f32, z as f32 / zoom as f32];
                let i0 = [f[0] as usize % cells, f[1] as usize % cells, f[2] as usize % cells];
                let i1 = [(i0[0] + 1) % cells, (i0[1] + 1) % cells, (i0[2] + 1) % cells];
                let t = [sm(f[0].fract()), sm(f[1].fract()), sm(f[2].fract())];
                for c in 0..4 {
                    let l = |a: f32, b: f32, t: f32| a + (b - a) * t;
                    let v00 = l(lattice[li(i0[0], i0[1], i0[2])][c], lattice[li(i1[0], i0[1], i0[2])][c], t[0]);
                    let v10 = l(lattice[li(i0[0], i1[1], i0[2])][c], lattice[li(i1[0], i1[1], i0[2])][c], t[0]);
                    let v01 = l(lattice[li(i0[0], i0[1], i1[2])][c], lattice[li(i1[0], i0[1], i1[2])][c], t[0]);
                    let v11 = l(lattice[li(i0[0], i1[1], i1[2])][c], lattice[li(i1[0], i1[1], i1[2])][c], t[0]);
                    let v = l(l(v00, v10, t[1]), l(v01, v11, t[1]), t[2]);
                    out[((z * size + y) * size + x) * 4 + c] = (v * 255.0) as u8;
                }
            }
        }
    }
    out
}

impl Renderer {
    /// # Safety
    /// A GLES 3 context must be current on this thread for the renderer's whole life.
    pub unsafe fn new(gl: glow::Context) -> Result<Renderer, String> {
        let vs = compile(&gl, glow::VERTEX_SHADER, VS_WARP_COMP)?;
        let dvs = compile(&gl, glow::VERTEX_SHADER, DRAW_VS)?;
        let draw_prog = {
            let fs = compile(&gl, glow::FRAGMENT_SHADER, DRAW_FS)?;
            let p = gl.create_program()?;
            gl.attach_shader(p, dvs);
            gl.attach_shader(p, fs);
            gl.link_program(p);
            if !gl.get_program_link_status(p) {
                return Err(gl.get_program_info_log(p));
            }
            gl.delete_shader(fs);
            gl.delete_shader(dvs);
            Prog { p }
        };
        let blur_prog = link(&gl, vs, BLUR_FS)?;
        let blit_prog = link(&gl, vs, BLIT_FS)?;

        let mk_tex2d = |data: &[u8], size: i32| -> Result<glow::NativeTexture, String> {
            let t = gl.create_texture()?;
            gl.bind_texture(glow::TEXTURE_2D, Some(t));
            gl.tex_image_2d(glow::TEXTURE_2D, 0, glow::RGBA8 as i32, size, size, 0, glow::RGBA, glow::UNSIGNED_BYTE, glow::PixelUnpackData::Slice(Some(data)));
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MIN_FILTER, glow::LINEAR as i32);
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MAG_FILTER, glow::LINEAR as i32);
            Ok(t)
        };
        let mk_tex3d = |data: &[u8], size: i32| -> Result<glow::NativeTexture, String> {
            let t = gl.create_texture()?;
            gl.bind_texture(glow::TEXTURE_3D, Some(t));
            gl.tex_image_3d(glow::TEXTURE_3D, 0, glow::RGBA8 as i32, size, size, size, 0, glow::RGBA, glow::UNSIGNED_BYTE, glow::PixelUnpackData::Slice(Some(data)));
            gl.tex_parameter_i32(glow::TEXTURE_3D, glow::TEXTURE_MIN_FILTER, glow::LINEAR as i32);
            gl.tex_parameter_i32(glow::TEXTURE_3D, glow::TEXTURE_MAG_FILTER, glow::LINEAR as i32);
            Ok(t)
        };
        let noise_lq = mk_tex2d(&noise_2d(256, 1, 11), 256)?;
        let noise_lq_lite = mk_tex2d(&noise_2d(32, 1, 12), 32)?;
        let noise_mq = mk_tex2d(&noise_2d(256, 4, 13), 256)?;
        let noise_hq = mk_tex2d(&noise_2d(256, 8, 14), 256)?;
        let noisevol_lq = mk_tex3d(&noise_3d(32, 1, 15), 32)?;
        let noisevol_hq = mk_tex3d(&noise_3d(32, 4, 16), 32)?;

        let mut samplers = Vec::new();
        for i in 0..4 {
            let s = gl.create_sampler()?;
            let linear = i & 2 != 0;
            let wrap = i & 1 != 0;
            let f = if linear { glow::LINEAR } else { glow::NEAREST } as i32;
            let w = if wrap { glow::REPEAT } else { glow::CLAMP_TO_EDGE } as i32;
            gl.sampler_parameter_i32(s, glow::TEXTURE_MIN_FILTER, f);
            gl.sampler_parameter_i32(s, glow::TEXTURE_MAG_FILTER, f);
            gl.sampler_parameter_i32(s, glow::TEXTURE_WRAP_S, w);
            gl.sampler_parameter_i32(s, glow::TEXTURE_WRAP_T, w);
            gl.sampler_parameter_i32(s, glow::TEXTURE_WRAP_R, w);
            samplers.push(s);
        }

        // warp mesh: pos(2) uv(2) color(4) uv_orig(2)
        let mesh_vao = gl.create_vertex_array()?;
        let mesh_vbo = gl.create_buffer()?;
        let mesh_ibo = gl.create_buffer()?;
        gl.bind_vertex_array(Some(mesh_vao));
        gl.bind_buffer(glow::ARRAY_BUFFER, Some(mesh_vbo));
        gl.bind_buffer(glow::ELEMENT_ARRAY_BUFFER, Some(mesh_ibo));
        let stride = 10 * 4;
        gl.enable_vertex_attrib_array(0);
        gl.vertex_attrib_pointer_f32(0, 2, glow::FLOAT, false, stride, 0);
        gl.enable_vertex_attrib_array(1);
        gl.vertex_attrib_pointer_f32(1, 2, glow::FLOAT, false, stride, 8);
        gl.enable_vertex_attrib_array(2);
        gl.vertex_attrib_pointer_f32(2, 4, glow::FLOAT, false, stride, 16);
        gl.enable_vertex_attrib_array(3);
        gl.vertex_attrib_pointer_f32(3, 2, glow::FLOAT, false, stride, 32);

        // dynamic batches: pos(2) uv(2) color(4)
        let dyn_vao = gl.create_vertex_array()?;
        let dyn_vbo = gl.create_buffer()?;
        gl.bind_vertex_array(Some(dyn_vao));
        gl.bind_buffer(glow::ARRAY_BUFFER, Some(dyn_vbo));
        let stride = 8 * 4;
        gl.enable_vertex_attrib_array(0);
        gl.vertex_attrib_pointer_f32(0, 2, glow::FLOAT, false, stride, 0);
        gl.enable_vertex_attrib_array(1);
        gl.vertex_attrib_pointer_f32(1, 2, glow::FLOAT, false, stride, 8);
        gl.enable_vertex_attrib_array(2);
        gl.vertex_attrib_pointer_f32(2, 4, glow::FLOAT, false, stride, 16);

        // full-screen quad, same layout as the mesh; filled per use
        let quad_vao = gl.create_vertex_array()?;
        let quad_vbo = gl.create_buffer()?;
        gl.bind_vertex_array(Some(quad_vao));
        gl.bind_buffer(glow::ARRAY_BUFFER, Some(quad_vbo));
        let stride = 10 * 4;
        gl.enable_vertex_attrib_array(0);
        gl.vertex_attrib_pointer_f32(0, 2, glow::FLOAT, false, stride, 0);
        gl.enable_vertex_attrib_array(1);
        gl.vertex_attrib_pointer_f32(1, 2, glow::FLOAT, false, stride, 8);
        gl.enable_vertex_attrib_array(2);
        gl.vertex_attrib_pointer_f32(2, 4, glow::FLOAT, false, stride, 16);
        gl.enable_vertex_attrib_array(3);
        gl.vertex_attrib_pointer_f32(3, 2, glow::FLOAT, false, stride, 32);
        gl.bind_vertex_array(None);

        Ok(Renderer {
            gl,
            tex_w: 0,
            tex_h: 0,
            screen_w: 1,
            screen_h: 1,
            fb: [None, None],
            blur: [None; 3],
            blur_tmp: [None; 3],
            snapshot: None,
            noise_lq,
            noise_lq_lite,
            noise_mq,
            noise_hq,
            noisevol_lq,
            noisevol_hq,
            user_tex: None,
            pending_art: None,
            samplers: [samplers[0], samplers[1], samplers[2], samplers[3]],
            draw_prog,
            blur_prog,
            blit_prog,
            vs,
            warp: None,
            comp: None,
            mesh_vao,
            mesh_vbo,
            mesh_ibo,
            mesh_dims: (0, 0),
            mesh_index_count: 0,
            mesh_scratch: Vec::new(),
            dyn_vao,
            dyn_vbo,
            dyn_scratch: Vec::new(),
            quad_vao,
            quad_vbo,
            generation: u64::MAX,
            fade: 0.0,
            fade_secs: 2.0,
            max_tex: 1024,
            log: Vec::new(),
            output: None,
        })
    }

    pub fn set_album_art(&mut self, rgba: Vec<u8>, w: i32, h: i32) {
        self.pending_art = Some((rgba, w, h));
    }

    unsafe fn make_target(&self, w: i32, h: i32) -> Result<Target, String> {
        let gl = &self.gl;
        let tex = gl.create_texture()?;
        gl.bind_texture(glow::TEXTURE_2D, Some(tex));
        gl.tex_image_2d(glow::TEXTURE_2D, 0, glow::RGBA8 as i32, w, h, 0, glow::RGBA, glow::UNSIGNED_BYTE, glow::PixelUnpackData::Slice(None));
        gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MIN_FILTER, glow::LINEAR as i32);
        gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MAG_FILTER, glow::LINEAR as i32);
        gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE as i32);
        gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE as i32);
        let fbo = gl.create_framebuffer()?;
        gl.bind_framebuffer(glow::FRAMEBUFFER, Some(fbo));
        gl.framebuffer_texture_2d(glow::FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, Some(tex), 0);
        gl.viewport(0, 0, w, h);
        gl.clear_color(0.0, 0.0, 0.0, 1.0);
        gl.clear(glow::COLOR_BUFFER_BIT);
        Ok(Target { tex, fbo, w, h })
    }

    unsafe fn free_target(&self, t: Option<Target>) {
        if let Some(t) = t {
            self.gl.delete_framebuffer(t.fbo);
            self.gl.delete_texture(t.tex);
        }
    }

    /// Resize for a surface of `w` x `h`. Internal textures keep the screen's aspect
    /// with the long edge capped at `max_tex`.
    pub fn resize(&mut self, w: i32, h: i32) -> Result<(), String> {
        self.screen_w = w.max(1);
        self.screen_h = h.max(1);
        let long = w.max(h).max(1) as f32;
        let k = (self.max_tex as f32 / long).min(1.0);
        let tw = ((w as f32 * k).round() as i32).max(16);
        let th = ((h as f32 * k).round() as i32).max(16);
        if tw == self.tex_w && th == self.tex_h && self.fb[0].is_some() {
            return Ok(());
        }
        unsafe {
            for t in self.fb.iter().chain(self.blur.iter()).chain(self.blur_tmp.iter()) {
                self.free_target(*t);
            }
            let snap = self.snapshot.take();
            self.free_target(snap);
            self.tex_w = tw;
            self.tex_h = th;
            self.fb = [Some(self.make_target(tw, th)?), Some(self.make_target(tw, th)?)];
            for i in 0..3 {
                let s = 2 << i;
                let (bw, bh) = ((tw / s).max(8), (th / s).max(8));
                self.blur[i] = Some(self.make_target(bw, bh)?);
                self.blur_tmp[i] = Some(self.make_target(bw, bh)?);
            }
        }
        Ok(())
    }

    unsafe fn build_preset_prog(&mut self, t: &Translated, custom: bool) -> Result<PresetProg, String> {
        let gl = &self.gl;
        let prog = link(gl, self.vs, &t.glsl)?;
        let c = (0..14).map(|i| prog.loc_u(gl, &format!("_c{i}"))).collect();
        let q = ['a', 'b', 'c', 'd', 'e', 'f', 'g', 'h'].iter().map(|c| prog.loc_u(gl, &format!("_q{c}"))).collect();
        let samplers = t.samplers.iter().map(|b| (prog.loc(gl, &b.uniform), b.clone())).collect();
        let texsizes = t.texsizes.iter().map(|(n, s)| (prog.loc(gl, n), s.clone())).collect();
        let rots = t
            .rot_mats
            .iter()
            .filter_map(|n| crate::hlsl::ROT_NAMES.iter().position(|r| r == n).map(|i| (prog.loc(gl, n), i)))
            .collect();
        Ok(PresetProg {
            rand_frame: prog.loc_u(gl, "rand_frame"),
            rand_preset: prog.loc_u(gl, "rand_preset"),
            aspect: prog.loc(gl, "u_aspect"),
            echo: prog.loc(gl, "_echo"),
            md1: prog.loc(gl, "_md1"),
            md1f: prog.loc(gl, "_md1f"),
            c,
            q,
            samplers,
            texsizes,
            rots,
            custom,
            max_blur: t.max_blur,
            prog,
        })
    }

    fn rebuild_programs(&mut self, engine: &mut Engine) {
        let Some(rt) = engine.current.as_mut() else { return };
        for kind in [ShaderKind::Warp, ShaderKind::Comp] {
            for attempt in 0..2 {
                let (t, custom) = match kind {
                    ShaderKind::Warp => (rt.warp.clone(), rt.warp_is_custom),
                    ShaderKind::Comp => (rt.comp.clone(), rt.comp_is_custom),
                };
                match unsafe { self.build_preset_prog(&t, custom) } {
                    Ok(p) => {
                        self.log.push(format!("built {:?} program for '{}' (custom={})", kind, rt.preset.name, custom));
                        let old = match kind {
                            ShaderKind::Warp => self.warp.replace(p),
                            ShaderKind::Comp => self.comp.replace(p),
                        };
                        if let Some(o) = old {
                            unsafe { self.gl.delete_program(o.prog.p) };
                        }
                        break;
                    }
                    Err(e) => {
                        let msg = format!("{:?} shader for '{}' failed: {}", kind, rt.preset.name, e.lines().take(3).collect::<Vec<_>>().join(" / "));
                        self.log.push(msg);
                        if attempt == 0 && custom {
                            rt.fall_back_shader(kind);
                        } else {
                            break;
                        }
                    }
                }
            }
        }
    }

    unsafe fn bind_preset_uniforms(&self, pp: &PresetProg, out: &FrameOut, main_tex: glow::NativeTexture, main_wrap_override: Option<bool>) {
        let gl = &self.gl;
        gl.use_program(Some(pp.prog.p));
        let u = &out.uniforms;
        for (i, l) in pp.c.iter().enumerate() {
            if l.is_some() {
                gl.uniform_4_f32_slice(l.as_ref(), &u.c[i]);
            }
        }
        for (i, l) in pp.q.iter().enumerate() {
            if l.is_some() {
                gl.uniform_4_f32_slice(l.as_ref(), &u.q[i * 4..i * 4 + 4]);
            }
        }
        gl.uniform_4_f32_slice(pp.rand_frame.as_ref(), &u.rand_frame);
        gl.uniform_4_f32_slice(pp.rand_preset.as_ref(), &u.rand_preset);
        gl.uniform_2_f32(pp.aspect.as_ref(), u.aspect[0], u.aspect[1]);
        gl.uniform_4_f32_slice(pp.echo.as_ref(), &out.echo);
        gl.uniform_4_f32_slice(pp.md1.as_ref(), &out.md1);
        gl.uniform_4_f32_slice(pp.md1f.as_ref(), &out.md1f);
        for (l, i) in &pp.rots {
            gl.uniform_matrix_3x4_f32_slice(l.as_ref(), false, &u.rot[*i]);
        }
        for (unit, (loc, b)) in pp.samplers.iter().enumerate() {
            if loc.is_none() {
                continue;
            }
            let unit = unit as u32;
            gl.active_texture(glow::TEXTURE0 + unit);
            let (target, tex) = self.texture_for(&b.source, main_tex);
            gl.bind_texture(target, Some(tex));
            let wrap = match (&b.source, main_wrap_override) {
                (TexSource::Main, Some(w)) if b.uniform == "sampler_main" => w,
                _ => b.wrap,
            };
            gl.bind_sampler(unit, Some(self.samplers[(b.linear as usize) * 2 + wrap as usize]));
            gl.uniform_1_i32(loc.as_ref(), unit as i32);
        }
        for (loc, src) in &pp.texsizes {
            let (w, h) = self.tex_size_of(src);
            gl.uniform_4_f32(loc.as_ref(), w, h, 1.0 / w, 1.0 / h);
        }
    }

    fn texture_for(&self, s: &TexSource, main_tex: glow::NativeTexture) -> (u32, glow::NativeTexture) {
        match s {
            TexSource::Main => (glow::TEXTURE_2D, main_tex),
            TexSource::Blur(l) => (glow::TEXTURE_2D, self.blur[(*l as usize - 1).min(2)].map(|t| t.tex).unwrap_or(main_tex)),
            TexSource::NoiseLq => (glow::TEXTURE_2D, self.noise_lq),
            TexSource::NoiseLqLite => (glow::TEXTURE_2D, self.noise_lq_lite),
            TexSource::NoiseMq => (glow::TEXTURE_2D, self.noise_mq),
            TexSource::NoiseHq => (glow::TEXTURE_2D, self.noise_hq),
            TexSource::NoiseVolLq => (glow::TEXTURE_3D, self.noisevol_lq),
            TexSource::NoiseVolHq => (glow::TEXTURE_3D, self.noisevol_hq),
            TexSource::User(_) => (glow::TEXTURE_2D, self.user_tex.map(|u| u.0).unwrap_or(self.noise_hq)),
        }
    }

    fn tex_size_of(&self, s: &TexSource) -> (f32, f32) {
        match s {
            TexSource::Main => (self.tex_w as f32, self.tex_h as f32),
            TexSource::Blur(l) => self.blur[(*l as usize - 1).min(2)].map(|t| (t.w as f32, t.h as f32)).unwrap_or((1.0, 1.0)),
            TexSource::NoiseLq | TexSource::NoiseMq | TexSource::NoiseHq => (256.0, 256.0),
            TexSource::NoiseLqLite => (32.0, 32.0),
            TexSource::NoiseVolLq | TexSource::NoiseVolHq => (32.0, 32.0),
            TexSource::User(_) => self.user_tex.map(|u| (u.1 as f32, u.2 as f32)).unwrap_or((256.0, 256.0)),
        }
    }

    unsafe fn upload_mesh(&mut self, out: &FrameOut) {
        let gl = &self.gl;
        let (gw, gh) = (out.grid_w, out.grid_h);
        if self.mesh_dims != (gw, gh) {
            let mut idx: Vec<u32> = Vec::with_capacity(gw * gh * 6);
            for y in 0..gh {
                for x in 0..gw {
                    let a = (y * (gw + 1) + x) as u32;
                    let b = a + 1;
                    let c = a + (gw + 1) as u32;
                    let d = c + 1;
                    idx.extend_from_slice(&[a, b, c, c, b, d]);
                }
            }
            gl.bind_vertex_array(Some(self.mesh_vao));
            gl.bind_buffer(glow::ELEMENT_ARRAY_BUFFER, Some(self.mesh_ibo));
            gl.buffer_data_u8_slice(glow::ELEMENT_ARRAY_BUFFER, u32_bytes(&idx), glow::STATIC_DRAW);
            self.mesh_index_count = idx.len() as i32;
            self.mesh_dims = (gw, gh);
        }
        let n = (gw + 1) * (gh + 1);
        let v = &mut self.mesh_scratch;
        v.clear();
        v.reserve(n * 10);
        for i in 0..n {
            v.extend_from_slice(&[
                out.mesh_pos[i * 2],
                out.mesh_pos[i * 2 + 1],
                out.mesh_uv[i * 2],
                out.mesh_uv[i * 2 + 1],
                1.0,
                1.0,
                1.0,
                1.0,
                out.mesh_uv_orig[i * 2],
                out.mesh_uv_orig[i * 2 + 1],
            ]);
        }
        gl.bind_buffer(glow::ARRAY_BUFFER, Some(self.mesh_vbo));
        gl.buffer_data_u8_slice(glow::ARRAY_BUFFER, f32_bytes(v), glow::STREAM_DRAW);
    }

    /// quad covering the target; `flip` maps MilkDrop top (v=0) to the top of the screen
    unsafe fn draw_quad(&self, flip: bool, colors: Option<&[[f32; 3]; 4]>) {
        let gl = &self.gl;
        let c = |i: usize| colors.map(|c| c[i]).unwrap_or([1.0, 1.0, 1.0]);
        let corners = [(-1.0f32, -1.0f32), (1.0, -1.0), (-1.0, 1.0), (1.0, 1.0)];
        let mut v = Vec::with_capacity(40);
        for (i, (x, y)) in corners.iter().enumerate() {
            let u = x * 0.5 + 0.5;
            let vv = if flip { 0.5 - y * 0.5 } else { y * 0.5 + 0.5 };
            let col = c(i);
            v.extend_from_slice(&[*x, *y, u, vv, col[0], col[1], col[2], 1.0, u, vv]);
        }
        gl.bind_vertex_array(Some(self.quad_vao));
        gl.bind_buffer(glow::ARRAY_BUFFER, Some(self.quad_vbo));
        gl.buffer_data_u8_slice(glow::ARRAY_BUFFER, f32_bytes(&v), glow::STREAM_DRAW);
        gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
    }

    unsafe fn draw_batches(&mut self, batches: &[Batch], prev_tex: glow::NativeTexture) {
        if batches.is_empty() {
            return;
        }
        let v = &mut self.dyn_scratch;
        v.clear();
        for b in batches {
            for p in &b.verts {
                v.extend_from_slice(&[p.x, p.y, p.u, p.v, p.r, p.g, p.b, p.a]);
            }
        }
        let gl = &self.gl;
        gl.use_program(Some(self.draw_prog.p));
        let off = self.draw_prog.loc(gl, "u_offset");
        let ps = self.draw_prog.loc(gl, "u_point_size");
        let textured = self.draw_prog.loc(gl, "u_textured");
        let tex = self.draw_prog.loc(gl, "u_tex");
        gl.active_texture(glow::TEXTURE0);
        gl.bind_texture(glow::TEXTURE_2D, Some(prev_tex));
        gl.bind_sampler(0, Some(self.samplers[3]));
        gl.uniform_1_i32(tex.as_ref(), 0);
        gl.bind_vertex_array(Some(self.dyn_vao));
        gl.bind_buffer(glow::ARRAY_BUFFER, Some(self.dyn_vbo));
        gl.buffer_data_u8_slice(glow::ARRAY_BUFFER, f32_bytes(v), glow::STREAM_DRAW);
        gl.enable(glow::BLEND);
        let (xi, yi) = (2.0 / self.tex_w as f32, 2.0 / self.tex_h as f32);
        let mut first = 0i32;
        for b in batches {
            let n = b.verts.len() as i32;
            if n == 0 {
                continue;
            }
            gl.blend_func(glow::SRC_ALPHA, if b.additive { glow::ONE } else { glow::ONE_MINUS_SRC_ALPHA });
            gl.uniform_1_f32(textured.as_ref(), if b.textured { 1.0 } else { 0.0 });
            gl.uniform_1_f32(ps.as_ref(), b.point_size);
            let mode = match b.prim {
                Prim::TriFan => glow::TRIANGLE_FAN,
                Prim::LineStrip => glow::LINE_STRIP,
                Prim::Lines => glow::LINES,
                Prim::Points => glow::POINTS,
            };
            let offsets: &[(f32, f32)] = if b.thick { &[(0.0, 0.0), (xi, 0.0), (xi, yi), (0.0, yi)] } else { &[(0.0, 0.0)] };
            for (ox, oy) in offsets {
                gl.uniform_2_f32(off.as_ref(), *ox, *oy);
                gl.draw_arrays(mode, first, n);
            }
            first += n;
        }
        gl.disable(glow::BLEND);
    }

    unsafe fn blur_passes(&mut self, levels: u8, src: glow::NativeTexture, out: &FrameOut) {
        let gl = &self.gl;
        gl.use_program(Some(self.blur_prog.p));
        let l_src = self.blur_prog.loc(gl, "u_src");
        let l_dir = self.blur_prog.loc(gl, "u_dir");
        let l_in = self.blur_prog.loc(gl, "u_in");
        let l_out = self.blur_prog.loc(gl, "u_out");
        let l_enc = self.blur_prog.loc(gl, "u_encode");
        let l_edge = self.blur_prog.loc(gl, "u_edge");
        gl.uniform_1_i32(l_src.as_ref(), 0);
        gl.active_texture(glow::TEXTURE0);
        gl.bind_sampler(0, Some(self.samplers[2])); // linear clamp
        let mut input = src;
        let mut in_w = self.tex_w as f32;
        let mut in_h = self.tex_h as f32;
        let mut decode = (1.0f32, 0.0f32);
        for lvl in 0..levels.min(3) as usize {
            let (Some(tmp), Some(dst)) = (self.blur_tmp[lvl], self.blur[lvl]) else { break };
            let (mn, mx) = (out.blur_min[lvl], out.blur_max[lvl]);
            // horizontal: decode input, gaussian, raw output
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(tmp.fbo));
            gl.viewport(0, 0, tmp.w, tmp.h);
            gl.bind_texture(glow::TEXTURE_2D, Some(input));
            gl.uniform_2_f32(l_dir.as_ref(), 1.0 / in_w, 0.0);
            gl.uniform_2_f32(l_in.as_ref(), decode.0, decode.1);
            gl.uniform_1_f32(l_enc.as_ref(), 0.0);
            self.draw_quad(false, None);
            // vertical: gaussian, encode into [min,max]
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(dst.fbo));
            gl.viewport(0, 0, dst.w, dst.h);
            gl.bind_texture(glow::TEXTURE_2D, Some(tmp.tex));
            gl.uniform_2_f32(l_dir.as_ref(), 0.0, 1.0 / tmp.h as f32);
            gl.uniform_2_f32(l_in.as_ref(), 1.0, 0.0);
            gl.uniform_1_f32(l_enc.as_ref(), 1.0);
            gl.uniform_1_f32(l_edge.as_ref(), if lvl == 0 { out.blur1_edge_darken } else { 0.0 });
            gl.uniform_2_f32(l_out.as_ref(), mn, 1.0 / (mx - mn).max(0.001));
            self.draw_quad(false, None);
            input = dst.tex;
            in_w = dst.w as f32;
            in_h = dst.h as f32;
            decode = (mx - mn, mn);
        }
        let _ = in_h;
    }

    /// Render one frame. `engine.step()` must have been called for this frame.
    pub fn render(&mut self, engine: &mut Engine) {
        let (Some(_), Some(_)) = (self.fb[0], self.fb[1]) else { return };
        unsafe {
            if let Some((data, w, h)) = self.pending_art.take() {
                let gl = &self.gl;
                let t = match self.user_tex {
                    Some((t, _, _)) => t,
                    None => gl.create_texture().unwrap(),
                };
                gl.bind_texture(glow::TEXTURE_2D, Some(t));
                gl.tex_image_2d(glow::TEXTURE_2D, 0, glow::RGBA8 as i32, w, h, 0, glow::RGBA, glow::UNSIGNED_BYTE, glow::PixelUnpackData::Slice(Some(&data)));
                gl.generate_mipmap(glow::TEXTURE_2D);
                self.user_tex = Some((t, w, h));
            }

            let gen = engine.out.generation;
            if gen != self.generation {
                // snapshot the outgoing preset's composite so we can cross-fade
                if self.comp.is_some() && self.fade_secs > 0.0 {
                    if self.snapshot.is_none() {
                        self.snapshot = self.make_target(self.tex_w, self.tex_h).ok();
                    }
                    if let (Some(snap), Some(prev)) = (self.snapshot, self.fb[0]) {
                        let gl = &self.gl;
                        gl.bind_framebuffer(glow::FRAMEBUFFER, Some(snap.fbo));
                        gl.viewport(0, 0, snap.w, snap.h);
                        let comp = self.comp.as_ref().unwrap();
                        // program still holds last frame's uniform values
                        gl.use_program(Some(comp.prog.p));
                        for (unit, (loc, b)) in comp.samplers.iter().enumerate() {
                            if loc.is_none() {
                                continue;
                            }
                            gl.active_texture(glow::TEXTURE0 + unit as u32);
                            let (target, tex) = self.texture_for(&b.source, prev.tex);
                            gl.bind_texture(target, Some(tex));
                        }
                        // render as if to the screen so the snapshot is in screen orientation
                        self.draw_quad(true, Some(&engine.out.hue_corners));
                        self.fade = 1.0;
                    }
                }
                self.rebuild_programs(engine);
                self.generation = gen;
            }
            if self.warp.is_none() || self.comp.is_none() {
                return;
            }
            let out = &engine.out;
            let prev = self.fb[0].unwrap();
            let cur = self.fb[1].unwrap();
            let gl = &self.gl;
            gl.disable(glow::DEPTH_TEST);
            gl.disable(glow::CULL_FACE);
            gl.disable(glow::SCISSOR_TEST);
            gl.disable(glow::BLEND);

            // 1. motion vectors onto the previous frame
            if !out.pre_draws.is_empty() {
                gl.bind_framebuffer(glow::FRAMEBUFFER, Some(prev.fbo));
                gl.viewport(0, 0, prev.w, prev.h);
                let pd = out.pre_draws.clone();
                self.draw_batches(&pd, prev.tex);
            }

            // 2. warp
            let gl = &self.gl;
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(cur.fbo));
            gl.viewport(0, 0, cur.w, cur.h);
            let warp_pp = self.warp.as_ref().unwrap();
            let main_wrap = if warp_pp.custom { None } else { Some(out.wrap) };
            self.bind_preset_uniforms(warp_pp, out, prev.tex, main_wrap);
            self.upload_mesh(out);
            let gl = &self.gl;
            gl.bind_vertex_array(Some(self.mesh_vao));
            gl.draw_elements(glow::TRIANGLES, self.mesh_index_count, glow::UNSIGNED_INT, 0);

            // 3. blur
            let levels = self.warp.as_ref().map(|p| p.max_blur).unwrap_or(0).max(self.comp.as_ref().map(|p| p.max_blur).unwrap_or(0));
            if levels > 0 {
                self.blur_passes(levels, cur.tex, &engine.out);
            }

            // 4. shapes / waves / sprites
            let gl = &self.gl;
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(cur.fbo));
            gl.viewport(0, 0, cur.w, cur.h);
            let draws = std::mem::take(&mut engine.out.draws);
            self.draw_batches(&draws, prev.tex);
            engine.out.draws = draws;

            // 5. composite to screen
            let out = &engine.out;
            let gl = &self.gl;
            match self.output {
                Some((fbo, w, h)) => {
                    gl.bind_framebuffer(glow::FRAMEBUFFER, Some(fbo));
                    gl.viewport(0, 0, w, h);
                }
                None => {
                    gl.bind_framebuffer(glow::FRAMEBUFFER, None);
                    gl.viewport(0, 0, self.screen_w, self.screen_h);
                }
            }
            let comp_pp = self.comp.as_ref().unwrap();
            self.bind_preset_uniforms(comp_pp, out, cur.tex, None);
            self.draw_quad(true, Some(&out.hue_corners));

            if self.fade > 0.0 {
                if let Some(snap) = self.snapshot {
                    let gl = &self.gl;
                    gl.use_program(Some(self.blit_prog.p));
                    gl.active_texture(glow::TEXTURE0);
                    gl.bind_texture(glow::TEXTURE_2D, Some(snap.tex));
                    gl.bind_sampler(0, Some(self.samplers[2]));
                    gl.uniform_1_i32(self.blit_prog.loc(gl, "u_tex").as_ref(), 0);
                    let a = self.fade * self.fade * (3.0 - 2.0 * self.fade);
                    gl.uniform_1_f32(self.blit_prog.loc(gl, "u_alpha").as_ref(), a);
                    gl.enable(glow::BLEND);
                    gl.blend_func(glow::SRC_ALPHA, glow::ONE_MINUS_SRC_ALPHA);
                    self.draw_quad(false, None);
                    gl.disable(glow::BLEND);
                }
                let dt = 1.0 / engine.fps.max(1.0);
                self.fade = (self.fade - dt / self.fade_secs.max(0.01)).max(0.0);
            }

            // 6. swap
            self.fb.swap(0, 1);
            let gl = &self.gl;
            gl.bind_vertex_array(None);
            for u in 0..8 {
                gl.bind_sampler(u, None);
            }
        }
    }
}

impl Drop for Renderer {
    fn drop(&mut self) {
        // GL objects die with the context (GLSurfaceView destroys it on pause);
        // we intentionally avoid GL calls here because the context may already be gone.
    }
}
pub mod mapping;
pub mod mixer;
pub mod classic;
pub mod video;
