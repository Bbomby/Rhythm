/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import chromahub.rhythm.app.shared.data.model.BlendFx
import chromahub.rhythm.app.visualizer.SongMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DropSetTest {
    // 120 BPM: a bar is 2 s. intro 16 bars, build 8, drop 32, break 16, drop 24, outro 16
    private fun song(id: String, dropEnergy: Float = 0.9f, short: Boolean = false): TrackProfile {
        val bar = 2f
        val parts = if (short) {
            listOf(Triple(0, 48, "intro"), Triple(48, 56, "build"), Triple(56, 64, "drop"), Triple(64, 96, "break"), Triple(96, 112, "outro"))
        } else {
            listOf(Triple(0, 16, "intro"), Triple(16, 24, "build"), Triple(24, 56, "drop"), Triple(56, 72, "break"), Triple(72, 96, "drop"), Triple(96, 112, "outro"))
        }
        val map = SongMap(
            bpm = 120f, duration = 112 * bar, beats = FloatArray(448) { it * 0.5f }, downbeats = FloatArray(112) { it * bar },
            phrases = FloatArray(28) { it * 4 * bar },
            sections = parts.map { SongMap.Section(it.first * bar, it.second * bar, if (it.third == "drop") dropEnergy else 0.5f, it.third) },
            version = 3, key = null, camelot = "8A", keyConfidence = 0.3f, rms = 0.3f, flux = 200f, bright = 0.2f,
        )
        return MixPoints.profile(id, id, 0, map)!!
    }

    @Test
    fun aProfileKnowsItsBuildAndTheEndOfItsLastDrop() {
        val p = song("a")
        assertEquals(32_000L, p.dropInMs)
        assertEquals(192_000L, p.dropOutMs)
        assertEquals(48_000L, p.dropStartMs)
        assertEquals(112_000L, p.mashOutMs)
        assertEquals(0.5f, p.dropShare, 0.01f)
    }

    @Test
    fun dropHeavyLeavesAfterTheLastDropAndComesInOnTheBuild() {
        val plan = MixPoints.plan(song("a"), song("b"), maxBars = 8, style = BlendStyle(enterAtBuild = true, leaveAfterDrops = true))
        // an 8-bar blend over the end of the last drop: it finishes as that drop does (192 s) ...
        assertEquals(176_000L, plan.transitionPointMs)
        assertEquals(16_000, plan.durationMs)
        // ... and as the next song's drop lands (48 s), its build having played underneath
        assertEquals(32_000L, plan.startPositionMs)
    }

    @Test
    fun neverStopLeavesAfterTheFirstDrop() {
        val plan = MixPoints.plan(song("a"), song("b"), maxBars = 8, style = BlendStyle(enterAtBuild = true, leaveAfterFirstDrop = true))
        assertEquals(96_000L, plan.transitionPointMs)
        assertEquals(32_000L, plan.startPositionMs)
    }

    @Test
    fun aNeverStopSetPutsAnEffectOnItsBlendsAndRespectsRuledOutOnes() {
        val pool = (1..8).map { song("s$it") }
        val mix = AutoDjPlanner.generate(null, pool, AutoDjOptions(targetMinutes = 20, arcs = listOf(EnergyArc.NEVER_STOP), fxExclude = setOf(BlendFx.ECHO)), Random(1))
        assertEquals(EnergyArc.NEVER_STOP, mix.arc)
        assertTrue(mix.blends.isNotEmpty())
        assertTrue(mix.blends.all { it.layered || it.fx != BlendFx.NONE })
        assertTrue(mix.blends.none { it.fx == BlendFx.ECHO })
        assertTrue(mix.blends.all { it.transitionPointMs == 96_000L })
    }

    @Test
    fun aDropHeavySetPrefersSongsThatAreMostlyDrop() {
        val pool = (1..4).map { song("drop$it") } + (1..4).map { song("thin$it", short = true) }
        val mix = AutoDjPlanner.generate(null, pool, AutoDjOptions(targetMinutes = 8, arcs = listOf(EnergyArc.DROP_HEAVY)), Random(3))
        assertTrue(mix.order.size >= 2)
        assertTrue(mix.order.take(3).all { it.songId.startsWith("drop") })
    }
}
