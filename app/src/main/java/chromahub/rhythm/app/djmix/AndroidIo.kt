/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.PlaybackParams
import android.net.Uri
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A song decoded by the phone, piece by piece.
 *
 * MP3 and AAC files begin with encoder padding of 10 to 50 ms. Left in, every beat position from the
 * analysis would be late by that much, so the padding the file declares is skipped ([GaplessTrim]).
 * Use on a worker thread and [close] afterwards.
 */
class MediaCodecStream(context: Context, uri: Uri) : PcmStream, Closeable {
    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var inputDone = false
    private var ended = false
    private var settled = false
    /** How the decoder hands the samples over, an [AudioFormat] encoding. */
    var encoding = AudioFormat.ENCODING_PCM_16BIT
        private set
    private var index = -1
    private var buffer: ByteBuffer? = null
    private val trim: GaplessTrim

    override var sampleRate = 0
        private set
    override var channels = 0
        private set

    init {
        var made: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: throw IOException("no audio track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            // Android's decoder cuts the padding itself when it is told about it, on some versions and for some formats.
            // Taking the numbers out of its hands leaves one place that does it, always.
            val delay = int(format, MediaFormat.KEY_ENCODER_DELAY)
            val padding = int(format, MediaFormat.KEY_ENCODER_PADDING)
            format.setInteger(MediaFormat.KEY_ENCODER_DELAY, 0)
            format.setInteger(MediaFormat.KEY_ENCODER_PADDING, 0)
            // Without this Android cuts 24-bit songs down to 16. A decoder that cannot do it says so in its output format.
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
            made = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = made
            codec.configure(format, null, null, 0)
            codec.start()
            sampleRate = int(format, MediaFormat.KEY_SAMPLE_RATE)
            channels = int(format, MediaFormat.KEY_CHANNEL_COUNT)
            // the decoder's own word on rate and channels counts (HE-AAC doubles the rate), so decode up to the first audio
            advance()
            // Android always drops the MP3 decoder's own delay. The PC decoder behind the plans keeps it when the file
            // carries no length information; measured on a Fold: exactly 529 frames. Putting them back keeps the beat.
            val bare = format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_MPEG && delay == 0 && padding == 0
            trim = GaplessTrim(delay, padding, if (bare) MP3_DECODER_DELAY else 0)
            settled = true
        } catch (e: Exception) {
            made?.release()
            extractor.release()
            throw if (e is IOException) e else IOException("cannot decode", e)
        }
    }

    /** Gets the next decoded buffer, or marks the end. */
    private fun advance() {
        if (index >= 0) { codec.releaseOutputBuffer(index, false); index = -1; buffer = null }
        while (!ended) {
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(0)
                if (i >= 0) {
                    val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                    if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                    else { codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0); extractor.advance() }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 10_000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = codec.outputFormat
                val rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val count = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                // everything after this stream is set up for one format; carrying on would shift or garble the song
                if (settled && (rate != sampleRate || count != channels)) throw IOException("format changes inside the song")
                sampleRate = rate
                channels = count
                encoding = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
            } else if (o >= 0) {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
                if (info.size > 0) {
                    index = o
                    buffer = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder()).apply { position(info.offset); limit(info.offset + info.size) }
                    return
                }
                codec.releaseOutputBuffer(o, false)
            }
        }
    }

    private fun raw(out: FloatArray): Int {
        while (buffer?.hasRemaining() != true) { if (ended) return -1; advance() }
        return decodePcm(buffer!!, encoding, channels, out)
    }

    override fun read(out: FloatArray): Int = trim.read(out, channels, ::raw)

    override fun close() {
        runCatching { codec.stop() }
        codec.release()
        extractor.release()
    }

    companion object {
        private const val MP3_DECODER_DELAY = 529

        private fun int(f: MediaFormat, k: String) = if (f.containsKey(k)) f.getInteger(k) else 0

        /** Whole frames from [b] to floats; returns frames. */
        fun decodePcm(b: ByteBuffer, encoding: Int, channels: Int, out: FloatArray): Int {
            val bytes = when (encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                else -> throw IOException("PCM encoding $encoding")
            }
            val frames = minOf(out.size / channels, b.remaining() / (bytes * channels))
            if (frames == 0) { b.position(b.limit()); return 0 }
            for (i in 0 until frames * channels) out[i] = when (encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> b.getShort() / 32768f
                AudioFormat.ENCODING_PCM_FLOAT -> b.getFloat()
                AudioFormat.ENCODING_PCM_32BIT -> b.getInt() / 2147483648f
                else -> { val lo = b.get().toInt() and 255; val mi = b.get().toInt() and 255; ((b.get().toInt() shl 16) or (mi shl 8) or lo) / 8388608f }
            }
            return frames
        }
    }
}

