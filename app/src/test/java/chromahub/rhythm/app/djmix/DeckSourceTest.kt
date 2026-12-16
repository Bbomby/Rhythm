/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

class DeckSourceTest {
    @get:Rule val dir = TemporaryFolder()

    private class Gen(override val sampleRate: Int, override val channels: Int, private val frames: Int, private val f: (Int, Int) -> Double) : PcmStream {
        private var at = 0
        override fun read(out: FloatArray): Int {
            if (at >= frames) return -1
            val n = minOf(out.size / channels, frames - at, 1000)
            for (i in 0 until n) for (c in 0 until channels) out[i * channels + c] = f(at + i, c).toFloat()
            at += n
            return n
        }
    }

    private fun prepare(s: PcmStream, rate: Int, speed: Double = 1.0) = requireNotNull(SpooledPcm.prepare(s, rate, speed, dir.newFile()))

    /** Power of everything that is not the expected tone, against the tone. */
    private fun noiseDb(p: PcmSource, rate: Int, hz: Double): Double {
        var a = 0.0; var b = 0.0; var e = 0.0
        val from = rate / 2L
        val n = rate
        for (i in 0 until n) { val v = p.sample(from + i, 0); val w = 2 * PI * hz * i / rate; a += v * sin(w); b += v * kotlin.math.cos(w); e += v * v }
        val tone = 2 * (a * a + b * b) / n
        return 10 * log10(maxOf(1e-12, e - tone) / tone)
    }

    @Test fun commonSampleRatesConvertCleanlyAndKeepLength() {
        for ((from, to) in listOf(44_100 to 48_000, 48_000 to 44_100, 96_000 to 44_100, 88_200 to 48_000, 192_000 to 48_000, 22_050 to 44_100)) {
            val p = prepare(Gen(from, 2, from * 2) { i, _ -> 0.5 * sin(2 * PI * 997 * i / from) }, to)
            assertTrue("$from>$to length ${p.frames}", abs(p.frames - 2L * to) <= 2)
            val db = noiseDb(p, to, 997.0)
            assertTrue("$from>$to noise $db dB", db < -75)
        }
    }

    @Test fun frequenciesAboveTheNewLimitDoNotFoldBack() {
        val p = prepare(Gen(96_000, 1, 192_000) { i, _ -> 0.5 * sin(2 * PI * 30_000 * i / 96_000) }, 44_100)
        var peak = 0.0
        for (i in 4_000L until 80_000L) peak = maxOf(peak, abs(p.sample(i, 0)))
        assertTrue("alias $peak", peak < 0.001)
    }

    @Test fun monoPlaysOnBothSides() {
        val p = prepare(Gen(44_100, 1, 44_100) { i, _ -> 0.3 * sin(i * 0.05) }, 44_100)
        for (i in 0L until 1_000L) assertEquals(p.sample(i, 0), p.sample(i, 1), 0.0)
    }

    /** Clicks on a known beat must stay on the beat after three minutes at another speed. */
    @Test fun stretchingDoesNotDrift() {
        val rate = 44_100
        for (speed in listOf(0.94, 0.97, 1.03, 1.0551)) {
            val beat = 18_900
            val seconds = 180
            val p = prepare(Gen(rate, 2, rate * seconds) { i, _ ->
                val k = i % beat
                if (k < 3_000) 0.8 * sin(2 * PI * 60 * k / rate) * Math.exp(-k / 700.0) else 0.0
            }, rate, speed)
            assertTrue("length", abs(p.frames - rate * seconds / speed) < 2)
            val err = ArrayList<Double>()
            var b = 4
            while (b * beat / speed + 4_000 < p.frames) {
                val want = b * beat / speed
                var i = (want - 2_000).toLong()
                while (i < want + 2_000 && abs(p.sample(i, 0)) < 0.15) i++
                err += (i - want) * 1000 / rate
                b++
            }
            val drift = err.takeLast(20).average() - err.take(20).average()
            val spread = err.max() - err.min()
            println("stretch $speed: drift %.2f ms, hit spread %.2f ms, middle %.2f ms over $seconds s".format(drift, spread, err.average()))
            assertTrue("$speed drift $drift ms", abs(drift) < 2.0)
            assertTrue("$speed spread $spread ms", spread < 6.0)
            assertTrue("$speed hits off by ${err.average()} ms", abs(err.average()) < 3.0)
        }
    }

