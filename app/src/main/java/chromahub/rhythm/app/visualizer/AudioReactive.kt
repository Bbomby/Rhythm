/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Live, smoothed audio analysis for UI effects. Values update every frame; read
 * them inside draw / graphicsLayer lambdas (after reading [frame]) so only the
 * draw phase is invalidated, never recomposition.
 */
@Stable
class AudioBands {
    internal val data = FloatArray(NativeVisualizer.UI_ARRAY_SIZE)
    internal val frameState = mutableLongStateOf(0L)

    /** Read this first inside a draw lambda to subscribe to updates. */
    val frame: Long get() = frameState.longValue

    fun band(i: Int): Float = data[i.coerceIn(0, NativeVisualizer.UI_BAND_COUNT - 1)]
    val level: Float get() = data[NativeVisualizer.IDX_LEVEL]
    val bass: Float get() = data[NativeVisualizer.IDX_BASS]
    val mid: Float get() = data[NativeVisualizer.IDX_MID]
    val treble: Float get() = data[NativeVisualizer.IDX_TREBLE]
    val beat: Float get() = data[NativeVisualizer.IDX_BEAT]

    internal fun decay(k: Float) {
        for (i in data.indices) data[i] *= k
    }
}

/**
 * Starts the audio tap while [enabled] and keeps [AudioBands] updated at display rate.
 * When paused, values ease to zero so effects settle instead of freezing.
 */
@Composable
fun rememberAudioBands(enabled: Boolean, isPlaying: Boolean): AudioBands {
    val bands = remember { AudioBands() }
    val active = enabled && NativeVisualizer.isAvailable
    DisposableEffect(active) {
        if (active) VisualizerAudioTap.acquire()
        onDispose { if (active) VisualizerAudioTap.release() }
    }
    LaunchedEffect(active, isPlaying) {
        if (!active) {
            bands.decay(0f)
            bands.frameState.longValue++
            return@LaunchedEffect
        }
        var last = 0L
        var idleFrames = 0
        while (isActive) {
            val now = withFrameNanos { it }
            val dt = if (last == 0L) 1f / 60f else ((now - last) / 1e9f).coerceIn(0.001f, 0.1f)
            last = now
            if (isPlaying) {
                UiBandsCache.fill(now, dt, bands.data)
                bands.frameState.longValue = now
            } else {
                // let effects settle, then stop invalidating
                bands.decay(0.85f)
                bands.frameState.longValue = now
                if (++idleFrames > 60) break
            }
        }
    }
    return bands
}

/**
 * One native analysis per display frame, shared by every effect on screen
 * (artwork aura, pulse, chromatic aberration...), so their smoothing stays consistent.
 */
internal object UiBandsCache {
    private var lastNs = -1L
    private val data = FloatArray(NativeVisualizer.UI_ARRAY_SIZE)

    @Synchronized
    fun fill(frameNs: Long, dt: Float, out: FloatArray) {
        if (frameNs != lastNs) {
            val pos = VisualizerAudioTap.positionUs()
            NativeVisualizer.nativeUiBands(data, pos ?: 0L, pos != null, true, dt)
            lastNs = frameNs
        }
        data.copyInto(out)
    }
}

/** Scale the content with bass/beat. Apply before the content's own graphicsLayer. */
fun Modifier.audioPulse(bands: AudioBands, intensity: Float, enabled: Boolean = true): Modifier =
    if (!enabled) this else this.graphicsLayer {
        @Suppress("UNUSED_VARIABLE") val f = bands.frame
        val s = 1f + (bands.bass * 0.045f + bands.beat * 0.05f) * intensity
        scaleX = s
        scaleY = s
    }

/**
 * Radial spectrum "aura" + beat glow drawn behind the album art. The canvas is
 * the artwork's size; bars extend outside its bounds (canvas is not clipped).
 */
@Composable
fun AudioAura(bands: AudioBands, color: Color, intensity: Float, modifier: Modifier = Modifier, glowColor: Color = color) {
    Canvas(modifier) {
        @Suppress("UNUSED_VARIABLE") val f = bands.frame
        val r = min(size.width, size.height) / 2f
        val c = Offset(size.width / 2f, size.height / 2f)
        val lvl = bands.level
        // soft glow that breathes with bass and flashes on beats
        val glow = ((bands.bass * 0.55f + bands.beat * 0.6f) * intensity).coerceIn(0f, 1f)
        if (glow > 0.01f) {
            drawCircle(
                brush = Brush.radialGradient(
                    0f to glowColor.copy(alpha = 0.55f * glow),
                    0.7f to glowColor.copy(alpha = 0.22f * glow),
                    1f to Color.Transparent,
                    center = c,
                    radius = r * (1.25f + 0.25f * glow)
                ),
                radius = r * (1.25f + 0.25f * glow),
                center = c
            )
        }
        if (lvl < 0.002f && glow < 0.01f) return@Canvas
        // 64 bars: the 32 bands mirrored left/right, low frequencies at the bottom
        val n = NativeVisualizer.UI_BAND_COUNT * 2
        val inner = r * 1.02f
        val maxLen = r * 0.30f * (0.4f + 0.6f * intensity)
        val stroke = (2f * PI.toFloat() * inner / n) * 0.45f
        for (i in 0 until n) {
            val bi = if (i < n / 2) i else n - 1 - i
            val v = bands.band(bi)
            if (v < 0.02f) continue
            val a = (PI / 2 + 2 * PI * i / n).toFloat()
            val dx = cos(a)
            val dy = sin(a)
            val len = maxLen * v
            drawLine(
                color = color.copy(alpha = (0.35f + 0.65f * v).coerceAtMost(1f)),
                start = Offset(c.x + dx * inner, c.y + dy * inner),
                end = Offset(c.x + dx * (inner + len), c.y + dy * (inner + len)),
                strokeWidth = stroke,
                cap = StrokeCap.Round
            )
        }
    }
}

/** Convenience: reads the user's reactive-artwork preferences. */
@Composable
fun rememberReactiveArtworkPrefs(): Triple<Boolean, VisualizerSettings.ArtworkStyle, Float> {
    val s = VisualizerSettings.get(LocalContext.current)
    val enabled by s.reactiveArtwork.collectAsState()
    val style by s.artworkStyle.collectAsState()
    val intensity by s.intensity.collectAsState()
    val st = runCatching { VisualizerSettings.ArtworkStyle.valueOf(style) }.getOrDefault(VisualizerSettings.ArtworkStyle.BOTH)
    return Triple(enabled && NativeVisualizer.isAvailable, st, intensity)
}
