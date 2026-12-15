/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel
import chromahub.rhythm.app.shared.presentation.components.common.ProgressStyle
import chromahub.rhythm.app.shared.presentation.components.common.StyledProgressBar
import chromahub.rhythm.app.shared.presentation.components.common.ThumbStyle
import chromahub.rhythm.app.shared.presentation.components.icons.Icon
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen MilkDrop visualizer. Tap to show controls, swipe to change
 * preset, double-tap for a random preset.
 */
@Composable
fun VisualizerScreen(musicViewModel: MusicViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    if (!NativeVisualizer.isAvailable) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Text("Visualizer engine is not available on this device", color = Color.White)
        }
        BackHandler(onBack = onBack)
        return
    }
    val settings = remember { VisualizerSettings.get(context) }
    val library = remember { PresetLibrary(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val quality by settings.quality.collectAsState()
    val fpsCap by settings.fpsCap.collectAsState()
    val cycleSeconds by settings.cycleSeconds.collectAsState()
    val shuffle by settings.shuffle.collectAsState()
    val showArt by settings.showArtOverlay.collectAsState()
    val song by musicViewModel.currentSong.collectAsState()
    val isPlaying by musicViewModel.isPlaying.collectAsState()
    val progress by musicViewModel.progress.collectAsState()
    val durationMs by musicViewModel.duration.collectAsState()
    val showProgress by settings.showProgress.collectAsState()
    val vizChromatic by settings.visualizerChromatic.collectAsState()
    val chromaIntensity by settings.vizChromaIntensity.collectAsState()
    val mode by settings.mode.collectAsState()
    val classicStyle by settings.classicStyle.collectAsState()
    // Flow mode: motion / waves / colours preset ids, swapped one at a time
    var flowParts by remember { mutableStateOf(listOf<String>()) }
    var flowStep by remember { mutableIntStateOf(0) }

    val handle = remember { NativeVisualizer.nativeCreate(32, 24, quality) }
    var glView by remember { mutableStateOf<VisualizerGLView?>(null) }
    var presets by remember { mutableStateOf<List<PresetRef>>(emptyList()) }
    var index by remember { mutableIntStateOf(-1) }
    var locked by remember { mutableStateOf(false) }
    var controlsVisible by remember { mutableStateOf(true) }
    var interaction by remember { mutableIntStateOf(0) }
    var showSheet by remember { mutableStateOf(false) }
    var presetChangeToken by remember { mutableIntStateOf(0) }
    // layers mixed over the base preset, and per-song saved scenes
    var extraLayers by remember { mutableStateOf(emptyList<LayerSpec>()) }
    var baseMap by remember { mutableStateOf(LayerMapping()) }
    var showLayers by remember { mutableStateOf(false) }
    var showPixabay by remember { mutableStateOf(false) }
    var sceneActive by remember { mutableStateOf(false) }
    var hasSongScene by remember { mutableStateOf(false) }
    val sceneStore = remember { SceneStore(context) }
    // touchless mode: generated scenes for songs without a saved one
    val autoStore = remember { AutoSceneStore(context) }
    val autoScenes by settings.autoScenes.collectAsState()
    val autoVideos by settings.autoVideos.collectAsState()
    var autoScene by remember { mutableStateOf<AutoScene?>(null) }
    var rerollToken by remember { mutableIntStateOf(0) }
    var handledReroll by remember { mutableIntStateOf(0) }
    var descriptors by remember { mutableStateOf<Map<String, PresetDesc>>(emptyMap()) }
    var descriptorsReady by remember { mutableStateOf(false) }
    val loadedLayerIds = remember { mutableMapOf<Int, String>() }

    // keep the PCM tap running while on screen
    DisposableEffect(Unit) {
        VisualizerAudioTap.acquire()
        onDispose { VisualizerAudioTap.release() }
    }

    // immersive + keep screen on
    val view = LocalView.current
    DisposableEffect(Unit) {
        val window = (context as? Activity)?.window
        val ctl = window?.let { WindowCompat.getInsetsController(it, view) }
        ctl?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctl?.hide(WindowInsetsCompat.Type.systemBars())
        view.keepScreenOn = true
        onDispose {
            ctl?.show(WindowInsetsCompat.Type.systemBars())
            view.keepScreenOn = false
        }
    }

    // lifecycle: pause GL rendering when backgrounded, free native state on exit
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, glView) {
        val v = glView
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> v?.start()
                Lifecycle.Event.ON_PAUSE -> v?.stop()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) v?.start()
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    DisposableEffect(Unit) {
        onDispose {
            glView?.releaseVideos()
            glView?.stop()
            NativeVisualizer.nativeDestroy(handle)
        }
    }

    LaunchedEffect(quality) { NativeVisualizer.nativeSetOptions(handle, quality, 2.0f, cycleSeconds.toFloat().coerceAtLeast(1f)) }
    LaunchedEffect(fpsCap, glView) { glView?.fpsCap = fpsCap }
    LaunchedEffect(vizChromatic, chromaIntensity, glView) { glView?.setChromatic(if (vizChromatic) chromaIntensity else 0f) }
    val vizParallax by settings.visualizerParallax.collectAsState()
    ParallaxEffect(enabled = vizParallax && glView != null) { x, y -> glView?.setParallax(x, y, if (vizParallax) 1f else 0f) }

    fun load(i: Int) {
        val list = presets
        if (list.isEmpty()) return
        val idx = ((i % list.size) + list.size) % list.size
        index = idx
        val ref = list[idx]
        settings.setLastPreset(ref.id)
        presetChangeToken++
    }

    fun next(random: Boolean = shuffle) {
        when (mode) {
            VisualizerSettings.Mode.CLASSIC.name -> {
                val n = VisualizerSettings.CLASSIC_STYLES.size
                val s = if (random) (0 until n).filter { it != classicStyle }.random() else (classicStyle + 1) % n
                settings.setClassicStyle(s)
                presetChangeToken++
            }
            VisualizerSettings.Mode.FLOW.name -> {
                if (presets.isEmpty()) return
                val pool = autoScene?.pool.orEmpty()
                fun pick() = if (pool.isNotEmpty()) pool.random() else presets.random().id
                val parts = flowParts.toMutableList()
                while (parts.size < 3) parts.add(pick())
                parts[flowStep % 3] = pick() // swap one ingredient: motion -> waves -> colours
                flowParts = parts
                flowStep++
                presetChangeToken++
            }
            else -> {
                if (presets.isEmpty()) return
                val pool = autoScene?.pool.orEmpty().map { id -> presets.indexOfFirst { it.id == id } }.filter { it >= 0 && it != index }
                if (pool.isNotEmpty()) {
                    load(pool.random())
                    return
                }
                if (random && presets.size > 1) {
                    var r: Int
                    do r = presets.indices.random() while (r == index)
                    load(r)
                } else load(index + 1)
            }
        }
    }

    fun prev() {
        when (mode) {
            VisualizerSettings.Mode.CLASSIC.name -> {
                val n = VisualizerSettings.CLASSIC_STYLES.size
                settings.setClassicStyle((classicStyle + n - 1) % n)
                presetChangeToken++
            }
            VisualizerSettings.Mode.FLOW.name -> next(random = true)
            else -> load(index - 1)
        }
    }

    // preset list
    LaunchedEffect(Unit) { PixabayVideos.backfillTags(context) }
    LaunchedEffect(presets.size) {
        if (presets.isEmpty()) return@LaunchedEffect
        descriptors = DescriptorIndex.load(context, reload = true)
        descriptorsReady = true
        if (DescriptorIndex.fillMissing(context, presets, library) > 0) descriptors = DescriptorIndex.load(context)
    }

    LaunchedEffect(Unit) {
        presets = library.list()
        val last = settings.lastPreset.value
        val start = presets.indexOfFirst { it.id == last }.takeIf { it >= 0 } ?: if (presets.isEmpty()) -1 else presets.indices.random()
        if (start >= 0) load(start)
    }

    // push the selected preset to the GL thread once both exist (the view may be created after the list loads)
    LaunchedEffect(presetChangeToken, glView, mode, classicStyle, presets.size) {
        val v = glView ?: return@LaunchedEffect
        when (mode) {
            VisualizerSettings.Mode.CLASSIC.name -> v.setLayerKind(0, LayerSpec.KIND_CLASSIC, classicStyle)
            VisualizerSettings.Mode.FLOW.name -> {
                if (presets.isEmpty()) return@LaunchedEffect
                if (flowParts.size < 3) {
                    flowParts = listOf(presets.getOrNull(index)?.id ?: presets.random().id, presets.random().id, presets.random().id)
                }
                val refs = flowParts.map { id -> presets.firstOrNull { it.id == id } ?: presets.random() }
                val texts = refs.map { library.read(it) ?: "" }
                v.loadFlow(0, texts[0], texts[1], texts[2])
            }
            else -> {
                val ref = presets.getOrNull(index) ?: return@LaunchedEffect
                val text = library.read(ref) ?: return@LaunchedEffect
                android.util.Log.i("VisualizerScreen", "loading preset '${ref.name}' (${text.length} chars)")
                v.setLayerKind(0, LayerSpec.KIND_PRESET, 0)
                v.loadPreset(ref.name, text) { w -> android.util.Log.w("VisualizerScreen", "${ref.name}: $w") }
            }
        }
    }

    // classic styles take their colours from the app theme
    val themePrimary = MaterialTheme.colorScheme.primary
    val themeTertiary = MaterialTheme.colorScheme.tertiary
    LaunchedEffect(glView, themePrimary, themeTertiary) {
        glView?.setPalette(themePrimary.toArgb(), themeTertiary.toArgb())
    }

    // push the layer stack to the engine (only reloading presets that changed)
    LaunchedEffect(extraLayers, glView) {
        val v = glView ?: return@LaunchedEffect
        v.setLayerCount(1 + extraLayers.size)
        v.clearVideosFrom(extraLayers.size + 1)
        loadedLayerIds.keys.retainAll((1..extraLayers.size).toSet())
        extraLayers.forEachIndexed { i, l ->
            val layer = i + 1
            v.setLayerParams(layer, l.blend, l.opacity, l.band, l.bandAmount)
            v.setLayerFx(layer, l.mapping)
            val key = "${l.kind}:${l.presetId}:${l.style}"
            val prevKey = loadedLayerIds[layer]
            if (prevKey != key) {
                if (prevKey?.startsWith("${LayerSpec.KIND_VIDEO}:") == true && l.kind != LayerSpec.KIND_VIDEO) v.setVideo(layer, null)
                when (l.kind) {
                    LayerSpec.KIND_CLASSIC -> v.setLayerKind(layer, LayerSpec.KIND_CLASSIC, l.style)
                    LayerSpec.KIND_VIDEO -> v.setVideo(layer, VideoLibrary.uriFor(context, l.presetId))
                    else -> {
                        val ref = presets.firstOrNull { it.id == l.presetId } ?: return@forEachIndexed
                        val text = library.read(ref) ?: return@forEachIndexed
                        v.setLayerKind(layer, LayerSpec.KIND_PRESET, 0)
                        v.loadPresetLayer(layer, ref.name, text)
                    }
                }
                loadedLayerIds[layer] = key
            }
        }
    }

    // import a video loop as a new layer
    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val spec = VideoLibrary.import(context, uri)
            if (spec == null) Toast.makeText(context, "Couldn't import that video", Toast.LENGTH_SHORT).show()
            else extraLayers = (extraLayers + spec).take(MAX_LAYERS - 1)
        }
    }

    // a song with a saved scene brings its layers back (and holds the base preset)
    LaunchedEffect(song?.id, presets.size, autoScenes, autoVideos, rerollToken, descriptorsReady) {
        val id = song?.id ?: return@LaunchedEffect
        if (presets.isEmpty()) return@LaunchedEffect
        val scene = sceneStore.load(id)
        hasSongScene = scene != null
        if (scene == null && autoScenes) {
            if (!descriptorsReady) return@LaunchedEffect
            val s = song ?: return@LaunchedEffect
            val reroll = rerollToken != handledReroll
            handledReroll = rerollToken
            val stored = autoStore.load(id)
            val auto = if (stored != null && stored.final && !reroll) {
                stored.upgraded().also { if (it !== stored) autoStore.save(id, it) }
            } else {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching {
                        val req = ImageRequest.Builder(context).data(s.artworkUri).size(128).allowHardware(false).build()
                        (coil.Coil.imageLoader(context).execute(req).drawable as? BitmapDrawable)?.bitmap
                    }.getOrNull()
                }
                val (hues, artSat) = withContext(Dispatchers.Default) { SceneSeeder.artColours(bmp) }
                val input = SeedInput(id, s.title, s.artist, s.album, s.genre, s.duration / 1000f, SongStructure.map.value, hues, artSat)
                val seed = (stored?.seed ?: 0) + if (reroll) 1 else 0
                val videos = if (autoVideos) VideoDescriptors.all(context) else emptyList()
                val t0 = System.currentTimeMillis()
                withContext(Dispatchers.Default) {
                    SceneSeeder.generate(input, seed, presets, descriptors, videos, SceneSeeder.Options(allowVideos = autoVideos))
                }?.also { a ->
                    android.util.Log.i("SceneSeeder", "generated in ${System.currentTimeMillis() - t0} ms (seed ${a.seed}, final=${a.final})")
                    if (a.final || reroll) autoStore.save(id, a)
                }
            }
            if (auto != null) {
                android.util.Log.i("SceneSeeder", "${s.title}: ${auto.why}")
                autoScene = auto
                val base = presets.indexOfFirst { it.id == auto.scene.basePresetId }
                if (base >= 0 && base != index) load(base)
                baseMap = auto.scene.baseMap
                extraLayers = auto.scene.layers.filter { l ->
                    when (l.kind) {
                        LayerSpec.KIND_CLASSIC -> true
                        LayerSpec.KIND_VIDEO -> VideoLibrary.fileFor(context, l.presetId).exists()
                        else -> presets.any { it.id == l.presetId }
                    }
                }
                locked = false
                sceneActive = true
                return@LaunchedEffect
            }
        }
        autoScene = null
        if (scene != null) {
            val base = presets.indexOfFirst { it.id == scene.basePresetId }
            if (base >= 0 && base != index) load(base)
            baseMap = scene.baseMap
            extraLayers = scene.layers.filter { l ->
                when (l.kind) {
                    LayerSpec.KIND_CLASSIC -> true
                    LayerSpec.KIND_VIDEO -> VideoLibrary.fileFor(context, l.presetId).exists()
                    else -> presets.any { it.id == l.presetId }
                }
            }
            locked = true
            sceneActive = true
        } else if (sceneActive) {
            extraLayers = emptyList()
            baseMap = LayerMapping()
            locked = false
            sceneActive = false
        }
    }

    // layer director: show each extra layer according to its entry rule
    var livePhrases by remember { mutableIntStateOf(0) }
    LaunchedEffect(song?.id) {
        livePhrases = 0
        SongStructure.events.collect { if (it is MusicEvent.Phrase) livePhrases++ }
    }
    LaunchedEffect(extraLayers, glView, song?.id) {
        val v = glView ?: return@LaunchedEffect
        val shown = BooleanArray(MAX_LAYERS) { true }
        val stats = FloatArray(8)
        var first = true
        while (true) {
            val map = SongStructure.map.value
            val pos = musicViewModel.currentPositionMs() / 1000f
            val phraseIdx = if (map != null && map.phrases.isNotEmpty()) map.phrases.count { it <= pos } - 1 else livePhrases
            val kind = map?.sections?.firstOrNull { pos >= it.start && pos < it.end }?.kind ?: run {
                // no map yet: approximate drops from sustained bass energy
                NativeVisualizer.nativeStats(handle, stats)
                if (stats[3] > 1.25f) "drop" else "section"
            }
            extraLayers.forEachIndexed { i, l ->
                val vis = when (l.entry) {
                    LayerSpec.ENTRY_AFTER_PHRASES -> phraseIdx >= l.entryPhrases
                    LayerSpec.ENTRY_DROPS -> kind == "drop"
                    LayerSpec.ENTRY_BUILDS -> kind == "build"
                    LayerSpec.ENTRY_BREAKS -> kind == "break"
                    LayerSpec.ENTRY_BOOKEND -> bookendVisible(map, pos, durationMs / 1000f)
                    else -> true
                }
                if (first || shown[i + 1] != vis) {
                    v.setLayerVisible(i + 1, vis)
                    shown[i + 1] = vis
                }
            }
            first = false
            delay(150)
        }
    }

    // learn the song's structure while the visualizer is open
    SongStructure.Track(musicViewModel)
    val songMap by SongStructure.map.collectAsState()
    // base layer mapping and the tempo clock for synced mappings
    LaunchedEffect(baseMap, glView, extraLayers.size) { glView?.setLayerFx(0, baseMap) }
    LaunchedEffect(songMap, glView) { songMap?.bpm?.let { glView?.setTempo(it) } }
    LaunchedEffect(songMap) {
        val a = autoScene ?: return@LaunchedEffect
        val s = song ?: return@LaunchedEffect
        val m = songMap ?: return@LaunchedEffect
        if (a.final) return@LaunchedEffect
        val bmp = withContext(Dispatchers.IO) {
            runCatching {
                val req = ImageRequest.Builder(context).data(s.artworkUri).size(128).allowHardware(false).build()
                (coil.Coil.imageLoader(context).execute(req).drawable as? BitmapDrawable)?.bitmap
            }.getOrNull()
        }
        val (hues, artSat) = withContext(Dispatchers.Default) { SceneSeeder.artColours(bmp) }
        val videos = if (autoVideos) VideoDescriptors.all(context) else emptyList()
        withContext(Dispatchers.Default) {
            SceneSeeder.generate(SeedInput(s.id, s.title, s.artist, s.album, s.genre, s.duration / 1000f, m, hues, artSat), a.seed, presets, descriptors, videos, SceneSeeder.Options(allowVideos = autoVideos))
        }?.let { autoStore.save(s.id, it) }
    }
    val changeMode by settings.changeMode.collectAsState()
    val phrasesPerChange by settings.phrasesPerChange.collectAsState()

    // auto-change: on a timer, every N phrases, or on section changes
    LaunchedEffect(presetChangeToken, locked, cycleSeconds, changeMode, phrasesPerChange, songMap, song?.id) {
        if (locked) return@LaunchedEffect
        when (changeMode) {
            VisualizerSettings.ChangeMode.TIMER.name -> {
                if (cycleSeconds > 0) {
                    delay(cycleSeconds * 1000L)
                    next()
                }
            }
            else -> {
                val bySection = changeMode == VisualizerSettings.ChangeMode.SECTION.name
                val map = songMap
                // safety net so a preset never sticks forever (e.g. ambient tracks with no detectable phrases)
                val maxWaitMs = 120_000L
                val started = System.currentTimeMillis()
                if (map != null) {
                    // song analysed before: fire exactly on its phrase / section boundaries
                    val bounds = if (bySection) map.sections.drop(1).map { it.start }.toFloatArray()
                    else map.phrases.filterIndexed { i, _ -> i % phrasesPerChange.coerceAtLeast(1) == 0 }.toFloatArray()
                    var last = musicViewModel.currentPositionMs() / 1000f
                    while (System.currentTimeMillis() - started < maxWaitMs) {
                        delay(40)
                        val pos = musicViewModel.currentPositionMs() / 1000f
                        if (pos < last - 1f) last = pos // seek backwards
                        if (bounds.any { it > last && it <= pos } && System.currentTimeMillis() - started > 4000) {
                            next()
                            return@LaunchedEffect
                        }
                        last = pos
                    }
                    next()
                } else {
                    // first listen: live phrase counter / change detector
                    var phrases = 0
                    kotlinx.coroutines.withTimeoutOrNull(maxWaitMs) {
                        SongStructure.events.first { e ->
                            val fire = when (e) {
                                is MusicEvent.Phrase -> !bySection && ++phrases >= phrasesPerChange
                                is MusicEvent.Change -> bySection && e.strength > 0.5f
                                else -> false
                            }
                            fire && System.currentTimeMillis() - started > 4000
                        }
                    }
                    next()
                }
            }
        }
    }

    // auto-hide controls
    LaunchedEffect(controlsVisible, interaction) {
        if (controlsVisible && !showSheet && !showLayers) {
            delay(3500)
            controlsVisible = false
        }
    }

    // album art -> native texture (used by presets that sample user textures)
    LaunchedEffect(song?.artworkUri, glView) {
        val uri = song?.artworkUri ?: return@LaunchedEffect
        val v = glView ?: return@LaunchedEffect
        val bmp = withContext(Dispatchers.IO) {
            runCatching {
                val req = ImageRequest.Builder(context).data(uri).size(512).allowHardware(false).build()
                (coil.Coil.imageLoader(context).execute(req).drawable as? BitmapDrawable)?.bitmap
            }.getOrNull()
        }
        v.setAlbumArt(bmp?.let { if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, false) })
    }

    val bands = rememberAudioBands(enabled = showArt, isPlaying = isPlaying)
    BackHandler(onBack = onBack)

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx -> VisualizerGLView(ctx, handle).also { glView = it } },
            modifier = Modifier.fillMaxSize()
        )

        // gesture layer
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(presets) {
                    detectTapGestures(
                        onTap = {
                            controlsVisible = !controlsVisible
                            interaction++
                        },
                        onDoubleTap = { next(random = true) }
                    )
                }
                .pointerInput(presets) {
                    var dx = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { dx = 0f },
                        onDragEnd = {
                            if (dx < -120f) next(random = false) else if (dx > 120f) prev()
                        },
                        onHorizontalDrag = { _, d -> dx += d }
                    )
                }
        )

        if (showArt && song?.artworkUri != null) {
            Box(Modifier.align(Alignment.Center).size(220.dp)) {
                AudioAura(bands, color = Color.White.copy(alpha = 0.8f), intensity = 0.8f, modifier = Modifier.fillMaxSize())
                AsyncImage(
                    model = song?.artworkUri,
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxSize()
                        .audioPulse(bands, 1f)
                        .clip(RoundedCornerShape(28.dp))
                )
            }
        }

        if (showProgress && !controlsVisible) {
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .height(3.dp)
                    .background(Color.White.copy(alpha = 0.18f))
            ) {
                Box(Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).height(3.dp).background(MaterialTheme.colorScheme.primary))
            }
        }

        AnimatedVisibility(controlsVisible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                // top bar
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.6f), Color.Transparent)))
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) { Icon(MaterialSymbolIcon("arrow_back"), "Back", tint = Color.White, modifier = Modifier.size(24.dp)) }
                    Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                        Text(
                            when (mode) {
                                VisualizerSettings.Mode.CLASSIC.name -> "Classic · ${VisualizerSettings.CLASSIC_STYLES.getOrElse(classicStyle) { "" }}"
                                VisualizerSettings.Mode.FLOW.name -> "Flow · " + flowParts.mapNotNull { id -> presets.firstOrNull { it.id == id }?.name?.take(22) }.joinToString(" × ")
                                else -> presets.getOrNull(index)?.name ?: "Loading…"
                            },
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "${if (index >= 0) index + 1 else 0} / ${presets.size}" + (if (locked) " · locked" else "") + (if (autoScene != null) " · auto" else ""),
                            color = Color.White.copy(alpha = 0.7f),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    IconButton(onClick = { locked = !locked; interaction++ }) {
                        Icon(MaterialSymbolIcon(if (locked) "lock" else "lock_open", filled = locked), "Lock preset", modifier = Modifier.size(24.dp), tint = Color.White)
                    }
                    IconButton(onClick = { settings.setShuffle(!shuffle); interaction++ }) {
                        Icon(MaterialSymbolIcon("shuffle", filled = shuffle), "Shuffle", tint = if (shuffle) MaterialTheme.colorScheme.primary else Color.White, modifier = Modifier.size(24.dp))
                    }
                    IconButton(onClick = { showLayers = true; interaction++ }) {
                        Icon(MaterialSymbolIcon("layers", filled = extraLayers.isNotEmpty()), "Layers", modifier = Modifier.size(24.dp), tint = if (extraLayers.isNotEmpty()) MaterialTheme.colorScheme.primary else Color.White)
                    }
                    IconButton(onClick = { showSheet = true }) { Icon(MaterialSymbolIcon("tune"), "Visualizer settings", tint = Color.White, modifier = Modifier.size(24.dp)) }
                }

                // bottom bar
                Column(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.65f))))
                        .navigationBarsPadding()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    song?.let {
                        Text(it.title, color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(it.artist, color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(8.dp))
                    }
                    if (showProgress) {
                        // the player's own progress bar, honouring the user's chosen style / thumb / seeking prefs
                        val appSettings = remember { chromahub.rhythm.app.shared.data.model.AppSettings.getInstance(context) }
                        val styleName by appSettings.playerProgressStyle.collectAsState()
                        val thumbName by appSettings.playerProgressThumbStyle.collectAsState()
                        val thumbRotate by appSettings.playerProgressThumbRotate.collectAsState()
                        val enhancedSeeking by appSettings.enhancedSeekingEnabled.collectAsState()
                        val ps = runCatching { ProgressStyle.valueOf(styleName) }.getOrDefault(ProgressStyle.NORMAL)
                        val ts = ThumbStyle.fromStorage(thumbName)
                        var scrub by remember { mutableStateOf<Float?>(null) }
                        val canSeek = durationMs > 0L
                        StyledProgressBar(
                            progress = scrub ?: progress.coerceIn(0f, 1f),
                            style = ps,
                            modifier = Modifier.fillMaxWidth(0.9f),
                            progressColor = MaterialTheme.colorScheme.primary,
                            trackColor = Color.White.copy(alpha = 0.22f),
                            height = when (ps) { ProgressStyle.THIN -> 2.dp; ProgressStyle.THICK -> 12.dp; else -> 8.dp },
                            isPlaying = isPlaying,
                            showThumb = ts != ThumbStyle.NONE,
                            thumbStyle = ts,
                            thumbSize = 18.dp,
                            rotateThumbWhenPlaying = thumbRotate,
                            waveAmplitudeWhenPlaying = 3.dp,
                            waveLength = 60.dp,
                            enabled = canSeek,
                            onSeek = {
                                interaction++
                                if (!canSeek) return@StyledProgressBar
                                if (enhancedSeeking) scrub = it else musicViewModel.seekTo(it)
                            },
                            onSeekFinished = {
                                scrub?.let { musicViewModel.seekTo(it) }
                                scrub = null
                            }
                        )
                        Row(Modifier.fillMaxWidth(0.9f).padding(top = 4.dp)) {
                            fun fmt(ms: Long) = "%d:%02d".format(ms / 60000, (ms / 1000) % 60)
                            Text(fmt(((scrub ?: progress) * durationMs).toLong()), color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.labelMedium)
                            Spacer(Modifier.weight(1f))
                            Text(fmt(durationMs), color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.labelMedium)
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                    // presets
                    Row(
                        Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.12f)).padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { prev(); interaction++ }) { Icon(MaterialSymbolIcon("chevron_left"), "Previous preset", tint = Color.White, modifier = Modifier.size(24.dp)) }
                        Text("Preset", color = Color.White, style = MaterialTheme.typography.labelLarge)
                        IconButton(onClick = { next(random = false); interaction++ }) { Icon(MaterialSymbolIcon("chevron_right"), "Next preset", tint = Color.White, modifier = Modifier.size(24.dp)) }
                    }
                    Spacer(Modifier.height(10.dp))
                    // songs
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                        RoundButton("skip_previous", "Previous song") { musicViewModel.skipToPrevious(); interaction++ }
                        RoundButton(if (isPlaying) "pause" else "play_arrow", "Play or pause", big = true) { musicViewModel.togglePlayPause(); interaction++ }
                        RoundButton("skip_next", "Next song") { musicViewModel.skipToNext(); interaction++ }
                    }
                }
            }
        }
    }

    if (showPixabay) {
        PixabaySheet(
            onPicked = { spec ->
                extraLayers = (extraLayers + spec).take(MAX_LAYERS - 1)
                showPixabay = false
            },
            onDismiss = { showPixabay = false }
        )
    }

    if (showLayers) {
        LayersSheet(
            handle = handle,
            baseName = presets.getOrNull(index)?.name ?: "—",
            layers = extraLayers,
            presets = presets,
            songTitle = song?.title,
            hasSongScene = hasSongScene,
            onLayersChange = { extraLayers = it.take(MAX_LAYERS - 1) },
            onAddVideo = { pickVideo.launch(arrayOf("video/*")) },
            onBrowsePixabay = { showPixabay = true },
            onSaveScene = {
                val s = song ?: return@LayersSheet
                val base = presets.getOrNull(index) ?: return@LayersSheet
                scope.launch {
                    sceneStore.save(s.id, Scene(base.id, base.name, extraLayers, baseMap))
                    autoScene = null
                    hasSongScene = true
                    sceneActive = true
                    locked = true
                    Toast.makeText(context, "Scene saved for \"${s.title}\"", Toast.LENGTH_SHORT).show()
                }
            },
            onDeleteScene = {
                val s = song ?: return@LayersSheet
                scope.launch {
                    sceneStore.delete(s.id)
                    hasSongScene = false
                    sceneActive = false
                    locked = false
                }
            },
            onDismiss = { showLayers = false; interaction++ },
            autoWhy = autoScene?.why?.takeIf { !hasSongScene },
            onReroll = { rerollToken++ },
            baseMap = baseMap,
            onBaseMapChange = { baseMap = it },
        )
    }

    if (showSheet) {
        VisualizerSettingsSheet(
            settings = settings,
            library = library,
            presets = presets,
            currentIndex = index,
            onPick = { load(it) },
            onPresetsChanged = { scope.launch { presets = library.list() } },
            onDismiss = { showSheet = false; interaction++ }
        )
    }
}

