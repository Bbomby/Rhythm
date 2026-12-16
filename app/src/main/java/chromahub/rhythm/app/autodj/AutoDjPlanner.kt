/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sin
import chromahub.rhythm.app.shared.data.model.BlendFx
import kotlin.random.Random

/** How the energy of a generated mix should move from start to finish. */
enum class EnergyArc {
    /** Stay near the energy of the first song. */
    STEADY,
    /** Start low and climb. */
    BUILD,
    /** Rise and fall in waves, like a club set. */
    WAVE,
    /** Start high and wind down. */
    COOL_DOWN,
    /**
     * Quick-mix mashup: songs that share a tempo and a key are layered for long stretches, each
     * left once its first drop is over, so the next song's build rides on the current one's drums.
     */
    MASHUP,
    /**
     * Drop after drop: the hardest songs, entered on the build before their first drop and left
     * when their last drop is over, so no intro or outro is played out.
     */
    DROP_HEAVY,
    /**
     * Never lets up: high energy throughout, into the next build as soon as a song's first drop
     * is over, with an effect on every blend.
     */
    NEVER_STOP,
}

data class AutoDjOptions(
    val targetMinutes: Int = 60,
    val arc: EnergyArc = EnergyArc.WAVE,
    /** Prefer songs whose keys sit next to each other on the Camelot wheel. */
    val harmonic: Boolean = true,
    /** Longest blend between two songs, in bars. */
    val maxBlendBars: Int = 8,
    /** Echo and reverb on the blends. */
    val blendFx: BlendFxChoice = BlendFxChoice.AUTO,
    /** Energy shapes to choose from, one per mix; empty means [arc]. */
    val arcs: List<EnergyArc> = emptyList(),
    /** Longest-blend lengths to choose from, one per blend; empty means [maxBlendBars]. */
    val blendBarsChoices: List<Int> = emptyList(),
    /** With [blendFx] on Auto: effects to use wherever they fit, taken in turn. */
    val fxInclude: Set<BlendFx> = emptySet(),
    /** With [blendFx] on Auto: effects never to use. */
    val fxExclude: Set<BlendFx> = emptySet(),
    /** Mix with the DJ engine: only songs on this device, with both drops at once where two songs allow it. */
    val trueDoubleDrops: Boolean = false,
)

/** What the user set on one option: left alone, asked for, or ruled out. */
enum class Pick {
    ANY, INCLUDE, EXCLUDE;

    /** The next state when the option is tapped. */
    fun next(): Pick = when (this) {
        ANY -> INCLUDE
        INCLUDE -> EXCLUDE
        EXCLUDE -> ANY
    }

    companion object {
        /**
         * The options to choose from: the ones asked for, or when none is asked for, every one
         * that is not ruled out. Empty when everything is ruled out.
         */
        fun <T> candidates(all: List<T>, picks: Map<T, Pick>): List<T> {
            val asked = all.filter { picks[it] == INCLUDE }
            return asked.ifEmpty { all.filter { picks[it] != EXCLUDE } }
        }
    }
}

/** A generated mix: songs in play order plus the blend planned between each pair. */
data class AutoDjMix(
    val order: List<TrackProfile>,
    /** blends[i] takes order[i] into order[i + 1]. */
    val blends: List<MixPlan>,
    /** Energy 0..1 of every song in [order], relative to the pool it was picked from. */
    val energy: List<Float>,
    /** The energy shape the mix was built on. */
    val arc: EnergyArc? = null,
) {
    /** Playing time once the blends overlap the songs. */
    val durationMs: Long
        get() {
            if (order.isEmpty()) return 0
            var t = 0L
            for (i in order.indices) {
                val start = if (i == 0) 0L else blends[i - 1].startPositionMs
                val end = if (i < blends.size) blends[i].transitionPointMs else order[i].endMs
                t += (end - start).coerceAtLeast(0)
            }
            return t
        }
}

/**
 * Orders songs into a DJ-style mix: each next song is the one that is closest in tempo,
 * compatible in key, and nearest to the energy the arc wants at that point of the set.
 */
object AutoDjPlanner {
    /** Tempo gap (as a speed change) that can still be beat-matched without sounding wrong. */
    private const val MAX_TEMPO_STRETCH = 0.06f