/** Drops [delay] frames at the start and [padding] at the end of a stream whose length is not known in advance; [lead] silent frames go in front. */
class GaplessTrim(delay: Int, private val padding: Int, private var lead: Int = 0) {
    private var skip = delay
    private var held = FloatArray(0)
    private var count = 0

    fun read(out: FloatArray, channels: Int, source: (FloatArray) -> Int): Int {
        if (lead > 0) {
            val n = minOf(lead, out.size / channels)
            out.fill(0f, 0, n * channels)
            lead -= n
            return n
        }
        while (true) {
            val n = source(out)
            if (n < 0) return -1 // what is still held is the padding
            val s = minOf(skip, n)
            skip -= s
            if (n == s) continue
            if (padding == 0) {
                if (s > 0) System.arraycopy(out, s * channels, out, 0, (n - s) * channels)
                return n - s
            }
            // keep the newest `padding` frames back until something newer arrives
            val have = count + n - s
            if (held.size < have * channels) held = held.copyOf(maxOf(have, padding * 2) * channels)
            System.arraycopy(out, s * channels, held, count * channels, (n - s) * channels)
            val give = minOf(have - padding, out.size / channels)
            if (give <= 0) { count = have; continue }
            System.arraycopy(held, 0, out, 0, give * channels)
            System.arraycopy(held, give * channels, held, 0, (have - give) * channels)
            count = have - give
            return give
        }
    }
}

/** The mix on an AudioTrack of its own. Audio focus and the media session stay with the service that owns the player. */
class AudioTrackSink(rate: Int, sessionId: Int = 0) : PcmSink {
    private val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
        .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT) * 2, rate / 5 * 8))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .apply { if (sessionId != 0) setSessionId(sessionId) }
        .build()
    private val lock = Any()
    private val frames = track.bufferSizeInFrames
    private var written = 0L
    private var head = 0L
    private var silence = 0L
    private val zeros = FloatArray(2048)

    /**
     * Listening speed of the whole mix, with [pitch] as asked for. Done by Android inside the AudioTrack, exactly as Rhythm
     * does it for normal playback, so a slowed mix sounds like a slowed song. Positions stay in frames of the mix.
     */
    fun setSpeed(speed: Float, pitch: Float = 1f) = synchronized(lock) {
        track.playbackParams = PlaybackParams().allowDefaults().setSpeed(speed).setPitch(pitch).setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_FAIL)
    }

    /** Times the device itself ran dry, as Android counts them. */
    val deviceUnderruns: Int get() = synchronized(lock) { track.underrunCount }
    /** Where the sound goes and how it is buffered, for diagnostics. */
    val route: String get() = synchronized(lock) { "device type ${track.routedDevice?.type ?: -1}, buffer $frames frames, ${track.sampleRate} Hz" }

    /** The 32-bit head position, continued past its wrap after 12 to 27 hours. */
    private fun position(): Long {
        val p = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        head += (p - head) and 0xFFFFFFFFL
        return head
    }

    override fun writable(): Int = synchronized(lock) { (frames - (written + silence - position())).toInt().coerceAtLeast(0) }
    override fun write(data: FloatArray, frames: Int): Int = synchronized(lock) {
        val n = track.write(data, 0, frames * 2, AudioTrack.WRITE_NON_BLOCKING)
        if (n < 0) throw IllegalStateException("AudioTrack write $n")
        written += n / 2
        n / 2
    }
    override fun play() = synchronized(lock) { track.play() }
    override fun pause() = synchronized(lock) { track.pause() }
    override fun flush() = synchronized(lock) { track.pause(); track.flush(); written = 0; silence = 0; head = 0 }
    override fun heard(): Long = synchronized(lock) { minOf(written, position()) }

    /** A track does not start until its buffer is fairly full, so a short rest would wait for ever; silence fills it up. */
    override fun finish(): Unit = synchronized(lock) {
        while (silence < frames) {
            val n = track.write(zeros, 0, zeros.size, AudioTrack.WRITE_NON_BLOCKING)
            if (n < 0) throw IllegalStateException("AudioTrack write $n")
            if (n == 0) return
            silence += n / 2
        }
    }
    override fun release() = synchronized(lock) { track.release() }
}
