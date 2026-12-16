/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import chromahub.rhythm.app.djmix.PcmStream
import chromahub.rhythm.app.visualizer.SongMap
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A song measured finely enough to be played on top of another one: one exact tempo for the whole song,
 * the bar line, and the bars on which its drops land. The normal analysis ([SongMap]) is good to about
 * 20 ms, which is fine for a blend but not for two drops at once.
 */
class SongGrid(
    val bpm: Double,
    /** Time of the first bar line, in seconds. */
    val firstBar: Double,
    /** How clearly the hits follow the tempo. Below [MIN_SCORE] the song has no steady beat to lean on. */
    val score: Double,
    /** 0..1: how sure the bar line is. */
    val sure: Double,
    val rate: Int,
    val frames: Long,
    /** Bars on which a drop starts. */
    val drops: List<Int>,
    /** Level of every bar in dB below the song's loud bars, all of it and the bass. */
    val level: FloatArray,
    val bass: FloatArray,
    /** Level of the loud bars in dB full scale. */
    val loudDb: Double,
) {
    val seconds: Double get() = frames / rate.toDouble()
    val barSeconds: Double get() = 240 / bpm
    val bars: Int get() = level.size
    val steady: Boolean get() = score >= MIN_SCORE && sure >= MIN_SURE

    /** Nearest bar line to [ms], never before the first. */
    fun barAt(ms: Long): Int = max(0, floor((ms / 1000.0 - firstBar) / barSeconds + 0.5).toInt())
    fun secondsOf(bar: Double): Double = firstBar + bar * barSeconds

    /** Bars from [bar] for which the song stays at full strength; a gap of one or two bars is part of it. */
    fun fullBars(bar: Int): Int {
        var last = bar
        var i = bar
        while (i < bars && i - last < 3) {
            if (level[i] > -5f && bass[i] > -7f) last = i + 1
            i++
        }
        return last - bar
    }

    fun toJson(): JSONObject = JSONObject().put("v", FORMAT).put("bpm", bpm).put("first", firstBar).put("score", score).put("sure", sure)
        .put("rate", rate).put("frames", frames).put("loud", loudDb).put("drops", JSONArray(drops))
        .put("level", JSONArray(level.map { it.toDouble() })).put("bass", JSONArray(bass.map { it.toDouble() }))

    companion object {
        const val FORMAT = 1
        const val MIN_SCORE = 6.0
        const val MIN_SURE = 0.6

        fun fromJson(o: JSONObject): SongGrid? {
            if (o.optInt("v") != FORMAT) return null
            fun floats(k: String) = o.getJSONArray(k).let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
            val d = o.getJSONArray("drops")
            return SongGrid(
                o.getDouble("bpm"), o.getDouble("first"), o.getDouble("score"), o.getDouble("sure"), o.getInt("rate"), o.getLong("frames"),
                List(d.length()) { d.getInt(it) }, floats("level"), floats("bass"), o.getDouble("loud"),
            )
        }

        /** Reads [song] to its end. Null when it is too short, or [cancelled]. */
        fun measure(song: PcmStream, map: SongMap, cancelled: () -> Boolean = { false }): SongGrid? {
            val levels = BandLevels(song.sampleRate)
            val buf = FloatArray(4096 * song.channels)
            while (true) {
                if (cancelled()) return null
                val n = song.read(buf)
                if (n < 0) break
                levels.push(buf, n, song.channels)
            }
            return SongGridFinder(levels, map).find()
        }
    }
}

/** Power in eleven bands and over all, every 2.5 ms. */
internal class BandLevels(val rate: Int) {
    private val thin = when { rate >= 176_400 -> 4; rate >= 88_200 -> 2; else -> 1 }
    private val fs = rate / thin.toDouble()
    private val hop = Math.rint(fs * 0.0025).toInt()
    val hopSeconds = hop / fs
    var frames = 0L
        private set

    private val filters = BANDS.map { (lo, hi) -> Biquad(lo, fs, true) to Biquad(hi, fs, false) }
    private val sum = DoubleArray(BANDS.size + 1)
    private var inHop = 0
    private var acc = 0.0
    private var inAcc = 0
    private val rows = Array(BANDS.size + 1) { FloatList() }
    val size: Int get() = rows[0].size
    fun band(b: Int): FloatArray = rows[b].toArray()

