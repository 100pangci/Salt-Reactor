// SPDX-License-Identifier: GPL-3.0-only
// This file is part of Salt Reactor.
// Copyright (C) 2026 Salt Reactor contributors.
// See LICENSE in the project root.
@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package io.github.saltreactor.host

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.lang.reflect.Method

internal object NowPlayingHost {
    fun install(clock: PlaybackClock, settings: () -> PanelSettings, reactorOnly: () -> Boolean): HookHandle {
        val target = checkNotNull(HostHooks.current.getOrThrow().lyrics) { "No unique compatible lyrics call site" }
        val original = target.callee.resolve()
        val active = mutableStateOf(true)
        val hook = WorkshopApi.hookRegistrar.replaceComposable(
            className = target.callee.className,
            methodName = target.callee.name,
            inClass = target.caller,
            parameterTypes = target.parameterTypes(original)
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
    fun installBarsVisibility(isHidden: () -> Boolean): HookHandle {
        val target = checkNotNull(HostHooks.current.getOrThrow().bars) { "No unique compatible horizontal visualizer" }
        return WorkshopApi.hookRegistrar.hookMethod(
            className = target.className,
            methodName = target.name,
            parameterTypes = target.resolve().parameterTypes.map { it.name },
            callback = object : MethodHook() {
                override fun before(call: MethodHookParam) {
                    // Read Compose state during drawing, so changing the preference invalidates both passes.
                    if (isHidden()) call.setResult(Unit)
                }
            }
        )
    }
}
