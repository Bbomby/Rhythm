/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import chromahub.rhythm.app.autodj.AutoDjMix
import chromahub.rhythm.app.autodj.EnergyArc
import chromahub.rhythm.app.autodj.MixPlan
import chromahub.rhythm.app.autodj.SongGrid
import chromahub.rhythm.app.shared.data.model.BlendFx
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** One song's place in a [DjSetPlan]: it is the one shown from [from] until the next song's [from]. */
class SetSong(
    /** Output frames, on the set's clock. */
    val from: Long,
    val to: Long,
    /** Song time playing at [from], in seconds, and how fast the song runs. */
    val songSeconds: Double,
    val speed: Double,
)

/** How one song leads into the next, for the screen. Song times in ms. */
class SetBlend(val outMs: Long, val inMs: Long, val bars: Int, val doubleDrop: Boolean, val matched: Boolean, val speed: Double)

class DjSetPlan(val plan: DjPlan, val songs: List<SetSong>, val blends: List<SetBlend>)

/**
 * Turns an Auto DJ mix into moves for the mixing engine. Which songs, in which order, and what kind of blend
 * are Auto DJ's choice; this puts them on exact bars and, where two songs allow it, lets both drops play at
 * once: 16 bars, or 8 when a drop is shorter, the bass changing hands halfway.
 */
object DjSetPlanner {
    private const val LOUD_DB = -11.5
    /** Songs may be sped up or slowed down by this much to share a tempo. */
    private const val MAX_STRETCH = 0.05
    private const val LEAD_BARS = 8
    /** Bars a song has to itself between two transitions. */
    private const val ALONE_BARS = 8
    /** Level of both songs while two drops play together. */
    private const val SHARE = 0.841

    /** Everything about one song's deck while the plan is being put together. Beats count from the song's first bar line. */
    private class Deck(val i: Int, val grid: SongGrid, val speed: Double, val rate: Int) {
        /** Output frame on which beat 0 of the song falls (possibly before the song starts). */
        var origin = 0.0
        var startAt = 0L
        val beat: Double get() = rate * 60 / grid.bpm / speed
        fun at(songBeat: Double): Double = origin + songBeat * beat
        fun songBeat(frame: Double): Double = (frame - origin) / beat
        fun seconds(frame: Double): Double = grid.firstBar + songBeat(frame) * 60 / grid.bpm
        val events = ArrayList<DjPlan.DeckEvent>()
        val lanes = HashMap<DeckParam, MutableList<Lane.Point>>()
        var echoBeats = 0.0
        fun lane(p: DeckParam, frame: Double, v: Double, c: Lane.Curve = Lane.Curve.LINEAR) {
            lanes.getOrPut(p) { ArrayList() } += Lane.Point(frame.roundToLong(), v, c)
        }
        fun play(frame: Double) {
            startAt = frame.roundToLong()
            events += DjPlan.DeckEvent(startAt, DjPlan.Op.PLAY, max(0.0, seconds(startAt.toDouble())) * rate)
        }
        fun stop(frame: Double) { events += DjPlan.DeckEvent(frame.roundToLong() + 8 * DeckProcessor.BLOCK, DjPlan.Op.STOP) }
    }

