/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** Receives stereo frames one by one. An interface of its own, because a Kotlin function type would box every sample. */
fun interface FrameSink { fun push(l: Float, r: Float) }

/** Interleaved PCM handed over in pieces, so a long song is never held in memory. */
interface PcmStream {
    val sampleRate: Int
    val channels: Int

    /** Fills [out] with whole frames; returns frames written, or -1 at the end. */
    fun read(out: FloatArray): Int
}

/**
 * A deck's audio as a file of 24-bit stereo at the plan's rate and the deck's speed, memory-mapped.
 * Loops, jumps and backspins need random access to a song that may be an hour long; the file gives
 * that without holding the song in the heap. Prepared before the song is needed, deleted afterwards.
 *
 * It can be read while it is still being written: whoever asks for a place that is not there yet waits for it.
 */
class SpooledPcm private constructor(private val file: File) : PcmSource, Closeable {
    private val lock = ReentrantLock()
    private val grown = lock.newCondition()
    @Volatile private var map = emptyArray<MappedByteBuffer>()
    /** Frames that can be read. Written after [map], so seeing the one means seeing the other. */
    @Volatile private var ready = 0L
    @Volatile private var whole = false
    private var problem: Throwable? = null

    /** The song's length; without an end for as long as it is not known. */
    override val frames: Long get() = if (whole) ready else ENDLESS

    override fun sample(frame: Long, channel: Int): Double {
        if (frame >= ready && !await(frame)) return 0.0
        val m = map[(frame shr WINDOW_BITS).toInt()]
        val at = (frame and WINDOW_MASK).toInt() * FRAME + channel * 3
        return ((m.getShort(at + 1).toInt() shl 8) or (m.get(at).toInt() and 255)) / 8388608.0
    }

    /** False when the song ends before [frame]. */
    private fun await(frame: Long): Boolean {
        try {
            lock.lockInterruptibly()
            try {
                while (frame >= ready && !whole) {
                    problem?.let { throw IOException("the song could not be read to its end", it) }
                    grown.await()
                }
                return frame < ready
            } finally {
                lock.unlock()
            }
        } catch (e: InterruptedException) {
            throw InterruptedIOException()
        }
    }

    private fun add(window: MappedByteBuffer?, frames: Long, last: Boolean) = lock.withLock {
        if (window != null) map += window.apply { order(ByteOrder.LITTLE_ENDIAN) }
        ready = frames
        if (last) whole = true
        grown.signalAll()
    }

    private fun fail(e: Throwable) = lock.withLock { problem = e; grown.signalAll() }

    /** The mapping itself is released by the garbage collector; the file only has to lose its name. */
    override fun close() { file.delete() }

    companion object {
        private const val FRAME = 6
        private const val WINDOW_BITS = 20 // frames in one mapping: 11 s at 96 kHz, and what has to be there before it can be read
        private const val ENDLESS = Long.MAX_VALUE / 4
        private const val WINDOW_MASK = (1L shl WINDOW_BITS) - 1

        /**
         * Runs [input] through channel mapping, resampling and stretching into [file].
         * @param speed playback speed with the pitch kept; 1.0 is untouched.
         * @param cancelled polled between blocks; a cancelled preparation leaves no file.
         * @param started called once, as soon as the first part can be read; the song goes on growing until this function returns.
         */
        fun prepare(input: PcmStream, outRate: Int, speed: Double, file: File, started: (SpooledPcm) -> Unit = {}, cancelled: () -> Boolean = { false }): SpooledPcm? {
            var done = false
            val pcm = SpooledPcm(file)
            var error: Throwable = IOException("cancelled")
            try {
                RandomAccessFile(file, "rw").use { f ->
                    f.setLength(0)
                    val ch = f.channel
                    val bytes = ByteBuffer.allocateDirect(FRAME * 10_000).order(ByteOrder.LITTLE_ENDIAN)
                    var frames = 0L
                    var mapped = 0L
                    fun flush() { bytes.flip(); while (bytes.hasRemaining()) ch.write(bytes); bytes.clear() }
                    fun map(n: Long, last: Boolean) {
                        pcm.add(if (n > 0) ch.map(FileChannel.MapMode.READ_ONLY, mapped * FRAME, n * FRAME) else null, mapped + n, last)
                        val first = mapped == 0L
                        mapped += n
                        if (first) started(pcm)
                    }
                    val sink = FrameSink { l, r ->
                        put24(bytes, l)
                        put24(bytes, r)
                        frames++
                        if (!bytes.hasRemaining()) flush()
                        if (frames and WINDOW_MASK == 0L) { flush(); map(1L shl WINDOW_BITS, false) }
                    }
                    val stretch = if (abs(speed - 1) < 1e-6) null else WsolaStretch(outRate, speed, sink)
                    val toRate: FrameSink = stretch ?: sink
                    val resample = if (input.sampleRate == outRate) null else SincResampler(input.sampleRate, outRate, toRate)
                    val feed: FrameSink = resample ?: toRate
                    val buf = FloatArray(4096 * input.channels)
                    val c = input.channels
                    while (true) {
                        if (cancelled()) return null
                        val n = input.read(buf)
                        if (n < 0) break
                        for (i in 0 until n) {
                            val l = buf[i * c]
                            feed.push(l, if (c > 1) buf[i * c + 1] else l)
                        }
                    }
                    resample?.finish()
                    stretch?.finish()
                    flush()
                    if (frames == 0L) return null
                    map(frames - mapped, true)
                    done = true
                    return pcm
                }
            } catch (e: Throwable) {
                error = e
                throw e
            } finally {
                if (!done) { pcm.fail(error); file.delete() }
            }
        }

        /** 24-bit songs at their own rate and speed come out as they went in, bit for bit. */
        private fun put24(b: ByteBuffer, x: Float) {
            val v = Math.round(x.toDouble() * 8388608.0).coerceIn(-8388608L, 8388607L).toInt()
            b.putShort(v.toShort()).put((v shr 16).toByte())
        }
    }
}

