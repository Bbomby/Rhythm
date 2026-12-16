/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import chromahub.rhythm.app.BuildConfig
import chromahub.rhythm.app.features.streaming.data.provider.UserTrustManager
import chromahub.rhythm.app.features.streaming.data.repository.DownloadFiles
import chromahub.rhythm.app.infrastructure.service.player.automix.TagBpmReader
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.visualizer.NativeVisualizer
import chromahub.rhythm.app.visualizer.SongMap
import chromahub.rhythm.app.visualizer.SongStructure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Whole-file song analysis for songs that have not been played yet. Decodes the file with
 * the platform codecs and feeds the same native analyser the visualizer's live tap uses, so
 * both write the same cached song map.
 */
object TrackAnalysis {
    private const val TAG = "TrackAnalysis"
    /** Maps older than this lack the drop profile (bands, rhythm grid, riddim score) Auto DJ pairs songs with. */
    private const val MIN_VERSION = 4
    private const val MIN_DURATION_MS = 45_000L
    /** Longer files are mixes or podcasts, not songs to mix. */
    private const val MAX_DURATION_MS = 15 * 60_000L
    private const val STALL_TIMEOUT_MS = 20_000L

    /** Bitrate asked of a streaming server for analysis; the full-quality file is not needed. */
    private const val ANALYSIS_KBPS = 128

    private fun isHttp(uri: Uri) = uri.scheme?.lowercase().let { it == "http" || it == "https" }

    private fun isLocal(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase()
        return scheme == "content" || scheme == "file" || (scheme == null && uri.path?.startsWith("/") == true)
    }

    /**
     * The song as a file on this device: a local library song, or a streaming song that has
     * been downloaded (its library entry still carries the server URL). Null when it must be fetched.
     */
    internal fun localUri(context: Context, song: Song): Uri? {
        if (isLocal(song.uri)) {
            return if (song.uri.scheme == null) Uri.fromFile(File(song.uri.path!!)) else song.uri
        }
        val downloaded = DownloadFiles.resolve(File(context.filesDir, "streaming_downloads"), song.id)
        return downloaded.takeIf { it.exists() && it.length() > 0 }?.let(Uri::fromFile)
    }

    /** True when the song is a local file or a server stream this analyser can read. */
    fun canAnalyse(song: Song): Boolean =
        (isLocal(song.uri) || isHttp(song.uri)) && song.duration in MIN_DURATION_MS..MAX_DURATION_MS

    fun isCached(context: Context, songId: String): Boolean = SongStructure.mapFile(context, songId).exists()

    /** The cached map, if the song has been analysed in a format Auto DJ can use. */
    suspend fun cached(context: Context, songId: String): SongMap? = withContext(Dispatchers.IO) {
        val f = SongStructure.mapFile(context, songId)
        if (!f.exists()) return@withContext null
        runCatching { SongMap.parse(f.readText()) }.getOrNull()?.takeIf { it.version >= MIN_VERSION }
    }

    /** Cached map, or a fresh analysis of the file. Null when the song cannot be analysed. */
    suspend fun mapFor(context: Context, song: Song): SongMap? {
        cached(context, song.id)?.let { return it }
        if (!NativeVisualizer.isAvailable || !canAnalyse(song)) return null
        return withContext(Dispatchers.IO) {
            val local = localUri(context, song)
            val json = (if (local != null) decodeAndAnalyse(context, local, coroutineContext) else null)
                ?: (if (isHttp(song.uri)) analyseStream(context, song, coroutineContext) else null)
                ?: return@withContext null
            val map = SongMap.parse(json) ?: return@withContext null
            if (map.beats.size >= 16) {
                runCatching { SongStructure.mapFile(context, song.id).writeText(json) }
            }
            map
        }
    }

    /** Profile for mixing, from the cached or fresh analysis plus the file's key tag. */
    suspend fun profileFor(context: Context, song: Song): TrackProfile? {
        val stamp = withContext(Dispatchers.IO) { stampFor(context, song) }
        if (stamp != null) {
            profiles(context)[song.id]?.takeIf { it.first == stamp }?.let { return it.second.copy(artist = song.artist) }
        }
        val map = mapFor(context, song) ?: return null
        val tagKey = withContext(Dispatchers.IO) {
            val local = localUri(context, song) ?: return@withContext null
            runCatching { TagBpmReader.readFromUri(context, local).initialKey }.getOrNull()
        }
        val profile = MixPoints.profile(song.id, song.artist, song.duration, map, tagKey) ?: return null
        withContext(Dispatchers.IO) { stampFor(context, song) }?.let {
            profiles(context)[song.id] = it to profile
            profilesDirty = true
        }
        return profile
    }

    // Profiles are a few numbers per song; re-deriving them means parsing every beat of the
    // analysis and re-reading the file's tags, which is slow across a whole library.
    private var profileCache: ConcurrentHashMap<String, Pair<String, TrackProfile>>? = null
    @Volatile private var profilesDirty = false
    private const val PROFILE_FORMAT = 7

