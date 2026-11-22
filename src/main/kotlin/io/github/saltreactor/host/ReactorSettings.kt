/*
 * Salt Reactor - 资源配置模型。
 * SPDX-License-Identifier: MIT
 *
 * 插件设置与 WebGL 设置是同一份数据：preference_config.json 写入 reactor.json，
 * 插件读取后通过控制管道下发给原生窗口，桥接层再交给 app.js 的原生状态。
 */
package io.github.saltreactor.host

internal data class ReactorSettings(
    val gain: Double = DEFAULT_GAIN,
    val smoothing: Double = DEFAULT_SMOOTHING,
    val bloom: Boolean = true,
    val fps: Int = DEFAULT_FPS,
    val alwaysOnTop: Boolean = false,
    val fullscreen: Boolean = false,
    val audioSource: String = SOURCE_PROCESS
) {
    fun toJson(): String = buildString {
        append("{\"gain\":").append(formatNumber(gain))
        append(",\"smoothing\":").append(formatNumber(smoothing))
        append(",\"bloom\":").append(bloom)
        append(",\"fps\":").append(fps)
        append(",\"alwaysOnTop\":").append(alwaysOnTop)
        append(",\"fullscreen\":").append(fullscreen)
        append(",\"audioSource\":\"").append(FlatJson.escape(audioSource)).append('"')
        append('}')
    }

    companion object {
        const val DEFAULT_GAIN = 1.4
        const val DEFAULT_SMOOTHING = 0.75
        const val DEFAULT_FPS = 60
        const val SOURCE_PROCESS = "process"
        const val SOURCE_SYSTEM = "system"

        /** [map] 使用窗口内部单位：smoothing 为 0–0.95 的系数。 */
        fun fromMap(map: Map<String, Any?>): ReactorSettings = ReactorSettings(
            gain = clamp(double(map["gain"], DEFAULT_GAIN), 0.3, 3.0),
            smoothing = clamp(double(map["smoothing"], DEFAULT_SMOOTHING), 0.0, 0.95),
            bloom = bool(map["bloom"], true),
            fps = clamp(int(map["fps"], DEFAULT_FPS), 15, 240),
            alwaysOnTop = bool(map["alwaysOnTop"], false),
            fullscreen = bool(map["fullscreen"], false),
            audioSource = when (string(map["audioSource"], SOURCE_PROCESS)) {
                SOURCE_SYSTEM -> SOURCE_SYSTEM
                else -> SOURCE_PROCESS
            }
        )

        /** 配置界面上的平滑度以 0–95（百分比）保存，换算成窗口内部系数。 */
        fun smoothingFromPercent(percent: Any?): Double =
            clamp(double(percent, DEFAULT_SMOOTHING * 100.0) / 100.0, 0.0, 0.95)

        private fun formatNumber(value: Double): String {
            val rounded = Math.round(value * 1000.0) / 1000.0
            return if (rounded == Math.floor(rounded) && !rounded.isInfinite()) {
                rounded.toLong().toString()
            } else {
                rounded.toString()
            }
        }

        private fun double(value: Any?, fallback: Double): Double = when (value) {
            is Double -> value
            is Float -> value.toDouble()
            is Int -> value.toDouble()
            is Long -> value.toDouble()
            is Number -> value.toDouble()
            is String -> value.toDoubleOrNull() ?: fallback
            else -> fallback
        }

        private fun int(value: Any?, fallback: Int): Int =
            Math.round(double(value, fallback.toDouble())).toInt()

        private fun bool(value: Any?, fallback: Boolean): Boolean = when (value) {
            is Boolean -> value
            is String -> value.equals("true", ignoreCase = true)
            else -> fallback
        }

        private fun string(value: Any?, fallback: String): String = when (value) {
            is String -> value
            null -> fallback
            else -> value.toString()
        }

        private fun clamp(value: Double, min: Double, max: Double): Double =
            when {
                value.isNaN() -> min
                value < min -> min
                value > max -> max
                else -> value
            }

        private fun clamp(value: Int, min: Int, max: Int): Int = value.coerceIn(min, max)
    }
}
