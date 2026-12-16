/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.Volatile

/** Where finished audio goes. The Android one wraps an AudioTrack; tests use a fake with its own clock. */
interface PcmSink {
    /** Frames the sink will take right now without blocking. */
    fun writable(): Int
    fun write(data: FloatArray, frames: Int): Int
    fun play()
    fun pause()
    /** Drops audio that was written but not heard yet. */
    fun flush()
    /** Frames actually heard since the last flush. */
    fun heard(): Long
    fun release()
}

/**
 * Plays a [DjPlan]: one thread renders ahead into a ring, another moves the ring into the sink.
 * The mix is one stream on one clock, so the songs in it cannot drift apart whatever the device does.
 * Neither thread allocates while playing, and the output side never waits for the renderer.
 */
class DjMixPlayer(
    private val plan: DjPlan,
    private val sources: (DjPlan.DeckSpec) -> PcmSource,
    private val sink: PcmSink,
    aheadSeconds: Double = 2.0,
    private val onEnded: () -> Unit = {},
) {
    private val size = 1 shl (32 - Integer.numberOfLeadingZeros((plan.sampleRate * aheadSeconds).toInt()))
    private val ring = FloatArray(size * 2)
    private val written = AtomicLong()
    private val taken = AtomicLong()

    @Volatile private var running = true
    @Volatile private var playing = false
    @Volatile private var seekTo = -1L
    @Volatile private var base = 0L
    @Volatile private var endAt = Long.MAX_VALUE
    @Volatile private var fadeFrom = Long.MAX_VALUE

    /** Times the output wanted audio and the ring was empty although the mix was not over. */
    @Volatile var underruns = 0
        private set
    @Volatile var renderNanos = 0L
        private set
    @Volatile var renderedFrames = 0L
        private set

    /** Mix position being heard, in frames. */
    val position: Long get() = minOf(plan.length, base + sink.heard())

    private val renderThread = Thread(::renderLoop, "dj-mix-render").apply { priority = Thread.NORM_PRIORITY + 2 }
    private val outputThread = Thread(::outputLoop, "dj-mix-output").apply { priority = Thread.MAX_PRIORITY }

    fun start() { playing = true; sink.play(); renderThread.start(); outputThread.start() }
    fun pause() { playing = false; sink.pause() }
    fun resume() { sink.play(); playing = true; LockSupport.unpark(outputThread) }
    fun seek(frame: Long) { seekTo = frame.coerceIn(0, plan.length - 1); LockSupport.unpark(renderThread) }

    /** Ends the mix with a short fade from what is already rendered, for handing back to normal playback. */
    fun cancel() { if (fadeFrom == Long.MAX_VALUE) fadeFrom = taken.get() }
    fun release() {
        running = false
        LockSupport.unpark(renderThread); LockSupport.unpark(outputThread)
        if (Thread.currentThread() !== renderThread && renderThread.isAlive) renderThread.join(2_000)
        if (Thread.currentThread() !== outputThread && outputThread.isAlive) outputThread.join(2_000)
        sink.release()
    }

    @Volatile private var flushRequest = false

    private fun renderLoop() {
        var renderer = DjMixRenderer(plan, sources)
        val block = FloatArray(BLOCK * 2)
        while (running) {
            val to = seekTo
            if (to >= 0) {
                // a plan's filters, echoes and loops depend on what came before, so a seek renders forward from the start of the decks sounding there
                flushRequest = true
                while (running && flushRequest) LockSupport.parkNanos(500_000)
                renderer = DjMixRenderer(plan, sources)
                renderer.skipTo(to)
                base = to
                written.set(0); taken.set(0); endAt = Long.MAX_VALUE
                seekTo = -1
            }
            if (endAt != Long.MAX_VALUE || size - (written.get() - taken.get()) < BLOCK) { LockSupport.parkNanos(2_000_000); continue }
            val t = System.nanoTime()
            val n = renderer.render(block, BLOCK)
            renderNanos += System.nanoTime() - t
            if (n < 0) { endAt = written.get(); continue }
            renderedFrames += n
            var w = (written.get() and (size - 1L)).toInt()
            for (i in 0 until n) { ring[2 * w] = block[2 * i]; ring[2 * w + 1] = block[2 * i + 1]; w = (w + 1) and (size - 1) }
            written.addAndGet(n.toLong())
        }
    }

    private fun outputLoop() {
        val chunk = FloatArray(BLOCK * 2)
        var primed = false
        while (running) {
            if (flushRequest) { sink.flush(); if (playing) sink.play(); primed = false; flushRequest = false; LockSupport.unpark(renderThread); LockSupport.parkNanos(1_000_000); continue }
            if (!playing || seekTo >= 0) { LockSupport.parkNanos(5_000_000); continue }
            val at = taken.get()
            val fade = fadeFrom
            if (at >= endAt || (fade != Long.MAX_VALUE && at >= fade + FADE)) { running = false; onEnded(); return }
            val ready = minOf(written.get() - at, sink.writable().toLong(), BLOCK.toLong()).toInt()
            if (ready <= 0) {
                if (written.get() == at && primed && sink.writable() > 0 && endAt == Long.MAX_VALUE) underruns++
                LockSupport.parkNanos(1_000_000)
                continue
            }
            primed = true
            var r = (at and (size - 1L)).toInt()
            for (i in 0 until ready) {
                val g = if (fade == Long.MAX_VALUE) 1f else (1f - (at + i - fade).toFloat() / FADE).coerceIn(0f, 1f)
                chunk[2 * i] = ring[2 * r] * g
                chunk[2 * i + 1] = ring[2 * r + 1] * g
                r = (r + 1) and (size - 1)
            }
            val n = sink.write(chunk, ready)
            if (n > 0) taken.addAndGet(n.toLong())
        }
    }

    companion object {
        const val BLOCK = 512
        const val FADE = 8192
    }
}
