/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import android.content.Context
import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.djmix.DjSets
import chromahub.rhythm.app.R

private val NAMED_PARTS = setOf("intro", "build", "drop", "break", "outro")

/**
 * The colour a part of a song is drawn in. Fixed hues, so a drop looks the same in every theme
 * and the parts can be told apart at a glance; intro and outro stay neutral.
 */
@Composable
internal fun cueColor(kind: String): Color = when (kind) {
    "drop" -> Color(0xFFE5487D)
    "build" -> Color(0xFFF0A63A)
    "break" -> Color(0xFF35B8A6)
    "intro", "outro" -> MaterialTheme.colorScheme.outline
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
internal fun cueLabel(kind: String): String = stringResource(
    when (kind) {
        "intro" -> R.string.cue_intro
        "build" -> R.string.cue_build
        "drop" -> R.string.cue_drop
        "break" -> R.string.cue_break
        "outro" -> R.string.cue_outro
        else -> R.string.cue_part
    },
)

/** The cue sheet of a song that has been analysed, or null. */
@Composable
internal fun rememberCueSheet(songId: String?, asHeard: Boolean = false): CueSheet? {
    val context = LocalContext.current
    // in a DJ engine set the song is heard from its mix-in on: its parts are counted from there
    val set by DjSets.playing.collectAsState()
    return produceState<CueSheet?>(null, songId, set.takeIf { asHeard }) {
        value = songId?.let { TrackAnalysis.cached(context.applicationContext, it) }?.let { if (asHeard) DjSets.asHeard(songId, it) else it }?.let(CuePoints::sheet)
    }.value
}

/** Where the playing song was entered and is left; nothing inside a DJ engine set, whose entries begin and end there. */
@Composable
internal fun rememberMixPoints(session: AutoDjSession.Active?, songId: String): Pair<Long?, Long?> {
    val set by DjSets.playing.collectAsState()
    return remember(session, songId, set) { if (DjSets.place(songId) != null) null to null else AutoDjSession.pointsFor(songId) }
}

/**
 * A song laid out by its parts: each part is a block as tall as it is loud, with a marker at its
 * start (a cue point), phrase ticks underneath, the play position, and where the mix enters and
 * leaves the song.
 *
 * @param positionMs play position, or null when the song is not the one playing.
 */
@Composable
internal fun CueTimeline(
    sheet: CueSheet,
    modifier: Modifier = Modifier,
    height: Dp = 56.dp,
    positionMs: Long? = null,
    mixInMs: Long? = null,
    mixOutMs: Long? = null,
    showTicks: Boolean = true,
) {
    val colors = sheet.sections.map { cueColor(it.kind) }
    val playhead = MaterialTheme.colorScheme.onSurface
    val mixMark = MaterialTheme.colorScheme.error
    val tick = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier.fillMaxWidth().height(height)) {
        val total = sheet.durationMs.coerceAtLeast(1).toFloat()
        val markerH = size.height * 0.16f
        val tickH = if (showTicks) size.height * 0.10f else 0f
        val bodyTop = markerH + 2f
        val bodyH = size.height - bodyTop - tickH
        val mid = bodyTop + bodyH / 2f
        val gap = 2f
        sheet.sections.forEachIndexed { i, s ->
            val x0 = s.startMs / total * size.width
            val x1 = s.endMs / total * size.width
            val played = positionMs != null && positionMs >= s.endMs
            val h = bodyH * (0.28f + 0.72f * s.energy.coerceIn(0f, 1f))
            drawRoundRect(
                color = colors[i].copy(alpha = if (played) 0.38f else 0.9f),
                topLeft = Offset(x0 + gap / 2f, mid - h / 2f),
                size = Size((x1 - x0 - gap).coerceAtLeast(1f), h),
                cornerRadius = CornerRadius(4f, 4f),
            )
            // cue marker: a small downward triangle at the start of the part
            val w = markerH * 0.6f
            drawPath(
                Path().apply {
                    moveTo(x0 - w, 0f)
                    lineTo(x0 + w, 0f)
                    lineTo(x0, markerH)
                    close()
                },
                colors[i],
            )
        }
        if (showTicks) {
            for (p in sheet.phrasesMs) {
                val x = p / total * size.width
                drawLine(tick, Offset(x, size.height - tickH), Offset(x, size.height), strokeWidth = 1.5f)
            }
        }
        for (m in listOfNotNull(mixInMs, mixOutMs)) {
            val x = m / total * size.width
            drawLine(mixMark, Offset(x, bodyTop), Offset(x, size.height - tickH), strokeWidth = 3f)
        }
        if (positionMs != null) {
            val x = (positionMs / total).coerceIn(0f, 1f) * size.width
            drawLine(playhead, Offset(x, 0f), Offset(x, size.height), strokeWidth = 3f)
        }
    }
}