@Composable
private fun RoundButton(icon: String, desc: String, big: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier
            .size(if (big) 64.dp else 48.dp)
            .clip(CircleShape)
            .background(if (big) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.15f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            MaterialSymbolIcon(icon, filled = true),
            desc,
            tint = if (big) MaterialTheme.colorScheme.onPrimary else Color.White,
            size = if (big) 32.dp else 24.dp
        )
    }
}

@Composable
private fun VisualizerSettingsSheet(
    settings: VisualizerSettings,
    library: PresetLibrary,
    presets: List<PresetRef>,
    currentIndex: Int,
    onPick: (Int) -> Unit,
    onPresetsChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberVizSheetState()
    val quality by settings.quality.collectAsState()
    val fps by settings.fpsCap.collectAsState()
    val cycle by settings.cycleSeconds.collectAsState()
    val showArt by settings.showArtOverlay.collectAsState()
    val showProgressSetting by settings.showProgress.collectAsState()
    val autoScenesSetting by settings.autoScenes.collectAsState()
    val autoVideosSetting by settings.autoVideos.collectAsState()
    val vizChromaticSetting by settings.visualizerChromatic.collectAsState()
    val changeMode by settings.changeMode.collectAsState()
    val phrasesPerChange by settings.phrasesPerChange.collectAsState()
    val vizMode by settings.mode.collectAsState()
    val vizClassicStyle by settings.classicStyle.collectAsState()
    var query by remember { mutableStateOf("") }
    var showPacks by remember { mutableStateOf(false) }
    if (showPacks) {
        PresetPacksSheet(onDismiss = { showPacks = false }, onPresetsChanged = onPresetsChanged)
    }

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            val n = library.importUris(uris)
            Toast.makeText(context, "Imported $n preset(s)", Toast.LENGTH_SHORT).show()
            onPresetsChanged()
        }
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            Toast.makeText(context, "Importing presets…", Toast.LENGTH_SHORT).show()
            val n = library.importTree(uri)
            Toast.makeText(context, "Imported $n preset(s)", Toast.LENGTH_SHORT).show()
            onPresetsChanged()
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text("Visualizer", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(12.dp))

            Text("Visualizer type", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    VisualizerSettings.Mode.MILKDROP to "MilkDrop",
                    VisualizerSettings.Mode.FLOW to "Flow",
                    VisualizerSettings.Mode.CLASSIC to "Classic",
                ).forEach { (m, l) ->
                    FilterChip(selected = vizMode == m.name, onClick = { settings.setMode(m) }, label = { Text(l) })
                }
            }
            Text(
                when (vizMode) {
                    VisualizerSettings.Mode.FLOW.name -> "Mixes motion, waves and colours from different presets; each change swaps one ingredient."
                    VisualizerSettings.Mode.CLASSIC.name -> "Lightweight spectrum, scope and ambient styles in your theme colours."
                    else -> "Full MilkDrop presets."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (vizMode == VisualizerSettings.Mode.CLASSIC.name) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    VisualizerSettings.CLASSIC_STYLES.forEachIndexed { i, n ->
                        FilterChip(selected = vizClassicStyle == i, onClick = { settings.setClassicStyle(i) }, label = { Text(n) })
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("Quality", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(512 to "Battery", 768 to "Balanced", 1024 to "High", 1536 to "Ultra").forEach { (v, l) ->
                    FilterChip(selected = quality == v, onClick = { settings.setQuality(v) }, label = { Text(l) })
                }
            }
            Text("Frame rate", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(30, 60, 90, 120).forEach { v ->
                    FilterChip(selected = fps == v, onClick = { settings.setFpsCap(v) }, label = { Text("$v fps") })
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("Change presets", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    VisualizerSettings.ChangeMode.PHRASE to "On phrases",
                    VisualizerSettings.ChangeMode.SECTION to "On sections",
                    VisualizerSettings.ChangeMode.TIMER to "Timer",
                ).forEach { (m, l) ->
                    FilterChip(selected = changeMode == m.name, onClick = { settings.setChangeMode(m) }, label = { Text(l) })
                }
            }
            when (changeMode) {
                VisualizerSettings.ChangeMode.TIMER.name -> {
                    Text(if (cycle == 0) "Auto-change: off" else "Every ${cycle}s", style = MaterialTheme.typography.bodySmall)
                    VizSlider(
                        value = cycle.toFloat(),
                        onValueChange = { settings.setCycleSeconds((it / 5).toInt() * 5) },
                        range = 0f..120f
                    )
                }
                VisualizerSettings.ChangeMode.PHRASE.name -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1 to "Every phrase", 2 to "Every 2", 4 to "Every 4").forEach { (n, l) ->
                        FilterChip(selected = phrasesPerChange == n, onClick = { settings.setPhrasesPerChange(n) }, label = { Text(l) })
                    }
                }
                else -> Text("Changes when the song moves into a new section (verse, build, drop…).", style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "Phrase timing is learned while you listen; songs heard once switch exactly on their boundaries.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Album art overlay", Modifier.weight(1f))
                Switch(checked = showArt, onCheckedChange = { settings.setShowArtOverlay(it) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Chromatic aberration")
                    Text("Colour channels jitter with bass / mids / treble", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = vizChromaticSetting, onCheckedChange = { settings.setVisualizerChromatic(it) })
            }
            if (hasParallaxSensor(LocalContext.current)) {
                val parallaxSetting by settings.visualizerParallax.collectAsState()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Motion parallax")
                        Text("Tilting the phone shifts the layers for a sense of depth", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = parallaxSetting, onCheckedChange = { settings.setVisualizerParallax(it) })
                }
            }
            if (vizChromaticSetting) {
                val uiStrength by settings.uiChromaStrength.collectAsState()
                val vizStrength by settings.vizChromaStrength.collectAsState()
                Text("App UI ${(uiStrength * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                VizSlider(value = uiStrength, onValueChange = { settings.setUiChromaStrength(it) })
                Text("Visualizer ${(vizStrength * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                VizSlider(value = vizStrength, onValueChange = { settings.setVizChromaStrength(it) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Auto scenes")
                    Text("Builds a scene for every song from its sound, structure and cover art", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = autoScenesSetting, onCheckedChange = { settings.setAutoScenes(it) })
            }
            if (autoScenesSetting) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Use video clips in auto scenes", Modifier.weight(1f))
                Switch(checked = autoVideosSetting, onCheckedChange = { settings.setAutoVideos(it) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Progress bar", Modifier.weight(1f))
                Switch(checked = showProgressSetting, onCheckedChange = { settings.setShowProgress(it) })
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pickFiles.launch(arrayOf("*/*")) }) { Text("Import .milk / .zip") }
                OutlinedButton(onClick = { pickFolder.launch(null) }) { Text("Import folder") }
            }
            Spacer(Modifier.height(8.dp))
            FilledTonalButton(onClick = { showPacks = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(MaterialSymbolIcon("cloud_download"), null, modifier = Modifier.size(18.dp), size = 18.dp)
                Spacer(Modifier.width(8.dp))
                Text("Get more presets (packs)")
            }
            Spacer(Modifier.height(12.dp))
            HorizontalDivider()
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                singleLine = true,
                placeholder = { Text("Search ${presets.size} presets") }
            )
            val filtered = remember(query, presets) {
                presets.withIndex().filter { query.isBlank() || it.value.name.contains(query, ignoreCase = true) }
            }
            val listState = rememberLazyListState(initialFirstVisibleItemIndex = filtered.indexOfFirst { it.index == currentIndex }.coerceAtLeast(0))
            LazyColumn(Modifier.fillMaxWidth().height(320.dp), state = listState) {
                items(filtered, key = { it.value.id }) { (i, p) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (i == currentIndex) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                            .clickable { onPick(i) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(MaterialSymbolIcon(if (p.builtIn) "auto_awesome" else "folder"), null, modifier = Modifier.size(18.dp), size = 18.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(p.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!p.builtIn) {
                            IconButton(onClick = {
                                scope.launch {
                                    library.delete(p)
                                    onPresetsChanged()
                                }
                            }) { Icon(MaterialSymbolIcon("delete"), "Delete", modifier = Modifier.size(18.dp), size = 18.dp) }
                        }
                    }
                }
            }
        }
    }
}


/**
 * "Intro & finale": on through the intro and the first chorus (until the first drop ends), off for
 * the middle, back from the build into the final drop and for the last three phrases. Without an
 * analysis yet: the first 30% and the last 20% of the song.
 */
internal fun bookendVisible(map: SongMap?, pos: Float, durationS: Float): Boolean {
    if (map == null || map.sections.isEmpty()) {
        val d = if (durationS > 1f) durationS else return true
        return pos < d * 0.3f || pos > d * 0.8f
    }
    val drops = map.sections.filter { it.kind == "drop" }
    val introEnd = drops.firstOrNull()?.end ?: (map.duration * 0.3f)
    if (pos < introEnd) return true
    val lastDrop = drops.lastOrNull()
    if (lastDrop != null && lastDrop.start > introEnd) {
        // come back with the build that leads into the last drop, if there is one
        val build = map.sections.lastOrNull { it.kind == "build" && it.end <= lastDrop.start + 1f && it.end >= lastDrop.start - 2f }
        if (pos >= (build?.start ?: lastDrop.start)) return true
    }
    val tail = if (map.phrases.size > 3) map.phrases[map.phrases.size - 3] else map.duration * 0.85f
    return pos >= tail
}
