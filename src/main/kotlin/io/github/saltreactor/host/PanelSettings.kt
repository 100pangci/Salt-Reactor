// SPDX-License-Identifier: MPL-2.0
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
package io.github.saltreactor.host

import kotlin.math.roundToInt

// Salt Player's Workshop sliders supply continuous values; apply the visible unit here.
internal fun tenthStep(value: Float, min: Float, max: Float): Float =
    (value.coerceIn(min, max) * 10).roundToInt() / 10f

internal data class PanelSettings(
    val gain: Float = 1.4f,
    val smoothing: Float = 0.75f,
    val fps: Int = 60,
    val bloom: Boolean = true
)