    fun push(x: FloatArray, n: Int, channels: Int) {
        for (i in 0 until n) {
            var m = 0.0
            for (c in 0 until channels) m += x[i * channels + c]
            acc += m / channels
            if (++inAcc < thin) continue
            val v = acc / thin
            acc = 0.0
            inAcc = 0
            for (b in filters.indices) {
                val y = filters[b].second.run(filters[b].first.run(v))
                sum[b] += y * y
            }
            sum[filters.size] += v * v
            if (++inHop == hop) {
                for (b in sum.indices) { rows[b].add((sum[b] / hop).toFloat()); sum[b] = 0.0 }
                inHop = 0
            }
        }
        frames += n
    }

    private class Biquad(hz: Int, fs: Double, high: Boolean) {
        private val b0: Double
        private val b1: Double
        private val a1: Double
        private val a2: Double
        private var z1 = 0.0
        private var z2 = 0.0

        init {
            val w = 2 * PI * hz / fs
            val c = cos(w)
            val a = sin(w) / sqrt(2.0)
            b0 = (if (high) (1 + c) / 2 else (1 - c) / 2) / (1 + a)
            b1 = (if (high) -(1 + c) else 1 - c) / (1 + a)
            a1 = -2 * c / (1 + a)
            a2 = (1 - a) / (1 + a)
        }

        fun run(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b0 * x - a2 * y
            return y
        }
    }

    private class FloatList {
        var size = 0
            private set
        private var a = FloatArray(1 shl 16)
        fun add(v: Float) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
        fun toArray() = a.copyOf(size)
    }

    companion object {
        /** The first four place the beat, the other seven find the drops. */
        private val BANDS = listOf(
            30 to 150, 150 to 1000, 1000 to 5000, 5000 to 15000,
            25 to 60, 60 to 120, 120 to 250, 250 to 1000, 1000 to 4000, 4000 to 9000, 9000 to 16000,
        )
        const val BEAT_BANDS = 4
        const val DROP_BANDS = 7
        const val ALL = BEAT_BANDS + DROP_BANDS
    }
}

/** The arithmetic follows tools/phone_map/train.py in the lab step by step: the model was trained on exactly these numbers. */
internal class SongGridFinder(private val x: BandLevels, private val map: SongMap) {
    private val h = x.hopSeconds
    private val dur = x.size * h

    fun find(): SongGrid? {
        if (dur < 30 || map.bpm < 40f || map.beats.isEmpty()) return null
        val beatBands = Array(BandLevels.BEAT_BANDS) { x.band(it) }
        val o = curve(beatBands)
        var best: Fit? = null
        for (r in RATIOS) {
            val b = map.bpm * r
            if (b >= 105 && b < 210) fit(o, b).let { f -> if (best == null || f.score > best!!.score) best = f }
        }
        val f = best ?: return null
        val t = 60 / f.bpm
        var ph = f.phase
        if (agree(ph + t / 2, t) > agree(ph, t) + 0.1) ph = (ph + t / 2) % t
        val m = ((dur - ph) / t).toInt() / 4 * 4
        if (m < 64) return null
        val bar = barLine(Array(beatBands.size) { dbs(means(cumulate(beatBands[it]), ph, t / 4, m * 4)) }, m, ph, t)
        val first = ph + bar.first * t
        val n = ((dur - first) / t).toInt() / 4 * 4
        val dropBands = Array(BandLevels.DROP_BANDS) { x.band(BandLevels.BEAT_BANDS + it) }
        val power = Array(dropBands.size) { means(cumulate(dropBands[it]), first, t, n) }
        val hits = Array(dropBands.size) { means(cumulate(onset(dropBands[it])), first, t, n) }
        val drops = drops(power, hits)
        val all = dbs(means(cumulate(x.band(BandLevels.ALL)), first, 4 * t, n / 4))
        val low = means(cumulate(x.band(0)), first, 4 * t, n / 4).let(::dbs)
        val top = percentile(all, 0.88)
        val topLow = percentile(low, 0.88)
        return SongGrid(
            f.bpm, first, f.score, bar.second, x.rate, x.frames, drops,
            FloatArray(all.size) { (all[it] - top).toFloat() }, FloatArray(low.size) { (low[it] - topLow).toFloat() }, top,
        )
    }