/** Windowed-sinc sample rate conversion, stereo, streaming, without drift: positions are exact fractions. */
class SincResampler(from: Int, to: Int, private val out: FrameSink) : FrameSink {
    private val g = gcd(from, to)
    private val step = from / g
    private val phases = to / g
    private val cut = min(1.0, to.toDouble() / from) * 0.94
    private val half = (32 / min(1.0, to.toDouble() / from)).toInt()
    private val taps = 2 * half
    private val table = Array(phases) { p -> kernel(p.toDouble() / phases) }
    private val left = FloatArray(taps * 2)
    private val right = FloatArray(taps * 2)
    private var w = 0
    private var have = 0L
    private var pos = 0L
    private var phase = 0

    init { repeat(half - 1) { store(0f, 0f) } }

    private fun kernel(f: Double): FloatArray {
        val k = DoubleArray(taps) { i ->
            val x = i - (half - 1) - f
            val s = if (abs(x) < 1e-9) cut else sin(PI * cut * x) / (PI * x)
            val u = (x + half) / taps
            s * (0.42 - 0.5 * cos(2 * PI * u) + 0.08 * cos(4 * PI * u))
        }
        val sum = k.sum()
        return FloatArray(taps) { (k[it] / sum).toFloat() }
    }

    override fun push(l: Float, r: Float) {
        store(l, r)
        // `pos` is the first sample under the kernel; enough samples have arrived when its last one has
        while (have >= pos + taps) {
            val k = table[phase]
            var a = 0f
            var b = 0f
            var j = ((w - (have - pos).toInt()) % taps + taps) % taps
            for (i in 0 until taps) { a += left[j + i] * k[i]; b += right[j + i] * k[i] }
            out.push(a, b)
            phase += step
            pos += phase / phases
            phase %= phases
        }
    }

    fun finish() = repeat(half) { push(0f, 0f) }

    private fun store(x: Float, y: Float) {
        // written twice, so a kernel's span is always contiguous
        left[w] = x; left[w + taps] = x
        right[w] = y; right[w + taps] = y
        w = (w + 1) % taps
        have++
    }

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}

/**
 * Pitch-preserving stretch by overlap-add with a search for the best-matching splice (WSOLA).
 * Output frame n always comes from around source frame n * speed: the search moves a splice by at most
 * [SEARCH_S], and the error never accumulates, which is what keeps two songs on the beat for minutes.
 * Hits decide where it splices: the position is put right in the gap before a hit, and a hit that has begun
 * is played through, because a splice across it would sound it twice.
 */
class WsolaStretch(rate: Int, private val speed: Double, private val out: FrameSink) : FrameSink {
    private val hop = (rate * HOP_S).toInt()
    private val search = (rate * SEARCH_S).toInt()
    private val lock = (rate * LOCK_S).toInt()
    private val window = FloatArray(2 * hop) { (0.5 - 0.5 * cos(PI * it / hop)).toFloat() }
    private val cap = 1 shl (32 - Integer.numberOfLeadingZeros(8 * hop + 4 * search))
    private val mask = (cap - 1).toLong()
    private val left = FloatArray(cap)
    private val right = FloatArray(cap)
    private val cell = rate / 1000 // hits are looked for in steps of 1 ms
    private val rise = FloatArray(cap / cell + 2)
    private val power = FloatArray(20)
    private var cells = 0L
    private var sum = 0f
    private var before = 0f
    private val tailL = FloatArray(hop)
    private val tailR = FloatArray(hop)
    private var have = 0L
    private var block = 0L
    private var last = 0L
    private var total = -1L
    private var written = 0L

