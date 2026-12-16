/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import android.content.Context
import android.util.Log
import chromahub.rhythm.app.djmix.MediaCodecStream
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.visualizer.SongStructure
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** [SongGrid]s, measured once per song and kept next to its analysis. */
object SongGrids {
    private const val TAG = "SongGrids"

    private fun file(context: Context, id: String): File {
        val map = SongStructure.mapFile(context, id)
        return File(File(map.parentFile, "grid").apply { mkdirs() }, map.name)
    }

    /** Null when the song is not on this device or the mixing engine cannot read it. */
    suspend fun gridFor(context: Context, song: Song): SongGrid? = withContext(Dispatchers.IO) {
        val f = file(context, song.id)
        if (f.exists()) runCatching { SongGrid.fromJson(JSONObject(f.readText())) }.getOrNull()?.let { return@withContext it }
        val uri = TrackAnalysis.localUri(context, song) ?: return@withContext null
        val map = TrackAnalysis.cached(context, song.id) ?: return@withContext null
        try {
            val scope = this
            val grid = MediaCodecStream(context, uri).use { SongGrid.measure(it, map) { !scope.isActive } } ?: return@withContext null
            runCatching { f.writeText(grid.toJson().toString()) }
            grid
        } catch (e: java.io.IOException) {
            Log.w(TAG, "cannot read ${song.id} for mixing: ${e.message}")
            null
        } catch (e: IllegalStateException) {
            // MediaCodec reports a decoder that gave up this way
            Log.w(TAG, "decoder failed on ${song.id}: ${e.message}")
            null
        }
    }
}
