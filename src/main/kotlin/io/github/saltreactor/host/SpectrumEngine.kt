// SPDX-License-Identifier: GPL-3.0-only
// This file is part of Salt Reactor.
// Copyright (C) 2026 Salt Reactor contributors.
// See LICENSE in the project root.
package io.github.saltreactor.host

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal const val SAMPLE_RATE = 44_100
internal const val FFT_SIZE = 2_048
/** 25 ms of 44.1 kHz audio, the analysis hop used by the file-backed pipeline before 3.0. */
internal const val STEP_SAMPLES = 1_103
private const val MAX_HZ = 16_000.0
private const val MIN_HZ = 45.0

// All rods at the same radius sample the same three adjacent FFT bins, as in the original.
internal val CORE_RADII_SQUARED = buildSet {
    for (x in 0..CORE_RADIUS) for (z in 0..CORE_RADIUS) {
        val radius = x * x + z * z
        if (radius <= CORE_RADIUS * CORE_RADIUS) add(radius)
    }
}.sorted().toIntArray()
internal val BAND_COUNT: Int get() = CORE_RADII_SQUARED.size

internal fun bandFrequency(band: Int): Double =
    MIN_HZ * (MAX_HZ / MIN_HZ).pow(sqrt(CORE_RADII_SQUARED[band].toDouble()) / CORE_RADIUS)

internal enum class SpectrumStatus(val description: String) {
    Idle("未播放曲目"), Connecting("正在连接播放器音频"), Ready("正在接收播放器音频"),
    NoLibraryPermission("请授予「读取媒体库」权限"), TrackUnavailable("无法获取当前曲目"),
    Unavailable("未收到播放器音频（独占或 ASIO 模式可能不可用）"),
    Failed("无法启动播放器音频采集")
}

internal data class SpectrumSample(val status: SpectrumStatus, val bands: FloatArray? = null, val energy: Float = 0f)

/**
 * Streaming spectrum over mono s16le PCM. Keeps only the latest FFT window; a frame is
 * produced every 25 ms of audio, matching the cadence the reactor animation expects.
 */
internal class PcmSpectrum {
    private val ring = FloatArray(FFT_SIZE)
    private val window = FloatArray(FFT_SIZE)
    private val transform = SpectrumTransform()
    private var writeIndex = 0
    private var totalSamples = 0L
    private var transformedAt = 0L
    private var pendingByte = -1
    private var latest = SpectrumSample(SpectrumStatus.Connecting)

    @Synchronized
    fun push(bytes: ByteArray, length: Int) {
        var index = 0
        if (pendingByte >= 0 && index < length) {
            val low = pendingByte
            pendingByte = -1
            accept((low or ((bytes[index].toInt() and 0xff) shl 8)).toShort() / 32_768f)
            index++
        }
        while (index + 1 < length) {
            accept(((bytes[index].toInt() and 0xff) or (bytes[index + 1].toInt() shl 8)).toShort() / 32_768f)
            index += 2
        }
        if (index < length) pendingByte = bytes[index].toInt() and 0xff
    }

    private fun accept(sample: Float) {
        ring[writeIndex] = sample
        writeIndex = (writeIndex + 1) % FFT_SIZE
        totalSamples++
        if (totalSamples >= FFT_SIZE && totalSamples - transformedAt >= STEP_SAMPLES) {
            transformedAt = totalSamples
            for (i in 0 until FFT_SIZE) window[i] = ring[(writeIndex + i) % FFT_SIZE]
            latest = transform.transform(window)
        }
    }

    @Synchronized fun latest(): SpectrumSample = latest

    /** Drops the window after a seek or track change; the last frame stays visible for one hop. */
    @Synchronized
    fun reset() {
        ring.fill(0f)
        writeIndex = 0
        totalSamples = 0
        transformedAt = 0
        pendingByte = -1
    }
}

internal class SpectrumTransform {
    private val window = DoubleArray(FFT_SIZE) {
        val phase = 2 * PI * it / FFT_SIZE
        .42 - .5 * cos(phase) + .08 * cos(2 * phase)
    }
    private val reversed = IntArray(FFT_SIZE) { Integer.reverse(it) ushr (32 - Integer.numberOfTrailingZeros(FFT_SIZE)) }
    private val cosine = DoubleArray(FFT_SIZE / 2) { cos(-2 * PI * it / FFT_SIZE) }
    private val sine = DoubleArray(FFT_SIZE / 2) { sin(-2 * PI * it / FFT_SIZE) }
    private val bins = IntArray(BAND_COUNT) {
        (bandFrequency(it) * FFT_SIZE / SAMPLE_RATE).roundToInt().coerceIn(1, FFT_SIZE / 2 - 2)
    }
    private val real = DoubleArray(FFT_SIZE)
    private val imag = DoubleArray(FFT_SIZE)

    fun transform(samples: FloatArray): SpectrumSample {
        var sumSquares = 0.0
        for (i in 0 until FFT_SIZE) {
            val normalized = samples[i].toDouble()
            sumSquares += normalized * normalized
            real[reversed[i]] = normalized * window[i]
            imag[reversed[i]] = 0.0
        }
        var len = 2
        while (len <= FFT_SIZE) {
            val half = len / 2
            val step = FFT_SIZE / len
            for (start in 0 until FFT_SIZE step len) for (j in 0 until half) {
                val a = start + j
                val b = a + half
                val w = j * step
                val r = real[b] * cosine[w] - imag[b] * sine[w]
                val i = real[b] * sine[w] + imag[b] * cosine[w]
                real[b] = real[a] - r
                imag[b] = imag[a] - i
                real[a] += r
                imag[a] += i
            }
            len *= 2
        }
        val bands = FloatArray(BAND_COUNT) { band ->
            val bin = bins[band]
            (normalizedBin(bin - 1) + normalizedBin(bin) + normalizedBin(bin + 1)) / 3
        }
        return SpectrumSample(SpectrumStatus.Ready, bands, sqrt(sumSquares / FFT_SIZE).toFloat())
    }

    private fun normalizedBin(bin: Int): Float {
        val magnitude = hypot(real[bin], imag[bin]) / FFT_SIZE
        val db = 20 * log10(magnitude.coerceAtLeast(1e-9))
        return ((db + 100) / 70).toFloat().coerceIn(0f, 1f)
    }
}
