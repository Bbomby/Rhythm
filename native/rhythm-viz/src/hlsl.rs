//! Best-effort translator from MilkDrop 2 HLSL (ps_2_0 / ps_3_0 style) warp &
//! composite shaders to GLSL ES 3.00.
//!
//! This is a token-level rewriter, not a full compiler. It handles the idioms
//! MilkDrop presets actually use: float2/3/4 types, lerp/frac/saturate/mul,
//! C-style casts, implicit scalar->vector and vector truncation on assignment,
//! integer literals, the include.fx macros, and the named sampler conventions
//! (`sampler_fw_main`, `sampler_noise_lq`, `sampler_blur1`, user textures...).
//! Shaders that still fail to compile on the device fall back to the built-in
//! MilkDrop 1 style shaders generated from the preset's parameters.

use std::collections::{BTreeMap, BTreeSet, HashMap};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ShaderKind {
    Warp,
    Comp,
}

/// What texture a sampler refers to.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord)]
pub enum TexSource {
    Main,
    Blur(u8),
    NoiseLq,
    NoiseLqLite,
    NoiseMq,
    NoiseHq,
    NoiseVolLq,
    NoiseVolHq,
    /// `rand00`-style or named user texture; the engine substitutes album art / noise.
    User(String),
}

#[derive(Debug, Clone)]
pub struct SamplerBinding {
    pub uniform: String,
    pub source: TexSource,
    pub linear: bool,
    pub wrap: bool,
    pub is_3d: bool,
}

#[derive(Debug, Clone)]
pub struct Translated {
    pub glsl: String,
    pub samplers: Vec<SamplerBinding>,
    /// texsize_* uniforms referenced: (uniform name, texture source)
    pub texsizes: Vec<(String, TexSource)>,
    /// highest blur level used (0..=3)
    pub max_blur: u8,
    /// rot_* matrix uniforms referenced
    pub rot_mats: Vec<String>,
    /// produced by the typed (AST) translator rather than the token rewriter
    pub typed: bool,
    /// why the typed translator was not used (diagnostics)
    pub note: String,
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) enum K {
    Ident,
    Num,
    Punct,
    Ws,
    Pre, // whole preprocessor line, already translated
}

#[derive(Debug, Clone)]
pub(crate) struct T {
    pub(crate) k: K,
    pub(crate) s: String,
}

fn tok(k: K, s: &str) -> T {
    T { k, s: s.to_string() }
}

pub fn strip_comments(src: &str) -> String {
    let b: Vec<char> = src.chars().collect();
    let mut out = String::with_capacity(src.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == '/' && i + 1 < b.len() && b[i + 1] == '/' {
            while i < b.len() && b[i] != '\n' {
                i += 1;
            }
        } else if b[i] == '/' && i + 1 < b.len() && b[i + 1] == '*' {
            i += 2;
            while i + 1 < b.len() && !(b[i] == '*' && b[i + 1] == '/') {
                i += 1;
            }
            i += 2;
            out.push(' ');
        } else {
            out.push(b[i]);
            i += 1;
        }
    }
    out
}

const PUNCT3: [&str; 2] = ["<<=", ">>="];
const PUNCT2: [&str; 18] = [
    "==", "!=", "<=", ">=", "&&", "||", "+=", "-=", "*=", "/=", "%=", "++", "--", "<<", ">>", "&=", "|=", "^=",
];

pub(crate) fn lex(src: &str) -> Vec<T> {
    let c: Vec<char> = src.chars().collect();
    let mut v = Vec::new();
    let mut i = 0;
    let mut line_start = true;
    while i < c.len() {
        let ch = c[i];
        if ch == '#' && line_start {
            let st = i;
            while i < c.len() && c[i] != '\n' {
                i += 1;
            }
            let line: String = c[st..i].iter().collect();
            v.push(T { k: K::Pre, s: line });
            continue;
        }
        if ch.is_whitespace() {
            let st = i;
            while i < c.len() && c[i].is_whitespace() {
                if c[i] == '\n' {
                    line_start = true;
                }
                i += 1;
            }
            v.push(T { k: K::Ws, s: c[st..i].iter().collect() });
            continue;
        }
        line_start = false;
        if ch.is_ascii_alphabetic() || ch == '_' {
            let st = i;
            while i < c.len() && (c[i].is_ascii_alphanumeric() || c[i] == '_') {
                i += 1;
            }
            v.push(T { k: K::Ident, s: c[st..i].iter().collect() });
            continue;
        }
        if ch.is_ascii_digit() || (ch == '.' && i + 1 < c.len() && c[i + 1].is_ascii_digit()) {
            let st = i;
            if ch == '0' && i + 1 < c.len() && (c[i + 1] == 'x' || c[i + 1] == 'X') {
                i += 2;
                while i < c.len() && c[i].is_ascii_hexdigit() {
                    i += 1;
                }
            } else {
                while i < c.len() && (c[i].is_ascii_digit() || c[i] == '.') {
                    i += 1;
                }
                if i < c.len() && (c[i] == 'e' || c[i] == 'E') {
                    let save = i;
                    i += 1;
                    if i < c.len() && (c[i] == '+' || c[i] == '-') {
                        i += 1;
                    }
                    if i < c.len() && c[i].is_ascii_digit() {
                        while i < c.len() && c[i].is_ascii_digit() {
                            i += 1;
                        }
                    } else {
                        i = save;
                    }
                }
                // suffixes f / h / F / L
                while i < c.len() && matches!(c[i], 'f' | 'F' | 'h' | 'H' | 'l' | 'L' | 'u' | 'U') {
                    i += 1;
                }
            }
            v.push(T { k: K::Num, s: c[st..i].iter().collect() });
            continue;
        }
        let rest: String = c[i..(i + 3).min(c.len())].iter().collect();
        if let Some(p) = PUNCT3.iter().find(|p| rest.starts_with(**p)) {
            v.push(tok(K::Punct, p));
            i += 3;
            continue;
        }
        if let Some(p) = PUNCT2.iter().find(|p| rest.starts_with(**p)) {
            v.push(tok(K::Punct, p));
            i += 2;
            continue;
        }
        v.push(T { k: K::Punct, s: ch.to_string() });
        i += 1;
    }
    v
}

