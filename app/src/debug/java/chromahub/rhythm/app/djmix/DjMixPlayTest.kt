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
        val code = try { run(File(args[0])); 0 } catch (e: Throwable) { println("FAILED $e"); e.printStackTrace(System.out); 1 }
        println("done")
        System.out.flush()
        Runtime.getRuntime().halt(code)
    }

    private fun run(dir: File) {
        val plan = DjPlan.fromJson(File(dir, "plan.json").readText())
        val rate = plan.sampleRate
        println("android ${android.os.Build.VERSION.RELEASE}, mix of ${plan.length / rate} s, ${plan.decks.size} songs")
        val songs = HashMap<String, SpooledPcm>()
        for (d in plan.decks) {
            val file = dir.listFiles()!!.first { it.nameWithoutExtension == d.trackId && it.extension != "pcm" }
            val t = System.nanoTime()
            val pcm = MediaCodecStream(ContextWrapper(null), Uri.fromFile(file)).use { s ->
                print("${file.name} ${s.sampleRate} Hz, speed %.4f: ".format(d.stretch))
                requireNotNull(SpooledPcm.prepare(s, rate, d.stretch, File(dir, "${d.id}.pcm"))) { "empty" }
            }
            println("%.1f s of audio ready in %.2f s".format(pcm.frames / rate.toDouble(), (System.nanoTime() - t) * 1e-9))
            songs[d.id] = pcm
        }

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
