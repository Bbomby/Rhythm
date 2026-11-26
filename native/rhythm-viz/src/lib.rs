//! rhythm-viz: a compact MilkDrop-compatible visualizer engine for Rhythm.
//!
//! * `audio`  – timestamped PCM ring fed by the player, MilkDrop + UI analysis
//! * `eel`    – NS-EEL2 expression compiler/evaluator (preset equations)
//! * `preset` – `.milk` parser
//! * `hlsl`   – MilkDrop 2 HLSL shader -> GLSL ES 3.00 translator
//! * `engine` – per-frame preset evaluation producing draw data
//! * `render` – OpenGL ES 3 renderer (feedback textures, blur, composite)
//! * `jni`    – Android bindings (`chromahub.rhythm.app.visualizer.NativeVisualizer`)
// MilkDrop's own code uses truncated constants (6.28, 1.618...); keeping them reproduces its
// output exactly, so the "use the exact constant" lint is intentionally off.
#![allow(clippy::approx_constant)]

pub mod analysis;
pub mod audio;
pub mod describe;
pub mod eel;
pub mod engine;
pub mod hlsl;
mod hlsl2;
pub mod preset;
pub mod render;

#[cfg(target_os = "android")]
mod jni_api;
