/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.djmix.DjMixLabService.Phase

/** Debug builds only: the test screen for [DjMixLabService]. */
class DjMixLabActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme(darkColorScheme()) { Surface(Modifier.fillMaxSize()) { Screen() } } }
    }

    override fun onResume() {
        super.onResume()
        if (DjMixLabService.live == null) DjMixLabService.look(this)
    }

    @Composable
    private fun Screen() {
        val s by DjMixLabService.current.collectAsState()
        var drag by remember { mutableStateOf<Float?>(null) }
        val on = s.phase == Phase.PLAYING || s.phase == Phase.PAUSED
        Column(Modifier.safeDrawingPadding().padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("DJ Mix Test", style = MaterialTheme.typography.headlineMedium)
            Text(
                when (s.phase) {
                    Phase.NO_MIX -> "No mix on this phone yet. Copy one to ${DjMixLabService.folder(this@DjMixLabActivity)}"
                    Phase.READY -> "Ready. Playing stops other music."
                    Phase.PREPARING -> "Preparing. ${s.detail}"
                    Phase.PLAYING -> "Playing"
                    Phase.PAUSED -> "Paused"
                    Phase.FAILED -> "Stopped: ${s.detail}"
                },
            )
            if (s.phase == Phase.NO_MIX) return@Column
            Slider(
                value = drag ?: s.seconds.toFloat(), onValueChange = { drag = it }, enabled = on, valueRange = 0f..maxOf(1f, s.length.toFloat()),
                onValueChangeFinished = { drag?.let { DjMixLabService.live?.seek(it.toDouble()) }; drag = null },
            )
            Text("${time(drag?.toDouble() ?: s.seconds)} of ${time(s.length)}")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = s.phase != Phase.PREPARING, onClick = { if (on) DjMixLabService.live?.toggle() else DjMixLabService.start(this@DjMixLabActivity) }) { Text(if (s.phase == Phase.PLAYING) "Pause" else "Play") }
                OutlinedButton(enabled = on, onClick = { DjMixLabService.live?.seek(maxOf(0.0, s.seconds - 10)) }) { Text("Back 10 s") }
                OutlinedButton(enabled = on || s.phase == Phase.PREPARING, onClick = { DjMixLabService.live?.stopMix() }) { Text("Stop") }
            }
            Text("Speed, pitch stays the same", style = MaterialTheme.typography.titleMedium)
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (v in listOf(1f, 0.95f, 0.9f, 0.87f, 0.85f)) FilterChip(selected = s.speed == v, onClick = { DjMixLabService.wantSpeed(v) }, label = { Text("%.2f".format(v)) })
            }
            if (s.labels.isNotEmpty()) Text("Transitions: tap to start 12 seconds before", style = MaterialTheme.typography.titleMedium)
            for (l in s.labels) {
                val from = maxOf(0.0, l.seconds - 12)
                Text(
                    "${time(l.seconds)}  ${l.text}",
                    Modifier.fillMaxWidth().clickable(enabled = s.phase != Phase.PREPARING) { if (on) DjMixLabService.live?.seek(from) else DjMixLabService.start(this@DjMixLabActivity, from) }.padding(vertical = 8.dp),
                )
            }
            Text(s.output, style = MaterialTheme.typography.bodySmall)
        }
    }

    private fun time(s: Double) = "%d:%02d".format(s.toInt() / 60, s.toInt() % 60)
}