fn type_map(s: &str) -> Option<&'static str> {
    Some(match s {
        "float" | "float1" | "half" | "half1" | "double" | "int" | "uint" | "int1" => "float",
        "float2" | "half2" | "int2" | "uint2" | "double2" => "vec2",
        "float3" | "half3" | "int3" | "uint3" | "double3" => "vec3",
        "float4" | "half4" | "int4" | "uint4" | "double4" => "vec4",
        "float2x2" | "half2x2" => "mat2",
        "float3x3" | "half3x3" => "mat3",
        "float4x4" | "half4x4" => "mat4",
        "float4x3" | "half4x3" => "mat3x4",
        "float3x4" | "half3x4" => "mat4x3",
        "float2x3" => "mat3x2",
        "float3x2" => "mat2x3",
        "bool" => "bool",
        "bool2" => "bvec2",
        "bool3" => "bvec3",
        "bool4" => "bvec4",
        _ => return None,
    })
}

fn is_glsl_type(s: &str) -> bool {
    matches!(
        s,
        "float" | "vec2" | "vec3" | "vec4" | "mat2" | "mat3" | "mat4" | "mat3x4" | "mat4x3" | "mat3x2" | "mat2x3" | "bool" | "bvec2" | "bvec3" | "bvec4"
    )
}

fn vec_for_len(n: usize) -> &'static str {
    match n {
        1 => "float",
        2 => "vec2",
        3 => "vec3",
        _ => "vec4",
    }
}

const RESERVED: &[&str] = &[
    "input", "output", "filter", "sample", "smooth", "flat", "fixed", "long", "short", "class", "union", "enum",
    "active", "common", "partition", "buffer", "shared", "coherent", "volatile", "resource", "patch", "subroutine",
    "template", "this", "goto", "typedef", "extern", "external", "interface", "public", "superp", "namespace",
    "using", "sizeof", "cast", "asm", "noinline", "image1D", "image2D", "unsigned", "lowp", "mediump", "highp",
    "precision", "invariant", "attribute", "varying", "layout", "centroid", "switch", "case", "default", "uvec2",
    "uvec3", "uvec4", "ivec2", "ivec3", "ivec4", "vec2", "vec3", "vec4", "mat2", "mat3", "mat4", "texture", "mix",
    "fract", "mod", "dFdx", "dFdy", "inversesqrt", "packed", "in", "out", "inout",
];

fn next_sig(t: &[T], mut i: usize) -> Option<usize> {
    while i < t.len() {
        if t[i].k != K::Ws {
            return Some(i);
        }
        i += 1;
    }
    None
}

fn prev_sig(t: &[T], i: usize) -> Option<usize> {
    let mut j = i;
    while j > 0 {
        j -= 1;
        if t[j].k != K::Ws {
            return Some(j);
        }
    }
    None
}

/// index of the matching close bracket for the open bracket at `i`
fn matching(t: &[T], i: usize) -> Option<usize> {
    let (open, close) = match t[i].s.as_str() {
        "(" => ("(", ")"),
        "[" => ("[", "]"),
        "{" => ("{", "}"),
        _ => return None,
    };
    let mut depth = 0;
    for (j, x) in t.iter().enumerate().skip(i) {
        if x.k == K::Punct {
            if x.s == open {
                depth += 1;
            } else if x.s == close {
                depth -= 1;
                if depth == 0 {
                    return Some(j);
                }
            }
        }
    }
    None
}

/// end (exclusive) of an expression starting at `i`, stopping at depth-0 `,` `;` `)` `}` `]`
fn expr_end(t: &[T], i: usize) -> usize {
    let mut depth = 0i32;
    let mut j = i;
    while j < t.len() {
        if t[j].k == K::Punct {
            match t[j].s.as_str() {
                "(" | "[" | "{" => depth += 1,
                ")" | "]" | "}" => {
                    if depth == 0 {
                        return j;
                    }
                    depth -= 1;
                }
                "," | ";" if depth == 0 => return j,
                _ => {}
            }
        }
        j += 1;
    }
    j
}

/// end (exclusive) of a primary/postfix operand starting at `i` (for casts)
fn operand_end(t: &[T], i: usize) -> Option<usize> {
    let mut j = next_sig(t, i)?;
    // unary prefix
    while t[j].k == K::Punct && (t[j].s == "-" || t[j].s == "+" || t[j].s == "!") {
        j = next_sig(t, j + 1)?;
    }
    let mut end = match t[j].k {
        K::Ident | K::Num => {
            let mut e = j + 1;
            if t[j].k == K::Ident {
                if let Some(n) = next_sig(t, e) {
                    if t[n].s == "(" {
                        e = matching(t, n)? + 1;
                    }
                }
            }
            e
        }
        K::Punct if t[j].s == "(" => matching(t, j)? + 1,
        _ => return None,
    };
    // postfix: .member, [index]
    loop {
        match next_sig(t, end) {
            Some(n) if t[n].s == "." => {
                let m = next_sig(t, n + 1)?;
                end = m + 1;
            }
            Some(n) if t[n].s == "[" => end = matching(t, n)? + 1,
            _ => break,
        }
    }
    Some(end)
}

