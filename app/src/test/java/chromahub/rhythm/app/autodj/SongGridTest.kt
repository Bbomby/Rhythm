/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import chromahub.rhythm.app.djmix.PcmStream
import chromahub.rhythm.app.visualizer.SongMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SongGridTest {
    private val bpm = 140.0
    private val first = 0.3117
    /** Kick on 1, snare on 3, hats throughout; a bass line in bars 32 to 64. */
    private class Song(override val sampleRate: Int, bpm: Double, first: Double, bars: Int) : PcmStream {
        override val channels = 2
        private val x: FloatArray
        private var at = 0
        init {
            val beat = 60 / bpm; x = FloatArray(((first + bars * 4 * beat) * sampleRate).toInt()); val r = Random(1)
            fun hit(t: Double, len: Double, f: (Double) -> Double) { val a = (t * sampleRate).toInt(); for (i in 0 until (len * sampleRate).toInt()) if (a + i < x.size) x[a + i] += f(i / sampleRate.toDouble()).toFloat() }
            for (b in 0 until bars) {
                val t = first + b * 4 * beat; val full = b in 32 until 64
                if (b >= 8) { hit(t, .25) { .6 * exp(-it * 14) * sin(2 * PI * 55 * it) }; hit(t + 2 * beat, .15) { .4 * exp(-it * 25) * (r.nextDouble() * 2 - 1) } }
                for (k in 0 until 8) hit(t + k * beat / 2, .03) { .06 * exp(-it * 120) * (r.nextDouble() * 2 - 1) }
                if (full) for (k in 0 until 8) hit(t + k * beat / 2, beat / 2) { .45 * sin(2 * PI * 45 * it) + .12 * sin(2 * PI * 700 * it) * sin(2 * PI * 9 * it) }
            }
        }
        override fun read(out: FloatArray): Int { val n = minOf(out.size / 2, x.size - at); if (n <= 0) return -1; for (i in 0 until n) { out[2 * i] = x[at + i]; out[2 * i + 1] = x[at + i] }; at += n; return n }
    }
    // what the normal analysis gives: 20 ms early and loose by some ms
    private fun map(bars: Int): SongMap { val r = Random(2); val beat = 60 / bpm; val b = FloatArray(bars * 4) { (first + it * beat - .0207 + (r.nextDouble() - .5) * .03).toFloat() }
        return SongMap(bpm.toFloat(), (bars * 4 * beat).toFloat(), b, FloatArray(bars) { b[4 * it] }, floatArrayOf(), emptyList()) }

    @Test fun findsTempoBarLineAndDropToTheMillisecond() {
        for (rate in listOf(44_100, 96_000)) {
            val g = SongGrid.measure(Song(rate, bpm, first, 96), map(96))!!
            assertEquals(bpm, g.bpm, 1e-9)
            val off = (g.firstBar - first) / g.barSeconds
            assertEquals("bar line at $rate", 0.0, (off - Math.rint(off)) * g.barSeconds, .004)
            assertTrue(g.steady); assertEquals(rate, g.rate)
            val late = Math.rint(off).toInt()
            assertTrue("${g.drops}", (32 - late) in g.drops); assertTrue(g.fullBars(32 - late) in 30..34)
        }
    }
    @Test fun survivesBeingStored() {
        val g = SongGrid.measure(Song(44_100, bpm, first, 96), map(96))!!; val h = SongGrid.fromJson(JSONObject(g.toJson().toString()))!!
        assertEquals(g.bpm, h.bpm, 0.0); assertEquals(g.firstBar, h.firstBar, 0.0); assertEquals(g.drops, h.drops); assertEquals(g.frames, h.frames); assertTrue(g.level.indices.all { abs(g.level[it] - h.level[it]) < 1e-4 })
        assertNull(SongGrid.fromJson(JSONObject(g.toJson().put("v", 0).toString())))
    }
    @Test fun aSongWithoutABeatIsNotTrusted() {
        val noise = object : PcmStream { override val sampleRate = 44_100; override val channels = 1; val r = Random(3); var left = 44_100 * 120
            override fun read(out: FloatArray): Int { val n = minOf(out.size, left); if (n == 0) return -1; for (i in 0 until n) out[i] = (r.nextFloat() - .5f) * .2f; left -= n; return n } }
        assertTrue(SongGrid.measure(noise, map(60))?.steady != true)
    }
}
