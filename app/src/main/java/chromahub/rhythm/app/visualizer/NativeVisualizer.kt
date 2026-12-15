/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.util.Log
import java.nio.ByteBuffer

/**
 * JNI bridge to the Rust `rhythm-viz` engine (native/rhythm-viz).
 *
 * Audio methods are global (one process-wide PCM ring). Engine methods take a
 * handle from [nativeCreate]; render-related ones must be called on the GL thread.
 */
object NativeVisualizer {
    private const val TAG = "NativeVisualizer"

    /** PCM encodings understood by [nativePushPcm]. */
    const val ENC_S16 = 0
    const val ENC_F32 = 1
    const val ENC_S24 = 2
    const val ENC_S32 = 3

    /** Number of floats written by [nativeUiBands]: 32 bands + level, bass, mid, treble, beat. */
    const val UI_BAND_COUNT = 32
    const val UI_ARRAY_SIZE = UI_BAND_COUNT + 5
    const val IDX_LEVEL = UI_BAND_COUNT
    const val IDX_BASS = UI_BAND_COUNT + 1
    const val IDX_MID = UI_BAND_COUNT + 2
    const val IDX_TREBLE = UI_BAND_COUNT + 3
    const val IDX_BEAT = UI_BAND_COUNT + 4

    val isAvailable: Boolean = try {
        System.loadLibrary("rhythm_viz")
        true
    } catch (t: Throwable) {
        Log.w(TAG, "rhythm_viz native library unavailable: ${t.message}")
        false
    }

    @JvmStatic external fun nativePushPcm(
        buf: ByteBuffer, offset: Int, len: Int, encoding: Int, channels: Int, sampleRate: Int, ptsUs: Long
    )

    @JvmStatic external fun nativeClearAudio()

    @JvmStatic external fun nativeUiBands(out: FloatArray, posUs: Long, hasPos: Boolean, playing: Boolean, dt: Float)

    @JvmStatic external fun nativeCreate(meshW: Int, meshH: Int, maxTex: Int): Long

    @JvmStatic external fun nativeDestroy(handle: Long)

    /** Returns compile warnings (empty string when the preset compiled cleanly). */
    @JvmStatic external fun nativeLoadPreset(handle: Long, name: String, text: String): String

    /** Load into a specific layer (0 = base). */
    @JvmStatic external fun nativeLoadPresetLayer(handle: Long, layer: Int, name: String, text: String): String

    /** 1..12 layers; extra layers are mixed over the base. */
    @JvmStatic external fun nativeSetLayerCount(handle: Long, count: Int)

    /** blend: 0 normal, 1 add, 2 screen, 3 multiply, 4 lighten, 5 darken; band: 0 always, 1 bass, 2 mids, 3 treble. */
    @JvmStatic external fun nativeSetLayerParams(handle: Long, layer: Int, blend: Int, opacity: Float, band: Int, bandAmount: Float)

    /** Describe a preset for the scene seeder: out = [motion, react, busy, bright, hue, sat]. */
    @JvmStatic external fun nativeDescribe(name: String, text: String, out: FloatArray): Boolean

    /** Video layer mapping: fx 0 = none, 1 = fractal mirror (KIFS) with 1..6 folds. */
    /** The controls every mapping shares: clock rate (1 = normal), twist -1..1, depth 0.5..2. */
    @JvmStatic external fun nativeSetLayerKnobs(handle: Long, layer: Int, speed: Float, twist: Float, depth: Float)

    @JvmStatic external fun nativeSetLayerFx(handle: Long, layer: Int, fx: Int, detail: Int, sync: Boolean)

    /** Song tempo for tempo-synced mappings. */
    @JvmStatic external fun nativeSetTempo(handle: Long, bpm: Float)

    /** Show/hide a layer with a short fade (hidden layers are not rendered). */
    @JvmStatic external fun nativeSetLayerVisible(handle: Long, layer: Int, visible: Boolean)