    /** @param grids one per song of [mix]. */
    fun plan(mix: AutoDjMix, grids: List<SongGrid>): DjSetPlan {
        require(grids.size == mix.order.size && grids.isNotEmpty()) { "a grid for every song" }
        // the songs' own rate: most are left untouched
        val rate = grids.groupingBy { it.rate }.eachCount().maxWith(compareBy({ it.value }, { it.key })).key
        val tempos = tempos(grids)
        val decks = grids.mapIndexed { i, g -> Deck(i, g, (tempos[i] / g.bpm).let { if (abs(it - 1) < 2e-4) 1.0 else it }, rate) }
        val often = mix.arc == EnergyArc.DROP_HEAVY || mix.arc == EnergyArc.NEVER_STOP || mix.arc == EnergyArc.MASHUP
        val blends = ArrayList<SetBlend>()
        val shown = ArrayList<Long>()
        decks[0].apply { origin = grid.firstBar * rate / speed; play(0.0); lane(DeckParam.GAIN, 0.0, 1.0, Lane.Curve.HOLD) }
        shown += 0L
        // song beat from which the deck is free again after its own entrance
        var free = 0.0
        var lastDouble = false
        for (i in 0 until decks.size - 1) {
            val a = decks[i]
            val b = decks[i + 1]
            val p = mix.blends[i]
            val matched = a.grid.steady && b.grid.steady && tempos[i] == tempos[i + 1]
            val drop = if (matched && (often || !lastDouble) && (p.pairing == null || p.pairing.ratio >= MIN_PAIRING)) doubleDrop(a, b, p, free) else null
            lastDouble = drop != null
            val land: Double
            if (drop != null) {
                land = doubled(a, b, drop)
                free = 4.0 * (drop.inBar + drop.bars + ALONE_BARS)
                shown += b.at(4.0 * drop.inBar + 2 * drop.bars).roundToLong()
                blends += SetBlend(ms(a, land), ms(b, b.startAt.toDouble()), drop.bars, true, true, b.speed)
            } else if (matched) {
                free = blended(a, b, p, free, shown, blends)
            } else {
                free = cut(a, b, p, free)
                shown += b.startAt
                blends += SetBlend(ms(a, b.startAt.toDouble()), ms(b, b.startAt.toDouble()), 0, false, false, b.speed)
            }
        }
        val last = decks.last()
        val musicEnd = min(mix.order.last().endMs / 1000.0, last.grid.seconds)
        val length = max(last.origin + (musicEnd - last.grid.firstBar) * rate / last.speed, last.startAt + rate.toDouble()).roundToLong()
        val plan = DjPlan(
            rate, length,
            decks.map { d ->
                val lanes = d.lanes.mapValues { (p, pts) -> Lane(p, pts) }
                DjPlan.DeckSpec(
                    id = "D${d.i}", trackId = mix.order[d.i].songId, stretch = d.speed,
                    trim = 10.0.pow((LOUD_DB - d.grid.loudDb) / 20).coerceIn(0.3, 1.6),
                    echoSamples = if (d.echoBeats > 0) (d.echoBeats * d.beat).toInt() else rate / 4,
                    echoFeedback = ECHO_FEEDBACK, reverbSeconds = REVERB_SECONDS,
                    events = d.events.sortedBy { it.at }, lanes = lanes,
                )
            },
            DjPlan.MasterSpec(lookahead = Math.rint(220.0 * rate / 44100).toInt(), release = 1 - (1 - 0.0002).pow(44100.0 / rate)),
        ).also { it.validate() }
        val songs = decks.mapIndexed { i, d ->
            SetSong(shown[i], if (i + 1 < decks.size) shown[i + 1] else length, d.seconds(shown[i].toDouble()), d.speed)
        }
        return DjSetPlan(plan, songs, blends)
    }

    private fun ms(d: Deck, frame: Double) = (d.seconds(frame) * 1000).roundToLong().coerceAtLeast(0)

    /**
     * One tempo for as long a run of songs as can share it within [MAX_STRETCH]. It is the tempo in the middle of
     * the run, so as many songs as possible play at their own speed, untouched.
     */
    internal fun tempos(grids: List<SongGrid>): DoubleArray {
        val out = DoubleArray(grids.size)
        var from = 0
        fun close(to: Int) {
            val run = (from until to).map { grids[it].bpm }.sorted()
            val middle = run[run.size / 2]
            val fits = run.all { abs(ln(middle / it)) <= ln(1 + MAX_STRETCH) }
            out.fill(if (fits) middle else sqrt(run.first() * run.last()), from, to)
            from = to
        }
        for (i in 1..grids.size) {
            if (i == grids.size) { close(i); break }
            if (!grids[i].steady || !grids[i - 1].steady) { close(i); continue }
            val run = (from..i).map { grids[it].bpm }
            if (run.max() / run.min() > (1 + MAX_STRETCH) * (1 + MAX_STRETCH)) close(i)
        }
        return out
    }

    // ---- two drops at once

    private class Drop(val outBar: Int, val inBar: Int, val bars: Int, val lead: Int)

    /** The bars for a double drop: the last drop [a] would have played anyway, and the first one of [b]. */
    private fun doubleDrop(a: Deck, b: Deck, p: MixPlan, free: Double): Drop? {
        fun strong(g: SongGrid, bar: Int) = g.fullBars(bar).let { if (it >= 16) 16 else if (it >= 8) 8 else 0 }
        val planned = a.grid.barAt(p.transitionPointMs) + p.bars
        val freeBar = ceil(free / 4 - 1e-6).toInt()
        val outs = a.grid.drops.filter { strong(a.grid, it) > 0 && it - MIN_LEAD >= freeBar }
        val out = outs.lastOrNull { it <= planned } ?: outs.firstOrNull() ?: return null
        val into = b.grid.drops.firstOrNull { it >= MIN_LEAD && strong(b.grid, it) > 0 } ?: return null
        val lead = minOf(LEAD_BARS, into, out - freeBar)
        return Drop(out, into, min(strong(a.grid, out), strong(b.grid, into)), lead)
    }

