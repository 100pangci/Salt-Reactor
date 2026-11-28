// SPDX-License-Identifier: MPL-2.0
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package io.github.saltreactor.host

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.lang.reflect.Method

internal object NowPlayingHost {
    // Windows 1.19.3: PlayerLyrics(Modifier, visible) inside PlayerScreen's lyrics panel.
    private const val PLAYER_SCREEN = "androidx.compose.ui.ё"
    private const val PLAYER_LYRICS = "androidx.compose.ui.ნ"
    private const val AUDIO_VISUALIZER = "androidx.compose.ui.Ā"
    private const val DRAW = "Ϳ"

    fun install(clock: PlaybackClock, settings: () -> PanelSettings, reactorOnly: () -> Boolean): HookHandle {
        val original = Class.forName(PLAYER_LYRICS).getMethod(
            DRAW, Modifier::class.java, Boolean::class.javaPrimitiveType, Composer::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        )
        val active = mutableStateOf(true)
        val hook = WorkshopApi.hookRegistrar.replaceComposable(
            className = PLAYER_LYRICS,
            methodName = DRAW,
            inClass = PLAYER_SCREEN,
            parameterTypes = listOf(Modifier::class.java.name, "boolean")
        ) { call ->
            val slot = call.argument<Modifier>(0)
            val visible = call.argument<Boolean>(1)
            val installed = active.value
            val only = installed && reactorOnly()
            if (!installed || !visible) {
                // Let the host finish its exit animation in overlay mode, without decoding audio.
                if (!only) NativeLyrics(original, slot, visible)
            } else {
                Box(slot) {
                    ReactorPanel(clock, settings(), Modifier.fillMaxSize().padding(12.dp).graphicsLayer {
                        alpha = if (only) 1f else .42f
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    })
                    if (!only) NativeLyrics(original, Modifier.fillMaxSize(), visible = true)
                }
            }
        }
        return object : HookHandle {
            override fun unhook() {
                active.value = false
                hook.close()
            }
        }
    }

    // Only the call site is replaced, so the host renderer can still compose its native lyrics.
    @Composable
    private fun NativeLyrics(original: Method, modifier: Modifier, visible: Boolean) {
        original.invoke(null, modifier, visible, currentComposer, 0, 0)
    }

    // Both the glow and the line pass use this non-composable draw helper, only called by the
    // horizontal visualizer used in PlayerScreen. The circular cover uses a different overload.
    fun installBarsVisibility(isHidden: () -> Boolean): HookHandle = WorkshopApi.hookRegistrar.hookMethod(
        className = AUDIO_VISUALIZER,
        methodName = DRAW,
        parameterTypes = listOf(
            "float", "float", "float", Animatable::class.java.name, MutableState::class.java.name,
            MutableState::class.java.name, DrawScope::class.java.name, "boolean"
        ),
        callback = object : MethodHook() {
            override fun before(call: MethodHookParam) {
                // Read Compose state during drawing, so changing the preference invalidates both passes.
                if (isHidden()) call.setResult(Unit)
            }
        }
    )
}
