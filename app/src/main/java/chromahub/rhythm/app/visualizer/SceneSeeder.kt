/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.content.Context
import android.graphics.Bitmap
import androidx.palette.graphics.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/** Everything the seeder knows about a song. */
data class SeedInput(
    val songId: String,
    val title: String,
    val artist: String,
    val album: String,
    val genre: String?,
    val durationS: Float,
    val map: SongMap?,
    /** dominant album-art colours: (hue 0..360, weight) */
    val artHues: List<Pair<Float, Float>>,
    /** album art saturation 0..1 (vivid covers push the energy up a little) */
    val artSat: Float,
)

/** A generated scene plus what the seeder decided and why. */
data class AutoScene(
    val scene: Scene,
    /** base presets the auto-change rotates through for this song */
    val pool: List<String>,
    val seed: Int,
    val profile: String,
    val energy: Float,
    /** one line for the UI: "Bass music · energy 0.86 · 150 BPM · 3 drops · magenta cover" */
    val why: String,
    /** true when the song's analysis was available (the result is stored and stays stable) */
    val final: Boolean,
    /** generator rules version this scene was made with */
    val version: Int = VERSION,
) {
    /**
     * Bring a stored scene up to the current rules without changing its look:
     * v2 = the first two layers bookend the song (intro & finale).
     */
    fun upgraded(): AutoScene {
        if (version >= VERSION) return this
        val layers = scene.layers.mapIndexed { k, l -> if (k < 2) l.copy(entry = LayerSpec.ENTRY_BOOKEND) else l }
        return copy(scene = scene.copy(layers = layers), version = VERSION)
    }

    fun toJson(): String = JSONObject().apply {
        put("seed", seed)
        put("profile", profile)
        put("energy", energy.toDouble())
        put("why", why)
        put("final", final)
        put("v", version)
        put("pool", JSONArray(pool))
        put("scene", JSONObject(scene.toJson()))
    }.toString(1)

    companion object {
        const val VERSION = 2

        fun parse(json: String): AutoScene? = runCatching {
            val o = JSONObject(json)
            val pool = o.getJSONArray("pool")
            AutoScene(
                scene = Scene.parse(o.getJSONObject("scene").toString())!!,
                pool = (0 until pool.length()).map { pool.getString(it) },
                seed = o.getInt("seed"),
                profile = o.optString("profile"),
                energy = o.optDouble("energy", 0.6).toFloat(),
                why = o.optString("why"),
                final = o.optBoolean("final"),
                version = o.optInt("v", 1),
            )
        }.getOrNull()
    }
}

/** Generated scenes, `filesDir/visualizer/autoscenes/<songId>.json`. Saved user scenes always win. */
class AutoSceneStore(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "visualizer/autoscenes").apply { mkdirs() }
    private fun file(songId: String) = File(dir, songId.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json")
    suspend fun load(songId: String): AutoScene? = withContext(Dispatchers.IO) { file(songId).takeIf { it.exists() }?.readText()?.let(AutoScene::parse) }
    suspend fun save(songId: String, a: AutoScene) = withContext(Dispatchers.IO) { file(songId).writeText(a.toJson()) }
}

/**
 * Builds a visualizer scene for a song with no user input. Same song + same seed gives the same
 * scene; Reroll bumps the seed. Inputs, strongest first: the song's analysis (drops, builds,
 * tempo), genre or style words in the title/album, album-art colours, and descriptors of every
 * installed preset and video clip.
 */
object SceneSeeder {
    data class Options(val allowVideos: Boolean = true, val allowFractal: Boolean = true, val maxLayers: Int = 5)

    private class Profile(val name: String, val energy: Float, val words: List<String>)

    private val PROFILES = listOf(
        Profile("Bass music", 0.9f, listOf("dubstep", "riddim", "brostep", "tearout", "deathstep", "trap", "bass", "dnb", "drum and bass", "drum & bass", "jungle", "neuro", "neurofunk", "hardstyle", "halftime", "glitch hop", "vip", "wobble")),
        Profile("Dance", 0.75f, listOf("house", "techno", "trance", "garage", "edm", "electro", "psy", "psytrance", "future", "big room", "hardcore", "club", "dance", "breaks")),
        Profile("Band / vocal", 0.6f, listOf("rock", "metal", "punk", "pop", "hip hop", "hip-hop", "rap", "indie", "alternative", "r&b", "soul", "funk", "reggae")),
        Profile("Chill", 0.25f, listOf("ambient", "chill", "chillout", "lofi", "lo-fi", "downtempo", "acoustic", "jazz", "classical", "folk", "piano", "orchestral", "sleep", "meditation", "interlude", "intro", "cinematic")),
    )

