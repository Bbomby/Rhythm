/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Debug builds only: plays the mix in the app's external `djmix` folder (plan.json, one audio file per deck,
 * optional labels.json) with the screen on or off. Everything about playback happens on [work], one step at a time.
 */
class DjMixLabService : Service() {
    enum class Phase { NO_MIX, READY, PREPARING, PLAYING, PAUSED, FAILED }
    data class Label(val seconds: Double, val text: String)
    data class State(
        val phase: Phase = Phase.NO_MIX,
        val detail: String = "",
        val seconds: Double = 0.0,
        val length: Double = 0.0,
        val speed: Float = 1f,
        val labels: List<Label> = emptyList(),
        val output: String = "",
    )

    private val work = Executors.newSingleThreadScheduledExecutor { Thread(it, "dj-mix-lab") }
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val wake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rhythm:djmixlab") }
    private var plan: DjPlan? = null
    private val songs = HashMap<String, SpooledPcm>()
    private var player: DjMixPlayer? = null
    private var sink: AudioTrackSink? = null
    private var resumeOnFocus = false
    @Volatile private var stopping = false

    private val focus by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener { change ->
                post {
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS -> { resumeOnFocus = false; pauseNow() }
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (state.value.phase == Phase.PLAYING) { pauseNow(); resumeOnFocus = true }
                        AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocus) { resumeOnFocus = false; resumeNow() }
                    }
                }
            }.build()
    }

    /** Headphones gone: never go on over the speaker. */
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = post { resumeOnFocus = false; pauseNow() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        live = this
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "DJ mix test", NotificationManager.IMPORTANCE_LOW))
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), RECEIVER_NOT_EXPORTED)
        else registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        work.scheduleWithFixedDelay(::tick, 250, 250, TimeUnit.MILLISECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> stopMix()
            TOGGLE -> toggle()
            else -> {
                if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE, note("Preparing"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(NOTE, note("Preparing"))
                val from = intent?.getDoubleExtra(FROM, 0.0) ?: 0.0
                post { begin(from) }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopping = true
        live = null
        unregisterReceiver(noisy)
        work.execute { closeAll() }
        work.shutdown()
        super.onDestroy()
    }

    private fun post(step: () -> Unit) {
        if (stopping) return
        runCatching { work.execute { try { step() } catch (e: Throwable) { fail(e) } } }
    }

    fun toggle() = post { if (state.value.phase == Phase.PLAYING) { resumeOnFocus = false; pauseNow() } else resumeNow() }
    fun seek(seconds: Double) = post { player?.let { p -> p.seek((seconds * plan!!.sampleRate).toLong()) } }
    fun speed(value: Float) = post { sink?.setSpeed(value); state.update { it.copy(speed = value) } }
    /** [stopping] also ends a preparation that is under way. */
    fun stopMix() { stopping = true; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }

    private fun begin(from: Double) {
        if (player != null) { seek(from); resumeNow(); return }
        if (!wake.isHeld) wake.acquire(2 * 60 * 60 * 1000L)
        val dir = folder(this)
        val p = DjPlan.fromJson(File(dir, "plan.json").readText())
        plan = p
        val spool = File(cacheDir, "djmix").apply { deleteRecursively(); mkdirs() }
        for ((i, d) in p.decks.withIndex()) {
            state.update { it.copy(phase = Phase.PREPARING, detail = "Song ${i + 1} of ${p.decks.size}", length = p.length / p.sampleRate.toDouble()) }
            val file = dir.listFiles().orEmpty().firstOrNull { it.nameWithoutExtension == d.trackId && it.extension != "ref" } ?: error("${d.trackId} is missing")
            songs[d.id] = MediaCodecStream(this, Uri.fromFile(file)).use { s -> SpooledPcm.prepare(s, p.sampleRate, d.stretch, File(spool, "${d.id}.pcm")) { stopping } } ?: return
        }
        val out = AudioTrackSink(p.sampleRate)
        sink = out
        if (state.value.speed != 1f) out.setSpeed(state.value.speed)
        player = DjMixPlayer(p, { songs.getValue(it.id) }, out) { error -> post { if (error != null) fail(error) else stopMix() } }
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) error("another app holds the sound")
        player!!.start()
        if (from > 0) player!!.seek((from * p.sampleRate).toLong())
        show(Phase.PLAYING)
    }

    private fun pauseNow() { val p = player ?: return; p.pause(); show(Phase.PAUSED) }
    private fun resumeNow() {
        val p = player ?: return
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        p.resume()
        show(Phase.PLAYING)
    }

    private fun show(phase: Phase) {
        state.update { it.copy(phase = phase, detail = "") }
        getSystemService(NotificationManager::class.java).notify(NOTE, note(if (phase == Phase.PLAYING) "Playing" else "Paused"))
    }

    private fun tick() {
        val p = player ?: return
        val s = sink ?: return
        val rate = plan!!.sampleRate.toDouble()
        val times = if (p.renderNanos > 0) p.renderedFrames / rate / (p.renderNanos * 1e-9) else 0.0
        runCatching { state.update { it.copy(seconds = p.position / rate, output = "${s.route}, dropouts ${s.deviceUnderruns}, mixing %.0f times real time".format(times)) } }
    }

    private fun fail(e: Throwable) {
        Log.e("DjMixLab", "mix failed", e)
        failure = e.message ?: e.javaClass.simpleName
        stopMix()
    }

    private fun closeAll() {
        audio.abandonAudioFocusRequest(focus)
        val all = songs.values.toList()
        songs.clear()
        val close = { all.forEach { it.close() } }
        player?.release(close) ?: run { sink?.release(); close() }
        player = null
        sink = null
        if (wake.isHeld) wake.release()
        look(this)
        failure?.let { f -> state.update { it.copy(phase = Phase.FAILED, detail = f) } }
        failure = null
    }
    private var failure: String? = null

    private fun note(text: String): Notification {
        fun action(name: String) = PendingIntent.getService(this, name.hashCode(), Intent(this, DjMixLabService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("DJ mix test")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 1, Intent(this, DjMixLabActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, "Play or pause", action(TOGGLE)).build())
            .addAction(Notification.Action.Builder(null, "Stop", action(STOP)).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "dj_mix_lab"
        private const val NOTE = 0x0D1A
        private const val STOP = "djmix.STOP"
        private const val TOGGLE = "djmix.TOGGLE"
        private const val FROM = "from"
        private val state = MutableStateFlow(State())
        val current: StateFlow<State> = state.asStateFlow()

        /** The running service, if there is one. */
        @Volatile var live: DjMixLabService? = null
            private set

        fun folder(c: Context) = File(c.getExternalFilesDir(null), "djmix")

        /** Reads what is in the folder, without touching a mix that is playing. */
        fun look(c: Context) {
            val dir = folder(c).apply { mkdirs() }
            val length = runCatching { DjPlan.fromJson(File(dir, "plan.json").readText()).let { it.length / it.sampleRate.toDouble() } }.getOrNull()
            val labels = runCatching { JsonParser.parseString(File(dir, "labels.json").readText()).asJsonArray.map { Label(it.asJsonObject.get("seconds").asDouble, it.asJsonObject.get("text").asString) } }.getOrDefault(emptyList())
            state.update { State(if (length == null) Phase.NO_MIX else Phase.READY, length = length ?: 0.0, speed = it.speed, labels = labels) }
        }

        fun start(c: Context, from: Double = 0.0) { c.startForegroundService(Intent(c, DjMixLabService::class.java).putExtra(FROM, from)) }
        fun wantSpeed(value: Float) { live?.speed(value) ?: state.update { it.copy(speed = value) } }
    }
}