/** The names of the parts under a [CueTimeline], each as wide as its part; tapping one jumps to it. */
@Composable
internal fun CueLabels(sheet: CueSheet, positionMs: Long?, onJump: ((Long) -> Unit)?) {
    val total = sheet.durationMs.coerceAtLeast(1).toFloat()
    val current = positionMs?.let { sheet.sectionAt(it) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        sheet.sections.forEach { s ->
            val c = cueColor(s.kind)
            val on = s === current
            Box(
                Modifier
                    .weight(((s.endMs - s.startMs) / total).coerceAtLeast(0.02f))
                    .clip(RoundedCornerShape(6.dp))
                    .background(c.copy(alpha = if (on) 0.9f else 0.18f))
                    .then(if (onJump != null) Modifier.clickable { onJump(s.startMs) } else Modifier)
                    .padding(vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    // a sliver of a part has no room for its name: the colour says what it is
                    if ((s.endMs - s.startMs) / total < 0.08f) " " else cueLabel(s.kind),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (on) MaterialTheme.colorScheme.surface else c,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                    softWrap = false,
                )
            }
        }
    }
}

/** "Drop in 4" / "Drop ends in 7" (bars), coloured like the part it is about. */
@Composable
internal fun CueCountdownChip(c: CueCountdown) {
    val color = cueColor(c.kind)
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            stringResource(
                if (c.endsCurrent) R.string.cue_ends_in else R.string.cue_starts_in,
                // a part the analysis could not name is announced as the next part, not as "Part"
                if (c.kind in NAMED_PARTS) cueLabel(c.kind) else stringResource(R.string.cue_next_part),
            ),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(c.bars.toString(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = color)
    }
}

/** Position in the phrase: which bar of 8 the song is in. */
@Composable
internal fun PhraseMeter(sheet: CueSheet, positionMs: Long) {
    val phraseStart = sheet.phrasesMs.lastOrNull { it <= positionMs } ?: 0L
    val beat = ((positionMs - phraseStart) / sheet.beatMs).toInt().coerceAtLeast(0)
    val bar = (beat / 4) % 8
    val color = cueColor(sheet.sectionAt(positionMs)?.kind ?: "")
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            repeat(8) { i ->
                Box(
                    Modifier
                        .weight(1f)
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(if (i <= bar) color else MaterialTheme.colorScheme.surfaceVariant),
                )
            }
        }
        Text(
            stringResource(R.string.cue_phrase_bar, bar + 1, 8),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Cue points on the player screen, for a song of the Auto DJ mix or cue-points set that is playing:
 * the song by its parts with the play position and where the mix enters and leaves it, the part
 * being played, and what comes next. Shows nothing for any other song.
 */
@Composable
fun PlayerCueStrip(
    songId: String?,
    positionMs: Long,
    modifier: Modifier = Modifier,
    /** Only the timeline, for a layout with little room: no part names and no countdown. */
    compact: Boolean = false,
    onSeek: (Long) -> Unit,
) {
    val session by AutoDjSession.active.collectAsState()
    val cueSet by AutoDjSession.cueSet.collectAsState()
    val context = LocalContext.current
    val shown by remember { CueDisplay.onPlayer(context) }.collectAsState()
    if (!shown) return
    val id = songId ?: return
    val inMix = session?.next?.containsKey(id) == true
    if (!inMix && id !in cueSet) return
    val sheet = rememberCueSheet(id, asHeard = true) ?: return
    val (mixIn, mixOut) = rememberMixPoints(session, id)
    if (compact) {
        CueTimeline(sheet, modifier, height = 26.dp, positionMs = positionMs, mixInMs = mixIn, mixOutMs = mixOut, showTicks = false)
        return
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val now = sheet.sectionAt(positionMs)
            if (now != null) {
                Text(
                    cueLabel(now.kind),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = cueColor(now.kind),
                )
            }
            Box(Modifier.weight(1f))
            sheet.countdown(positionMs)?.let { CueCountdownChip(it) }
        }
        CueTimeline(sheet, height = 40.dp, positionMs = positionMs, mixInMs = mixIn, mixOutMs = mixOut)
        CueLabels(sheet, positionMs, onSeek)
    }
}

/** Whether the player screen shows the song's parts and cue points during a mix. Kept across restarts. */
object CueDisplay {
    private const val PREFS = "autodj_display"
    private const val KEY_ON_PLAYER = "cues_on_player"
    private const val KEY_DOUBLE_DROPS = "true_double_drops"
    private var flow: MutableStateFlow<Boolean>? = null

    /** Whether Auto DJ mixes with the DJ engine; kept, so Magic DJ starts the way it was last set. */
    fun doubleDrops(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DOUBLE_DROPS, false)

    fun setDoubleDrops(context: Context, on: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DOUBLE_DROPS, on).apply()
    }

    @Synchronized
    fun onPlayer(context: Context): StateFlow<Boolean> = flow ?: MutableStateFlow(
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON_PLAYER, true),
    ).also { flow = it }

    fun setOnPlayer(context: Context, on: Boolean) {
        (onPlayer(context) as MutableStateFlow).value = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON_PLAYER, on).apply()
    }
}
