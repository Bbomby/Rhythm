/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import android.content.ContextWrapper
import android.net.Uri
import android.os.Looper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The whole chain on a real phone, AUDIBLE, debug builds only, nothing installed:
 * decode, convert, stretch, mix, play, pause, seek, play to the end, then start again and cancel.
 * The folder holds plan.json and one audio file per deck, named after its track id.
 */
object DjMixPlayTest {
    @JvmStatic
    fun main(args: Array<String>) {
        @Suppress("DEPRECATION") if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        val code = try { run(File(args[0]), args.getOrNull(1)?.toDouble()); 0 } catch (e: Throwable) { println("FAILED $e"); e.printStackTrace(System.out); 1 }
        println("done")
        System.out.flush()
        Runtime.getRuntime().halt(code)
    }

    /** Compares the decoder with the original samples, kept as 24-bit numbers in a .ref file next to the song. */
    private fun exact(file: File): String {
        val want = java.nio.ByteBuffer.wrap(File(file.parentFile, file.nameWithoutExtension + ".ref").readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        return MediaCodecStream(ContextWrapper(null), Uri.fromFile(file)).use { s ->
            val buf = FloatArray(4096 * s.channels)
            var worst = 0.0
            while (want.hasRemaining()) {
                val n = s.read(buf)
                if (n < 0) return@use "no, ends early"
                for (i in 0 until minOf(n * s.channels, want.remaining())) worst = maxOf(worst, Math.abs(buf[i] * 8388608.0 - want.get()))
            }
            if (worst == 0.0) "yes" else "no, off by up to $worst of 8388608"
        }
    }

    /** With [slowFrom], minutes into the mix: the whole mix once, one pause, one seek back, then 13 % slower to the end. */
    private fun run(dir: File, slowFrom: Double?) {
        val plan = DjPlan.fromJson(File(dir, "plan.json").readText())
        val rate = plan.sampleRate
        println("android ${android.os.Build.VERSION.RELEASE}, mix of ${plan.length / rate} s, ${plan.decks.size} songs")
        val songs = HashMap<String, SpooledPcm>()
        for (d in plan.decks) {
            val file = dir.listFiles()!!.first { it.nameWithoutExtension == d.trackId && it.extension !in setOf("pcm", "ref") }
            val t = System.nanoTime()
            val pcm = MediaCodecStream(ContextWrapper(null), Uri.fromFile(file)).use { s ->
                print("${file.name} ${s.sampleRate} Hz, decoder gives ${when (s.encoding) { 4 -> "float"; 2 -> "16 bit"; else -> "encoding ${s.encoding}" }}, first 2 s bit-exact ${exact(file)}, speed %.4f: ".format(d.stretch))
                requireNotNull(SpooledPcm.prepare(s, rate, d.stretch, File(dir, "${d.id}.pcm"))) { "empty" }
            }
            println("%.1f s of audio ready in %.2f s".format(pcm.frames / rate.toDouble(), (System.nanoTime() - t) * 1e-9))
            songs[d.id] = pcm
        }

        val free = dir.usableSpace / 1_000_000
        println("prepared songs take ${songs.values.sumOf { it.frames } * 6 / 1_000_000} MB, $free MB free")

        fun play(label: String, script: (DjMixPlayer, AudioTrackSink, CountDownLatch) -> Unit) {
            val sink = AudioTrackSink(rate)
            val end = CountDownLatch(1)
            var error: Throwable? = null
            val player = DjMixPlayer(plan, { songs.getValue(it.id) }, sink) { error = it; end.countDown() }
            println("$label: ${sink.route}")
            player.start()
            script(player, sink, end)
            println("$label: ended ${end.count == 0L}, error $error, empty ring ${player.underruns}, device ran dry ${sink.deviceUnderruns}, rendered %.0f times real time".format(player.renderedFrames / rate.toDouble() / (player.renderNanos * 1e-9)))
            val closed = CountDownLatch(1)
            player.release { closed.countDown() }
            println("$label: released ${closed.await(3, TimeUnit.SECONDS)}")
        }
        fun at(p: DjMixPlayer) = p.position / rate.toDouble()

        if (slowFrom != null) {
            play("long") { p, sink, end ->
                var n0 = p.renderNanos
                var f0 = p.renderedFrames
                val begun = System.nanoTime()
                fun until(seconds: Double) {
                    var mark = System.nanoTime()
                    var from = at(p)
                    while (at(p) < seconds && end.count > 0) {
                        end.await(100, TimeUnit.MILLISECONDS)
                        val now = System.nanoTime()
                        if (now - mark < 30_000_000_000L) continue
                        val n1 = p.renderNanos
                        val f1 = p.renderedFrames
                        println("  %5.0f s: at %6.1f s, speed %.3f, mixing %.1f times real time, empty ring %d, device ran dry %d".format((now - begun) * 1e-9, at(p), (at(p) - from) / ((now - mark) * 1e-9), (f1 - f0) / rate.toDouble() / maxOf(1e-9, (n1 - n0) * 1e-9), p.underruns, sink.deviceUnderruns))
                        n0 = n1; f0 = f1; mark = now; from = at(p)
                    }
                }
                until(120.0)
                p.pause()
                Thread.sleep(2000)
                p.resume()
                println("  paused 2 s at %.1f s and went on".format(at(p)))
                until(180.0)
                val t = System.nanoTime()
                println("  seek back 10 s accepted ${p.seek(170L * rate)}")
                while (at(p) <= 170.02 && System.nanoTime() - t < 10_000_000_000L) Thread.sleep(2)
                println("  sounding again after %.0f ms".format((System.nanoTime() - t) * 1e-6))
                until(slowFrom * 60)
                sink.setSpeed(0.87f)
                println("  13 %% slower from %.1f s".format(at(p)))
                until(Double.MAX_VALUE)
            }
            songs.values.forEach { it.close() }
            return
        }
        play("main") { p, sink, end ->
            fun watch(seconds: Int) {
                val from = at(p)
                val t = System.nanoTime()
                repeat(seconds) { if (end.await(1, TimeUnit.SECONDS)) return }
                val wall = (System.nanoTime() - t) * 1e-9
                println("  at %6.2f s; moved %.3f s in %.3f s; empty ring %d, device ran dry %d, %s".format(at(p), at(p) - from, wall, p.underruns, sink.deviceUnderruns, sink.route))
            }
            watch(2)
            repeat(4) { watch(8) }
            p.pause()
            Thread.sleep(200)
            val a = at(p)
            Thread.sleep(1500)
            println("  paused at %.3f s, after 1.5 s at %.3f s".format(a, at(p)))
            p.resume()
            watch(5)
            val to = maxOf(0, plan.length - 45L * rate)
            val t = System.nanoTime()
            println("  seek to %.2f s accepted ${p.seek(to)}".format(to / rate.toDouble()))
            while (at(p) <= to / rate.toDouble() + 0.02 && (System.nanoTime() - t) < 10_000_000_000L) Thread.sleep(2)
            println("  sounding again after %.0f ms".format((System.nanoTime() - t) * 1e-6))
            var n = 0
            while (end.count > 0 && n++ < 8) watch(8)
        }
        Thread.sleep(700)
        play("slower") { p, sink, _ ->
            sink.setSpeed(0.87f)
            Thread.sleep(1000)
            val from = at(p)
            val t = System.nanoTime()
            Thread.sleep(11_000)
            val wall = (System.nanoTime() - t) * 1e-9
            println("  speed asked 0.870, measured %.3f; empty ring %d, device ran dry %d".format((at(p) - from) / wall, p.underruns, sink.deviceUnderruns))
        }
        Thread.sleep(700)
        play("cancel") { p, _, end ->
            Thread.sleep(4000)
            val t = System.nanoTime()
            p.cancel()
            val ok = end.await(3, TimeUnit.SECONDS)
            println("  cancelled $ok, silent after %.0f ms".format((System.nanoTime() - t) * 1e-6))
        }
        songs.values.forEach { it.close() }
    }
}
