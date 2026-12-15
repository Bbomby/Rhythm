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
        val result: AutoDj.Result? = null,
        /** Name of the playlist (or the library) that [result] or the running generation draws from. */
        val sourceName: String = "",
        /** Message of a failed run, until the screen has shown it. */
        val error: String? = null,
    ) {
        val running: Boolean get() = progress != null
    }

    private const val TAG = "AutoDjRun"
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
    ) {
        val app = context.applicationContext
        job?.cancel()
        notifications(app).cancel(DONE_ID)
        _state.value = State(progress = AutoDj.Progress(0, 0), sourceName = sourceName)
        val mine = scope.launch {
            try {
                val result = AutoDj.generate(
                    context = app,
                    seed = seed,
                    source = source,
                    options = options,
                    analyseAll = analyseAll,
                    onProgress = { p -> _state.update { if (it.running) it.copy(progress = p) else it } },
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
        val first = progressNotification(AutoDjRun.state.value.progress)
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
                            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(PROGRESS_ID, progressNotification(p))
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

    private fun progressNotification(p: AutoDj.Progress?): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(PROGRESS_CHANNEL, getString(R.string.autodj_notice_progress_channel), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
        val text = if (p == null || p.total == 0) getString(R.string.autodj_preparing) else getString(R.string.autodj_analysing, p.done, p.total)
        return NotificationCompat.Builder(this, PROGRESS_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.autodj_notice_building))
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(p?.total ?: 0, p?.done ?: 0, p == null || p.total == 0)
            .setContentIntent(AutoDjRun.openApp(applicationContext))
            .build()
    }

    private companion object {
        const val PROGRESS_CHANNEL = "rhythm_autodj_progress"
        const val PROGRESS_ID = 1520
    }
}
