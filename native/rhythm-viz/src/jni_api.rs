//! JNI entry points for `chromahub.rhythm.app.visualizer.NativeVisualizer`.
//!
//! Threading: audio push / UI bands are called from the player and UI threads
//! and only touch the global audio ring. Engine handles are used from the
//! GLSurfaceView render thread, except `nativeLoadPreset` which may come from
//! any thread; a mutex guards each handle.

use crate::analysis::{LiveEvent, SongAnalyzer};
use crate::audio;
use crate::engine::{Engine, EngineConfig};
use crate::preset;
use crate::render::Renderer;
use jni::objects::{JByteBuffer, JClass, JFloatArray, JString};
use jni::sys::{jboolean, jfloat, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::ffi::{c_char, c_void, CString};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Mutex, Once};

#[link(name = "EGL")]
extern "C" {
    fn eglGetProcAddress(name: *const c_char) -> *const c_void;
}
extern "C" {
    fn dlopen(filename: *const c_char, flag: i32) -> *mut c_void;
    fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
}

const TAG: &str = "RhythmViz";

fn init_log() {
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        android_logger::init_once(android_logger::Config::default().with_max_level(log::LevelFilter::Info).with_tag(TAG));
    });
}

/// Song-structure analysis fed from the PCM tap (one song at a time).
struct Analysis {
    enabled: bool,
    an: Option<SongAnalyzer>,
    pending_offset: Option<(i64, bool)>,
    mono: Vec<f32>,
}

fn analysis() -> &'static Mutex<Analysis> {
    static A: std::sync::OnceLock<Mutex<Analysis>> = std::sync::OnceLock::new();
    A.get_or_init(|| Mutex::new(Analysis { enabled: false, an: None, pending_offset: None, mono: Vec::new() }))
}

fn feed_analysis(data_f32: &[f32], channels: usize, sample_rate: u32, pts_us: i64) {
    let mut a = analysis().lock().unwrap_or_else(|e| e.into_inner());
    if !a.enabled || channels == 0 {
        return;
    }
    let frames = data_f32.len() / channels;
    let mut mono = std::mem::take(&mut a.mono);
    mono.clear();
    mono.extend((0..frames).map(|f| {
        let mut s = 0.0;
        for c in 0..channels.min(2) {
            s += data_f32[f * channels + c];
        }
        s / channels.min(2) as f32
    }));
    let need_new = a.an.as_ref().map(|x| x.sample_rate != sample_rate).unwrap_or(true);
    if need_new {
        a.an = Some(SongAnalyzer::new(sample_rate));
    }
    if let Some((off, fresh)) = a.pending_offset.take() {
        let an = a.an.as_mut().unwrap();
        if fresh {
            an.begin(off)
        } else {
            an.resync(off)
        }
    }
    if let Some(an) = a.an.as_mut() {
        an.push(&mono, pts_us);
    }
    a.mono = mono;
}

pub const MAX_LAYERS: usize = 12;

/// One visualizer layer: its own preset engine + GPU pipeline, mixed on screen.
struct Layer {
    engine: Engine,
    renderer: Option<Renderer>,
    blend: i32,
    opacity: f32,
    /// 0 = always, 1 = bass, 2 = mids, 3 = treble
    band: i32,
    band_amount: f32,
    gate: f32,
    /// entry rules decide this (phrases / sections); faded smoothly
    visible: bool,
    vis: f32,
    /// 0 = MilkDrop preset, 1 = classic style, 2 = video
    kind: i32,
    style: i32,
    classic: Option<crate::render::classic::ClassicRenderer>,
    video: Option<crate::render::video::VideoGpu>,
    /// mapping (render::mapping::MAP_*), its 1..6 detail, and whether it follows the shared tempo clock
    fx: i32,
    fx_folds: i32,
    fx_sync: bool,
    /// shared mapping controls: clock rate, swirl with distance from the centre, and zoom
    fx_speed: f32,
    fx_twist: f32,
    fx_depth: f32,
}

impl Layer {
    fn new(mesh: (usize, usize)) -> Layer {
        Layer {
            engine: Engine::new(EngineConfig { mesh_w: mesh.0, mesh_h: mesh.1 }),
            renderer: None,
            blend: crate::render::mixer::BLEND_KEY,
            opacity: 0.9,
            band: 0,
            band_amount: 0.0,
            gate: 1.0,
            visible: true,
            vis: 0.0,
            kind: 0,
            style: 0,
            classic: None,
            video: None,
            fx: 0,
            fx_folds: 4,
            fx_sync: true,
            fx_speed: 1.0,
            fx_twist: 0.0,
            fx_depth: 1.0,
        }
    }
}

struct State {
    layers: Vec<Layer>,
    master: crate::audio::MilkAnalyzer,
    mixer: Option<crate::render::mixer::Mixer>,
    mesh: (usize, usize),
    max_tex: i32,
    fade_secs: f32,
    preset_secs: f32,
    screen: (i32, i32),
    fps: f32,
    /// resolution factor for raymarched scenes; drops when the frame rate cannot hold
    scene_scale: f32,
    scene_check: u32,
    pending_art: Option<(Vec<u8>, i32, i32)>,
    log: Vec<String>,
    /// visualizer chromatic aberration intensity (0 = off) and smoothed per-channel amounts
    chroma: f32,
    chroma_amp: [f32; 3],
    /// motion parallax: target tilt x, y in -1..1 and strength, and the smoothed tilt
    parallax: [f32; 3],
    parallax_now: [f32; 2],
    /// blend effects being played: echo 0..1, echo repeat time in seconds, reverb 0..1
    blend_fx: [f32; 3],
    /// smoothed echo and reverb, and the time since the last drawn echo repeat
    blend_now: [f32; 2],
    echo_clock: f32,
    time: f32,
    classic_audio: crate::render::classic::ClassicAudio,
    palette: [[f32; 3]; 2],
    /// sharp beat envelope (bass hits), decays in ~0.18 s
    beat_env: f32,
    /// song tempo (from the analysis; 120 until known) and a clock counting beats
    bpm: f32,
    beat_clock: f32,
}

