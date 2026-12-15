/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import chromahub.rhythm.app.visualizer.SongMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CuePointsTest {
    // 120 BPM: a bar is 2 s
    private fun map(vararg parts: Triple<Float, Float, String>) = SongMap(
        bpm = 120f, duration = parts.last().second, beats = FloatArray(0), downbeats = FloatArray(0),
        phrases = FloatArray((parts.last().second / 16f).toInt()) { it * 16f },
        sections = parts.map { SongMap.Section(it.first, it.second, if (it.third == "drop") 0.9f else 0.5f, it.third) },
        version = 3, key = null, camelot = null, keyConfidence = 0f, rms = 0.3f, flux = 200f, bright = 0.2f,
    )

    private val sheet = CuePoints.sheet(
        map(
            Triple(0f, 32f, "intro"), Triple(32f, 48f, "build"), Triple(48f, 80f, "drop"),
            Triple(80f, 112f, "drop"), Triple(112f, 113f, "build"), Triple(113f, 144f, "break"), Triple(144f, 176f, "outro"),
        ),
    )!!

    @Test
    fun partsOfTheSameKindAreJoinedAndSliversFolded() {
        assertEquals(listOf("intro", "build", "drop", "break", "outro"), sheet.sections.map { it.kind })
        assertEquals(listOf(0L, 32_000L, 48_000L, 113_000L, 144_000L), sheet.cuesMs)
        assertEquals(113_000L, sheet.sections[2].endMs)
        assertEquals("drop", sheet.sectionAt(100_000)!!.kind)
    }

    @Test
    fun theCountdownSaysWhatStartsOrWhenTheDropEnds() {
        // 8 s before the drop = 4 bars
        assertEquals(CueCountdown("drop", 4, endsCurrent = false), sheet.countdown(40_000))
        // inside the drop, 14 s before it ends = 7 bars
        assertEquals(CueCountdown("drop", 7, endsCurrent = true), sheet.countdown(99_000))
        // far from any change, and in the last part: nothing to announce
        assertNull(sheet.countdown(50_000))
        assertNull(sheet.countdown(150_000))
        // the bar that is under way counts
        assertEquals(1, sheet.countdown(47_500)!!.bars)
    }

    @Test
    fun aSongWithoutPartsHasNoSheet() {
        assertNull(CuePoints.sheet(map(Triple(0f, 100f, "drop")).copy(sections = emptyList())))
    }
}
