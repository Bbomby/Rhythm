/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import chromahub.rhythm.app.R
import chromahub.rhythm.app.activities.MainActivity
import chromahub.rhythm.app.shared.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The mix generation in progress and its last result. It lives outside the Auto DJ screen so that
 * rotating the device, leaving the screen or putting the app in the background does not stop it;
 * [AutoDjRunService] keeps the process working meanwhile and a notification says when it is done.
 */
object AutoDjRun {
    data class State(
        val progress: AutoDj.Progress? = null,
        /** When the run in [progress] started (elapsed-realtime ms), for the time-left estimate. */
        val startedAtMs: Long = 0,
        /**
         * The pace the time-left estimate is taken from: songs done at a recent moment. Songs
         * analysed before go by in no time and new ones take seconds each, so the pace since the
         * start says little; [paceNextDone] is the newer mark that replaces it every 20 s.
         */
        val paceDone: Int = 0,
        val paceAtMs: Long = 0,
        val paceNextDone: Int = 0,
        val paceNextAtMs: Long = 0,
        val result: AutoDj.Result? = null,
        /** Name of the playlist (or the library) that [result] or the running generation draws from. */
        val sourceName: String = "",
        /** Message of a failed run, until the screen has shown it. */
        val error: String? = null,
    ) {
        val running: Boolean get() = progress != null

        /** This state with [p] as its progress, moving the pace marks on when they are 20 s old. */
        fun advance(p: AutoDj.Progress, nowMs: Long): State =
            if (nowMs - paceNextAtMs >= PACE_WINDOW_MS) {
                copy(progress = p, paceDone = paceNextDone, paceAtMs = paceNextAtMs, paceNextDone = p.done, paceNextAtMs = nowMs)
            } else {
                copy(progress = p)
            }
    }

    private const val TAG = "AutoDjRun"
    private const val PACE_WINDOW_MS = 20_000L
    private const val DONE_CHANNEL = "rhythm_autodj"
    private const val DONE_ID = 1521

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** True while the Auto DJ screen is on screen: the result is shown there, so no notification. */
    @Volatile
    var screenVisible = false

    private val scope = MainScope()
    private var job: Job? = null

    fun start(
        context: Context,
        seed: Song?,
        source: List<Song>,
        options: AutoDjOptions,
        analyseAll: Boolean,
        sourceName: String,
        cuesOnly: Boolean = false,
    ) {
        val app = context.applicationContext
        job?.cancel()
        notifications(app).cancel(DONE_ID)
        _state.value = android.os.SystemClock.elapsedRealtime().let { now ->
            State(progress = AutoDj.Progress(0, 0), startedAtMs = now, paceAtMs = now, paceNextAtMs = now, sourceName = sourceName)
        }
        val mine = scope.launch {
            try {
                val result = AutoDj.generate(
                    context = app,
                    seed = seed,
                    source = source,
                    options = options,
                    analyseAll = analyseAll,
                    cuesOnly = cuesOnly,
                    onProgress = { p -> _state.update { if (it.running) it.advance(p, android.os.SystemClock.elapsedRealtime()) else it } },
                )
                _state.value = State(result = result, sourceName = sourceName)
                if (!screenVisible) notifyDone(app, result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "mix generation failed", e)
                val message = app.getString(R.string.autodj_failed, e.message ?: "")
                _state.value = State(sourceName = sourceName, error = message)
                if (!screenVisible) notifyText(app, app.getString(R.string.autodj_title), message)
            }
        }
        job = mine
        // a cancelled run leaves no progress behind, unless a newer run has already replaced it
        mine.invokeOnCompletion { if (job === mine) _state.update { it.copy(progress = null) } }
        try {
            app.startForegroundService(Intent(app, AutoDjRunService::class.java))
        } catch (e: Exception) {
            // the generation still runs while the app is open; it only loses its background guarantee
            Log.w(TAG, "could not start the foreground service", e)
        }
    }

    fun cancel() {
        job?.cancel()
    }

    /**
     * Minutes the run still needs, from how fast songs have gone through so far; null until
     * there is enough to go by. Songs analysed before are quick and new ones slow, so it is rough.
     */
    fun minutesLeft(p: AutoDj.Progress, sinceDone: Int, sinceMs: Long, nowMs: Long): Int? {
        val elapsed = nowMs - sinceMs
        val done = p.done - sinceDone
        if (p.total <= 0 || done < 3 || elapsed < 5_000 || p.done >= p.total) return null
        val leftMs = elapsed.toDouble() / done * (p.total - p.done)
        return kotlin.math.ceil(leftMs / 60_000.0).toInt().coerceAtLeast(1)
    }