fn join(t: &[T]) -> String {
    t.iter().map(|x| x.s.as_str()).collect()
}

pub(crate) fn fix_number(s: &str) -> String {
    let core = s.trim_end_matches(['f', 'F', 'h', 'H', 'l', 'L', 'u', 'U']);
    if core.starts_with("0x") || core.starts_with("0X") {
        return format!("{}.0", i64::from_str_radix(&core[2..], 16).unwrap_or(0));
    }
    if core.contains('.') || core.contains('e') || core.contains('E') {
        let mut c = core.to_string();
        if c.ends_with('.') {
            c.push('0');
        }
        if c.starts_with('.') {
            c.insert(0, '0');
        }
        c
    } else {
        // strip leading zeros (GLSL treats 0NN as octal)
        let trimmed = core.trim_start_matches('0');
        format!("{}.0", if trimmed.is_empty() { "0" } else { trimmed })
    }
}

/// Classify a `sampler_*` name.
fn classify_sampler(name: &str) -> SamplerBinding {
    let mut rest = &name["sampler_".len()..];
    let lower = rest.to_ascii_lowercase();
    let (mut linear, mut wrap) = (true, true);
    let mut explicit = false;
    for (p, l, w) in [("fw_", true, true), ("fc_", true, false), ("pw_", false, true), ("pc_", false, false)] {
        if lower.starts_with(p) {
            linear = l;
            wrap = w;
            rest = &rest[3..];
            explicit = true;
            break;
        }
    }
    let base = rest.to_ascii_lowercase();
    let source = match base.as_str() {
        "main" => TexSource::Main,
        "blur1" => TexSource::Blur(1),
        "blur2" => TexSource::Blur(2),
        "blur3" => TexSource::Blur(3),
        "noise_lq" => TexSource::NoiseLq,
        "noise_lq_lite" => TexSource::NoiseLqLite,
        "noise_mq" => TexSource::NoiseMq,
        "noise_hq" => TexSource::NoiseHq,
        "noisevol_lq" => TexSource::NoiseVolLq,
        "noisevol_hq" => TexSource::NoiseVolHq,
        other => TexSource::User(other.to_string()),
    };
    if !explicit && matches!(source, TexSource::Blur(_)) {
        wrap = false;
    }
    let is_3d = matches!(source, TexSource::NoiseVolLq | TexSource::NoiseVolHq);
    SamplerBinding { uniform: name.to_string(), source, linear, wrap, is_3d }
}

fn texsize_source(name: &str) -> TexSource {
    let base = name["texsize_".len()..].to_ascii_lowercase();
    classify_sampler(&format!("sampler_{base}")).source
}

/// The include.fx macros, in GLSL.
const MACROS: &str = r#"
#define M_PI 3.14159265359
#define M_PI_2 6.28318530718
#define M_INV_PI_2 0.159154943091895
#define time _c2.x
#define fps _c2.y
#define frame _c2.z
#define progress _c2.w
#define bass _c3.x
#define mid _c3.y
#define treb _c3.z
#define vol _c3.w
#define bass_att _c4.x
#define mid_att _c4.y
#define treb_att _c4.z
#define vol_att _c4.w
#define q1 _qa.x
#define q2 _qa.y
#define q3 _qa.z
#define q4 _qa.w
#define q5 _qb.x
#define q6 _qb.y
#define q7 _qb.z
#define q8 _qb.w
#define q9 _qc.x
#define q10 _qc.y
#define q11 _qc.z
#define q12 _qc.w
#define q13 _qd.x
#define q14 _qd.y
#define q15 _qd.z
#define q16 _qd.w
#define q17 _qe.x
#define q18 _qe.y
#define q19 _qe.z
#define q20 _qe.w
#define q21 _qf.x
#define q22 _qf.y
#define q23 _qf.z
#define q24 _qf.w
#define q25 _qg.x
#define q26 _qg.y
#define q27 _qg.z
#define q28 _qg.w
#define q29 _qh.x
#define q30 _qh.y
#define q31 _qh.z
#define q32 _qh.w
#define aspect _c0
#define texsize _c7
#define roam_cos _c8
#define roam_sin _c9
#define slow_roam_cos _c10
#define slow_roam_sin _c11
#define mip_x _c12.x
#define mip_y _c12.y
#define mip_xy _c12.xy
#define mip_avg _c12.z
#define blur1_min _c6.z
#define blur1_max _c6.w
#define blur2_min _c13.x
#define blur2_max _c13.y
#define blur3_min _c13.z
#define blur3_max _c13.w
#define GetMain(uv) (tex2D(sampler_main,uv).xyz)
#define GetPixel(uv) (tex2D(sampler_main,uv).xyz)
#define GetBlur1(uv) (tex2D(sampler_blur1,uv).xyz*_c5.x + _c5.y)
#define GetBlur2(uv) (tex2D(sampler_blur2,uv).xyz*_c5.z + _c5.w)
#define GetBlur3(uv) (tex2D(sampler_blur3,uv).xyz*_c6.x + _c6.y)
#define lum(x) (dot(x,vec3(0.32,0.49,0.29)))
"#;