    // ---- tempo

    private class Fit(val score: Double, val bpm: Double, val phase: Double)

    private fun onset(e: FloatArray): DoubleArray {
        val l = DoubleArray(e.size) { ln(e[it] + 1e-6) }
        val q = DoubleArray(e.size) { ((if (it > 0) l[it - 1] else 0.0) + l[it] + (if (it < e.size - 1) l[it + 1] else 0.0)) / 3 }
        return DoubleArray(e.size) { if (it == 0) 0.0 else max(0.0, q[it] - q[it - 1]) }
    }

    private fun curve(bands: Array<FloatArray>): DoubleArray {
        val o = DoubleArray(bands[0].size)
        for (b in bands) { val e = onset(b); for (i in o.indices) o[i] += e[i] }
        val cap = percentile(o, 0.995)
        for (i in o.indices) o[i] = min(o[i], cap)
        val w = doubleArrayOf(0.25 / 3, 0.25, 1.0 / 3, 0.25, 0.25 / 3)
        val s = DoubleArray(o.size) { i -> var v = 0.0; for (k in -2..2) if (i + k in o.indices) v += w[k + 2] * o[i + k]; v }
        val mean = s.average()
        for (i in s.indices) s[i] -= mean
        return s
    }

    private fun comb(o: DoubleArray, bpm: Double, step: Double): Fit {
        val t = 60 / bpm
        val k = (o.size * h / t).toInt() - 1
        var best = -1e9
        var at = 0.0
        for (p in 0 until ceil(t / step).toInt()) {
            val ph = p * step
            var s = 0.0
            for (j in 0 until k) { val i = ((ph + j * t) / h).toInt(); if (i < o.size - 1) s += o[i] }
            if (s > best) { best = s; at = ph }
        }
        return Fit(best / sqrt(k.toDouble()), bpm, at)
    }

    private fun fit(o: DoubleArray, start: Double): Fit {
        var best = Fit(-1e9, start, 0.0)
        for (step in doubleArrayOf(0.05, 0.005, 0.0005)) {
            val c = best.bpm
            for (j in -20..20) comb(o, c + j * step, if (step > 0.01) 0.004 else 0.002).let { if (it.score > best.score) best = it }
        }
        // produced music sits on round tempos
        val round = Math.rint(best.bpm * 2) / 2
        if (abs(best.bpm - round) < 0.03) comb(o, round, 0.002).let { if (it.score > 0.97 * best.score) best = it }
        return best
    }

    private fun agree(phase: Double, t: Double): Double =
        map.beats.count { val e = (it + LATE - phase) / t + 0.5; abs(e - floor(e) - 0.5) < 0.12 } / map.beats.size.toDouble()

    // ---- bar line

