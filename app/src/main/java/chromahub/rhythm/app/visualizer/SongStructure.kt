/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import chromahub.rhythm.app.djmix.DjSet
import chromahub.rhythm.app.djmix.DjSets
import chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** A song's analysed structure (all times in seconds of song position). */
data class SongMap(
    val bpm: Float,
    val duration: Float,
    val beats: FloatArray,
    val downbeats: FloatArray,
    val phrases: FloatArray,
    val sections: List<Section>,
    /** Analysis format: 3 and later carry key, tempo track and loudness. */
    val version: Int = 2,
    /** Key as a note name ("Am") and Camelot code ("8A"); null when the song has no clear key. */
    val key: String? = null,
    val camelot: String? = null,
    /** How clearly the key beat the runner-up (0..1). Below ~0.1 it is a guess. */
    val keyConfidence: Float = 0f,
    /** Key over time; a single entry unless the song changes key. */
    val keys: List<KeyChange> = emptyList(),
    /** Tempo over time; a single entry unless the tempo shifts. */
    val tempos: List<TempoChange> = emptyList(),
    /** Raw loudness, onset rate and high-band share: inputs for an energy rating. */
    val rms: Float = 0f,
    val flux: Float = 0f,
    val bright: Float = 0f,
    /** 0..1: how much the song behaves like riddim (format 4 and later). */
    val riddim: Float = 0f,
    /** How the loud sections use the spectrum and the bar; null when not measured. */
    val mix: Mix? = null,
) {
    /**
     * The loud sections (drops) of a song, measured bar by bar.
     * @param bands balance between sub, bass, low-mid, mid, high-mid and high (sums to 1).
     * @param low where in the bar the sub and bass are busy, per 16th note (0..1); [mid] and [high] likewise.
     * @param repetition how alike consecutive bars are.
     * @param sparse share of 16ths where bass and mids are nearly silent.
     * @param stab how sharply the average bar switches between hit and gap.
     * @param subNote MIDI note of the most common sub-bass note, or -1.
     * @param subSteady share of the loud sections spent on that note.
     * @param atonal how evenly the notes are spread (growls high, chords low).
     * @param bright share of the level above 1.6 kHz.
     */
    data class Mix(
        val bands: FloatArray,
        val low: FloatArray,
        val mid: FloatArray,
        val high: FloatArray,
        val repetition: Float,
        val sparse: Float,
        val stab: Float,
        val subNote: Int,
        val subSteady: Float,
        val atonal: Float = 0f,
        val bright: Float = 0f,
    )
    data class Section(val start: Float, val end: Float, val energy: Float, val kind: String)
    data class KeyChange(val t: Float, val key: String, val camelot: String)
    data class TempoChange(val t: Float, val bpm: Float)

    companion object {
        fun parse(json: String): SongMap? = runCatching {
            val o = JSONObject(json)
            // v1 maps came from an older section detector: re-learn them
            if (o.optInt("version", 1) < 2) return null
            fun arr(k: String): FloatArray {
                val a = o.optJSONArray(k) ?: return FloatArray(0)
                return FloatArray(a.length()) { a.getDouble(it).toFloat() }
            }
            val secs = o.optJSONArray("sections")
            SongMap(
                bpm = o.optDouble("bpm").toFloat(),
                duration = o.optDouble("duration").toFloat(),
                beats = arr("beats"),
                downbeats = arr("downbeats"),
                phrases = arr("phrases"),
                sections = (0 until (secs?.length() ?: 0)).map {
                    val s = secs!!.getJSONObject(it)
                    Section(s.getDouble("start").toFloat(), s.getDouble("end").toFloat(), s.getDouble("energy").toFloat(), s.getString("kind"))
                },
                version = o.optInt("version", 2),
                key = o.optString("key").takeIf { it.isNotEmpty() },
                camelot = o.optString("camelot").takeIf { it.isNotEmpty() },
                keyConfidence = o.optDouble("keyConf", 0.0).toFloat(),
                keys = o.optJSONArray("keys")?.let { a ->
                    (0 until a.length()).map { i ->
                        val k = a.getJSONObject(i)
                        KeyChange(k.getDouble("t").toFloat(), k.getString("key"), k.getString("camelot"))
                    }
                } ?: emptyList(),
                tempos = o.optJSONArray("tempos")?.let { a ->
                    (0 until a.length()).map { i ->
                        val k = a.getJSONObject(i)
                        TempoChange(k.getDouble("t").toFloat(), k.getDouble("bpm").toFloat())
                    }
                } ?: emptyList(),
                rms = o.optDouble("rms", 0.0).toFloat(),
                flux = o.optDouble("flux", 0.0).toFloat(),
                bright = o.optDouble("bright", 0.0).toFloat(),
                riddim = o.optDouble("riddim", 0.0).toFloat(),
                mix = o.optJSONObject("mix")?.let { m ->
                    fun grid(k: String): FloatArray {
                        val a = m.optJSONArray(k) ?: return FloatArray(0)
                        return FloatArray(a.length()) { a.getDouble(it).toFloat() }
                    }
                    Mix(
                        bands = grid("bands"),
                        low = grid("low"),
                        mid = grid("mid"),
                        high = grid("high"),
                        repetition = m.optDouble("rep", 0.0).toFloat(),
                        sparse = m.optDouble("sparse", 0.0).toFloat(),
                        stab = m.optDouble("stab", 0.0).toFloat(),
                        subNote = m.optInt("sub", -1),
                        subSteady = m.optDouble("subSteady", 0.0).toFloat(),
                        atonal = m.optDouble("atonal", 0.0).toFloat(),
                        bright = m.optDouble("bright", 0.0).toFloat(),
                    ).takeIf { it.bands.size == 6 && it.low.size == 16 && it.mid.size == 16 && it.high.size == 16 }
                },
            )
        }.getOrNull()
    }
}

