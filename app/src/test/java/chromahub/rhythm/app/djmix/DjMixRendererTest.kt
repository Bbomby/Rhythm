/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

/** The engine must reproduce the lab's reference renders (tests/vectors in Rhythm-DJ-Lab). */
class DjMixRendererTest {
    private fun resource(name: String) = requireNotNull(javaClass.getResourceAsStream("/djmix/$name")) { name }.readBytes()

    /** Same generator as tools/make_vectors.py. */
    private fun source(seed: Int, fs: Int, n: Int): FloatPcmSource {
        val x = FloatArray(n * 2)
        var s = seed.toLong()
        for (i in 0 until n) {
            s = (s * 1664525L + 1013904223L) and 0xFFFFFFFFL
            val noise = s / 4294967296.0 * 2 - 1
            val env = max(0.0, 1 - (i % (fs / 2)) / 2000.0)
            val low = 0.3 * sin(2 * PI * (55 + 5 * seed) * i / fs)
            x[2 * i] = (low + 0.2 * sin(2 * PI * (700 + 100 * seed) * i / fs) + 0.4 * env * noise).toFloat()
            x[2 * i + 1] = (low - 0.4 * env * noise).toFloat()
        }
        return FloatPcmSource(x)
    }

    private fun renderAll(plan: DjPlan, chunk: Int): FloatArray {
        val r = DjMixRenderer(plan) { source(it.trackId.substringAfter(':').toInt(), plan.sampleRate, 6 * plan.sampleRate) }
        val out = FloatArray((plan.length * 2).toInt())
        val buf = FloatArray(chunk * 2)
        var at = 0
        while (true) {
            val n = r.render(buf, chunk)
            if (n < 0) break
            buf.copyInto(out, at, 0, n * 2)
            at += n * 2
        }
        assertEquals(out.size, at)
        return out
    }

    private fun check(name: String) {
        val plan = DjPlan.fromJson(String(resource("$name.json")))
        val want = ByteBuffer.wrap(resource("$name.f32")).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val got = renderAll(plan, 480)
        var worst = 0f
        var frame = 0
        while (want.hasRemaining()) {
            for (c in 0..1) worst = max(worst, abs(want.get() - got[frame * 10 + c]))
            frame++
        }
        assertTrue("$name differs from the reference by $worst", worst < 2e-6f)
        assertTrue(got.maxOf { abs(it) } <= 0.8911f)
    }

    @Test fun swapAndFiltersMatchReference() = check("swap_and_filters")
    @Test fun echoReverbAndLoopsMatchReference() = check("echo_reverb_loops")
    @Test fun spinbackAndLimiterMatchReference() = check("spinback_and_limiter")

    @Test fun outputDoesNotDependOnBufferSize() {
        val plan = DjPlan.fromJson(String(resource("echo_reverb_loops.json")))
        assertTrue(renderAll(plan, 7).contentEquals(renderAll(plan, 4096)))
    }

    @Test fun badPlansAreRefused() {
        val good = String(resource("swap_and_filters.json"))
        fun refused(json: String) { assertThrows(IllegalArgumentException::class.java) { DjPlan.fromJson(json) } }
        refused(good.replace("rdj.transition_plan/1", "rdj.transition_plan/2"))
        refused(good.replace("\"blockSize\": 32", "\"blockSize\": 64"))
        refused(good.replace("\"param\": \"low\"", "\"param\": \"wobble\""))
        refused(good.replace("\"stretch\": 1.0", "\"stretch\": 3.0"))
    }