    @Test fun stretchingKeepsThePitch() {
        val p = prepare(Gen(44_100, 2, 44_100 * 3) { i, _ -> 0.5 * sin(2 * PI * 440 * i / 44_100) }, 44_100, 1.05)
        var up = 0
        for (i in 22_050L until 22_050L + 44_100L) if (p.sample(i, 0) < 0 && p.sample(i + 1, 0) >= 0) up++
        assertTrue("pitch $up", up in 437..443)
    }

    @Test fun cancellingLeavesNoFile() {
        val f = dir.newFile()
        assertNull(SpooledPcm.prepare(Gen(44_100, 2, 441_000) { _, _ -> 0.1 }, 44_100, 1.0, f) { true })
        assertFalse(f.exists())
    }

    @Test fun emptyInputIsRefused() = assertNull(SpooledPcm.prepare(Gen(44_100, 2, 0) { _, _ -> 0.0 }, 44_100, 1.0, dir.newFile()))
    @Test fun closingDeletesTheFile() { val f = dir.newFile(); val p = SpooledPcm.prepare(Gen(44_100, 2, 100) { _, _ -> 0.1 }, 44_100, 1.0, f); assertNotNull(p); p!!.close() }

    /** Hands over [free] frames, then waits for [gate]; fails there if [broken]. */
    private class Slow(private val total: Int, private val free: Int, private val gate: java.util.concurrent.CountDownLatch, private val broken: Boolean = false) : PcmStream {
        override val sampleRate = 44_100
        override val channels = 1
        private var at = 0
        override fun read(out: FloatArray): Int {
            if (at >= free) { gate.await(); if (broken) throw java.io.IOException("card removed") }
            val n = minOf(out.size, total - at); if (n <= 0) return -1
            for (i in 0 until n) out[i] = ((at + i) % 1000) / 2000f
            at += n; return n
        }
    }
    private fun growing(s: PcmStream): Pair<SpooledPcm, java.util.concurrent.Future<SpooledPcm?>> {
        val first = java.util.concurrent.CompletableFuture<SpooledPcm>(); val w = java.util.concurrent.Executors.newSingleThreadExecutor(); val f = dir.newFile()
        val job = w.submit<SpooledPcm?> { SpooledPcm.prepare(s, 44_100, 1.0, f, { first.complete(it) }) }; w.shutdown()
        return first.get(20, java.util.concurrent.TimeUnit.SECONDS) to job
    }

    @Test fun aSongCanBeReadWhileTheRestIsStillComing() {
        val gate = java.util.concurrent.CountDownLatch(1); val total = 2_500_000
        val (p, job) = growing(Slow(total, 1_100_000, gate))
        assertFalse(job.isDone); assertEquals(.1, p.sample(1_000_200, 0), 1e-6); assertTrue(p.frames > total)
        val later = java.util.concurrent.CompletableFuture.supplyAsync { p.sample(2_400_300, 1) }
        Thread.sleep(100); assertFalse(later.isDone)
        gate.countDown(); assertEquals(.15, later.get(20, java.util.concurrent.TimeUnit.SECONDS), 1e-6)
        assertTrue(p === job.get()); assertEquals(total.toLong(), p.frames)
        for (i in listOf(0L, 1_048_575L, 1_048_576L, 2_097_151L, 2_097_152L, total - 1L)) assertEquals("at $i", (i % 1000) / 2000.0, p.sample(i, 0), 1e-6)
        assertEquals(0.0, p.sample(total.toLong(), 0), 0.0)
    }
    @Test fun aSongThatBreaksOffIsAnErrorNotAnEndlessWait() {
        val gate = java.util.concurrent.CountDownLatch(1); val (p, _) = growing(Slow(2_500_000, 1_100_000, gate, broken = true)); gate.countDown()
        assertTrue(runCatching { p.sample(2_400_000, 0) }.exceptionOrNull() is java.io.IOException)
    }
    @Test fun waitingForASongCanBeStopped() {
        val gate = java.util.concurrent.CountDownLatch(1); val (p, job) = growing(Slow(2_500_000, 1_100_000, gate)); var e: Throwable? = null
        val t = Thread { e = runCatching { p.sample(2_400_000, 0) }.exceptionOrNull() }; t.start(); Thread.sleep(50); t.interrupt(); t.join(5_000)
        assertTrue("$e", e is java.io.InterruptedIOException); gate.countDown(); job.get(); assertEquals(0.0, p.sample(2_400_000, 0), 1e-6)
    }