const HELPERS: &str = r#"
vec4 tex2D(sampler2D s, vec2 c) { return texture(s, c); }
vec4 tex2D(sampler2D s, vec3 c) { return texture(s, c.xy); }
vec4 tex2D(sampler2D s, vec4 c) { return texture(s, c.xy); }
vec4 tex2D(sampler2D s, float c) { return texture(s, vec2(c)); }
vec4 tex3D(highp sampler3D s, vec3 c) { return texture(s, c); }
vec4 tex3D(highp sampler3D s, vec4 c) { return texture(s, c.xyz); }
vec4 tex3D(highp sampler3D s, vec2 c) { return texture(s, vec3(c, 0.0)); }
float saturate(float x) { return clamp(x, 0.0, 1.0); }
vec2 saturate(vec2 x) { return clamp(x, 0.0, 1.0); }
vec3 saturate(vec3 x) { return clamp(x, 0.0, 1.0); }
vec4 saturate(vec4 x) { return clamp(x, 0.0, 1.0); }
float _fmod(float a, float b) { return a - b * trunc(a / b); }
vec2 _fmod(vec2 a, vec2 b) { return a - b * trunc(a / b); }
vec3 _fmod(vec3 a, vec3 b) { return a - b * trunc(a / b); }
vec4 _fmod(vec4 a, vec4 b) { return a - b * trunc(a / b); }
vec2 _fmod(vec2 a, float b) { return a - b * trunc(a / b); }
vec3 _fmod(vec3 a, float b) { return a - b * trunc(a / b); }
vec4 _fmod(vec4 a, float b) { return a - b * trunc(a / b); }
float _log10(float x) { return log(x) * 0.4342944819; }
vec2 _log10(vec2 x) { return log(x) * 0.4342944819; }
vec3 _log10(vec3 x) { return log(x) * 0.4342944819; }
vec4 _log10(vec4 x) { return log(x) * 0.4342944819; }
void sincos(float x, out float s, out float c) { s = sin(x); c = cos(x); }
void sincos(vec2 x, out vec2 s, out vec2 c) { s = sin(x); c = cos(x); }
void sincos(vec3 x, out vec3 s, out vec3 c) { s = sin(x); c = cos(x); }
vec4 tex2Dlod(sampler2D s, vec4 c) { return textureLod(s, c.xy, c.w); }
void _clip(float x) { if (x < 0.0) discard; }
void _clip(vec2 x) { if (any(lessThan(x, vec2(0.0)))) discard; }
void _clip(vec3 x) { if (any(lessThan(x, vec3(0.0)))) discard; }
void _clip(vec4 x) { if (any(lessThan(x, vec4(0.0)))) discard; }
vec4 tex2Dbias(sampler2D s, vec4 c) { return texture(s, c.xy, c.w); }
"#;

struct Rewriter {
    types: HashMap<String, &'static str>,
}

impl Rewriter {
    /// basic token renames / literal fixes
    fn pass_basic(&mut self, t: Vec<T>) -> Vec<T> {
        let mut out: Vec<T> = Vec::with_capacity(t.len());
        let mut i = 0;
        while i < t.len() {
            let x = &t[i];
            match x.k {
                K::Num => out.push(T { k: K::Num, s: fix_number(&x.s) }),
                K::Ident => {
                    let s = x.s.as_str();
                    if let Some(g) = type_map(s) {
                        out.push(tok(K::Ident, g));
                    } else {
                        let mapped = match s {
                            "lerp" => "mix",
                            "frac" => "fract",
                            "tex2d" | "tex2D" => "tex2D",
                            "tex3d" | "tex3D" => "tex3D",
                            "atan2" => "atan",
                            "rsqrt" => "inversesqrt",
                            "ddx" => "dFdx",
                            "ddy" => "dFdy",
                            "fmod" => "_fmod",
                            "log10" => "_log10",
                            "static" | "inline" | "uniform" | "extern" | "shared" | "volatile" | "precise" => "",
                            _ => s,
                        };
                        if mapped.is_empty() {
                            // drop keyword (and one following whitespace)
                            if i + 1 < t.len() && t[i + 1].k == K::Ws {
                                i += 1;
                            }
                        } else if RESERVED.contains(&mapped) && mapped == s && !is_glsl_type(s) && !matches!(s, "in" | "out" | "inout") {
                            out.push(T { k: K::Ident, s: format!("_r_{s}") });
                        } else if mapped.contains("__") || mapped.starts_with("gl_") {
                            out.push(T { k: K::Ident, s: format!("_r_{}", mapped.replace("__", "_u_")) });
                        } else {
                            out.push(tok(K::Ident, mapped));
                        }
                    }
                }
                K::Pre => out.push(T { k: K::Pre, s: translate_pre(&x.s) }),
                _ => out.push(x.clone()),
            }
            i += 1;
        }
        out
    }

    /// remove sampler / texture / texsize declarations (we emit our own uniforms)
    fn pass_strip_decls(&mut self, t: Vec<T>) -> Vec<T> {
        let mut out = Vec::with_capacity(t.len());
        let mut i = 0;
        while i < t.len() {
            if t[i].k == K::Ident {
                let s = t[i].s.as_str();
                let is_sampler_decl = matches!(s, "sampler" | "sampler2D" | "sampler3D" | "samplerCUBE" | "texture" | "_r_texture" | "Texture");
                let is_texsize_decl = s == "vec4"
                    && next_sig(&t, i + 1).map(|n| t[n].k == K::Ident && t[n].s.starts_with("texsize_")).unwrap_or(false);
                let at_stmt = prev_sig(&t, i).map(|p| matches!(t[p].s.as_str(), ";" | "}" | "{") || t[p].k == K::Pre).unwrap_or(true);
                if (is_sampler_decl || is_texsize_decl) && at_stmt {
                    // skip to ';' (handles `= sampler_state { ... };`)
                    let mut j = i;
                    let mut depth = 0;
                    while j < t.len() {
                        if t[j].s == "{" {
                            depth += 1;
                        } else if t[j].s == "}" {
                            depth -= 1;
                        } else if t[j].s == ";" && depth <= 0 {
                            break;
                        }
                        j += 1;
                    }
                    i = j + 1;
                    continue;
                }
            }
            out.push(t[i].clone());
            i += 1;
        }
        out
    }

