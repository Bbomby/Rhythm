/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import java.io.Closeable
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

/**
 * The sound of a whole set, computed as it is asked for. Songs are decoded shortly before they are needed and
 * their temporary files are deleted once they have left the mix.
 *
 * @param open opens the song of deck number n from its start.
 */
class DjSetAudio(private val plan: DjPlan, private val dir: File, private val open: (Int) -> PcmStream) : Closeable {
    private val names = AtomicInteger()
    private val worker = Executors.newFixedThreadPool(2) { Thread(it, "dj-set-decode").apply { priority = Thread.NORM_PRIORITY - 1 } }
    @Volatile private var closed = false
    private var renderer: DjMixRenderer? = null
    private val decks = plan.decks.mapIndexed { i, d -> Deck(i, d) }

    private inner class Deck(val i: Int, val spec: DjPlan.DeckSpec) : PcmSource {
        val from = spec.events.first().at
        val to = spec.events.last().let { if (it.op == DjPlan.Op.STOP) it.at + plan.sampleRate else Long.MAX_VALUE }
        private var job: Future<SpooledPcm?>? = null
        /** The song as soon as its beginning can be read; null when it cannot be. */
        private var first = CompletableFuture<SpooledPcm?>()
        private var pcm: SpooledPcm? = null
        @Volatile private var wanted = false

        fun prepare() {
            if (job != null) return
            wanted = true
            val begun = CompletableFuture<SpooledPcm?>()
            first = begun
            val file = File(dir, "deck$i-${names.incrementAndGet()}.pcm")
            job = worker.submit<SpooledPcm?> {
                try {
                    val s = open(i)
                    try {
                        SpooledPcm.prepare(s, plan.sampleRate, spec.stretch, file, { begun.complete(it) }) { closed || !wanted }.also { begun.complete(it) }
                    } finally {
                        (s as? Closeable)?.close()
                    }
                } catch (e: Throwable) {
                    begun.completeExceptionally(e)
                    throw e
                }
            }
        }

        fun drop() {
            wanted = false
            val j = job ?: return
            job = null
            pcm = null
            // the job may still be running; whoever finishes last removes the file
            if (!closed) worker.execute { runCatching { j.get()?.close() } } else runCatching { if (j.isDone) j.get()?.close() }
        }

        private fun ready(): SpooledPcm? {
            pcm?.let { return it }
            prepare()
            return try {
                (first.get() ?: throw java.io.IOException("song ${spec.trackId} could not be read")).also { pcm = it }
            } catch (e: InterruptedException) {
                throw InterruptedIOException()
            } catch (e: ExecutionException) {
                throw java.io.IOException("song ${spec.trackId} could not be read", e.cause)
            }
        }

        override val frames: Long get() = (pcm ?: ready()!!).frames
        override fun sample(frame: Long, channel: Int): Double = (pcm ?: ready()!!).sample(frame, channel)
    }

    /**
     * Writes [n] interleaved stereo frames of the set from frame [at]; returns how many, less only at its end.
     * Going on where the last call stopped is cheap; anywhere else starts the mixer anew at that place.
     */
    @Synchronized
    fun read(at: Long, out: FloatArray, n: Int): Int {
        if (closed) throw java.io.IOException("this set is closed")
        if (at >= plan.length) return 0
        for (d in decks) {
            if (at + n > d.from - plan.sampleRate * AHEAD_S && at < d.to) d.prepare() else d.drop()
        }
        try {
            val r = renderer?.takeIf { it.position == at } ?: DjMixRenderer(plan) { s -> decks.first { it.spec === s } }.also { it.skipTo(at); renderer = it }
            return r.render(out, n).coerceAtLeast(0)
        } catch (e: Throwable) {
            // interrupted or failed halfway through a block: its state is of no use any more
            renderer = null
            throw e
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        renderer = null
        decks.forEach { it.drop() }
        worker.shutdown()
        Thread {
            worker.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }.start()
    }

    companion object {
        /** A song is decoded this long before it comes in. */
        private const val AHEAD_S = 40L
    }
}

/** One song's stretch of a set as a 24-bit stereo WAV file, which is what Rhythm's player is given to play. */
class DjSetWav(private val rate: Int, private val from: Long, frames: Long, private val source: (Long, FloatArray, Int) -> Int) {
    private val frames = minOf(frames, MAX_FRAMES)
    val size: Long get() = HEADER + frames * FRAME
    private val header: ByteArray = run {
        val b = java.nio.ByteBuffer.allocate(HEADER).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val data = this.frames * FRAME
        b.put("RIFF".toByteArray()).putInt((data + HEADER - 8).toInt()).put("WAVEfmt ".toByteArray()).putInt(16)
        b.putShort(1).putShort(2).putInt(rate).putInt(rate * FRAME).putShort(FRAME.toShort()).putShort(24)
        b.put("data".toByteArray()).putInt(data.toInt())
        b.array()
    }
    private val pcm = FloatArray(CHUNK * 2)
    private val bytes = ByteArray(CHUNK * FRAME)
    private var chunkAt = -1L
    private var chunkSize = 0

    /** Copies up to [n] bytes from position [at] of the file; -1 at its end. */
    fun read(at: Long, out: ByteArray, offset: Int, n: Int): Int {
        if (at >= size) return -1
        if (at < HEADER) {
            val m = minOf(n, HEADER - at.toInt())
            System.arraycopy(header, at.toInt(), out, offset, m)
            return m
        }
        val p = at - HEADER
        if (chunkAt < 0 || p < chunkAt || p >= chunkAt + chunkSize) {
            val frame = p / FRAME
            val want = minOf(CHUNK.toLong(), frames - frame).toInt()
            chunkAt = -1
            val got = source(from + frame, pcm, want)
            if (got <= 0) return -1
            for (i in 0 until got * 2) {
                val v = Math.round(pcm[i].toDouble() * 8388608.0).coerceIn(-8388608L, 8388607L).toInt()
                bytes[3 * i] = v.toByte()
                bytes[3 * i + 1] = (v shr 8).toByte()
                bytes[3 * i + 2] = (v shr 16).toByte()
            }
            chunkAt = frame * FRAME
            chunkSize = got * FRAME
        }
        val o = (p - chunkAt).toInt()
        val m = minOf(n, chunkSize - o)
        System.arraycopy(bytes, o, out, offset, m)
        return m
    }

    private companion object {
        const val HEADER = 44
        const val FRAME = 6
        const val CHUNK = 2048
        const val MAX_FRAMES = (Int.MAX_VALUE.toLong() - HEADER) / FRAME
    }
}
