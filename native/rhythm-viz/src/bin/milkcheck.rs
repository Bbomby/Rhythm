//! milkcheck — batch compatibility checker / converter for MilkDrop presets.
//!
//! Usage:
//!   milkcheck <preset-dir-or-file> [--out <dir>] [--glsl <dir>] [--frames N] [--report <file.tsv>]
//!
//! For every `.milk` file it parses the preset, compiles all EEL code,
//! translates warp/comp HLSL shaders to GLSL ES, runs a few frames of the
//! engine on synthetic audio, and reports what works. With `--glsl` the
//! translated shaders are written out (validate them with glslangValidator);
//! with `--out` every preset that passed is copied there (a ready-to-import
//! pack for the Rhythm app).

use rhythm_viz::{audio, engine, hlsl, preset};
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::time::Instant;

fn collect(p: &Path, out: &mut Vec<PathBuf>) {
    if p.is_dir() {
        if let Ok(rd) = fs::read_dir(p) {
            let mut v: Vec<_> = rd.flatten().map(|e| e.path()).collect();
            v.sort();
            for e in v {
                collect(&e, out);
            }
        }
    } else if p.extension().map(|e| e.eq_ignore_ascii_case("milk")).unwrap_or(false) {
        out.push(p.to_path_buf());
    }
}

