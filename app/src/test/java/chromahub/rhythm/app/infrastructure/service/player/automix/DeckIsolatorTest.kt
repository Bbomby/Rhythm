/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player.automix

import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeckIsolatorTest {
    private val fs = 48_000

    private fun tone(hz: Double, seconds: Double = 1.0) =
        DoubleArray((fs * seconds).toInt() * 2) { 0.5 * sin(2.0 * Math.PI * hz * (it / 2) / fs) }

    /** RMS of the last half of the buffer, relative to the 0.5 input tone. */
    private fun level(x: DoubleArray): Double {
        val from = x.size / 2
        var s = 0.0
        for (i in from until x.size) s += x[i] * x[i]
        return sqrt(s / (x.size - from)) / (0.5 / sqrt(2.0))
    }

    private fun iso() = DeckIsolator().apply { configure(fs) }

    @Test
    fun withEveryBandUpTheDeckIsLeftAlone() {
        val iso = iso()
        assertFalse(iso.active)
        val x = tone(1000.0)
        val before = x.copyOf()
        iso.process(x, x.size, 2)
        assertTrue(before.contentEquals(x))
    }

    @Test
    fun theBandsAddBackUpFlatAcrossTheCrossovers() {
        // highs trimmed by a hair so the filters run; the response must stay flat everywhere else
        for (hz in doubleArrayOf(40.0, 120.0, 200.0, 330.0, 700.0, 1500.0, 2500.0)) {
            val iso = iso()
            iso.setGains(1f, 1f, 0.999f)
            val x = tone(hz)
            iso.process(x, x.size, 2)
            assertTrue("$hz Hz came out at ${level(x)}", abs(level(x) - 1.0) < 0.02)
        }
    }

    @Test
    fun eachBandCanBeTakenOutOnItsOwn() {
        fun out(hz: Double, lows: Float, mids: Float, highs: Float): Double {
            val iso = iso()
            iso.setGains(lows, mids, highs)
            val x = tone(hz)
            iso.process(x, x.size, 2)
            return level(x)
        }
        // lows off: a kick's fundamental is gone, a vocal and a hat are untouched
        assertTrue(out(60.0, 0f, 1f, 1f) < 0.02)
        assertTrue(out(800.0, 0f, 1f, 1f) > 0.95)
        assertTrue(out(8000.0, 0f, 1f, 1f) > 0.95)
        // mids off
        assertTrue(out(700.0, 1f, 0f, 1f) < 0.05)
        assertTrue(out(50.0, 1f, 0f, 1f) > 0.95)
        assertTrue(out(10_000.0, 1f, 0f, 1f) > 0.95)
        // highs off
        assertTrue(out(10_000.0, 1f, 1f, 0f) < 0.02)
        assertTrue(out(60.0, 1f, 1f, 0f) > 0.95)
    }

    @Test
    fun aBandHandedFromOneDeckToTheOtherKeepsItsLevel() {
        // the same song on both decks: lows from one, the rest from the other, must add up to the song
        for (hz in doubleArrayOf(60.0, 200.0, 900.0, 2500.0, 6000.0)) {
            val a = iso().apply { setGains(1f, 0f, 0f) }
            val b = iso().apply { setGains(0f, 1f, 1f) }
            val x = tone(hz)
            val y = x.copyOf()
            a.process(x, x.size, 2)
            b.process(y, y.size, 2)
            val sum = DoubleArray(x.size) { x[it] + y[it] }
            assertTrue("$hz Hz summed to ${level(sum)}", abs(level(sum) - 1.0) < 0.02)
        }
    }

    @Test
    fun itStopsRunningOnceTheBandsAreBackUp() {
        val iso = iso()
        iso.setGains(0f, 1f, 1f)
        val x = tone(100.0)
        iso.process(x, x.size, 2)
        iso.setGains(1f, 1f, 1f)
        val y = tone(100.0)
        iso.process(y, y.size, 2)
        assertFalse(iso.active)
        iso.setGains(0f, 0f, 0f)
        iso.reset()
        assertFalse(iso.active)
    }
}