    /// `mul(a, b)` -> `((a) * (b))`
    fn pass_mul(&mut self, mut t: Vec<T>) -> Vec<T> {
        loop {
            let pos = t.iter().enumerate().position(|(i, x)| {
                x.k == K::Ident && x.s == "mul" && next_sig(&t, i + 1).map(|n| t[n].s == "(").unwrap_or(false)
            });
            let Some(i) = pos else { break };
            let open = next_sig(&t, i + 1).unwrap();
            let Some(close) = matching(&t, open) else { break };
            let comma = expr_end(&t, open + 1);
            if comma >= close || t[comma].s != "," {
                break;
            }
            let a = t[open + 1..comma].to_vec();
            let b = t[comma + 1..close].to_vec();
            let mut rep = vec![tok(K::Punct, "("), tok(K::Punct, "(")];
            rep.extend(a);
            rep.extend([tok(K::Punct, ")"), tok(K::Ws, " "), tok(K::Punct, "*"), tok(K::Ws, " "), tok(K::Punct, "(")]);
            rep.extend(b);
            rep.extend([tok(K::Punct, ")"), tok(K::Punct, ")")]);
            t.splice(i..=close, rep);
        }
        t
    }

    /// `(vec3)x` -> `vec3(x)`
    fn pass_casts(&mut self, mut t: Vec<T>) -> Vec<T> {
        let mut i = 0;
        while i < t.len() {
            if t[i].s == "(" {
                if let Some(a) = next_sig(&t, i + 1) {
                    if t[a].k == K::Ident && is_glsl_type(&t[a].s) {
                        if let Some(c) = next_sig(&t, a + 1) {
                            if t[c].s == ")" {
                                // make sure this isn't a call like foo(float)
                                let is_call = prev_sig(&t, i).map(|p| t[p].k == K::Ident && !is_keyword(&t[p].s)).unwrap_or(false);
                                if !is_call {
                                    if let Some(end) = operand_end(&t, c + 1) {
                                        let ty = t[a].s.clone();
                                        let operand = t[c + 1..end].to_vec();
                                        let mut rep = vec![tok(K::Ident, &ty), tok(K::Punct, "(")];
                                        rep.extend(operand);
                                        rep.push(tok(K::Punct, ")"));
                                        t.splice(i..end, rep);
                                        continue;
                                    }
                                }
                            }
                        }
                    }
                }
            }
            i += 1;
        }
        t
    }

