/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import chromahub.rhythm.app.shared.data.model.BlendFx
import chromahub.rhythm.app.infrastructure.service.player.automix.AutoMixCamelotClassifier
import chromahub.rhythm.app.infrastructure.service.player.automix.SmartTransitionPlanner
import chromahub.rhythm.app.visualizer.SongMap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * What Auto DJ needs to know about one song: tempo, key, how energetic it is,
 * and where to mix into and out of it. All positions are song time in ms.
 */
data class TrackProfile(
    val songId: String,
    val artist: String,
    val durationMs: Long,
    val bpm: Float,
    /** Camelot code ("8A") when the key is known well enough to mix by, else null. */
    val camelot: String?,
    val keyName: String?,
    /** Raw loudness / onset rate / brightness; [AutoDjPlanner] ranks them within a pool. */
    val rms: Float,
    val flux: Float,
    val bright: Float,
    /** First downbeat: where this song starts when it is mixed in. */
    val mixInMs: Long,
    /** End of the intro: the incoming song should be fully in by here. */
    val introEndMs: Long,
    /** Start of the outro: where the next song starts coming in. */
    val mixOutMs: Long,
    /** Where the music stops (a silent tail is not part of the song). */
    val endMs: Long,
    /** Phrase boundaries from [mixOutMs] on: the places a blend out of this song may start. */
    val outPhrasesMs: List<Long> = emptyList(),
    /** Phrase boundaries from [mixInMs] to [introEndMs]: the cue points this song may start from. */
    val inPhrasesMs: List<Long> = emptyList(),
    /**
     * True when [mixOutMs] is the start of a real outro (clearly quieter than the song's peak):
     * the blend starts there and the rest of the outro is left behind, the way a DJ leaves a song.
     */
    val hasOutro: Boolean = false,
    /** 0..1: how much the song behaves like riddim. */
    val riddim: Float = 0f,
    /** How the drops use the spectrum and the bar; null for songs analysed before this was measured. */
    val mix: SongMap.Mix? = null,
    /**
     * Where a mashup leaves this song: the phrase on which its first drop ends. -1 when the song
     * has no such point well before its outro, and is then left at [mixOutMs] as usual.
     */
    val mashOutMs: Long = -1,
    /** Where the run-up to the first drop starts (its build), on a phrase; -1 without a drop. */
    val dropInMs: Long = -1,
    /** End of the last drop, on a phrase: everything after it is wind-down; -1 when unusable. */
    val dropOutMs: Long = -1,
    /** Where the first drop lands, on a phrase; -1 without a drop. */
    val dropStartMs: Long = -1,
    /** Share of the song that is drop, 0..1. */
    val dropShare: Float = 0f,
) {
    val beatMs: Float get() = 60_000f / bpm.coerceAtLeast(1f)
}

/** A phrase-aligned transition from one song to the next. */
data class MixPlan(
    /** Position in the outgoing song where the blend starts. */
    val transitionPointMs: Long,
    /** Position in the incoming song where it starts playing. */
    val startPositionMs: Long,
    val durationMs: Int,
    /** Speed applied to the incoming song so its beats match the outgoing one (1 = unchanged). */
    val tempoRatio: Float,
    val bassSwap: Boolean,
    /** Blend length in bars of the outgoing song. */
    val bars: Int,
    /** How well the two songs layer; null when either has no drop profile. */
    val pairing: Pairing? = null,
    /**
     * Two songs that fit well are played together: both stay up through the middle of the blend,
     * split by frequency as [pairing] says, instead of one fading straight into the other.
     */
    val layered: Boolean = false,
    /** Effect the outgoing song leaves through; never set on a layered blend. */
    val fx: BlendFx = BlendFx.NONE,
    /** One beat of the outgoing song, in milliseconds, for effects that run in time with it. */
    val beatMs: Float = 500f,
    /** Mashup blend: the incoming song's intro and build play over the outgoing song's drums and bass. */
    val mashup: Boolean = false,
)