    /**
     * @param seed the song the mix starts from; null picks one that suits the arc.
     * @param pool every song that may be used (the seed may or may not be in it).
     */
    fun generate(
        seed: TrackProfile?,
        pool: List<TrackProfile>,
        options: AutoDjOptions = AutoDjOptions(),
        random: Random = Random.Default,
    ): AutoDjMix {
        val all = (listOfNotNull(seed) + pool).distinctBy { it.songId }
        if (all.isEmpty()) return AutoDjMix(emptyList(), emptyList(), emptyList())
        val energy = energyRanks(all)
        val targetMs = options.targetMinutes * 60_000L
        // rough song count, to place each pick on the arc before the final length is known
        val meanLen = all.map { (it.mixOutMs - it.mixInMs).coerceAtLeast(30_000) }.average()
        val expected = (targetMs / meanLen).coerceIn(2.0, all.size.toDouble())

        val remaining = all.toMutableList()
        val arc = if (options.arcs.isEmpty()) options.arc else options.arcs.random(random)
        val first = seed ?: pickStart(all, energy, arc, random)
        remaining.remove(first)
        val seedEnergy = energy.getValue(first.songId)

        val mashup = arc == EnergyArc.MASHUP
        // Drop heavy and Never stop combine when both are among the shapes to choose from
        val heavy = arc == EnergyArc.DROP_HEAVY || (arc == EnergyArc.NEVER_STOP && EnergyArc.DROP_HEAVY in options.arcs)
        val nonStop = arc == EnergyArc.NEVER_STOP || (arc == EnergyArc.DROP_HEAVY && EnergyArc.NEVER_STOP in options.arcs)
        val style = BlendStyle(enterAtBuild = heavy || nonStop, leaveAfterDrops = heavy, leaveAfterFirstDrop = nonStop)
        val energyArc = if (heavy) EnergyArc.DROP_HEAVY else arc
        // a set that never stops puts an effect on every blend unless the user chose their own
        val fxInclude = if (nonStop && options.fxInclude.isEmpty()) NON_STOP_FX - options.fxExclude else options.fxInclude
        val order = mutableListOf(first)
        val blends = mutableListOf<MixPlan>()
        var played = (first.mixOutMs - 0L).coerceAtLeast(0)
        while (remaining.isNotEmpty() && played < targetMs) {
            val prev = order.last()
            val progress = (order.size / expected).toFloat().coerceIn(0f, 1f)
            val want = targetEnergy(energyArc, progress, seedEnergy)
            val recentArtists = order.takeLast(3).map { it.artist.lowercase() }
            val next = remaining.minByOrNull { c ->
                transitionCost(prev, c, options.harmonic || mashup, mashup) +
                    abs(energy.getValue(c.songId) - want) * (if (mashup) 0.5f else 1.0f) +
                    artistCost(c.artist.lowercase(), recentArtists) +
                    // the more of a song is drop, the better it suits a drop-heavy set
                    (if (heavy) (1f - c.dropShare) * 0.6f else 0f) +
                    random.nextFloat() * 0.08f
            } ?: break
            remaining.remove(next)
            val bars = if (options.blendBarsChoices.isEmpty()) options.maxBlendBars else options.blendBarsChoices.random(random)
            val blend = MixPoints.plan(prev, next, bars, options.blendFx, mashup, fxInclude, options.fxExclude, turn = blends.size, style = style)
            blends += blend
            order += next
            // a mashup leaves most songs early, so it needs more of them to fill the same time
            val out = if (mashup && next.mashOutMs > 0) next.mashOutMs else style.outPoint(next)
            played += (out - blend.startPositionMs).coerceAtLeast(0)
        }
        return AutoDjMix(order, blends, order.map { energy.getValue(it.songId) }, arc)
    }

    private val NON_STOP_FX = setOf(BlendFx.ECHO, BlendFx.BAND_SWAP, BlendFx.FILTER_OUT, BlendFx.LOW_SWAP)

