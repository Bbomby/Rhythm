/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.shared.presentation.components.icons.Icon
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import kotlinx.coroutines.delay

const val MAX_LAYERS = 12

/**
 * Layer stack editor. Layer 0 is the base preset (changed by swipes / auto-change);
 * up to 11 more are mixed on top with a blend mode, opacity and audio reaction.
 */
@Composable
fun LayersSheet(
    handle: Long,
    baseName: String,
    layers: List<LayerSpec>,
    presets: List<PresetRef>,
    songTitle: String?,
    hasSongScene: Boolean,
    onLayersChange: (List<LayerSpec>) -> Unit,
    onAddVideo: () -> Unit,
    onBrowsePixabay: () -> Unit,
    onSaveScene: () -> Unit,
    onDeleteScene: () -> Unit,
    onDismiss: () -> Unit,
    /** set when the current scene was generated: why it looks like this */
    autoWhy: String? = null,
    onReroll: () -> Unit = {},
    /** mapping of the base layer */
    baseMap: LayerMapping = LayerMapping(),
    onBaseMapChange: (LayerMapping) -> Unit = {},
) {
    var selected by remember { mutableIntStateOf(if (layers.isEmpty()) -1 else 0) }
    var query by remember { mutableStateOf("") }
    var fps by remember { mutableFloatStateOf(0f) }
    val searchFocus = remember { FocusRequester() }
    var focusSearch by remember { mutableIntStateOf(0) }
    LaunchedEffect(focusSearch) { if (focusSearch > 0) runCatching { searchFocus.requestFocus() } }
    LaunchedEffect(handle) {
        val st = FloatArray(8)
        while (true) {
            NativeVisualizer.nativeStats(handle, st)
            fps = st[6]
            delay(1000)
        }
    }
    fun update(i: Int, f: (LayerSpec) -> LayerSpec) = onLayersChange(layers.mapIndexed { k, l -> if (k == i) f(l) else l })
    fun randomRef(): PresetRef? = presets.randomOrNull()

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberVizSheetState()) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Layers  ${layers.size + 1}/$MAX_LAYERS", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "${fps.toInt()} fps" + if (fps in 1f..40f) " · consider fewer layers or lower quality" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (fps in 1f..40f) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (layers.isNotEmpty()) {
                    OutlinedButton(onClick = { onLayersChange(emptyList()); selected = -1 }) { Text("Remove all") }
                    Spacer(Modifier.width(8.dp))
                }
                var addMenu by remember { mutableStateOf(false) }
                Box {
                FilledTonalButton(
                    enabled = layers.size + 1 < MAX_LAYERS,
                    onClick = { addMenu = true }
                ) { Text("Add layer") }
                DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                    DropdownMenuItem(text = { Text("MilkDrop preset") }, enabled = presets.isNotEmpty(), onClick = {
                        addMenu = false
                        val r = randomRef() ?: return@DropdownMenuItem
                        // luma key + auto exposure keep stacks readable; alternate bass / mids / treble
                        // so stacked layers take turns pulsing with different parts of the music
                        onLayersChange(
                            layers + LayerSpec(
                                r.id, r.name,
                                blend = LayerSpec.BLEND_KEY,
                                opacity = 0.9f,
                                band = (layers.size % 3) + 1,
                                bandAmount = 0.8f,
                            )
                        )
                        selected = layers.size
                    })
                    DropdownMenuItem(text = { Text("Classic style") }, onClick = {
                        addMenu = false
                        val st = (0 until VisualizerSettings.CLASSIC_STYLES.size).random()
                        onLayersChange(layers + LayerSpec("classic", VisualizerSettings.CLASSIC_STYLES[st], blend = LayerSpec.BLEND_KEY, opacity = 0.9f, kind = LayerSpec.KIND_CLASSIC, style = st))
                        selected = layers.size
                    })
                    DropdownMenuItem(text = { Text("Video loop from file…") }, onClick = {
                        addMenu = false
                        onAddVideo()
                    })
                    DropdownMenuItem(text = { Text("Video loop from Pixabay…") }, onClick = {
                        addMenu = false
                        onBrowsePixabay()
                    })
                }
                }
            }
            Spacer(Modifier.height(8.dp))
            // base layer
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(MaterialSymbolIcon("layers", filled = true), null, modifier = Modifier.size(18.dp), size = 18.dp)
                Spacer(Modifier.width(8.dp))
                Text("Base: $baseName", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            }
            MappingControls(
                mapping = baseMap,
                onChange = onBaseMapChange,
                onApplyAll = { m ->
                    onBaseMapChange(m)
                    onLayersChange(layers.map { it.withMapping(m) })
                },
                modifier = Modifier.padding(top = 4.dp),
            )
            if (autoWhy != null) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.tertiaryContainer)
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(MaterialSymbolIcon("auto_awesome", filled = true), null, modifier = Modifier.size(18.dp), size = 18.dp, tint = MaterialTheme.colorScheme.onTertiaryContainer)
                        Spacer(Modifier.width(8.dp))
                        Text("Auto scene", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.weight(1f))
                        FilledTonalButton(onClick = onReroll) { Text("Reroll") }
                        Spacer(Modifier.width(6.dp))
                        FilledTonalButton(onClick = onSaveScene) { Text("Keep") }
                    }
                    Text(autoWhy, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onTertiaryContainer)
                }
            }
            if (layers.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text("Build-up: bring layers in one by one", style = MaterialTheme.typography.labelMedium)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(
                        selected = layers.all { it.entry == LayerSpec.ENTRY_START },
                        onClick = { onLayersChange(layers.map { it.copy(entry = LayerSpec.ENTRY_START) }) },
                        label = { Text("All at once") }
                    )
                    listOf(1, 2, 4).forEach { k ->
                        val on = layers.withIndex().all { (i, l) -> l.entry == LayerSpec.ENTRY_AFTER_PHRASES && l.entryPhrases == (i + 1) * k }
                        FilterChip(
                            selected = on,
                            onClick = {
                                onLayersChange(layers.mapIndexed { i, l -> l.copy(entry = LayerSpec.ENTRY_AFTER_PHRASES, entryPhrases = (i + 1) * k) })
                            },
                            label = { Text(if (k == 1) "+1 per phrase" else "+1 every $k phrases") }
                        )
                    }
                }
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                items(layers.size) { i ->
                    val l = layers[i]
                    val isSel = i == selected
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .then(if (isSel) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(14.dp)) else Modifier)
                            .clickable { selected = i }
                            .padding(12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${i + 1}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Text(l.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (l.kind == LayerSpec.KIND_PRESET) IconButton(onClick = {
                                selected = i
                                query = ""
                                focusSearch++
                            }) { Icon(MaterialSymbolIcon("swap_horiz"), "Replace preset", modifier = Modifier.size(18.dp), size = 18.dp) }
                            if (l.kind != LayerSpec.KIND_VIDEO) IconButton(onClick = {
                                if (l.kind == LayerSpec.KIND_CLASSIC) {
                                    val st = (0 until VisualizerSettings.CLASSIC_STYLES.size).random()
                                    update(i) { it.copy(style = st, name = VisualizerSettings.CLASSIC_STYLES[st]) }
                                } else randomRef()?.let { r -> update(i) { it.copy(presetId = r.id, name = r.name) } }
                            }) {
                                Icon(MaterialSymbolIcon("casino"), "Random preset", modifier = Modifier.size(18.dp), size = 18.dp)
                            }
                            IconButton(onClick = {
                                onLayersChange(layers.filterIndexed { k, _ -> k != i })
                                selected = -1
                            }) { Icon(MaterialSymbolIcon("delete"), "Remove layer", modifier = Modifier.size(18.dp), size = 18.dp) }
                        }
                        if (l.kind == LayerSpec.KIND_CLASSIC) {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                VisualizerSettings.CLASSIC_STYLES.forEachIndexed { st, n ->
                                    FilterChip(selected = l.style == st, onClick = { update(i) { it.copy(style = st, name = n) } }, label = { Text(n) })
                                }
                            }
                        }
                        if (l.kind == LayerSpec.KIND_VIDEO) {
                            val ctx = androidx.compose.ui.platform.LocalContext.current
                            var autoOk by remember(l.presetId) { mutableStateOf(VideoDescriptors.autoAllowed(ctx, l.presetId)) }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Auto scenes", style = MaterialTheme.typography.bodySmall)
                                FilterChip(selected = autoOk, onClick = { autoOk = true; VideoDescriptors.setAutoAllowed(ctx, l.presetId, true) }, label = { Text("Can use") })
                                FilterChip(selected = !autoOk, onClick = { autoOk = false; VideoDescriptors.setAutoAllowed(ctx, l.presetId, false) }, label = { Text("Manual only") })
                            }
                        }
                        MappingControls(
                            mapping = l.mapping,
                            onChange = { m -> update(i) { it.withMapping(m) } },
                            onApplyAll = { m ->
                                onBaseMapChange(m)
                                onLayersChange(layers.map { it.withMapping(m) })
                            },
                        )
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Role", style = MaterialTheme.typography.bodySmall)
                            LayerSpec.ROLES.forEach { r ->
                                FilterChip(selected = l.blend == r.blend, onClick = { update(i) { it.copy(blend = r.blend, opacity = r.opacity) } }, label = { Text(r.name) })
                            }
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            LayerSpec.BLEND_ORDER.forEach { b ->
                                FilterChip(selected = l.blend == b, onClick = { update(i) { it.copy(blend = b) } }, label = { Text(LayerSpec.BLEND_NAMES[b]) })
                            }
                        }
                        Text("Opacity ${(l.opacity * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                        VizSlider(value = l.opacity, onValueChange = { v -> update(i) { it.copy(opacity = v) } })
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            LayerSpec.BAND_NAMES.forEachIndexed { b, name ->
                                FilterChip(selected = l.band == b, onClick = { update(i) { it.copy(band = b) } }, label = { Text(name) })
                            }
                        }
                        if (l.band != 0) {
                            Text("Reacts to ${LayerSpec.BAND_NAMES[l.band].lowercase()}: ${(l.bandAmount * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                            VizSlider(value = l.bandAmount, onValueChange = { v -> update(i) { it.copy(bandAmount = v) } })
                        }
                        Text("Shows", style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            LayerSpec.ENTRY_NAMES.forEachIndexed { e, name ->
                                FilterChip(selected = l.entry == e, onClick = { update(i) { it.copy(entry = e) } }, label = { Text(name) })
                            }
                        }
                        if (l.entry == LayerSpec.ENTRY_AFTER_PHRASES) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { update(i) { it.copy(entryPhrases = (it.entryPhrases - 1).coerceAtLeast(1)) } }) {
                                    Icon(MaterialSymbolIcon("remove"), "Fewer phrases", modifier = Modifier.size(18.dp), size = 18.dp)
                                }
                                Text("joins after ${l.entryPhrases} phrase${if (l.entryPhrases == 1) "" else "s"} (${l.entryPhrases * 4} bars)", style = MaterialTheme.typography.bodySmall)
                                IconButton(onClick = { update(i) { it.copy(entryPhrases = (it.entryPhrases + 1).coerceAtMost(64)) } }) {
                                    Icon(MaterialSymbolIcon("add"), "More phrases", modifier = Modifier.size(18.dp), size = 18.dp)
                                }
                            }
                        }
                    }
                }
            }
            if (selected in layers.indices && layers[selected].kind == LayerSpec.KIND_PRESET) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).focusRequester(searchFocus),
                    placeholder = { Text("Search a preset to replace layer ${selected + 1}") }
                )
                if (query.length >= 2) {
                    val hits = remember(query, presets) { presets.asSequence().filter { it.name.contains(query, true) }.take(40).toList() }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 180.dp)) {
                        items(hits, key = { it.id }) { p ->
                            Text(
                                p.name,
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val i = selected
                                        update(i) { it.copy(presetId = p.id, name = p.name) }
                                    }
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            if (songTitle != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(onClick = onSaveScene, modifier = Modifier.weight(1f)) {
                        Icon(MaterialSymbolIcon("bookmark_add"), null, modifier = Modifier.size(18.dp), size = 18.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(if (hasSongScene) "Update scene for this song" else "Save scene for this song", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (hasSongScene) {
                        OutlinedButton(onClick = onDeleteScene) { Text("Remove") }
                    }
                }
                Text(
                    "Saved scenes load automatically whenever \"$songTitle\" plays and pause auto-change.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}


/**
 * Mapping picker shared by the base row and every layer card. First the family (what the viewer
 * sees), then the look within it, then the same controls whatever was picked: speed, detail and
 * beat sync, with twist and depth one tap further in. "Apply to all" copies the mapping to the
 * base and every layer.
 */
@Composable
fun MappingControls(
    mapping: LayerMapping,
    onChange: (LayerMapping) -> Unit,
    onApplyAll: (LayerMapping) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        val family = LayerSpec.familyOf(mapping.fx)
        val variant = family.variantOf(mapping)
        var more by remember { mutableStateOf(false) }
        Text("Mapping", style = MaterialTheme.typography.bodySmall)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LayerSpec.FAMILIES.forEach { f ->
                FilterChip(
                    selected = f === family,
                    onClick = { if (f !== family) onChange(mapping.copy(fx = f.variants[0].fx, twist = f.variants[0].twist)) },
                    label = { Text(f.name) },
                )
            }
        }
        if (family.variants.size > 1) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                family.variants.forEach { v ->
                    FilterChip(selected = v === variant, onClick = { onChange(mapping.copy(fx = v.fx, twist = v.twist)) }, label = { Text(v.name) })
                }
            }
        }
        if (mapping.fx != LayerSpec.FX_NONE) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Speed", style = MaterialTheme.typography.bodySmall)
                listOf(0.25f to "¼×", 0.5f to "½×", 1f to "1×", 2f to "2×").forEach { (s, label) ->
                    FilterChip(selected = mapping.speed == s, onClick = { onChange(mapping.copy(speed = s)) }, label = { Text(label) })
                }
                Spacer(Modifier.width(6.dp))
                FilterChip(selected = mapping.sync, onClick = { onChange(mapping.copy(sync = !mapping.sync)) }, label = { Text("Sync to beat") })
                FilterChip(selected = more, onClick = { more = !more }, label = { Text("More") })
                TextButton(onClick = { onApplyAll(mapping) }) { Text("Apply to all") }
            }
            if (more) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Detail", style = MaterialTheme.typography.bodySmall)
                    (1..6).forEach { k ->
                        FilterChip(selected = mapping.detail == k, onClick = { onChange(mapping.copy(detail = k)) }, label = { Text("$k") })
                    }
                }
                Text("Twist ${(mapping.twist * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                VizSlider(value = mapping.twist, onValueChange = { onChange(mapping.copy(twist = if (kotlin.math.abs(it) < 0.04f) 0f else it)) }, range = -1f..1f)
                Text("Depth ${(mapping.depth * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                VizSlider(value = mapping.depth, onValueChange = { onChange(mapping.copy(depth = it)) }, range = 0.5f..2f)
            }
        }
    }
}
