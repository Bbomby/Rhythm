/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/** Fully expanded modal sheet state, the way the rest of Rhythm creates its sheets. */
@Composable
internal fun rememberVizSheetState(): SheetState =
    rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))

/** State-based Material 3 slider (the value-based overload is deprecated). */
@Composable
internal fun VizSlider(value: Float, onValueChange: (Float) -> Unit, range: ClosedFloatingPointRange<Float> = 0f..1f) {
    val state = remember(range) { SliderState(value = value, trackRange = range) }
    state.value = value
    Slider(state = state, onValueChange = onValueChange)
}
