/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Random-access stereo PCM, already at the plan's sample rate and the deck's speed. */
interface PcmSource {
    val frames: Long
    fun sample(frame: Long, channel: Int): Double
}

class FloatPcmSource(private val interleaved: FloatArray) : PcmSource {
    override val frames: Long = (interleaved.size / 2).toLong()
    override fun sample(frame: Long, channel: Int): Double = interleaved[(frame * 2 + channel).toInt()].toDouble()
}

/**
 * One deck: transport, isolator, filters, echo, reverb and gain, in that order. A port of the lab's
 * reference engine (rdj/dsp/engine.py), checked against its output sample by sample.
 *
 * [addBlock] never allocates or locks. Lanes are evaluated at block edges and interpolated inside.
 */
class DeckProcessor(plan: DjPlan, private val spec: DjPlan.DeckSpec, private val src: PcmSource) {
    companion object {
        const val BLOCK = 32
        /** Frames of crossfade at a jump, loop seam, start or stop: 2.9 ms at any sample rate. */
        fun declick(rate: Int): Int = max(1, Math.rint(128.0 * rate / 44100).toInt())
        /** What a one-pole filter keeps per frame, for the same sound at any rate; [keep] is its value at 44.1 kHz. */
        private fun perFrame(keep: Double, rate: Int) = keep.pow(44100.0 / rate)
        private const val LOW_HZ = 200.0
        private const val HIGH_HZ = 2_500.0
        private const val ECHO_DAMP = 0.55
        private const val REVERB_DAMP = 0.2
        private val COMB = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
        private val ALLPASS = intArrayOf(556, 441, 341, 225)
        private const val STEREO_SPREAD = 23
    }

    private val fs = plan.sampleRate
    private val lanes = arrayOfNulls<Lane>(DeckParam.entries.size).also { a -> spec.lanes.forEach { (p, l) -> a[p.ordinal] = l } }
    private val from = DoubleArray(DeckParam.entries.size) { DeckParam.entries[it].default }
    private val to = DoubleArray(DeckParam.entries.size) { DeckParam.entries[it].default }
    private val x = DoubleArray(BLOCK * 2)
    private val pre = DoubleArray(BLOCK * 2)

    /** First output frame at which this deck can sound; blocks before it are skipped. */
    internal val firstAt = spec.events.first().at
    private var started = false

    // transport
    private var ev = 0
    private var on = false
    private var pos = 0.0
    private var ghostOn = false
    private var ghost = 0.0
    private val declick = declick(fs)
    private var fade = declick
    private var looping = false
    private var loopStart = 0.0
    private var loopLen = 0.0
    private var loopLeft = 0

    // isolator
    private val useIso = has(DeckParam.LOW) || has(DeckParam.MID) || has(DeckParam.HIGH)
    private val lp1 = DoubleArray(3)
    private val hp1 = DoubleArray(3)
    private val a1 = DoubleArray(2)
    private val lp2 = DoubleArray(3)
    private val hp2 = DoubleArray(3)
    private val a2 = DoubleArray(2)
    private val iso = Array(2) { DoubleArray(24) }

    // filters
    private val hpState = Array(2) { DoubleArray(4) }
    private val lpState = Array(2) { DoubleArray(4) }

    // echo
    private val useEcho = has(DeckParam.ECHO_SEND) || has(DeckParam.DRY)
    private val echo = if (useEcho) DoubleArray(max(1, spec.echoSamples) * 2) else DoubleArray(0)
    private var echoPos = 0
    private val echoLp = DoubleArray(2)
    private val echoDamp = 1 - perFrame(1 - ECHO_DAMP, fs)

    // reverb
    private val useReverb = has(DeckParam.REVERB_SEND)
    private val combLen = Array(2) { c -> IntArray(8) { ((COMB[it] + c * STEREO_SPREAD) * (fs / 44100.0)).roundToEven() } }
    private val allLen = Array(2) { c -> IntArray(4) { ((ALLPASS[it] + c * STEREO_SPREAD) * (fs / 44100.0)).roundToEven() } }
    private val combGain = DoubleArray(8) { 10.0.pow(-3.0 * combLen[0][it] / (fs * spec.reverbSeconds)) }
    private val comb = Array(2) { c -> Array(8) { DoubleArray(if (useReverb) combLen[c][it] else 0) } }
    private val combPos = Array(2) { IntArray(8) }
    private val combKeep = perFrame(REVERB_DAMP, fs)
    private val combLp = Array(2) { DoubleArray(8) }
    private val all = Array(2) { c -> Array(4) { DoubleArray(if (useReverb) allLen[c][it] else 0) } }
    private val allPos = Array(2) { IntArray(4) }