    /** words a clip's tags may contain that suit high or low energy */
    private val HOT_TAGS = setOf("tunnel", "neon", "laser", "lasers", "vj", "glitch", "fire", "lightning", "strobe", "speed", "warp", "particles", "plasma", "electric", "explosion", "fractal")
    private val COOL_TAGS = setOf("smoke", "ink", "water", "aurora", "clouds", "ocean", "bokeh", "fog", "nebula", "lava", "calm", "rain", "snow", "stars", "space")

    private val HUE_NAMES = listOf(15f to "red", 40f to "orange", 60f to "yellow", 120f to "green", 180f to "cyan", 220f to "blue", 270f to "purple", 310f to "magenta", 345f to "pink")

    /** Album-art hues and saturation from a cover bitmap. */
    fun artColours(bmp: Bitmap?): Pair<List<Pair<Float, Float>>, Float> {
        if (bmp == null) return emptyList<Pair<Float, Float>>() to 0.4f
        val p = Palette.from(bmp).maximumColorCount(12).generate()
        val sw = p.swatches.filter { it.hsl[1] > 0.15f && it.hsl[2] in 0.12f..0.9f }.sortedByDescending { it.population }
        val total = sw.sumOf { it.population }.coerceAtLeast(1).toFloat()
        val hues = sw.take(4).map { it.hsl[0] to it.population / total }
        val sat = if (sw.isEmpty()) 0.1f else sw.take(4).map { it.hsl[1] * it.population / total }.sum() / hues.sumOf { it.second.toDouble() }.toFloat().coerceAtLeast(1e-3f)
        return hues to sat.coerceIn(0f, 1f)
    }

    private fun hueDist(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return min(d, 360f - d)
    }

    private fun hueName(h: Float) = HUE_NAMES.minBy { hueDist(it.first, h) }.second

    private fun profileOf(input: SeedInput): Pair<Profile?, String?> {
        val text = listOfNotNull(input.genre, input.title, input.album).joinToString(" ").lowercase()
        for (p in PROFILES) {
            val w = p.words.firstOrNull { Regex("\\b" + Regex.escape(it) + "\\b").containsMatchIn(text) }
            if (w != null) return p to w
        }
        return null to null
    }

    /** High energy: hard geometric mappings; low energy: flowing ones. `gentle` keeps the base readable. */
    private fun pickMapping(rnd: Random, energy: Float, gentle: Boolean): LayerMapping {
        // 19 (Skull) is left to manual use: it is too heavy for older phone GPUs (8 fps on a Pixel 3)
        val hot = listOf(1, 2, 5, 8, 10, 12, 13, 9, 3, 16, 17, 18, 20, 21)
        val cool = listOf(7, 14, 4, 6, 15, 11, 16)
        val soft = listOf(7, 14, 4, 2)
        val list = when {
            gentle -> soft
            rnd.nextFloat() < energy -> hot
            else -> cool
        }
        val fx = list[rnd.nextInt(list.size)]
        val detail = if (gentle) 1 + rnd.nextInt(2) else (1 + energy * 3f + rnd.nextFloat() * 2f).roundToInt().coerceIn(1, 6)
        return LayerMapping(fx, detail, sync = energy > 0.5f || rnd.nextFloat() < 0.5f)
    }