    private fun profilesFile(context: Context) = File(SongStructure.mapFile(context, "x").parentFile, "autodj_profiles.json")

    /** What a cached profile depends on: the analysis, the song length, and whether tags were readable. */
    private fun stampFor(context: Context, song: Song): String? {
        val f = SongStructure.mapFile(context, song.id)
        val modified = f.lastModified()
        if (modified == 0L) return null
        return "$modified/${f.length()}/${song.duration}/${if (localUri(context, song) != null) 1 else 0}"
    }

    private suspend fun profiles(context: Context): ConcurrentHashMap<String, Pair<String, TrackProfile>> {
        profileCache?.let { return it }
        return withContext(Dispatchers.IO) {
            synchronized(this@TrackAnalysis) {
                profileCache ?: ConcurrentHashMap<String, Pair<String, TrackProfile>>().also { out ->
                    runCatching {
                        val root = JSONObject(profilesFile(context).readText())
                        if (root.optInt("format") == PROFILE_FORMAT) {
                            val items = root.getJSONObject("items")
                            for (id in items.keys()) {
                                val o = items.getJSONObject(id)
                                val ph = o.getJSONArray("out")
                                val inPh = o.getJSONArray("inPhrases")
                                out[id] = o.getString("stamp") to TrackProfile(
                                    songId = id,
                                    artist = "",
                                    durationMs = o.getLong("dur"),
                                    bpm = o.getDouble("bpm").toFloat(),
                                    camelot = o.optString("camelot").takeIf { it.isNotEmpty() },
                                    keyName = o.optString("key").takeIf { it.isNotEmpty() },
                                    rms = o.getDouble("rms").toFloat(),
                                    flux = o.getDouble("flux").toFloat(),
                                    bright = o.getDouble("bright").toFloat(),
                                    mixInMs = o.getLong("in"),
                                    introEndMs = o.getLong("introEnd"),
                                    mixOutMs = o.getLong("mixOut"),
                                    endMs = o.getLong("end"),
                                    outPhrasesMs = List(ph.length()) { ph.getLong(it) },
                                    inPhrasesMs = List(inPh.length()) { inPh.getLong(it) },
                                    hasOutro = o.getBoolean("hasOutro"),
                                    riddim = o.optDouble("riddim", 0.0).toFloat(),
                                    mashOutMs = o.optLong("mashOut", -1),
                                    dropInMs = o.optLong("dropIn", -1),
                                    dropOutMs = o.optLong("dropOut", -1),
                                    dropStartMs = o.optLong("dropStart", -1),
                                    dropShare = o.optDouble("dropShare", 0.0).toFloat(),
                                    mix = o.optJSONObject("mix")?.let { m ->
                                        fun grid(k: String) = m.getJSONArray(k).let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
                                        SongMap.Mix(
                                            bands = grid("bands"), low = grid("low"), mid = grid("mid"), high = grid("high"),
                                            repetition = m.getDouble("rep").toFloat(),
                                            sparse = m.getDouble("sparse").toFloat(),
                                            stab = m.getDouble("stab").toFloat(),
                                            subNote = m.getInt("sub"),
                                            subSteady = m.getDouble("subSteady").toFloat(),
                                            atonal = m.getDouble("atonal").toFloat(),
                                            bright = m.getDouble("bright").toFloat(),
                                        )
                                    },
                                )
                            }
                        }
                    }
                    profileCache = out
                }
            }
        }
    }

    /** Writes profiles learned since the last save. Call after a batch of [profileFor]. */
    suspend fun saveProfiles(context: Context) {
        if (!profilesDirty) return
        val cache = profileCache ?: return
        withContext(Dispatchers.IO) {
            profilesDirty = false
            runCatching {
                val items = JSONObject()
                for ((id, entry) in cache) {
                    val p = entry.second
                    items.put(id, JSONObject().apply {
                        put("stamp", entry.first)
                        put("dur", p.durationMs)
                        put("bpm", p.bpm.toDouble())
                        p.camelot?.let { put("camelot", it) }
                        p.keyName?.let { put("key", it) }
                        put("rms", p.rms.toDouble())
                        put("flux", p.flux.toDouble())
                        put("bright", p.bright.toDouble())
                        put("in", p.mixInMs)
                        put("introEnd", p.introEndMs)
                        put("mixOut", p.mixOutMs)
                        put("end", p.endMs)
                        put("out", JSONArray(p.outPhrasesMs))
                        put("inPhrases", JSONArray(p.inPhrasesMs))
                        put("hasOutro", p.hasOutro)
                        put("riddim", p.riddim.toDouble())
                        put("mashOut", p.mashOutMs)
                        put("dropIn", p.dropInMs)
                        put("dropOut", p.dropOutMs)
                        put("dropStart", p.dropStartMs)
                        put("dropShare", p.dropShare.toDouble())
                        p.mix?.let { m ->
                            fun grid(v: FloatArray) = JSONArray().apply { v.forEach { put(it.toDouble()) } }
                            put("mix", JSONObject().apply {
                                put("bands", grid(m.bands)); put("low", grid(m.low)); put("mid", grid(m.mid)); put("high", grid(m.high))
                                put("rep", m.repetition.toDouble()); put("sparse", m.sparse.toDouble()); put("stab", m.stab.toDouble())
                                put("sub", m.subNote); put("subSteady", m.subSteady.toDouble())
                                put("atonal", m.atonal.toDouble()); put("bright", m.bright.toDouble())
                            })
                        }
                    })
                }
                val file = profilesFile(context)
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(JSONObject().put("format", PROFILE_FORMAT).put("items", items).toString())
                if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
            }.onFailure { profilesDirty = true }
        }
    }

