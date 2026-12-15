/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player.automix

import chromahub.rhythm.app.infrastructure.audio.dsp.ParameterGlide
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Three-band DJ isolator: lows, mids and highs of a deck each get their own level, down to
 * silence. The bands are split with 4th-order Linkwitz-Riley crossovers (24 dB per octave) and
 * the low band is phase-matched to the upper split, so with all three levels at 1 the bands sum
 * back to the original signal with a flat response. That is what lets one band be handed from
 * song to song without a dip or a bump at the crossover.
 *
 * Works on interleaved samples in place, on the first two channels. Setters may be called from
 * any thread; [process] runs on the audio thread.
 */
class DeckIsolator {
    private var fs = 0
    private val low = ParameterGlide(1.0, glideSeconds = 0.05)
    private val mid = ParameterGlide(1.0, glideSeconds = 0.05)
    private val high = ParameterGlide(1.0, glideSeconds = 0.05)

    @Volatile private var lowTarget = 1.0
    @Volatile private var midTarget = 1.0
    @Volatile private var highTarget = 1.0
    @Volatile private var resetAsked = false
    /** False once every level has glided back to 1 and the filters can stop running. */
    @Volatile private var settled = true

    // per channel: six stages of two cascaded biquads (LP1, HP1, LP2, HP2, and LP2 + HP2 on the lows)
    private val lp1 = DoubleArray(3)
    private val hp1 = DoubleArray(3)
    private val lp2 = DoubleArray(3)
    private val hp2 = DoubleArray(3)
    private var a1Lo = 0.0
    private var a2Lo = 0.0
    private var a1Hi = 0.0
    private var a2Hi = 0.0
    private val state = Array(2) { DoubleArray(STAGES * 4) }

    val active: Boolean
        get() = lowTarget < 1.0 || midTarget < 1.0 || highTarget < 1.0 || !settled

    fun configure(sampleRate: Int) {
        val rate = sampleRate.coerceAtLeast(8_000)
        if (rate == fs) return
        fs = rate
        low.setSampleRate(rate)
        mid.setSampleRate(rate)
        high.setSampleRate(rate)
        tune(LOW_HZ, lp1, hp1) { a, b -> a1Lo = a; a2Lo = b }
        tune(HIGH_HZ.coerceAtMost(rate * 0.4), lp2, hp2) { a, b -> a1Hi = a; a2Hi = b }
        state.forEach { it.fill(0.0) }
    }

    /** Levels 0..1 of the three bands. */
    fun setGains(lows: Float, mids: Float, highs: Float) {
        lowTarget = lows.toDouble().coerceIn(0.0, 1.0)
        midTarget = mids.toDouble().coerceIn(0.0, 1.0)
        highTarget = highs.toDouble().coerceIn(0.0, 1.0)
        if (active) settled = false
    }

    fun reset() {
        lowTarget = 1.0
        midTarget = 1.0
        highTarget = 1.0
        settled = true
        resetAsked = true
    }

    fun process(samples: DoubleArray, sampleCount: Int, channelCount: Int) {
        if (fs == 0) return
        if (resetAsked) {
            resetAsked = false
            state.forEach { it.fill(0.0) }
            low.snapTo(1.0)
            mid.snapTo(1.0)
            high.snapTo(1.0)
        }
        if (!active) return
        val ch = channelCount.coerceAtLeast(1)
        val fxCh = minOf(ch, 2)
        low.setTarget(lowTarget)
        mid.setTarget(midTarget)
        high.setTarget(highTarget)
        var gl = 1.0
        var gm = 1.0
        var gh = 1.0
        var i = 0
        while (i + ch <= sampleCount) {
            gl = low.next()
            gm = mid.next()
            gh = high.next()
            for (c in 0 until fxCh) {
                val st = state[c]
                val x = samples[i + c]
                val lows = lr4(x, lp1, a1Lo, a2Lo, st, 0)
                val rest = lr4(x, hp1, a1Lo, a2Lo, st, 4)
                val mids = lr4(rest, lp2, a1Hi, a2Hi, st, 8)
                val highs = lr4(rest, hp2, a1Hi, a2Hi, st, 12)
                // the lows skip the upper split: pass them through its all-pass so the phases agree
                val lowsAligned = lr4(lows, lp2, a1Hi, a2Hi, st, 16) + lr4(lows, hp2, a1Hi, a2Hi, st, 20)
                samples[i + c] = lowsAligned * gl + mids * gm + highs * gh
            }
            i += ch
        }
        if (lowTarget >= 1.0 && midTarget >= 1.0 && highTarget >= 1.0 && gl > 0.9995 && gm > 0.9995 && gh > 0.9995) {
            settled = true
        }
    }

    /** Two identical 2nd-order Butterworth sections in series (transposed direct form II). */
    private fun lr4(x: Double, b: DoubleArray, a1: Double, a2: Double, st: DoubleArray, at: Int): Double {
        val y = b[0] * x + st[at]
        st[at] = b[1] * x - a1 * y + st[at + 1]
        st[at + 1] = b[2] * x - a2 * y
        val z = b[0] * y + st[at + 2]
        st[at + 2] = b[1] * y - a1 * z + st[at + 3]
        st[at + 3] = b[2] * y - a2 * z
        return z
    }

    private inline fun tune(hz: Double, lp: DoubleArray, hp: DoubleArray, denominators: (Double, Double) -> Unit) {
        val w0 = 2.0 * PI * hz / fs
        val alpha = sin(w0) / sqrt(2.0)
        val cs = cos(w0)
        val a0 = 1.0 + alpha
        lp[0] = (1.0 - cs) * 0.5 / a0
        lp[1] = (1.0 - cs) / a0
        lp[2] = lp[0]
        hp[0] = (1.0 + cs) * 0.5 / a0
        hp[1] = -(1.0 + cs) / a0
        hp[2] = hp[0]
        denominators(-2.0 * cs / a0, (1.0 - alpha) / a0)
    }

    private companion object {
        /** Crossovers of a typical club mixer's three-band EQ. */
        const val LOW_HZ = 200.0
        const val HIGH_HZ = 2_500.0
        const val STAGES = 6
    }
}
