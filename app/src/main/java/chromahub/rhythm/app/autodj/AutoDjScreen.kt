/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.TextButton
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDecoration
import chromahub.rhythm.app.djmix.DjSets
import chromahub.rhythm.app.djmix.SetBlend
import chromahub.rhythm.app.shared.data.model.BlendFx
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import chromahub.rhythm.app.R
import chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel
import chromahub.rhythm.app.shared.data.model.Playlist
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.presentation.components.common.FixedHeaderScreen
import chromahub.rhythm.app.shared.presentation.components.common.RhythmButtonType
import chromahub.rhythm.app.shared.presentation.components.common.RhythmDetailActionButtonFullWidth
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import chromahub.rhythm.app.visualizer.NativeVisualizer
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

/** Marks "the whole library" in the source picker. */
private const val SOURCE_LIBRARY = ""

/**
 * Auto DJ: pick where the songs come from and how the set should feel, generate a mix that is
 * ordered by tempo, key and energy, then play it with phrase-aligned blends or save it as a playlist.
 */
@Composable
fun AutoDjScreen(
    musicViewModel: MusicViewModel,
    /** Songs and playlists to pick from: local, streaming or both, as the library shows them. */
    library: List<Song>,
    playlists: List<Playlist>,
    initialPlaylistId: String?,
    /** A playlist was picked as the source; streaming playlists load their songs on demand. */
    onSourceSelected: (playlistId: String) -> Unit,
    /** Plays the mix in order. The blends are already registered with [AutoDjSession]. */
    onPlayMix: (List<Song>) -> Unit,
    /** Plays the mix and stays on this screen, where the playing song is shown with its cue points. */
    onPlayMixHere: (List<Song>) -> Unit = onPlayMix,
    onSaveMix: (name: String, songs: List<Song>) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val currentSong by musicViewModel.currentSong.collectAsState()

    var sourceId by rememberSaveable { mutableStateOf(initialPlaylistId ?: SOURCE_LIBRARY) }
    var minutes by rememberSaveable { mutableStateOf(60) }
    // every option is left alone, asked for (tap) or ruled out (second tap); saved by name
    var arcPicks by rememberSaveable { mutableStateOf(mapOf(EnergyArc.WAVE.name to Pick.INCLUDE.name)) }
    var barPicks by rememberSaveable { mutableStateOf(mapOf("8" to Pick.INCLUDE.name)) }
    var fxPicks by rememberSaveable { mutableStateOf(mapOf<String, String>()) }
    var harmonic by rememberSaveable { mutableStateOf(true) }
    var fromCurrent by rememberSaveable { mutableStateOf(false) }
    var doubleDrops by rememberSaveable { mutableStateOf(CueDisplay.doubleDrops(context)) }

    // the run belongs to the app, not to this screen: it survives rotation and leaving the screen
    val run by AutoDjRun.state.collectAsState()
    val progress = run.progress
    val result = run.result

    val sourcePlaylist = playlists.firstOrNull { it.id == sourceId }
    val sourceSongs: List<Song> = sourcePlaylist?.songs ?: library
    LaunchedEffect(sourceId) { if (sourceId != SOURCE_LIBRARY) onSourceSelected(sourceId) }
    val pickedName = sourcePlaylist?.name ?: stringResource(R.string.library)
    // what the shown result was made from, which may differ from the source picked since
    val sourceName = run.sourceName.ifEmpty { pickedName }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    AutoDjRun.screenVisible = true
                    AutoDjRun.dismissNotice(context)
                }
                Lifecycle.Event.ON_PAUSE -> AutoDjRun.screenVisible = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            AutoDjRun.screenVisible = false
        }
    }
    LaunchedEffect(run.error) {
        run.error?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            AutoDjRun.errorShown()
        }
    }
    val seedable = currentSong?.takeIf { TrackAnalysis.canAnalyse(it) }

    // Magic DJ: the mix starts playing by itself as soon as it is built
    var playWhenBuilt by rememberSaveable { mutableStateOf(false) }

    fun generate(cuesOnly: Boolean = false, magic: Boolean = false) {
        playWhenBuilt = magic
        AutoDjRun.start(
            context = context,
            seed = seedable.takeIf { fromCurrent },
            source = sourceSongs,
            options = AutoDjOptions(
                targetMinutes = minutes,
                harmonic = harmonic,
                // everything ruled out leaves nothing to choose from: fall back to the usual
                arcs = Pick.candidates(EnergyArc.entries, EnergyArc.entries.associateWith { pickOf(arcPicks, it.name) }),
                blendBarsChoices = Pick.candidates(BLEND_BARS, BLEND_BARS.associateWith { pickOf(barPicks, it.toString()) }),
                blendFx = BlendFxChoice.AUTO,
                fxInclude = BlendFx.entries.filterTo(HashSet()) { pickOf(fxPicks, it.name) == Pick.INCLUDE },
                fxExclude = BlendFx.entries.filterTo(HashSet()) { pickOf(fxPicks, it.name) == Pick.EXCLUDE },
                trueDoubleDrops = doubleDrops,
            ),
            // a playlist is analysed in full; the library is sampled so the first run stays short
            analyseAll = sourcePlaylist != null,
            sourceName = pickedName,
            cuesOnly = cuesOnly,
        )
    }
    /** Makes [r] the mix being played and returns what goes into the queue. */
    fun start(r: AutoDj.Result): List<Song> {
        // a cue-point set is played as it is, with no planned blends
        if (r.cuesOnly) AutoDjSession.startCueSet(r.songs) else AutoDjSession.start(r.mix, r.songs)
        return r.set?.let { DjSets.load(context, it) } ?: r.songs
    }
    LaunchedEffect(result, progress) {
        val r = result
        if (playWhenBuilt && progress == null && r != null) {
            playWhenBuilt = false
            if (!r.cuesOnly && r.songs.size >= 2) {
                onPlayMixHere(start(r))
            }
        }
    }

    FixedHeaderScreen(
        title = stringResource(R.string.autodj_title),
        showBackButton = true,
        // leaving the screen does not stop a running generation: only Cancel does
        onBackClick = onBack,
    ) { modifier ->
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            // the mini player floats over the bottom of the screen: leave room to scroll the last
            // rows (and the Generate button) clear of it, whatever its size on this device
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                bottom = (chromahub.rhythm.app.ui.LocalMiniPlayerPadding.current.calculateBottomPadding() + 24.dp).coerceAtLeast(120.dp),
            ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // stays in view however far the list is scrolled, so a long run can always be followed
            if (run.progress != null) {
                stickyHeader(key = "run-status") { RunStatusBar(run) }
            }
            item(key = "now-playing") { NowPlayingCues(musicViewModel) }
            item {
                Text(
                    stringResource(R.string.autodj_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            if (!NativeVisualizer.isAvailable) {
                item { Text(stringResource(R.string.autodj_unavailable), color = MaterialTheme.colorScheme.error) }
                return@LazyColumn
            }

            item {
                Label(stringResource(R.string.autodj_source))
                ChipRow {
                    FilterChip(
                        selected = sourceId == SOURCE_LIBRARY,
                        onClick = { sourceId = SOURCE_LIBRARY },
                        label = { Text(stringResource(R.string.library)) },
                    )
                    playlists.filter { it.songs.size >= 4 }.forEach { p ->
                        FilterChip(
                            selected = sourceId == p.id,
                            onClick = { sourceId = p.id },
                            label = { Text(p.name, maxLines = 1) },
                        )
                    }
                }
            }
            item {
                Label(stringResource(R.string.autodj_length))
                ChipRow {
                    listOf(15, 30, 60, 90, 120).forEach { m ->
                        FilterChip(selected = minutes == m, onClick = { minutes = m }, label = { Text(stringResource(R.string.autodj_minutes, m)) })
                    }
                }
            }
            item {
                Label(stringResource(R.string.autodj_energy))
                ChipRow {
                    listOf(
                        EnergyArc.WAVE to R.string.autodj_arc_wave,
                        EnergyArc.BUILD to R.string.autodj_arc_build,
                        EnergyArc.STEADY to R.string.autodj_arc_steady,
                        EnergyArc.COOL_DOWN to R.string.autodj_arc_cool,
                        EnergyArc.MASHUP to R.string.autodj_arc_mashup,
                        EnergyArc.DROP_HEAVY to R.string.autodj_arc_drop_heavy,
                        EnergyArc.NEVER_STOP to R.string.autodj_arc_never_stop,
                    ).forEach { (a, label) ->
                        PickChip(pickOf(arcPicks, a.name), stringResource(label)) { arcPicks = cycle(arcPicks, a.name) }
                    }
                }
            }
            item {
                Label(stringResource(R.string.autodj_blend))
                ChipRow {
                    BLEND_BARS.forEach { b ->
                        PickChip(pickOf(barPicks, b.toString()), stringResource(R.string.autodj_bars, b)) { barPicks = cycle(barPicks, b.toString()) }
                    }
                }
            }
            item {
                Label(stringResource(R.string.autodj_fx))
                ChipRow {
                    listOf(
                        BlendFx.ECHO to R.string.autodj_fx_echo,
                        BlendFx.REVERB to R.string.autodj_fx_reverb,
                        BlendFx.LOW_SWAP to R.string.autodj_fx_low_swap,
                        BlendFx.BAND_SWAP to R.string.autodj_fx_band_swap,
                        BlendFx.FILTER_OUT to R.string.autodj_fx_filter_out,
                    ).forEach { (c, label) ->
                        PickChip(pickOf(fxPicks, c.name), stringResource(label)) { fxPicks = cycle(fxPicks, c.name) }
                    }
                }
                Text(
                    stringResource(R.string.autodj_pick_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            item {
                SwitchRow(stringResource(R.string.autodj_double_drops), stringResource(R.string.autodj_double_drops_desc), doubleDrops) {
                    doubleDrops = it
                    CueDisplay.setDoubleDrops(context, it)
                }
                SwitchRow(stringResource(R.string.autodj_harmonic), stringResource(R.string.autodj_harmonic_desc), harmonic) { harmonic = it }
                val cuesOnPlayer by remember { CueDisplay.onPlayer(context) }.collectAsState()
                SwitchRow(stringResource(R.string.autodj_cues_on_player), stringResource(R.string.autodj_cues_on_player_desc), cuesOnPlayer) {
                    CueDisplay.setOnPlayer(context, it)
                }
                if (seedable != null) {
                    SwitchRow(
                        stringResource(R.string.autodj_from_current),
                        seedable.title,
                        fromCurrent,
                    ) { fromCurrent = it }
                }
            }

            item {
                Spacer(Modifier.height(8.dp))
                val p = progress
                if (p != null) {
                    // progress and Cancel are in the bar pinned to the top of the list, where the
                    // mini player can never cover them
                    Text(
                        stringResource(R.string.autodj_running_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val canRun = sourceSongs.any { TrackAnalysis.canAnalyse(it) }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        // builds the mix and plays it from start to finish
                        RhythmDetailActionButtonFullWidth(
                            onClick = { generate(magic = true) },
                            type = RhythmButtonType.Filled,
                            icon = MaterialSymbolIcon("auto_awesome", filled = true),
                            text = stringResource(R.string.autodj_magic),
                            enabled = canRun,
                        )
                        RhythmDetailActionButtonFullWidth(
                            onClick = { generate() },
                            type = RhythmButtonType.Tonal,
                            icon = MaterialSymbolIcon("queue_music"),
                            text = stringResource(if (result == null) R.string.autodj_generate else R.string.autodj_regenerate),
                            enabled = canRun,
                        )
                        // for playing a set by hand: every song gets its cue points, nothing is ordered or blended
                        RhythmDetailActionButtonFullWidth(
                            onClick = { generate(cuesOnly = true) },
                            type = RhythmButtonType.Tonal,
                            icon = MaterialSymbolIcon("flag"),
                            text = stringResource(R.string.autodj_cues_only),
                            enabled = canRun,
                        )
                    }
                }
            }

            val r = result
            if (r != null && progress == null) {
                if (r.songs.size < 2) {
                    item {
                        Text(
                            stringResource(R.string.autodj_too_few, sourceName),
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                } else {
                    item {
                        Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                if (r.cuesOnly) stringResource(R.string.autodj_cues_summary, r.songs.size, sourceName) else stringResource(R.string.autodj_summary, r.songs.size, (r.set?.minutes ?: (r.mix.durationMs / 60_000f)).roundToInt(), sourceName),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (r.engineMissed) {
                                Text(
                                    stringResource(R.string.autodj_engine_missed),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            // which energy shape was drawn, when there was more than one to draw from
                            r.mix.arc?.takeIf { !r.cuesOnly }?.let { arc ->
                                Text(
                                    stringResource(R.string.autodj_summary_energy, stringResource(arcLabel(arc))),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (r.skipped > 0) {
                                Text(
                                    stringResource(R.string.autodj_skipped, r.skipped),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            RhythmDetailActionButtonFullWidth(
                                onClick = {
                                    onPlayMixHere(start(r))
                                },
                                icon = MaterialSymbolIcon("play_arrow", filled = true),
                                text = stringResource(if (r.cuesOnly) R.string.autodj_play_set else R.string.autodj_play),
                            )
                            RhythmDetailActionButtonFullWidth(
                                onClick = {
                                    val name = context.getString(
                                        R.string.autodj_playlist_name,
                                        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date()),
                                    )
                                    onSaveMix(name, r.songs)
                                    Toast.makeText(context, context.getString(R.string.autodj_saved, name), Toast.LENGTH_SHORT).show()
                                },
                                type = RhythmButtonType.Tonal,
                                icon = MaterialSymbolIcon("playlist_add"),
                                text = stringResource(R.string.autodj_save),
                            )
                        }
                    }
                    itemsIndexed(r.songs, key = { _, s -> s.id }) { i, song ->
                        MixRow(
                            index = i + 1,
                            song = song,
                            profile = r.mix.order[i],
                            energy = r.mix.energy[i],
                            blend = r.mix.blends.getOrNull(i),
                            mixInMs = r.mix.blends.getOrNull(i - 1)?.startPositionMs,
                            setIn = r.set?.plan?.blends?.getOrNull(i - 1),
                            setOut = r.set?.plan?.blends?.getOrNull(i),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
    )
}

private fun arcLabel(arc: EnergyArc): Int = when (arc) {
    EnergyArc.WAVE -> R.string.autodj_arc_wave
    EnergyArc.BUILD -> R.string.autodj_arc_build
    EnergyArc.STEADY -> R.string.autodj_arc_steady
    EnergyArc.COOL_DOWN -> R.string.autodj_arc_cool
    EnergyArc.MASHUP -> R.string.autodj_arc_mashup
    EnergyArc.DROP_HEAVY -> R.string.autodj_arc_drop_heavy
    EnergyArc.NEVER_STOP -> R.string.autodj_arc_never_stop
}

private val BLEND_BARS = listOf(4, 8, 16)

private fun pickOf(picks: Map<String, String>, key: String): Pick =
    picks[key]?.let { runCatching { Pick.valueOf(it) }.getOrNull() } ?: Pick.ANY

private fun cycle(picks: Map<String, String>, key: String): Map<String, String> {
    val next = pickOf(picks, key).next()
    return if (next == Pick.ANY) picks - key else picks + (key to next.name)
}

/**
 * An option with three states: left to Auto, asked for (highlighted), ruled out (red and struck
 * through). Each tap moves to the next.
 */
@Composable
private fun PickChip(pick: Pick, text: String, onClick: () -> Unit) {
    val out = pick == Pick.EXCLUDE
    val state = stringResource(
        when (pick) {
            Pick.ANY -> R.string.autodj_pick_any
            Pick.INCLUDE -> R.string.autodj_pick_include
            Pick.EXCLUDE -> R.string.autodj_pick_exclude
        },
    )
    FilterChip(
        selected = pick != Pick.ANY,
        onClick = onClick,
        label = { Text(text, textDecoration = if (out) TextDecoration.LineThrough else null) },
        colors = if (out) {
            FilterChipDefaults.filterChipColors(
                selectedContainerColor = MaterialTheme.colorScheme.errorContainer,
                selectedLabelColor = MaterialTheme.colorScheme.onErrorContainer,
            )
        } else {
            FilterChipDefaults.filterChipColors()
        },
        modifier = Modifier.semantics { stateDescription = state },
    )
}

private fun formatClock(ms: Long): String = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)

/**
 * The song that is playing, laid out by its parts with its cue points: tap a part to jump to it.
 * Shows what is coming ("Drop in 4") and, in a mix, where the next song comes in.
 */
@Composable
private fun NowPlayingCues(musicViewModel: MusicViewModel) {
    val song by musicViewModel.currentSong.collectAsState()
    val position by musicViewModel.currentPositionMs.collectAsState()
    val s = song ?: return
    val sheet = rememberCueSheet(s.id, asHeard = true) ?: return
    val session by AutoDjSession.active.collectAsState()
    val (mixIn, mixOut) = rememberMixPoints(session, s.id)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(s.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(
                        s.artist,
                        s.genre?.takeIf { it.isNotBlank() },
                        stringResource(R.string.autodj_bpm, (60_000f / sheet.beatMs).roundToInt()),
                        "${formatClock(position)} / ${formatClock(sheet.durationMs)}",
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            sheet.countdown(position)?.let {
                Spacer(Modifier.width(10.dp))
                CueCountdownChip(it)
            }
        }
        CueTimeline(sheet, height = 64.dp, positionMs = position, mixInMs = mixIn, mixOutMs = mixOut)
        CueLabels(sheet, position) { musicViewModel.seekTo(it) }
        PhraseMeter(sheet, position)
    }
}

/** Where the running generation is, refreshed every few seconds so the time left keeps counting down. */
@Composable
private fun RunStatusBar(run: AutoDjRun.State) {
    val context = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(5_000)
            tick++
        }
    }
    val line = remember(run, tick) { AutoDjRun.statusLine(context, run) }
    val p = run.progress
    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(line, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
            TextButton(onClick = { AutoDjRun.cancel() }) { Text(stringResource(R.string.action_cancel)) }
        }
        if (p != null && p.total > 0) {
            LinearProgressIndicator(progress = { p.done / p.total.toFloat() }, modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ChipRow(content: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** One song of the mix, with the blend that leads into the next one underneath. */
@Composable
private fun MixRow(index: Int, song: Song, profile: TrackProfile, energy: Float, blend: MixPlan?, mixInMs: Long? = null, setIn: SetBlend? = null, setOut: SetBlend? = null) {
    val sheet = rememberCueSheet(song.id)
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                index.toString(),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(28.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(song.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    song.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // the song by its parts, with its cue points and where the mix enters and leaves it
                if (sheet != null) {
                    CueTimeline(
                        sheet,
                        modifier = Modifier.padding(top = 6.dp),
                        height = 30.dp,
                        mixInMs = setIn?.inMs ?: mixInMs,
                        mixOutMs = setOut?.outMs ?: blend?.transitionPointMs,
                        showTicks = false,
                    )
                }
                // energy relative to the songs this mix was picked from
                Box(
                    Modifier
                        .padding(top = 6.dp)
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(energy.coerceIn(0.03f, 1f))
                            .background(MaterialTheme.colorScheme.primary),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    stringResource(R.string.autodj_bpm, profile.bpm.roundToInt()),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    profile.camelot ?: "–",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.tertiary,
                )
                Text(
                    listOfNotNull(song.genre?.takeIf { it.isNotBlank() }, formatClock(profile.durationMs)).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                if (profile.riddim >= 0.5f) {
                    Text(
                        stringResource(R.string.autodj_riddim, (profile.riddim * 100).roundToInt()),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }
        }
        if (blend != null) {
            Row(Modifier.padding(start = 42.dp, top = 4.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                chromahub.rhythm.app.shared.presentation.components.icons.Icon(
                    MaterialSymbolIcon("south"),
                    null,
                    modifier = Modifier.size(14.dp),
                    size = 14.dp,
                )
                Spacer(Modifier.width(6.dp))
                val pct = (blend.tempoRatio - 1f) * 100f
                val base = if (setOut?.doubleDrop == true) {
                    stringResource(R.string.autodj_blend_double_drop, setOut.bars)
                } else if (setOut?.matched == false) {
                    stringResource(R.string.autodj_blend_cut)
                } else if (setOut != null) {
                    stringResource(R.string.autodj_blend_plain, setOut.bars)
                } else if (kotlin.math.abs(pct) < 0.05f) {
                    stringResource(R.string.autodj_blend_plain, blend.bars)
                } else {
                    stringResource(R.string.autodj_blend_tempo, blend.bars, "%+.1f".format(pct))
                } + when (blend.fx.takeIf { setOut == null || (setOut.matched && !setOut.doubleDrop) }) {
                    chromahub.rhythm.app.shared.data.model.BlendFx.ECHO -> stringResource(R.string.autodj_blend_echo)
                    chromahub.rhythm.app.shared.data.model.BlendFx.REVERB -> stringResource(R.string.autodj_blend_reverb)
                    chromahub.rhythm.app.shared.data.model.BlendFx.LOW_SWAP -> stringResource(R.string.autodj_blend_low_swap)
                    chromahub.rhythm.app.shared.data.model.BlendFx.BAND_SWAP -> stringResource(R.string.autodj_blend_band_swap)
                    chromahub.rhythm.app.shared.data.model.BlendFx.FILTER_OUT -> stringResource(R.string.autodj_blend_filter_out)
                    else -> ""
                } + if (blend.mashup && setOut?.doubleDrop != true) stringResource(R.string.autodj_blend_mashup) else ""
                val pair = blend.pairing?.let { p ->
                    val here = stringResource(R.string.autodj_pair_this)
                    val next = stringResource(R.string.autodj_pair_next)
                    stringResource(
                        R.string.autodj_pairing,
                        (p.ratio * 100).roundToInt(),
                        if (p.lowsFromOutgoing) here else next,
                        if (p.midsFromOutgoing) here else next,
                        if (p.highsFromOutgoing) here else next,
                    )
                }
                Text(
                    if (pair != null) "$base\n$pair" else base,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
