/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.shared.presentation.components.icons.Icon
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import kotlinx.coroutines.launch

/** Browse preset-pack sources and install / update / remove packs. */
@Composable
fun PresetPacksSheet(onDismiss: () -> Unit, onPresetsChanged: () -> Unit) {
    val context = LocalContext.current
    val packs = remember { PresetPacks.get(context) }
    val scope = rememberCoroutineScope()
    val sources by packs.sources.collectAsState()
    val installed by packs.installed.collectAsState()
    var newUrl by remember { mutableStateOf("") }
    val listings = remember { mutableStateMapOf<String, Result<List<PackInfo>>>() }
    val progress = remember { mutableStateMapOf<String, Float>() }
    var refreshToken by remember { mutableStateOf(0) }

    LaunchedEffect(sources, refreshToken) {
        for (s in sources) {
            listings[s] = packs.fetch(s)
        }
        listings.keys.retainAll(sources.toSet())
    }

    val install: (PackInfo) -> Unit = { p ->
        progress[p.id] = 0f
        scope.launch {
            val r = packs.install(p) { f -> progress[p.id] = f }
            progress.remove(p.id)
            r.onSuccess {
                Toast.makeText(context, "Installed ${p.name} ($it presets)", Toast.LENGTH_SHORT).show()
                onPresetsChanged()
            }.onFailure {
                Toast.makeText(context, "Install failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberVizSheetState()) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Preset packs", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = { refreshToken++ }) { Icon(MaterialSymbolIcon("refresh"), "Refresh", modifier = Modifier.size(24.dp)) }
            }
            Text(
                "Packs are optional downloads from sources you add — a GitHub release, your own server, a NAS. " +
                    "Enter a folder URL containing index.json (made with makepack.py).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newUrl,
                    onValueChange = { newUrl = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text("https://example.com/presets/") }
                )
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(onClick = {
                    if (newUrl.startsWith("http")) {
                        packs.addSource(newUrl)
                        newUrl = ""
                    } else {
                        Toast.makeText(context, "Enter an http(s) URL", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Add") }
            }
            Spacer(Modifier.height(12.dp))
            if (sources.isEmpty()) {
                Text("No sources yet.", style = MaterialTheme.typography.bodyMedium)
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp)) {
                for (src in sources) {
                    item(key = "src:$src") {
                        Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(MaterialSymbolIcon("cloud"), null, modifier = Modifier.size(18.dp), size = 18.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(src, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            IconButton(onClick = { packs.removeSource(src) }) { Icon(MaterialSymbolIcon("close"), "Remove source", modifier = Modifier.size(18.dp), size = 18.dp) }
                        }
                    }
                    val res = listings[src]
                    when {
                        res == null -> item(key = "load:$src") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                        res.isFailure -> item(key = "err:$src") {
                            Text("Couldn't load: ${res.exceptionOrNull()?.message}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        else -> {
                            val list = res.getOrThrow()
                            val missing = list.filter { installed[it.id] != it.sha256 }
                            if (missing.size > 1) item(key = "all:$src") {
                                FilledTonalButton(
                                    onClick = {
                                        scope.launch {
                                            for (p in missing) {
                                                progress[p.id] = 0f
                                                val r = packs.install(p) { f -> progress[p.id] = f }
                                                progress.remove(p.id)
                                                if (r.isFailure) {
                                                    Toast.makeText(context, "${p.name}: ${r.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                                                    break
                                                }
                                            }
                                            onPresetsChanged()
                                            Toast.makeText(context, "Packs installed", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    enabled = progress.isEmpty(),
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                                ) { Text("Install all (${missing.size} packs, ${missing.sumOf { it.presets }} presets)") }
                            }
                            items(list, key = { "pack:$src:${it.id}" }) { p ->
                            val inst = installed[p.id]
                            val isInstalled = inst != null
                            val hasUpdate = isInstalled && p.sha256.isNotEmpty() && inst != p.sha256
                            val prog = progress[p.id]
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                    .padding(12.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(p.name, style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            "${p.presets} presets · ${"%.1f".format(p.bytes / 1e6)} MB" + if (p.license.isNotBlank()) " · ${p.license}" else "",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (prog == null) {
                                        if (isInstalled) {
                                            if (hasUpdate) {
                                                FilledTonalButton(onClick = { install(p) }) { Text("Update") }
                                                Spacer(Modifier.width(6.dp))
                                            }
                                            OutlinedButton(onClick = {
                                                scope.launch {
                                                    packs.uninstall(p.id)
                                                    onPresetsChanged()
                                                }
                                            }) { Text("Remove") }
                                        } else {
                                            FilledTonalButton(onClick = { install(p) }) { Text("Install") }
                                        }
                                    }
                                }
                                if (prog != null) {
                                    Spacer(Modifier.height(6.dp))
                                    LinearProgressIndicator(progress = { prog }, modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }
                        }
                    }
                }
            }
        }
    }

}
