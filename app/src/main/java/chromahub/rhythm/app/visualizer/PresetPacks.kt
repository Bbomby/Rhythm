/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

/** One downloadable preset pack listed in a source's index.json. */
data class PackInfo(
    val id: String,
    val name: String,
    val description: String,
    val presets: Int,
    val bytes: Long,
    val sha256: String,
    val url: String,
    val license: String,
    val sourceName: String,
)

/**
 * Optional preset packs. A *source* is any URL serving an `index.json`
 * (see rhythm-viz-presets/tools/makepack.py): GitHub Releases, a NAS, the same
 * box as Navidrome... Packs are opt-in, verified by SHA-256, and unpacked into
 * `filesDir/visualizer/presets/packs/<id>/` where [PresetLibrary] picks them up.
 */
class PresetPacks private constructor(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("visualizer_packs", Context.MODE_PRIVATE)
    private val packsDir = File(app.filesDir, "visualizer/presets/packs").apply { mkdirs() }

    private val _sources = MutableStateFlow(prefs.getStringSet(K_SOURCES, emptySet())!!.sorted())
    val sources: StateFlow<List<String>> = _sources.asStateFlow()

    /** pack id -> installed sha256 */
    private val _installed = MutableStateFlow(loadInstalled())
    val installed: StateFlow<Map<String, String>> = _installed.asStateFlow()

    fun addSource(url: String) {
        val u = normalize(url) ?: return
        val s = (_sources.value + u).distinct().sorted()
        _sources.value = s
        prefs.edit { putStringSet(K_SOURCES, s.toSet()) }
    }

    fun removeSource(url: String) {
        val s = _sources.value - url
        _sources.value = s
        prefs.edit { putStringSet(K_SOURCES, s.toSet()) }
    }

    /** Accepts a folder URL or a direct index.json URL. */
    private fun normalize(url: String): String? {
        val t = url.trim()
        if (!(t.startsWith("http://") || t.startsWith("https://"))) return null
        return if (t.endsWith(".json")) t else t.trimEnd('/') + "/index.json"
    }

    suspend fun fetch(indexUrl: String): Result<List<PackInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val text = withConn(indexUrl) { it.inputStream.bufferedReader().readText() }
            val o = JSONObject(text)
            val sourceName = o.optString("name", URL(indexUrl).host)
            val arr = o.getJSONArray("packs")
            (0 until arr.length()).map { i ->
                val p = arr.getJSONObject(i)
                PackInfo(
                    id = p.getString("id").replace(Regex("[^A-Za-z0-9._-]"), "_"),
                    name = p.optString("name", p.getString("id")),
                    description = p.optString("description"),
                    presets = p.optInt("presets"),
                    bytes = p.optLong("bytes"),
                    sha256 = p.optString("sha256").lowercase(),
                    url = URL(URL(indexUrl), p.getString("url")).toString(),
                    license = p.optString("license"),
                    sourceName = sourceName,
                )
            }
        }
    }

    /** Download, verify and unpack. [progress] receives 0..1. Returns presets installed. */
    suspend fun install(pack: PackInfo, progress: (Float) -> Unit): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val tmp = File(app.cacheDir, "pack-${pack.id}.zip")
            val md = MessageDigest.getInstance("SHA-256")
            withConn(pack.url) { c ->
                val total = c.contentLengthLong.takeIf { it > 0 } ?: pack.bytes
                c.inputStream.use { ins ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = ins.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            md.update(buf, 0, n)
                            done += n
                            if (total > 0) progress((done.toFloat() / total).coerceIn(0f, 0.95f))
                        }
                    }
                }
            }
            val sha = md.digest().joinToString("") { "%02x".format(it) }
            if (pack.sha256.isNotEmpty() && sha != pack.sha256) {
                tmp.delete()
                error("checksum mismatch — download corrupted or pack changed on the server")
            }
            val dir = File(packsDir, pack.id)
            dir.deleteRecursively()
            dir.mkdirs()
            var count = 0
            ZipInputStream(tmp.inputStream().buffered()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (!e.isDirectory && e.name.substringAfterLast('/') == "descriptors.tsv") {
                        File(dir, ".descriptors.tsv").outputStream().use { z.copyTo(it) }
                        continue
                    }
                    if (e.isDirectory || !e.name.endsWith(".milk", true)) continue
                    // flatten paths and block zip-slip
                    val name = e.name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    File(dir, name).outputStream().use { z.copyTo(it) }
                    count++
                }
            }
            tmp.delete()
            File(dir, ".pack").writeText(pack.name)
            saveInstalled(_installed.value + (pack.id to sha))
            progress(1f)
            count
        }
    }

    suspend fun uninstall(id: String) = withContext(Dispatchers.IO) {
        File(packsDir, id).deleteRecursively()
        saveInstalled(_installed.value - id)
    }

    private inline fun <T> withConn(url: String, block: (HttpURLConnection) -> T): T {
        val c = open(url)
        try {
            return block(c)
        } finally {
            c.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "Rhythm-Visualizer")
        if (c.responseCode !in 200..299) {
            val code = c.responseCode
            c.disconnect()
            error("HTTP $code for $url")
        }
        return c
    }

    private fun loadInstalled(): Map<String, String> =
        runCatching {
            val o = JSONObject(prefs.getString(K_INSTALLED, "{}")!!)
            o.keys().asSequence().associateWith { o.getString(it) }
        }.getOrDefault(emptyMap())

    private fun saveInstalled(m: Map<String, String>) {
        _installed.value = m
        prefs.edit { putString(K_INSTALLED, JSONObject(m).toString()) }
    }

    companion object {
        private const val K_SOURCES = "sources"
        private const val K_INSTALLED = "installed"

        @Volatile private var instance: PresetPacks? = null
        fun get(context: Context): PresetPacks =
            instance ?: synchronized(this) { instance ?: PresetPacks(context).also { instance = it } }
    }
}
