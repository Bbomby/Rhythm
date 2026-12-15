/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player.automix

import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeckFxTest {
    private val fs = 48_000

    /** One second of stereo: a 220 Hz tone when [tone], silence otherwise. */
    private fun second(tone: Boolean, from: Int = 0) = DoubleArray(fs * 2) { i ->
        if (tone) 0.5 * sin(2.0 * Math.PI * 220.0 * (from + i / 2) / fs) else 0.0
    }

    private fun peak(x: DoubleArray, fromFrame: Int = 0, toFrame: Int = x.size / 2) =
        (fromFrame * 2 until toFrame * 2).maxOf { abs(x[it]) }

    private fun fx() = DeckFx().apply { configure(fs) }

    @Test
    fun anUntouchedDeckIsLeftAlone() {
        val fx = fx()
        assertFalse(fx.active)
        val x = second(true)
        val before = x.copyOf()
        fx.process(x, x.size, 2)
        assertTrue(before.contentEquals(x))
    }

    @Test
    fun theEchoKeepsRepeatingAfterTheSongIsCut() {
        val fx = fx()
        fx.setEchoTime(250f)
        fx.setEchoSend(1f)
        val a = second(true)
        fx.process(a, a.size, 2)
        // the song is cut: nothing goes in any more, and its own signal is silenced
        fx.setEchoSend(0f)
        fx.setDry(0f)
        val b = second(true, from = fs)
        fx.process(b, b.size, 2)
        val early = peak(b, fs / 4, fs / 2)
        val late = peak(b, fs * 3 / 4, fs)
        assertTrue("repeats still audible: $early", early > 0.05)
        assertTrue("each repeat is quieter: $early -> $late", late < early * 0.6)
        assertTrue(fx.active)
    }

    @Test
    fun theReverbRingsOnAndDiesAway() {
        val fx = fx()
        fx.setReverbSend(1f)
        val a = second(true)
        fx.process(a, a.size, 2)
        assertTrue("stays within range: ${peak(a)}", peak(a) < 1.0)
        fx.setReverbSend(0f)
        fx.setDry(0f)
        val b = second(false)
        fx.process(b, b.size, 2)
        val early = peak(b, fs / 10, fs / 4)
        assertTrue("tail audible: $early", early > 0.01)
        var last = b
        repeat(3) {
            last = second(false)
            fx.process(last, last.size, 2)
        }
        assertTrue("tail gone: ${peak(last)}", peak(last) < early * 0.05)
    }

    @Test
    fun theTailEndsAndTheDeckGoesBackToCostingNothing() {
        val fx = fx()
        fx.setEchoSend(1f)
        val a = second(true)
        fx.process(a, a.size, 2)
        fx.setEchoSend(0f)
        repeat(7) {
            val s = second(false)
            fx.process(s, s.size, 2)
        }
        assertFalse(fx.active)
    }

    @Test
    fun resetDropsTheTailAtOnce() {
        val fx = fx()
        fx.setEchoSend(1f)
        fx.setReverbSend(1f)
        val a = second(true)
        fx.process(a, a.size, 2)
        fx.reset()
        assertFalse(fx.active)
        // even if asked to run again straight away, nothing of the old tail is left
        fx.setDry(0f)
        val b = second(false)
        fx.process(b, b.size, 2)
        assertEquals(0.0, peak(b), 1e-9)
    }

    @Test
    fun monoAndSurroundInputAreHandled() {
        for (ch in intArrayOf(1, 6)) {
            val fx = fx()
            fx.setEchoSend(1f)
            fx.setReverbSend(1f)
            val x = DoubleArray(fs * ch) { 0.4 * sin(it * 0.01) }
            fx.process(x, x.size, ch)
            assertTrue(x.all { it.isFinite() })
        }
    }
}
