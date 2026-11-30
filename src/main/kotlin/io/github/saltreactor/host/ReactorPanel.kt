// SPDX-License-Identifier: GPL-3.0-only
// This file is part of Salt Reactor.
// Copyright (C) 2026 Salt Reactor contributors.
// See LICENSE in the project root.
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Picture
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

private fun ReactorFrame.isResting() = lifts.all { it == 0f } && gapExposure.all { it == 0f }

private fun advanceFrame(
    old: ReactorFrame, target: FloatArray?, playing: Boolean, reset: Boolean, config: PanelSettings, elapsedFrames: Float
): ReactorFrame {
    val blend = (.45f + config.smoothing * .53f).pow(elapsedFrames)
    val lifts = FloatArray(BAND_COUNT) { i ->
        val drive = (target?.get(i) ?: 0f).pow(1.7f) * config.gain
        val value = if (reset) drive else old.lifts[i] * blend + drive * (1 - blend)
        if (value < .001f) 0f else value
    }
    val envelope = GapLightEnvelope(elapsedFrames * (1000f / 60f))
    val exposure = FloatArray(BAND_COUNT) { i ->
        val light = if (playing) cherenkovExposure(rodResponse(lifts[i])) else 0f
        envelope.advance(if (reset) 0f else old.gapExposure[i], light)
    }
    return if (lifts.contentEquals(old.lifts) && exposure.contentEquals(old.gapExposure)) old
    else ReactorFrame(lifts, exposure)
}

private val reactorRenderDispatcher = Dispatchers.Default.limitedParallelism(1)

@Composable
internal fun ReactorPanel(clock: PlaybackClock, settings: PanelSettings, modifier: Modifier = Modifier) {
    val source = remember(clock) { ProcessLoopbackSpectrum() }
    DisposableEffect(source) { onDispose { source.close() } }
    var drawing by remember(source) { mutableStateOf<Picture?>(null) }
    var status by remember(source) { mutableStateOf(SpectrumStatus.Idle) }
    var panelSize by remember { mutableStateOf(IntSize.Zero) }
    val currentSettings by rememberUpdatedState(settings)
    val panelDensity by rememberUpdatedState(LocalDensity.current.density)
    LaunchedEffect(source) {
        var previous = 0L
        var revision = -1L
        var frame = ReactorFrame()
        var lastRenderedFrame: ReactorFrame? = null
        var lastSize = IntSize.Zero
        var lastDensity = 0f
        var lastGapLight = false
        var scene: ReactorScene? = null
        var pending: Picture? = null
        try {
            while (isActive) {
                val now = withFrameNanos { it }
                val config = currentSettings
                val interval = 1_000_000_000L / config.fps
                if (previous != 0L && now - previous + 1_000_000 < interval) continue
                val size = panelSize
                if (size.width <= 0 || size.height <= 0) {
                    delay(100)
                    continue
                }
                val elapsedFrames = if (previous == 0L) 1f else ((now - previous) / 16_666_667f).coerceIn(.1f, 30f)
                previous = now
                val playback = clock.snapshot()
                val sample = source.sample(playback)
                status = sample.status
                val target = sample.bands.takeIf { playback.playing }
                if (target != null || !frame.isResting()) {
                    frame = advanceFrame(frame, target, playback.playing, revision != playback.revision, config, elapsedFrames)
                }
                // A seek or track change invalidates the PCM window the last frame came from.
                if (revision != playback.revision) source.reset()
                revision = playback.revision
                val density = panelDensity
                if (frame !== lastRenderedFrame || size != lastSize || density != lastDensity || config.bloom != lastGapLight) {
                    // Wait for one render at a time. The next iteration samples the current playback position.
                    withContext(reactorRenderDispatcher) {
                        val renderer = scene ?: ReactorScene().also { scene = it }
                        pending = renderer.record(size.width, size.height, density, frame, config.bloom)
                    }
                    val oldDrawing = drawing
                    drawing = pending
                    pending = null
                    oldDrawing?.close()
                    lastRenderedFrame = frame
                    lastSize = size
                    lastDensity = density
                    lastGapLight = config.bloom
                }
                if (target == null && frame.isResting()) delay(if (sample.status == SpectrumStatus.Connecting) 25 else 100)
            }
        } finally {
            // A cancelled dispatch can still finish recording before control returns here.
            pending?.close()
            drawing?.close()
            drawing = null
            scene?.close()
        }
    }

    Box(modifier.clipToBounds().semantics {
        contentDescription = "椒盐反应堆，当前音乐可视化。"
    }) {
        Canvas(Modifier.fillMaxSize().onSizeChanged { panelSize = it }) {
            val picture = drawing ?: return@Canvas
            drawIntoCanvas { it.skiaCanvas.drawPicture(picture) }
        }
        if (status != SpectrumStatus.Ready) {
            BasicText(status.description, Modifier.align(Alignment.BottomCenter).padding(horizontal = 10.dp),
                style = TextStyle(color = Color(0xFFE0E8FF), fontSize = 11.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
