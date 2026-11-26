//! Parser for MilkDrop `.milk` preset files (MilkDrop 1.x and 2.x formats).
//!
//! The file is an INI-like list of `key=value` lines. Code blocks are split
//! across numbered keys (`per_frame_1=`, `per_frame_2=`, ...), and shader text
//! lines are prefixed with a backtick (`warp_1=\`...`).

use std::collections::HashMap;

pub const MAX_WAVES: usize = 4;
pub const MAX_SHAPES: usize = 4;

#[derive(Debug, Clone)]
pub struct WaveDef {
    pub enabled: bool,
    pub samples: i32,
    pub sep: i32,
    pub spectrum: bool,
    pub use_dots: bool,
    pub thick: bool,
    pub additive: bool,
    pub scaling: f64,
    pub smoothing: f64,
    pub r: f64,
    pub g: f64,
    pub b: f64,
    pub a: f64,
    pub init: String,
    pub per_frame: String,
    pub per_point: String,
}

impl Default for WaveDef {
    fn default() -> Self {
        WaveDef {
            enabled: false,
            samples: 512,
            sep: 0,
            spectrum: false,
            use_dots: false,
            thick: false,
            additive: false,
            scaling: 1.0,
            smoothing: 0.5,
            r: 1.0,
            g: 1.0,
            b: 1.0,
            a: 1.0,
            init: String::new(),
            per_frame: String::new(),
            per_point: String::new(),
        }
    }
}

#[derive(Debug, Clone)]
pub struct ShapeDef {
    pub enabled: bool,
    pub sides: i32,
    pub additive: bool,
    pub thick: bool,
    pub textured: bool,
    pub instances: i32,
    pub x: f64,
    pub y: f64,
    pub rad: f64,
    pub ang: f64,
    pub tex_ang: f64,
    pub tex_zoom: f64,
    pub r: f64,
    pub g: f64,
    pub b: f64,
    pub a: f64,
    pub r2: f64,
    pub g2: f64,
    pub b2: f64,
    pub a2: f64,
    pub border_r: f64,
    pub border_g: f64,
    pub border_b: f64,
    pub border_a: f64,
    pub init: String,
    pub per_frame: String,
}

impl Default for ShapeDef {
    fn default() -> Self {
        ShapeDef {
            enabled: false,
            sides: 4,
            additive: false,
            thick: false,
            textured: false,
            instances: 1,
            x: 0.5,
            y: 0.5,
            rad: 0.1,
            ang: 0.0,
            tex_ang: 0.0,
            tex_zoom: 1.0,
            r: 1.0,
            g: 0.0,
            b: 0.0,
            a: 1.0,
            r2: 0.0,
            g2: 1.0,
            b2: 0.0,
            a2: 0.0,
            border_r: 1.0,
            border_g: 1.0,
            border_b: 1.0,
            border_a: 0.1,
            init: String::new(),
            per_frame: String::new(),
        }
    }
}

