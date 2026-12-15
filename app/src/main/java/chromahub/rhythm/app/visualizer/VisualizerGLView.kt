/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import java.util.concurrent.ConcurrentHashMap
import android.opengl.GLSurfaceView
import android.util.Log
import android.view.Choreographer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * GLSurfaceView hosting the native MilkDrop renderer. Frames are paced by
 * Choreographer so the visualizer can be capped below the display refresh
 * rate (120Hz panels would otherwise double the GPU/battery cost).
 */
@SuppressLint("ViewConstructor")
class VisualizerGLView(context: Context, private val handle: Long) : GLSurfaceView(context), Choreographer.FrameCallback {

    @Volatile var fpsCap: Int = 60
    @Volatile var onLog: ((String) -> Unit)? = null

    private var running = false

    /** Video layers: layer index -> decoder + texture bridge. */
    private inner class VideoSource(val layer: Int, val uri: Uri) {
        var st: SurfaceTexture? = null
        var surface: Surface? = null
        var player: MediaPlayer? = null
        @Volatile var frameReady = false
        val matrix = FloatArray(16)

        /** GL thread. */
        fun attach() {
            release()
            val tex = NativeVisualizer.nativeVideoTexture(handle, layer)
            if (tex == 0) return
            val t = SurfaceTexture(tex).apply { setOnFrameAvailableListener { frameReady = true } }
            st = t
            val sfc = Surface(t)
            surface = sfc
            player = runCatching {
                MediaPlayer().apply {
                    setDataSource(context, uri)
                    setSurface(sfc)
                    isLooping = true
                    setVolume(0f, 0f) // visuals only; the music comes from the player
                    setOnPreparedListener { if (running) it.start() }
                    prepareAsync()
                }
            }.onFailure { Log.w(TAG, "video layer $layer: ${it.message}") }.getOrNull()
        }

        /** GL thread: latch the newest decoded frame. */
        fun latch() {
            val t = st ?: return
            if (!frameReady) return
            frameReady = false
            runCatching {
                t.updateTexImage()
                t.getTransformMatrix(matrix)
                val p = player
                NativeVisualizer.nativeVideoFrame(handle, layer, matrix, p?.videoWidth ?: 16, p?.videoHeight ?: 9)
            }
        }

        fun pause() = runCatching { player?.takeIf { it.isPlaying }?.pause() }
        fun resume() = runCatching { player?.start() }

        fun release() {
            runCatching { player?.release() }
            player = null
            surface?.release()
            surface = null
            runCatching { st?.release() }
            st = null
        }
    }

    private val videos = ConcurrentHashMap<Int, VideoSource>()

    /** Play a looping, muted video on `layer` (null removes it). */
    fun setVideo(layer: Int, uri: Uri?) {
        queueEvent {
            videos.remove(layer)?.release()
            if (uri != null) {
                val v = VideoSource(layer, uri)
                videos[layer] = v
                v.attach()
            }
        }
    }

    /** Main thread, on screen exit (the GL thread may already be paused). */
    fun releaseVideos() {
        videos.values.forEach { it.release() }
        videos.clear()
    }

    fun clearVideosFrom(firstRemoved: Int) {
        queueEvent {
            videos.keys.filter { it >= firstRemoved }.forEach { videos.remove(it)?.release() }
        }
    }

    fun setLayerKind(layer: Int, kind: Int, style: Int) {
        queueEvent { NativeVisualizer.nativeSetLayerKind(handle, layer, kind, style) }
    }

    fun setPalette(c1: Int, c2: Int) {
        fun ch(c: Int, s: Int) = ((c shr s) and 0xFF) / 255f
        queueEvent { NativeVisualizer.nativeSetPalette(handle, ch(c1, 16), ch(c1, 8), ch(c1, 0), ch(c2, 16), ch(c2, 8), ch(c2, 0)) }
    }

    fun loadFlow(layer: Int, motion: String, waves: String, colors: String) {
        queueEvent { NativeVisualizer.nativeLoadFlowLayer(handle, layer, motion, waves, colors) }
    }
    private var lastRequestNs = 0L
    private var lastFrameNs = 0L
    private var frames = 0

    private val renderer = object : Renderer {
        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            Log.i(TAG, "surface created")
            if (!NativeVisualizer.nativeSurfaceCreated(handle)) {
                Log.e(TAG, "native surface init failed: ${NativeVisualizer.nativeDrainLog(handle)}")
            }
            // the old context's video textures are gone: rebuild the decoders' targets
            videos.values.forEach { it.attach() }
            lastFrameNs = 0L
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            Log.i(TAG, "surface changed ${width}x$height")
            NativeVisualizer.nativeSurfaceChanged(handle, width, height)
        }

