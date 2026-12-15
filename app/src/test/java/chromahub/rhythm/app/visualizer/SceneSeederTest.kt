/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SceneSeederTest {

    private val presets = (0 until 300).map { PresetRef("file:packs/p/preset$it.milk", "preset $it", false) }

    private val descs: Map<String, PresetDesc> = Random(7).let { r ->
        presets.associate { DescriptorIndex.keyOf(it) to PresetDesc(r.nextFloat(), r.nextFloat(), r.nextFloat(), 0.2f + r.nextFloat() * 0.5f, r.nextFloat() * 360f, r.nextFloat()) }
    }

    private val videos = listOf(
        "video:tunnel.mp4" to VideoDesc(bright = 0.7f, hue = 280f, sat = 0.3f, motion = 0.8f, tags = listOf("tunnel", "neon")),
        "video:lasers.mp4" to VideoDesc(bright = 0.6f, hue = 300f, sat = 0.4f, motion = 0.7f, tags = listOf("laser", "vj")),
        "video:smoke.mp4" to VideoDesc(bright = 0.15f, hue = 200f, sat = 0.2f, motion = 0.2f, tags = listOf("smoke")),
        "video:plasma.webm" to VideoDesc(bright = 0.05f, hue = 320f, sat = 0.5f, motion = 0.1f, tags = listOf("plasma")),
    )

    private val map = SongMap(
        bpm = 150f,
        duration = 200f,
        beats = FloatArray(0),
        downbeats = FloatArray(0),
        phrases = FloatArray(25) { it * 8f },
        sections = listOf(
            SongMap.Section(0f, 30f, 0.3f, "intro"),
            SongMap.Section(30f, 60f, 0.9f, "drop"),
            SongMap.Section(60f, 110f, 0.4f, "break"),
            SongMap.Section(110f, 140f, 0.7f, "build"),
            SongMap.Section(140f, 175f, 1.0f, "drop"),
            SongMap.Section(175f, 200f, 0.3f, "outro"),
        ),
    )

    private fun input(id: String = "song-1", title: String = "Track", m: SongMap? = map) =
        SeedInput(id, title, "Artist", "Album", null, 200f, m, listOf(300f to 0.6f), 0.5f)

    @Test
    fun sameSongAndSeedGiveTheSameScene() {
        val a = SceneSeeder.generate(input(), 0, presets, descs, videos)
        val b = SceneSeeder.generate(input(), 0, presets, descs, videos)
        assertEquals(a, b)
    }

    @Test
    fun rerollChangesTheScene() {
        val scenes = (0 until 5).map { SceneSeeder.generate(input(), it, presets, descs, videos)!!.scene }
        assertTrue("rerolls should differ", scenes.toSet().size > 1)
    }

    @Test
    fun layersRespectTheLimitsAndRules() {
        for (song in 0 until 40) for (seed in 0 until 3) {
            val a = SceneSeeder.generate(input("song-$song", if (song % 2 == 0) "Riddim VIP" else "Ambient chill"), seed, presets, descs, videos)
            assertNotNull(a)
            val layers = a!!.scene.layers
            assertTrue(layers.size in 1..SceneSeeder.Options().maxLayers)
            assertEquals(4, a.pool.size)
            assertEquals(a.scene.basePresetId, a.pool.first())
            // VJ bookends: the first two layers open and close the song
            // (a dark stage is on for the whole song instead)
            layers.take(2).filterNot { it.blend == LayerSpec.BLEND_NORMAL }.forEach { assertEquals(LayerSpec.ENTRY_BOOKEND, it.entry) }
            assertTrue("at most one classic", layers.count { it.kind == LayerSpec.KIND_CLASSIC } <= 1)
            assertTrue("at most two videos", layers.count { it.kind == LayerSpec.KIND_VIDEO } <= 2)
            val bright = layers.filter { it.kind == LayerSpec.KIND_VIDEO }.count { l -> videos.first { it.first == l.presetId }.second.bright > 0.45f }
            assertTrue("at most one bright full-frame clip", bright <= 1)
            (layers.map { it.mapping } + a.scene.baseMap).forEach { m ->
                assertTrue(m.fx in LayerSpec.FX_NAMES.indices)
                assertTrue(m.detail in 1..6)
            }
            assertTrue(a.final)
        }
    }

    @Test
    fun videosCanBeTurnedOff() {
        repeat(20) { seed ->
            val a = SceneSeeder.generate(input("s$seed"), seed, presets, descs, videos, SceneSeeder.Options(allowVideos = false))!!
            assertFalse(a.scene.layers.any { it.kind == LayerSpec.KIND_VIDEO })
        }
    }

    @Test
    fun styleWordsSetTheProfile() {
        val bass = SceneSeeder.generate(input(title = "Gun Shotta (Riddim VIP)", m = null), 0, presets, descs, videos)!!
        val chill = SceneSeeder.generate(input(title = "Ambient Interlude", m = null), 0, presets, descs, videos)!!
        assertTrue(bass.energy > chill.energy)
        assertTrue(bass.why.startsWith("Bass music"))
        assertFalse("no analysis: provisional", bass.final)
    }

    @Test
    fun undescribedPresetsStillWork() {
        val broken = descs.mapValues { PresetDesc(-1f, -1f, -1f, -1f, -1f, -1f) }
        assertNotNull(SceneSeeder.generate(input(), 0, presets, broken, emptyList()))
        assertNotNull(SceneSeeder.generate(input(), 0, presets, emptyMap(), emptyList()))
    }

    @Test
    fun sceneJsonRoundTripKeepsMappings() {
        val scene = Scene(
            "file:a.milk", "A",
            listOf(
                LayerSpec("video:x.mp4", "x", kind = LayerSpec.KIND_VIDEO, entry = LayerSpec.ENTRY_BOOKEND, fx = 10, fxFolds = 5, fxSync = false),
                LayerSpec("classic", "Radial", kind = LayerSpec.KIND_CLASSIC, style = 4, fx = 15, fxFolds = 2, fxSpeed = 2f, fxTwist = 0.5f, fxDepth = 0.75f),
            ),
            LayerMapping(fx = 7, detail = 2, sync = false, speed = 0.5f, twist = -0.25f, depth = 1.5f),
        )
        assertEquals(scene, Scene.parse(scene.toJson()))
    }

    @Test
    fun oldScenesWithoutMappingsStillLoad() {
        val old = """{"version":1,"base":"file:a.milk","baseName":"A","layers":[{"preset":"file:b.milk","name":"B","blend":6,"opacity":0.8}]}"""
        val s = Scene.parse(old)!!
        assertEquals(LayerMapping(), s.baseMap)
        assertEquals(LayerSpec.FX_NONE, s.layers[0].fx)
        assertTrue(s.layers[0].fxSync)
    }

    @Test
    fun upgradeAddsBookendsWithoutChangingTheLook() {
        val a = SceneSeeder.generate(input(), 0, presets, descs, videos)!!
        val v1 = a.copy(version = 1, scene = a.scene.copy(layers = a.scene.layers.map { it.copy(entry = LayerSpec.ENTRY_START) }))
        val up = AutoScene.parse(v1.toJson())!!.upgraded()
        assertEquals(AutoScene.VERSION, up.version)
        up.scene.layers.take(2).forEach { assertEquals(LayerSpec.ENTRY_BOOKEND, it.entry) }
        assertEquals(v1.scene.layers.map { it.presetId }, up.scene.layers.map { it.presetId })
        assertEquals(v1.scene.basePresetId, up.scene.basePresetId)
    }

    @Test
    fun bookendsFollowTheSong() {
        // intro and first chorus (drop ends at 60s)
        assertTrue(bookendVisible(map, 10f, 200f))
        assertTrue(bookendVisible(map, 59f, 200f))
        // the middle
        assertFalse(bookendVisible(map, 80f, 200f))
        assertFalse(bookendVisible(map, 105f, 200f))
        // back with the build into the final drop, and through the end
        assertTrue(bookendVisible(map, 115f, 200f))
        assertTrue(bookendVisible(map, 150f, 200f))
        assertTrue(bookendVisible(map, 195f, 200f))
    }

    @Test
    fun bookendsWithoutAnalysisUseTheSongLength() {
        assertTrue(bookendVisible(null, 30f, 200f))
        assertFalse(bookendVisible(null, 100f, 200f))
        assertTrue(bookendVisible(null, 170f, 200f))
        assertTrue("unknown length: always on", bookendVisible(null, 100f, 0f))
    }

    @Test
    fun darkScenesAreTheStageForBassMusicOnly() {
        val dark = VisualizerSettings.DARK_STYLES_FROM
        val over = VisualizerSettings.DARK_OVERLAYS_FROM
        var stages = 0
        for (seed in 0 until 200) {
            val bass = SceneSeeder.generate(input(title = "Riddim Track"), seed, presets, descs, videos)!!
            assertEquals("Bass music", bass.profile)
            val layers = bass.scene.layers
            val at = layers.indexOfFirst { it.kind == LayerSpec.KIND_CLASSIC && it.style in dark until over }
            if (at >= 0) {
                stages++
                assertEquals("the stage sits right over the base", 0, at)
                val s = layers[0]
                assertEquals(LayerSpec.BLEND_NORMAL, s.blend)
                assertEquals(LayerSpec.ENTRY_START, s.entry)
                assertEquals(LayerSpec.FX_NONE, s.fx)
                assertTrue("at most two layers over a stage", layers.size <= 3)
                assertTrue(layers.drop(1).all { it.opacity <= 0.55f })
            }
            assertTrue(layers.filter { it.kind == LayerSpec.KIND_CLASSIC }.all { it.style >= dark })
            val calm = SceneSeeder.generate(input(title = "Piano Track"), seed, presets, descs, videos)!!
            assertTrue(calm.scene.layers.filter { it.kind == LayerSpec.KIND_CLASSIC }.all { it.style < dark })
        }
        assertTrue("dark stages turn up for bass music: $stages", stages > 20)
    }

    @Test
    fun mappingListMatchesTheEngine() {
        // rhythm-viz render::mapping::MAP_COUNT
        assertEquals(22, LayerSpec.FX_NAMES.size)
        // every mapping can be reached through exactly one family
        val reachable = LayerSpec.FAMILIES.flatMap { f -> f.variants.map { it.fx } }
        assertEquals(LayerSpec.FX_NAMES.indices.toSet(), reachable.toSet())
        LayerSpec.FX_NAMES.indices.forEach { fx -> assertEquals(1, LayerSpec.FAMILIES.count { f -> f.variants.any { it.fx == fx } }) }
        // a twisted look and its plain twin are told apart, and a scene round-trips the shared controls
        val tunnel = LayerSpec.familyOf(5)
        assertEquals("Vortex", tunnel.variantOf(LayerMapping(fx = 5, twist = 0.5f)).name)
        assertEquals("Round", tunnel.variantOf(LayerMapping(fx = 5)).name)
        assertNotEquals(LayerSpec.FX_NAMES[0], LayerSpec.FX_NAMES[1])
    }
}