impl State {
    /// Per-layer feedback resolution: the quality budget is shared between layers.
    fn layer_tex(&self) -> i32 {
        let n = self.layers.len().max(1) as f32;
        ((self.max_tex as f32 / n.sqrt()).round() as i32).clamp(320, 2048)
    }
}

fn make_gl() -> glow::Context {
    unsafe {
        let lib = CString::new("libGLESv3.so").unwrap();
        let handle = dlopen(lib.as_ptr(), 1 /* RTLD_LAZY */);
        glow::Context::from_loader_function(|name| {
            let c = CString::new(name).unwrap();
            let mut p = if handle.is_null() { std::ptr::null_mut() } else { dlsym(handle, c.as_ptr()) as *const c_void };
            if p.is_null() {
                p = eglGetProcAddress(c.as_ptr());
            }
            p
        })
    }
}

/// Create the GPU side of a layer (GL thread only).
fn ensure_renderer(s: &mut State, i: usize) -> bool {
    if s.layers[i].kind == 1 {
        if s.layers[i].classic.is_none() {
            match unsafe { crate::render::classic::ClassicRenderer::new(make_gl()) } {
                Ok(c) => s.layers[i].classic = Some(c),
                Err(e) => log::error!("classic init failed: {e}"),
            }
        }
        return true;
    }
    if s.layers[i].kind != 0 || s.layers[i].renderer.is_some() {
        return true;
    }
    let tex = s.layer_tex();
    match unsafe { Renderer::new(make_gl()) } {
        Ok(mut r) => {
            r.fade_secs = s.fade_secs;
            r.max_tex = tex;
            if let Some((d, w, hh)) = s.pending_art.clone() {
                r.set_album_art(d, w, hh);
            }
            if s.screen.0 > 0 {
                let _ = r.resize(s.screen.0, s.screen.1);
            }
            s.layers[i].renderer = Some(r);
            // rebuild programs for whatever preset the engine holds
            s.layers[i].engine.out.generation = s.layers[i].engine.out.generation.wrapping_add(1);
            true
        }
        Err(e) => {
            log::error!("layer {i} renderer init failed: {e}");
            s.log.push(format!("renderer init failed: {e}"));
            false
        }
    }
}

type Handle = Mutex<State>;

fn with<R>(h: jlong, f: impl FnOnce(&mut State) -> R) -> Option<R> {
    if h == 0 {
        return None;
    }
    let m = unsafe { &*(h as *const Handle) };
    let mut g = m.lock().unwrap_or_else(|e| e.into_inner());
    catch_unwind(AssertUnwindSafe(|| f(&mut g))).ok()
}

fn jstr(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s).map(|j| j.into_raw()).unwrap_or(std::ptr::null_mut())
}

/// Read a direct ByteBuffer region.
unsafe fn direct<'a>(env: &mut JNIEnv, buf: &JByteBuffer, offset: jint, len: jint) -> Option<&'a [u8]> {
    let p = env.get_direct_buffer_address(buf).ok()?;
    let cap = env.get_direct_buffer_capacity(buf).ok()?;
    let (o, l) = (offset.max(0) as usize, len.max(0) as usize);
    if o + l > cap {
        return None;
    }
    Some(std::slice::from_raw_parts(p.add(o), l))
}

