/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import chromahub.rhythm.app.infrastructure.service.player.PreloadController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CueSetTest {
    @Test
    fun onlyTheNextFewSongsAreHandedToThePreloader() {
        assertEquals(1..3, PreloadController.windowIndices(current = 0, limit = 3, size = 1024))
        assertEquals(1022..1023, PreloadController.windowIndices(current = 1021, limit = 3, size = 1024))
        assertTrue(PreloadController.windowIndices(current = 1023, limit = 3, size = 1024).isEmpty())
        assertTrue(PreloadController.windowIndices(current = -1, limit = 3, size = 10).isEmpty())
        assertTrue(PreloadController.windowIndices(current = 0, limit = 0, size = 10).isEmpty())
    }
}
