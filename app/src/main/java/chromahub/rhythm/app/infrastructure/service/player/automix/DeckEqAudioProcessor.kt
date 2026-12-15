/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player.automix

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import chromahub.rhythm.app.infrastructure.audio.RhythmAudioProcessor
import chromahub.rhythm.app.infrastructure.audio.dsp.ParameterGlide
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Per-deck swept 2nd-order Butterworth DJ EQ stage used during AutoMix overlaps to cleanly hand
 * off sub-bass energy between outgoing and incoming tracks without muddiness or clipping.
 *
 * When inactive (no cut scheduled), returns instantaneously in `isBypassed() == true` for zero-copy
 * bit-exact passthrough. Runs natively on Double/Float/24-bit/32-bit/16-bit PCM via [RhythmAudioProcessor].
 */
@OptIn(UnstableApi::class)
class DeckEqAudioProcessor : RhythmAudioProcessor() {

    private val bassLevelGlide = ParameterGlide(1.0, glideSeconds = 0.025)
    private val z1 = DoubleArray(8)
    private val z2 = DoubleArray(8)

    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var tunedCutoffHz = -1.0

    // second stage: a low-pass that takes the top end off a deck while the other one carries it
    private val topLevelGlide = ParameterGlide(1.0, glideSeconds = 0.35)
    private val y1 = DoubleArray(8)
    private val y2 = DoubleArray(8)
    private var c0 = 1.0
    private var c1 = 0.0
    private var c2 = 0.0
    private var d1 = 0.0
    private var d2 = 0.0
    private var tunedTopHz = -1.0

    /** Echo and reverb this deck can be played out through during a blend. */
    val fx = DeckFx()

    /** Three-band isolator for blends that hand lows, mids and highs over one at a time. */
    val iso = DeckIsolator()

    @Volatile
    private var topCut: Boolean = false

    @Volatile
    private var activeCut: Boolean = false

    @Volatile
    private var targetOpenLevel: Double = 1.0 // 1.0 = 10 Hz open, 0.0 = 160 Hz bass cut

    /** Smoothly sweeps bass cutoff up to 160 Hz (cutting kick/sub-bass on outgoing or incoming deck). */
    fun setBassCut(cut: Boolean) {
        activeCut = cut
        targetOpenLevel = if (cut) 0.0 else 1.0
        bassLevelGlide.setTarget(targetOpenLevel)
    }

    /** Smoothly sweeps a low-pass down to [TOP_CUT_HZ], leaving the deck's bass and mids. */
    fun setTopCut(cut: Boolean) {
        topCut = cut
        topLevelGlide.setTarget(if (cut) 0.0 else 1.0)
    }

    /** Immediately clears any cut cleanly (called after player settles idle post-crossfade). */
    fun resetCutImmediately() {
        activeCut = false
        targetOpenLevel = 1.0
        bassLevelGlide.snapTo(1.0)
        topCut = false
        topOpen = true
        topLevelGlide.snapTo(1.0)
        z1.fill(0.0)
        z2.fill(0.0)
        y1.fill(0.0)
        y2.fill(0.0)
        fx.reset()
        iso.reset()
    }

    /** False from the moment a top cut is asked for until its release sweep has fully opened again. */
    @Volatile
    private var topOpen: Boolean = true

    override fun isEnabled(): Boolean = activeCut || targetOpenLevel < 0.999 || topCut || !topOpen || fx.active || iso.active

    override fun isBypassed(): Boolean = !isEnabled()

    override fun configure(inputAudioFormat: androidx.media3.common.audio.AudioProcessor.AudioFormat): androidx.media3.common.audio.AudioProcessor.AudioFormat {
        val out = super.configure(inputAudioFormat)
        bassLevelGlide.setSampleRate(out.sampleRate)
        topLevelGlide.setSampleRate(out.sampleRate)
        fx.configure(out.sampleRate)
        iso.configure(out.sampleRate)
        return out
    }