    /** Both songs at full strength from the moment their drops land together. Returns that moment. */
    private fun doubled(a: Deck, b: Deck, d: Drop): Double {
        val land = a.at(4.0 * d.outBar)
        val t = a.beat
        b.origin = land - 4.0 * d.inBar * b.beat
        val start = land - 4 * d.lead * t
        b.play(start)
        b.lane(DeckParam.GAIN, start, 0.0, Lane.Curve.HOLD)
        b.lane(DeckParam.GAIN, start + min(16, 4 * d.lead - 1) * t, 1.0, Lane.Curve.SINE)
        val post = 4 * d.bars
        val swap = land + post / 2 * t
        b.lane(DeckParam.LOW, start, 0.0, Lane.Curve.HOLD)
        b.lane(DeckParam.LOW, swap, 0.0, Lane.Curve.HOLD)
        b.lane(DeckParam.LOW, swap + .02 * t, 1.0, Lane.Curve.SMOOTH)
        a.lane(DeckParam.LOW, swap, 1.0, Lane.Curve.HOLD)
        a.lane(DeckParam.LOW, swap + .02 * t, 0.0, Lane.Curve.SMOOTH)
        val end = land + post * t
        for (x in listOf(a, b)) {
            x.lane(DeckParam.GAIN, land - .25 * t, 1.0, Lane.Curve.HOLD)
            x.lane(DeckParam.GAIN, land, SHARE, Lane.Curve.SMOOTH)
        }
        b.lane(DeckParam.GAIN, end - 4 * t, SHARE, Lane.Curve.HOLD)
        b.lane(DeckParam.GAIN, end, 1.0, Lane.Curve.SMOOTH)
        a.lane(DeckParam.GAIN, end - 8 * t, SHARE, Lane.Curve.HOLD)
        a.lane(DeckParam.GAIN, end, 0.0, Lane.Curve.COSINE)
        a.stop(end)
        return land
    }

    // ---- Auto DJ's own blends, on exact bars

    private fun blended(a: Deck, b: Deck, p: MixPlan, free: Double, shown: MutableList<Long>, blends: MutableList<SetBlend>): Double {
        val lastBar = ((a.grid.seconds - a.grid.firstBar) / a.grid.barSeconds).toInt()
        val freeBar = ceil(free / 4 - 1e-6).toInt()
        var bars = max(1, p.bars)
        val out = a.grid.barAt(p.transitionPointMs).coerceAtMost(lastBar - bars).coerceAtLeast(freeBar).coerceAtMost(max(0, lastBar - 1))
        bars = min(bars, max(1, lastBar - out))
        val into = b.grid.barAt(p.startPositionMs)
        val pre = 4 * bars
        val t = a.beat
        val start = a.at(4.0 * out)
        val land = start + pre * t
        b.origin = start - 4.0 * into * b.beat
        b.play(start)
        fun at(beats: Double) = land + beats * t
        fun give(param: DeckParam, from: Double, beats: Double, low: Double = 0.0, left: Double = 0.0) {
            b.lane(param, start, low, Lane.Curve.HOLD)
            b.lane(param, at(from), low, Lane.Curve.HOLD)
            b.lane(param, at(from + max(beats, .02)), 1.0, Lane.Curve.SMOOTH)
            a.lane(param, at(from), 1.0, Lane.Curve.HOLD)
            a.lane(param, at(from + max(beats, .02)), left, Lane.Curve.SMOOTH)
        }
        fun rise(beats: Double) { b.lane(DeckParam.GAIN, start, 0.0, Lane.Curve.HOLD); b.lane(DeckParam.GAIN, start + beats * t, 1.0, Lane.Curve.SINE) }
        fun fade(beats: Double) { a.lane(DeckParam.GAIN, at(-beats), 1.0, Lane.Curve.HOLD); a.lane(DeckParam.GAIN, land, 0.0, Lane.Curve.COSINE); a.stop(land) }
        // without a bass swap in the plan (very short blends) the bass still changes hands, at the end
        val swap = if (pre >= 8) -pre / 2.0 else -1.0
        var changed = swap
        when {
            p.layered || p.mashup -> { rise(pre / 4.0); give(DeckParam.LOW, swap, 0.0); fade(min(8.0, pre / 2.0)) }
            p.fx == BlendFx.BAND_SWAP -> {
                changed = -pre / 4.0
                rise(min(2.0, pre / 4.0))
                give(DeckParam.HIGH, -.75 * pre, 2.0.coerceAtMost(pre / 8.0))
                give(DeckParam.MID, -.5 * pre, 2.0.coerceAtMost(pre / 8.0))
                give(DeckParam.LOW, changed, 0.0)
                fade(min(4.0, pre / 8.0))
            }
            p.fx == BlendFx.LOW_SWAP -> { rise(pre / 4.0); give(DeckParam.LOW, swap, 0.0); fade(pre / 4.0) }
            p.fx == BlendFx.FILTER_OUT -> {
                rise(pre / 4.0)
                give(DeckParam.LOW, swap, 0.0)
                a.lane(DeckParam.HPF, start, 20.0, Lane.Curve.HOLD)
                a.lane(DeckParam.HPF, land, 2500.0)
                fade(pre / 4.0)
            }
            p.fx == BlendFx.ECHO -> { rise(pre / 4.0); give(DeckParam.LOW, swap, 0.0); echoOut(a, land, 1.0) }
            p.fx == BlendFx.REVERB -> { rise(pre / 4.0); give(DeckParam.LOW, swap, 0.0); reverbOut(a, land, min(8.0, pre / 2.0)) }
            else -> {
                rise(pre / 2.0)
                give(DeckParam.LOW, swap, .5)
                give(DeckParam.MID, -.375 * pre, pre / 4.0, 1.0, .25)
                give(DeckParam.HIGH, -.5 * pre, pre / 8.0, .6, .25)
                fade(pre / 2.0)
            }
        }
        shown += at(changed).roundToLong()
        blends += SetBlend(ms(a, start), ms(b, start), bars, false, true, b.speed)
        return 4.0 * (into + bars + ALONE_BARS)
    }

