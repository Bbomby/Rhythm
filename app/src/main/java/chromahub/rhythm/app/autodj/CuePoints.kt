/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import chromahub.rhythm.app.visualizer.SongMap
import kotlin.math.ceil
import kotlin.math.roundToLong

/** One part of a song (intro, build, drop, break, outro). Its start is a cue point. */
data class CueSection(val startMs: Long, val endMs: Long, val kind: String, val energy: Float)

/** What comes up next in a song: [kind] starts in [bars] bars, or the current drop ends then. */
data class CueCountdown(val kind: String, val bars: Int, val endsCurrent: Boolean)

/**
 * The parts of a song and the points a DJ would jump to or mix at, taken from its analysis.
 * Times are song time in ms.
 */
data class CueSheet(
    val durationMs: Long,
    val beatMs: Float,
    val sections: List<CueSection>,
    val phrasesMs: List<Long>,
) {
    /** Cue points: the start of every part. */
    val cuesMs: List<Long> get() = sections.map { it.startMs }

    fun sectionAt(positionMs: Long): CueSection? =
        sections.lastOrNull { positionMs >= it.startMs } ?: sections.firstOrNull()

    /**
     * What to announce at [positionMs]: inside a drop, when it ends; otherwise what starts next.
     * Null when nothing changes within [withinBars] bars, or in the last part of the song.
     */
    fun countdown(positionMs: Long, withinBars: Int = 16): CueCountdown? {
        val i = sections.indexOfLast { positionMs >= it.startMs }
        if (i < 0 || i >= sections.lastIndex) return null
        val now = sections[i]
        val next = sections[i + 1]
        val bars = ceil((next.startMs - positionMs) / (beatMs * 4f)).toInt()
        if (bars < 1 || bars > withinBars) return null
        return if (now.kind == "drop") {
            CueCountdown(now.kind, bars, endsCurrent = true)
        } else {
            CueCountdown(next.kind, bars, endsCurrent = false)
        }
    }
}

object CuePoints {
    /** Parts shorter than this are noise from the section detector and are folded into a neighbour. */
    private const val MIN_SECTION_BARS = 2f

    fun sheet(map: SongMap): CueSheet? {
        if (map.bpm < 40f || map.sections.isEmpty()) return null
        val beatMs = 60_000f / map.bpm
        val durationMs = (map.duration * 1000f).roundToLong()
        val merged = mutableListOf<CueSection>()
        for (s in map.sections) {
            val start = (s.start * 1000f).roundToLong()
            val end = (s.end * 1000f).roundToLong()
            if (end <= start) continue
            val last = merged.lastOrNull()
            val tooShort = (end - start) < beatMs * 4 * MIN_SECTION_BARS
            if (last != null && (last.kind == s.kind || tooShort)) {
                // same part continuing, or a sliver: extend the part before it
                val len = (last.endMs - last.startMs).toFloat()
                val w = len / (len + (end - start))
                merged[merged.lastIndex] = last.copy(endMs = end, energy = last.energy * w + s.energy * (1f - w))
            } else {
                merged += CueSection(start, end, s.kind, s.energy)
            }
        }
        if (merged.isEmpty()) return null
        return CueSheet(durationMs, beatMs, merged, map.phrases.map { (it * 1000f).roundToLong() })
    }
}
