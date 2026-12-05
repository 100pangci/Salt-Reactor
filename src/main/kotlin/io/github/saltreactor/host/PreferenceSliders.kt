// SPDX-License-Identifier: GPL-3.0-only
// This file is part of Salt Reactor.
// Copyright (C) 2026 Salt Reactor contributors.
// See LICENSE in the project root.
@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package io.github.saltreactor.host

import androidx.compose.runtime.currentComposer
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.hook.HookHandle
import java.lang.reflect.Method
import java.nio.file.Path
import kotlin.math.roundToInt

internal fun tenthSliderSteps(min: Float, max: Float): Int = ((max - min) * 10).roundToInt() - 1

/** Workshop JSON omits steps, but ItemSlider forwards them to Slider. */
internal object PreferenceSliders {
    private const val RANGE = 4
    private const val STEPS = 5
    private val ranges = mapOf("gain" to .3f..3f, "smoothing" to 0f..95f)

    fun install(config: ConfigHelper): HookHandle {
        val target = checkNotNull(HostHooks.current.getOrThrow().sliders) { "No unique compatible Workshop slider" }
        val ownConfig = config.getConfigPath().toAbsolutePath().normalize()
        val original = target.call.callee.resolve()
        val preferenceKey = target.preferenceKey.resolve()
        return WorkshopApi.hookRegistrar.replaceComposable(
            className = target.call.callee.className,
            methodName = target.call.callee.name,
            inClass = target.call.caller,
            parameterTypes = target.call.parameterTypes(original)
        ) { call ->
            // The native ItemSlider passes every argument explicitly (default mask zero).
            val args = call.arguments.toTypedArray()
            applySteps(args, ownConfig, preferenceKey)
            original.invoke(null, *args, currentComposer, 0, 0)
        }
    }

    // The native ItemSlider formats its label from the saved float. Migrate only legacy
    // fractional values, preserving the nearest step already used by the animation.
    fun normalizeSavedValues(config: ConfigHelper) {
        var changed = false
        for ((key, range) in ranges) {
            val value = config.get<Any?>(key, range.start)?.toString()?.toFloatOrNull()?.takeIf(Float::isFinite) ?: continue
            val rounded = tenthStep(value, range.start, range.endInclusive)
            if (value != rounded) {
                config.set(key, rounded)
                changed = true
            }
        }
        if (changed) check(config.save()) { "Could not save reactor slider values" }
    }

    private fun applySteps(args: Array<Any?>, configPath: Path, preferenceKey: Method) {
        @Suppress("UNCHECKED_CAST")
        val onChange = args[1] as? (Float) -> Unit ?: return
        val range = matchingRange(onChange, configPath, preferenceKey) ?: return
        if (args[RANGE] != range) return
        val value = (args[0] as? Float)?.takeIf(Float::isFinite) ?: return
        val min = range.start
        val max = range.endInclusive
        var lastValue = value
        args[0] = tenthStep(value, min, max)
        args[1] = { next: Float ->
            if (next.isFinite()) {
                val rounded = tenthStep(next, min, max)
                if (rounded != lastValue) {
                    onChange(rounded)
                    lastValue = rounded
                }
            }
        }
        args[STEPS] = tenthSliderSteps(min, max)
    }

    // Only the Workshop callback for our own config file and the two numeric keys is changed.
    // If the host changes the closure shape, preserve every slider's original behavior.
    private fun matchingRange(callback: (Float) -> Unit, configPath: Path, key: Method): ClosedFloatingPointRange<Float>? =
        runCatching {
            val fields = callback.javaClass.declaredFields
            val configField = fields.singleOrNull { it.type == ConfigHelper::class.java } ?: return null
            if (!configField.trySetAccessible()) return null
            val config = configField.get(callback) as? ConfigHelper ?: return null
            if (config.getConfigPath().toAbsolutePath().normalize() != configPath) return null
            val preference = fields.singleOrNull { it.type.isAssignableFrom(key.declaringClass) } ?: return null
            if (!preference.trySetAccessible()) return null
            val model = preference.get(callback)
            if (!key.declaringClass.isInstance(model)) return null
            ranges[key.invoke(model) as? String]
        }.getOrNull()
}
