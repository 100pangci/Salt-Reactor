// SPDX-License-Identifier: GPL-3.0-only
// This file is part of Salt Reactor.
// Copyright (C) 2026 Salt Reactor contributors.
// See LICENSE in the project root.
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
