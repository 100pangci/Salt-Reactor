// SPDX-License-Identifier: MPL-2.0
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
package io.github.saltreactor.host

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal const val SEGMENT_MS = 4_000L
private const val STEP_MS = 25L
private const val SAMPLE_RATE = 44_100
private const val FFT_SIZE = 2_048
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
    Idle("未播放曲目"), Loading("正在分析当前曲目"), Ready("当前音乐文件"),
    NoLibraryPermission("请授予「读取媒体库」权限"), TrackUnavailable("无法获取当前曲目"),
    NoDecoder("未在 PATH 找到 ffmpeg.exe"), Unsupported("当前曲目没有可分析的本地音频"),
    Failed("无法解码当前曲目")
}

internal data class SpectrumSample(val status: SpectrumStatus, val bands: FloatArray? = null, val energy: Float = 0f)
internal data class SpectrumSegment(val status: SpectrumStatus, val frames: Array<SpectrumSample>? = null) {
    fun at(positionMs: Long): SpectrumSample = frames?.get((positionMs / STEP_MS).toInt()) ?: SpectrumSample(status)
}

/** Keeps a few small slices, not decoded audio or a whole song. A seek skips straight to its new slice. */
internal class FileSpectrum : AutoCloseable {
    private data class Key(val track: Track, val startMs: Long)
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "salt-reactor-file-spectrum").apply { isDaemon = true }
    }
    private val cache = object : LinkedHashMap<Key, SpectrumSegment>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, SpectrumSegment>?) = size > 3
    }
    private var pending: Key? = null
    private var task: Future<*>? = null
    private var process: Process? = null
    private var generation = 0L
    private var track: Track? = null
    private var closed = false
    private var revision = -1L
    private var failure: SpectrumSegment? = null

    @Synchronized
    fun sample(frame: PlaybackFrame): SpectrumSample {
        if (closed) return SpectrumSample(SpectrumStatus.Idle)
        val trackChanged = track != frame.track
        if (trackChanged || revision != frame.revision) cancel()
        if (trackChanged) {
            cache.clear()
            failure = null
            track = frame.track
        }
        revision = frame.revision
        val current = track ?: return SpectrumSample(when (frame.trackAccess) {
            TrackAccess.PermissionDenied -> SpectrumStatus.NoLibraryPermission
            TrackAccess.Failed -> SpectrumStatus.TrackUnavailable
            TrackAccess.Available -> SpectrumStatus.Idle
        })
        failure?.let { return SpectrumSample(it.status) }
        val offset = frame.positionMs % SEGMENT_MS
        val key = Key(current, frame.positionMs - offset)
        val segment = cache[key]
        if (segment == null) {
            request(key)
            return SpectrumSample(SpectrumStatus.Loading)
        }
        if (frame.playing && segment.status == SpectrumStatus.Ready && offset >= SEGMENT_MS - 1_000) {
            val next = Key(current, key.startMs + SEGMENT_MS)
            if ((current.durationMs <= 0 || next.startMs < current.durationMs) && next !in cache) request(next)
        }
        return segment.at(offset)
    }

    private fun request(key: Key) {
        if (pending == key) return
        cancel()
        val ticket = generation
        pending = key
        task = worker.submit {
            val segment = runCatching {
                analyseSegment(key.track.path, key.startMs) { child ->
                    synchronized(this) {
                        if (ticket != generation) child.destroyForcibly() else process = child
                    }
                }
            }.getOrElse { SpectrumSegment(SpectrumStatus.Failed) }
            synchronized(this) {
                if (ticket == generation) {
                    process = null
                    pending = null
                    // A permanent failure is per track, not per slice: don't launch a decoder every four seconds.
                    failure = segment.takeUnless { it.status == SpectrumStatus.Ready }
                    cache[key] = segment
                }
            }
        }
    }

    private fun cancel() {
        generation++
        pending = null
        task?.cancel(true)
        task = null
        process?.destroyForcibly()
        process = null
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        cancel()
        cache.clear()
        worker.shutdownNow()
    }
}

