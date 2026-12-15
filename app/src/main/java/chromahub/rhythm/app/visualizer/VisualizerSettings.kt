/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Visualizer preferences (kept separate from AppSettings to stay self-contained). */
class VisualizerSettings private constructor(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("visualizer_settings", Context.MODE_PRIVATE)

    enum class ArtworkStyle { PULSE, AURA, BOTH }

    private fun bool(key: String, def: Boolean) = MutableStateFlow(prefs.getBoolean(key, def))
    private fun int(key: String, def: Int) = MutableStateFlow(prefs.getInt(key, def))
    private fun float(key: String, def: Float) = MutableStateFlow(prefs.getFloat(key, def))
    private fun str(key: String, def: String) = MutableStateFlow(prefs.getString(key, def) ?: def)

    private val _reactiveArtwork = bool(K_REACTIVE, true)
    val reactiveArtwork: StateFlow<Boolean> = _reactiveArtwork.asStateFlow()
    fun setReactiveArtwork(v: Boolean) = put(_reactiveArtwork, v) { putBoolean(K_REACTIVE, v) }

    private val _artworkStyle = str(K_STYLE, ArtworkStyle.BOTH.name)
    val artworkStyle: StateFlow<String> = _artworkStyle.asStateFlow()
    fun setArtworkStyle(v: ArtworkStyle) = put(_artworkStyle, v.name) { putString(K_STYLE, v.name) }

    private val _intensity = float(K_INTENSITY, 0.7f)
    val intensity: StateFlow<Float> = _intensity.asStateFlow()
    fun setIntensity(v: Float) = put(_intensity, v.coerceIn(0f, 1f)) { putFloat(K_INTENSITY, v.coerceIn(0f, 1f)) }

    /** Longest edge of the internal feedback texture (performance vs. detail). */
    private val _quality = int(K_QUALITY, 1024)
    val quality: StateFlow<Int> = _quality.asStateFlow()
    fun setQuality(v: Int) = put(_quality, v) { putInt(K_QUALITY, v) }

    private val _fpsCap = int(K_FPS, 60)
    val fpsCap: StateFlow<Int> = _fpsCap.asStateFlow()
    fun setFpsCap(v: Int) = put(_fpsCap, v) { putInt(K_FPS, v) }

    /** Seconds between automatic preset changes; 0 = never. */
    private val _cycleSeconds = int(K_CYCLE, 30)
    val cycleSeconds: StateFlow<Int> = _cycleSeconds.asStateFlow()
    fun setCycleSeconds(v: Int) = put(_cycleSeconds, v) { putInt(K_CYCLE, v) }

    private val _shuffle = bool(K_SHUFFLE, true)
    val shuffle: StateFlow<Boolean> = _shuffle.asStateFlow()
    fun setShuffle(v: Boolean) = put(_shuffle, v) { putBoolean(K_SHUFFLE, v) }

    private val _showArtOverlay = bool(K_ART_OVERLAY, false)
    val showArtOverlay: StateFlow<Boolean> = _showArtOverlay.asStateFlow()
    fun setShowArtOverlay(v: Boolean) = put(_showArtOverlay, v) { putBoolean(K_ART_OVERLAY, v) }

    /** Audio-reactive chromatic aberration over the whole player UI (Android 13+). */
    private val _playerChromatic = bool(K_CHROMA, false)
    val playerChromatic: StateFlow<Boolean> = _playerChromatic.asStateFlow()
    fun setPlayerChromatic(v: Boolean) = put(_playerChromatic, v) { putBoolean(K_CHROMA, v) }

    /** Chromatic aberration over the fullscreen visualizer too (rendered in the native mixer). */
    private val _visualizerChromatic = bool(K_VIZ_CHROMA, true)
    val visualizerChromatic: StateFlow<Boolean> = _visualizerChromatic.asStateFlow()
    fun setVisualizerChromatic(v: Boolean) = put(_visualizerChromatic, v) { putBoolean(K_VIZ_CHROMA, v) }

    /** Motion parallax: tilting the phone shifts the visualizer layers, deeper layers less. */
    private val _visualizerParallax = bool(K_VIZ_PARALLAX, false)
    val visualizerParallax: StateFlow<Boolean> = _visualizerParallax.asStateFlow()
    fun setVisualizerParallax(v: Boolean) = put(_visualizerParallax, v) { putBoolean(K_VIZ_PARALLAX, v) }

    /** Thin always-visible progress line + seek bar in the visualizer controls. */
    private val _showProgress = bool(K_PROGRESS, true)
    val showProgress: StateFlow<Boolean> = _showProgress.asStateFlow()
    fun setShowProgress(v: Boolean) = put(_showProgress, v) { putBoolean(K_PROGRESS, v) }

    private val _chromaticIntensity = float(K_CHROMA_INT, 0.5f * CHROMA_MAX_UI)
    val chromaticIntensity: StateFlow<Float> = _chromaticIntensity.asStateFlow()
    fun setChromaticIntensity(v: Float) = put(_chromaticIntensity, v.coerceIn(0f, 1.5f)) { putFloat(K_CHROMA_INT, v.coerceIn(0f, 1.5f)) }

    /** How auto-change is timed: TIMER (every N seconds), PHRASE (every N 4-bar phrases), SECTION (on song section changes). */
    enum class ChangeMode { TIMER, PHRASE, SECTION }

    private val _changeMode = str(K_CHANGE_MODE, ChangeMode.PHRASE.name)
    val changeMode: StateFlow<String> = _changeMode.asStateFlow()
    fun setChangeMode(v: ChangeMode) = put(_changeMode, v.name) { putString(K_CHANGE_MODE, v.name) }

    private val _phrasesPerChange = int(K_PHRASES, 2)
    val phrasesPerChange: StateFlow<Int> = _phrasesPerChange.asStateFlow()
    fun setPhrasesPerChange(v: Int) = put(_phrasesPerChange, v) { putInt(K_PHRASES, v) }

    /** Base visualizer type: MILKDROP presets, FLOW (remixed preset parts) or CLASSIC styles. */
    enum class Mode { MILKDROP, FLOW, CLASSIC }

    private val _mode = str(K_MODE, Mode.MILKDROP.name)
    val mode: StateFlow<String> = _mode.asStateFlow()
    fun setMode(v: Mode) = put(_mode, v.name) { putString(K_MODE, v.name) }

    private val _classicStyle = int(K_CLASSIC_STYLE, 0)
    val classicStyle: StateFlow<Int> = _classicStyle.asStateFlow()
    fun setClassicStyle(v: Int) = put(_classicStyle, v) { putInt(K_CLASSIC_STYLE, v) }

    /** Visualizer chromatic aberration strength (separate from the player effect), 0..2. */
    private val _vizChromaIntensity = float(K_VIZ_CHROMA_INT, 0.5f * CHROMA_MAX_VIZ)
    val vizChromaIntensity: StateFlow<Float> = _vizChromaIntensity.asStateFlow()
    fun setVizChromaIntensity(v: Float) = put(_vizChromaIntensity, v.coerceIn(0f, 2f)) { putFloat(K_VIZ_CHROMA_INT, v.coerceIn(0f, 2f)) }

    /**
     * One chromatic-aberration strength for the whole app (UI) and the visualizer, as a fraction
     * of the maximum (default 50%). The UI and visualizer intensities are derived from it.
     */
    private val _uiChromaStrength = float(K_CHROMA_STRENGTH_UI, prefs.getFloat(K_CHROMA_STRENGTH, 0.5f))
    val uiChromaStrength: StateFlow<Float> = _uiChromaStrength.asStateFlow()
    /** App UI strength (share of max); drives the RenderEffect intensity. */
    fun setUiChromaStrength(v: Float) {
        val f = v.coerceIn(0f, 1f)
        put(_uiChromaStrength, f) { putFloat(K_CHROMA_STRENGTH_UI, f) }
        setChromaticIntensity(f * CHROMA_MAX_UI)
    }

    private val _vizChromaStrength = float(K_CHROMA_STRENGTH_VIZ, prefs.getFloat(K_CHROMA_STRENGTH, 0.5f))
    val vizChromaStrength: StateFlow<Float> = _vizChromaStrength.asStateFlow()
    /** Visualizer strength (share of max); drives the native chromatic pass. */
    fun setVizChromaStrength(v: Float) {
        val f = v.coerceIn(0f, 1f)
        put(_vizChromaStrength, f) { putFloat(K_CHROMA_STRENGTH_VIZ, f) }
        setVizChromaIntensity(f * CHROMA_MAX_VIZ)
    }

    /** Touchless mode: songs without a saved scene get a generated one (see SceneSeeder). */
    private val _autoScenes = bool(K_AUTO_SCENES, true)
    val autoScenes: StateFlow<Boolean> = _autoScenes.asStateFlow()
    fun setAutoScenes(v: Boolean) = put(_autoScenes, v) { putBoolean(K_AUTO_SCENES, v) }

    /** Let generated scenes use imported video clips. */
    private val _autoVideos = bool(K_AUTO_VIDEOS, true)
    val autoVideos: StateFlow<Boolean> = _autoVideos.asStateFlow()
    fun setAutoVideos(v: Boolean) = put(_autoVideos, v) { putBoolean(K_AUTO_VIDEOS, v) }

    private val _lastPreset = str(K_LAST, "")
    val lastPreset: StateFlow<String> = _lastPreset.asStateFlow()
    fun setLastPreset(v: String) = put(_lastPreset, v) { putString(K_LAST, v) }

    private fun <T> put(flow: MutableStateFlow<T>, v: T, block: SharedPreferences.Editor.() -> Unit) {
        flow.value = v
        prefs.edit(action = block)
    }

    companion object {
        private const val K_REACTIVE = "reactive_artwork"
        private const val K_STYLE = "reactive_style"
        private const val K_INTENSITY = "reactive_intensity"
        private const val K_QUALITY = "quality"
        private const val K_FPS = "fps_cap"
        private const val K_CYCLE = "cycle_seconds"
        private const val K_SHUFFLE = "shuffle"
        private const val K_ART_OVERLAY = "art_overlay"
        private const val K_LAST = "last_preset"
        private const val K_AUTO_SCENES = "auto_scenes"
        private const val K_VIZ_CHROMA_INT = "visualizer_chromatic_intensity"
        private const val K_CHROMA_STRENGTH = "chromatic_strength"
        private const val K_CHROMA_STRENGTH_UI = "chromatic_strength_ui"
        private const val K_CHROMA_STRENGTH_VIZ = "chromatic_strength_viz"
        /** maximum UI (RenderEffect) and visualizer (native) intensities */
        const val CHROMA_MAX_UI = 1.5f
        const val CHROMA_MAX_VIZ = 2.0f
        private const val K_AUTO_VIDEOS = "auto_videos"
        private const val K_MODE = "mode"
        private const val K_CLASSIC_STYLE = "classic_style"

        /** Must match rhythm-viz render::classic::STYLE_NAMES. */
        val CLASSIC_STYLES = listOf(
            "Bars", "LED bars", "Scope", "Dual scope", "Radial", "Waterfall", "Meters", "Starfield", "Plasma", "Aurora",
            "Gullet", "Carcass", "Catacomb", "Reliquary", "Bound heart", "Chain hall", "Flesh engine", "Watcher", "Bleed", "Razor line",
        )
        /** Styles from here on are the dark, graphic set: the seeder only uses them for heavy music. */
        const val DARK_STYLES_FROM = 10

        /** dark styles from here on are flat overlays; the ones before are full raymarched scenes */
        const val DARK_OVERLAYS_FROM = 17
        private const val K_CHANGE_MODE = "change_mode"
        private const val K_PHRASES = "phrases_per_change"
        private const val K_CHROMA = "player_chromatic"
        private const val K_VIZ_CHROMA = "visualizer_chromatic"
        private const val K_VIZ_PARALLAX = "visualizer_parallax"
        private const val K_PROGRESS = "visualizer_progress"
        private const val K_CHROMA_INT = "player_chromatic_intensity"

        @Volatile private var instance: VisualizerSettings? = null
        fun get(context: Context): VisualizerSettings =
            instance ?: synchronized(this) { instance ?: VisualizerSettings(context).also { instance = it } }
    }
}