// ------------------------------------------------------------------ audio (no handle)

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativePushPcm(
    mut env: JNIEnv,
    _c: JClass,
    buf: JByteBuffer,
    offset: jint,
    len: jint,
    encoding: jint,
    channels: jint,
    sample_rate: jint,
    pts_us: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        let Some(bytes) = direct(&mut env, &buf, offset, len) else { return };
        let mut ring = audio::ring().lock().unwrap_or_else(|e| e.into_inner());
        // encoding: 0 = s16, 1 = f32, 2 = s24 packed, 3 = s32 (all little-endian)
        match encoding {
            0 => {
                let tmp: Vec<i16> = bytes.chunks_exact(2).map(|c| i16::from_le_bytes([c[0], c[1]])).collect();
                ring.push_i16(&tmp, channels as usize, sample_rate as u32, pts_us);
                drop(ring);
                let f: Vec<f32> = tmp.iter().map(|&x| x as f32 / 32768.0).collect();
                feed_analysis(&f, channels as usize, sample_rate as u32, pts_us);
                return;
            }
            1 => {
                let tmp: Vec<f32> = bytes.chunks_exact(4).map(|c| f32::from_le_bytes([c[0], c[1], c[2], c[3]])).collect();
                ring.push_f32(&tmp, channels as usize, sample_rate as u32, pts_us);
                drop(ring);
                feed_analysis(&tmp, channels as usize, sample_rate as u32, pts_us);
            }
            2 => {
                const K: f32 = 1.0 / 8_388_608.0;
                let tmp: Vec<f32> = bytes
                    .chunks_exact(3)
                    .map(|c| (i32::from_le_bytes([0, c[0], c[1], c[2]]) >> 8) as f32 * K)
                    .collect();
                ring.push_f32(&tmp, channels as usize, sample_rate as u32, pts_us);
                drop(ring);
                feed_analysis(&tmp, channels as usize, sample_rate as u32, pts_us);
            }
            3 => {
                const K: f32 = 1.0 / 2_147_483_648.0;
                let tmp: Vec<f32> = bytes.chunks_exact(4).map(|c| i32::from_le_bytes([c[0], c[1], c[2], c[3]]) as f32 * K).collect();
                ring.push_f32(&tmp, channels as usize, sample_rate as u32, pts_us);
                drop(ring);
                feed_analysis(&tmp, channels as usize, sample_rate as u32, pts_us);
            }
            _ => {}
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeClearAudio(_env: JNIEnv, _c: JClass) {
    let _ = catch_unwind(|| audio::ring().lock().map(|mut r| r.clear()));
}

/// Fills `out` with 32 smoothed bands + [level, bass, mid, treble, beat].
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeUiBands(
    env: JNIEnv,
    _c: JClass,
    out: JFloatArray,
    pos_us: jlong,
    has_pos: jboolean,
    playing: jboolean,
    dt: jfloat,
) {
    let r = catch_unwind(AssertUnwindSafe(|| {
        let mut v = [0f32; audio::UI_BANDS + 5];
        let at = if has_pos != JNI_FALSE { Some(pos_us) } else { None };
        audio::ui_analyzer().lock().unwrap_or_else(|e| e.into_inner()).update(at, playing != JNI_FALSE, dt, &mut v);
        v
    }));
    if let Ok(v) = r {
        let n = env.get_array_length(&out).unwrap_or(0).max(0) as usize;
        let _ = env.set_float_array_region(&out, 0, &v[..n.min(v.len())]);
    }
}

// ------------------------------------------------------------------ engine handle

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeCreate(
    _env: JNIEnv,
    _c: JClass,
    mesh_w: jint,
    mesh_h: jint,
    max_tex: jint,
) -> jlong {
    init_log();
    let mesh = (mesh_w.clamp(8, 96) as usize, mesh_h.clamp(6, 72) as usize);
    let mut base = Layer::new(mesh);
    base.blend = crate::render::mixer::BLEND_NORMAL;
    base.opacity = 1.0;
    let st = State {
        layers: vec![base],
        master: crate::audio::MilkAnalyzer::new(),
        mixer: None,
        mesh,
        max_tex: max_tex.clamp(256, 2048),
        fade_secs: 2.0,
        preset_secs: 30.0,
        screen: (0, 0),
        fps: 60.0,
        scene_scale: 1.0,
        scene_check: 0,
        pending_art: None,
        log: Vec::new(),
        chroma: 0.0,
        chroma_amp: [0.0; 3],
        parallax: [0.0; 3],
        parallax_now: [0.0; 2],
        blend_fx: [0.0, 0.375, 0.0],
        blend_now: [0.0; 2],
        echo_clock: 0.0,
        time: 0.0,
        classic_audio: crate::render::classic::ClassicAudio::new(),
        palette: [[0.55, 0.65, 1.0], [1.0, 0.45, 0.8]],
        beat_env: 0.0,
        bpm: 120.0,
        beat_clock: 0.0,
    };
    Box::into_raw(Box::new(Mutex::new(st))) as jlong
}

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeDestroy(_env: JNIEnv, _c: JClass, h: jlong) {
    if h != 0 {
        let b = unsafe { Box::from_raw(h as *mut Handle) };
        // GL objects belong to the (already destroyed) context; just drop CPU state.
        if let Ok(mut s) = b.lock() {
            for l in s.layers.iter_mut() {
                if let Some(r) = l.renderer.take() {
                    std::mem::forget(r);
                }
            }
            if let Some(m) = s.mixer.take() {
                std::mem::forget(m);
            }
        }
        drop(b);
    }
}

fn load_into(s: &mut State, layer: usize, name: &str, text: &str) -> String {
    if layer >= s.layers.len() {
        return "no such layer".into();
    }
    let p = preset::parse(name, text);
    let secs = s.preset_secs as f64;
    let l = &mut s.layers[layer];
    l.engine.set_preset_duration(secs);
    let w = l.engine.load(p);
    for x in &w {
        log::warn!("{name}: {x}");
    }
    w.join("\n")
}

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeLoadPreset(
    mut env: JNIEnv,
    _c: JClass,
    h: jlong,
    name: JString,
    text: JString,
) -> jstring {
    let name: String = env.get_string(&name).map(|s| s.into()).unwrap_or_default();
    let text: String = env.get_string(&text).map(|s| s.into()).unwrap_or_default();
    let warn = with(h, |s| load_into(s, 0, &name, &text)).unwrap_or_else(|| "engine error".to_string());
    jstr(&mut env, &warn)
}

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeLoadPresetLayer(
    mut env: JNIEnv,
    _c: JClass,
    h: jlong,
    layer: jint,
    name: JString,
    text: JString,
) -> jstring {
    let name: String = env.get_string(&name).map(|s| s.into()).unwrap_or_default();
    let text: String = env.get_string(&text).map(|s| s.into()).unwrap_or_default();
    let warn = with(h, |s| load_into(s, layer.max(0) as usize, &name, &text)).unwrap_or_else(|| "engine error".to_string());
    jstr(&mut env, &warn)
}

/// Grow / shrink the layer stack (1..=12). New layers start empty until a preset is loaded.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetLayerCount(_env: JNIEnv, _c: JClass, h: jlong, n: jint) {
    with(h, |s| {
        let n = (n.max(1) as usize).min(MAX_LAYERS);
        while s.layers.len() > n {
            if let Some(mut l) = s.layers.pop() {
                // GL objects are released with the context; avoid GL calls off the GL thread
                if let Some(r) = l.renderer.take() {
                    std::mem::forget(r);
                }
            }
        }
        while s.layers.len() < n {
            let l = Layer::new(s.mesh);
            s.layers.push(l);
        }
        // the quality budget changed: resize every layer on the next frame
        let tex = s.layer_tex();
        for l in s.layers.iter_mut() {
            if let Some(r) = l.renderer.as_mut() {
                r.max_tex = tex;
            }
        }
        s.screen.0 = -s.screen.0.abs(); // negative = "needs resize"
    });
}

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetLayerParams(
    _env: JNIEnv,
    _c: JClass,
    h: jlong,
    layer: jint,
    blend: jint,
    opacity: jfloat,
    band: jint,
    band_amount: jfloat,
) {
    with(h, |s| {
        if let Some(l) = s.layers.get_mut(layer.max(0) as usize) {
            l.blend = blend;
            l.opacity = opacity.clamp(0.0, 1.0);
            l.band = band.clamp(0, 3);
            l.band_amount = band_amount.clamp(0.0, 1.0);
        }
    });
}

/// Describe a preset for the scene seeder; fills `out` with
/// [motion, react, busy, bright, hue, sat]. Returns false when it can't run.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeDescribe(
    mut env: JNIEnv,
    _c: JClass,
    name: JString,
    text: JString,
    out: JFloatArray,
) -> jboolean {
    let name: String = env.get_string(&name).map(|s| s.into()).unwrap_or_default();
    let text: String = match env.get_string(&text) {
        Ok(s) => s.into(),
        Err(_) => return JNI_FALSE,
    };
    let d = std::panic::catch_unwind(|| crate::describe::describe(&name, &text)).ok().flatten();
    match d {
        Some(d) => {
            let _ = env.set_float_array_region(&out, 0, &d.to_array());
            JNI_TRUE
        }
        None => JNI_FALSE,
    }
}