    init {
        if (useIso) {
            tune(LOW_HZ, lp1, hp1, a1)
            tune(min(HIGH_HZ, 0.4 * fs), lp2, hp2, a2)
        }
    }

    /** Frames the filters, echo and reverb need to fall by 140 dB after their input stops. */
    val tailFrames: Long
        get() {
            val repeats = if (useEcho) kotlin.math.ceil(kotlin.math.ln(1e-7) / kotlin.math.ln(max(spec.echoFeedback, 0.05))) + 1 else 0.0
            val room = if (useReverb) spec.reverbSeconds * fs * 140 / 60 else 0.0
            // the isolator and the sweep filters ring too, longer the lower they are set: about a second at 5 Hz
            val lowest = listOfNotNull(if (useIso) LOW_HZ else null, lanes[DeckParam.HPF.ordinal]?.lowest, lanes[DeckParam.LPF.ordinal]?.lowest).minOrNull()
            val filters = if (lowest == null) 0.0 else 26 / (PI * sqrt(2.0) * max(5.0, lowest)) * fs
            return (max(repeats * spec.echoSamples, room) + filters).toLong()
        }

    private fun has(p: DeckParam) = lanes[p.ordinal] != null

    /** Python's round(): halves go to the even neighbour. */
    private fun Double.roundToEven() = Math.rint(this).toInt()

    /** Adds [BLOCK] frames starting at output frame [t] (a multiple of [BLOCK]) to [mix]. */
    fun addBlock(t: Long, mix: DoubleArray) {
        if (!started) {
            if (t + BLOCK <= firstAt) return
            started = true
        }
        for (p in from.indices) {
            val l = lanes[p] ?: continue
            from[p] = l.at(t)
            to[p] = l.at(t + BLOCK)
        }
        transport(t)
        if (useIso) isolate()
        if (has(DeckParam.HPF)) filter(hpState, from[DeckParam.HPF.ordinal], high = true)
        if (has(DeckParam.LPF)) filter(lpState, from[DeckParam.LPF.ordinal], high = false)
        if (useReverb) System.arraycopy(x, 0, pre, 0, x.size)
        if (useEcho) echo()
        if (useReverb) reverb()
        val g0 = from[DeckParam.GAIN.ordinal]
        val g1 = to[DeckParam.GAIN.ordinal]
        for (i in 0 until BLOCK) {
            val g = (g0 + (g1 - g0) * i / BLOCK) * spec.trim
            mix[2 * i] += x[2 * i] * g
            mix[2 * i + 1] += x[2 * i + 1] * g
        }
    }

    private fun read(p: Double, c: Int): Double {
        if (silent) return 0.0
        val base = floor(p)
        val f = p - base
        val i = base.toLong()
        val n = src.frames
        if (i < 1 || i + 2 >= n) return if (i in 0 until n) src.sample(i, c) else 0.0
        val b = src.sample(i, c)
        if (f == 0.0) return b
        val a = src.sample(i - 1, c)
        val d = src.sample(i + 1, c)
        val e = src.sample(i + 2, c)
        val c1 = 0.5 * (d - a)
        val c2 = a - 2.5 * b + 2.0 * d - 0.5 * e
        val c3 = 0.5 * (e - a) + 1.5 * (b - d)
        return ((c3 * f + c2) * f + c1) * f + b
    }

    /** Keeps the transport in step over one block without making sound: where the song is, loops and jumps included. */
    fun passBlock(t: Long) {
        if (!started) {
            if (t + BLOCK <= firstAt) return
            started = true
        }
        val rate = lanes[DeckParam.RATE.ordinal]
        val quiet = ev >= spec.events.size || spec.events[ev].at >= t + BLOCK
        if (rate == null && quiet && !looping && fade >= declick) {
            if (on) pos += BLOCK
            return
        }
        if (rate != null) {
            from[DeckParam.RATE.ordinal] = rate.at(t)
            to[DeckParam.RATE.ordinal] = rate.at(t + BLOCK)
        }
        silent = true
        transport(t)
        silent = false
    }
    private var silent = false

