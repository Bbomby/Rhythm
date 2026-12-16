/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.visualizer.SongMap
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A planned set with the files its songs are in. */
class DjSet(val plan: DjSetPlan, val songs: List<Song>, val files: List<Uri>) {
    val id: String = java.lang.Long.toString(System.nanoTime(), 36)
    val minutes: Float get() = plan.plan.length / plan.plan.sampleRate / 60f
}

/**
 * Plays a [DjSet] through Rhythm's own player: every song of the set is an ordinary queue entry whose sound comes
 * from the mixing engine instead of a file. Speed, equaliser, output, notification and queue stay Rhythm's.
 * Nothing of a set survives the app being closed; the queue is then restored with the songs themselves.
 */
object DjSets {
    const val SCHEME = "djmix"

    private class Loaded(val set: DjSet, val audio: DjSetAudio)

    @Volatile private var loaded: Loaded? = null
    private val _playing = MutableStateFlow<DjSet?>(null)

    /** The set whose songs are being played, or null while anything else is. */
    val playing: StateFlow<DjSet?> = _playing.asStateFlow()

    /** Makes [set] the one that can be played, and returns its queue entries. */
    @Synchronized
    fun load(context: Context, set: DjSet): List<Song> {
        val app = context.applicationContext
        if (loaded?.set !== set) {
            // the player may still be reading the old set until the new queue has replaced it
            loaded?.audio?.let { old -> Thread { Thread.sleep(15_000); old.close() }.start() }
            val root = File(app.cacheDir, "djset")
            // left over from a run that was ended by the system
            root.listFiles()?.filter { it.name != loaded?.set?.id }?.forEach { it.deleteRecursively() }
            val dir = File(root, set.id).apply { mkdirs() }
            loaded = Loaded(set, DjSetAudio(set.plan.plan, dir) { i -> MediaCodecStream(app, set.files[i]) })
        }
        val rate = set.plan.plan.sampleRate
        return set.songs.mapIndexed { i, s ->
            val at = set.plan.songs[i]
            s.copy(uri = Uri.parse("$SCHEME://${set.id}/$i"), duration = (at.to - at.from) * 1000 / rate, path = null)
        }
    }

    fun isSet(songs: List<Song>) = songs.isNotEmpty() && songs.all { it.uri.scheme == SCHEME }
    fun owns(item: MediaItem?) = item?.localConfiguration?.uri?.scheme == SCHEME

    /** Called by the player when it moves to another queue entry. */
    fun onItem(item: MediaItem?) { _playing.value = loaded?.set?.takeIf { owns(item) && item?.localConfiguration?.uri?.host == it.id } }

    /** Where song [id] is in the set that is playing; null when it is heard as an ordinary song. */
    fun place(id: String?): SetSong? {
        val set = _playing.value ?: return null
        return set.plan.songs.getOrNull(set.songs.indexOfFirst { it.id == id })
    }

    /** [map] with its times counted from where the song takes over in the set, at the speed it runs there. */
    fun shifted(map: SongMap, at: SetSong, rate: Int): SongMap {
        val length = ((at.to - at.from) / rate.toDouble()).toFloat()
        fun t(x: Float) = ((x - at.songSeconds) / at.speed).toFloat()
        fun times(v: FloatArray) = v.map(::t).filter { it in 0f..length }.toFloatArray()
        return map.copy(
            bpm = (map.bpm * at.speed).toFloat(), duration = length, beats = times(map.beats), downbeats = times(map.downbeats), phrases = times(map.phrases),
            sections = map.sections.map { it.copy(start = t(it.start).coerceAtLeast(0f), end = t(it.end).coerceAtMost(length)) }.filter { it.end > it.start },
            keys = map.keys.map { it.copy(t = t(it.t).coerceAtLeast(0f)) },
            tempos = map.tempos.map { it.copy(t = t(it.t).coerceAtLeast(0f), bpm = (it.bpm * at.speed).toFloat()) },
        )
    }

    /** [map] as it runs in the set when [id] is being played from one, unchanged otherwise. */
    fun asHeard(id: String, map: SongMap): SongMap {
        val at = place(id) ?: return map
        return shifted(map, at, _playing.value?.plan?.plan?.sampleRate ?: return map)
    }

    /** Sends `djmix://` to the mixing engine and everything else to [other]. */
    @OptIn(UnstableApi::class)
    fun over(other: DataSource.Factory) = DataSource.Factory { Switch(other.createDataSource()) }

    @OptIn(UnstableApi::class)
    private class Switch(private val other: DataSource) : DataSource {
        private val set = Source()
        private var current: DataSource = other
        override fun addTransferListener(l: TransferListener) { other.addTransferListener(l); set.addTransferListener(l) }
        override fun open(spec: DataSpec): Long { current = if (spec.uri.scheme == SCHEME) set else other; return current.open(spec) }
        override fun read(b: ByteArray, offset: Int, n: Int) = current.read(b, offset, n)
        override fun getUri() = current.uri
        override fun getResponseHeaders(): Map<String, List<String>> = current.responseHeaders
        override fun close() = current.close()
    }

    @OptIn(UnstableApi::class)
    private class Source : BaseDataSource(false) {
        private var uri: Uri? = null
        private var wav: DjSetWav? = null
        private var at = 0L
        private var left = 0L
        private var opened = false

        override fun open(spec: DataSpec): Long {
            uri = spec.uri
            val l = loaded?.takeIf { it.set.id == spec.uri.host } ?: throw FileNotFoundException("this DJ set is no longer loaded")
            val s = l.set.plan.songs.getOrNull(spec.uri.lastPathSegment?.toIntOrNull() ?: -1) ?: throw FileNotFoundException("no such song in the set")
            transferInitializing(spec)
            val w = DjSetWav(l.set.plan.plan.sampleRate, s.from, s.to - s.from, l.audio::read)
            wav = w
            at = spec.position
            if (at > w.size) throw java.io.EOFException()
            left = if (spec.length == C.LENGTH_UNSET.toLong()) w.size - at else minOf(spec.length, w.size - at)
            opened = true
            transferStarted(spec)
            return left
        }

        override fun read(b: ByteArray, offset: Int, n: Int): Int {
            if (n == 0) return 0
            if (left == 0L) return C.RESULT_END_OF_INPUT
            val got = wav!!.read(at, b, offset, minOf(n.toLong(), left).toInt())
            if (got < 0) return C.RESULT_END_OF_INPUT
            at += got
            left -= got
            bytesTransferred(got)
            return got
        }

        override fun getUri() = uri
        override fun close() {
            uri = null
            wav = null
            if (opened) { opened = false; transferEnded() }
        }
    }
}
