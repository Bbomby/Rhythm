/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import java.io.File
import kotlin.math.sin

/**
 * Speed of the mixing engine on a real phone, debug builds only. Runs from a shell without installing
 * anything and makes no sound:
 *   CLASSPATH=/data/local/tmp/djmix/bench.jar app_process /data/local/tmp/djmix chromahub.rhythm.app.djmix.DjMixBench /data/local/tmp/djmix 300
 */
object DjMixBench {
    private const val RATE = 48_000

    private class Noise(override val sampleRate: Int, private val frames: Int) : PcmStream {
        override val channels = 2
        private var at = 0
        private var s = 1L
        override fun read(out: FloatArray): Int {
            if (at >= frames) return -1
            val n = minOf(out.size / 2, frames - at)
            for (i in 0 until n) {
                s = (s * 1664525L + 1013904223L) and 0xFFFFFFFFL
                val v = (0.4 * sin((at + i) * 0.008) + 0.2 * (s / 2147483648.0 - 1)).toFloat()
                out[2 * i] = v; out[2 * i + 1] = -v * 0.7f
            }
            at += n
            return n
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(args.getOrElse(0) { "." })
        val soak = args.getOrElse(1) { "60" }.toInt()
        val seconds = 60
        fun time(f: () -> Unit): Double { val t = System.nanoTime(); f(); return (System.nanoTime() - t) * 1e-9 }
        val files = ArrayList<SpooledPcm>()
        val plain = time { files += SpooledPcm.prepare(Noise(RATE, RATE * seconds), RATE, 1.0, File(dir, "a.pcm"))!! }
        val rate = time { files += SpooledPcm.prepare(Noise(44_100, 44_100 * seconds), RATE, 1.0, File(dir, "b.pcm"))!! }
        val both = time { files += SpooledPcm.prepare(Noise(44_100, 44_100 * seconds), RATE, 1.04, File(dir, "c.pcm"))!! }
        println("prepare, times faster than real time: copy %.0f, 44.1>48 kHz %.0f, 44.1>48 kHz and stretch %.0f".format(seconds / plain, seconds / rate, seconds / both))
        fun lane(p: DeckParam, a: Double, b: Double) = p to Lane(p, listOf(Lane.Point(0, a), Lane.Point(RATE * 50L, b)))
        val heavy = mapOf(lane(DeckParam.GAIN, 0.5, 0.6), lane(DeckParam.LOW, 1.0, 0.0), lane(DeckParam.MID, 1.0, 0.5), lane(DeckParam.HIGH, 0.5, 1.0), lane(DeckParam.HPF, 20.0, 900.0), lane(DeckParam.LPF, 18_000.0, 900.0), lane(DeckParam.ECHO_SEND, 0.0, 0.8), lane(DeckParam.REVERB_SEND, 0.0, 0.8))
        val light = mapOf(lane(DeckParam.GAIN, 0.5, 0.6), lane(DeckParam.LOW, 1.0, 0.0))
        val events = listOf(DjPlan.DeckEvent(0, DjPlan.Op.PLAY), DjPlan.DeckEvent(RATE.toLong(), DjPlan.Op.LOOP, RATE * 0.5, RATE * 0.4))
        for ((name, decks, lanes) in listOf(Triple("1 deck, level and bass", 1, light), Triple("2 decks, level and bass", 2, light), Triple("3 decks, every effect", 3, heavy))) {
            val plan = DjPlan(RATE, RATE * 50L, List(decks) { DjPlan.DeckSpec("$it", "$it", echoSamples = 15_000, events = events, lanes = lanes) })
            val r = DjMixRenderer(plan) { files[it.id.toInt()] }
            val out = FloatArray(1024)
            var worst = 0L
            var n = 0
            val t = time { while (true) { val s = System.nanoTime(); if (r.render(out, 512) < 0) break; if (n++ > 200) worst = maxOf(worst, System.nanoTime() - s) } }
            println("$name: %.1f times faster than real time, slowest 10.7 ms block took %.2f ms".format(50 / t, worst / 1e6))
        }
        val far = DjPlan(RATE, RATE * 3600L, List(3) { DjPlan.DeckSpec("$it", "$it", echoSamples = 15_000, events = events, lanes = heavy) })
        println("seek to 59:00 with 3 decks running from the start: %.2f s".format(time { DjMixRenderer(far) { files[it.id.toInt()] }.skipTo(RATE * 3540L) }))
        // sustained load: does it slow down as the phone warms up?
        val plan = DjPlan(RATE, RATE * 3600L, List(3) { DjPlan.DeckSpec("$it", "$it", echoSamples = 15_000, events = events, lanes = heavy) })
        val r = DjMixRenderer(plan) { files[it.id.toInt()] }
        val out = FloatArray(1024)
        val from = System.nanoTime()
        while ((System.nanoTime() - from) * 1e-9 < soak) {
            var frames = 0L
            val t = System.nanoTime()
            while (System.nanoTime() - t < 10_000_000_000L) { if (r.position > RATE * 3590L) r.skipTo(0); frames += r.render(out, 512).coerceAtLeast(1) }
            println("soak %4.0f s: %.1f times real time".format((System.nanoTime() - from) * 1e-9, frames.toDouble() / RATE / ((System.nanoTime() - t) * 1e-9)))
        }
        files.forEach { it.close() }
    }
}
