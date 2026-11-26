/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** One video from the Pixabay video API. */
data class PixabayVideo(
    val id: Long,
    val user: String,
    val pageUrl: String,
    val tags: String,
    val duration: Int,
    val thumbnail: String,
    val url: String,
)

/**
 * Pixabay's official video API (https://pixabay.com/api/docs/), used with the
 * user's own free API key. Per the API terms: results are cached for 24 h,
 * requests are only made on explicit searches (no bulk/automated downloading),
 * and the source/author is shown with every result. Clips are only fetched when
 * the user picks one, and are stored privately in the app (never redistributed).
 */
object PixabayVideos {
    private const val PREFS = "visualizer_pixabay"
    private const val K_KEY = "api_key"
    private const val CACHE_MS = 24L * 60 * 60 * 1000

    fun apiKey(ctx: Context): String = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_KEY, "") ?: ""
    fun setApiKey(ctx: Context, key: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString(K_KEY, key.trim()) }

    private fun cacheFile(ctx: Context, q: String) =
        File(File(ctx.cacheDir, "pixabay").apply { mkdirs() }, q.lowercase().replace(Regex("[^a-z0-9]+"), "_") + ".json")

    suspend fun search(ctx: Context, query: String): Result<List<PixabayVideo>> = withContext(Dispatchers.IO) {
        runCatching {
            val key = apiKey(ctx)
            require(key.isNotBlank()) { "Add your Pixabay API key first" }
            val cache = cacheFile(ctx, query)
            val json = if (cache.exists() && System.currentTimeMillis() - cache.lastModified() < CACHE_MS) {
                cache.readText()
            } else {
                val q = URLEncoder.encode(query, "UTF-8")
                val c = URL("https://pixabay.com/api/videos/?key=${URLEncoder.encode(key, "UTF-8")}&q=$q&per_page=40&safesearch=true")
                    .openConnection() as HttpURLConnection
                c.connectTimeout = 15_000
                c.readTimeout = 20_000
                try {
                    when (c.responseCode) {
                        200 -> c.inputStream.bufferedReader().readText().also { cache.writeText(it) }
                        429 -> error("Pixabay rate limit reached — try again in a minute")
                        400, 401, 403 -> error("Pixabay rejected the API key")
                        else -> error("Pixabay error ${c.responseCode}")
                    }
                } finally {
                    c.disconnect()
                }
            }
            val hits = JSONObject(json).getJSONArray("hits")
            (0 until hits.length()).mapNotNull { i ->
                val h = hits.getJSONObject(i)
                val vids = h.getJSONObject("videos")
                // small (~960px) is plenty for a blended layer and keeps storage low
                val pick = listOf("small", "tiny", "medium").firstNotNullOfOrNull { k ->
                    vids.optJSONObject(k)?.takeIf { it.optString("url").isNotBlank() }
                } ?: return@mapNotNull null
                PixabayVideo(
                    id = h.getLong("id"),
                    user = h.optString("user"),
                    pageUrl = h.optString("pageURL"),
                    tags = h.optString("tags"),
                    duration = h.optInt("duration"),
                    thumbnail = pick.optString("thumbnail").ifBlank { vids.optJSONObject("tiny")?.optString("thumbnail") ?: "" },
                    url = pick.getString("url"),
                )
            }
        }
    }

    /**
     * Clips downloaded before tags were saved: look their tags up once by id (one request per clip,
     * only for pixabay-<id> files with no tags yet).
     */
    suspend fun backfillTags(ctx: Context) = withContext(Dispatchers.IO) {
        val key = apiKey(ctx).takeIf { it.isNotBlank() } ?: return@withContext
        val dir = File(ctx.filesDir, "visualizer/videos")
        dir.listFiles { f -> f.name.matches(Regex("""pixabay-\d+\.mp4""")) }.orEmpty().forEach { f ->
            val side = File(dir, f.name + ".json")
            val has = runCatching { (JSONObject(side.readText()).optJSONArray("tags")?.length() ?: 0) > 0 }.getOrDefault(false)
            if (has) return@forEach
            runCatching {
                val id = f.name.removePrefix("pixabay-").removeSuffix(".mp4")
                val c = URL("https://pixabay.com/api/videos/?key=${URLEncoder.encode(key, "UTF-8")}&id=$id").openConnection() as HttpURLConnection
                c.connectTimeout = 10_000
                c.readTimeout = 10_000
                try {
                    if (c.responseCode != 200) return@runCatching
                    val h = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("hits").optJSONObject(0) ?: return@runCatching
                    VideoDescriptors.saveTags(f, h.optString("tags").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }, h.optString("user"))
                } finally {
                    c.disconnect()
                }
            }
        }
    }

    /** Download one clip (on the user's request) into the video library as a layer. */
    suspend fun download(ctx: Context, v: PixabayVideo): LayerSpec? = withContext(Dispatchers.IO) {
        runCatching {
            val name = "pixabay-${v.id}.mp4"
            val f = VideoLibrary.fileFor(ctx, VideoLibrary.PREFIX + name)
            if (!f.exists()) {
                val c = URL(v.url).openConnection() as HttpURLConnection
                c.connectTimeout = 15_000
                c.readTimeout = 60_000
                try {
                    require(c.responseCode == 200) { "download failed (${c.responseCode})" }
                    c.inputStream.use { ins -> f.outputStream().use { ins.copyTo(it) } }
                } finally {
                    c.disconnect()
                }
            }
            VideoDescriptors.saveTags(f, v.tags.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }, v.user)
            LayerSpec(
                presetId = VideoLibrary.PREFIX + name,
                name = v.tags.split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(2).joinToString(" ")
                    .ifBlank { "Pixabay clip" } + " #${v.id} — ${v.user}",
                blend = LayerSpec.BLEND_KEY,
                opacity = 0.75f,
                kind = LayerSpec.KIND_VIDEO,
            )
        }.getOrNull()
    }
}