    override fun push(l: Float, r: Float) {
        left[(have and mask).toInt()] = l
        right[(have and mask).toInt()] = r
        have++
        val m = l + r
        sum += (m - before) * (m - before) // the difference favours the click of a hit over the bass under it
        before = m
        if (have % cell == 0L) {
            var mean = 1e-6f * cell
            for (x in power) mean += x / power.size
            rise[(cells % rise.size).toInt()] = sum / mean
            power[(cells % power.size).toInt()] = sum
            cells++
            sum = 0f
        }
        while (ready()) splice()
    }

    fun finish() {
        val real = have
        total = (real / speed).roundToLong()
        while (written < total) push(0f, 0f)
    }

    private fun target() = (block * hop * speed).roundToLong()
    private fun ready() = have >= target() + 3 * hop + search + cell && (total < 0 || written < total)

    private fun splice() {
        val want = target()
        var at = want
        if (block > 0) {
            val natural = last + hop // where the previous piece would simply have continued
            at = best(natural, want)
        }
        for (i in 0 until hop) {
            val j = ((at + i) and mask).toInt()
            val w = if (block == 0L) 1f else window[i] // the song's first hit is not faded in
            emit(tailL[i] + left[j] * w, tailR[i] + right[j] * w)
        }
        for (i in 0 until hop) {
            val j = ((at + hop + i) and mask).toInt()
            val w = window[hop + i]
            tailL[i] = left[j] * w
            tailR[i] = right[j] * w
        }
        last = at
        block++
    }

    /** Splice near [want] whose start looks most like the audio at [natural]: coarse, then fine. */
    private fun best(natural: Long, want: Long): Long {
        if (natural == want) return want
        if (abs(natural - want) <= lock && hit(natural - cell, natural + hop)) return natural
        val pull = if (hit(natural + hop, natural + 2 * hop)) PULL_BEFORE_HIT else PULL
        val aim = want - (AHEAD * hop * (1 - speed)).roundToLong() // playing on drifts, so aim for the middle of the next pieces
        val from = maxOf(want - search, have - cap + 1, 0)
        val to = want + search
        var bestAt = want
        var bestScore = Float.NEGATIVE_INFINITY
        var s = from
        while (s <= to) {
            val c = likeness(natural, s, 8) - cost(s - aim, pull)
            if (c > bestScore) { bestScore = c; bestAt = s }
            s += 4
        }
        val mid = bestAt
        bestScore = Float.NEGATIVE_INFINITY
        for (q in maxOf(from, mid - 4)..minOf(to, mid + 4)) {
            val c = likeness(natural, q, 2) - cost(q - aim, pull)
            if (c > bestScore) { bestScore = c; bestAt = q }
        }
        return bestAt
    }

    private fun cost(off: Long, pull: Float): Float { val x = off.toFloat() / search; return pull * x * x }

    private fun hit(from: Long, to: Long): Boolean {
        for (c in maxOf(0, from / cell)..minOf(cells - 1, to / cell)) if (rise[(c % rise.size).toInt()] > HIT) return true
        return false
    }

    /** 1 when the two pieces are the same, 0 when they have nothing in common. */
    private fun likeness(a: Long, b: Long, step: Int): Float {
        var xy = 0f
        var xx = 1e-9f
        var yy = 1e-9f
        var i = 0
        while (i < hop) {
            val p = ((a + i) and mask).toInt()
            val q = ((b + i) and mask).toInt()
            val x = left[p] + right[p]
            val y = left[q] + right[q]
            xy += x * y
            xx += x * x
            yy += y * y
            i += step
        }
        return xy / sqrt(xx * yy)
    }

    private fun emit(x: Float, y: Float) {
        if (total in 0..written) return
        written++
        out.push(x, y)
    }

    companion object {
        /** Long enough to carry two periods of a 45 Hz sub, short enough not to double a snare. */
        const val HOP_S = 0.024
        const val SEARCH_S = 0.011
        // Tuned on eight songs and confirmed on eight others, see tools/fold_play/stretch_bench.py in the lab.
        private const val AHEAD = 2.0
        private const val LOCK_S = 0.003
        private const val HIT = 3f
        private const val PULL = 2f
        private const val PULL_BEFORE_HIT = 20f
    }
}