    override fun flush() {
        super.flush()
        z1.fill(0.0)
        z2.fill(0.0)
        bassLevelGlide.setSampleRate(sampleRate)
    }

    override fun processDoubleSamples(samples: DoubleArray, sampleCount: Int) {
        if (!isEnabled()) return
        val fs = sampleRate.coerceAtLeast(8_000)
        val chCount = channelCount.coerceIn(1, 8)
        var idx = 0
        var frameIdx = 0

        while (idx + chCount <= sampleCount) {
            val openLevel = bassLevelGlide.next().coerceIn(0.0, 1.0)
            if (frameIdx % 32 == 0) {
                val cutoffHz = 10.0 * (160.0 / 10.0).pow(1.0 - openLevel)
                tuneHighPass(fs, cutoffHz)
            }
            val top = topLevelGlide.next().coerceIn(0.0, 1.0)
            val useTop = topCut || top < 0.999
            topOpen = !useTop
            if (useTop && frameIdx % 32 == 0) {
                tuneLowPass(fs, TOP_CUT_HZ * (TOP_OPEN_HZ / TOP_CUT_HZ).pow(top))
            }
            for (ch in 0 until chCount) {
                val x = samples[idx + ch]
                var y = b0 * x + z1[ch]
                z1[ch] = b1 * x - a1 * y + z2[ch]
                z2[ch] = b2 * x - a2 * y
                if (useTop) {
                    val v = c0 * y + y1[ch]
                    y1[ch] = c1 * y - d1 * v + y2[ch]
                    y2[ch] = c2 * y - d2 * v
                    y = v
                }
                samples[idx + ch] = y
            }
            idx += chCount
            frameIdx++
        }
        if (iso.active) iso.process(samples, sampleCount, chCount)
        if (fx.active) fx.process(samples, sampleCount, chCount)
    }

    override fun processSamples(samples: ShortArray, sampleCount: Int) {
        if (!isEnabled()) return
        val doubles = DoubleArray(sampleCount) { samples[it].toDouble() / 32768.0 }
        processDoubleSamples(doubles, sampleCount)
        for (i in 0 until sampleCount) {
            samples[i] = (doubles[i].coerceIn(-1.0, 1.0) * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun tuneLowPass(sampleRate: Int, hz: Double) {
        val clamped = hz.coerceIn(200.0, sampleRate * 0.45)
        if (kotlin.math.abs(clamped - tunedTopHz) < 1.0) return
        tunedTopHz = clamped
        val w0 = 2.0 * PI * clamped / sampleRate
        val alpha = sin(w0) / sqrt(2.0)
        val cs = cos(w0)
        val a0 = 1.0 + alpha
        c0 = ((1.0 - cs) * 0.5) / a0
        c1 = (1.0 - cs) / a0
        c2 = c0
        d1 = (-2.0 * cs) / a0
        d2 = (1.0 - alpha) / a0
    }

    private companion object {
        /** Top-cut corner: keeps the body of a song, drops hats, cymbals and the bite of a lead. */
        const val TOP_CUT_HZ = 2_500.0
        const val TOP_OPEN_HZ = 20_000.0
    }

    private fun tuneHighPass(sampleRate: Int, hz: Double) {
        val clamped = hz.coerceIn(10.0, sampleRate * 0.45)
        if (kotlin.math.abs(clamped - tunedCutoffHz) < 0.25) return
        tunedCutoffHz = clamped
        val w0 = 2.0 * PI * clamped / sampleRate
        val alpha = sin(w0) / sqrt(2.0)
        val cs = cos(w0)
        val a0 = 1.0 + alpha
        b0 = ((1.0 + cs) * 0.5) / a0
        b1 = -(1.0 + cs) / a0
        b2 = b0
        a1 = (-2.0 * cs) / a0
        a2 = (1.0 - alpha) / a0
    }
}
