// SPDX-License-Identifier: GPL-3.0-only
// This file is part of Salt Reactor.
// Copyright (C) 2026 Salt Reactor contributors.
// See LICENSE in the project root.
package io.github.saltreactor.host

// These class names refer to the call sites and renderers in the Windows player builds.
internal enum class PlayerHostVersion(
    val version: String,
    val playerScreen: String,
    val playerLyrics: String,
    val audioVisualizer: String,
    val itemSlider: String,
    val slider: String,
    val sliderMethod: String,
    val seekBarPreference: String
) {
    V1_19_3(
        version = "1.19.3",
        playerScreen = "androidx.compose.ui.ё",
        playerLyrics = "androidx.compose.ui.ნ",
        audioVisualizer = "androidx.compose.ui.Ā",
        itemSlider = "androidx.compose.ui.ࠤ",
        slider = "androidx.compose.ui.ݴ",
        sliderMethod = "Ϳ",
        seekBarPreference = "androidx.compose.ui.ݻ\$Ԫ"
    ),
    V1_20_0(
        version = "1.20.0",
        playerScreen = "androidx.compose.ui.Ɉ",
        playerLyrics = "androidx.compose.ui.Ѕ",
        audioVisualizer = "androidx.compose.ui.Ӡ",
        itemSlider = "com.moriafly.salt.ui.ItemKt",
        slider = "com.moriafly.salt.ui.SliderKt",
        sliderMethod = "Slider",
        seekBarPreference = "androidx.compose.ui.Ź\$Ԫ"
    );

    companion object {
        val supportedVersions: String get() = entries.joinToString("、") { it.version }

        fun current(): PlayerHostVersion {
            val version = System.getProperty("jpackage.app-version")
            return entries.firstOrNull { it.version == version }
                ?: error("Unsupported Salt Player for Windows version: $version")
        }
    }
}
