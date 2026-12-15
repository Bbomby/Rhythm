/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import chromahub.rhythm.app.shared.data.model.BlendFx
import chromahub.rhythm.app.visualizer.SongMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class AutoDjPlannerTest {
    /** A 4/4 song with a 16-bar intro, a body and a 16-bar outro, at a steady tempo. */
    private fun map(bpm: Float, bars: Int = 128, camelot: String? = "8A", keyConf: Float = 0.3f, silentTailS: Float = 0f): SongMap {
        val beat = 60f / bpm
        val beats = FloatArray(bars * 4) { it * beat }
        val downbeats = FloatArray(bars) { it * 4 * beat }
        val phrases = FloatArray(bars / 4) { it * 16 * beat }
        val music = bars * 4 * beat
        val introEnd = 64 * beat
        val outroStart = music - 64 * beat
        val sections = mutableListOf(
            SongMap.Section(0f, introEnd, 0.5f, "intro"),
            SongMap.Section(introEnd, outroStart, 0.9f, "drop"),
            SongMap.Section(outroStart, music, 0.5f, "outro"),
        )
        if (silentTailS > 0f) sections += SongMap.Section(music, music + silentTailS, 0.01f, "outro")
        return SongMap(
            bpm = bpm, duration = music + silentTailS, beats = beats, downbeats = downbeats, phrases = phrases,
            sections = sections, version = 3, key = "Am", camelot = camelot, keyConfidence = keyConf, rms = 0.3f, flux = 200f, bright = 0.25f,
        )
    }

    private fun profile(id: String, bpm: Float, camelot: String? = "8A", artist: String = id, rms: Float = 0.3f) =
        MixPoints.profile(id, artist, 0, map(bpm, camelot = camelot))!!.copy(rms = rms, flux = rms * 600f)

    @Test
    fun mixPointsSitOnTheIntroAndOutroPhrases() {
        val p = MixPoints.profile("a", "x", 0, map(120f))!!
        assertEquals(0L, p.mixInMs)
        assertEquals(32_000L, p.introEndMs) // 16 bars at 120 BPM
        assertEquals(256_000L - 32_000L, p.mixOutMs)
        assertEquals(256_000L, p.endMs)
        assertEquals("8A", p.camelot)
    }

    @Test
    fun aSilentTailIsNotMixedOver() {
        val p = MixPoints.profile("a", "x", 0, map(120f, silentTailS = 12f))!!
        assertEquals(256_000L, p.endMs)
        assertEquals(224_000L, p.mixOutMs)
    }

    @Test
    fun anUnclearAnalysedKeyIsNotUsedButATagIs() {
        assertNull(MixPoints.profile("a", "x", 0, map(120f, keyConf = 0.04f))!!.camelot)
        assertEquals("6A", MixPoints.profile("a", "x", 0, map(120f, keyConf = 0.04f), tagKey = "6A")!!.camelot)
    }

    @Test
    fun tooShortOrBeatlessSongsHaveNoProfile() {
        assertNull(MixPoints.profile("a", "x", 0, map(120f, bars = 8)))
        assertNull(MixPoints.profile("a", "x", 0, map(120f).copy(bpm = 0f)))
    }

    @Test
    fun blendRunsFromTheOutroCueIntoTheIncomingIntroCue() {
        val a = profile("a", 126f)
        val b = profile("b", 124f)
        val plan = MixPoints.plan(a, b, maxBars = 8)
        // out cue: the start of the (quieter) outro
        assertTrue(a.hasOutro)
        assertEquals(a.mixOutMs, plan.transitionPointMs)
        // in cue: 8 bars before the end of the 16-bar intro, so the drop lands as the blend ends
        assertEquals((b.introEndMs - 32 * b.beatMs).toDouble(), plan.startPositionMs.toDouble(), 2.0)
        assertTrue(plan.startPositionMs in b.inPhrasesMs)
        assertEquals(8, plan.bars)
        assertEquals((32 * a.beatMs).toInt().toDouble(), plan.durationMs.toDouble(), 2.0)
        assertEquals(126f / 124f, plan.tempoRatio, 0.001f)
        assertTrue(plan.bassSwap)
    }

    @Test
    fun aLoudOutroIsPlayedToTheEnd() {
        val m = map(126f)
        val loud = m.copy(sections = m.sections.map { if (it.kind == "outro") it.copy(energy = 0.85f) else it })
        val a = MixPoints.profile("a", "x", 0, loud)!!
        assertTrue(!a.hasOutro)
        val plan = MixPoints.plan(a, profile("b", 124f), maxBars = 8)
        assertEquals((a.endMs - plan.durationMs).toDouble(), plan.transitionPointMs.toDouble(), a.beatMs.toDouble())
    }

    @Test
    fun aLongOutroIsOnlyLeftAtItsStartWhenItIsAFade() {
        val m = map(120f) // 128 bars, 256 s
        fun withOutro(energy: Float) = m.copy(sections = listOf(
            SongMap.Section(0f, 32f, 0.5f, "intro"),
            SongMap.Section(32f, 160f, 0.9f, "drop"),
            SongMap.Section(160f, 256f, energy, "outro"), // 48 bars
        ))
        // somewhat quieter: probably still the song, so leave 16 bars before the end
        val verse = MixPoints.profile("a", "x", 0, withOutro(0.6f))!!
        assertEquals(256_000L - 32_000L, verse.mixOutMs)
        // as quiet as a fade: leave where it starts
        val fade = MixPoints.profile("a", "x", 0, withOutro(0.3f))!!
        assertEquals(160_000L, fade.mixOutMs)
    }

    private fun mix(subNote: Int, hits: Set<Int>, bands: FloatArray = FloatArray(6) { 1f / 6f }): SongMap.Mix {
        val grid = FloatArray(16) { if (it in hits) 1f else 0.1f }
        return SongMap.Mix(bands, grid, grid, grid, repetition = 0.8f, sparse = 0.3f, stab = 0.3f, subNote = subNote, subSteady = 0.7f)
    }

    @Test
    fun pairingRewardsMatchingSubsAndInterlockingRhythms() {
        val onBeats = setOf(0, 4, 8, 12)
        val offBeats = setOf(2, 6, 10, 14)
        val a = profile("a", 145f).copy(mix = mix(28, onBeats))
        val same = MixPoints.pairing(a, profile("b", 145f).copy(mix = mix(28, onBeats)))!!
        val interlocked = MixPoints.pairing(a, profile("b", 145f).copy(mix = mix(28, offBeats)))!!
        val clashingSub = MixPoints.pairing(a, profile("b", 145f).copy(mix = mix(30, offBeats)))!!
        assertEquals(1f, same.sub)
        assertEquals(0f, same.rhythm, 0.001f)
        assertTrue(interlocked.rhythm > 0.9f)
        assertTrue(interlocked.ratio > same.ratio)
        assertEquals(0f, clashingSub.sub)
        assertTrue(clashingSub.ratio < interlocked.ratio)
        // an octave apart is the same note
        assertEquals(1f, MixPoints.pairing(a, profile("b", 145f).copy(mix = mix(40, onBeats)))!!.sub)
        // no drop profile, no pairing
        assertNull(MixPoints.pairing(a, profile("b", 145f)))
    }

    @Test
    fun aPoorPairingShortensTheBlendAndCostsMoreInTheOrder() {
        val on = setOf(0, 4, 8, 12)
        val a = profile("a", 145f).copy(mix = mix(28, on))
        val good = profile("good", 145f).copy(mix = mix(28, setOf(2, 6, 10, 14)))
        val bad = profile("bad", 145f).copy(mix = mix(30, on))
        assertEquals(8, MixPoints.plan(a, good, maxBars = 8).bars)
        assertEquals(4, MixPoints.plan(a, bad, maxBars = 8).bars)
        assertTrue(AutoDjPlanner.transitionCost(a, good) < AutoDjPlanner.transitionCost(a, bad))
    }

    @Test
    fun blendEffectsAreChosenByHowTheSongsMeet() {
        val on = setOf(0, 4, 8, 12)
        val a = profile("a", 145f).copy(mix = mix(28, on))
        val good = profile("good", 145f).copy(mix = mix(28, setOf(2, 6, 10, 14)))
        val bad = profile("bad", 145f).copy(mix = mix(30, on))
        // layered songs stay clean, songs that fight are washed out, unmatched tempos are echoed out
        assertEquals(BlendFx.NONE, MixPoints.plan(a, good, maxBars = 8).fx)
        assertEquals(BlendFx.REVERB, MixPoints.plan(a, bad, maxBars = 8).fx)
        assertEquals(BlendFx.ECHO, MixPoints.plan(a, profile("slow", 100f), maxBars = 8).fx)
        assertEquals(BlendFx.NONE, MixPoints.plan(a, profile("plain", 145f), maxBars = 8).fx)
        // the choice can be forced, but never onto a layered blend
        assertEquals(BlendFx.NONE, MixPoints.plan(a, bad, maxBars = 8, fxChoice = BlendFxChoice.OFF).fx)
        assertEquals(BlendFx.ECHO, MixPoints.plan(a, profile("plain", 145f), maxBars = 8, fxChoice = BlendFxChoice.ECHO).fx)
        assertEquals(BlendFx.REVERB, MixPoints.plan(a, profile("slow", 100f), maxBars = 8, fxChoice = BlendFxChoice.REVERB).fx)
        assertEquals(BlendFx.NONE, MixPoints.plan(a, good, maxBars = 8, fxChoice = BlendFxChoice.ECHO).fx)
        assertEquals(a.beatMs, MixPoints.plan(a, bad, maxBars = 8).beatMs)
    }

    /** intro 16 bars, drop 32, break 16, drop 32, outro 16 at [bpm]. */
    private fun mashable(id: String, bpm: Float): TrackProfile {
        val beat = 60f / bpm
        val bar = 4 * beat
        val bars = 112
        val m = map(bpm, bars = bars).copy(sections = listOf(
            SongMap.Section(0f, 16 * bar, 0.5f, "intro"),
            SongMap.Section(16 * bar, 48 * bar, 0.9f, "drop"),
            SongMap.Section(48 * bar, 64 * bar, 0.5f, "break"),
            SongMap.Section(64 * bar, 96 * bar, 0.9f, "drop"),
            SongMap.Section(96 * bar, 112 * bar, 0.5f, "outro"),
        ))
        return MixPoints.profile(id, id, 0, m)!!
    }

    @Test
    fun aMashupLeavesASongWhenItsFirstDropIsOverAndLayersTheNextOne() {
        val a = mashable("a", 140f)
        val b = mashable("b", 140f)
        val bar = (a.beatMs * 4).toDouble()
        assertEquals(48 * bar, a.mashOutMs.toDouble(), 2.0)
        val plain = MixPoints.plan(a, b, maxBars = 8)
        assertEquals(a.mixOutMs, plain.transitionPointMs)
        assertTrue(!plain.mashup)
        val mash = MixPoints.plan(a, b, maxBars = 8, mashup = true)
        assertEquals(a.mashOutMs, mash.transitionPointMs)
        assertEquals(16, mash.bars)
        assertTrue(mash.layered && mash.mashup)
        assertEquals(BlendFx.NONE, mash.fx)
        // the incoming drop lands as the blend ends
        assertEquals(b.introEndMs.toDouble(), mash.startPositionMs + mash.durationMs.toDouble(), a.beatMs.toDouble())
        // tempos that cannot be matched are not mashed, and a song with one long drop is left at its outro
        assertTrue(!MixPoints.plan(a, mashable("slow", 100f), maxBars = 8, mashup = true).mashup)
        assertEquals(-1L, profile("one", 140f).mashOutMs)
        // a mashup needs more songs for the same length, and never puts unmatched tempos together first
        val pool = (1..12).map { mashable("s$it", 140f) } + (1..3).map { mashable("x$it", 100f) }
        val opts = AutoDjOptions(targetMinutes = 15, arc = EnergyArc.MASHUP)
        val mix = AutoDjPlanner.generate(a, pool, opts, Random(1))
        val steady = AutoDjPlanner.generate(a, pool, opts.copy(arc = EnergyArc.STEADY), Random(1))
        assertTrue(mix.order.size > steady.order.size)
        assertTrue(mix.blends.take(6).all { it.mashup })
        assertTrue(AutoDjPlanner.transitionCost(a, mashable("slow", 100f), mashup = true) > AutoDjPlanner.transitionCost(a, mashable("slow", 100f)) + 2.5f)
    }

    @Test
    fun bandBlendsNeedMatchedBeats() {
        val a = profile("a", 145f)
        assertEquals(BlendFx.BAND_SWAP, MixPoints.plan(a, profile("b", 146f), fxChoice = BlendFxChoice.BAND_SWAP).fx)
        assertEquals(BlendFx.LOW_SWAP, MixPoints.plan(a, profile("b", 146f), fxChoice = BlendFxChoice.LOW_SWAP).fx)
        assertEquals(BlendFx.NONE, MixPoints.plan(a, profile("b", 100f), fxChoice = BlendFxChoice.BAND_SWAP).fx)
        assertEquals(BlendFx.FILTER_OUT, MixPoints.plan(a, profile("b", 100f), fxChoice = BlendFxChoice.FILTER_OUT).fx)
        assertTrue(BlendFx.BAND_SWAP.isBandBlend && !BlendFx.ECHO.isBandBlend)
    }

    @Test
    fun songsThatFitWellAreLayeredAndTheRestAreNot() {
        val on = setOf(0, 4, 8, 12)
        val a = profile("a", 145f).copy(mix = mix(28, on))
        val good = profile("good", 145f).copy(mix = mix(28, setOf(2, 6, 10, 14)))
        val bad = profile("bad", 145f).copy(mix = mix(30, on))
        assertTrue(MixPoints.plan(a, good, maxBars = 8).layered)
        assertTrue(!MixPoints.plan(a, bad, maxBars = 8).layered)
        assertTrue(!MixPoints.plan(a, profile("plain", 145f), maxBars = 8).layered)
        assertTrue(!MixPoints.plan(a, good.copy(bpm = 100f), maxBars = 8).layered)
    }

    @Test
    fun riddimSongsPreferEachOther() {
        val a = profile("a", 145f).copy(riddim = 0.9f)
        assertTrue(
            AutoDjPlanner.transitionCost(a, profile("b", 145f).copy(riddim = 0.85f)) <
                AutoDjPlanner.transitionCost(a, profile("c", 145f).copy(riddim = 0.1f)),
        )
    }

    @Test
    fun songsThatCannotBeBeatMatchedGetAShortBlend() {
        val plan = MixPoints.plan(profile("a", 126f), profile("b", 100f), maxBars = 16)
        assertEquals(1f, plan.tempoRatio, 0.0001f)
        assertEquals(2, plan.bars)
        assertTrue(!plan.bassSwap)
    }

    @Test
    fun halfTimeCountsAsTheSameTempo() {
        assertEquals(1f, MixPoints.bestTempoRatio(140f, 70f), 0.0001f)
        assertTrue(AutoDjPlanner.transitionCost(profile("a", 140f), profile("b", 70f)) < 0.01f)
    }

    @Test
    fun camelotNeighboursAreCheapAndClashesAreNot() {
        assertEquals(0f, MixPoints.keyCost("8A", "8A"))
        assertTrue(MixPoints.keyCost("8A", "9A") < 0.2f)
        assertTrue(MixPoints.keyCost("8A", "7A") < 0.2f)
        assertTrue(MixPoints.keyCost("12A", "1A") < 0.2f) // the wheel wraps
        assertTrue(MixPoints.keyCost("8A", "8B") < 0.25f)
        assertEquals(1f, MixPoints.keyCost("8A", "2A"))
        assertEquals(0.5f, MixPoints.keyCost("8A", null))
    }

    @Test
    fun theMixPrefersTempoAndKeyNeighbours() {
        val seed = profile("seed", 124f, "8A")
        val pool = listOf(
            profile("far", 150f, "8A"),
            profile("clash", 124f, "2A"),
            profile("good", 125f, "9A"),
        )
        val mix = AutoDjPlanner.generate(seed, pool, AutoDjOptions(targetMinutes = 30, arc = EnergyArc.STEADY), Random(1))
        assertEquals("seed", mix.order[0].songId)
        assertEquals("good", mix.order[1].songId)
        assertEquals("far", mix.order.last().songId)
        assertEquals(mix.order.size - 1, mix.blends.size)
    }

    @Test
    fun aBuildArcClimbsInEnergy() {
        val pool = (0 until 20).map { profile("s$it", 124f + it % 3, rms = 0.1f + it * 0.02f, artist = "a$it") }
        val mix = AutoDjPlanner.generate(null, pool, AutoDjOptions(targetMinutes = 40, arc = EnergyArc.BUILD), Random(7))
        assertTrue(mix.order.size >= 8)
        val firstThird = mix.energy.take(3).average()
        val lastThird = mix.energy.takeLast(3).average()
        assertTrue("energy should rise: $firstThird -> $lastThird", lastThird > firstThird + 0.2)
    }

    @Test
    fun theMixStopsNearTheRequestedLengthAndNeverRepeatsASong() {
        val pool = (0 until 60).map { profile("s$it", 122f + it % 6, artist = "a${it % 10}") }
        val mix = AutoDjPlanner.generate(null, pool, AutoDjOptions(targetMinutes = 30), Random(3))
        assertEquals(mix.order.size, mix.order.map { it.songId }.toSet().size)
        val minutes = mix.durationMs / 60_000.0
        assertTrue("got $minutes min", minutes in 28.0..36.0)
    }

    @Test
    fun theSameArtistIsNotPlayedBackToBackWhenThereIsAChoice() {
        val pool = (0 until 12).map { profile("s$it", 124f, artist = if (it < 6) "one" else "two") }
        val mix = AutoDjPlanner.generate(null, pool, AutoDjOptions(targetMinutes = 20, arc = EnergyArc.STEADY), Random(5))
        val backToBack = mix.order.zipWithNext().count { (a, b) -> a.artist == b.artist }
        assertTrue("back to back: $backToBack of ${mix.order.size - 1}", backToBack <= 1)
    }

    @Test
    fun anEmptyPoolGivesAnEmptyMix() {
        val mix = AutoDjPlanner.generate(null, emptyList())
        assertTrue(mix.order.isEmpty())
        assertEquals(0L, mix.durationMs)
        assertNotNull(mix.blends)
    }
}
