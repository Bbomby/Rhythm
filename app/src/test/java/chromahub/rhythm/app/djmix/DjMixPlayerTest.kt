/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.sin

class DjMixPlayerTest {
    private val rate = 44_100

    /** Takes audio at [speed] times real time and remembers it. */
    private open class FakeSink(private val rate: Int, private val speed: Double, private val startAt: Int = 0) : PcmSink {
        private var begun = false
        private var filled = 0L
        val heardAudio = ArrayList<Float>()
        private var started = 0L
        private var playing = false
        private var played = 0.0
        private var buffered = 0L
        @Synchronized private fun tick() { val t = System.nanoTime(); if (buffered + filled >= startAt) { if (!begun) started = t; begun = true }; if (playing && begun) played = minOf(buffered.toDouble(), played + (t - started) * 1e-9 * rate * speed); started = t }
        @Synchronized override fun writable(): Int { tick(); return (CAP - (buffered - played.toLong())).toInt() }
        @Synchronized override fun write(data: FloatArray, frames: Int): Int { for (i in 0 until frames) heardAudio += data[2 * i]; buffered += frames; return frames }
        @Synchronized override fun play() { tick(); playing = true }
        @Synchronized override fun pause() { tick(); playing = false }
        @Synchronized override fun finish() { filled = CAP.toLong() }
        @Synchronized override fun flush() { begun = false; filled = 0; heardAudio.clear(); buffered = 0; played = 0.0; started = System.nanoTime() }
        @Synchronized override fun heard(): Long { tick(); return played.toLong() }
        @Volatile var released = false
        @Synchronized fun left(): Long { tick(); return buffered - played.toLong() }
        @Synchronized fun isPlaying() = playing
        override fun release() { released = true }
        companion object { const val CAP = 4096 }
    }

    private fun plan(seconds: Int): DjPlan {
        val gain = mapOf(DeckParam.GAIN to Lane(DeckParam.GAIN, listOf(Lane.Point(0, 1.0, Lane.Curve.HOLD))), DeckParam.LOW to Lane(DeckParam.LOW, listOf(Lane.Point(0, 1.0), Lane.Point(rate * 2L, 0.0))))
        return DjPlan(rate, rate * seconds.toLong(), listOf(DjPlan.DeckSpec("A", "t", events = listOf(DjPlan.DeckEvent(0, DjPlan.Op.PLAY)), lanes = gain)))
    }
    private val tone = FloatPcmSource(FloatArray(rate * 60) { (0.4 * sin((it / 2) * 0.03)).toFloat() })
    private fun direct(p: DjPlan): FloatArray { val o = FloatArray((p.length * 2).toInt()); DjMixRenderer(p) { tone }.render(o, p.length.toInt()); return FloatArray(o.size / 2) { o[2 * it] } }

