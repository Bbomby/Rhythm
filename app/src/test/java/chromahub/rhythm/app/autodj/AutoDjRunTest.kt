/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutoDjRunTest {
    @Test
    fun timeLeftComesFromThePaceSoFar() {
        // 20 of 80 songs in one minute: three more minutes
        assertEquals(3, AutoDjRun.minutesLeft(AutoDj.Progress(20, 80), 0, 0, 60_000))
        // rounded up, and never below one
        assertEquals(1, AutoDjRun.minutesLeft(AutoDj.Progress(79, 80), 0, 0, 60_000))
        assertEquals(2, AutoDjRun.minutesLeft(AutoDj.Progress(40, 80), 0, 0, 61_000))
    }

    @Test
    fun noEstimateBeforeThereIsSomethingToGoBy() {
        assertNull(AutoDjRun.minutesLeft(AutoDj.Progress(0, 0), 0, 0, 60_000))
        assertNull(AutoDjRun.minutesLeft(AutoDj.Progress(2, 80), 0, 0, 60_000))
        assertNull(AutoDjRun.minutesLeft(AutoDj.Progress(10, 80), 0, 0, 3_000))
        assertNull(AutoDjRun.minutesLeft(AutoDj.Progress(80, 80), 0, 0, 60_000))
    }

    @Test
    fun theEstimateFollowsTheRecentPaceNotTheQuickStart() {
        // 700 cached songs flew by in 10 s, then new ones take 3 s each: 60 left is 3 minutes, not seconds
        var st = AutoDjRun.State(progress = AutoDj.Progress(0, 784))
        st = st.advance(AutoDj.Progress(700, 784), 10_000)
        var now = 10_000L
        var done = 700
        repeat(24) {
            now += 3_000
            done += 1
            st = st.advance(AutoDj.Progress(done, 784), now)
        }
        val left = AutoDjRun.minutesLeft(st.progress!!, st.paceDone, st.paceAtMs, now)
        assertEquals(3, left)
    }
}
