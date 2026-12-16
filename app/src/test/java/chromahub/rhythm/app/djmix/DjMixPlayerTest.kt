/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.sin

class DjMixPlayerTest {
    private val rate = 44_100

    /** Takes audio at [speed] times real time and remembers it. */
    private class FakeSink(private val rate: Int, private val speed: Double) : PcmSink {
        val heardAudio = ArrayList<Float>()
        private var started = 0L
        private var playing = false
        private var played = 0.0
        private var buffered = 0L
        @Synchronized private fun tick() { val t = System.nanoTime(); if (playing) played = minOf(buffered.toDouble(), played + (t - started) * 1e-9 * rate * speed); started = t }
        @Synchronized override fun writable(): Int { tick(); return (CAP - (buffered - played.toLong())).toInt() }
        @Synchronized override fun write(data: FloatArray, frames: Int): Int { for (i in 0 until frames) heardAudio += data[2 * i]; buffered += frames; return frames }
        @Synchronized override fun play() { tick(); playing = true }
        @Synchronized override fun pause() { tick(); playing = false }
        @Synchronized override fun flush() { heardAudio.clear(); buffered = 0; played = 0.0; started = System.nanoTime() }
        @Synchronized override fun heard(): Long { tick(); return played.toLong() }
        override fun release() {}
        companion object { const val CAP = 4096 }
    }

    private fun plan(seconds: Int): DjPlan {
        val gain = mapOf(DeckParam.GAIN to Lane(DeckParam.GAIN, listOf(Lane.Point(0, 1.0, Lane.Curve.HOLD))), DeckParam.LOW to Lane(DeckParam.LOW, listOf(Lane.Point(0, 1.0), Lane.Point(rate * 2L, 0.0))))
        return DjPlan(rate, rate * seconds.toLong(), listOf(DjPlan.DeckSpec("A", "t", events = listOf(DjPlan.DeckEvent(0, DjPlan.Op.PLAY)), lanes = gain)))
    }
    private val tone = FloatPcmSource(FloatArray(rate * 60) { (0.4 * sin((it / 2) * 0.03)).toFloat() })
    private fun direct(p: DjPlan): FloatArray { val o = FloatArray((p.length * 2).toInt()); DjMixRenderer(p) { tone }.render(o, p.length.toInt()); return FloatArray(o.size / 2) { o[2 * it] } }

    @Test fun playsExactlyWhatTheRendererMakes() {
        val p = plan(6); val s = FakeSink(rate, 8.0); val end = CountDownLatch(1)
        val m = DjMixPlayer(p, { tone }, s) { end.countDown() }
        m.start()
        assertTrue(end.await(20, TimeUnit.SECONDS))
        assertTrue(s.heardAudio.toFloatArray().contentEquals(direct(p)))
        assertEquals(0, m.underruns)
        m.release()
    }

    @Test fun seekingLandsOnTheSameAudioWithEffectsIntact() {
        val p = plan(10); val s = FakeSink(rate, 4.0); val end = CountDownLatch(1)
        val m = DjMixPlayer(p, { tone }, s) { end.countDown() }
        m.start(); Thread.sleep(150); m.seek(rate * 5L)
        assertTrue(end.await(20, TimeUnit.SECONDS))
        val want = direct(p).copyOfRange(rate * 5, rate * 10)
        assertTrue("length ${s.heardAudio.size}", s.heardAudio.size == want.size && s.heardAudio.toFloatArray().contentEquals(want))
        m.release()
    }

    @Test fun pauseHoldsThePositionAndResumeContinues() {
        val p = plan(8); val s = FakeSink(rate, 2.0); val end = CountDownLatch(1)
        val m = DjMixPlayer(p, { tone }, s) { end.countDown() }
        m.start(); Thread.sleep(300); m.pause(); Thread.sleep(30)
        val at = m.position; Thread.sleep(250)
        assertEquals(at, m.position)
        m.resume()
        assertTrue(end.await(20, TimeUnit.SECONDS))
        assertTrue(s.heardAudio.toFloatArray().contentEquals(direct(p)))
        m.release()
    }

    @Test fun cancellingFadesOutAndEnds() {
        val p = plan(30); val s = FakeSink(rate, 2.0); val end = CountDownLatch(1)
        val m = DjMixPlayer(p, { tone }, s) { end.countDown() }
        m.start(); Thread.sleep(200); m.cancel()
        assertTrue(end.await(5, TimeUnit.SECONDS))
        assertTrue(s.heardAudio.size < rate * 5)
        assertTrue(abs(s.heardAudio.last()) < 0.001f)
        m.release()
    }

    @Test fun releasingMidMixStopsBothThreads() { val m = DjMixPlayer(plan(30), { tone }, FakeSink(rate, 1.0)); m.start(); Thread.sleep(50); m.release(); assertTrue(Thread.getAllStackTraces().keys.none { it.name.startsWith("dj-mix") && it.isAlive }) }
}
