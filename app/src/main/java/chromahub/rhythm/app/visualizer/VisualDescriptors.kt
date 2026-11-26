/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

/** What a preset looks like, from rhythm-viz `describe` (all 0..1 except hue 0..360). */
data class PresetDesc(val motion: Float, val react: Float, val busy: Float, val bright: Float, val hue: Float, val sat: Float) {
    /** false for presets that couldn't be described (stored as -1 so they aren't retried) */
    val valid: Boolean get() = motion >= 0f
}

/** What a video clip looks like, plus words describing it (Pixabay tags or file name). */
data class VideoDesc(val bright: Float, val hue: Float, val sat: Float, val motion: Float, val tags: List<String>)

/**
 * Preset descriptors, keyed by file name. Sources, in order:
 *  - `.descriptors.tsv` inside each installed pack folder (shipped in the pack zip, made by `milkdesc`),
 *  - `files/visualizer/descriptors.tsv`, presets described on the phone (bundled and imported ones).
 */
object DescriptorIndex {
    private const val TAG = "DescriptorIndex"
    @Volatile private var cache: Map<String, PresetDesc>? = null

    private fun localFile(ctx: Context) = File(ctx.filesDir, "visualizer/descriptors.tsv")

    fun keyOf(ref: PresetRef): String = ref.id.substringAfterLast('/').substringAfterLast(':')

    private fun parseInto(f: File, out: MutableMap<String, PresetDesc>) {
        if (!f.exists()) return
        f.forEachLine { line ->
            if (line.startsWith("#name\t")) return@forEachLine
            val p = line.split('\t')
            if (p.size < 7) return@forEachLine
            val v = p.subList(1, 7).map { it.toFloatOrNull() ?: return@forEachLine }
            out[p[0]] = PresetDesc(v[0], v[1], v[2], v[3], v[4], v[5])
        }
    }

    suspend fun load(ctx: Context, reload: Boolean = false): Map<String, PresetDesc> = withContext(Dispatchers.IO) {
        cache?.takeIf { !reload }?.let { return@withContext it }
        val m = HashMap<String, PresetDesc>(65536)
        File(ctx.filesDir, "visualizer/presets/packs").listFiles()?.forEach { parseInto(File(it, ".descriptors.tsv"), m) }
        parseInto(localFile(ctx), m)
        cache = m
        Log.i(TAG, "loaded ${m.size} preset descriptors")
        m
    }

    /** Describe up to [limit] presets that have no descriptor yet (runs the preset headless, ~5 ms each). */
    suspend fun fillMissing(ctx: Context, presets: List<PresetRef>, library: PresetLibrary, limit: Int = 600): Int = withContext(Dispatchers.Default) {
        val have = load(ctx)
        val missing = presets.filter { keyOf(it) !in have }.take(limit)
        if (missing.isEmpty()) return@withContext 0
        val out = FloatArray(6)
        val added = HashMap<String, PresetDesc>()
        val f = localFile(ctx)
        f.parentFile?.mkdirs()
        f.appendText(buildString {
            for (ref in missing) {
                coroutineContext.ensureActive()
                val text = library.read(ref)
                // presets that can't run are recorded too (all -1) so they aren't retried every launch
                if (text == null || !NativeVisualizer.nativeDescribe(ref.name, text, out)) out.fill(-1f)
                val d = PresetDesc(out[0], out[1], out[2], out[3], out[4], out[5])
                added[keyOf(ref)] = d
                append(keyOf(ref)).append('\t').append(out.joinToString("\t") { "%.3f".format(java.util.Locale.ROOT, it) }).append('\n')
            }
        })
        cache = have + added
        Log.i(TAG, "described ${added.count { it.value.valid }} presets on device (${added.count { !it.value.valid }} could not run)")
        added.size
    }
}

/** Video clip descriptors, stored next to each clip as `<clip>.json`. */
object VideoDescriptors {
    private fun sidecar(f: File) = File(f.parentFile, f.name + ".json")

    /** Words from a file name, e.g. "neon-tunnel_loop 4k.mp4" -> [neon, tunnel, loop]. */
    fun wordsOf(name: String): List<String> =
        name.substringBeforeLast('.').lowercase().split(Regex("[^a-z]+")).filter { it.length >= 3 && it !in setOf("pixabay", "mp4", "webm", "video") }

