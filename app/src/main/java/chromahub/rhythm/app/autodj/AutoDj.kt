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
import chromahub.rhythm.app.djmix.DjSet
import chromahub.rhythm.app.djmix.DjSetPlanner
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

    private val _cueSet = MutableStateFlow<Set<String>>(emptySet())

    /** Songs of the cue-points set being played by hand (no planned blends). */
    val cueSet: StateFlow<Set<String>> = _cueSet.asStateFlow()

    fun start(mix: AutoDjMix, songs: List<Song>) {
        _cueSet.value = emptySet()
        _active.value = Active(mix, songs)
    }

    /** A cue-points set is being played: its songs show their cue points, nothing is blended. */
    fun startCueSet(songs: List<Song>) {
        _active.value = null
        _cueSet.value = songs.mapTo(HashSet()) { it.id }
    }

    fun stop() {
        _active.value = null
        _cueSet.value = emptySet()
    }

    /** True when [songIds] is the active mix in its planned order: it must not be shuffled. */
    fun isMix(songIds: List<String>): Boolean {
        val a = _active.value ?: return false
        return a.songs.size == songIds.size && a.songs.indices.all { a.songs[it].id == songIds[it] }
    }

    @Volatile private var stayUntilMs = 0L

    /** The next queue to start (within a few seconds) plays without opening the player screen. */
    fun playWithoutOpeningPlayer() { stayUntilMs = android.os.SystemClock.elapsedRealtime() + 15_000 }

    /** True once after [playWithoutOpeningPlayer]: the caller then leaves the screen as it is. */
    fun consumeStayOnScreen(): Boolean {
        val stay = android.os.SystemClock.elapsedRealtime() < stayUntilMs
        stayUntilMs = 0L
        return stay
    }

    /** Where [songId] is entered and left in the active mix (song time in ms), each null when not planned. */
    fun pointsFor(songId: String): Pair<Long?, Long?> {
        val a = _active.value ?: return null to null
        val i = a.next[songId] ?: return null to null
        return a.mix.blends.getOrNull(i - 1)?.startPositionMs to a.mix.blends.getOrNull(i)?.transitionPointMs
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

    /**
     * @param cuesOnly the songs were only given cue points: they are in their own order with no
     *   blends planned, for someone who wants to mix the set by hand.
     */
    data class Result(val mix: AutoDjMix, val songs: List<Song>, val analysed: Int, val skipped: Int, val cuesOnly: Boolean = false, val set: DjSet? = null, /** The DJ engine was asked for but could not make this mix. */ val engineMissed: Boolean = false)

    /** Songs analysed for the first time per run when picking from a large library. */
    private const val NEW_ANALYSIS_BUDGET = 60
    private const val PARALLEL = 3

    /** The songs of a cue-points set: [songs] in their own order, up to about [minutes] of music. */
    internal fun cueSet(songs: List<Song>, minutes: Int): List<Song> {
        val targetMs = minutes * 60_000L
        var total = 0L
        return songs.takeWhile { s -> (total < targetMs).also { total += s.duration.coerceAtLeast(0) } }
    }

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
        cuesOnly: Boolean = false,
        onProgress: (Progress) -> Unit = {},
    ): Result {
        val app = context.applicationContext
        val usable = (listOfNotNull(seed) + source).distinctBy { it.id }.filter { TrackAnalysis.canAnalyse(it) }
            // the DJ engine reads files: songs that would have to be streamed are left out
            .filter { cuesOnly || !options.trueDoubleDrops || TrackAnalysis.localUri(app, it) != null }
        val pick = if (cuesOnly) {
            cueSet(usable, options.targetMinutes)
        } else if (analyseAll) {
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
        if (cuesOnly) {
            // cue points only: the songs keep the order they came in, and nothing is blended for them
            val order = profiles.map { it.second }
            val ranks = AutoDjPlanner.energyRanks(order)
            return Result(
                mix = AutoDjMix(order, emptyList(), order.map { ranks.getValue(it.songId) }),
                songs = profiles.map { it.first },
                analysed = profiles.size,
                skipped = pick.size - profiles.size,
                cuesOnly = true,
            )
        }
        if (options.trueDoubleDrops) djSet(app, seedProfile, profiles, options, random, pick.size, onProgress)?.let { return it }
        val mix = AutoDjPlanner.generate(seedProfile, profiles.map { it.second }, options, random)
        return Result(
            mix = mix,
            songs = mix.order.mapNotNull { byId[it.songId] },
            analysed = profiles.size,
            skipped = pick.size - profiles.size,
            engineMissed = options.trueDoubleDrops,
        )
    }
    /**
     * The same mix, made ready for the DJ engine. A song the engine cannot read is taken out and the mix planned again
     * without it. Null when that leaves too little; the mix is then played the usual way.
     */
    private suspend fun djSet(
        app: Context,
        seed: TrackProfile?,
        profiles: List<Pair<Song, TrackProfile>>,
        options: AutoDjOptions,
        random: Random,
        picked: Int,
        onProgress: (Progress) -> Unit,
    ): Result? {
        val byId = profiles.associate { (s, p) -> p.songId to s }
        val grids = HashMap<String, SongGrid>()
        val unreadable = HashSet<String>()
        val gate = Semaphore(PARALLEL)
        repeat(4) {
            val mix = AutoDjPlanner.generate(seed?.takeIf { it.songId !in unreadable }, profiles.map { it.second }.filter { it.songId !in unreadable }, options, random)
            if (mix.order.size < 2) return null
            val missing = mix.order.filter { it.songId !in grids }
            val done = AtomicInteger(0)
            onProgress(Progress(0, missing.size))
            coroutineScope {
                missing.map { p -> async { gate.withPermit { (p.songId to SongGrids.gridFor(app, byId.getValue(p.songId))).also { onProgress(Progress(done.incrementAndGet(), missing.size)) } } } }.awaitAll()
            }.forEach { (id, g) -> if (g != null) grids[id] = g else unreadable += id }
            if (mix.order.all { it.songId in grids }) {
                val songs = mix.order.map { byId.getValue(it.songId) }
                val plan = DjSetPlanner.plan(mix, mix.order.map { grids.getValue(it.songId) })
                val files = songs.map { TrackAnalysis.localUri(app, it) ?: return null }
                return Result(mix, songs, analysed = profiles.size - unreadable.size, skipped = picked - profiles.size + unreadable.size, set = DjSet(plan, songs, files))
            }
        }
        return null
    }
}