private val extensions = setOf("mp3", "flac", "wav", "wave", "m4a", "aac", "ogg", "oga", "opus", "wma",
    "aif", "aiff", "aifc", "ape", "wv", "dsf", "dff", "mka", "mp4", "caf", "ac3", "eac3", "tta")

internal fun localAudioPath(raw: String): Path? {
    val path = runCatching { Path.of(raw) }.getOrNull() ?: return null
    // Don't follow URL, UNC, device, playlist or relative paths from player metadata.
    if (!path.isAbsolute || raw.startsWith("\\\\") || raw.startsWith("//")) return null
    val name = path.fileName?.toString() ?: return null
    if (name.substringAfterLast('.', "").lowercase(Locale.ROOT) !in extensions) return null
    return path
}

internal fun ffmpegPath(): Path? {
    val executable = if (File.separatorChar == '\\') "ffmpeg.exe" else "ffmpeg"
    return System.getenv("PATH").orEmpty().split(File.pathSeparatorChar).firstNotNullOfOrNull { part ->
        runCatching { Path.of(part.trim('"')).resolve(executable) }.getOrNull()
            ?.takeIf { it.isAbsolute && Files.isRegularFile(it) && Files.isExecutable(it) }
    }
}

internal fun analyseSegment(rawPath: String, startMs: Long, onProcess: (Process) -> Unit = {}): SpectrumSegment {
    val path = localAudioPath(rawPath)?.takeIf { Files.isRegularFile(it) } ?: return SpectrumSegment(SpectrumStatus.Unsupported)
    val ffmpeg = ffmpegPath() ?: return SpectrumSegment(SpectrumStatus.NoDecoder)
    // Include half an FFT window on each side so frame timestamps refer to the center of the window.
    val marginMs = 50L
    val decodeStart = (startMs - marginMs).coerceAtLeast(0)
    val decodeLength = startMs + SEGMENT_MS + marginMs - decodeStart
    val seconds = { ms: Long -> "${ms / 1000}.${(ms % 1000).toString().padStart(3, '0')}" }
    val formats = "mp3,flac,wav,mov,aac,ogg,asf,aiff,ape,wv,dsf,iff,matroska,webm,caf,ac3,eac3,tta"
    val process = ProcessBuilder(ffmpeg.toString(), "-nostdin", "-hide_banner", "-v", "error",
        "-protocol_whitelist", "file", "-format_whitelist", formats, "-threads", "1", "-filter_threads", "1",
        "-ss", seconds(decodeStart), "-i", path.toString(), "-t", seconds(decodeLength), "-map", "0:a:0",
        "-ac", "1", "-ar", SAMPLE_RATE.toString(), "-f", "s16le", "pipe:1")
        .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val watchdog = process.onExit().orTimeout(5, TimeUnit.SECONDS).exceptionally {
        process.destroyForcibly()
    }
    val pcm: ByteArray
    try {
        onProcess(process)
        process.outputStream.close()
        val maxBytes = ((decodeLength * SAMPLE_RATE / 1000 + 1) * 2).toInt()
        pcm = process.inputStream.use { it.readNBytes(maxBytes) }
        if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) throw IOException("Audio decoder failed")
    } finally {
        watchdog.cancel(false)
        if (process.isAlive) process.destroyForcibly()
    }
    val fft = SpectrumTransform()
    val frames = Array((SEGMENT_MS / STEP_MS).toInt()) { index ->
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val sample = ((startMs - decodeStart + STEP_MS * index) * SAMPLE_RATE / 1000).toInt()
        fft.transform(pcm, sample - FFT_SIZE / 2)
    }
    return SpectrumSegment(SpectrumStatus.Ready, frames)
}

private class SpectrumTransform {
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

    fun transform(pcm: ByteArray, offset: Int): SpectrumSample {
        var sumSquares = 0.0
        for (i in 0 until FFT_SIZE) {
            val byte = (offset + i) * 2
            val sample = if (byte >= 0 && byte + 1 < pcm.size)
                (pcm[byte].toInt() and 0xff) or (pcm[byte + 1].toInt() shl 8) else 0
            val normalized = sample / 32_768.0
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