    /** One line saying where a run is: "Analysing songs: 12 of 80 · 15% · about 3 min left". */
    fun statusLine(context: Context, st: State): String {
        val p = st.progress
        if (p == null || p.total == 0) return context.getString(R.string.autodj_preparing)
        val base = context.getString(R.string.autodj_status_line, p.done, p.total, p.done * 100 / p.total)
        // until the first pace window has passed there is only the quick start to go by
        if (st.paceAtMs <= st.startedAtMs) return base
        val left = minutesLeft(p, st.paceDone, st.paceAtMs, android.os.SystemClock.elapsedRealtime()) ?: return base
        return base + context.getString(if (left <= 1) R.string.autodj_eta_soon else R.string.autodj_eta_min, left)
    }

    fun errorShown() {
        _state.update { it.copy(error = null) }
    }

    /** The screen is showing the result: a "mix ready" notification would only repeat it. */
    fun dismissNotice(context: Context) {
        notifications(context.applicationContext).cancel(DONE_ID)
    }

    private fun notifications(app: Context) = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    internal fun openApp(app: Context): PendingIntent = PendingIntent.getActivity(
        app,
        DONE_ID,
        Intent(app, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notifyDone(app: Context, result: AutoDj.Result) {
        if (result.songs.size < 2) {
            notifyText(app, app.getString(R.string.autodj_title), app.getString(R.string.autodj_notice_too_few))
        } else {
            notifyText(
                app,
                app.getString(R.string.autodj_notice_ready),
                app.getString(R.string.autodj_notice_ready_text, result.songs.size, (result.mix.durationMs / 60_000f).roundToInt()),
            )
        }
    }

    private fun notifyText(app: Context, title: String, text: String) {
        val nm = notifications(app)
        nm.createNotificationChannel(
            NotificationChannel(DONE_CHANNEL, app.getString(R.string.autodj_title), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val n = NotificationCompat.Builder(app, DONE_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp(app))
            .build()
        try {
            nm.notify(DONE_ID, n)
        } catch (e: SecurityException) {
            Log.w(TAG, "notifications are not allowed", e)
        }
    }
}

/** Keeps the process running, with a progress notification, while [AutoDjRun] generates a mix. */
class AutoDjRunService : Service() {
    private var scope: CoroutineScope? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            AutoDjRun.cancel()
        }
        val first = progressNotification(AutoDjRun.state.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(PROGRESS_ID, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(PROGRESS_ID, first)
        }
        if (scope == null) {
            val s = MainScope()
            scope = s
            s.launch {
                var shown = -1
                AutoDjRun.state.collect { st ->
                    val p = st.progress
                    if (p == null) {
                        finish()
                    } else if (p.done != shown) {
                        shown = p.done
                        try {
                            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(PROGRESS_ID, progressNotification(st))
                        } catch (_: SecurityException) {
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    /** The system's time limit for this kind of service ran out: stop cleanly, the run goes on while it can. */
    override fun onTimeout(startId: Int, fgsType: Int) = finish()

    private fun finish() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope?.cancel()
        scope = null
        super.onDestroy()
    }

    private fun progressNotification(st: AutoDjRun.State): Notification {
        val p = st.progress
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(PROGRESS_CHANNEL, getString(R.string.autodj_notice_progress_channel), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
        val text = AutoDjRun.statusLine(this, st)
        val cancel = PendingIntent.getService(
            this,
            PROGRESS_ID,
            Intent(this, AutoDjRunService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, PROGRESS_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.autodj_notice_building))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSubText(if (p != null && p.total > 0) "${p.done * 100 / p.total}%" else null)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            // shown at once: by default the system holds a new foreground notification back for 10 s
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.action_cancel), cancel)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(p?.total ?: 0, p?.done ?: 0, p == null || p.total == 0)
            .setContentIntent(AutoDjRun.openApp(applicationContext))
            .build()
    }

    private companion object {
        const val PROGRESS_CHANNEL = "rhythm_autodj_progress"
        const val PROGRESS_ID = 1520
        const val ACTION_CANCEL = "chromahub.rhythm.app.autodj.CANCEL"
    }
}