    private fun transport(t: Long) {
        val r0 = from[DeckParam.RATE.ordinal]
        val r1 = to[DeckParam.RATE.ordinal]
        for (i in 0 until BLOCK) {
            while (ev < spec.events.size && spec.events[ev].at <= t + i) apply(spec.events[ev++])
            val r = r0 + (r1 - r0) * (i.toDouble() / BLOCK)
            if (on && looping && pos >= loopStart + loopLen) {
                if (loopLeft != 0) {
                    ghostOn = true
                    ghost = pos
                    fade = 0
                    pos -= loopLen
                    if (loopLeft > 0) loopLeft--
                } else {
                    looping = false
                }
            }
            if (fade < declick) {
                val w = (fade + 1).toDouble() / declick
                for (c in 0..1) {
                    var v = if (on) read(pos, c) * w else 0.0
                    if (ghostOn) v += read(ghost, c) * (1 - w)
                    x[2 * i + c] = v
                }
                ghost += r
                fade++
                if (fade >= declick) ghostOn = false
            } else if (on) {
                x[2 * i] = read(pos, 0)
                x[2 * i + 1] = read(pos, 1)
            } else {
                x[2 * i] = 0.0
                x[2 * i + 1] = 0.0
            }
            if (on) pos += r
        }
    }

    private fun apply(e: DjPlan.DeckEvent) {
        when (e.op) {
            DjPlan.Op.STOP, DjPlan.Op.PLAY, DjPlan.Op.JUMP -> {
                ghostOn = on
                ghost = pos
                fade = 0
                on = e.op != DjPlan.Op.STOP
                if (on) pos = e.src / spec.stretch
                looping = false
            }
            DjPlan.Op.LOOP -> {
                looping = true
                loopStart = e.src / spec.stretch
                loopLen = e.length / spec.stretch
                loopLeft = e.repeats
            }
            DjPlan.Op.RELEASE -> looping = false
        }
    }

    private fun tune(hz: Double, lp: DoubleArray, hp: DoubleArray, a: DoubleArray) {
        val w = 2 * PI * hz / fs
        val cs = cos(w)
        val al = sin(w) / sqrt(2.0)
        val a0 = 1 + al
        lp[0] = (1 - cs) / 2 / a0; lp[1] = (1 - cs) / a0; lp[2] = lp[0]
        hp[0] = (1 + cs) / 2 / a0; hp[1] = -(1 + cs) / a0; hp[2] = hp[0]
        a[0] = -2 * cs / a0; a[1] = (1 - al) / a0
    }

    private fun lr4(v: Double, b: DoubleArray, a: DoubleArray, s: DoubleArray, k: Int): Double {
        val y = b[0] * v + s[k]
        s[k] = b[1] * v - a[0] * y + s[k + 1]
        s[k + 1] = b[2] * v - a[1] * y
        val z = b[0] * y + s[k + 2]
        s[k + 2] = b[1] * y - a[0] * z + s[k + 3]
        s[k + 3] = b[2] * y - a[1] * z
        return z
    }

    private fun isolate() {
        val l = DeckParam.LOW.ordinal
        val m = DeckParam.MID.ordinal
        val h = DeckParam.HIGH.ordinal
        for (i in 0 until BLOCK) {
            val f = i.toDouble() / BLOCK
            val gl = from[l] + (to[l] - from[l]) * f
            val gm = from[m] + (to[m] - from[m]) * f
            val gh = from[h] + (to[h] - from[h]) * f
            for (c in 0..1) {
                val s = iso[c]
                val v = x[2 * i + c]
                val lows = lr4(v, lp1, a1, s, 0)
                val rest = lr4(v, hp1, a1, s, 4)
                val mids = lr4(rest, lp2, a2, s, 8)
                val highs = lr4(rest, hp2, a2, s, 12)
                // the lows pass the upper split's all-pass, so the three bands sum back flat
                val aligned = lr4(lows, lp2, a2, s, 16) + lr4(lows, hp2, a2, s, 20)
                x[2 * i + c] = aligned * gl + mids * gm + highs * gh
            }
        }
    }

