/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import java.util.concurrent.atomic.AtomicBoolean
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
    /** No more data for now: whatever was written must still be heard, however little it is. May be called repeatedly. */
    fun finish()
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
    /** Called once from a worker thread: when the mix has been heard or cancelled, or with what went wrong. */
    private val onEnded: (Throwable?) -> Unit = {},
) {
    private val size = 1 shl (32 - Integer.numberOfLeadingZeros(maxOf((plan.sampleRate * aheadSeconds).toInt(), 4 * BLOCK)))
    private val ring = FloatArray(size * 2)
    private val written = AtomicLong()
    private val taken = AtomicLong()

    @Volatile private var running = true
    @Volatile private var playing = false
    @Volatile private var cancelled = false
    private val released = AtomicBoolean()

    /** Guards the decisions that must not interleave: play or pause with a flush, a new seek with the end. Never held while rendering. */
    private val gate = Any()
    private var over = false

    /** Newest seek request, or -1. Taken atomically, so a request made while another is being rendered is never lost. */
    private val wanted = AtomicLong(-1)
    @Volatile private var seeking = false
    @Volatile private var flushRequest = false
    @Volatile private var base = 0L
    @Volatile private var endAt = Long.MAX_VALUE

    /** Times the output wanted audio and the ring was empty although the mix was not over. */
    @Volatile var underruns = 0
        private set
    @Volatile var renderNanos = 0L
        private set
    @Volatile var renderedFrames = 0L
        private set

    /** Mix position being heard, in frames; during a seek, where it is going. */
    val position: Long
        get() {
            val w = wanted.get()
            return if (w >= 0) w else if (seeking) base else minOf(plan.length, base + sink.heard())
        }

    private val renderThread = Thread(::renderLoop, "dj-mix-render").apply { priority = Thread.NORM_PRIORITY + 2 }
    private val outputThread = Thread(::outputLoop, "dj-mix-output").apply { priority = Thread.MAX_PRIORITY }

    fun start() = synchronized(gate) { playing = true; sink.play(); renderThread.start(); outputThread.start() }
    fun pause() = synchronized(gate) { if (!over) { playing = false; sink.pause() } }
    fun resume() = synchronized(gate) { if (!over) { sink.play(); playing = true; LockSupport.unpark(outputThread) } }

    /** Returns false when the mix is already over; a true answer means it will play from [frame]. */
    fun seek(frame: Long): Boolean = synchronized(gate) {
        if (over || cancelled) return false
        wanted.set(frame.coerceIn(0, plan.length - 1))
        LockSupport.unpark(renderThread)
        true
    }

    /** Ends the mix with a short fade from what is already rendered, for handing back to normal playback. */
    fun cancel() { cancelled = true; LockSupport.unpark(outputThread) }

    /**
     * Stops both threads, then releases the sink and runs [then], where the songs can be closed.
     * If a thread is stuck in the device, that happens when it comes back: never while it still uses them.
     */
    fun release(then: () -> Unit = {}) {
        if (!released.compareAndSet(false, true)) return
        synchronized(gate) { over = true }
        running = false
        LockSupport.unpark(renderThread)
        LockSupport.unpark(outputThread)
        val others = listOf(renderThread, outputThread).filter { it !== Thread.currentThread() }
        others.forEach { it.join(1_000) }
        val finish = { sink.release(); then() }
        if (others.none { it.isAlive }) finish()
        else Thread({ others.forEach { it.join() }; finish() }, "dj-mix-release").start()
    }

    /** The one way out for a mix that was not released: stops both threads and tells the owner, once. */
    private fun end(error: Throwable?, unlessSeeking: Boolean = false): Boolean {
        synchronized(gate) {
            if (over) return true
            if (unlessSeeking && (seeking || wanted.get() >= 0)) return false
            over = true
        }
        running = false
        LockSupport.unpark(renderThread)
        LockSupport.unpark(outputThread)
        onEnded(error)
        return true
    }

    private fun renderLoop() { try { render() } catch (e: Throwable) { end(e) } }
    private fun outputLoop() { try { output() } catch (e: Throwable) { end(e) } }

    private fun render() {
        var renderer = DjMixRenderer(plan, sources)
        val block = FloatArray(BLOCK * 2)
        while (running) {
            if (wanted.get() >= 0) {
                seeking = true // before taking the request, so the output thread sees one or the other
                val to = wanted.getAndSet(-1)
                base = to
                flushRequest = true
                LockSupport.unpark(outputThread)
                while (running && flushRequest) LockSupport.parkNanos(500_000)
                if (!running) return
                renderer = DjMixRenderer(plan, sources)
                renderer.skipTo(to) { !running || cancelled || wanted.get() >= 0 }
                if (!running || cancelled) return
                if (wanted.get() >= 0) continue
                written.set(0)
                taken.set(0)
                endAt = Long.MAX_VALUE
                seeking = false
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

    private fun output() {
        val chunk = FloatArray(BLOCK * 2)
        var primed = false
        var fade = Long.MAX_VALUE // ring position where a cancelled mix starts to fade
        while (running) {
            if (flushRequest) {
                synchronized(gate) { sink.flush(); if (playing) sink.play() }
                primed = false
                flushRequest = false
                LockSupport.unpark(renderThread)
                continue
            }
            // nothing is sounding, or it is about to be thrown away: there is nothing to fade
            if (cancelled && (!playing || seeking || wanted.get() >= 0)) { sink.flush(); break }
            if (!playing || seeking || wanted.get() >= 0) { LockSupport.parkNanos(2_000_000); continue }
            val at = taken.get()
            if (cancelled && fade == Long.MAX_VALUE) fade = at
            if (at >= endAt || (fade != Long.MAX_VALUE && at >= fade + FADE)) {
                // everything is handed over; the mix is over when it has been heard
                if (sink.heard() >= at) {
                    if (end(null, unlessSeeking = !cancelled)) return
                    continue
                }
                sink.finish()
                LockSupport.parkNanos(2_000_000)
                continue
            }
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
        if (running) end(null)
    }

    companion object {
        const val BLOCK = 512
        const val FADE = 8192
    }
}
