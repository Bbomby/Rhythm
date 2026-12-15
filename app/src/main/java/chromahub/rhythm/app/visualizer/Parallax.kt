/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.provider.Settings
import android.view.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import kotlin.math.exp

/** True when the device has the gyroscope that motion parallax needs. */
fun hasParallaxSensor(context: Context): Boolean =
    (context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null

/**
 * Motion parallax: while [enabled], reports how far the phone is tilted away from where it was a
 * moment ago, as x and y in -1..1 along the screen's axes (whatever the display rotation).
 *
 * The tilt is the gyroscope's turn rate summed up with a slow leak, so it needs no absolute
 * orientation, has no jump at any angle, and drifts back to centre when the phone is held still:
 * the picture follows a movement and then settles, whichever way the phone is being held.
 */
@Composable
fun ParallaxEffect(enabled: Boolean, onTilt: (x: Float, y: Float) -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val report by rememberUpdatedState(onTilt)
    DisposableEffect(enabled) {
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val gyro = manager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        // "Remove animations" in the system's accessibility settings also switches this off
        val reduceMotion = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        if (!enabled || reduceMotion || manager == null || gyro == null) {
            report(0f, 0f)
            return@DisposableEffect onDispose { }
        }
        val listener = object : SensorEventListener {
            private var last = 0L
            private var ax = 0f // turned about the screen's vertical axis, radians
            private var ay = 0f // turned about the screen's horizontal axis, radians

            override fun onSensorChanged(e: SensorEvent) {
                val dt = if (last == 0L) 0f else ((e.timestamp - last) * 1e-9f).coerceIn(0f, 0.1f)
                last = e.timestamp
                // turn rates about the device's x and y axes, brought into the screen's axes
                val wx = e.values[0]
                val wy = e.values[1]
                val (sx, sy) = when (view.display?.rotation) {
                    Surface.ROTATION_90 -> wy to -wx
                    Surface.ROTATION_180 -> -wx to -wy
                    Surface.ROTATION_270 -> -wy to wx
                    else -> wx to wy
                }
                val leak = exp(-dt / RECENTRE_SECONDS)
                ax = (ax + sy * dt) * leak
                ay = (ay + sx * dt) * leak
                report((ax / FULL_TILT).coerceIn(-1f, 1f), (ay / FULL_TILT).coerceIn(-1f, 1f))
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        manager.registerListener(listener, gyro, SensorManager.SENSOR_DELAY_GAME)
        onDispose {
            manager.unregisterListener(listener)
            report(0f, 0f)
        }
    }
}

/** Tilt that gives the full shift: about 14 degrees. */
private const val FULL_TILT = 0.25f

/** Time for a held tilt to drift most of the way back to centre. */
private const val RECENTRE_SECONDS = 2.5f
