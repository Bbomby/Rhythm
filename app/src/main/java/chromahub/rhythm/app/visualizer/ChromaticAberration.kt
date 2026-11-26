/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.pow

/**
 * AGSL post-process applied to a whole UI subtree (album art, timeline, buttons, text).
 * Each colour channel is displaced by a different part of the spectrum:
 *   red   -> outward, by bass / kick energy
 *   blue  -> inward,  by treble / hi-hat energy
 *   green -> sideways (perpendicular), by mid energy
 * so the split visibly "plays" the frequency content (no glitch / slice effects).
 */
private const val CHROMATIC_AGSL = """
uniform shader content;
uniform float2 size;
uniform float3 amp;     // pixel displacement for r, g, b
uniform float time;

half4 main(float2 p) {
    float2 c = size * 0.5;
    float2 d = (p - c) / max(size.x, size.y);
    float2 dir = normalize(d + float2(0.0001, 0.0));
    float2 perp = float2(-dir.y, dir.x);
    float2 sway = float2(cos(time * 1.7), sin(time * 1.3)) * 0.35;
    float edge = 0.4 + length(d) * 1.6;
    float2 q = p;
    half4 r = content.eval(q + (dir * edge + sway) * amp.x);
    half4 g = content.eval(q + perp * edge * amp.y);
    half4 b = content.eval(q - (dir * edge - sway) * amp.z);
    return half4(r.r, g.g, b.b, max(g.a, max(r.a, b.a)));
}
"""

/**
 * Audio-reactive chromatic aberration driven per frequency band. No-op below Android 13
 * (RuntimeShader is API 33+) and while the music is quiet/paused, so it costs nothing idle.
 * [intensity] scales the maximum split (1.0 = up to ~16dp on a heavy kick).
 */
@Composable
fun Modifier.audioChromaticAberration(
    bands: AudioBands,
    intensity: Float,
    enabled: Boolean,
): Modifier {
    if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return this
    return chromaticImpl(bands, intensity)
}

/** Average of bands [from, to) — the 32 UI bands are log-spaced from ~20Hz to ~11kHz. */
private fun AudioBands.range(from: Int, to: Int): Float {
    var s = 0f
    for (i in from until to) s += band(i)
    return s / (to - from)
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun Modifier.chromaticImpl(bands: AudioBands, intensity: Float): Modifier {
    val shader = remember { RuntimeShader(CHROMATIC_AGSL) }
    val density = LocalDensity.current.density
    return this.graphicsLayer {
        val frameNs = bands.frame // subscribe to per-frame updates (draw phase only)
        // sub-bass + kick, mids (voice/synths), presence + air
        val low = bands.range(0, 7)
        val mid = bands.range(10, 20)
        val high = bands.range(22, 32)
        val beat = bands.beat
        val k = intensity * density
        // powers > 1 keep quiet passages calm and let peaks punch
        val ampR = (low.pow(1.6f) * 9f + beat * 7f) * k
        val ampG = (mid.pow(1.4f) * 4f) * k
        val ampB = (high.pow(1.3f) * 8f + beat * 3f) * k
        if (ampR + ampG + ampB < 0.5f) {
            renderEffect = null
            return@graphicsLayer
        }
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("amp", ampR, ampG, ampB)
        shader.setFloatUniform("time", ((frameNs / 1_000_000L) % 1_000_000L) / 1000f)
        renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
    }
}