    /** Two songs that cannot share a beat: the old one leaves on an echo, the new one starts clean. */
    private fun cut(a: Deck, b: Deck, p: MixPlan, free: Double): Double {
        val want = (p.transitionPointMs + p.durationMs) / 1000.0
        val endBeat = (a.grid.seconds - a.grid.firstBar) * a.grid.bpm / 60
        val beat = if (a.grid.steady) 4.0 * a.grid.barAt((want * 1000).toLong()) else (want - a.grid.firstBar) * a.grid.bpm / 60
        val land = a.at(beat.coerceAtLeast(free).coerceAtMost(endBeat))
        val from = p.startPositionMs / 1000.0
        val into = if (b.grid.steady) b.grid.secondsOf(b.grid.barAt(p.startPositionMs).toDouble()) else from
        b.origin = land - (into - b.grid.firstBar) * b.rate / b.speed
        b.play(land)
        b.lane(DeckParam.GAIN, land, 1.0, Lane.Curve.HOLD)
        echoOut(a, land, 1.0)
        return b.songBeat(land) + 4 * ALONE_BARS
    }

    private fun echoOut(a: Deck, out: Double, level: Double) {
        val t = a.beat
        a.echoBeats = .75
        val tail = ln(.01) / ln(ECHO_FEEDBACK * .9) * a.echoBeats * t
        a.lane(DeckParam.ECHO_SEND, out - 4 * t, 0.0, Lane.Curve.HOLD)
        a.lane(DeckParam.ECHO_SEND, out - 2.4 * t, .9, Lane.Curve.SMOOTH)
        a.lane(DeckParam.ECHO_SEND, out, .9, Lane.Curve.HOLD)
        a.lane(DeckParam.ECHO_SEND, out + .02 * t, 0.0)
        a.lane(DeckParam.DRY, out, 1.0, Lane.Curve.HOLD)
        a.lane(DeckParam.DRY, out + .02 * t, 0.0)
        a.lane(DeckParam.GAIN, out, level, Lane.Curve.HOLD)
        a.lane(DeckParam.GAIN, out + tail, 0.0)
        a.stop(out + tail)
    }

    private fun reverbOut(a: Deck, out: Double, beats: Double) {
        val t = a.beat
        val tail = REVERB_SECONDS * a.rate
        a.lane(DeckParam.REVERB_SEND, out - beats * t, 0.0, Lane.Curve.HOLD)
        a.lane(DeckParam.REVERB_SEND, out, 1.0, Lane.Curve.SMOOTH)
        a.lane(DeckParam.REVERB_SEND, out + .02 * t, 0.0)
        a.lane(DeckParam.DRY, out - beats * t, 1.0, Lane.Curve.HOLD)
        a.lane(DeckParam.DRY, out, .25, Lane.Curve.SMOOTH)
        a.lane(DeckParam.DRY, out + .02 * t, 0.0)
        a.lane(DeckParam.GAIN, out, 1.0, Lane.Curve.HOLD)
        a.lane(DeckParam.GAIN, out + tail, 0.0)
        a.stop(out + tail)
    }

    private const val MIN_LEAD = 4
    /** Below this two songs fight; the same limit as Auto DJ's. */
    private const val MIN_PAIRING = 0.3f
    private const val ECHO_FEEDBACK = 0.55
    private const val REVERB_SECONDS = 2.5
}
