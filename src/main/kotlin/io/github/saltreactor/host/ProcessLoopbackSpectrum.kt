// SPDX-License-Identifier: GPL-3.0-only
// This file is part of Salt Reactor.
// Copyright (C) 2026 Salt Reactor contributors.
// See LICENSE in the project root.
package io.github.saltreactor.host

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

/**
 * Reads the host's own playback output through the bundled WASAPI process-loopback helper.
 * The helper follows this process tree only, so microphones, system sounds and other
 * applications never reach the reactor.
 */
internal class ProcessLoopbackSpectrum : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "salt-reactor-audio").apply { isDaemon = true }
    }
    private val pcm = PcmSpectrum()
    @Volatile private var failed = false
    @Volatile private var receivedAt = System.nanoTime()
    @Volatile private var process: Process? = null
    @Volatile private var closed = false

    init {
        worker.submit {
            runCatching { capture() }.onFailure { error ->
                if (!closed) {
                    failed = true
                    logger.log(System.Logger.Level.WARNING, "Could not read the player's audio output", error)
                }
            }
        }
    }

    fun sample(frame: PlaybackFrame): SpectrumSample {
        if (closed) return SpectrumSample(SpectrumStatus.Idle)
        when (frame.trackAccess) {
            TrackAccess.PermissionDenied -> return SpectrumSample(SpectrumStatus.NoLibraryPermission)
            TrackAccess.Failed -> return SpectrumSample(SpectrumStatus.TrackUnavailable)
            TrackAccess.Available -> Unit
        }
        if (failed) return SpectrumSample(SpectrumStatus.Failed)
        val latest = pcm.latest()
        val now = System.nanoTime()
        if (latest.bands == null) {
            // The helper can activate without producing packets (no playback, or exclusive output).
            if (frame.playing && now - receivedAt > 1_500_000_000) return SpectrumSample(SpectrumStatus.Unavailable)
            return SpectrumSample(if (frame.track == null && !frame.playing) SpectrumStatus.Idle else SpectrumStatus.Connecting)
        }
        // Paused playback may legitimately stop producing packets; only complain while playing.
        if (frame.playing && now - receivedAt > 700_000_000) return SpectrumSample(SpectrumStatus.Unavailable)
        if (!frame.playing && frame.track == null) return SpectrumSample(SpectrumStatus.Idle)
        return latest
    }

    /** Drops stale PCM after a seek or track change so the next window reflects the new audio. */
    fun reset() = pcm.reset()

    private fun capture() {
        val executable = SpectrumHelper.executable()
        val child = ProcessBuilder(executable.toString(), ProcessHandle.current().pid().toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        synchronized(this) {
            if (closed) {
                child.destroy()
                return
            }
            process = child
        }
        child.inputStream.use { input ->
            val header = readHeader(input) ?: throw IOException("Audio helper exited before reporting readiness")
            if (header != PROTOCOL_HEADER) throw IOException("Unexpected audio helper protocol: $header")
            receivedAt = System.nanoTime()
            val buffer = ByteArray(4_096)
            while (!closed) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) {
                    pcm.push(buffer, read)
                    receivedAt = System.nanoTime()
                }
            }
        }
        if (!closed) throw IOException("Audio helper stopped unexpectedly")
    }

    private fun readHeader(input: InputStream): String? {
        val bytes = ByteArray(32)
        var length = 0
        while (length < bytes.size) {
            val next = input.read()
            if (next < 0) return null
            if (next == '\n'.code) return String(bytes, 0, length, Charsets.US_ASCII)
            bytes[length++] = next.toByte()
        }
        return null
    }

    override fun close() {
        val child = synchronized(this) {
            if (closed) return
            closed = true
            process
        }
        child?.destroy()
        worker.shutdownNow()
    }

    private companion object {
        private val logger = System.getLogger("SaltReactor")
        private const val PROTOCOL_HEADER = "SRSP1 44100 1"
    }
}

private object SpectrumHelper {
    private val directory by lazy {
        Files.createTempDirectory("salt-reactor-audio-${ProcessHandle.current().pid()}-").also { folder ->
            Runtime.getRuntime().addShutdownHook(Thread { folder.toFile().deleteRecursively() })
        }
    }

    @Synchronized
    fun executable(): Path {
        val target = directory.resolve("salt-reactor-spectrum.exe")
        if (!Files.exists(target)) {
            SpectrumHelper::class.java.getResourceAsStream("/native/salt-reactor-spectrum.exe").use { input ->
                checkNotNull(input) { "The package does not contain the audio helper" }
                Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        return target
    }
}