@Composable
fun PixabaySheet(onPicked: (LayerSpec) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var key by remember { mutableStateOf(PixabayVideos.apiKey(context)) }
    var query by remember { mutableStateOf("visualizer loop") }
    var results by remember { mutableStateOf<List<PixabayVideo>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf<Long?>(null) }
    var editingKey by remember { mutableStateOf(key.isBlank()) }

    fun runSearch() {
        busy = true
        error = null
        scope.launch {
            PixabayVideos.search(context, query)
                .onSuccess { results = it }
                .onFailure {
                    error = it.message
                    if (it.message?.contains("API key") == true) editingKey = true
                }
            busy = false
        }
    }
    LaunchedEffect(Unit) { if (key.isNotBlank()) runSearch() }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberVizSheetState()) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text("Pixabay video loops", style = MaterialTheme.typography.titleLarge)
            Text(
                "Free clips under the Pixabay Content License, fetched with your own free API key (pixabay.com/api/docs). " +
                    "Clips are saved privately for your layers.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            if (editingKey) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(value = key, onValueChange = { key = it }, singleLine = true, modifier = Modifier.weight(1f), placeholder = { Text("Pixabay API key") })
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(onClick = {
                        PixabayVideos.setApiKey(context, key)
                        if (key.isNotBlank()) {
                            editingKey = false
                            runSearch()
                        }
                    }) { Text("Save") }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.weight(1f), placeholder = { Text("Search clips") })
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(onClick = { runSearch() }, enabled = !busy) { Text("Search") }
                    TextButton(onClick = { editingKey = true }) { Text("Key") }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Spacer(Modifier.height(8.dp))
            LazyVerticalGrid(
                columns = GridCells.Adaptive(150.dp),
                modifier = Modifier.fillMaxWidth().height(440.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(results, key = { it.id }) { v ->
                    Column(
                        Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable(enabled = downloading == null) {
                                downloading = v.id
                                scope.launch {
                                    val spec = PixabayVideos.download(context, v)
                                    downloading = null
                                    if (spec != null) onPicked(spec)
                                    else Toast.makeText(context, "Download failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                    ) {
                        Box {
                            AsyncImage(
                                model = v.thumbnail,
                                contentDescription = v.tags,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                            )
                            if (downloading == v.id) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.BottomCenter))
                        }
                        Text(
                            "${v.duration}s · by ${v.user} on Pixabay",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(6.dp)
                        )
                    }
                }
            }
        }
    }
}