/** How a set moves between songs, beyond a plain outro-to-intro blend. */
data class BlendStyle(
    /** Come in on the build before the incoming song's first drop. */
    val enterAtBuild: Boolean = false,
    /** Leave a song when its last drop is over. */
    val leaveAfterDrops: Boolean = false,
    /** Leave a song when its first drop is over. */
    val leaveAfterFirstDrop: Boolean = false,
) {
    /** Where [p] is left under this style when nothing else decides it. */
    fun outPoint(p: TrackProfile): Long = when {
        leaveAfterFirstDrop && p.mashOutMs > 0 -> p.mashOutMs
        (leaveAfterFirstDrop || leaveAfterDrops) && p.dropOutMs > 0 -> p.dropOutMs
        else -> p.mixOutMs
    }
}

/**
 * The effect for a blend on Auto. [needed] is what the pair calls for by itself (echo for beats that
 * cannot be matched, reverb for two songs that fight, or nothing).
 *
 * Effects the user asked for are used on every blend they fit, in turn; the one the pair needs goes
 * first when it is among them. Without any, the needed effect is used, or the nearest cover that is
 * not ruled out.
 */
internal fun autoFx(needed: BlendFx, tempoMatched: Boolean, include: Set<BlendFx>, exclude: Set<BlendFx>, turn: Int): BlendFx {
    // handing bands over needs both songs on the same beat
    fun fits(fx: BlendFx) = tempoMatched || (fx != BlendFx.LOW_SWAP && fx != BlendFx.BAND_SWAP)
    val asked = BlendFx.entries.filter { it != BlendFx.NONE && it in include && it !in exclude && fits(it) }
    if (asked.isNotEmpty()) return if (needed in asked) needed else asked[turn.mod(asked.size)]
    if (needed == BlendFx.NONE) return BlendFx.NONE
    return listOf(needed, BlendFx.REVERB, BlendFx.FILTER_OUT, BlendFx.ECHO).firstOrNull { it !in exclude } ?: BlendFx.NONE
}

/** Which effects Auto DJ may put on its blends. */
enum class BlendFxChoice {
    /** Echo where the beats cannot be matched, reverb where the two songs fight, nothing otherwise. */
    AUTO,
    OFF,
    ECHO,
    REVERB,
    LOW_SWAP,
    BAND_SWAP,
    FILTER_OUT,
}

/**
 * How well two songs layer on top of each other, from their drops.
 * @param ratio 0..1 overall: 1 means they fit together like parts of one song.
 * @param sub 1 when the sub-bass notes agree, 0.5 a fifth apart or unknown, 0 when they clash.
 * @param rhythm 0..1: how much the hits of one fall into the gaps of the other.
 * @param spectrum 0..1: how differently the two use the frequency bands.
 * @param lowsFromOutgoing which song should carry the sub and bass while both play;
 *   [midsFromOutgoing] and [highsFromOutgoing] likewise for 160 Hz-1.6 kHz and above.
 */
data class Pairing(
    val ratio: Float,
    val sub: Float,
    val rhythm: Float,
    val spectrum: Float,
    val lowsFromOutgoing: Boolean,
    val midsFromOutgoing: Boolean,
    val highsFromOutgoing: Boolean,
)

object MixPoints {
    private const val BEATS_PER_PHRASE = 16
    /** A section this quiet relative to the song is a tail, not something to mix over. */
    private const val SILENT_SECTION_ENERGY = 0.15f
    /** An outro is a real one when it is at most this fraction of the loudest section. */
    private const val OUTRO_MAX_ENERGY = 0.8f
    /** A longer outro than this is only left at its start when it is as quiet as a fade. */
    private const val OUTRO_MAX_BARS = 24f
    private const val FADE_OUTRO_ENERGY = 0.5f

