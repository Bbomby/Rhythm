/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-wide tap that copies decoded PCM (with presentation timestamps) from
 * the player's audio sink into the native visualizer ring, and tracks the
 * sink's playback clock so the visualizer can show what is audible *now*.
 *
 * Costs one volatile read per buffer while no visualizer is on screen.
 * No RECORD_AUDIO permission is needed because we never use android.media.audiofx.Visualizer.
 */
object VisualizerAudioTap {
    private val consumers = AtomicInteger(0)

    @Volatile private var owner: Any? = null
    @Volatile private var ownerLastSeenNs = 0L
    @Volatile private var lastPosUs = -1L
    @Volatile private var lastPosNs = 0L
    @Volatile private var speed = 1f

    @Volatile private var lastAdvanceNs = 0L

    /**
     * True while the playback position is actually moving. Derived from the sink clock
     * rather than play()/pause() callbacks, which are unreliable with Rhythm's two
     * crossfade players (a stale "paused" flag fed the visualizer silence).
     */
    val isPlaying: Boolean
        get() = lastAdvanceNs != 0L && System.nanoTime() - lastAdvanceNs < 1_200_000_000L

    val isActive: Boolean get() = consumers.get() > 0 && NativeVisualizer.isAvailable

    /** Call when a visualizer / reactive UI becomes visible. Pair with [release]. */
    fun acquire() {
        if (consumers.incrementAndGet() == 1 && NativeVisualizer.isAvailable) {
            NativeVisualizer.nativeClearAudio()
        }
    }

    fun release() {
        consumers.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    /** Estimated current media position (µs) in the sink's timebase, or null if unknown. */
    fun positionUs(): Long? {
        val p = lastPosUs
        if (p < 0) return null
        if (!isPlaying) return p
        val elapsedUs = (System.nanoTime() - lastPosNs) / 1000
        // ExoPlayer may only poll the sink every ~0.5-1s when a lot of audio is buffered,
        // so extrapolate smoothly in between (bounded only to survive a stalled sink)
        return p + (elapsedUs.coerceAtMost(3_000_000) * speed).toLong()
    }

    private fun claim(sink: Any): Boolean {
        val now = System.nanoTime()
        val o = owner
        if (o === sink || o == null || now - ownerLastSeenNs > 400_000_000L) {
            if (o !== sink) {
                owner = sink
                lastPosUs = -1
            }
            ownerLastSeenNs = now
            return true
        }
        return false
    }

    internal fun onPosition(sink: Any, posUs: Long) {
        if (posUs == AudioSink.CURRENT_POSITION_NOT_SET || posUs < 0) return
        if (owner !== sink) return
        val now = System.nanoTime()
        if (posUs != lastPosUs) {
            if (lastPosUs in 0 until posUs) lastAdvanceNs = now
            lastPosUs = posUs
            lastPosNs = now
        }
    }

    internal fun onPlayState(sink: Any, playing: Boolean) {
        if (playing) {
            claim(sink)
        } else if (owner === sink) {
            lastAdvanceNs = 0L // paused: stop extrapolating immediately
        }
    }

    internal fun onSpeed(sink: Any, s: Float) {
        if (owner === sink) speed = s
    }

    internal fun onFlush(sink: Any) {
        if (owner === sink) {
            lastPosUs = -1
            if (isActive) NativeVisualizer.nativeClearAudio()
        }
    }

    private var scratch: ByteBuffer? = null

    internal fun onBuffer(sink: Any, buffer: ByteBuffer, ptsUs: Long, encoding: Int, channels: Int, sampleRate: Int) {
        if (!isActive || encoding < 0 || !claim(sink)) return
        val len = buffer.remaining()
        if (len <= 0) return
        if (buffer.isDirect) {
            NativeVisualizer.nativePushPcm(buffer, buffer.position(), len, encoding, channels, sampleRate, ptsUs)
        } else {
            synchronized(this) {
                var s = scratch
                if (s == null || s.capacity() < len) {
                    s = ByteBuffer.allocateDirect(len.coerceAtLeast(65536)).order(ByteOrder.nativeOrder())
                    scratch = s
                }
                s!!.clear()
                val dup = buffer.duplicate()
                s.put(dup)
                NativeVisualizer.nativePushPcm(s, 0, len, encoding, channels, sampleRate, ptsUs)
            }
        }
    }

    @OptIn(UnstableApi::class)
    internal fun encodingOf(format: Format): Int = when (format.pcmEncoding) {
        C.ENCODING_PCM_16BIT -> NativeVisualizer.ENC_S16
        C.ENCODING_PCM_FLOAT -> NativeVisualizer.ENC_F32
        C.ENCODING_PCM_24BIT -> NativeVisualizer.ENC_S24
        C.ENCODING_PCM_32BIT -> NativeVisualizer.ENC_S32
        else -> -1
    }
}

/**
 * Wraps the player's audio sink. Taps decoded PCM *before* DSP processing,
 * keyed by presentation time, and mirrors the sink's position clock.
 */
@OptIn(UnstableApi::class)
class VisualizerTapSink(sink: AudioSink) : ForwardingAudioSink(sink) {
    @Volatile private var encoding = -1
    @Volatile private var channels = 2
    @Volatile private var sampleRate = 44100
    private var lastBuffer: ByteBuffer? = null
    private var lastPts = Long.MIN_VALUE

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        val f = audioSinkConfig.format
        encoding = if (f.sampleMimeType == androidx.media3.common.MimeTypes.AUDIO_RAW) VisualizerAudioTap.encodingOf(f) else -1
        channels = f.channelCount.coerceAtLeast(1)
        sampleRate = f.sampleRate.coerceAtLeast(1)
        super.configure(audioSinkConfig)
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        // ExoPlayer re-submits a partially consumed buffer; only tap it the first time
        if (VisualizerAudioTap.isActive && !(buffer === lastBuffer && presentationTimeUs == lastPts)) {
            VisualizerAudioTap.onBuffer(this, buffer, presentationTimeUs, encoding, channels, sampleRate)
        }
        lastBuffer = buffer
        lastPts = presentationTimeUs
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val p = super.getCurrentPositionUs(sourceEnded)
        VisualizerAudioTap.onPosition(this, p)
        return p
    }

    override fun play() {
        super.play()
        VisualizerAudioTap.onPlayState(this, true)
    }

    override fun pause() {
        super.pause()
        VisualizerAudioTap.onPlayState(this, false)
    }

    override fun flush() {
        super.flush()
        lastBuffer = null
        VisualizerAudioTap.onFlush(this)
    }

    override fun reset() {
        super.reset()
        lastBuffer = null
        VisualizerAudioTap.onPlayState(this, false)
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        super.setPlaybackParameters(playbackParameters)
        VisualizerAudioTap.onSpeed(this, playbackParameters.speed)
    }
}
