/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One layer mixed over the base preset. */
data class LayerSpec(
    val presetId: String,
    val name: String,
    val blend: Int = BLEND_KEY,
    val opacity: Float = 0.9f,
    /** 0 always, 1 bass, 2 mids, 3 treble */
    val band: Int = 0,
    val bandAmount: Float = 1f,
    /** when the layer is shown: see ENTRY_* */
    val entry: Int = ENTRY_START,
    /** for ENTRY_AFTER_PHRASES: phrases (4 bars) from the start of the song */
    val entryPhrases: Int = 1,
    /** KIND_PRESET / KIND_CLASSIC / KIND_VIDEO */
    val kind: Int = KIND_PRESET,
    /** classic style index (KIND_CLASSIC) */
    val style: Int = 0,
    /** mapping (FX_*, any layer kind): how the layer is re-mapped before blending */
    val fx: Int = FX_NONE,
    /** mapping detail 1..6 (folds, segments, tiles...) */
    val fxFolds: Int = 4,
    /** follow the shared tempo clock so synced layers move together on the beat */
    val fxSync: Boolean = true,
) {
    val mapping: LayerMapping get() = LayerMapping(fx, fxFolds, fxSync)
    fun withMapping(m: LayerMapping) = copy(fx = m.fx, fxFolds = m.detail, fxSync = m.sync)

    companion object {
        const val BLEND_NORMAL = 0
        const val BLEND_ADD = 1
        const val BLEND_SCREEN = 2
        const val BLEND_MULTIPLY = 3
        const val BLEND_LIGHTEN = 4
        const val BLEND_DARKEN = 5
        const val BLEND_KEY = 6
        /** index = blend id */
        val BLEND_NAMES = listOf("Normal", "Add", "Screen", "Multiply", "Lighten", "Darken", "Luma key")
        /** order shown in the UI (luma key first: best for stacking) */
        val BLEND_ORDER = listOf(BLEND_KEY, BLEND_SCREEN, BLEND_LIGHTEN, BLEND_ADD, BLEND_NORMAL, BLEND_MULTIPLY, BLEND_DARKEN)
        val BAND_NAMES = listOf("Always", "Bass", "Mids", "Treble")

        const val ENTRY_START = 0
        const val ENTRY_AFTER_PHRASES = 1
        const val ENTRY_DROPS = 2
        const val ENTRY_BUILDS = 3
        const val ENTRY_BREAKS = 4
        /** VJ bookends: intro + first chorus, out for the middle, back for the final drop and last phrases */
        const val ENTRY_BOOKEND = 5
        val ENTRY_NAMES = listOf("From start", "After phrases", "Drops", "Builds", "Breaks", "Intro & finale")

        const val KIND_PRESET = 0
        const val KIND_CLASSIC = 1
        const val KIND_VIDEO = 2

        const val FX_NONE = 0
        const val FX_KIFS = 1
        /** index = mapping id; must match rhythm-viz render::mapping::MAP_NAMES */
        val FX_NAMES = listOf(
            "Normal", "Fractal mirror", "Kaleidoscope", "Polygon tunnel", "Log-polar", "Tunnel", "Sphere", "Warp", "Möbius", "Wormhole",
            "Raymarched", "Corridor", "Truchet", "Hex tiles", "Flow advection", "Reaction-diffusion", "Torus tunnel", "Cube", "Sphere field", "Skull",
        )
    }
}

/** Mapping settings for one layer: mapping id, 1..6 detail, tempo sync. */
data class LayerMapping(val fx: Int = LayerSpec.FX_NONE, val detail: Int = 4, val sync: Boolean = true)

/** A saved visual setup: base preset + up to 11 layers, optionally tied to a song. */
data class Scene(val basePresetId: String, val baseName: String, val layers: List<LayerSpec>, val baseMap: LayerMapping = LayerMapping()) {
    fun toJson(): String = JSONObject().apply {
        put("version", 1)
        put("base", basePresetId)
        put("baseName", baseName)
        put("baseFx", baseMap.fx)
        put("baseFxDetail", baseMap.detail)
        put("baseFxSync", baseMap.sync)
        put("layers", JSONArray().apply {
            layers.forEach { l ->
                put(JSONObject().apply {
                    put("preset", l.presetId)
                    put("name", l.name)
                    put("blend", l.blend)
                    put("opacity", l.opacity.toDouble())
                    put("band", l.band)
                    put("bandAmount", l.bandAmount.toDouble())
                    put("entry", l.entry)
                    put("entryPhrases", l.entryPhrases)
                    put("kind", l.kind)
                    put("style", l.style)
                    put("fx", l.fx)
                    put("fxFolds", l.fxFolds)
                    put("fxSync", l.fxSync)
                })
            }
        })
    }.toString(1)

    companion object {
        fun parse(json: String): Scene? = runCatching {
            val o = JSONObject(json)
            val arr = o.optJSONArray("layers") ?: JSONArray()
            Scene(
                basePresetId = o.getString("base"),
                baseName = o.optString("baseName"),
                layers = (0 until arr.length()).map {
                    val l = arr.getJSONObject(it)
                    LayerSpec(
                        presetId = l.getString("preset"),
                        name = l.optString("name"),
                        blend = l.optInt("blend", LayerSpec.BLEND_ADD),
                        opacity = l.optDouble("opacity", 0.6).toFloat(),
                        band = l.optInt("band", 0),
                        bandAmount = l.optDouble("bandAmount", 1.0).toFloat(),
                        entry = l.optInt("entry", LayerSpec.ENTRY_START),
                        entryPhrases = l.optInt("entryPhrases", 1),
                        kind = l.optInt("kind", LayerSpec.KIND_PRESET),
                        style = l.optInt("style", 0),
                        fx = l.optInt("fx", LayerSpec.FX_NONE),
                        fxFolds = l.optInt("fxFolds", 4).coerceIn(1, 6),
                        fxSync = l.optBoolean("fxSync", true),
                    )
                },
                baseMap = LayerMapping(o.optInt("baseFx", 0), o.optInt("baseFxDetail", 4).coerceIn(1, 6), o.optBoolean("baseFxSync", true)),
            )
        }.getOrNull()
    }
}

/** Per-song scenes in `filesDir/visualizer/scenes/<songId>.json` (exportable / shareable). */
class SceneStore(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "visualizer/scenes").apply { mkdirs() }
    private fun file(songId: String) = File(dir, songId.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json")

    suspend fun load(songId: String): Scene? = withContext(Dispatchers.IO) {
        file(songId).takeIf { it.exists() }?.readText()?.let(Scene::parse)
    }

    suspend fun save(songId: String, scene: Scene) = withContext(Dispatchers.IO) { file(songId).writeText(scene.toJson()) }

    suspend fun delete(songId: String) = withContext(Dispatchers.IO) { file(songId).delete() }
}