    fun generate(
        input: SeedInput,
        seed: Int,
        presets: List<PresetRef>,
        descs: Map<String, PresetDesc>,
        videos: List<Pair<String, VideoDesc>>,
        opts: Options = Options(),
    ): AutoScene? {
        if (presets.isEmpty()) return null
        val rnd = Random(input.songId.hashCode() * 31 + seed)
        val why = mutableListOf<String>()

        // ---- energy
        val (prof, word) = profileOf(input)
        var energy = prof?.energy ?: 0.65f // the library leans electronic: default to medium-high
        val map = input.map
        if (map != null) {
            val drops = map.sections.count { it.kind == "drop" }
            val dropTime = map.sections.filter { it.kind == "drop" }.sumOf { (it.end - it.start).toDouble() }.toFloat()
            val dropFrac = if (map.duration > 0) dropTime / map.duration else 0f
            // the beat tracker often locks to half time on drum & bass / dubstep
            val bpm = if (map.bpm < 100f && dropFrac > 0.1f) map.bpm * 2f else map.bpm
            val mapE = (0.3f + 0.55f * dropFrac.coerceIn(0f, 1f) + 0.15f * min(1f, drops / 3f) + if (bpm in 160f..185f || bpm in 135f..152f) 0.08f else 0f).coerceIn(0f, 1f)
            energy = if (prof != null) 0.5f * energy + 0.5f * mapE else 0.25f * energy + 0.75f * mapE
            why += "${bpm.roundToInt()} BPM"
            if (drops > 0) why += "$drops drop${if (drops == 1) "" else "s"}"
        }
        if (input.durationS > 900f) energy = (energy * 0.9f + 0.05f) // long DJ sets: keep it watchable
        energy = (energy + (input.artSat - 0.4f) * 0.15f).coerceIn(0.1f, 1f)
        val profileName = prof?.name ?: if (energy > 0.78f) "Bass music" else if (energy > 0.55f) "Electronic" else "Chill"
        why.add(0, if (word != null) "$profileName (\"$word\")" else profileName)
        why.add(1, "energy ${"%.2f".format(java.util.Locale.ROOT, energy)}")
        val artHue = input.artHues.maxByOrNull { it.second }?.first
        if (artHue != null) why += "${hueName(artHue)} cover"

        // ---- preset scoring
        // matched to the spread of a real 40k collection (median motion ~0.14, reactivity ~0.28)
        val targetMotion = 0.08f + 0.5f * energy
        val targetReact = 0.1f + 0.6f * energy
        val targetBusy = 0.25f + 0.5f * energy
        fun score(ref: PresetRef): Float {
            val d = descs[DescriptorIndex.keyOf(ref)]?.takeIf { it.valid } ?: return -0.9f + rnd.nextFloat() * 0.6f
            var s = -abs(d.motion - targetMotion) * 1.3f - abs(d.react - targetReact) * 0.8f - abs(d.busy - targetBusy) * 0.5f
            if (input.artHues.isNotEmpty() && d.sat > 0.15f) {
                val hd = input.artHues.minOf { (h, w) -> hueDist(h, d.hue) / 180f * (1.2f - w) }
                s -= hd * d.sat * 0.9f
            }
            if (d.bright < 0.12f) s -= 0.3f // nearly black presets make poor bases
            return s + rnd.nextFloat() * 0.55f
        }
        // score a random sample for speed (40k presets), always including described ones
        val sample = if (presets.size > 4000) List(4000) { presets[rnd.nextInt(presets.size)] }.distinct() else presets
        val ranked = sample.map { it to score(it) }.sortedByDescending { it.second }.map { it.first }
        val top = ranked.take(60).ifEmpty { presets.take(1) }
        val pool = top.shuffled(rnd).take(4)
        val base = pool.first()

        // ---- layers
        val layers = mutableListOf<LayerSpec>()
        val n = (1f + energy * 3.5f + (rnd.nextFloat() - 0.5f) * 1.5f).roundToInt().coerceIn(1, opts.maxLayers)
        val hasDrops = map?.sections?.any { it.kind == "drop" } ?: (energy > 0.6f)
        val hasBuilds = map?.sections?.any { it.kind == "build" } ?: false
        val videoChance = if (opts.allowVideos && videos.isNotEmpty()) 0.25f + 0.35f * energy else 0f
        var videosUsed = 0
        var classicUsed = 0
        var brightVideo = false // one full-frame bright clip per scene, or the stack washes out
        val usedVideos = mutableSetOf<String>()
        val layerPresets = ranked.drop(4).take(80).shuffled(rnd).iterator()
        for (k in 0 until n) {
            val r = rnd.nextFloat()
            val spec: LayerSpec = when {
                r < videoChance && videosUsed < 2 -> {
                    val pick = videos.filter { it.first !in usedVideos && !(brightVideo && it.second.bright > 0.45f) }.map { (id, v) ->
                        var s = rnd.nextFloat() * 0.5f
                        val hot = v.tags.count { it in HOT_TAGS }
                        val cool = v.tags.count { it in COOL_TAGS }
                        s += (hot - cool) * (energy - 0.5f) * 0.6f
                        s += (v.motion - 0.3f) * (energy - 0.5f)
                        if (artHue != null && v.sat > 0.2f) s -= hueDist(artHue, v.hue) / 180f * 0.5f
                        id to s
                    }.maxByOrNull { it.second }?.first
                    val desc = videos.firstOrNull { it.first == pick }?.second
                    if (pick == null) null else {
                        usedVideos += pick
                        videosUsed++
                        if ((desc?.bright ?: 0f) > 0.45f) brightVideo = true
                        val fractal = opts.allowFractal && rnd.nextFloat() < 0.3f + 0.5f * energy
                        LayerSpec(
                            presetId = pick,
                            name = desc?.tags?.take(2)?.joinToString(" ")?.takeIf { it.isNotBlank() }
                                ?: pick.removePrefix(VideoLibrary.PREFIX).substringBeforeLast('.'),
                            blend = if (energy < 0.4f) LayerSpec.BLEND_SCREEN else LayerSpec.BLEND_KEY,
                            opacity = 0.6f + rnd.nextFloat() * 0.25f,
                            kind = LayerSpec.KIND_VIDEO,
                            fx = if (fractal) LayerSpec.FX_KIFS else LayerSpec.FX_NONE,
                            fxFolds = (2 + energy * 3f + rnd.nextFloat() * 1.5f).roundToInt().coerceIn(1, 6),
                        )
                    }
                }
                // heavy music gets one of the dark scenes far more often; everything else never does
                r < videoChance + (if (profileName == "Bass music") 0.45f else 0.12f) && classicUsed == 0 -> {
                    classicUsed++
                    val dark = VisualizerSettings.DARK_STYLES_FROM
                    val st = if (profileName == "Bass music") dark + rnd.nextInt(VisualizerSettings.CLASSIC_STYLES.size - dark) else rnd.nextInt(dark)
                    LayerSpec("classic", VisualizerSettings.CLASSIC_STYLES[st], blend = LayerSpec.BLEND_KEY, opacity = 0.7f, kind = LayerSpec.KIND_CLASSIC, style = st)
                }
                else -> null
            } ?: run {
                if (!layerPresets.hasNext()) return@run null
                val ref = layerPresets.next()
                LayerSpec(ref.id, ref.name, blend = LayerSpec.BLEND_KEY, opacity = 0.65f + rnd.nextFloat() * 0.3f)
            } ?: break

            // how the layer joins: the first is always there, the rest follow the song's shape
            val entry: Pair<Int, Int> = when {
                // the first two layers bookend the song like a VJ set: intro/chorus, then the finale
                k < 2 -> LayerSpec.ENTRY_BOOKEND to 1
                hasDrops && rnd.nextFloat() < 0.35f + 0.4f * energy -> LayerSpec.ENTRY_DROPS to 1
                hasBuilds && rnd.nextFloat() < 0.3f -> LayerSpec.ENTRY_BUILDS to 1
                else -> LayerSpec.ENTRY_AFTER_PHRASES to (k * if (energy > 0.6f) 1 else 2)
            }
            val bassGate = k > 0 && energy > 0.6f && rnd.nextFloat() < 0.5f
            // mapping: videos keep their own choice; other layers get one by energy
            val mapping = if (spec.kind == LayerSpec.KIND_VIDEO && spec.fx != LayerSpec.FX_NONE) spec.mapping
            else if (rnd.nextFloat() < 0.2f + 0.4f * energy) pickMapping(rnd, energy, gentle = false) else LayerMapping()
            layers += spec.copy(
                entry = entry.first,
                entryPhrases = entry.second,
                band = if (bassGate) 1 else 0,
                bandAmount = if (bassGate) 0.7f else 1f,
            ).withMapping(mapping)
        }
        // A raymarched dark scene is the stage, not one more overlay: it sits opaque right over the
        // base for the whole song, unmapped, and at most two dimmed layers play on top of it.
        // Keyed over a bright preset it washes out to coloured mush.
        val stageAt = layers.indexOfFirst {
            it.kind == LayerSpec.KIND_CLASSIC && it.style >= VisualizerSettings.DARK_STYLES_FROM && it.style < VisualizerSettings.DARK_OVERLAYS_FROM
        }
        if (stageAt >= 0) {
            val stage = layers.removeAt(stageAt).copy(
                blend = LayerSpec.BLEND_NORMAL, opacity = 0.94f, entry = LayerSpec.ENTRY_START, band = 0, bandAmount = 1f,
            ).withMapping(LayerMapping())
            val over = layers.take(2).map { it.copy(opacity = min(it.opacity, 0.55f)) }
            layers.clear()
            layers += stage
            layers += over
            why += "stage: ${stage.name}"
        }
        val baseMap = if (rnd.nextFloat() < 0.15f + 0.15f * energy) pickMapping(rnd, energy, gentle = true) else LayerMapping()
        val kinds = layers.groupingBy { it.kind }.eachCount()
        why += buildList {
            kinds[LayerSpec.KIND_PRESET]?.let { add("$it preset${if (it == 1) "" else "s"}") }
            kinds[LayerSpec.KIND_VIDEO]?.let { add("$it video${if (it == 1) "" else "s"}") }
            kinds[LayerSpec.KIND_CLASSIC]?.let { add("$it classic") }
        }.joinToString(" + ").ifEmpty { "base only" }
        val mapped = layers.count { it.fx != LayerSpec.FX_NONE } + if (baseMap.fx != LayerSpec.FX_NONE) 1 else 0
        if (mapped > 0) why += "$mapped mapped"
        return AutoScene(
            scene = Scene(base.id, base.name, layers, baseMap),
            pool = pool.map { it.id },
            seed = seed,
            profile = profileName,
            energy = energy,
            why = why.joinToString(" · "),
            final = map != null,
        )
    }
}