    /** A far seek must sound like having played there: loops, jumps, speed changes, filters, echo, reverb and limiter. */
    @Test fun skippingAheadSoundsLikePlayingThere() {
        val rate = 44_100
        val song = FloatPcmSource(FloatArray(rate * 2 * 60) { (0.5 * kotlin.math.sin((it / 2) * 0.021) + 0.4 * kotlin.math.sin((it / 2) * 0.0071 * (1 + (it / 60_000) % 7))).toFloat() })
        fun lane(p: DeckParam, vararg v: Pair<Double, Double>) = p to Lane(p, v.map { Lane.Point((it.first * rate).toLong(), it.second) })
        val one = DjPlan.DeckSpec(
            "A", "a", echoSamples = 12_000, reverbSeconds = 1.5,
            events = listOf(
                DjPlan.DeckEvent(0, DjPlan.Op.PLAY, 1_000.25), DjPlan.DeckEvent(rate * 7L + 5, DjPlan.Op.LOOP, rate * 6.0, 9_000.5, 11),
                DjPlan.DeckEvent(rate * 15L + 3, DjPlan.Op.JUMP, rate * 30.0), DjPlan.DeckEvent(rate * 34L, DjPlan.Op.STOP),
            ),
            lanes = mapOf(lane(DeckParam.GAIN, 0.0 to 0.9), lane(DeckParam.RATE, 0.0 to 1.0, 10.0 to 1.0, 12.0 to 0.8, 20.0 to 1.1), lane(DeckParam.LOW, 5.0 to 1.0, 25.0 to 0.2), lane(DeckParam.ECHO_SEND, 0.0 to 0.6), lane(DeckParam.REVERB_SEND, 0.0 to 0.4)),
        )
        val two = DjPlan.DeckSpec("B", "b", events = listOf(DjPlan.DeckEvent(rate * 20L + 17, DjPlan.Op.PLAY, 500.0)), lanes = mapOf(lane(DeckParam.GAIN, 20.0 to 0.0, 24.0 to 1.0), lane(DeckParam.HPF, 20.0 to 400.0, 30.0 to 20.0)))
        val plan = DjPlan(rate, rate * 45L, listOf(one, two))
        val whole = FloatArray((plan.length * 2).toInt())
        DjMixRenderer(plan) { song }.render(whole, plan.length.toInt())
        for (at in listOf(5L, rate * 3L, rate * 12L + 333, rate * 22L + 1, rate * 33L, rate * 35L + 9, rate * 44L)) {
            val r = DjMixRenderer(plan) { song }
            r.skipTo(at)
            assertEquals(at, r.position)
            val n = minOf(rate.toLong() / 2, plan.length - at).toInt()
            val part = FloatArray(n * 2)
            assertEquals(n, r.render(part, n))
            var worst = 0f
            for (i in part.indices) worst = maxOf(worst, kotlin.math.abs(part[i] - whole[(at * 2).toInt() + i]))
            assertTrue("at $at differs by $worst", worst < 1e-4f)
        }
    }

    @Test fun seekingKeepsALimiterThatNeverLetsGo() {
        val rate = 48_000
        val song = FloatPcmSource(FloatArray(rate * 2 * 20) { if (it < rate * 2) 1f else 0.3f })
        val plan = DjPlan(rate, rate * 15L, listOf(DjPlan.DeckSpec("A", "a", events = listOf(DjPlan.DeckEvent(0, DjPlan.Op.PLAY)), lanes = mapOf(DeckParam.GAIN to Lane(DeckParam.GAIN, listOf(Lane.Point(0, 1.0)))))), DjPlan.MasterSpec(ceiling = 0.5, release = 0.0))
        val r = DjMixRenderer(plan) { song }
        r.skipTo(rate * 10L)
        val out = FloatArray(200)
        r.render(out, 100)
        assertEquals(0.15f, out[100], 0.001f)
    }

    @Test fun aVeryLowFilterRingsOutInsteadOfBeingCut() {
        val rate = 48_000
        val song = FloatPcmSource(FloatArray(rate * 2 * 4) { 0.8f })
        val plan = DjPlan(rate, rate * 4L, listOf(DjPlan.DeckSpec("A", "a", events = listOf(DjPlan.DeckEvent(0, DjPlan.Op.PLAY), DjPlan.DeckEvent(rate.toLong(), DjPlan.Op.STOP)), lanes = mapOf(DeckParam.GAIN to Lane(DeckParam.GAIN, listOf(Lane.Point(0, 1.0))), DeckParam.LPF to Lane(DeckParam.LPF, listOf(Lane.Point(0, 5.0)))))))
        val out = FloatArray(rate * 8)
        DjMixRenderer(plan) { song }.render(out, rate * 4)
        var jump = 0f
        for (i in rate + 200 until rate * 4) jump = maxOf(jump, abs(out[2 * i] - out[2 * i - 2]))
        assertTrue("jump $jump", jump < 0.001f)
    }
}