/** Live musical events from the analyser. */
sealed interface MusicEvent {
    val t: Float
    data class Beat(override val t: Float, val barPos: Int) : MusicEvent
    data class Phrase(override val t: Float) : MusicEvent
    data class Change(override val t: Float, val strength: Float, val energyUp: Boolean) : MusicEvent
}

/**
 * Learns each song's structure from the visualizer's PCM tap: live beat/phrase/
 * change events while it plays, and a full offline map (tempo, beats, bars,
 * phrases, sections) saved per song once most of it has been heard. Later plays
 * load the map so visual changes can be scheduled exactly on phrase boundaries.
 */
object SongStructure {
    private const val TAG = "SongStructure"
    private val users = AtomicInteger(0)

    private val _map = MutableStateFlow<SongMap?>(null)
    /** Cached map for the current song (null until the song has been analysed once). */
    val map: StateFlow<SongMap?> = _map.asStateFlow()

    private val _events = MutableSharedFlow<MusicEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<MusicEvent> = _events.asSharedFlow()

    @Volatile var songId: String? = null
        private set
    private var songDurationS = 0f
    private var inSet: DjSet? = null
    private var offsetUs: Long? = null

    private fun dir(ctx: Context) = File(ctx.filesDir, "visualizer/analysis").apply { mkdirs() }
    private fun file(ctx: Context, id: String) = File(dir(ctx), id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json")

    /** Where a song's analysis is cached (shared by the live tap and the offline analyser). */
    internal fun mapFile(ctx: Context, id: String): File = file(ctx, id)

    fun hasMap(ctx: Context, id: String) = file(ctx, id).exists()

    /** Runs while composed: tracks song changes / seeks and feeds the native analyser. */
    @Composable
    fun Track(musicViewModel: MusicViewModel) {
        if (!NativeVisualizer.isAvailable) return
        val context = LocalContext.current.applicationContext
        val song by musicViewModel.currentSong.collectAsState()
        val playing by musicViewModel.isPlaying.collectAsState()
        DisposableEffect(Unit) {
            VisualizerAudioTap.acquire()
            if (users.incrementAndGet() == 1) NativeVisualizer.nativeAnalysisEnable(true)
            onDispose {
                if (users.decrementAndGet() == 0) NativeVisualizer.nativeAnalysisEnable(false)
                VisualizerAudioTap.release()
            }
        }
        val set by DjSets.playing.collectAsState()
        LaunchedEffect(song?.id, set) {
            val s = song ?: return@LaunchedEffect
            switchTo(context, s.id, s.duration / 1000f, set)
        }
        LaunchedEffect(song?.id, playing) {
            val buf = FloatArray(4 * 64)
            while (isActive) {
                // keep the song-time <-> sink-clock mapping in sync (detects seeks)
                val tap = VisualizerAudioTap.positionUs()
                val posMs = musicViewModel.currentPositionMs()
                if (tap != null && posMs >= 0 && playing) {
                    val off = tap - posMs * 1000
                    val cur = offsetUs
                    if (cur == null || abs(off - cur) > 300_000) {
                        NativeVisualizer.nativeAnalysisBegin(off, cur == null)
                        offsetUs = off
                    }
                }
                val n = NativeVisualizer.nativeAnalysisEvents(buf)
                for (i in 0 until n) {
                    val k = buf[i * 4].toInt()
                    val t = buf[i * 4 + 1]
                    _events.tryEmit(
                        when (k) {
                            1 -> MusicEvent.Beat(t, buf[i * 4 + 2].toInt())
                            2 -> MusicEvent.Phrase(t)
                            else -> MusicEvent.Change(t, buf[i * 4 + 2], buf[i * 4 + 3] > 0.5f)
                        }
                    )
                }
                // save the map as soon as enough of the song has been heard
                val id = songId
                if (id != null && _map.value == null && songDurationS > 20f &&
                    NativeVisualizer.nativeAnalysisCoverage(songDurationS) > 0.85f
                ) {
                    saveCurrent(context, id)
                }
                delay(100)
            }
        }
    }

    private suspend fun switchTo(ctx: Context, id: String, durationS: Float, set: DjSet? = null) {
        val prev = songId
        if (prev == id && inSet === set) return
        inSet = set
        // finish the previous song if it was mostly heard but not yet saved
        if (prev != null && _map.value == null && songDurationS > 20f &&
            NativeVisualizer.nativeAnalysisCoverage(songDurationS) > 0.8f
        ) {
            saveCurrent(ctx, prev)
        }
        songId = id
        // a song in a DJ set is heard from its middle on and on top of others: never learn from that
        songDurationS = if (DjSets.place(id) != null) 0f else durationS
        offsetUs = null
        _map.value = withContext(Dispatchers.IO) { file(ctx, id).takeIf { it.exists() }?.readText()?.let(SongMap::parse)?.let { DjSets.asHeard(id, it) } }
        Log.i(TAG, "song $id: map ${if (_map.value != null) "cached (${_map.value?.sections?.size} sections)" else "not analysed yet"}")
    }

    private suspend fun saveCurrent(ctx: Context, id: String) {
        val json = withContext(Dispatchers.Default) { NativeVisualizer.nativeAnalysisFinish() }
        val m = SongMap.parse(json) ?: return
        if (m.beats.size < 16) return
        withContext(Dispatchers.IO) { file(ctx, id).writeText(json) }
        if (songId == id) _map.value = m
        Log.i(TAG, "analysed $id: ${"%.1f".format(m.bpm)} bpm, ${m.phrases.size} phrases, sections=${m.sections.joinToString { "${it.kind}@${"%.0f".format(it.start)}" }}")
    }
}