    /**
     * Builds a profile from an analysed song map. Tags win over the analysis for the key
     * (they were usually set by DJ software); the analysed key is only used when it is clear.
     */
    fun profile(
        songId: String,
        artist: String,
        durationMs: Long,
        map: SongMap,
        tagKey: String? = null,
    ): TrackProfile? {
        if (map.bpm < 40f || map.beats.size < 32) return null
        val beatMs = 60_000f / map.bpm
        val phraseMs = beatMs * BEATS_PER_PHRASE
        val mapEndMs = (map.duration * 1000f).roundToLong()
        val total = if (durationMs > 0) minOf(durationMs, mapEndMs.takeIf { it > 0 } ?: durationMs) else mapEndMs
        if (total < 30_000) return null
        val phrases = map.phrases.map { (it * 1000f).roundToLong() }.filter { it in 0..total }

        fun snap(t: Long): Long = phrases.minByOrNull { abs(it - t) } ?: t

        // the music ends where a silent tail starts
        val last = map.sections.lastOrNull()
        val endMs = if (last != null && last.energy < SILENT_SECTION_ENERGY && last.start > map.duration * 0.5f) {
            (last.start * 1000f).roundToLong()
        } else {
            total
        }

        val mixIn = phrases.firstOrNull()?.takeIf { it < phraseMs } ?: 0L

        val first = map.sections.firstOrNull()
        val introEnd = if (first != null && first.kind == "intro" && first.end * 1000f < total * 0.4f) {
            snap((first.end * 1000f).roundToLong())
        } else {
            snap(mixIn + (phraseMs * 2).roundToLong())
        }.coerceAtLeast(mixIn + (beatMs * 8).roundToLong())

        val peak = map.sections.maxOfOrNull { it.energy } ?: 1f
        // a section labelled outro that is as loud as the rest is still the song, not a way out of it
        val outro = map.sections.lastOrNull {
            it.kind == "outro" && it.energy >= SILENT_SECTION_ENERGY && it.energy <= peak * OUTRO_MAX_ENERGY
        }
        val outroStart = outro?.let { (it.start * 1000f).roundToLong() }
        val minOut = (total * 0.5f).toLong()
        val hasOutro = outroStart != null && outroStart in minOut until endMs - (beatMs * 8).toLong()
        // A long "outro" that is only somewhat quieter is usually the last verse or a second
        // breakdown; leaving at its start would drop a quarter of the song. Leave 16 bars before
        // the end instead. A long outro that is much quieter (a fade or ambient tail) is left at once.
        val outroBars = if (hasOutro) (endMs - outroStart!!) / (beatMs * 4) else 0f
        val longLoudOutro = hasOutro && outroBars > OUTRO_MAX_BARS && outro!!.energy > peak * FADE_OUTRO_ENERGY
        val mixOut = if (longLoudOutro) {
            snap(endMs - (phraseMs * 4).roundToLong()).coerceAtLeast(snap(outroStart!!))
        } else if (hasOutro) {
            snap(outroStart!!)
        } else {
            // no usable outro: the last phrase boundary that still leaves 8 bars of music
            val latest = endMs - (phraseMs * 2).roundToLong()
            phrases.lastOrNull { it <= latest && it >= minOut } ?: (endMs - 10_000L).coerceAtLeast(minOut)
        }

        val tag = AutoMixCamelotClassifier.parseToCamelotKey(tagKey)
        val camelot = when {
            tag.isValid -> tag.toString()
            map.camelot != null && map.keyConfidence >= 0.1f -> map.camelot
            else -> null
        }
        return TrackProfile(
            songId = songId,
            artist = artist,
            durationMs = total,
            bpm = map.bpm,
            camelot = camelot,
            keyName = if (tag.isValid) tagKey?.trim() else map.key?.takeIf { camelot != null },
            rms = map.rms,
            flux = map.flux,
            bright = map.bright,
            mixInMs = mixIn,
            introEndMs = introEnd,
            mixOutMs = mixOut,
            endMs = endMs,
            outPhrasesMs = phrases.filter { it in mixOut until endMs },
            inPhrasesMs = phrases.filter { it in mixIn..introEnd },
            hasOutro = hasOutro,
            riddim = map.riddim,
            mix = map.mix,
            mashOutMs = mashOut(map, ::snap, introEnd, mixOut, beatMs),
            dropInMs = dropIn(map, ::snap, mixIn, beatMs),
            dropOutMs = dropOut(map, ::snap, introEnd, mixOut, beatMs),
            dropStartMs = map.sections.firstOrNull { it.kind == "drop" }?.let { snap((it.start * 1000f).roundToLong()) } ?: -1,
            dropShare = if (total > 0) {
                (map.sections.filter { it.kind == "drop" }.sumOf { (it.end - it.start).toDouble() } * 1000.0 / total).toFloat().coerceIn(0f, 1f)
            } else {
                0f
            },
        )
    }