/// A parsed preset. Numeric base values live in `params` keyed by the
/// *EEL variable name* (e.g. `zoom`, `decay`, `wave_r`), so they can be
/// loaded straight into the expression context.
#[derive(Debug, Clone)]
pub struct Preset {
    pub name: String,
    pub version: i32,
    pub warp_ps_version: i32,
    pub comp_ps_version: i32,
    pub params: Vec<(&'static str, f64)>,
    pub per_frame_init: String,
    pub per_frame: String,
    pub per_pixel: String,
    pub warp_shader: String,
    pub comp_shader: String,
    pub waves: [WaveDef; MAX_WAVES],
    pub shapes: [ShapeDef; MAX_SHAPES],
}

impl Preset {
    pub fn param(&self, name: &str) -> f64 {
        self.params.iter().find(|(n, _)| *n == name).map(|(_, v)| *v).unwrap_or(0.0)
    }
}

/// (file key, eel variable, default)
const PARAMS: &[(&str, &str, f64)] = &[
    ("fdecay", "decay", 0.98),
    ("fgammaadj", "gamma", 2.0),
    ("fvideoechozoom", "echo_zoom", 2.0),
    ("fvideoechoalpha", "echo_alpha", 0.0),
    ("nvideoechoorientation", "echo_orient", 0.0),
    ("nwavemode", "wave_mode", 0.0),
    ("badditivewaves", "wave_additive", 0.0),
    ("bwavedots", "wave_usedots", 0.0),
    ("bwavethick", "wave_thick", 0.0),
    ("bmodwavealphabyvolume", "_mod_wave_alpha_by_volume", 0.0),
    ("bmaximizewavecolor", "wave_brighten", 1.0),
    ("btexwrap", "wrap", 1.0),
    ("bdarkencenter", "darken_center", 0.0),
    ("bredbluestereo", "_red_blue_stereo", 0.0),
    ("bbrighten", "brighten", 0.0),
    ("bdarken", "darken", 0.0),
    ("bsolarize", "solarize", 0.0),
    ("binvert", "invert", 0.0),
    ("fwavealpha", "wave_a", 0.8),
    ("fwavescale", "_wave_scale", 1.0),
    ("fwavesmoothing", "_wave_smoothing", 0.75),
    ("fwaveparam", "wave_mystery", 0.0),
    ("fmodwavealphastart", "_mod_wave_alpha_start", 0.75),
    ("fmodwavealphaend", "_mod_wave_alpha_end", 0.95),
    ("fwarpanimspeed", "_warp_anim_speed", 1.0),
    ("fwarpscale", "_warp_scale", 1.0),
    ("fzoomexponent", "zoomexp", 1.0),
    ("fshader", "_shader", 0.0),
    ("zoom", "zoom", 1.0),
    ("rot", "rot", 0.0),
    ("cx", "cx", 0.5),
    ("cy", "cy", 0.5),
    ("dx", "dx", 0.0),
    ("dy", "dy", 0.0),
    ("warp", "warp", 1.0),
    ("sx", "sx", 1.0),
    ("sy", "sy", 1.0),
    ("wave_r", "wave_r", 1.0),
    ("wave_g", "wave_g", 1.0),
    ("wave_b", "wave_b", 1.0),
    ("wave_x", "wave_x", 0.5),
    ("wave_y", "wave_y", 0.5),
    ("ob_size", "ob_size", 0.01),
    ("ob_r", "ob_r", 0.0),
    ("ob_g", "ob_g", 0.0),
    ("ob_b", "ob_b", 0.0),
    ("ob_a", "ob_a", 0.0),
    ("ib_size", "ib_size", 0.01),
    ("ib_r", "ib_r", 0.25),
    ("ib_g", "ib_g", 0.25),
    ("ib_b", "ib_b", 0.25),
    ("ib_a", "ib_a", 0.0),
    ("nmotionvectorsx", "mv_x", 12.0),
    ("nmotionvectorsy", "mv_y", 9.0),
    ("mv_dx", "mv_dx", 0.0),
    ("mv_dy", "mv_dy", 0.0),
    ("mv_l", "mv_l", 0.9),
    ("mv_r", "mv_r", 1.0),
    ("mv_g", "mv_g", 1.0),
    ("mv_b", "mv_b", 1.0),
    ("mv_a", "mv_a", 0.0),
    ("b1n", "blur1_min", 0.0),
    ("b2n", "blur2_min", 0.0),
    ("b3n", "blur3_min", 0.0),
    ("b1x", "blur1_max", 1.0),
    ("b2x", "blur2_max", 1.0),
    ("b3x", "blur3_max", 1.0),
    ("b1ed", "blur1_edge_darken", 0.25),
];

fn parse_num(s: &str) -> Option<f64> {
    let t = s.trim();
    if let Ok(v) = t.parse::<f64>() {
        return Some(v);
    }
    // tolerate trailing junk like "0.500000 " or "1.0f"
    let end = t
        .char_indices()
        .take_while(|(_, c)| c.is_ascii_digit() || matches!(c, '.' | '-' | '+' | 'e' | 'E'))
        .map(|(i, c)| i + c.len_utf8())
        .last()?;
    t[..end].parse::<f64>().ok()
}

/// Join numbered code lines `prefix1..N` the way MilkDrop does.
fn read_code(map: &HashMap<String, String>, prefix: &str) -> String {
    let mut out = String::new();
    let mut i = 1;
    while let Some(line) = map.get(&format!("{prefix}{i}")) {
        let l = line.strip_prefix('`').unwrap_or(line);
        out.push_str(l);
        out.push('\n');
        i += 1;
    }
    out
}

pub fn parse(name: &str, text: &str) -> Preset {
    let mut map: HashMap<String, String> = HashMap::new();
    for raw in text.lines() {
        let line = raw.trim_end_matches('\r');
        let trimmed = line.trim_start();
        if trimmed.starts_with('[') || trimmed.is_empty() {
            continue;
        }
        if let Some(eq) = line.find('=') {
            let key = line[..eq].trim().to_ascii_lowercase();
            let val = &line[eq + 1..];
            // first occurrence wins, like GetPrivateProfileString
            map.entry(key).or_insert_with(|| val.to_string());
        }
    }
    let num = |k: &str, d: f64| map.get(k).and_then(|v| parse_num(v)).unwrap_or(d);

    let version = num("milkdrop_preset_version", 100.0) as i32;
    let (warp_v, comp_v) = if version < 200 {
        (0, 0)
    } else if version == 200 {
        let v = num("psversion", 2.0) as i32;
        (v, v)
    } else {
        (num("psversion_warp", 2.0) as i32, num("psversion_comp", 2.0) as i32)
    };

    let mut params: Vec<(&'static str, f64)> = PARAMS.iter().map(|(k, v, d)| (*v, num(k, *d))).collect();
    // legacy: bMotionVectorsOn implies mv_a = 1 unless mv_a given
    if !map.contains_key("mv_a") && num("bmotionvectorson", 0.0) != 0.0 {
        if let Some(p) = params.iter_mut().find(|(n, _)| *n == "mv_a") {
            p.1 = 1.0;
        }
    }

    let mut waves: [WaveDef; MAX_WAVES] = Default::default();
    for (i, w) in waves.iter_mut().enumerate() {
        let k = |s: &str| format!("wavecode_{i}_{s}");
        w.enabled = num(&k("enabled"), 0.0) != 0.0;
        w.samples = num(&k("samples"), 512.0) as i32;
        w.sep = num(&k("sep"), 0.0) as i32;
        w.spectrum = num(&k("bspectrum"), 0.0) != 0.0;
        w.use_dots = num(&k("busedots"), 0.0) != 0.0;
        w.thick = num(&k("bdrawthick"), 0.0) != 0.0;
        w.additive = num(&k("badditive"), 0.0) != 0.0;
        w.scaling = num(&k("scaling"), 1.0);
        w.smoothing = num(&k("smoothing"), 0.5);
        w.r = num(&k("r"), 1.0);
        w.g = num(&k("g"), 1.0);
        w.b = num(&k("b"), 1.0);
        w.a = num(&k("a"), 1.0);
        w.init = read_code(&map, &format!("wave_{i}_init"));
        w.per_frame = read_code(&map, &format!("wave_{i}_per_frame"));
        w.per_point = read_code(&map, &format!("wave_{i}_per_point"));
    }
    let mut shapes: [ShapeDef; MAX_SHAPES] = Default::default();
    for (i, s) in shapes.iter_mut().enumerate() {
        let k = |n: &str| format!("shapecode_{i}_{n}");
        let d = ShapeDef::default();
        s.enabled = num(&k("enabled"), 0.0) != 0.0;
        s.sides = num(&k("sides"), d.sides as f64) as i32;
        s.additive = num(&k("additive"), 0.0) != 0.0;
        s.thick = num(&k("thickoutline"), 0.0) != 0.0;
        s.textured = num(&k("textured"), 0.0) != 0.0;
        s.instances = num(&k("num_inst"), 1.0) as i32;
        s.x = num(&k("x"), d.x);
        s.y = num(&k("y"), d.y);
        s.rad = num(&k("rad"), d.rad);
        s.ang = num(&k("ang"), d.ang);
        s.tex_ang = num(&k("tex_ang"), d.tex_ang);
        s.tex_zoom = num(&k("tex_zoom"), d.tex_zoom);
        s.r = num(&k("r"), d.r);
        s.g = num(&k("g"), d.g);
        s.b = num(&k("b"), d.b);
        s.a = num(&k("a"), d.a);
        s.r2 = num(&k("r2"), d.r2);
        s.g2 = num(&k("g2"), d.g2);
        s.b2 = num(&k("b2"), d.b2);
        s.a2 = num(&k("a2"), d.a2);
        s.border_r = num(&k("border_r"), d.border_r);
        s.border_g = num(&k("border_g"), d.border_g);
        s.border_b = num(&k("border_b"), d.border_b);
        s.border_a = num(&k("border_a"), d.border_a);
        s.init = read_code(&map, &format!("shape_{i}_init"));
        s.per_frame = read_code(&map, &format!("shape_{i}_per_frame"));
    }

    Preset {
        name: name.to_string(),
        version,
        warp_ps_version: warp_v,
        comp_ps_version: comp_v,
        params,
        per_frame_init: read_code(&map, "per_frame_init_"),
        per_frame: read_code(&map, "per_frame_"),
        per_pixel: read_code(&map, "per_pixel_"),
        warp_shader: if warp_v > 0 { read_code(&map, "warp_") } else { String::new() },
        comp_shader: if comp_v > 0 { read_code(&map, "comp_") } else { String::new() },
        waves,
        shapes,
    }
}

/// Flow mode: build one preset from three — motion (per-frame/per-pixel/warp) from `motion`,
/// waveforms and shapes from `waves`, colour treatment (composite shader, gamma, echo,
/// brighten/darken/solarize/invert) from `colors`. Each part can then be swapped on its own.
pub fn compose(motion: &Preset, waves: &Preset, colors: &Preset) -> Preset {
    const COLOR_KEYS: &[&str] = &["gamma", "echo_zoom", "echo_alpha", "echo_orient", "brighten", "darken", "solarize", "invert", "_shader"];
    const WAVE_KEYS: &[&str] = &[
        "wave_mode", "wave_additive", "wave_usedots", "wave_thick", "_mod_wave_alpha_by_volume", "wave_brighten", "wave_a",
        "_wave_scale", "_wave_smoothing", "wave_mystery", "_mod_wave_alpha_start", "_mod_wave_alpha_end", "wave_r", "wave_g",
        "wave_b", "wave_x", "wave_y",
    ];
    let mut p = motion.clone();
    for (k, v) in p.params.iter_mut() {
        if COLOR_KEYS.contains(k) {
            *v = colors.param(k);
        } else if WAVE_KEYS.contains(k) {
            *v = waves.param(k);
        }
    }
    p.waves = waves.waves.clone();
    p.shapes = waves.shapes.clone();
    p.comp_shader = colors.comp_shader.clone();
    p.comp_ps_version = colors.comp_ps_version;
    p.name = format!("{} × {} × {}", motion.name, waves.name, colors.name);
    p
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn composes_three_presets() {
        let a = parse("a", "zoom=1.1
per_frame_1=rot=0.2;
fGammaAdj=1.0
");
        let b = parse("b", "nWaveMode=5
wavecode_0_enabled=1
");
        let c = parse("c", "fGammaAdj=3.0
MILKDROP_PRESET_VERSION=201
PSVERSION=2
comp_1=`shader_body { ret = 1; }
");
        let p = compose(&a, &b, &c);
        assert_eq!(p.param("zoom"), 1.1);
        assert_eq!(p.param("wave_mode"), 5.0);
        assert_eq!(p.param("gamma"), 3.0);
        assert!(p.waves[0].enabled);
        assert!(p.comp_shader.contains("shader_body"));
        assert!(p.per_frame.contains("rot"));
    }

    #[test]
    fn parses_basic_preset() {
        let t = "[preset00]\nfDecay=0.9\nzoom=1.02\nper_frame_1=rot = 0.1;\nper_frame_2=zoom = zoom + bass*0.01;\n\
                 wavecode_0_enabled=1\nwave_0_per_point1=x=sample;\nMILKDROP_PRESET_VERSION=201\nPSVERSION_WARP=2\nPSVERSION_COMP=2\n\
                 warp_1=`shader_body {\nwarp_2=`ret = tex2D(sampler_main, uv).xyz;\nwarp_3=`}\n";
        let p = parse("t", t);
        assert_eq!(p.param("decay"), 0.9);
        assert_eq!(p.param("zoom"), 1.02);
        assert!(p.per_frame.contains("bass*0.01"));
        assert!(p.waves[0].enabled);
        assert_eq!(p.waves[0].per_point.trim(), "x=sample;");
        assert!(p.warp_shader.contains("shader_body"));
        assert_eq!(p.warp_ps_version, 2);
    }
}