fn sanitize(s: &str) -> String {
    s.chars().map(|c| if c.is_ascii_alphanumeric() || c == '-' || c == '_' { c } else { '_' }).collect()
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() < 2 {
        eprintln!("usage: milkcheck <dir|file.milk> [--out dir] [--glsl dir] [--frames N] [--report file.tsv]");
        std::process::exit(2);
    }
    let mut out_dir: Option<PathBuf> = None;
    let mut glsl_dir: Option<PathBuf> = None;
    let mut report: Option<PathBuf> = None;
    let mut frames = 30usize;
    let mut i = 2;
    while i < args.len() {
        match args[i].as_str() {
            "--out" => {
                out_dir = Some(PathBuf::from(&args[i + 1]));
                i += 1;
            }
            "--glsl" => {
                glsl_dir = Some(PathBuf::from(&args[i + 1]));
                i += 1;
            }
            "--report" => {
                report = Some(PathBuf::from(&args[i + 1]));
                i += 1;
            }
            "--frames" => {
                frames = args[i + 1].parse().unwrap_or(30);
                i += 1;
            }
            _ => {}
        }
        i += 1;
    }
    let mut files = Vec::new();
    collect(Path::new(&args[1]), &mut files);
    eprintln!("{} presets", files.len());
    for d in [&out_dir, &glsl_dir].into_iter().flatten() {
        fs::create_dir_all(d).ok();
    }
    if let Some(dir) = &glsl_dir {
        // the built-in MilkDrop 1 shaders, so they can be validated too
        let w = hlsl::translate(&hlsl::default_warp(), hlsl::ShaderKind::Warp).unwrap();
        let c = hlsl::translate(&hlsl::default_comp(), hlsl::ShaderKind::Comp).unwrap();
        fs::write(dir.join("_default.warp.frag"), &w.glsl).ok();
        fs::write(dir.join("_default.comp.frag"), &c.glsl).ok();
        for (name, src) in rhythm_viz::render::classic::all_sources() {
            fs::write(dir.join(format!("_{name}")), src).ok();
        }
    }

    // synthetic music-ish audio so equations see non-trivial values
    {
        let sr = 44100usize;
        let data: Vec<f32> = (0..sr * 2)
            .flat_map(|i| {
                let t = i as f32 / sr as f32;
                let kick = (t * 2.0).fract();
                let v = 0.5 * (t * 55.0 * std::f32::consts::TAU).sin() * (-kick * 8.0).exp()
                    + 0.2 * (t * 440.0 * std::f32::consts::TAU).sin()
                    + 0.1 * (t * 3520.0 * std::f32::consts::TAU).sin();
                [v, v * 0.9]
            })
            .collect();
        audio::ring().lock().unwrap().push_f32(&data, 2, sr as u32, -1);
    }

    let mut rep = String::from("file\tversion\teel_ok\twarp\tcomp\tblur\tuser_textures\tus_per_frame\twarnings\n");
    let (mut n_ok, mut n_eel_err, mut n_warp, mut n_comp, mut n_md2) = (0, 0, 0, 0, 0);
    let mut total_us = 0u128;
    for (idx, f) in files.iter().enumerate() {
        let Ok(bytes) = fs::read(f) else { continue };
        let text = String::from_utf8_lossy(&bytes);
        let name = f.file_stem().unwrap().to_string_lossy().to_string();
        let p = preset::parse(&name, &text);
        let is_md2 = p.warp_ps_version > 0 || p.comp_ps_version > 0;
        if is_md2 {
            n_md2 += 1;
        }
        let mut e = engine::Engine::new(engine::EngineConfig::default());
        let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let warns = e.load(p.clone());
            let t0 = Instant::now();
            for _ in 0..frames {
                e.step(1.0 / 60.0, None, true, 1024, 576);
            }
            (warns, t0.elapsed().as_micros() / frames.max(1) as u128)
        }));
        let (warns, us) = match res {
            Ok(v) => v,
            Err(_) => (vec!["PANIC".to_string()], 0),
        };
        total_us += us;
        let rt = e.current.as_ref();
        let eel_ok = !warns.iter().any(|w| !w.contains("shader"));
        let warp_ok = rt.map(|r| r.warp_is_custom).unwrap_or(false);
        let comp_ok = rt.map(|r| r.comp_is_custom).unwrap_or(false);
        let blur = rt.map(|r| r.warp.max_blur.max(r.comp.max_blur)).unwrap_or(0);
        let users: Vec<String> = rt
            .map(|r| hlsl::user_textures(&r.warp).into_keys().chain(hlsl::user_textures(&r.comp).into_keys()).collect())
            .unwrap_or_default();
        if eel_ok {
            n_ok += 1;
        } else {
            n_eel_err += 1;
        }
        if warp_ok {
            n_warp += 1;
        }
        if comp_ok {
            n_comp += 1;
        }
        if let (Some(dir), Some(r)) = (&glsl_dir, rt) {
            let base = format!("{:05}_{}", idx, sanitize(&name));
            let tag = |t: &hlsl::Translated| if t.typed { "t" } else { "k" };
            if r.warp_is_custom {
                fs::write(dir.join(format!("{base}.warp.{}.frag", tag(&r.warp))), &r.warp.glsl).ok();
            }
            if r.comp_is_custom {
                fs::write(dir.join(format!("{base}.comp.{}.frag", tag(&r.comp))), &r.comp.glsl).ok();
            }
        }
        if let Some(dir) = &out_dir {
            if eel_ok {
                fs::copy(f, dir.join(f.file_name().unwrap())).ok();
            }
        }
        rep.push_str(&format!(
            "{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\n",
            f.display(),
            p.version,
            eel_ok,
            if p.warp_ps_version > 0 { if warp_ok { "ok" } else { "fallback" } } else { "md1" },
            if p.comp_ps_version > 0 { if comp_ok { "ok" } else { "fallback" } } else { "md1" },
            blur,
            users.join(","),
            us,
            warns.join(" | ").replace(['\t', '\n'], " ")
        ));
        if (idx + 1) % 500 == 0 {
            eprintln!("  {}/{}", idx + 1, files.len());
        }
    }
    let n = files.len().max(1);
    eprintln!(
        "EEL ok: {n_ok}/{} ({:.1}%), EEL errors: {n_eel_err}; MD2 presets: {n_md2}; warp translated: {n_warp}; comp translated: {n_comp}; avg CPU per frame: {} us",
        files.len(),
        100.0 * n_ok as f64 / n as f64,
        total_us / n as u128
    );
    if let Some(r) = report {
        let mut fh = fs::File::create(r).unwrap();
        fh.write_all(rep.as_bytes()).unwrap();
    }
}
