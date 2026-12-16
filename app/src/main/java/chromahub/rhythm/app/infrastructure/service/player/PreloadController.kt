/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player

import android.content.Context
import chromahub.rhythm.app.djmix.DjSets
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.TargetPreloadStatusControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.DataSpec
import chromahub.rhythm.app.features.streaming.di.StreamingMusicModule
import chromahub.rhythm.app.shared.data.model.AppSettings
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import androidx.core.net.toUri

@OptIn(UnstableApi::class)
class PreloadController(
    private val context: Context,
    private val appSettings: AppSettings
) {
    companion object {
        private const val TAG = "PreloadController"

        /** Queue positions worth handing to the preload manager: the [limit] songs after [current]. */
        internal fun windowIndices(current: Int, limit: Int, size: Int): IntRange {
            if (size <= 0 || limit <= 0 || current < 0) return IntRange.EMPTY
            val first = current + 1
            val last = minOf(current + limit, size - 1)
            return if (first > last) IntRange.EMPTY else first..last
        }
    }

    private var preloadManager: DefaultPreloadManager? = null
    private val targetPreloadStatusControl = PlaylistTargetPreloadStatusControl()

    init {
        initialize()
    }

    fun initialize() {
        try {
            val limit = appSettings.preloadLimit.value
            targetPreloadStatusControl.preloadLimit = limit

            val mediaSourceFactory = RhythmMediaDataSourceFactory.createMediaSourceFactory(context)

            @Suppress("DEPRECATION")
            val builder = DefaultPreloadManager.Builder(context, targetPreloadStatusControl as TargetPreloadStatusControl<Int, DefaultPreloadManager.PreloadStatus>)
                .setMediaSourceFactory(mediaSourceFactory)

            preloadManager = builder.build()
            Log.d(TAG, "PreloadController: DefaultPreloadManager initialized with limit: $limit")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize DefaultPreloadManager, using fallback precaching", e)
        }
    }

    private var queue: List<MediaItem> = emptyList()
    private val held = LinkedHashMap<MediaItem, Int>()

    fun setPlayingIndex(index: Int) {
        targetPreloadStatusControl.currentPlayingIndex = index
        preloadManager?.setCurrentPlayingIndex(index)
        syncWindow()
    }

    fun addOrUpdateQueue(mediaItems: List<MediaItem>) {
        // the songs of a DJ set come from one mixer that runs front to back: reading ahead would make it jump about
        queue = if (mediaItems.any(DjSets::owns)) emptyList() else mediaItems
        syncWindow()
    }

    /**
     * Hands the preload manager only the songs it may preload (the next few after the playing one).
     * It walks every source it holds one inside the other when it skips them, so holding a whole
     * long queue (about a thousand songs) overflows the stack.
     */
    private fun syncWindow() {
        val manager = preloadManager ?: return
        val current = targetPreloadStatusControl.currentPlayingIndex
        val wanted = LinkedHashMap<MediaItem, Int>()
        if (current != C.INDEX_UNSET) {
            for (i in windowIndices(current, targetPreloadStatusControl.preloadLimit, queue.size)) wanted[queue[i]] = i
        }
        held.keys.filter { it !in wanted }.forEach { manager.remove(it); held.remove(it) }
        for ((item, i) in wanted) {
            if (held[item] != i) {
                manager.add(item, i)
                held[item] = i
            }
        }
        manager.invalidate()
    }

    fun remove(mediaItem: MediaItem) {
        held.remove(mediaItem)
        preloadManager?.remove(mediaItem)
    }

    fun getPreloadedMediaSource(mediaItem: MediaItem): androidx.media3.exoplayer.source.MediaSource? {
        return preloadManager?.getMediaSource(mediaItem)
    }

    fun release() {
        held.clear()
        queue = emptyList()
        preloadManager?.release()
        preloadManager = null
    }

    private class PlaylistTargetPreloadStatusControl : TargetPreloadStatusControl<Int, DefaultPreloadManager.PreloadStatus> {
        var currentPlayingIndex: Int = C.INDEX_UNSET
        var preloadLimit: Int = 3

        override fun getTargetPreloadStatus(rankingData: Int): DefaultPreloadManager.PreloadStatus {
            if (currentPlayingIndex == C.INDEX_UNSET) {
                return DefaultPreloadManager.PreloadStatus.PRELOAD_STATUS_NOT_PRELOADED
            }
            
            val distance = rankingData - currentPlayingIndex
            return when {
                // Preload the next few songs
                distance in 1..preloadLimit -> {
                    // Stage: source prepared is excellent for warm caching and rapid starts
                    DefaultPreloadManager.PreloadStatus.PRELOAD_STATUS_SOURCE_PREPARED
                }
                // Everything else: still return a valid status but at minimum level
                else -> DefaultPreloadManager.PreloadStatus.PRELOAD_STATUS_NOT_PRELOADED
            }
        }
    }
}
