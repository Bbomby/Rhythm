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
}