        private var sentEcho = 0f
        private var sentReverb = 0f

        override fun onDrawFrame(gl: GL10?) {
            val now = System.nanoTime()
            val dt = if (lastFrameNs == 0L) 1f / 60f else ((now - lastFrameNs) / 1e9f).coerceIn(0.001f, 0.25f)
            lastFrameNs = now
            videos.values.forEach { it.latch() }
            val pos = VisualizerAudioTap.positionUs()
            // mirror the echo / reverb a blend is using; sent only when it changes
            val fxEcho = if (blendFxEnabled) BlendFxState.echo else 0f
            val fxReverb = if (blendFxEnabled) BlendFxState.reverb else 0f
            if (fxEcho != sentEcho || fxReverb != sentReverb) {
                sentEcho = fxEcho
                sentReverb = fxReverb
                NativeVisualizer.nativeSetBlendFx(handle, fxEcho, BlendFxState.echoMs, fxReverb)
            }
            NativeVisualizer.nativeRender(handle, dt, pos ?: 0L, pos != null, VisualizerAudioTap.isPlaying)
            if (frames < 3 || frames % 600 == 0) Log.i(TAG, "frame $frames dt=$dt")
            if (++frames % 120 == 0) {
                val log = NativeVisualizer.nativeDrainLog(handle)
                if (log.isNotEmpty()) onLog?.invoke(log)
            }
        }
    }

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    /** Load preset text on the GL thread (serialised with rendering). */
    fun loadPreset(name: String, text: String, onWarnings: (String) -> Unit = {}) {
        queueEvent {
            val w = NativeVisualizer.nativeLoadPreset(handle, name, text)
            if (w.isNotEmpty()) onWarnings(w)
        }
    }

    fun loadPresetLayer(layer: Int, name: String, text: String) {
        queueEvent { NativeVisualizer.nativeLoadPresetLayer(handle, layer, name, text) }
    }

    fun setLayerCount(n: Int) {
        queueEvent { NativeVisualizer.nativeSetLayerCount(handle, n) }
    }

    fun setLayerParams(layer: Int, blend: Int, opacity: Float, band: Int, bandAmount: Float) {
        queueEvent { NativeVisualizer.nativeSetLayerParams(handle, layer, blend, opacity, band, bandAmount) }
    }

    fun setLayerFx(layer: Int, m: LayerMapping) {
        queueEvent {
            NativeVisualizer.nativeSetLayerFx(handle, layer, m.fx, m.detail, m.sync)
            NativeVisualizer.nativeSetLayerKnobs(handle, layer, m.speed, m.twist, m.depth)
        }
    }

    fun setTempo(bpm: Float) {
        queueEvent { NativeVisualizer.nativeSetTempo(handle, bpm) }
    }

    fun setLayerVisible(layer: Int, visible: Boolean) {
        queueEvent { NativeVisualizer.nativeSetLayerVisible(handle, layer, visible) }
    }

    /** Off when the system asks for no animation: the trails and smear are extra motion. */
    @Volatile var blendFxEnabled: Boolean = android.provider.Settings.Global.getFloat(
        context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
    ) != 0f

    fun setChromatic(intensity: Float) {
        queueEvent { NativeVisualizer.nativeSetChromatic(handle, intensity) }
    }

    fun setParallax(x: Float, y: Float, strength: Float) {
        queueEvent { NativeVisualizer.nativeSetParallax(handle, x, y, strength) }
    }

    fun setAlbumArt(bitmap: Bitmap?) {
        if (bitmap == null) return
        val bmp = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false)
        val buf = ByteBuffer.allocateDirect(bmp.width * bmp.height * 4).order(ByteOrder.nativeOrder())
        bmp.copyPixelsToBuffer(buf) // RGBA byte order for ARGB_8888
        buf.rewind()
        val (w, h) = bmp.width to bmp.height
        queueEvent { NativeVisualizer.nativeSetAlbumArt(handle, buf, w, h) }
    }

    fun start() {
        if (running) return
        running = true
        onResume()
        videos.values.forEach { it.resume() }
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun stop() {
        if (!running) return
        running = false
        videos.values.forEach { it.pause() }
        Choreographer.getInstance().removeFrameCallback(this)
        onPause() // blocks until the GL thread has paused
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val interval = 1_000_000_000L / fpsCap.coerceIn(15, 240)
        // small tolerance so 60fps on a 120Hz panel requests every other vsync reliably
        if (frameTimeNanos - lastRequestNs >= interval - 2_000_000L) {
            lastRequestNs = frameTimeNanos
            requestRender()
        }
        Choreographer.getInstance().postFrameCallback(this)
    }

    companion object {
        private const val TAG = "VisualizerGLView"
    }
}
