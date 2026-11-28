// SPDX-License-Identifier: MPL-2.0
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
package io.github.saltreactor.host

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.pow

/** A brief peak or trough should not become a flash in the blue light. */
internal class GapLightEnvelope(elapsedMs: Float) {
    private val rise = .5f.pow(elapsedMs / 65f)
    private val fall = .5f.pow(elapsedMs / 170f)

    fun advance(previous: Float, target: Float): Float {
        val retain = if (target > previous) rise else fall
        val next = target + (previous - target) * retain
        return if (target == 0f && next < .002f) 0f else next
    }
}

@Composable
internal fun ReactorPanel(clock: PlaybackClock, settings: PanelSettings, modifier: Modifier = Modifier) {
    val source = remember(clock) { FileSpectrum() }
    val renderer = remember { ReactorScene() }
    DisposableEffect(source) { onDispose { source.close() } }
    DisposableEffect(renderer) { onDispose { renderer.close() } }
    var frame by remember(source) { mutableStateOf(ReactorFrame()) }
    var status by remember(source) { mutableStateOf(SpectrumStatus.Idle) }
    val currentSettings by rememberUpdatedState(settings)
    LaunchedEffect(source) {
        var previous = 0L
        var revision = -1L
        while (isActive) {
            val now = withFrameNanos { it }
            val config = currentSettings
            val interval = 1_000_000_000L / config.fps
            if (previous != 0L && now - previous + 1_000_000 < interval) continue
            val elapsedFrames = if (previous == 0L) 1f else ((now - previous) / 16_666_667f).coerceIn(.1f, 30f)
            previous = now
            val playback = clock.snapshot()
            val sample = source.sample(playback)
            status = sample.status
            val reset = revision != playback.revision
            revision = playback.revision
            val blend = (.45f + config.smoothing * .53f).pow(elapsedFrames)
            val old = frame
            val target = sample.bands.takeIf { playback.playing }
            val lifts = FloatArray(BAND_COUNT) { i ->
                val drive = (target?.get(i) ?: 0f).pow(1.7f) * config.gain
                val value = if (reset) drive else old.lifts[i] * blend + drive * (1 - blend)
                if (value < .001f) 0f else value
            }
            val envelope = GapLightEnvelope(elapsedFrames * (1000f / 60f))
            val exposure = FloatArray(BAND_COUNT) { i ->
                val light = if (playback.playing) cherenkovExposure(rodResponse(lifts[i])) else 0f
                envelope.advance(if (reset) 0f else old.gapExposure[i], light)
            }
            if (!lifts.contentEquals(old.lifts) || !exposure.contentEquals(old.gapExposure)) {
                frame = ReactorFrame(lifts, exposure)
            }
            if (!playback.playing && lifts.all { it == 0f } && exposure.all { it == 0f }) delay(100)
        }
    }

    Box(modifier.clipToBounds().semantics {
        contentDescription = "椒盐反应堆，当前音乐可视化。"
    }) {
        Canvas(Modifier.fillMaxSize()) {
            drawIntoCanvas { renderer.draw(it.skiaCanvas, size.width, size.height, density, frame, settings.bloom) }
        }
        if (status != SpectrumStatus.Ready) {
            BasicText(status.description, Modifier.align(Alignment.BottomCenter).padding(horizontal = 10.dp),
                style = TextStyle(color = Color(0xFFE0E8FF), fontSize = 11.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