    /// Record `TYPE name` declarations and wrap initializers/assignments in
    /// constructors of the destination type to emulate HLSL implicit casts.
    fn pass_implicit(&mut self, mut t: Vec<T>) -> Vec<T> {
        // 1) collect declared types
        for i in 0..t.len() {
            if t[i].k == K::Ident && is_glsl_type(&t[i].s) {
                if let Some(n) = next_sig(&t, i + 1) {
                    if t[n].k == K::Ident && !is_glsl_type(&t[n].s) {
                        if let Some(after) = next_sig(&t, n + 1) {
                            if matches!(t[after].s.as_str(), "=" | ";" | "," | ")" | "[") {
                                let ty = glsl_static_type(&t[i].s);
                                self.types.insert(t[n].s.clone(), ty);
                                // also `float a = 1, b = 2;`
                                if t[after].s == "=" || t[after].s == "," {
                                    let mut j = after;
                                    while j < t.len() && t[j].s != ";" && t[j].s != ")" {
                                        if t[j].s == "," {
                                            if let Some(v) = next_sig(&t, j + 1) {
                                                if t[v].k == K::Ident {
                                                    self.types.insert(t[v].s.clone(), ty);
                                                }
                                            }
                                        }
                                        if t[j].s == "(" {
                                            j = matching(&t, j).unwrap_or(j);
                                        }
                                        j += 1;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        // 2) wrap `= expr` where the destination type is known
        let mut i = 0;
        while i < t.len() {
            let x = &t[i];
            if x.k == K::Punct && matches!(x.s.as_str(), "=" | "+=" | "-=" | "*=" | "/=") {
                if let Some(dst) = self.dest_type(&t, i) {
                    if let Some(start) = next_sig(&t, i + 1) {
                        let end = expr_end(&t, start);
                        if end > start {
                            // avoid double wrapping vec3(vec3(...)) when already a matching constructor
                            let already = t[start].s == dst && next_sig(&t, start + 1).map(|n| t[n].s == "(").unwrap_or(false) && {
                                let open = next_sig(&t, start + 1).unwrap();
                                matching(&t, open).map(|c| next_sig(&t, c + 1).map(|n| n >= end).unwrap_or(true)).unwrap_or(false)
                            };
                            let is_mat = dst.starts_with("mat");
                            if !already && !is_mat {
                                // compound ops with scalar right-hand sides are legal GLSL: only wrap plain '=' and vector-typed dests
                                let wrap = x.s == "=" || dst != "float";
                                if wrap {
                                    t.insert(end, tok(K::Punct, ")"));
                                    t.insert(start, tok(K::Punct, "("));
                                    t.insert(start, tok(K::Ident, dst));
                                }
                            }
                        }
                    }
                }
            }
            i += 1;
        }
        t
    }

    /// Type of the lvalue immediately before the assignment operator at `op`.
    fn dest_type(&self, t: &[T], op: usize) -> Option<&'static str> {
        let p = prev_sig(t, op)?;
        if t[p].k != K::Ident {
            return None;
        }
        // swizzle?
        if let Some(dot) = prev_sig(t, p) {
            if t[dot].s == "." {
                let base = prev_sig(t, dot)?;
                if t[base].k == K::Ident && self.types.contains_key(&t[base].s) && is_swizzle(&t[p].s) {
                    return Some(vec_for_len(t[p].s.len()));
                }
                return None;
            }
            if t[dot].s == "]" {
                return None;
            }
        }
        self.types.get(&t[p].s).copied()
    }
}

fn glsl_static_type(s: &str) -> &'static str {
    match s {
        "float" => "float",
        "vec2" => "vec2",
        "vec3" => "vec3",
        "vec4" => "vec4",
        "mat2" => "mat2",
        "mat3" => "mat3",
        "mat4" => "mat4",
        "mat3x4" => "mat3x4",
        "mat4x3" => "mat4x3",
        "mat3x2" => "mat3x2",
        "mat2x3" => "mat2x3",
        "bool" => "bool",
        "bvec2" => "bvec2",
        "bvec3" => "bvec3",
        _ => "bvec4",
    }
}

fn is_swizzle(s: &str) -> bool {
    !s.is_empty() && s.len() <= 4 && (s.chars().all(|c| "xyzw".contains(c)) || s.chars().all(|c| "rgba".contains(c)))
}

fn is_keyword(s: &str) -> bool {
    matches!(s, "return" | "if" | "while" | "for" | "else" | "do")
}

fn translate_pre(line: &str) -> String {
    // translate types inside #define bodies too
    let toks = lex(&line.trim_start()[1..]);
    let mut out = String::from("#");
    for x in toks {
        match x.k {
            K::Ident => out.push_str(type_map(&x.s).unwrap_or(match x.s.as_str() {
                "lerp" => "mix",
                "frac" => "fract",
                "tex2d" => "tex2D",
                "tex3d" => "tex3D",
                "atan2" => "atan",
                "fmod" => "_fmod",
                "rsqrt" => "inversesqrt",
                s => s,
            })),
            K::Num => {
                // keep #define numbers floats except in #if lines
                if line.contains("define") {
                    out.push_str(&fix_number(&x.s))
                } else {
                    out.push_str(&x.s)
                }
            }
            _ => out.push_str(&x.s),
        }
    }
    out
}

/// Split shader text into (pre-body, body-inner). Returns None if no shader_body.
pub(crate) fn split_body(src: &str) -> Option<(String, String)> {
    let idx = src.find("shader_body")?;
    let pre = src[..idx].to_string();
    let after = &src[idx + "shader_body".len()..];
    let open = after.find('{')?;
    let mut depth = 0;
    let mut close = None;
    for (i, ch) in after.char_indices().skip(open) {
        if ch == '{' {
            depth += 1;
        } else if ch == '}' {
            depth -= 1;
            if depth == 0 {
                close = Some(i);
                break;
            }
        }
    }
    let close = close.unwrap_or(after.len());
    Some((pre, after[open + 1..close.min(after.len())].to_string()))
}

fn rewrite(src: &str, rw: &mut Rewriter) -> String {
    let t = lex(src);
    let t = rw.pass_basic(t);
    let t = rw.pass_strip_decls(t);
    let t = rw.pass_mul(t);
    let t = rw.pass_casts(t);
    let t = rw.pass_implicit(t);
    join(&t)
}

pub const VS_WARP_COMP: &str = r#"#version 300 es
layout(location=0) in vec2 a_pos;
layout(location=1) in vec2 a_uv;
layout(location=2) in vec4 a_color;
layout(location=3) in vec2 a_uv_orig;
out vec2 v_uv;
out vec2 v_uv_orig;
out vec2 v_pos;
out vec4 v_color;
void main() {
    v_uv = a_uv;
    v_uv_orig = a_uv_orig;
    v_pos = a_pos;
    v_color = a_color;
    gl_Position = vec4(a_pos, 0.0, 1.0);
}
"#;

fn preamble(kind: ShaderKind, samplers: &[SamplerBinding], texsizes: &[(String, TexSource)], rot: &[String], typed: bool) -> String {
    let mut s = String::from("#version 300 es\nprecision highp float;\nprecision highp int;\nprecision highp sampler3D;\n");
    s.push_str("in vec2 v_uv;\nin vec2 v_uv_orig;\nin vec2 v_pos;\nin vec4 v_color;\nout vec4 o_color;\n");
    let sfx = if typed { "_u" } else { "" };
    for n in UNIFORM_VEC4S.iter() {
        s.push_str(&format!("uniform vec4 {n}{sfx};\n"));
        if typed {
            s.push_str(&format!("vec4 {n};\n"));
        }
    }
    s.push_str("uniform vec2 u_aspect;\n"); // MilkDrop m_fAspectX/Y
    // live MilkDrop 1 values used by the built-in default warp/comp shaders
    s.push_str("uniform vec4 _echo;\nuniform vec4 _md1;\nuniform vec4 _md1f;\n");
    for r in rot {
        s.push_str(&format!("uniform mat3x4 {r};\n"));
    }
    // samplers needed by macros must always exist
    for b in samplers {
        s.push_str(&format!("uniform {} {};\n", if b.is_3d { "sampler3D" } else { "sampler2D" }, b.uniform));
    }
    for (n, _) in texsizes {
        s.push_str(&format!("uniform vec4 {n};\n"));
    }
    s.push_str(MACROS);
    s.push_str(HELPERS);
    let _ = kind;
    s
}

fn main_open(kind: ShaderKind) -> &'static str {
    match kind {
        // warp: rad/ang are per-vertex MilkDrop values (unnormalised rad)
        ShaderKind::Warp => {
            "void main() {\n    vec2 uv = v_uv;\n    vec2 uv_orig = v_uv_orig;\n    float rad = length(v_pos * u_aspect);\n    float ang = atan(-v_pos.y * u_aspect.y, v_pos.x * u_aspect.x);\n    vec3 ret = vec3(0.0);\n    {\n"
        }
        // comp: rad normalised to 1 at corners, ang in 0..2pi
        ShaderKind::Comp => {
            "void main() {\n    vec2 uv = v_uv;\n    vec2 uv_orig = v_uv;\n    vec2 _p = (v_uv * 2.0 - 1.0) * u_aspect;\n    float rad = length(_p) / length(u_aspect);\n    float ang = atan(_p.y, _p.x);\n    if (ang < 0.0) ang += 6.2831853071796;\n    vec3 hue_shader = v_color.rgb;\n    vec3 ret = vec3(0.0);\n    {\n"
        }
    }
}

const MAIN_CLOSE: &str = "\n    }\n    o_color = vec4(ret, 1.0);\n}\n";

/// Every vec4 uniform the renderer sets by name (typed shaders get `_u` suffixed uniforms
/// copied into mutable globals at the top of main()).
pub(crate) const UNIFORM_VEC4S: [&str; 24] = [
    "rand_frame", "rand_preset", "_c0", "_c1", "_c2", "_c3", "_c4", "_c5", "_c6", "_c7", "_c8", "_c9", "_c10", "_c11",
    "_c12", "_c13", "_qa", "_qb", "_qc", "_qd", "_qe", "_qf", "_qg", "_qh",
];

/// Translate a preset's MilkDrop 2 shader into GLSL ES 3.00: the typed AST
/// translator first, the token rewriter as a fallback.
pub fn translate(src: &str, kind: ShaderKind) -> Result<Translated, String> {
    match crate::hlsl2::translate_typed(src, kind) {
        Ok(t) => Ok(t),
        Err(typed_err) => {
            let mut t = translate_tokens(src, kind).map_err(|e| format!("{typed_err}; {e}"))?;
            t.note = typed_err;
            Ok(t)
        }
    }
}

/// Legacy token-level rewrite (kept as a fallback for shaders the typed parser rejects).
pub fn translate_tokens(src: &str, kind: ShaderKind) -> Result<Translated, String> {
    let clean = strip_comments(src);
    let (pre, body) = split_body(&clean).ok_or_else(|| "no shader_body".to_string())?;
    let mut rw = Rewriter { types: HashMap::new() };
    rw.types.insert("ret".into(), "vec3");
    rw.types.insert("uv".into(), "vec2");
    rw.types.insert("uv_orig".into(), "vec2");
    rw.types.insert("rad".into(), "float");
    rw.types.insert("ang".into(), "float");
    rw.types.insert("hue_shader".into(), "vec3");
    let pre_g = rewrite(&pre, &mut rw);
    let body_g = rewrite(&body, &mut rw);
    Ok(assemble(kind, &pre_g, "", &body_g, false))
}

/// Build the final fragment shader and collect the textures/uniforms it references.
pub(crate) fn assemble(kind: ShaderKind, globals: &str, inits: &str, body: &str, typed: bool) -> Translated {
    let all = format!("{globals}\n{inits}\n{body}");
    let mut sampler_names: BTreeSet<String> = BTreeSet::new();
    let mut texsize_names: BTreeSet<String> = BTreeSet::new();
    let mut rot: BTreeSet<String> = BTreeSet::new();
    for x in lex(&all) {
        if x.k == K::Ident {
            if x.s.starts_with("sampler_") && x.s.len() > 8 {
                sampler_names.insert(x.s.clone());
            } else if x.s.starts_with("texsize_") && x.s.len() > 8 {
                texsize_names.insert(x.s.clone());
            } else if x.s.starts_with("rot_") && ROT_NAMES.contains(&x.s.as_str()) {
                rot.insert(x.s.clone());
            }
        } else if x.k == K::Pre {
            for y in lex(&x.s[1..]) {
                if y.k == K::Ident && y.s.starts_with("sampler_") && y.s.len() > 8 {
                    sampler_names.insert(y.s.clone());
                }
            }
        }
    }
    let uses = |m: &str| all.contains(m);
    sampler_names.insert("sampler_main".into());
    // the macro preamble references all three blur samplers; declare them so it compiles
    for lvl in 1..=3 {
        sampler_names.insert(format!("sampler_blur{lvl}"));
    }
    let samplers: Vec<SamplerBinding> = sampler_names.iter().map(|n| classify_sampler(n)).collect();
    let max_blur = samplers
        .iter()
        .filter_map(|b| match b.source {
            TexSource::Blur(l) if all.contains(&b.uniform) || uses(&format!("GetBlur{l}")) => Some(l),
            _ => None,
        })
        .max()
        .unwrap_or(0);
    let texsizes: Vec<(String, TexSource)> = texsize_names.iter().map(|n| (n.clone(), texsize_source(n))).collect();
    let rot: Vec<String> = rot.into_iter().collect();

    let mut glsl = preamble(kind, &samplers, &texsizes, &rot, typed);
    glsl.push_str(globals);
    glsl.push('\n');
    let open = main_open(kind);
    if typed {
        // main() prologue: copy uniforms into writable globals, then run global initialisers
        let brace = open.find('{').unwrap() + 1;
        glsl.push_str(&open[..brace]);
        glsl.push('\n');
        for n in UNIFORM_VEC4S.iter() {
            glsl.push_str(&format!("    {n} = {n}_u;\n"));
        }
        for l in inits.lines() {
            glsl.push_str("    ");
            glsl.push_str(l);
            glsl.push('\n');
        }
        glsl.push_str(&open[brace..]);
    } else {
        glsl.push_str(open);
    }
    glsl.push_str(body);
    glsl.push_str(MAIN_CLOSE);
    Translated { glsl, samplers, texsizes, max_blur, rot_mats: rot, typed, note: String::new() }
}

pub const ROT_NAMES: [&str; 24] = [
    "rot_s1", "rot_s2", "rot_s3", "rot_s4", "rot_d1", "rot_d2", "rot_d3", "rot_d4", "rot_f1", "rot_f2", "rot_f3", "rot_f4",
    "rot_vf1", "rot_vf2", "rot_vf3", "rot_vf4", "rot_uf1", "rot_uf2", "rot_uf3", "rot_uf4", "rot_rand1", "rot_rand2",
    "rot_rand3", "rot_rand4",
];

/// MilkDrop 1-style default warp shader (used when a preset has none, or its own fails).
/// Decay is a live uniform (`_md1.z`) because MD1 per-frame code may change it every frame;
/// the renderer applies the live `wrap` flag to `sampler_main` for this shader.
pub fn default_warp() -> String {
    "shader_body {
 ret = tex2D(sampler_main, uv).xyz * _md1.z;
}
".to_string()
}

/// MilkDrop 1-style composite: video echo, gamma, hue shader, brighten/darken/solarize/invert,
/// all driven by live uniforms (`_echo` = alpha, 1/zoom, orient x, orient y; `_md1` = gamma, hue, decay;
/// `_md1f` = brighten, darken, solarize, invert).
pub fn default_comp() -> String {
    "shader_body {
 float2 uv_echo = (uv - 0.5)*_echo.y*_echo.zw + 0.5;
 ret = lerp(tex2D(sampler_main, uv).xyz, tex2D(sampler_main, uv_echo).xyz, _echo.x);
 ret *= _md1.x;
 ret *= (1 - _md1.y) + _md1.y*hue_shader;
 if (_md1f.x > 0.5) ret = sqrt(ret);
 if (_md1f.y > 0.5) ret *= ret;
 if (_md1f.z > 0.5) ret = ret*(1-ret)*4;
 if (_md1f.w > 0.5) ret = 1 - ret;
}
".to_string()
}

/// Map of distinct user texture names referenced (for diagnostics).
pub fn user_textures(t: &Translated) -> BTreeMap<String, ()> {
    t.samplers
        .iter()
        .filter_map(|b| match &b.source {
            TexSource::User(n) => Some((n.clone(), ())),
            _ => None,
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn translates_common_idioms() {
        let src = r#"
sampler sampler_pw_noise_lq;
float4 texsize_noise_lq;
float3 foo(float2 p) { return (float3)p.x; }
shader_body {
    float2 d = 0;
    float3 c = tex2D(sampler_main, uv);
    ret = lerp(c, GetBlur1(uv), 0.5) * 2;
    ret.xy += frac(uv*3);
    ret = mul(ret, (float3x3)rot_s1);
    ret *= 1 - rad;
    d = tex2D(sampler_pw_noise_lq, uv*texsize.xy*texsize_noise_lq.zw).xy;
    ret = saturate(ret) + q1;
}
"#;
        let t = translate_tokens(src, ShaderKind::Warp).unwrap();
        let g = &t.glsl;
        assert!(g.contains("vec2 d = vec2(0.0)"), "{g}");
        assert!(g.contains("vec3 c = vec3(tex2D(sampler_main, uv))"), "{g}");
        assert!(g.contains("mix(c"), "{g}");
        assert!(g.contains("* 2.0"), "{g}");
        assert!(g.contains("fract(uv*3.0)"), "{g}");
        assert!(g.contains("mat3(rot_s1)"), "{g}");
        assert!(g.contains("vec3(p.x)"), "{g}");
        assert!(!g.contains("sampler sampler_pw"), "{g}");
        assert!(t.samplers.iter().any(|s| s.uniform == "sampler_pw_noise_lq" && !s.linear && s.wrap));
        assert_eq!(t.max_blur, 1);
        assert_eq!(t.rot_mats, vec!["rot_s1".to_string()]);
    }

    #[test]
    fn default_shaders_translate() {
        let w = translate(&default_warp(), ShaderKind::Warp).unwrap();
        assert!(w.glsl.contains("_md1.z"), "{}", w.glsl);
        let c = translate(&default_comp(), ShaderKind::Comp).unwrap();
        assert!(c.glsl.contains("sqrt(ret)"));
        assert!(c.glsl.contains("vec2(0.5)") || c.glsl.contains("0.5"), "{}", c.glsl);
    }
}
