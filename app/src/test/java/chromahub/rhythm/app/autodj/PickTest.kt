/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.autodj

import chromahub.rhythm.app.shared.data.model.BlendFx
import org.junit.Assert.assertEquals
import org.junit.Test

class PickTest {
    @Test
    fun tappingGoesFromAutoToAskedForToRuledOutAndBack() {
        assertEquals(Pick.INCLUDE, Pick.ANY.next())
        assertEquals(Pick.EXCLUDE, Pick.INCLUDE.next())
        assertEquals(Pick.ANY, Pick.EXCLUDE.next())
    }

    @Test
    fun candidatesAreTheOnesAskedForOrElseEverythingNotRuledOut() {
        val all = listOf(4, 8, 16)
        assertEquals(all, Pick.candidates(all, emptyMap()))
        assertEquals(listOf(4, 16), Pick.candidates(all, mapOf(8 to Pick.EXCLUDE)))
        assertEquals(listOf(8), Pick.candidates(all, mapOf(8 to Pick.INCLUDE, 4 to Pick.EXCLUDE)))
        assertEquals(listOf(4, 16), Pick.candidates(all, mapOf(4 to Pick.INCLUDE, 16 to Pick.INCLUDE)))
        assertEquals(emptyList<Int>(), Pick.candidates(all, all.associateWith { Pick.EXCLUDE }))
    }

    @Test
    fun withNothingSetAutoUsesWhatThePairNeeds() {
        assertEquals(BlendFx.ECHO, autoFx(BlendFx.ECHO, false, emptySet(), emptySet(), 0))
        assertEquals(BlendFx.REVERB, autoFx(BlendFx.REVERB, true, emptySet(), emptySet(), 0))
        assertEquals(BlendFx.NONE, autoFx(BlendFx.NONE, true, emptySet(), emptySet(), 0))
    }

    @Test
    fun effectsAskedForAreUsedInTurnWhereTheyFit() {
        val asked = setOf(BlendFx.LOW_SWAP, BlendFx.FILTER_OUT)
        assertEquals(BlendFx.LOW_SWAP, autoFx(BlendFx.NONE, true, asked, emptySet(), 0))
        assertEquals(BlendFx.FILTER_OUT, autoFx(BlendFx.NONE, true, asked, emptySet(), 1))
        assertEquals(BlendFx.LOW_SWAP, autoFx(BlendFx.NONE, true, asked, emptySet(), 2))
        // a band swap needs matched beats: without them only the filter is left
        assertEquals(BlendFx.FILTER_OUT, autoFx(BlendFx.ECHO, false, asked, emptySet(), 0))
        // nothing asked for fits: back to what the pair needs
        assertEquals(BlendFx.ECHO, autoFx(BlendFx.ECHO, false, setOf(BlendFx.LOW_SWAP), emptySet(), 0))
        // the effect the pair needs goes first when it was asked for
        assertEquals(BlendFx.REVERB, autoFx(BlendFx.REVERB, true, setOf(BlendFx.ECHO, BlendFx.REVERB), emptySet(), 0))
    }

    @Test
    fun aRuledOutEffectIsNeverUsed() {
        assertEquals(BlendFx.REVERB, autoFx(BlendFx.ECHO, false, emptySet(), setOf(BlendFx.ECHO), 0))
        assertEquals(BlendFx.FILTER_OUT, autoFx(BlendFx.ECHO, false, emptySet(), setOf(BlendFx.ECHO, BlendFx.REVERB), 0))
        assertEquals(BlendFx.NONE, autoFx(BlendFx.ECHO, false, emptySet(), BlendFx.entries.toSet(), 0))
        assertEquals(BlendFx.FILTER_OUT, autoFx(BlendFx.NONE, true, setOf(BlendFx.ECHO, BlendFx.FILTER_OUT), setOf(BlendFx.ECHO), 0))
    }
}
