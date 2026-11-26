//! milkdesc — build a descriptor index for a folder of MilkDrop presets.
//!
//!   milkdesc <presets dir> --out descriptors.tsv [--threads N]
//!
//! Each line: `<file name>\tmotion\treact\tbusy\tbright\thue\tsat` (see rhythm_viz::describe).
//! The scene seeder in the app uses these to pick presets by look.

use rhythm_viz::describe;
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;

fn collect(p: &Path, out: &mut Vec<PathBuf>) {
    if p.is_dir() {
        if let Ok(rd) = fs::read_dir(p) {
            for e in rd.flatten() {
                collect(&e.path(), out);
            }
        }
    } else if p.extension().map(|e| e.eq_ignore_ascii_case("milk")).unwrap_or(false) {
        out.push(p.to_path_buf());
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() < 2 {
        eprintln!("usage: milkdesc <dir> --out descriptors.tsv [--threads N]");
        std::process::exit(2);
    }
    let mut out = PathBuf::from("descriptors.tsv");
    let mut threads = std::thread::available_parallelism().map(|n| n.get()).unwrap_or(4);
    let mut limit = usize::MAX;
    let mut i = 2;
    while i < args.len() {
        match args[i].as_str() {
            "--out" => {
                out = PathBuf::from(&args[i + 1]);
                i += 1;
            }
            "--limit" => {
                limit = args[i + 1].parse().unwrap_or(usize::MAX);
                i += 1;
            }
            "--threads" => {
                threads = args[i + 1].parse().unwrap_or(threads);
                i += 1;
            }
            _ => {}
        }
        i += 1;
    }
    let mut files = Vec::new();
    collect(Path::new(&args[1]), &mut files);
    files.sort();
    if limit < files.len() {
        // spread the sample over the whole collection
        let step = files.len() / limit;
        files = files.into_iter().step_by(step.max(1)).take(limit).collect();
    }
    let files = Arc::new(files);
    let next = Arc::new(AtomicUsize::new(0));
    let total = files.len();
    let handles: Vec<_> = (0..threads)
        .map(|_| {
            let files = files.clone();
            let next = next.clone();
            std::thread::spawn(move || {
                let mut rows = Vec::new();
                loop {
                    let k = next.fetch_add(1, Ordering::Relaxed);
                    if k >= files.len() {
                        break;
                    }
                    if k.is_multiple_of(2000) {
                        eprintln!("{k}/{total}");
                    }
                    let p = &files[k];
                    let Ok(bytes) = fs::read(p) else { continue };
                    let text = String::from_utf8(bytes.clone()).unwrap_or_else(|_| bytes.iter().map(|&b| b as char).collect());
                    let name = p.file_name().unwrap().to_string_lossy().to_string();
                    // a broken preset must not take the whole run down
                    let d = std::panic::catch_unwind(|| describe::describe(&name, &text)).ok().flatten();
                    if let Some(d) = d {
                        rows.push((name, d.to_tsv()));
                    }
                }
                rows
            })
        })
        .collect();
    let mut rows: Vec<(String, String)> = handles.into_iter().flat_map(|h| h.join().unwrap_or_default()).collect();
    rows.sort();
    let mut f = fs::File::create(&out).expect("create output");
    writeln!(f, "#name\tmotion\treact\tbusy\tbright\thue\tsat").unwrap();
    for (n, d) in &rows {
        writeln!(f, "{n}\t{d}").unwrap();
    }
    eprintln!("described {} of {} presets -> {}", rows.len(), total, out.display());
}