    @Test fun playsExactlyWhatTheRendererMakes() {
        val p = plan(4); val s = FakeSink(rate, 1.0); val end = CountDownLatch(1) // real speed: faster leaves too little slack on a busy PC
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

    /** The end is reported when the last sample has been heard, not when it was handed over. */
    @Test fun endsOnlyAfterTheLastSampleIsHeard() {
        for (cancel in listOf(false, true)) {
            val s = FakeSink(rate, 1.0); val end = CountDownLatch(1); var left = -1L
            val m = DjMixPlayer(plan(1), { tone }, s) { left = s.left(); end.countDown() }
            m.start()
            if (cancel) { Thread.sleep(300); m.cancel() }
            assertTrue(end.await(10, TimeUnit.SECONDS))
            assertEquals(0L, left)
            m.release()
        }
    }

    @Test fun theLastOfSeveralQuickSeeksWins() {
        val p = plan(40); val s = FakeSink(rate, 8.0); val end = CountDownLatch(1)
        val m = DjMixPlayer(p, { tone }, s) { end.countDown() }
        m.start(); Thread.sleep(50)
        for (k in listOf(39, 5, 38, 12, 36)) { m.seek(rate * k.toLong()); Thread.sleep(3) }
        assertTrue(m.position >= rate * 36L)
        assertTrue(end.await(20, TimeUnit.SECONDS))
        assertTrue("length ${s.heardAudio.size}", s.heardAudio.toFloatArray().contentEquals(direct(p).copyOfRange(rate * 36, rate * 40)))
        m.release()
    }

    @Test fun releaseDuringALongSeekStopsFirstAndClosesAfterwards() {
        val p = plan(3600); val s = FakeSink(rate, 1.0); var alive = true; val closed = CountDownLatch(1)
        val m = DjMixPlayer(p, { tone }, s)
        m.start(); Thread.sleep(50); m.seek(rate * 3590L); Thread.sleep(30)
        val t = System.nanoTime()
        m.release { alive = Thread.getAllStackTraces().keys.any { it.name == "dj-mix-render" || it.name == "dj-mix-output" }; closed.countDown() }
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertTrue("took too long", System.nanoTime() - t < 1_000_000_000L)
        assertTrue(s.released && !alive)
    }

    @Test fun cancelWhilePausedOrSeekingEndsAtOnce() {
        for (seek in listOf(false, true)) {
            val end = CountDownLatch(1)
            val m = DjMixPlayer(plan(600), { tone }, FakeSink(rate, 1.0)) { end.countDown() }
            m.start(); Thread.sleep(200)
            if (seek) { m.cancel(); m.seek(rate * 500L) } else { m.pause(); m.cancel() }
            assertTrue(end.await(2, TimeUnit.SECONDS))
            m.release()
        }
    }

    @Test fun aTinyRenderAheadStillPlays() {
        val p = plan(2); val s = FakeSink(rate, 4.0); val end = CountDownLatch(1)
        val m = DjMixPlayer(p, { tone }, s, aheadSeconds = 0.001) { end.countDown() }
        m.start()
        assertTrue(end.await(10, TimeUnit.SECONDS))
        assertEquals(p.length.toInt(), s.heardAudio.size)
        m.release()
    }

    /** Real outputs do not start until their buffer is fairly full. */
    @Test fun aSeekToJustBeforeTheEndStillEnds() {
        val p = plan(10); val s = FakeSink(rate, 1.0, startAt = 4000); val end = CountDownLatch(1)
        val m = DjMixPlayer(p, { tone }, s) { end.countDown() }
        m.start(); Thread.sleep(200); assertTrue(m.seek(p.length - rate / 20))
        assertTrue(end.await(5, TimeUnit.SECONDS))
        assertEquals(rate / 20, s.heardAudio.size)
        m.release()
    }

    @Test fun aFailingOutputOrSongIsReportedOnceAndStopsEverything() {
        val bad = object : PcmSource { override val frames = rate * 60L; override fun sample(frame: Long, channel: Int) = if (frame > rate) error("disk gone") else 0.1 }
        val deadSink = object : FakeSink(rate, 1.0) { private var n = 0; override fun write(data: FloatArray, frames: Int): Int { if (n++ > 20) error("output gone"); return super.write(data, frames) } }
        for ((src, sink) in listOf(bad to FakeSink(rate, 4.0), tone to deadSink)) {
            val errors = java.util.concurrent.LinkedBlockingQueue<String>()
            val m = DjMixPlayer(plan(30), { src }, sink) { errors += it?.message ?: "none" }
            m.start()
            assertTrue(errors.poll(10, TimeUnit.SECONDS)!!.endsWith("gone"))
            val closed = CountDownLatch(1); m.release { closed.countDown() }
            assertTrue(closed.await(3, TimeUnit.SECONDS) && errors.isEmpty())
        }
    }

    @Test fun aSeekIsEitherPlayedOrRefusedAroundTheEnd() {
        repeat(25) { k ->
            val p = plan(1); val s = FakeSink(rate, 8.0); val end = CountDownLatch(1)
            val m = DjMixPlayer(p, { tone }, s) { end.countDown() }
            m.start(); Thread.sleep(118L + k % 12)
            val taken = m.seek(0)
            assertTrue(end.await(5, TimeUnit.SECONDS))
            if (taken) assertEquals(p.length.toInt(), s.heardAudio.size)
            m.release()
        }
    }

    @Test fun cancellingDuringALongSeekEndsAtOnce() {
        val end = CountDownLatch(1); val p = plan(3600)
        val slow = DjPlan(p.sampleRate, p.length, p.decks, DjPlan.MasterSpec(release = 0.0)) // a limiter that never lets go has to be rendered in full
        val m = DjMixPlayer(slow, { tone }, FakeSink(rate, 1.0)) { end.countDown() }
        m.start(); Thread.sleep(100); m.seek(rate * 3500L); Thread.sleep(60); m.cancel()
        assertTrue(end.await(1, TimeUnit.SECONDS))
        m.release()
    }

    @Test fun pausingDuringSeeksStaysPaused() {
        repeat(20) {
            val s = FakeSink(rate, 1.0); val m = DjMixPlayer(plan(30), { tone }, s)
            m.start(); Thread.sleep(20); m.seek(rate * 10L); Thread.sleep((it % 5).toLong()); m.pause(); Thread.sleep(60)
            assertFalse(s.isPlaying()); m.release()
        }
    }
}