    /** Which beat (0..3) starts the bar, and how sure that is. [l]: level per band and 16th note, [m] beats. */
    private fun barLine(l: Array<DoubleArray>, m: Int, ph: Double, t: Double): Pair<Int, Double> {
        val b = Array(l.size) { c -> DoubleArray(m) { k -> (l[c][4 * k] + l[c][4 * k + 1] + l[c][4 * k + 2] + l[c][4 * k + 3]) / 4 } }
        fun mean(v: DoubleArray, a: Int, z: Int): Double { var s = 0.0; for (i in a until z) s += v[i]; return s / (z - a) }
        val change = DoubleArray(m)
        val jump = DoubleArray(m)
        for (k in 8 until m - 8) {
            for (c in b) change[k] += abs(mean(c, k, k + 4) - mean(c, k - 4, k))
            jump[k] = max(0.0, mean(b[0], k, k + 8) - mean(b[0], k - 2, k))
        }
        fun tally(u: DoubleArray, top: Int): DoubleArray {
            val peaks = (4 until m - 4).filter { k -> (k - 2..k + 2).all { u[it] <= u[k] } }.sortedByDescending { u[it] }.take(top)
            val v = DoubleArray(4)
            for (k in peaks) v[k % 4] += u[k]
            val s = v.sum() + 1e-9
            return DoubleArray(4) { v[it] / s }
        }
        val votes = DoubleArray(4)
        for (d in map.downbeats) votes[Math.floorMod(floor((d + LATE - ph) / t + 0.5).toInt(), 4)] += 1.0
        val cast = max(votes.sum(), 1.0)
        // the average loud bar, 16 steps per band: its level and its attacks
        val bars = m / 4
        val total = DoubleArray(bars) { q -> var s = 0.0; for (c in l) for (i in 0 until 16) s += c[16 * q + i]; s / (16 * l.size) }
        val limit = percentile(total, 0.6)
        val loud = (0 until bars).filter { total[it] >= limit }
        fun average(f: (DoubleArray, Int, Int) -> Double) = Array(l.size) { c ->
            val v = DoubleArray(16) { i -> loud.sumOf { q -> f(l[c], q, i) } / loud.size }
            val a = v.average()
            DoubleArray(16) { v[it] - a }
        }
        val shape = average { c, q, i -> c[16 * q + i] }
        val attack = average { c, q, i -> max(0.0, c[16 * q + i] - c[16 * q + (i + 15) % 16]) }
        val a = tally(change, 24)
        val j = tally(jump, 12)
        val w = SongGridModel.BAR
        val score = DoubleArray(4) { k ->
            var s = w[0] * a[k] + w[1] * j[k] + w[2] * votes[k] / cast
            var n = 3
            for (c in shape) for (q in 0 until 4) { var v = 0.0; for (i in 0 until 4) v += c[(4 * k + 4 * q + i) % 16]; s += w[n++] * v / 4 / 5 }
            for (c in attack) for (q in 0 until 4) s += w[n++] * c[(4 * k + 4 * q) % 16] / 5
            s
        }
        val best = score.indices.maxByOrNull { score[it] }!!
        return best to 1 / score.sumOf { exp(it - score[best]) }
    }

    // ---- drops

    private fun drops(power: Array<DoubleArray>, hits: Array<DoubleArray>): List<Int> {
        val beats = power[0].size
        val n = beats / 4
        if (n < 16) return emptyList()
        fun below(v: DoubleArray) = percentile(v, 0.88).let { top -> DoubleArray(v.size) { (v[it] - top).coerceIn(-40.0, 10.0) } }
        val level = Array(power.size) { below(dbs(power[it])) }
        val total = below(dbs(DoubleArray(beats) { i -> power.sumOf { it[i] } }))
        val busy = Array(hits.size) { b -> val top = percentile(hits[b], 0.88) + 1e-6; DoubleArray(beats) { hits[b][it] / top } }
        val rows = level + total + busy
        val c = Array(rows.size) { cumulate(rows[it]) }
        fun m(a: Int, b: Int): DoubleArray { val z = min(b, beats); val s = max(a, 0); val d = max(1, z - s).toDouble(); return DoubleArray(c.size) { (c[it][z] - c[it][s]) / d } }
        val change = DoubleArray(n)
        val up = DoubleArray(n)
        for (k in 2 until n - 3) {
            val p = m(4 * k, 4 * k + 16)
            val q = m(4 * k - 8, 4 * k)
            for (i in 0 until 8) change[k] += abs(p[i] - q[i]) / 8
            up[k] = max(0.0, p[0] - q[0] + p[1] - q[1] + p[7] - q[7])
        }
        fun places(v: DoubleArray, size: Int): DoubleArray { val o = DoubleArray(size); for (i in v.indices) o[i % size] += v[i]; val top = o.max() + 1e-9; return DoubleArray(size) { o[it] / top } }
        val by8 = places(change, 8)
        val by16 = places(up, 16)
        val most = up.max() + 1e-9
        val found = ArrayList<Pair<Int, Double>>()
        val f = DoubleArray(95)
        for (k in 4 until n - 8) {
            val b = 4 * k
            val after = m(b, b + 32)
            if (after[7] < -8 || up[k] < 2) continue
            var at = 0
            fun put(v: Double) { f[at++] = v }
            fun diff(p: DoubleArray, q: DoubleArray, size: Int = p.size) { for (i in 0 until size) put(p[i] - q[i]) }
            after.forEach(::put)
            diff(m(b, b + 4), m(b - 4, b))
            diff(m(b, b + 1), m(b - 1, b), 8)
            diff(m(b, b + 16), m(b - 16, b))
            diff(after, m(b - 32, b))
            m(b, b + 64).let { for (i in 0 until 8) put(it[i]) }
            m(b - 64, b).let { for (i in 0 until 8) put(it[i]) }
            put(by8[k % 8])
            put(by16[k % 16])
            put(up[k] / most)
            put(up[k] / ((max(0, k - 8)..min(n - 1, k + 8)).maxOf { up[it] } + 1e-9))
            put(change[k])
            put(k / n.toDouble())
            put(k.toDouble())
            fun share(a: Int, z: Int) = (a until min(z, beats)).let { r -> r.count { total[it] > -4 } / r.count().toDouble() }
            put(share(b, b + 64))
            put(share(max(0, b - 32), b))
            put((b - 8 until b).minOf { level[0][it] })
            put((b - 8 until b).minOf { level[1][it] })
            found += k to Trees.chance(f)
        }
        val o = ArrayList<Int>()
        for ((k, p) in found.sortedByDescending { it.second }) {
            if (p < MIN_DROP) break
            if (o.all { abs(k - it) >= 8 }) o += k
        }
        return o.sorted()
    }