    /** Chromatic aberration over the visualizer (per-band jitter, no glitch); 0 = off. */
    @JvmStatic external fun nativeSetChromatic(handle: Long, intensity: Float)

    /** Effects the current blend is played through: echo and reverb 0..1, echoMs between repeats. */
    @JvmStatic external fun nativeSetBlendFx(handle: Long, echo: Float, echoMs: Float, reverb: Float)

    /** Motion parallax: tilt x, y in -1..1 along the screen axes; strength 0 = off. */
    @JvmStatic external fun nativeSetParallax(handle: Long, x: Float, y: Float, strength: Float)

    /** kind: 0 MilkDrop preset, 1 classic style, 2 video. */
    @JvmStatic external fun nativeSetLayerKind(handle: Long, layer: Int, kind: Int, style: Int)

    @JvmStatic external fun nativeSetPalette(handle: Long, r1: Float, g1: Float, b1: Float, r2: Float, g2: Float, b2: Float)

    /** Flow mode: motion from one preset, waves from another, colours from a third. */
    @JvmStatic external fun nativeLoadFlowLayer(handle: Long, layer: Int, motion: String, waves: String, colors: String): String

    /** GL thread: create the OES texture a video layer decodes into; returns the GL texture id (0 on failure). */
    @JvmStatic external fun nativeVideoTexture(handle: Long, layer: Int): Int

    /** GL thread: latest frame latched for a video layer. */
    @JvmStatic external fun nativeVideoFrame(handle: Long, layer: Int, matrix: FloatArray, width: Int, height: Int)

    @JvmStatic external fun nativeSetOptions(handle: Long, maxTex: Int, fadeSecs: Float, presetSecs: Float)

    @JvmStatic external fun nativeSurfaceCreated(handle: Long): Boolean

    @JvmStatic external fun nativeSurfaceChanged(handle: Long, width: Int, height: Int)

    @JvmStatic external fun nativeRender(handle: Long, dt: Float, posUs: Long, hasPos: Boolean, playing: Boolean)

    @JvmStatic external fun nativeSetAlbumArt(handle: Long, rgba: ByteBuffer, width: Int, height: Int)

    @JvmStatic external fun nativeDrainLog(handle: Long): String

    // ---- song structure analysis (phrase timing)
    @JvmStatic external fun nativeAnalysisEnable(on: Boolean)

    /** fresh=true: new song; false: seek. offsetUs = sink clock time at song position 0. */
    @JvmStatic external fun nativeAnalysisBegin(offsetUs: Long, fresh: Boolean)

    /** Drains [kind, t, a, b] quads: 1=beat(a=bar position), 2=phrase, 3=change(a=strength, b=1 if energy rose). */
    @JvmStatic external fun nativeAnalysisEvents(out: FloatArray): Int

    @JvmStatic external fun nativeAnalysisCoverage(durationS: Float): Float

    /** Offline pass over everything heard so far -> song map JSON. */
    @JvmStatic external fun nativeAnalysisFinish(): String

    // ---- offline song analysis (whole file, independent of playback)
    /** Starts analysing one song; returns a handle that must be passed to [nativeOfflineFinish]. */
    @JvmStatic external fun nativeOfflineBegin(sampleRate: Int): Long

    /** Pushes interleaved 16-bit little-endian PCM from a direct buffer. */
    @JvmStatic external fun nativeOfflinePush(handle: Long, pcm: ByteBuffer, offset: Int, length: Int, channels: Int)

    /** Frees the handle; with analyse=true returns the song map JSON (same format as [nativeAnalysisFinish]). */
    @JvmStatic external fun nativeOfflineFinish(handle: Long, analyse: Boolean): String

    /** [bass, mid, treb, bass_att, mid_att, treb_att, fps, layers]. */
    @JvmStatic external fun nativeStats(handle: Long, out: FloatArray)
}
