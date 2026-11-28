// SPDX-License-Identifier: MPL-2.0
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package io.github.saltreactor.host

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.Composer
import androidx.compose.runtime.currentComposer
import androidx.compose.ui.Modifier
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.hook.HookHandle
import java.lang.reflect.Method
import java.nio.file.Path
import kotlin.math.roundToInt

internal fun tenthSliderSteps(min: Float, max: Float): Int = ((max - min) * 10).roundToInt() - 1

/** Windows 1.19.3: Workshop JSON omits steps, but ItemSlider forwards them to Slider. */
internal object PreferenceSliders {
    private const val SLIDER = "androidx.compose.ui.ݴ"
    private const val ITEM_SLIDER = "androidx.compose.ui.ࠤ"
    private const val SEEK_BAR_PREFERENCE = "androidx.compose.ui.ݻ\$Ԫ"
    private const val HOST_METHOD = "Ϳ"
    private const val RANGE = 4
    private const val STEPS = 5
    private val ranges = mapOf("gain" to .3f..3f, "smoothing" to 0f..95f)

    fun install(config: ConfigHelper): HookHandle {
        val ownConfig = config.getConfigPath().toAbsolutePath().normalize()
        val parameters = arrayOf(
            Float::class.javaPrimitiveType!!, Function1::class.java, Modifier::class.java,
            Boolean::class.javaPrimitiveType!!, ClosedFloatingPointRange::class.java,
            Int::class.javaPrimitiveType!!, Function0::class.java, MutableInteractionSource::class.java
        )
        val original = Class.forName(SLIDER).getMethod(
            HOST_METHOD, *parameters, Composer::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        )
        val preferenceKey = Class.forName(SEEK_BAR_PREFERENCE).getMethod(HOST_METHOD)
        return WorkshopApi.hookRegistrar.replaceComposable(
            className = SLIDER,
            methodName = HOST_METHOD,
            inClass = ITEM_SLIDER,
            parameterTypes = parameters.map { it.name }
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
