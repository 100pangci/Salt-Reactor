// SPDX-License-Identifier: MPL-2.0
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package io.github.saltreactor.host

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.PluginPermissionDeniedException
import com.xuncorp.spw.workshop.api.SpwPlugin
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import com.xuncorp.spw.workshop.api.hook.HookHandle
import java.util.function.Consumer

class SaltReactorPlugin(pluginContext: PluginContext) : SpwPlugin(pluginContext) {
    private var manager: ConfigManager? = null
    private var listener: Consumer<ConfigHelper>? = null
    private var hook: HookHandle? = null
    private var barsHook: HookHandle? = null
    private var slidersHook: HookHandle? = null
    private var settings by mutableStateOf(PanelSettings())
    private var reactorOnly by mutableStateOf(false)
    private var hideNativeBars by mutableStateOf(false)

    override fun start() {
        val clock = PlaybackClock()
        playbackClock = clock
        clock.readCurrentTrack { updateTrack(it) }
        runCatching {
            val configManager = WorkshopApi.manager.createConfigManager()
            manager = configManager
            val update = Consumer<ConfigHelper> { config -> updateSettings(config) }
            listener = update
            update.accept(configManager.getConfig(CONFIG_FILE))
            configManager.addConfigChangeListener(CONFIG_FILE, update)
        }.onFailure { logger.log(System.Logger.Level.WARNING, "Could not load 椒盐反应堆 settings", it) }

        runCatching { hook = NowPlayingHost.install(clock, { settings }, { reactorOnly }) }
            .onFailure { error ->
                logger.log(System.Logger.Level.WARNING, "Could not mount 椒盐反应堆 in the player", error)
                val message = if (error is PluginPermissionDeniedException) "请授予 椒盐反应堆「类转换」权限"
                    else "椒盐反应堆 找不到兼容的正在播放界面（支持 Windows 版 1.19.3）"
                runCatching { WorkshopApi.ui.toast(message, WorkshopApi.Ui.ToastType.Warning) }
            }
        if (hook != null) {
            runCatching { barsHook = NowPlayingHost.installBarsVisibility { hideNativeBars } }
                .onFailure { logger.log(System.Logger.Level.WARNING, "Could not control the native visualizer", it) }
        }
        manager?.let { configs ->
            runCatching {
                val config = configs.getConfig(CONFIG_FILE)
                slidersHook = PreferenceSliders.install(config)
                PreferenceSliders.normalizeSavedValues(config)
            }.onFailure { logger.log(System.Logger.Level.WARNING, "Could not add steps to the reactor settings sliders", it) }
        }
    }

    override fun stop() {
        playbackClock = null
        runCatching { slidersHook?.close() }
        slidersHook = null
        runCatching { barsHook?.close() }
        barsHook = null
        runCatching { hook?.close() }
        hook = null
        runCatching { listener?.let { manager?.removeConfigChangeListener(it) } }
        manager = null
        listener = null
    }

    private fun updateSettings(config: ConfigHelper) {
        runCatching {
            fun number(key: String, default: Float): Float = config.get<Any?>(key, default)?.toString()
                ?.toFloatOrNull()?.takeIf(Float::isFinite) ?: default
            settings = PanelSettings(
                gain = tenthStep(number("gain", 1.4f), .3f, 3f),
                smoothing = tenthStep(number("smoothing", 75f), 0f, 95f) / 100,
                fps = number("fps", 60f).toInt().takeIf { it == 30 || it == 60 || it == 120 } ?: 60,
                bloom = config.get("bloom", true)
            )
            reactorOnly = config.get("reactorOnly", false)
            hideNativeBars = config.get("hideNativeBars", false)
        }.onFailure { logger.log(System.Logger.Level.WARNING, "Could not read 椒盐反应堆 settings", it) }
    }

    companion object {
        private val logger = System.getLogger("SaltReactor")
        internal const val CONFIG_FILE = "reactor.json"
        @Volatile internal var playbackClock: PlaybackClock? = null
            private set
    }
}