    fun saveTags(f: File, tags: List<String>, user: String? = null) {
        val o = runCatching { JSONObject(sidecar(f).readText()) }.getOrDefault(JSONObject())
        o.put("tags", JSONArray(tags))
        if (user != null) o.put("user", user)
        sidecar(f).writeText(o.toString())
    }

    /** Auto scenes may use this clip (default yes). "Manual only" clips are only used when the user adds them. */
    fun autoAllowed(ctx: Context, id: String): Boolean {
        val f = VideoLibrary.fileFor(ctx, id)
        return runCatching { JSONObject(sidecar(f).readText()).optBoolean("auto", true) }.getOrDefault(true)
    }

    fun setAutoAllowed(ctx: Context, id: String, allowed: Boolean) {
        val f = VideoLibrary.fileFor(ctx, id)
        val o = runCatching { JSONObject(sidecar(f).readText()) }.getOrDefault(JSONObject())
        o.put("auto", allowed)
        sidecar(f).writeText(o.toString())
    }

    /** Clips auto scenes may use, with descriptors (measured on first use, then cached). */
    suspend fun all(ctx: Context): List<Pair<String, VideoDesc>> = withContext(Dispatchers.IO) {
        val dir = File(ctx.filesDir, "visualizer/videos")
        dir.listFiles { f -> f.isFile && !f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }
            .filter { f -> autoAllowed(ctx, VideoLibrary.PREFIX + f.name) }
            .mapNotNull { f ->
            coroutineContext.ensureActive()
            describe(f)?.let { VideoLibrary.PREFIX + f.name to it }
        }
    }

    private fun describe(f: File): VideoDesc? {
        val sc = sidecar(f)
        val o = runCatching { JSONObject(sc.readText()) }.getOrDefault(JSONObject())
        val tags = o.optJSONArray("tags")?.let { a -> (0 until a.length()).map { a.getString(it).lowercase() } } ?: wordsOf(f.name)
        if (o.has("bright")) {
            return VideoDesc(o.getDouble("bright").toFloat(), o.getDouble("hue").toFloat(), o.getDouble("sat").toFloat(), o.getDouble("motion").toFloat(), tags)
        }
        val mmr = MediaMetadataRetriever()
        return runCatching {
            mmr.setDataSource(f.absolutePath)
            val durUs = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 4000L) * 1000
            val frames = listOf(0.2, 0.5, 0.8).mapNotNull { k ->
                mmr.getFrameAtTime((durUs * k).toLong(), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { Bitmap.createScaledBitmap(it, 32, 18, true) }
            }
            if (frames.isEmpty()) return@runCatching null
            var lum = 0f
            var r = 0f
            var g = 0f
            var b = 0f
            var diff = 0f
            val n = 32 * 18
            var prev: IntArray? = null
            for (bmp in frames) {
                val px = IntArray(n)
                bmp.getPixels(px, 0, 32, 0, 0, 32, 18)
                for ((i, c) in px.withIndex()) {
                    val cr = Color.red(c) / 255f
                    val cg = Color.green(c) / 255f
                    val cb = Color.blue(c) / 255f
                    val l = 0.299f * cr + 0.587f * cg + 0.114f * cb
                    lum += l
                    r += cr * l
                    g += cg * l
                    b += cb * l
                    prev?.let { p -> diff += abs(l - (0.299f * Color.red(p[i]) + 0.587f * Color.green(p[i]) + 0.114f * Color.blue(p[i])) / 255f) }
                }
                prev = px
            }
            val hsv = FloatArray(3)
            val s = (r + g + b).coerceAtLeast(1e-3f)
            Color.colorToHSV(Color.rgb((255 * r / s * 1.5f).toInt().coerceIn(0, 255), (255 * g / s * 1.5f).toInt().coerceIn(0, 255), (255 * b / s * 1.5f).toInt().coerceIn(0, 255)), hsv)
            val d = VideoDesc(
                bright = lum / (n * frames.size),
                hue = hsv[0],
                sat = hsv[1],
                motion = (diff / (n * (frames.size - 1).coerceAtLeast(1)) * 4f).coerceIn(0f, 1f),
                tags = tags,
            )
            o.put("bright", d.bright.toDouble()).put("hue", d.hue.toDouble()).put("sat", d.sat.toDouble()).put("motion", d.motion.toDouble())
            if (!o.has("tags") && tags.isNotEmpty()) o.put("tags", JSONArray(tags))
            sc.writeText(o.toString())
            d
        }.getOrNull().also { runCatching { mmr.release() } }
    }
}