    /** The trees of [SongGridModel], read once. */
    private object Trees {
        private val feature: IntArray
        private val value: DoubleArray
        private val left: IntArray
        private val roots: IntArray

        init {
            val nodes = SongGridModel.TREES.split(' ').map { it.split(',') }
            feature = IntArray(nodes.size) { nodes[it][0].toInt() }
            value = DoubleArray(nodes.size) { nodes[it][1].toDouble() }
            left = IntArray(nodes.size) { nodes[it][2].toInt() }
            fun end(i: Int): Int = if (feature[i] < 0) i + 1 else end(i + left[i])
            val r = ArrayList<Int>()
            var i = 0
            while (i < nodes.size) { r += i; i = end(i) }
            roots = r.toIntArray()
        }

        fun chance(x: DoubleArray): Double {
            var s = 0.0
            for (r in roots) {
                var i = r
                while (feature[i] >= 0) i = if (x[feature[i]] <= value[i]) i + 1 else i + left[i]
                s += value[i]
            }
            return 1 / (1 + exp(-s))
        }
    }

    // ---- small things

    private fun cumulate(v: FloatArray) = DoubleArray(v.size + 1).also { c -> for (i in v.indices) c[i + 1] = c[i] + v[i] }
    private fun cumulate(v: DoubleArray) = DoubleArray(v.size + 1).also { c -> for (i in v.indices) c[i + 1] = c[i] + v[i] }

    /** Means over [n] stretches of [step] seconds from [from]. */
    private fun means(c: DoubleArray, from: Double, step: Double, n: Int) = DoubleArray(n) { k ->
        val a = ((from + k * step) / h + 0.5).toInt().coerceIn(0, c.size - 1)
        val b = ((from + (k + 1) * step) / h + 0.5).toInt().coerceIn(0, c.size - 1)
        (c[b] - c[a]) / max(1, b - a)
    }

    private fun dbs(v: DoubleArray) = DoubleArray(v.size) { 10 * log10(v[it] + 1e-9) }
    private fun percentile(v: DoubleArray, q: Double) = v.sortedArray()[(q * (v.size - 1)).toInt()]

    private companion object {
        val RATIOS = doubleArrayOf(1.0, 1.5, 2.0 / 3, 4.0 / 3, 0.75, 2.0, 0.5)
        /** The app's own beats come this many seconds before the hits. */
        const val LATE = 0.0207
        const val MIN_DROP = 0.5
    }
}