    /**
     * Analyses a song that lives on a streaming server: fetches it to a temporary file with the
     * app's own HTTP client (which trusts the user's server certificate) and decodes that.
     * Subsonic servers are first asked for a small transcode, since a lossless file is tens of
     * megabytes and the analyser works at 22 kHz anyway.
     */
    private fun analyseStream(context: Context, song: Song, job: CoroutineContext): String? {
        val dir = File(context.cacheDir, "autodj").apply { mkdirs() }
        val tmp = File(dir, song.id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".tmp")
        try {
            val light = lightUrl(song.uri)
            if (light != null && download(light, tmp, job)) {
                decodeAndAnalyse(context, Uri.fromFile(tmp), job)?.let { return it }
            }
            job.ensureActive()
            if (!download(song.uri.toString(), tmp, job)) return null
            return decodeAndAnalyse(context, Uri.fromFile(tmp), job)
        } finally {
            tmp.delete()
        }
    }

    /** The same Subsonic stream as a low-bitrate Opus transcode, or null for other servers. */
    private fun lightUrl(uri: Uri): String? {
        if (uri.path?.endsWith("/rest/stream.view") != true) return null
        val b = uri.buildUpon().clearQuery()
        for (name in uri.queryParameterNames) {
            if (name == "maxBitRate" || name == "format") continue
            uri.getQueryParameters(name).forEach { b.appendQueryParameter(name, it) }
        }
        return b.appendQueryParameter("maxBitRate", ANALYSIS_KBPS.toString())
            .appendQueryParameter("format", "opus")
            .build().toString()
    }

    private val http by lazy {
        UserTrustManager.buildUserTrustingHttpClientBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private fun download(url: String, to: File, job: CoroutineContext): Boolean {
        try {
            val request = Request.Builder().url(url)
                .header("User-Agent", "Rhythm/${BuildConfig.VERSION_NAME} (Android)")
                .build()
            http.newCall(request).execute().use { resp ->
                // Subsonic reports errors as a 200 response with a JSON or XML body
                val type = resp.header("Content-Type").orEmpty().lowercase()
                if (!resp.isSuccessful || "json" in type || "xml" in type || type.startsWith("text/")) return false
                resp.body.byteStream().use { input ->
                    to.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            job.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            return to.length() > 0
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cannot fetch stream: ${e.javaClass.simpleName}")
            return false
        }
    }

    private fun decodeAndAnalyse(context: Context, uri: Uri, job: CoroutineContext): String? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var handle = 0L
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            extractor.selectTrack(track)
            codec = MediaCodec.createDecoderByType(mime).also {
                it.configure(format, null, null, 0)
                it.start()
            }
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var pcm16 = true
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var lastProgress = SystemClock.elapsedRealtime()
            while (true) {
                job.ensureActive()
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i) ?: return null
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 5_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val out = codec.outputFormat
                    channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    sampleRate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    pcm16 = !out.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                        out.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT
                } else if (o >= 0) {
                    lastProgress = SystemClock.elapsedRealtime()
                    if (info.size > 0) {
                        if (!pcm16 || channels <= 0) return null
                        if (handle == 0L) handle = NativeVisualizer.nativeOfflineBegin(sampleRate)
                        val out = codec.getOutputBuffer(o)
                        if (out != null && out.isDirect) {
                            NativeVisualizer.nativeOfflinePush(handle, out, info.offset, info.size, channels)
                        }
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(o, false)
                    if (eos) break
                } else if (SystemClock.elapsedRealtime() - lastProgress > STALL_TIMEOUT_MS) {
                    Log.w(TAG, "decoder stalled")
                    return null
                }
            }
            if (handle == 0L) return null
            val h = handle
            handle = 0L
            return NativeVisualizer.nativeOfflineFinish(h, true).takeIf { it.isNotEmpty() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cannot analyse: ${e.javaClass.simpleName} ${e.message}")
            return null
        } finally {
            if (handle != 0L) NativeVisualizer.nativeOfflineFinish(handle, false)
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