    @Test fun stretchingDoesNotFadeInTheFirstHit() {
        val p = prepare(Gen(44_100, 2, 44_100) { i, _ -> 0.5 * kotlin.math.cos(i * 0.05) }, 44_100, 1.03)
        assertEquals(0.5, p.sample(0, 0), 0.001)
    }

    @Test fun limiterSettingsThatWouldRunAwayAreRefused() {
        fun plan(release: Double) = DjPlan(44_100, 100, listOf(DjPlan.DeckSpec("A", "t", events = listOf(DjPlan.DeckEvent(0, DjPlan.Op.PLAY)), lanes = emptyMap())), DjPlan.MasterSpec(release = release))
        plan(0.0002).validate()
        for (bad in listOf(-1.0, 1.5, Double.NaN)) assertTrue("$bad", runCatching { plan(bad).validate() }.isFailure)
    }

    @Test fun encoderPaddingIsCutAtBothEnds() {
        for ((delay, pad) in listOf(0 to 0, 1105 to 0, 576 to 1300, 2112 to 5)) for (piece in listOf(100, 1152, 5000)) {
            val total = 20_000
            var at = 0
            val trim = GaplessTrim(delay, pad)
            val got = ArrayList<Float>()
            val out = FloatArray(2 * 1152)
            while (true) {
                val n = trim.read(out, 2) { o ->
                    if (at >= total) -1 else { val k = minOf(piece, o.size / 2, total - at); for (i in 0 until k) { o[2 * i] = (at + i).toFloat(); o[2 * i + 1] = -(at + i).toFloat() }; at += k; k }
                }
                if (n < 0) break
                for (i in 0 until n) { got += out[2 * i]; assertEquals(-out[2 * i], out[2 * i + 1], 0f) }
            }
            assertEquals("$delay/$pad/$piece", (delay until total - pad).map { it.toFloat() }, got)
        }
    }

    @Test fun everyPcmFormatDecodesToTheSameLevel() {
        val out = FloatArray(4)
        fun buf(n: Int, f: java.nio.ByteBuffer.() -> Unit) = java.nio.ByteBuffer.allocate(n).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply(f).apply { flip() }
        val cases = mapOf(
            2 to buf(4) { putShort(16384); putShort(-16384) },
            4 to buf(8) { putFloat(0.5f); putFloat(-0.5f) },
            21 to buf(6) { put(0); put(0); put(0x40); put(0); put(0); put(0xC0.toByte()) },
            22 to buf(8) { putInt(1 shl 30); putInt(-(1 shl 30)) },
        )
        for ((enc, b) in cases) { assertEquals(1, MediaCodecStream.decodePcm(b, enc, 2, out)); assertEquals("$enc", 0.5f, out[0], 1e-4f); assertEquals("$enc", -0.5f, out[1], 1e-4f) }
    }

    @Test fun silentLeadComesBeforeTheSong() {
        val trim = GaplessTrim(0, 0, 529)
        val out = FloatArray(200)
        var left = 1000
        val got = ArrayList<Float>()
        while (true) {
            val n = trim.read(out, 2) { o -> if (left == 0) -1 else minOf(left, 100).also { k -> o.fill(1f, 0, k * 2); left -= k } }
            if (n < 0) break
            for (i in 0 until n) got += out[2 * i]
        }
        assertEquals(List(529) { 0f } + List(1000) { 1f }, got)
    }

    /** A 24-bit 96 kHz song that needs no tempo change must reach the mixer untouched. */
    @Test fun hiResSongsStayBitExact() {
        val random = java.util.Random(7)
        val edge = intArrayOf(8388607, -8388608, 0, 1, -1, 255, 256, -256, 65535, -65536)
        val song = IntArray(60_000) { if (it < edge.size) edge[it] else random.nextInt(1 shl 24) - (1 shl 23) }
        val p = prepare(object : PcmStream {
            override val sampleRate = 96_000
            override val channels = 2
            private var at = 0
            override fun read(out: FloatArray): Int {
                val n = minOf(out.size, song.size - at) / 2
                if (n == 0) return -1
                for (i in 0 until n * 2) out[i] = song[at++] / 8388608f
                return n
            }
        }, 96_000)
        assertEquals(30_000L, p.frames)
        for (i in song.indices) assertEquals(song[i] / 8388608.0, p.sample(i / 2L, i % 2), 0.0)
    }
}
