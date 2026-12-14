/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import android.content.Context
import chromahub.rhythm.app.shared.data.model.Song
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * The mix that is currently loaded as the play queue. The transition controller asks it how
 * to blend two songs; anything that is not two neighbours of the mix gets the normal crossfade,
 * so the session needs no teardown when the user plays something else.
 */
object AutoDjSession {
    data class Active(val mix: AutoDjMix, val songs: List<Song>) {
        internal val next: Map<String, Int> = mix.order.withIndex().associate { (i, p) -> p.songId to i }
    }

    private val _active = MutableStateFlow<Active?>(null)
    val active: StateFlow<Active?> = _active.asStateFlow()

    val isActive: Boolean get() = _active.value != null

    fun start(mix: AutoDjMix, songs: List<Song>) {
        _active.value = Active(mix, songs)
    }

    fun stop() {
        _active.value = null
    }

    /** True when [songIds] is the active mix in its planned order: it must not be shuffled. */
    fun isMix(songIds: List<String>): Boolean {
        val a = _active.value ?: return false
        return a.songs.size == songIds.size && a.songs.indices.all { a.songs[it].id == songIds[it] }
    }

    /** The planned blend when [incomingId] directly follows [outgoingId] in the active mix. */
    fun blendFor(outgoingId: String, incomingId: String): MixPlan? {
        val a = _active.value ?: return null
        val i = a.next[outgoingId] ?: return null
        if (a.mix.order.getOrNull(i + 1)?.songId != incomingId) return null
        return a.mix.blends.getOrNull(i)
    }
}

/** Builds Auto DJ mixes from a set of songs. */
object AutoDj {
    data class Progress(val done: Int, val total: Int)

    data class Result(val mix: AutoDjMix, val songs: List<Song>, val analysed: Int, val skipped: Int)

    /** Songs analysed for the first time per run when picking from a large library. */
    private const val NEW_ANALYSIS_BUDGET = 60
    private const val PARALLEL = 3

    /**
     * Generates a mix.
     *
     * @param seed song to start from, or null to let the arc choose.
     * @param source songs the mix may use: a playlist, or the whole library.
     * @param analyseAll analyse every song in [source] (playlists) instead of sampling (library).
     */
    suspend fun generate(
        context: Context,
        seed: Song?,
        source: List<Song>,
        options: AutoDjOptions,
        analyseAll: Boolean,
        random: Random = Random.Default,
        onProgress: (Progress) -> Unit = {},
    ): Result {
        val app = context.applicationContext
        val usable = (listOfNotNull(seed) + source).distinctBy { it.id }.filter { TrackAnalysis.canAnalyse(it) }
        val pick = if (analyseAll) {
            usable
        } else {
            // everything already analysed costs nothing; top up with songs not analysed yet
            val (known, unknown) = usable.partition { TrackAnalysis.isCached(app, it.id) }
            val fresh = unknown.shuffled(random).take(NEW_ANALYSIS_BUDGET)
            (listOfNotNull(seed?.takeIf { s -> usable.any { it.id == s.id } }) + known + fresh).distinctBy { it.id }
        }
        val done = AtomicInteger(0)
        onProgress(Progress(0, pick.size))
        val gate = Semaphore(PARALLEL)
        val profiles = coroutineScope {
            pick.map { song ->
                async {
                    gate.withPermit {
                        val p = TrackAnalysis.profileFor(app, song)
                        onProgress(Progress(done.incrementAndGet(), pick.size))
                        p?.let { song to it }
                    }
                }
            }.awaitAll().filterNotNull()
        }
        TrackAnalysis.saveProfiles(app)
        val byId = profiles.associate { (s, p) -> p.songId to s }
        val seedProfile = seed?.let { s -> profiles.firstOrNull { it.first.id == s.id }?.second }
        val mix = AutoDjPlanner.generate(seedProfile, profiles.map { it.second }, options, random)
        return Result(
            mix = mix,
            songs = mix.order.mapNotNull { byId[it.songId] },
            analysed = profiles.size,
            skipped = pick.size - profiles.size,
        )
    }
}