    /** Cost of mixing [a] into [b]: tempo gap first, then key. Lower is better. */
    /**
     * @param mashup the two songs will be layered, not just crossed: tempo that cannot be matched
     *   rules a pair out, and key and how well the drops fit together count for much more.
     */
    fun transitionCost(a: TrackProfile, b: TrackProfile, harmonic: Boolean = true, mashup: Boolean = false): Float {
        val stretch = abs(ln(MixPoints.bestTempoRatio(a.bpm, b.bpm).toDouble())).toFloat()
        // within beat-matching range the cost grows gently; past it the songs cannot be synced
        val tempo = if (stretch <= MAX_TEMPO_STRETCH) stretch / MAX_TEMPO_STRETCH * 0.6f else 1.5f + stretch * 4f
        val key = if (harmonic) MixPoints.keyCost(a.camelot, b.camelot) * 0.8f else 0f
        // songs whose drops layer well sit next to each other, and riddim stays with riddim
        val pairing = MixPoints.pairing(a, b)?.let { (1f - it.ratio) * 0.5f } ?: 0f
        val style = abs(a.riddim - b.riddim) * 0.4f
        if (mashup) {
            val unmatched = if (stretch > MAX_TEMPO_STRETCH) 3f else 0f
            return tempo * 1.2f + unmatched + key * 1.6f + pairing * 2.4f + style
        }
        return tempo * 1.2f + key + pairing + style
    }

    private fun artistCost(artist: String, recent: List<String>): Float = when {
        artist.isBlank() -> 0f
        recent.lastOrNull() == artist -> 0.6f
        artist in recent -> 0.3f
        else -> 0f
    }

    internal fun targetEnergy(arc: EnergyArc, progress: Float, seedEnergy: Float): Float = when (arc) {
        EnergyArc.STEADY -> seedEnergy
        // the top of the pool, start to finish
        EnergyArc.DROP_HEAVY -> 0.93f
        // high with quick small swells, never a rest
        EnergyArc.NEVER_STOP -> (0.8f + 0.07f * sin(progress * 4f * 2f * PI.toFloat())).coerceIn(0f, 1f)
        EnergyArc.BUILD -> 0.25f + 0.7f * progress
        EnergyArc.COOL_DOWN -> 0.9f - 0.7f * progress
        // stays up: a mashup is a run of drops, with a small swell so it does not sit flat
        EnergyArc.MASHUP -> (0.72f + 0.12f * sin(progress * 3f * 2f * PI.toFloat())).coerceIn(0f, 1f)
        // two and a half waves, each a little higher, ending on a peak
        EnergyArc.WAVE -> (0.55f + 0.1f * progress + 0.3f * sin(progress * 2.5f * 2f * PI.toFloat() - PI.toFloat() / 2f)).coerceIn(0f, 1f)
    }

    private fun pickStart(all: List<TrackProfile>, energy: Map<String, Float>, arc: EnergyArc, random: Random): TrackProfile {
        val want = targetEnergy(arc, 0f, 0.5f)
        // a few of the closest, so repeated runs do not always open with the same song
        return all.sortedBy { abs(energy.getValue(it.songId) - want) }.take(5).random(random)
    }

    /**
     * Energy 0..1 for each song, as its rank within the pool. Ranks make the rating
     * independent of how loud a library is mastered: what matters is which songs hit harder.
     */
    fun energyRanks(all: List<TrackProfile>): Map<String, Float> {
        if (all.size == 1) return mapOf(all[0].songId to 0.5f)
        // rank = share of the pool that is strictly lower, so equal values get equal ranks
        fun ranks(sel: (TrackProfile) -> Float): Map<String, Float> {
            val sorted = all.map(sel).sorted()
            return all.associate { p ->
                val v = sel(p)
                val below = sorted.binarySearch(v).let { if (it < 0) -it - 1 else it }
                var first = below
                while (first > 0 && sorted[first - 1] == v) first--
                p.songId to first / (all.size - 1f)
            }
        }
        val loud = ranks { it.rms }
        val busy = ranks { it.flux }
        val bright = ranks { it.bright }
        val fast = ranks { it.bpm }
        return all.associate { p ->
            p.songId to (loud.getValue(p.songId) * 0.35f + busy.getValue(p.songId) * 0.3f + bright.getValue(p.songId) * 0.15f + fast.getValue(p.songId) * 0.2f)
        }
    }
}