    /** Start of the build that leads into the first drop; without a build, 8 bars before the drop. */
    private fun dropIn(map: SongMap, snap: (Long) -> Long, mixIn: Long, beatMs: Float): Long {
        val i = map.sections.indexOfFirst { it.kind == "drop" }
        if (i < 0) return -1
        val lead = if (i > 0 && map.sections[i - 1].kind == "build") {
            (map.sections[i - 1].start * 1000f).roundToLong()
        } else {
            (map.sections[i].start * 1000f).roundToLong() - (beatMs * 32).toLong()
        }
        return snap(lead).coerceAtLeast(mixIn)
    }

    /** End of the last drop, when that leaves at least 16 bars played and is not past the mix-out. */
    private fun dropOut(map: SongMap, snap: (Long) -> Long, introEnd: Long, mixOut: Long, beatMs: Float): Long {
        val last = map.sections.lastOrNull { it.kind == "drop" } ?: return -1
        val t = snap((last.end * 1000f).roundToLong())
        return if (t >= introEnd + (beatMs * 64).toLong() && t <= mixOut) t else -1
    }

    /**
     * End of the first drop, on a phrase: the song has shown its main idea and can be left.
     * Only used when it leaves at least 16 bars of the song played and sits well before the outro.
     */
    private fun mashOut(map: SongMap, snap: (Long) -> Long, introEnd: Long, mixOut: Long, beatMs: Float): Long {
        val drop = map.sections.firstOrNull { it.kind == "drop" } ?: return -1
        val after = map.sections.firstOrNull { it.start >= drop.end - 0.5f && it.kind != "drop" } ?: return -1
        val t = snap((after.start * 1000f).roundToLong())
        val bar = beatMs * 4
        return if (t >= introEnd + (bar * 16).toLong() && t <= mixOut - (bar * 16).toLong()) t else -1
    }

