//! songmap — decode audio files and print the analysed structure (tempo, sections).
//! cargo run --release --features tools --bin songmap -- <file>...
use rhythm_viz::analysis::SongAnalyzer;
use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::DecoderOptions;
use symphonia::core::formats::FormatOptions;
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;

fn decode(path: &str) -> Option<(Vec<f32>, u32)> {
    let file = std::fs::File::open(path).ok()?;
    let mss = MediaSourceStream::new(Box::new(file), Default::default());
    let mut hint = Hint::new();
    if let Some(ext) = std::path::Path::new(path).extension().and_then(|e| e.to_str()) {
        hint.with_extension(ext);
    }
    let probed = symphonia::default::get_probe().format(&hint, mss, &FormatOptions::default(), &MetadataOptions::default()).ok()?;
    let mut format = probed.format;
    let track = format.default_track()?.clone();
    let mut dec = symphonia::default::get_codecs().make(&track.codec_params, &DecoderOptions::default()).ok()?;
    let sr = track.codec_params.sample_rate?;
    let mut mono = Vec::new();
    while let Ok(packet) = format.next_packet() {
        if packet.track_id() != track.id {
            continue;
        }
        let Ok(buf) = dec.decode(&packet) else { continue };
        let spec = *buf.spec();
        let ch = spec.channels.count();
        let mut sb = SampleBuffer::<f32>::new(buf.capacity() as u64, spec);
        sb.copy_interleaved_ref(buf);
        for f in sb.samples().chunks(ch) {
            mono.push(f.iter().sum::<f32>() / ch as f32);
        }
    }
    Some((mono, sr))
}

fn mmss(t: f32) -> String {
    format!("{}:{:02}", (t / 60.0) as u32, (t % 60.0) as u32)
}

fn main() {
    for path in std::env::args().skip(1) {
        let Some((pcm, sr)) = decode(&path) else {
            eprintln!("cannot decode {path}");
            continue;
        };
        let t0 = std::time::Instant::now();
        let mut a = SongAnalyzer::new(sr);
        a.begin(0);
        for (k, chunk) in pcm.chunks(4096).enumerate() {
            a.push(chunk, (k * 4096) as i64 * 1_000_000 / sr as i64);
        }
        let m = a.finish();
        let name = std::path::Path::new(&path).file_stem().unwrap().to_string_lossy().to_string();
        println!("{name}: {:.1} bpm, {} beats, {} phrases, {} ({} ms)", m.bpm, m.beats.len(), m.phrases.len(), mmss(m.duration), t0.elapsed().as_millis());
        let keys = m.keys.iter().map(|(t, k)| format!("{} {} @{}", k.name(), k.camelot(), mmss(*t))).collect::<Vec<_>>().join(", ");
        let tempos = m.tempos.iter().map(|(t, b)| format!("{b:.1} @{}", mmss(*t))).collect::<Vec<_>>().join(", ");
        println!("   key [{keys}] conf {:.2}  tempo [{tempos}]  rms {:.3} flux {:.1} bright {:.2}", m.key.map(|k| k.conf).unwrap_or(0.0), m.rms, m.flux, m.bright);
        {
            let x = &m.mix;
            let f = |v: &[f32]| v.iter().map(|x| format!("{x:.2}")).collect::<Vec<_>>().join(" ");
            println!("   mix: riddim {:.2} rep {:.2} sparse {:.2} sub {} steady {:.2} bars {} bands [{}]", x.riddim, x.repetition, x.sparse, x.sub_note, x.sub_steady, x.bars, f(&x.bands));
            if std::env::var("FEATS").is_ok() {
                println!("FEAT\t{name}\t{:.2}\t{:.3}\t{:.3}\t{:.3}\t{}\t{:.3}\t{:.3}\t{}\t{}\t{:.3}\t{:.3}\t{:.4}\t{:.3}", m.bpm, m.key.map(|k| k.conf).unwrap_or(0.0), x.repetition, x.sparse, x.sub_note, x.sub_steady, x.riddim, x.bars, f(&x.bands), x.stab, x.bright, x.atonal, x.halftime);
                println!("GRID\t{name}\t{}\t{}\t{}", f(&x.low), f(&x.mid), f(&x.high));
            }
        }
        if std::env::var("PROFILE").is_ok() {
            for (t, rms, kick, br) in rhythm_viz::analysis::phrase_profile(&a.frames, a.hop_secs(), &m) {
                let bar = |v: f32, k: f32| "#".repeat(((v * k) as usize).min(40));
                println!("   {:>5} rms {:<22} kick {:<22} hi {}", mmss(t), bar(rms, 120.0), bar(kick, 40.0), bar(br, 1.5));
            }
        }
        for s in &m.sections {
            println!("   {:>5} - {:>5}  {:<8} energy {:.2}", mmss(s.start), mmss(s.end), s.kind, s.energy);
        }
    }
}
