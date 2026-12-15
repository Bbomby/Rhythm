/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

/**
 * The audio effects a blend is playing right now, for the visualizer to mirror: an echo draws
 * repeating trails in time with its repeats, a reverb smears the picture. The player writes it
 * while a blend runs and clears it afterwards; the visualizer reads it every frame.
 */
object BlendFxState {
    /** 0..1: how strongly the outgoing song is being echoed. */
    @Volatile var echo: Float = 0f

    /** Time between echo repeats, in milliseconds. */
    @Volatile var echoMs: Float = 375f

    /** 0..1: how much reverb is on the blend. */
    @Volatile var reverb: Float = 0f

    fun clear() {
        echo = 0f
        reverb = 0f
    }
}
