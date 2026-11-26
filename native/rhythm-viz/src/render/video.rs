//! Video layers: frames decoded by Android (MediaPlayer -> SurfaceTexture) arrive
//! as an external OES texture; this renders them cover-fitted into a layer
//! target with a gentle audio pulse (brightness + zoom on bass).

use glow::HasContext;

/// GL_TEXTURE_EXTERNAL_OES (not exported by glow)
const TEXTURE_EXTERNAL_OES: u32 = 0x8D65;

const VS: &str = r#"#version 300 es
layout(location=0) in vec2 a_pos;
out vec2 v_uv;
void main() { v_uv = a_pos * 0.5 + 0.5; gl_Position = vec4(a_pos, 0.0, 1.0); }
"#;

pub const FS: &str = r#"#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
in vec2 v_uv;
uniform samplerExternalOES u_tex;
uniform mat4 u_st;     // SurfaceTexture transform
uniform vec4 u_fx;     // x: brightness, y: zoom, zw: cover-fit uv scale
out vec4 o_color;
// mappings (fractal mirror etc.) are applied later in the mixer, for every layer kind
void main() {
    vec2 uv = (v_uv - 0.5) * u_fx.zw / u_fx.y + 0.5;
    vec2 t = (u_st * vec4(uv, 0.0, 1.0)).xy;
    o_color = vec4(texture(u_tex, t).rgb * u_fx.x, 1.0);
}
"#;

pub struct VideoGpu {
    gl: glow::Context,
    pub tex: glow::NativeTexture,
    prog: glow::NativeProgram,
    vao: glow::NativeVertexArray,
    l_tex: Option<glow::NativeUniformLocation>,
    l_st: Option<glow::NativeUniformLocation>,
    l_fx: Option<glow::NativeUniformLocation>,
    pub matrix: [f32; 16],
    pub size: (i32, i32),
    pub has_frame: bool,
}

impl VideoGpu {
    /// # Safety
    /// GLES 3 context current.
    pub unsafe fn new(gl: glow::Context) -> Result<VideoGpu, String> {
        let compile = |kind: u32, src: &str| -> Result<glow::NativeShader, String> {
            let s = gl.create_shader(kind)?;
            gl.shader_source(s, src);
            gl.compile_shader(s);
            if !gl.get_shader_compile_status(s) {
                return Err(gl.get_shader_info_log(s));
            }
            Ok(s)
        };
        let vs = compile(glow::VERTEX_SHADER, VS)?;
        let fs = compile(glow::FRAGMENT_SHADER, FS)?;
        let prog = gl.create_program()?;
        gl.attach_shader(prog, vs);
        gl.attach_shader(prog, fs);
        gl.link_program(prog);
        if !gl.get_program_link_status(prog) {
            return Err(gl.get_program_info_log(prog));
        }
        gl.delete_shader(vs);
        gl.delete_shader(fs);
        let tex = gl.create_texture()?;
        gl.bind_texture(TEXTURE_EXTERNAL_OES, Some(tex));
        gl.tex_parameter_i32(TEXTURE_EXTERNAL_OES, glow::TEXTURE_MIN_FILTER, glow::LINEAR as i32);
        gl.tex_parameter_i32(TEXTURE_EXTERNAL_OES, glow::TEXTURE_MAG_FILTER, glow::LINEAR as i32);
        gl.tex_parameter_i32(TEXTURE_EXTERNAL_OES, glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE as i32);
        gl.tex_parameter_i32(TEXTURE_EXTERNAL_OES, glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE as i32);
        let vao = gl.create_vertex_array()?;
        let vbo = gl.create_buffer()?;
        gl.bind_vertex_array(Some(vao));
        gl.bind_buffer(glow::ARRAY_BUFFER, Some(vbo));
        let quad: [f32; 8] = [-1.0, -1.0, 1.0, -1.0, -1.0, 1.0, 1.0, 1.0];
        gl.buffer_data_u8_slice(glow::ARRAY_BUFFER, std::slice::from_raw_parts(quad.as_ptr() as *const u8, 32), glow::STATIC_DRAW);
        gl.enable_vertex_attrib_array(0);
        gl.vertex_attrib_pointer_f32(0, 2, glow::FLOAT, false, 8, 0);
        gl.bind_vertex_array(None);
        let mut identity = [0f32; 16];
        identity[0] = 1.0;
        identity[5] = 1.0;
        identity[10] = 1.0;
        identity[15] = 1.0;
        Ok(VideoGpu {
            l_tex: gl.get_uniform_location(prog, "u_tex"),
            l_st: gl.get_uniform_location(prog, "u_st"),
            l_fx: gl.get_uniform_location(prog, "u_fx"),
            gl,
            tex,
            prog,
            vao,
            matrix: identity,
            size: (16, 9),
            has_frame: false,
        })
    }

    pub fn tex_id(&self) -> u32 {
        self.tex.0.get()
    }

    /// Draw the latest frame into `target` (or the screen). `pulse` 0..1 drives brightness/zoom.
    pub fn render(&self, target: Option<(glow::NativeFramebuffer, i32, i32)>, screen: (i32, i32), pulse: f32) {
        if !self.has_frame {
            return;
        }
        let (w, h) = target.map(|t| (t.1, t.2)).unwrap_or(screen);
        // cover fit: crop the video so it fills the layer without stretching
        let va = self.size.0.max(1) as f32 / self.size.1.max(1) as f32;
        let ta = w.max(1) as f32 / h.max(1) as f32;
        let (sx, sy) = if ta > va { (1.0, va / ta) } else { (ta / va, 1.0) };
        unsafe {
            let gl = &self.gl;
            gl.bind_framebuffer(glow::FRAMEBUFFER, target.map(|t| t.0));
            gl.viewport(0, 0, w, h);
            gl.disable(glow::BLEND);
            gl.use_program(Some(self.prog));
            gl.active_texture(glow::TEXTURE0);
            gl.bind_sampler(0, None);
            gl.bind_texture(TEXTURE_EXTERNAL_OES, Some(self.tex));
            gl.uniform_1_i32(self.l_tex.as_ref(), 0);
            gl.uniform_matrix_4_f32_slice(self.l_st.as_ref(), false, &self.matrix);
            gl.uniform_4_f32(self.l_fx.as_ref(), 0.8 + 0.45 * pulse, 1.0 + 0.05 * pulse, sx, sy);
            gl.bind_vertex_array(Some(self.vao));
            gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
            gl.bind_vertex_array(None);
        }
    }
}