    private fun filter(state: Array<DoubleArray>, cutoff: Double, high: Boolean) {
        val k = sqrt(2.0)
        val g = tan(PI * min(max(cutoff, 5.0), 0.45 * fs) / fs)
        val b1 = 1 / (1 + g * (g + k))
        val b2 = g * b1
        val b3 = g * b2
        for (i in 0 until BLOCK) for (c in 0..1) {
            val s = state[c]
            var v = x[2 * i + c]
            var q = 0
            while (q < 4) {
                val v3 = v - s[q + 1]
                val v1 = b1 * s[q] + b2 * v3
                val v2 = s[q + 1] + b2 * s[q] + b3 * v3
                s[q] = 2 * v1 - s[q]
                s[q + 1] = 2 * v2 - s[q + 1]
                v = if (high) v - k * v1 - v2 else v2
                q += 2
            }
            x[2 * i + c] = v
        }
    }

    private fun echo() {
        val e = DeckParam.ECHO_SEND.ordinal
        val d = DeckParam.DRY.ordinal
        for (i in 0 until BLOCK) {
            val f = i.toDouble() / BLOCK
            val send = from[e] + (to[e] - from[e]) * f
            val dry = from[d] + (to[d] - from[d]) * f
            for (c in 0..1) {
                val tap = echo[echoPos + c]
                echoLp[c] += echoDamp * (tap - echoLp[c])
                echo[echoPos + c] = x[2 * i + c] * send + echoLp[c] * spec.echoFeedback
                x[2 * i + c] = x[2 * i + c] * dry + tap
            }
            echoPos += 2
            if (echoPos == echo.size) echoPos = 0
        }
    }

    private fun reverb() {
        val p = DeckParam.REVERB_SEND.ordinal
        for (i in 0 until BLOCK) {
            val send = from[p] + (to[p] - from[p]) * (i.toDouble() / BLOCK)
            val input = (pre[2 * i] + pre[2 * i + 1]) * 0.5 * send * 0.12
            for (c in 0..1) {
                var o = 0.0
                for (k in 0 until 8) {
                    val buf = comb[c][k]
                    var q = combPos[c][k]
                    val tap = buf[q]
                    o += tap
                    combLp[c][k] = tap * (1 - combKeep) + combLp[c][k] * combKeep
                    buf[q] = input + combLp[c][k] * combGain[k]
                    q++
                    combPos[c][k] = if (q == buf.size) 0 else q
                }
                for (k in 0 until 4) {
                    val buf = all[c][k]
                    var q = allPos[c][k]
                    val tap = buf[q]
                    buf[q] = o + tap * 0.5
                    o = tap - o
                    q++
                    allPos[c][k] = if (q == buf.size) 0 else q
                }
                x[2 * i + c] += o
            }
        }
    }
}

/**
 * Look-ahead peak limiter: the needed gain's sliding minimum, box-smoothed over the look-ahead.
 * Output never passes [DjPlan.MasterSpec.ceiling]; below it the signal is only delayed.
 */
class MasterLimiter(private val spec: DjPlan.MasterSpec) {
    private val look = spec.lookahead
    /** Frames by which the output lags the input. */
    val latency = look - 1
    private val hold = DoubleArray(look) { 1.0 }
    private val delay = DoubleArray(look * 2)
    private val qv = DoubleArray(look + 1) { 1.0 }
    private val qi = LongArray(look + 1)
    private var head = 0
    private var tail = 0
    private var acc = look.toDouble()
    private var g = 1.0
    private var p = 0
    private var n = 0L

    /** Feeds one frame; writes the frame [latency] frames earlier to [out] at [o]. */
    fun push(l: Double, r: Double, out: DoubleArray, o: Int) {
        val size = look + 1
        val peak = max(abs(l), abs(r))
        val w = if (peak > spec.ceiling) spec.ceiling / peak else 1.0
        while (tail != head && qv[(tail + size - 1) % size] >= w) tail = (tail + size - 1) % size
        qv[tail] = w
        qi[tail] = n
        tail = (tail + 1) % size
        if (qi[head] <= n - look) head = (head + 1) % size
        val m = qv[head]
        g = if (m < g) m else min(m, g + (m - g) * spec.release)
        acc += g - hold[p]
        hold[p] = g
        delay[2 * p] = l
        delay[2 * p + 1] = r
        p++
        if (p == look) p = 0
        val a = acc / look
        out[o] = delay[2 * p] * a
        out[o + 1] = delay[2 * p + 1] * a
        n++
    }
}