    /**
     * Plans the blend from [a] into [b]: [b] starts on its first downbeat, and the blend lasts a
     * whole number of phrases that fits both [a]'s outro and [b]'s intro. The blend starts on the
     * last phrase of [a]'s outro that still leaves room for it, so a long outro is played, not cut.
     */
    /**
     * @param fxInclude with [fxChoice] on Auto: effects to use wherever they fit, taken in turn by [turn].
     * @param fxExclude with [fxChoice] on Auto: effects never to use.
     */
    fun plan(
        a: TrackProfile,
        b: TrackProfile,
        maxBars: Int = 8,
        fxChoice: BlendFxChoice = BlendFxChoice.AUTO,
        mashup: Boolean = false,
        fxInclude: Set<BlendFx> = emptySet(),
        fxExclude: Set<BlendFx> = emptySet(),
        turn: Int = 0,
        style: BlendStyle = BlendStyle(),
    ): MixPlan {
        val tempoRatio = SmartTransitionPlanner.findSafeTempoRatio(a.bpm, b.bpm)
        val tempoMatched = abs(bestTempoRatio(a.bpm, b.bpm) - 1f) <= 0.06f
        // a mashup leaves a song when its first drop is over; it needs matched beats to sit on
        val mash = mashup && tempoMatched && a.mashOutMs > 0
        // drop-driven sets do not play a song out: they leave once its drops (or its first) are over
        val dropOut = when {
            style.leaveAfterFirstDrop && a.mashOutMs > 0 -> a.mashOutMs
            style.leaveAfterFirstDrop || style.leaveAfterDrops -> a.dropOutMs
            else -> -1
        }
        val early = !mash && dropOut > 0
        val outMs = if (mash) a.mashOutMs else if (early) dropOut else a.mixOutMs
        // An early exit blends over the end of the drop, not after it: the blend finishes as the
        // drop does, so the room for it is the drop itself, not what follows.
        val outBeats = if (early) (outMs - a.introEndMs).coerceAtLeast(0) / a.beatMs else (a.endMs - outMs) / a.beatMs
        // ... and the next song comes in on the run-up to its first drop, which lands as the blend
        // ends: one drop hands over to the next with no quiet stretch between them
        val enter = style.enterAtBuild && b.dropStartMs > b.mixInMs
        val inBeats = ((if (enter) b.dropStartMs else b.introEndMs) - b.mixInMs) / b.beatMs
        // beats that cannot be matched clash when layered: keep that blend short
        val pairing = pairing(a, b)
        // songs that fight each other get a short blend even when their tempos match
        val cap = when {
            !tempoMatched -> 8
            pairing != null && pairing.ratio < LOW_PAIRING -> minOf(maxBars * 4, 16)
            mash -> maxOf(maxBars, 16) * 4
            else -> maxBars * 4
        }
        val room = minOf(outBeats, inBeats, cap.toFloat())
        val beats = when {
            room >= BEATS_PER_PHRASE -> (floor(room / BEATS_PER_PHRASE) * BEATS_PER_PHRASE).toInt()
            room >= 8f -> 8
            else -> 4
        }
        val durationMs = (beats * a.beatMs).roundToInt()
            .coerceAtMost((if (early) outMs - a.introEndMs else a.endMs - outMs).toInt().coerceAtLeast(1_000))
        // detected phrases are not exactly 16 nominal beats apart: a phrase that misses the
        // ideal start by under a beat is still the right one, and the blend is trimmed to fit
        val latest = a.endMs - durationMs + a.beatMs.roundToLong()
        val phraseMs = a.beatMs * BEATS_PER_PHRASE
        // out cue: the start of a real outro; without one, the last phrase that fits before the end
        val point = if (early) outMs - durationMs else if (mash || a.hasOutro) outMs else (a.outPhrasesMs.lastOrNull { it <= latest }
            ?: (a.mixOutMs + (floor((latest - a.mixOutMs) / phraseMs).coerceAtLeast(0f) * phraseMs).roundToLong()))
            .coerceAtLeast(a.mixOutMs)
        // in cue: the phrase that puts the end of the incoming intro (its build or drop) at the end
        // of the blend, so a long intro is not played in full after the outgoing song has left
        val wanted = b.introEndMs - (beats * b.beatMs).roundToLong()
        val start = if (enter) {
            // the blend ends as the drop lands
            (b.dropStartMs - (beats * b.beatMs).roundToLong()).coerceAtLeast(b.mixInMs)
        } else {
            b.inPhrasesMs.minByOrNull { abs(it - wanted) }?.takeIf { it >= b.mixInMs } ?: b.mixInMs
        }
        // a mashup layers every pair that does not outright clash; elsewhere only pairs that fit well
        val layered = tempoMatched && durationMs >= 6_000 && if (mash) {
            pairing == null || pairing.ratio >= LOW_PAIRING
        } else {
            pairing != null && pairing.ratio >= HIGH_PAIRING
        }
        val fx = when {
            // two songs that sit together are left clean, and an effect needs a few seconds to be heard
            layered || durationMs < 3_000 -> BlendFx.NONE
            fxChoice == BlendFxChoice.OFF -> BlendFx.NONE
            fxChoice == BlendFxChoice.ECHO -> BlendFx.ECHO
            fxChoice == BlendFxChoice.REVERB -> BlendFx.REVERB
            // handing bands over needs both songs on the same beat; without that it is a plain blend
            fxChoice == BlendFxChoice.LOW_SWAP -> if (tempoMatched) BlendFx.LOW_SWAP else BlendFx.NONE
            fxChoice == BlendFxChoice.BAND_SWAP -> if (tempoMatched) BlendFx.BAND_SWAP else BlendFx.NONE
            fxChoice == BlendFxChoice.FILTER_OUT -> BlendFx.FILTER_OUT
            else -> {
                val needed = when {
                    // beats that cannot be lined up: the echo covers the clash a straight fade would expose
                    !tempoMatched -> BlendFx.ECHO
                    // matched tempo but the two songs fight: wash one out as the other arrives
                    pairing != null && pairing.ratio < LOW_PAIRING -> BlendFx.REVERB
                    else -> BlendFx.NONE
                }
                autoFx(needed, tempoMatched, fxInclude, fxExclude, turn)
            }
        }
        return MixPlan(
            transitionPointMs = point,
            startPositionMs = start.coerceAtLeast(b.mixInMs),
            durationMs = durationMs.coerceAtMost((a.endMs - point).toInt().coerceAtLeast(1_000)),
            tempoRatio = tempoRatio,
            bassSwap = tempoMatched && durationMs >= 3_500,
            bars = beats / 4,
            pairing = pairing,
            layered = layered,
            fx = fx,
            beatMs = a.beatMs,
            mashup = mash && layered,
        )
    }