/// Layer mapping (any layer kind, 0 = base): `fx` = render::mapping id, `detail` 1..=6,
/// `sync` = follow the shared tempo clock (synced layers move in lockstep with the beat).
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetLayerFx(_env: JNIEnv, _c: JClass, h: jlong, layer: jint, fx: jint, detail: jint, sync: jboolean) {
    with(h, |s| {
        if let Some(l) = s.layers.get_mut(layer.max(0) as usize) {
            l.fx = fx.clamp(0, crate::render::mapping::MAP_COUNT - 1);
            l.fx_folds = detail.clamp(1, 6);
            l.fx_sync = sync != JNI_FALSE;
        }
    });
}

/// The controls every mapping shares: `speed` scales its clock (1 = normal), `twist` -1..1 swirls
/// it with distance from the centre (0 = none), `depth` 0.5..2 zooms it (1 = normal).
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetLayerKnobs(_env: JNIEnv, _c: JClass, h: jlong, layer: jint, speed: jfloat, twist: jfloat, depth: jfloat) {
    with(h, |s| {
        if let Some(l) = s.layers.get_mut(layer.max(0) as usize) {
            l.fx_speed = speed.clamp(0.0, 4.0);
            l.fx_twist = twist.clamp(-1.0, 1.0);
            l.fx_depth = depth.clamp(0.5, 2.0);
        }
    });
}