/**
 * Renders a [DjPlan] front to back. Runs on a render-ahead thread, never on the audio callback:
 * because the plan is known in advance, the mix can be computed seconds before it is heard.
 */
class DjMixRenderer(private val plan: DjPlan, sources: (DjPlan.DeckSpec) -> PcmSource) {
    private class Voice(val deck: DeckProcessor, val endAt: Long)

    private val voices = plan.decks.map { d ->
        // a deck is done once its last stop has faded and its effects have rung out
        val deck = DeckProcessor(plan, d, sources(d))
        val stop = d.events.lastOrNull()?.takeIf { it.op == DjPlan.Op.STOP }?.at
        Voice(deck, if (stop == null) Long.MAX_VALUE else stop + DeckProcessor.declick(plan.sampleRate) + DeckProcessor.BLOCK + deck.tailFrames)
    }
    private val limiter = if (plan.master.limiter) MasterLimiter(plan.master) else null
    private val mix = DoubleArray(DeckProcessor.BLOCK * 2)
    private val one = DoubleArray(2)
    private var t = 0L
    private var inBlock = DeckProcessor.BLOCK
    private var skip = limiter?.latency ?: 0

    /** Frames of real rendering after which nothing earlier can be heard, or null if the limiter never lets go. */
    private val warmUp: Long? = run {
        val release = plan.master.release
        val limit = when {
            limiter == null -> 0.0
            release <= 0 -> return@run null
            else -> plan.master.lookahead + 9.3 / -kotlin.math.ln(max(1 - release, 1e-9)) // gain back to within 0.0001
        }
        (limit + (voices.maxOfOrNull { it.deck.tailFrames } ?: 0L) + plan.sampleRate / 2).toLong()
    }

    var position = 0L
        private set

    /** Writes up to [frames] interleaved stereo frames; returns how many, or -1 at the end of the plan. */
    fun render(out: FloatArray, frames: Int): Int {
        if (position >= plan.length) return -1
        var done = 0
        while (done < frames && position < plan.length) {
            if (inBlock == DeckProcessor.BLOCK) nextBlock()
            val l = mix[2 * inBlock]
            val r = mix[2 * inBlock + 1]
            inBlock++
            if (limiter != null) limiter.push(l, r, one, 0) else { one[0] = l; one[1] = r }
            if (skip > 0) { skip--; continue }
            out[2 * done] = one[0].toFloat()
            out[2 * done + 1] = one[1].toFloat()
            done++
            position++
        }
        return done
    }

    /**
     * Moves a fresh renderer to output frame [to], sounding as if it had played from the start.
     * Song positions, loops and jumps are followed exactly all the way, which is cheap. Only the last stretch,
     * as long as the longest effect tail and the limiter's memory, is really rendered.
     */
    fun skipTo(to: Long, stop: () -> Boolean = { false }) {
        val start = if (warmUp == null) 0 else (to - warmUp) / DeckProcessor.BLOCK * DeckProcessor.BLOCK
        if (position == 0L && t == 0L && start > 0) {
            for (v in voices) {
                // a deck that has not started, or is already done, has nothing to keep in step
                var b = if (v.endAt <= start) start else v.deck.firstAt / DeckProcessor.BLOCK * DeckProcessor.BLOCK
                val end = minOf(start, v.endAt)
                while (b < end) {
                    if (b and 0xFFFFF == 0L && stop()) return
                    v.deck.passBlock(b)
                    b += DeckProcessor.BLOCK
                }
            }
            t = start
            position = start
        }
        val bin = FloatArray(1024)
        while (position < to && !stop()) if (render(bin, minOf(512L, to - position).toInt()) < 0) break
    }

    private fun nextBlock() {
        mix.fill(0.0)
        if (t < plan.length) {
            for (i in voices.indices) if (t < voices[i].endAt) voices[i].deck.addBlock(t, mix)
            // the reference engine stops at the plan's last frame, not at the block edge
            val over = t + DeckProcessor.BLOCK - plan.length
            if (over > 0) mix.fill(0.0, ((DeckProcessor.BLOCK - over) * 2).toInt())
        }
        t += DeckProcessor.BLOCK
        inBlock = 0
    }
}