    /** Below this pairing ratio two songs are only blended briefly. */
    private const val LOW_PAIRING = 0.3f

    /** From this pairing ratio two songs are layered for the length of the blend. */
    private const val HIGH_PAIRING = 0.6f

    /** Hits of one song falling into the gaps of the other: 0 same rhythm, 1 fully interleaved. */
    private fun interlock(x: FloatArray, y: FloatArray): Float {
        var shared = 0f
        var either = 0f
        for (i in x.indices) {
            shared += minOf(x[i], y[i])
            either += maxOf(x[i], y[i])
        }
        return if (either > 1e-6f) 1f - shared / either else 0f
    }

    /**
     * How well [a] and [b] layer, from their drop profiles: sub notes, rhythm grids and band
     * balance. Null when either song has no profile. The scales come from the spread seen
     * across a reference set of songs (interlock rarely passes 0.4, band difference 0.08).
     */
    fun pairing(a: TrackProfile, b: TrackProfile): Pairing? {
        val x = a.mix ?: return null
        val y = b.mix ?: return null
        val sub = if (x.subNote < 0 || y.subNote < 0) {
            0.5f
        } else {
            when (((x.subNote - y.subNote) % 12 + 12) % 12) {
                0 -> 1f
                5, 7 -> 0.5f
                else -> 0f
            }
        }
        val rhythm = (
            0.30f * (interlock(x.low, y.low) / 0.4f).coerceAtMost(1f) +
                0.45f * (interlock(x.mid, y.mid) / 0.4f).coerceAtMost(1f) +
                0.25f * (interlock(x.high, y.high) / 0.4f).coerceAtMost(1f)
            )
        var overlap = 0f
        for (i in x.bands.indices) overlap += minOf(x.bands[i], y.bands[i])
        val spectrum = ((1f - overlap) / 0.08f).coerceIn(0f, 1f)
        val tempo = if (abs(bestTempoRatio(a.bpm, b.bpm) - 1f) <= 0.06f) 1f else 0.3f
        return Pairing(
            ratio = (tempo * (0.35f * sub + 0.45f * rhythm + 0.20f * spectrum)).coerceIn(0f, 1f),
            sub = sub,
            rhythm = rhythm,
            spectrum = spectrum,
            // each range goes to the song that has more of it
            lowsFromOutgoing = x.bands[0] + x.bands[1] >= y.bands[0] + y.bands[1],
            midsFromOutgoing = x.bands[2] + x.bands[3] >= y.bands[2] + y.bands[3],
            highsFromOutgoing = x.bands[4] + x.bands[5] >= y.bands[4] + y.bands[5],
        )
    }

    /** Speed for [toBpm] to match [fromBpm], allowing half and double time. */
    fun bestTempoRatio(fromBpm: Float, toBpm: Float): Float =
        listOf(0.5f, 1f, 2f).map { fromBpm / (toBpm * it) }.minByOrNull { abs(it - 1f) } ?: 1f

    /**
     * Harmonic distance between two Camelot codes: 0 same key, small for neighbours on the
     * wheel (the mixes that sound in key), 1 for a clash. Unknown keys sit in the middle.
     */
    fun keyCost(a: String?, b: String?): Float {
        val ka = parseCamelot(a)
        val kb = parseCamelot(b)
        if (ka == null || kb == null) return 0.5f
        val step = ((kb.first - ka.first) % 12 + 12) % 12
        val sameMode = ka.second == kb.second
        return when {
            step == 0 && sameMode -> 0f
            step == 0 -> 0.2f // relative major / minor
            sameMode && (step == 1 || step == 11) -> 0.15f // a fifth up or down
            sameMode && step == 2 -> 0.45f // two steps up: the "energy boost" mix
            sameMode && step == 7 -> 0.5f // a semitone up
            else -> 1f
        }
    }

    private fun parseCamelot(code: String?): Pair<Int, Char>? {
        val c = code?.trim()?.uppercase() ?: return null
        if (c.length !in 2..3) return null
        val mode = c.last().takeIf { it == 'A' || it == 'B' } ?: return null
        val n = c.dropLast(1).toIntOrNull()?.takeIf { it in 1..12 } ?: return null
        return n to mode
    }
}