/// Song tempo for synced mappings (beats per minute; ignored outside 40..250).
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetTempo(_env: JNIEnv, _c: JClass, h: jlong, bpm: jfloat) {
    with(h, |s| {
        if (40.0..=250.0).contains(&bpm) {
            s.bpm = bpm;
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetOptions(
    _env: JNIEnv,
    _c: JClass,
    h: jlong,
    max_tex: jint,
    fade_secs: jfloat,
    preset_secs: jfloat,
) {
    with(h, |s| {
        s.max_tex = max_tex.clamp(256, 2048);
        s.fade_secs = fade_secs.max(0.0);
        s.preset_secs = preset_secs.max(1.0);
        let tex = s.layer_tex();
        for l in s.layers.iter_mut() {
            l.engine.set_preset_duration(s.preset_secs as f64);
            if let Some(r) = l.renderer.as_mut() {
                r.fade_secs = s.fade_secs;
                r.max_tex = tex;
            }
        }
        s.screen.0 = -s.screen.0.abs();
    });
}

/// Called from GLSurfaceView.Renderer.onSurfaceCreated (GL context current).
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSurfaceCreated(_env: JNIEnv, _c: JClass, h: jlong) -> jboolean {
    init_log();
    let ok = with(h, |s| {
        // objects from a previous context died with it
        for l in s.layers.iter_mut() {
            if let Some(r) = l.renderer.take() {
                std::mem::forget(r);
            }
            if let Some(c) = l.classic.take() {
                std::mem::forget(c);
            }
            if let Some(v) = l.video.take() {
                std::mem::forget(v);
            }
        }
        if let Some(m) = s.mixer.take() {
            std::mem::forget(m);
        }
        let mut ok = true;
        for i in 0..s.layers.len() {
            ok &= ensure_renderer(s, i);
        }
        match unsafe { crate::render::mixer::Mixer::new(make_gl()) } {
            Ok(m) => s.mixer = Some(m),
            Err(e) => log::error!("mixer init failed: {e}"),
        }
        log::info!("renderer ready ({} layer(s))", s.layers.len());
        ok
    })
    .unwrap_or(false);
    if ok {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSurfaceChanged(_env: JNIEnv, _c: JClass, h: jlong, w: jint, hh: jint) {
    with(h, |s| {
        log::info!("resize {w}x{hh}");
        s.screen = (w, hh);
        let tex = s.layer_tex();
        for l in s.layers.iter_mut() {
            if let Some(r) = l.renderer.as_mut() {
                r.max_tex = tex;
                if let Err(e) = r.resize(w, hh) {
                    log::error!("resize failed: {e}");
                }
            }
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeRender(
    _env: JNIEnv,
    _c: JClass,
    h: jlong,
    dt: jfloat,
    pos_us: jlong,
    has_pos: jboolean,
    playing: jboolean,
) {
    with(h, |s| {
        let at = if has_pos != JNI_FALSE { Some(pos_us) } else { None };
        let playing = playing != JNI_FALSE;
        let inst = 1.0 / dt.max(0.001);
        s.fps = s.fps * 0.95 + inst * 0.05;
        // pending resize after a layer-count / quality change
        if s.screen.0 < 0 {
            s.screen.0 = -s.screen.0;
            let (w, hh) = s.screen;
            for l in s.layers.iter_mut() {
                if let Some(r) = l.renderer.as_mut() {
                    let _ = r.resize(w, hh);
                }
            }
        }
        for i in 0..s.layers.len() {
            ensure_renderer(s, i);
        }
        // one audio analysis shared by every layer
        s.master.update(at, playing, s.fps);
        let frame = s.master.frame.clone();
        let n = s.layers.len();
        let (sw, sh) = s.screen;
        s.time += dt;
        // chromatic jitter per channel from the music (bass -> red, mids -> green, treble -> blue)
        let use_chroma = s.chroma > 0.001 && s.mixer.is_some();
        if use_chroma {
            let scale = s.chroma * (sw.abs().max(sh) as f32 / 1000.0).max(1.0);
            // a slight constant split so it is always visible, plus a per-band kick on hits
            let shape = |rel: f32, p: f32, base: f32, k: f32| (base + ((rel - 0.8) / 1.0).clamp(0.0, 1.5).powf(p) * k) * scale;
            let target = [shape(frame.imm_rel[0], 1.5, 1.0, 7.0), shape(frame.imm_rel[1], 1.4, 0.6, 4.0), shape(frame.imm_rel[2], 1.3, 0.8, 6.0)];
            for c in 0..3 {
                let k = if target[c] > s.chroma_amp[c] { 0.55 } else { 0.12 };
                s.chroma_amp[c] += (target[c] - s.chroma_amp[c]) * k;
            }
        }
        // echo trails and reverb smear follow the blend's own effects, easing out when it ends
        let ease = (dt.max(0.0) * 2.5).min(1.0);
        for a in 0..2 {
            let target = if a == 0 { s.blend_fx[0] } else { s.blend_fx[2] };
            s.blend_now[a] += (target - s.blend_now[a]) * ease;
        }
        let mut blend_vis = crate::render::mixer::BlendVis::default();
        if s.mixer.is_some() && (s.blend_now[0] > 0.002 || s.blend_now[1] > 0.002) {
            let period = s.blend_fx[1].clamp(0.06, 1.0);
            s.echo_clock += dt.max(0.0);
            let snap = s.blend_now[0] > 0.002 && s.echo_clock >= period;
            if snap {
                s.echo_clock = if s.echo_clock >= period * 2.0 { 0.0 } else { s.echo_clock - period };
            }
            blend_vis = crate::render::mixer::BlendVis {
                echo: s.blend_now[0],
                snap,
                pulse: (1.0 - s.echo_clock / period).clamp(0.0, 1.0),
                reverb: s.blend_now[1],
            };
        }
        let use_blend_vis = blend_vis.echo > 0.002 || blend_vis.reverb > 0.002;
        let use_mixer = n > 1 || use_chroma || use_blend_vis || s.layers.first().map(|l| l.fx != 0).unwrap_or(false);
        let mut mix: Vec<crate::render::mixer::LayerMix> = Vec::with_capacity(n);
        if s.layers.iter().any(|l| l.kind == 1 || l.fx != 0) {
            s.classic_audio.update(&frame, dt);
        }
        // tempo clock for synced mappings: one unit per two beats (= seconds at 120 BPM)
        s.beat_clock += dt.clamp(0.0, 0.1) * s.bpm / 120.0;
        // beat envelope: jumps on bass hits, decays quickly
        s.beat_env = (s.beat_env * (-dt.clamp(0.0, 0.1) / 0.18).exp()).max(((frame.imm_rel[0] - 1.25) / 0.75).clamp(0.0, 1.0));
        let beats = s.beat_clock * 2.0;
        s.classic_audio.sync[1] = beats.fract();
        s.classic_audio.sync[2] = s.beat_env;
        s.classic_audio.sync[3] = beats.floor() % 1024.0;
        // non-MilkDrop layers render at the shared per-layer resolution
        let side_dims = {
            let k = (s.layer_tex() as f32 / sw.abs().max(sh).max(1) as f32).min(1.0);
            (((sw.abs() as f32) * k).round().max(16.0) as i32, ((sh as f32) * k).round().max(16.0) as i32)
        };
        // a raymarched scene that the GPU cannot keep up with gives up resolution, not frames
        let heavy_on = use_mixer && s.layers.iter().take(n).any(|l| l.kind == 1 && l.vis > 0.004 && crate::render::classic::is_heavy(l.style));
        if heavy_on {
            s.scene_check += 1;
            if s.scene_check >= 45 {
                s.scene_check = 0;
                if s.fps < 42.0 && s.scene_scale > 0.28 {
                    s.scene_scale = (s.scene_scale * (s.fps / 55.0).sqrt().clamp(0.6, 0.9)).max(0.28);
                    log::info!("scene scale -> {:.2} (fps {:.0})", s.scene_scale, s.fps);
                }
            }
        }
        let scene_dims = {
            let q = |v: i32| (((v as f32 * s.scene_scale) / 8.0).round() as i32 * 8).max(16);
            (q(side_dims.0), q(side_dims.1))
        };
        for i in 0..n {
            let target = if use_mixer {
                let (tw, th) = if s.layers[i].kind == 0 {
                    let r = s.layers[i].renderer.as_ref();
                    r.map(|r| (r.tex_w.max(16), r.tex_h.max(16))).unwrap_or((16, 16))
                } else if s.layers[i].kind == 1 && crate::render::classic::is_heavy(s.layers[i].style) {
                    scene_dims
                } else {
                    side_dims
                };
                s.mixer.as_mut().and_then(|m| m.target(i, tw, th).ok())
            } else {
                None
            };
            let l = &mut s.layers[i];
            // entry fade (base layer always fully visible); fully hidden layers cost nothing
            let vt = if i == 0 || l.visible { 1.0 } else { 0.0 };
            l.vis += (vt - l.vis) * (1.0 - (-dt / 0.45).exp());
            if i == 0 {
                l.vis = 1.0;
            }
            if vt == 0.0 && l.vis < 0.004 {
                continue;
            }
            // audio gate: fade the layer with its chosen band
            let rel = match l.band {
                1 => frame.imm_rel[0],
                2 => frame.imm_rel[1],
                3 => frame.imm_rel[2],
                _ => 1.0,
            };
            let g = if l.band == 0 { 1.0 } else { ((rel - 0.7) / 1.3).clamp(0.0, 1.0) };
            let target_gate = 1.0 - l.band_amount + l.band_amount * g;
            // fast attack, slower release so pulses read clearly
            l.gate += (target_gate - l.gate) * if target_gate > l.gate { 0.6 } else { 0.15 };
            let out = target.map(|t| (t.fbo, t.w, t.h));
            if l.kind == 1 {
                let Some(c) = l.classic.as_mut() else { continue };
                c.render(l.style, &s.classic_audio, s.palette, s.time, out, (sw.abs(), sh));
                for x in c.log.drain(..) {
                    log::warn!("{x}");
                }
                mix.push(crate::render::mixer::LayerMix { target: i, blend: l.blend, opacity: l.opacity * l.gate * l.vis, auto_exposure: false, video: false, map: l.fx, detail: l.fx_folds, map_time: l.fx_speed * if l.fx_sync { s.beat_clock } else { s.time * (0.85 + 0.1 * (i % 4) as f32) + i as f32 * 3.7 }, twist: l.fx_twist, depth: l.fx_depth });
                continue;
            }
            if l.kind == 2 {
                let Some(v) = l.video.as_ref() else { continue };
                if !v.has_frame {
                    continue;
                }
                let pulse = ((frame.imm_rel[0] - 0.8) / 1.4).clamp(0.0, 1.0);
                // mappings are applied in the mixer for every layer kind
                v.render(out, (sw.abs(), sh), pulse);
                mix.push(crate::render::mixer::LayerMix { target: i, blend: l.blend, opacity: l.opacity * l.gate * l.vis, auto_exposure: true, video: true, map: l.fx, detail: l.fx_folds, map_time: l.fx_speed * if l.fx_sync { s.beat_clock } else { s.time * (0.85 + 0.1 * (i % 4) as f32) + i as f32 * 3.7 }, twist: l.fx_twist, depth: l.fx_depth });
                continue;
            }
            let Some(r) = l.renderer.as_mut() else { continue };
            let (tw, th) = (r.tex_w.max(16) as usize, r.tex_h.max(16) as usize);
            l.engine.step_with(dt as f64, at, playing, tw, th, Some(&frame));
            if l.engine.current.is_none() {
                continue;
            }
            r.output = target.map(|t| (t.fbo, t.w, t.h));
            r.render(&mut l.engine);
            mix.push(crate::render::mixer::LayerMix { target: i, blend: l.blend, opacity: l.opacity * l.gate * l.vis, auto_exposure: true, video: false, map: l.fx, detail: l.fx_folds, map_time: l.fx_speed * if l.fx_sync { s.beat_clock } else { s.time * (0.85 + 0.1 * (i % 4) as f32) + i as f32 * 3.7 }, twist: l.fx_twist, depth: l.fx_depth });
            if !r.log.is_empty() {
                let lines: Vec<String> = r.log.drain(..).collect();
                for x in lines {
                    log::warn!("{x}");
                    s.log.push(x);
                }
            }
        }
        if use_mixer {
            let chroma = if use_chroma { Some([s.chroma_amp[0], s.chroma_amp[1], s.chroma_amp[2], s.time]) } else { None };
            // sensor events arrive at their own rate: ease towards them so the picture glides
            let k = (dt.max(0.0) * 14.0).min(1.0);
            for a in 0..2 {
                s.parallax_now[a] += (s.parallax[a] - s.parallax_now[a]) * k;
            }
            if let Some(m) = s.mixer.as_mut() {
                m.parallax = [s.parallax_now[0], s.parallax_now[1], s.parallax[2]];
                m.blend_vis = blend_vis;
                let lv = s.classic_audio.lvl;
                let audio = crate::render::mixer::MapAudio { bands: [lv[0], lv[1], lv[2]], beat: s.beat_env };
                m.draw(&mix, sw.abs(), sh, chroma, audio);
                if let Some(e) = m.last_error.take() {
                    log::warn!("{e}");
                }
            }
        }
        // diagnostics every ~10s
        if s.layers[0].engine.frame % 600 == 0 {
            let (written, head, sr, _) = audio::ring().lock().map(|r| r.stats()).unwrap_or((0, 0, 0, false));
            log::info!(
                "diag layers={} fps={:.0} playing={} behind_ms={} written={} sr={} rel=[{:.2},{:.2},{:.2}]",
                n,
                s.fps,
                playing,
                at.map(|t| (head - t) / 1000).unwrap_or(-1),
                written,
                sr,
                frame.imm_rel[0],
                frame.imm_rel[1],
                frame.imm_rel[2]
            );
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetAlbumArt(
    mut env: JNIEnv,
    _c: JClass,
    h: jlong,
    buf: JByteBuffer,
    w: jint,
    hh: jint,
) {
    let Some(bytes) = (unsafe { direct(&mut env, &buf, 0, w * hh * 4) }) else { return };
    let data = bytes.to_vec();
    with(h, |s| {
        s.pending_art = Some((data.clone(), w, hh));
        for l in s.layers.iter_mut() {
            if let Some(r) = l.renderer.as_mut() {
                r.set_album_art(data.clone(), w, hh);
            }
        }
    });
}

/// Returns and clears accumulated log lines (shader fallbacks etc.).
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeDrainLog(mut env: JNIEnv, _c: JClass, h: jlong) -> jstring {
    let s = with(h, |s| s.log.drain(..).collect::<Vec<_>>().join("\n")).unwrap_or_default();
    jstr(&mut env, &s)
}

/// [bass, mid, treb, bass_att, mid_att, treb_att, fps, layers]
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeStats(env: JNIEnv, _c: JClass, h: jlong, out: JFloatArray) {
    if let Some(v) = with(h, |s| {
        let a = &s.master.frame;
        [a.imm_rel[0], a.imm_rel[1], a.imm_rel[2], a.avg_rel[0], a.avg_rel[1], a.avg_rel[2], s.fps, s.layers.len() as f32]
    }) {
        let n = env.get_array_length(&out).unwrap_or(0).max(0) as usize;
        let _ = env.set_float_array_region(&out, 0, &v[..n.min(v.len())]);
    }
}

// ------------------------------------------------------------------ song analysis

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeAnalysisEnable(_env: JNIEnv, _c: JClass, on: jboolean) {
    let mut a = analysis().lock().unwrap_or_else(|e| e.into_inner());
    a.enabled = on != JNI_FALSE;
}

/// New song (fresh=true) or seek (fresh=false): `offset_us` = sink time at song position 0.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeAnalysisBegin(
    _env: JNIEnv,
    _c: JClass,
    offset_us: jlong,
    fresh: jboolean,
) {
    let mut a = analysis().lock().unwrap_or_else(|e| e.into_inner());
    a.pending_offset = Some((offset_us, fresh != JNI_FALSE));
}

/// Drains live events into `out` as [kind, t, a, b] quads (kind 1=beat(a=bar pos), 2=phrase, 3=change(a=strength,b=energy up)).
/// Returns the number of events written.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeAnalysisEvents(env: JNIEnv, _c: JClass, out: JFloatArray) -> jint {
    let cap = env.get_array_length(&out).unwrap_or(0).max(0) as usize / 4;
    let mut v: Vec<f32> = Vec::new();
    {
        let mut a = analysis().lock().unwrap_or_else(|e| e.into_inner());
        if let Some(an) = a.an.as_mut() {
            let n = an.events.len().min(cap);
            for e in an.events.drain(..n) {
                match e {
                    LiveEvent::Beat { t, bar_pos } => v.extend_from_slice(&[1.0, t, bar_pos as f32, 0.0]),
                    LiveEvent::Phrase { t } => v.extend_from_slice(&[2.0, t, 0.0, 0.0]),
                    LiveEvent::Change { t, strength, energy_up } => v.extend_from_slice(&[3.0, t, strength, energy_up as i32 as f32]),
                }
            }
        }
    }
    let _ = env.set_float_array_region(&out, 0, &v);
    (v.len() / 4) as jint
}

#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeAnalysisCoverage(_env: JNIEnv, _c: JClass, duration_s: jfloat) -> jfloat {
    let a = analysis().lock().unwrap_or_else(|e| e.into_inner());
    a.an.as_ref().map(|x| x.coverage(duration_s)).unwrap_or(0.0)
}

/// Run the offline pass over everything heard so far; returns the song map JSON.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeAnalysisFinish(mut env: JNIEnv, _c: JClass) -> jstring {
    let json = {
        let a = analysis().lock().unwrap_or_else(|e| e.into_inner());
        a.an.as_ref().map(|x| catch_unwind(AssertUnwindSafe(|| x.finish().to_json())).unwrap_or_default()).unwrap_or_default()
    };
    jstr(&mut env, &json)
}

// ------------------------------------------------------------------ offline song analysis
//
// Whole-file analysis for songs that have not been played yet (Auto DJ). The
// caller decodes the file and pushes PCM; nothing here touches the live tap.

struct Offline {
    an: SongAnalyzer,
    mono: Vec<f32>,
    pushed: u64,
}

/// Start analysing one song. Returns a handle for [nativeOfflinePush] / [nativeOfflineFinish].
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeOfflineBegin(_env: JNIEnv, _c: JClass, sample_rate: jint) -> jlong {
    let sr = (sample_rate.max(8000)) as u32;
    let mut an = SongAnalyzer::new(sr);
    an.begin(0);
    Box::into_raw(Box::new(Offline { an, mono: Vec::new(), pushed: 0 })) as jlong
}

/// Push `frames` frames of interleaved 16-bit PCM (`channels` per frame) from a direct buffer.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeOfflinePush(
    mut env: JNIEnv,
    _c: JClass,
    h: jlong,
    buf: JByteBuffer,
    offset: jint,
    len: jint,
    channels: jint,
) {
    if h == 0 || channels <= 0 {
        return;
    }
    let Some(bytes) = (unsafe { direct(&mut env, &buf, offset, len) }) else { return };
    // SAFETY: the handle came from nativeOfflineBegin and is used by one thread at a time.
    let o = unsafe { &mut *(h as *mut Offline) };
    let ch = channels as usize;
    let frames = bytes.len() / (2 * ch);
    let _ = catch_unwind(AssertUnwindSafe(|| {
        o.mono.clear();
        o.mono.extend((0..frames).map(|f| {
            let mut s = 0.0;
            for c in 0..ch.min(2) {
                let i = (f * ch + c) * 2;
                s += i16::from_le_bytes([bytes[i], bytes[i + 1]]) as f32 / 32768.0;
            }
            s / ch.min(2) as f32
        }));
        let pts = (o.pushed as i128 * 1_000_000 / o.an.sample_rate as i128) as i64;
        let mono = std::mem::take(&mut o.mono);
        o.an.push(&mono, pts);
        o.an.events.clear();
        o.mono = mono;
        o.pushed += frames as u64;
    }));
}

/// Finish (or abandon, with `analyse` false) an offline analysis and free it. Returns the song map JSON.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeOfflineFinish(mut env: JNIEnv, _c: JClass, h: jlong, analyse: jboolean) -> jstring {
    if h == 0 {
        return jstr(&mut env, "");
    }
    // SAFETY: the handle came from nativeOfflineBegin and is not used again after this call.
    let o = unsafe { Box::from_raw(h as *mut Offline) };
    let json = if analyse != JNI_FALSE { catch_unwind(AssertUnwindSafe(|| o.an.finish().to_json())).unwrap_or_default() } else { String::new() };
    jstr(&mut env, &json)
}

/// Show / hide a layer (fades over ~0.5s; hidden layers are not rendered).
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetLayerVisible(_env: JNIEnv, _c: JClass, h: jlong, layer: jint, visible: jboolean) {
    with(h, |s| {
        if let Some(l) = s.layers.get_mut(layer.max(0) as usize) {
            l.visible = visible != JNI_FALSE;
        }
    });
}

/// Chromatic aberration over the visualizer: intensity 0 = off.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetChromatic(_env: JNIEnv, _c: JClass, h: jlong, intensity: jfloat) {
    with(h, |s| s.chroma = intensity.clamp(0.0, 2.0));
}

/// Effects the current blend is played through: `echo` and `reverb` 0..1, `echo_ms` between repeats.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetBlendFx(_env: JNIEnv, _c: JClass, h: jlong, echo: jfloat, echo_ms: jfloat, reverb: jfloat) {
    with(h, |s| s.blend_fx = [echo.clamp(0.0, 1.0), (echo_ms / 1000.0).clamp(0.06, 1.0), reverb.clamp(0.0, 1.0)]);
}

/// Motion parallax: tilt `x`, `y` in -1..1 along the screen axes; `strength` 0 = off.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetParallax(_env: JNIEnv, _c: JClass, h: jlong, x: jfloat, y: jfloat, strength: jfloat) {
    with(h, |s| s.parallax = [x.clamp(-1.0, 1.0), y.clamp(-1.0, 1.0), strength.clamp(0.0, 2.0)]);
}

/// Layer kind: 0 MilkDrop preset, 1 classic style (`style` index), 2 video.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetLayerKind(_env: JNIEnv, _c: JClass, h: jlong, layer: jint, kind: jint, style: jint) {
    with(h, |s| {
        if let Some(l) = s.layers.get_mut(layer.max(0) as usize) {
            l.kind = kind.clamp(0, 2);
            l.style = style.clamp(0, crate::render::classic::STYLE_COUNT - 1);
        }
    });
}

/// Theme colours for classic styles (0..1 RGB).
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeSetPalette(
    _env: JNIEnv,
    _c: JClass,
    h: jlong,
    r1: jfloat,
    g1: jfloat,
    b1: jfloat,
    r2: jfloat,
    g2: jfloat,
    b2: jfloat,
) {
    with(h, |s| s.palette = [[r1, g1, b1], [r2, g2, b2]]);
}

/// Flow mode: load a preset composed of motion / waves / colours from three presets.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeLoadFlowLayer(
    mut env: JNIEnv,
    _c: JClass,
    h: jlong,
    layer: jint,
    motion: JString,
    waves: JString,
    colors: JString,
) -> jstring {
    let mut get = |j: &JString| -> String { env.get_string(j).map(|s| s.into()).unwrap_or_default() };
    let (m, w, c) = (get(&motion), get(&waves), get(&colors));
    let msg = with(h, |s| {
        let i = layer.max(0) as usize;
        if i >= s.layers.len() {
            return "no such layer".to_string();
        }
        let p = crate::preset::compose(&preset::parse("motion", &m), &preset::parse("waves", &w), &preset::parse("colors", &c));
        s.layers[i].kind = 0;
        let secs = s.preset_secs as f64;
        let l = &mut s.layers[i];
        l.engine.set_preset_duration(secs);
        l.engine.load(p).join("\n")
    })
    .unwrap_or_default();
    jstr(&mut env, &msg)
}

/// Video layer: create (GL thread) the external texture Android decodes into; returns its GL id.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeVideoTexture(_env: JNIEnv, _c: JClass, h: jlong, layer: jint) -> jint {
    with(h, |s| {
        let Some(l) = s.layers.get_mut(layer.max(0) as usize) else { return 0 };
        l.kind = 2;
        if l.video.is_none() {
            match unsafe { crate::render::video::VideoGpu::new(make_gl()) } {
                Ok(v) => l.video = Some(v),
                Err(e) => {
                    log::error!("video layer init failed: {e}");
                    return 0;
                }
            }
        }
        l.video.as_ref().map(|v| v.tex_id() as jint).unwrap_or(0)
    })
    .unwrap_or(0)
}

/// Video layer: a new frame was latched (SurfaceTexture.updateTexImage); pass its transform + size.
#[no_mangle]
pub extern "system" fn Java_chromahub_rhythm_app_visualizer_NativeVisualizer_nativeVideoFrame(
    env: JNIEnv,
    _c: JClass,
    h: jlong,
    layer: jint,
    matrix: JFloatArray,
    w: jint,
    hh: jint,
) {
    let mut m = [0f32; 16];
    if env.get_float_array_region(&matrix, 0, &mut m).is_err() {
        return;
    }
    with(h, |s| {
        if let Some(v) = s.layers.get_mut(layer.max(0) as usize).and_then(|l| l.video.as_mut()) {
            v.matrix = m;
            v.size = (w.max(1), hh.max(1));
            v.has_frame = true;
        }
    });
}
