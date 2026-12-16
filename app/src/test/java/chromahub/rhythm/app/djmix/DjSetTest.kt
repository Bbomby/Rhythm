/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import chromahub.rhythm.app.autodj.AutoDjMix
import chromahub.rhythm.app.autodj.EnergyArc
import chromahub.rhythm.app.autodj.MixPlan
import chromahub.rhythm.app.autodj.MixPoints
import chromahub.rhythm.app.autodj.SongGrid
import chromahub.rhythm.app.autodj.TrackProfile
import chromahub.rhythm.app.visualizer.SongMap
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DjSetTest {
    @get:Rule val tmp = TemporaryFolder()
    private val rate = 8_000

    // 112 bars: intro 16, build 8, drop 24..56, break, drop 72..96, outro
    private fun grid(bpm: Double = 120.0, drops: List<Int> = listOf(24, 72), dropBars: Int = 24, steady: Boolean = true, first: Double = 0.5): SongGrid {
        val level = FloatArray(112) { b -> if (drops.any { b in it until it + dropBars }) 0f else -12f }
        return SongGrid(bpm, first, if (steady) 20.0 else 2.0, 0.95, rate, ((first + 112 * 240 / bpm) * rate).toLong(), drops, level, level, -11.5)
    }
    private fun profile(id: String, g: SongGrid): TrackProfile {
        val bar = g.barSeconds.toFloat(); val f = g.firstBar.toFloat()
        val parts = listOf(Triple(0, 16, "intro"), Triple(16, 24, "build"), Triple(24, 56, "drop"), Triple(56, 72, "break"), Triple(72, 96, "drop"), Triple(96, 112, "outro"))
        return MixPoints.profile(id, id, 0, SongMap(
            bpm = g.bpm.toFloat(), duration = f + 112 * bar, beats = FloatArray(448) { f + it * bar / 4 }, downbeats = FloatArray(112) { f + it * bar }, phrases = FloatArray(28) { f + it * 4 * bar },
            sections = parts.map { SongMap.Section(f + it.first * bar, f + it.second * bar, if (it.third == "drop") .9f else .4f, it.third) }, version = 3, camelot = "8A", keyConfidence = .3f, rms = .3f, flux = 200f, bright = .2f,
        ))!!
    }
    private fun set(grids: List<SongGrid>, arc: EnergyArc = EnergyArc.DROP_HEAVY): DjSetPlan {
        val order = grids.mapIndexed { i, g -> profile("s$i", g) }
        return DjSetPlanner.plan(AutoDjMix(order, order.zipWithNext { a, b -> MixPoints.plan(a, b) }, order.map { .5f }, arc), grids)
    }
    /** Output frame at which bar [bar] of deck [i] is heard. */
    private fun DjSetPlan.heard(i: Int, g: SongGrid, bar: Int): Double {
        val d = plan.decks[i]; val e = d.events.first()
        return e.at + (g.secondsOf(bar.toDouble()) * rate - e.src) / d.stretch
    }
    private fun DjPlan.DeckSpec.value(p: DeckParam, at: Double) = lanes[p]?.at(at.toLong()) ?: p.default

    @Test fun bothDropsLandTogetherAndTheBassChangesHandsHalfway() {
        val g = listOf(grid(120.0, first = .5), grid(122.0, first = .73))
        val s = set(g); val b = s.blends.single()
        assertTrue(b.doubleDrop); assertEquals(16, b.bars)
        val land = s.heard(0, g[0], 72)
        assertEquals(land, s.heard(1, g[1], 24), 1.0)
        val bar = rate * 240 / 120.0 / s.plan.decks[0].stretch
        for (d in s.plan.decks) { assertEquals(.841, d.value(DeckParam.GAIN, land + bar), 1e-6); assertEquals(1.0, d.value(DeckParam.MID, land + bar), 0.0); assertEquals(1.0, d.value(DeckParam.HIGH, land + 12 * bar), 0.0) }
        assertEquals(1.0, s.plan.decks[0].value(DeckParam.LOW, land + 7.9 * bar), 0.0); assertEquals(0.0, s.plan.decks[1].value(DeckParam.LOW, land + 7.9 * bar), 0.0)
        assertEquals(0.0, s.plan.decks[0].value(DeckParam.LOW, land + 8.1 * bar), 0.0); assertEquals(1.0, s.plan.decks[1].value(DeckParam.LOW, land + 8.1 * bar), 0.0)
        assertEquals(0.0, s.plan.decks[0].value(DeckParam.GAIN, land + 16 * bar), 1e-6); assertEquals(1.0, s.plan.decks[1].value(DeckParam.GAIN, land + 16 * bar), 1e-6)
    }
    @Test fun aShortDropGivesEightBarsAndAVeryShortOneNone() {
        assertEquals(8, set(listOf(grid(), grid(dropBars = 10))).blends.single().bars)
        assertFalse(set(listOf(grid(), grid(dropBars = 6))).blends.single().doubleDrop)
    }
    @Test fun aCalmerSetTakesTurnsBetweenDoubleDropsAndBlends() {
        val s = set(List(5) { grid() }, EnergyArc.WAVE)
        assertEquals(listOf(true, false, true, false), s.blends.map { it.doubleDrop })
    }
    @Test fun songsThatCannotShareABeatNeverOverlapOnOne() {
        for (second in listOf(grid(150.0), grid(steady = false))) {
            val s = set(listOf(grid(), second)); assertFalse(s.blends.single().matched); assertTrue(s.plan.decks.all { it.stretch == 1.0 })
            val start = s.plan.decks[1].events.first().at
            assertEquals(0.0, s.plan.decks[0].value(DeckParam.DRY, start + 100.0), 1e-9)
        }
    }
    @Test fun songsAtTheSetsTempoAreLeftUntouched() {
        val t = DjSetPlanner.tempos(listOf(grid(140.0), grid(140.0), grid(145.0), grid(174.0), grid(175.0)))
        assertEquals(listOf(140.0, 140.0, 140.0), t.take(3)); assertEquals(t[3], t[4], 0.0); assertTrue(t[3] in 174.0..175.0)
    }
    @Test fun theSongsOfASetFollowOnWithoutAGap() {
        val s = set(List(4) { grid(120.0 + it) })
        assertEquals(0L, s.songs.first().from); assertEquals(s.plan.length, s.songs.last().to)
        s.songs.zipWithNext { a, b -> assertEquals(a.to, b.from); assertTrue(a.to - a.from > rate * 20L) }
    }
    @Test fun everyTransitionWaitsUntilTheOneBeforeIsOver() {
        for (arc in EnergyArc.entries) {
            val p = set(List(6) { grid(118.0 + it) }, arc).plan
            for (i in 2 until p.decks.size) assertTrue("$arc $i", p.decks[i].events.first().at > p.decks[i - 2].events.last().at)
        }
    }

    private class Tone(private val hz: Double, override val sampleRate: Int, private val seconds: Int) : PcmStream {
        override val channels = 1
        private var at = 0L
        override fun read(out: FloatArray): Int {
            val n = minOf(out.size.toLong(), seconds * sampleRate.toLong() - at).toInt(); if (n <= 0) return -1
            for (i in 0 until n) out[i] = (.3 * sin(2 * PI * hz * (at + i) / sampleRate)).toFloat()
            at += n; return n
        }
    }
    @Test fun readingInPiecesAndAfterASeekGivesTheSameFile() {
        val s = set(List(3) { grid() }); val song = s.songs[1]; val frames = minOf(song.to - song.from, 30_000L)
        fun audio(n: String) = DjSetAudio(s.plan, tmp.newFolder(n)) { i -> Tone(200.0 + 60 * i, rate, 300) }
        audio("a").use { one -> audio("b").use { two ->
            val whole = DjSetWav(rate, song.from, frames, one::read); val all = ByteArray(whole.size.toInt()); var at = 0
            while (true) { val n = whole.read(at.toLong(), all, at, minOf(977, all.size - at).coerceAtLeast(1)); if (n < 0) break; at += n }
            assertEquals(all.size, at)
            val h = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN); assertEquals(rate, h.getInt(24)); assertEquals(24.toShort(), h.getShort(34)); assertEquals((frames * 6).toInt(), h.getInt(40))
            assertTrue((44 until all.size).any { all[it].toInt() != 0 })
            // somewhere in the middle of a sample, as the player may ask after a seek
            val part = DjSetWav(rate, song.from, frames, two::read); val from = 44 + 20_000 * 6 + 1; val some = ByteArray(6_000); var got = 0
            while (got < some.size) got += part.read(from.toLong() + got, some, got, some.size - got)
            fun v(b: ByteArray, i: Int) = (b[i + 2].toInt() shl 16) or ((b[i + 1].toInt() and 255) shl 8) or (b[i].toInt() and 255)
            for (i in 5 until some.size - 3 step 3) assertTrue("at $i", abs(v(some, i) - v(all, from + i)) < 900)
        } }
    }
    @Test fun oneSongEndsWhereTheNextBegins() {
        val s = set(List(2) { grid() }); val dir = tmp.newFolder("c")
        DjSetAudio(s.plan, dir) { i -> Tone(200.0 + 60 * i, rate, 300) }.use { a ->
            val cut = s.songs[1].from; val both = FloatArray(400); val left = FloatArray(200); val right = FloatArray(200)
            a.read(cut - 100, both, 200); a.read(cut - 100, left, 100); a.read(cut, right, 100)
            assertArrayEquals(both.copyOf(200), left, 0f); assertArrayEquals(both.copyOfRange(200, 400), right, 0f)
        }
    }
    @Test fun theSetStartsBeforeItsFirstSongIsFullyDecoded() {
        val s = set(List(2) { grid() }); val gate = java.util.concurrent.CountDownLatch(1); val out = FloatArray(2_000)
        val held = object : PcmStream { private val t = Tone(200.0, rate, 300); override val sampleRate = rate; override val channels = 1; private var n = 0
            override fun read(out: FloatArray): Int { if (n > 1_100_000) gate.await(); return t.read(out).also { n += it } } }
        val audio = DjSetAudio(s.plan, tmp.newFolder("e")) { held }
        try { assertEquals(1_000, java.util.concurrent.CompletableFuture.supplyAsync { audio.read(0, out, 1_000) }.get(20, java.util.concurrent.TimeUnit.SECONDS)); assertTrue(out.any { it != 0f }) } finally { gate.countDown(); audio.close() }
    }
    @Test fun aSongThatCannotBeReadIsReportedNotPlayedAsSilence() {
        val s = set(List(2) { grid() })
        DjSetAudio(s.plan, tmp.newFolder("d")) { throw java.io.IOException("gone") }.use { a -> assertTrue(runCatching { a.read(0, FloatArray(200), 100) }.exceptionOrNull() is java.io.IOException) }
    }
    @Test fun partsAreShownFromWhereTheSongIsHeard() {
        val map = SongMap(120f, 100f, floatArrayOf(10f, 30f, 60f), floatArrayOf(), floatArrayOf(), listOf(SongMap.Section(0f, 40f, .5f, "build"), SongMap.Section(40f, 100f, .9f, "drop")))
        val m = DjSets.shifted(map, SetSong(0, rate * 25L, 20.0, 2.0), rate)
        assertEquals(240f, m.bpm); assertArrayEquals(floatArrayOf(5f, 20f), m.beats, 1e-4f); assertEquals(10f, m.sections[1].start, 1e-4f); assertEquals(25f, m.sections[1].end, 1e-4f)
    }
}
