// SPDX-License-Identifier: MPL-2.0
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
package io.github.saltreactor.host

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.State
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.PluginPermissionDeniedException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Manifest
import java.util.zip.ZipFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

fun main(args: Array<String>) {
    checkPackage(Path.of(args.single()))
    checkPlaybackClock()
    checkFileSpectrum()
    checkReactorGeometry()
    checkGapLightEnvelope()
    checkPreferenceSteps()
    println("SMOKE: PASS")
}

private fun checkGapLightEnvelope() {
    val at60 = GapLightEnvelope(1000f / 60f)
    check(at60.advance(0f, 0f) == 0f)
    check(at60.advance(0f, 1f) in 0.10f..0.20f) { "A one-frame peak should not flash at full brightness" }
    check(at60.advance(1f, 0f) > .90f) { "A one-frame dropout should not turn off the light" }
    for (fps in listOf(30, 60, 120)) {
        val envelope = GapLightEnvelope(1000f / fps)
        val bright = (1..(fps / 2)).fold(0f) { value, _ -> envelope.advance(value, 1f) }
        check(bright > .99f) { "Sustained lift should stay visibly lit at $fps FPS" }
        val tail = (1..(fps / 2)).fold(bright) { value, _ -> envelope.advance(value, 0f) }
        check(tail in 0.12f..0.14f) { "Fading must take the same amount of time at $fps FPS" }
        check((1..(fps * 2)).fold(tail) { value, _ -> envelope.advance(value, 0f) } == 0f)
    }
    println("SMOKE: blue light rejects short pulses and dropouts, with frame-rate-independent fades")
}

private fun checkPreferenceSteps() {
    check(tenthStep(1.44f, .3f, 3f) == 1.4f)
    check(tenthStep(1.46f, .3f, 3f) == 1.5f)
    check(tenthStep(.1f, .3f, 3f) == .3f && tenthStep(3.2f, .3f, 3f) == 3f)
    check(tenthStep(75.04f, 0f, 95f) == 75f && tenthStep(75.06f, 0f, 95f) == 75.1f)
    check(tenthStep(-.1f, 0f, 95f) == 0f && tenthStep(95.1f, 0f, 95f) == 95f)
    check(tenthSliderSteps(.3f, 3f) == 26 && tenthSliderSteps(0f, 95f) == 949)
    println("SMOKE: gain and smoothing use 0.1 increments in both slider ranges")
}

private fun checkPackage(path: Path) = ZipFile(path.toFile()).use { zip ->
    val manifest = zip.getInputStream(zip.getEntry("classes/META-INF/MANIFEST.MF")).use { Manifest(it) }
    val attrs = manifest.mainAttributes
    check(attrs.getValue("Plugin-Class") == SaltReactorPlugin::class.java.name)
    check(attrs.getValue("Plugin-Id") == "io.github.saltreactor")
    check(attrs.getValue("Plugin-Name") == "椒盐反应堆")
    check(attrs.getValue("Plugin-Has-Config") == "true")
    check(attrs.getValue("Plugin-Open-Source-Url") == "https://github.com/100pangci/Salt-Reactor")
    val license = zip.getInputStream(zip.getEntry("LICENSE")).bufferedReader().use { it.readText() }
    check(license.startsWith("Mozilla Public License Version 2.0"))
    check(zip.getEntry("licenses/Reactor-WebGL-MIT.txt") != null)
    val permissions = attrs.getValue("Plugin-Permissions").split(',').map(String::trim).toSet()
    check(permissions == setOf("class-transform", "library-read")) { attrs.entries.toString() }
    val extensions = zip.getInputStream(zip.getEntry("classes/META-INF/extensions.idx")).bufferedReader().use { it.readText() }
    check(extensions.trim() == ReactorPlayback::class.java.name)
    val preferences = zip.getInputStream(zip.getEntry("classes/preference_config.json")).bufferedReader().use { it.readText() }
    check(Regex(""""key"\s*:\s*"hideNativeBars"[^}]*"type"\s*:\s*"switch"[^}]*"default_value"\s*:\s*false\b""")
        .containsMatchIn(preferences)) { "The native bars switch must be present and off by default" }
    check(Regex(""""key"\s*:\s*"reactorOnly"[^}]*"type"\s*:\s*"switch"[^}]*"default_value"\s*:\s*false\b""")
        .containsMatchIn(preferences)) { "Reactor-only mode must be available and keep lyrics visible by default" }
    check(zip.getEntry("classes/io/github/saltreactor/host/ReactorPanelKt.class") != null)
    check(zip.entries().asSequence().none {
        it.name.startsWith("classes/webgl/") || it.name.startsWith("classes/native/") ||
            it.name.startsWith("classes/androidx/") || it.name.endsWith("/ReactorProcess.class")
    }) { "Package includes obsolete or host-supplied code" }
    println("SMOKE: manifest, permission, playback extension and native-only package OK")
}

private fun checkReactorGeometry() {
    check(controlRodCount == 709) { "Expected 709 control rods" }
    check(bandFrequency(0) == 45.0 && abs(bandFrequency(BAND_COUNT - 1) - 16_000) < 0.001)
    check(rodResponse(0f) == 0f && rodResponse(.4f) == .4f)
    val peaks = listOf(.6f, 1f, 1.5f, 2f, 3f).map(::rodResponse)
    check(peaks.zipWithNext().all { (a, b) -> b > a } && peaks.last() < 1f) {
        "Strong peaks must still produce different rod heights: $peaks"
    }
    check(cherenkovExposure(0f) == 0f && cherenkovExposure(1f) == 1f)
    val exposure = (0..100).map { cherenkovExposure(it / 100f) }
    check(exposure.all { it in 0f..1f } && exposure.zipWithNext().all { (a, b) -> b > a }) {
        "A lifting rod must reveal more of the source without abrupt clipping"
    }
    check(cherenkovExposure(.02f) > .15f && cherenkovExposure(.05f) > .30f) {
        "A small opening must already show blue light"
    }
    val falloff = listOf(0f, .4f, .8f, 1.2f, 2f, 8f).map(::cherenkovFaceFalloff)
    check(falloff.first() == 1f && falloff.last() == 0f && falloff[4] == 0f)
    check(falloff.take(5).zipWithNext().all { (a, b) -> b < a }) {
        "Reflection must fade upwards in world units, not follow the cap"
    }
    val shared = checkNotNull(cherenkovFaceGlow(true, true, true))
    val exposed = checkNotNull(cherenkovFaceGlow(false, true, true))
    check(shared.start == shared.end)
    check(exposed.start == exposed.end && exposed.start in .30f..<shared.start) {
        "Two side seams must softly light the entire exposed face, including its centre"
    }
    val oneAtA = checkNotNull(cherenkovFaceGlow(false, true, false))
    val oneAtB = checkNotNull(cherenkovFaceGlow(false, false, true))
    check(oneAtA.start == oneAtB.end && oneAtA.end == oneAtB.start)
    check(oneAtA.end in (oneAtA.start * .6f)..<oneAtA.start) {
        "A single seam should leave soft spill across the face, not just a bright edge"
    }
    check(cherenkovFaceGlow(false, false, false) == null)
    println("SMOKE: lattice, unclipped peaks, early blue exposure, upward falloff and diffuse face lighting OK")
}

private fun checkPlaybackClock() {
    var time = 0L
    val clock = PlaybackClock { time }
    val first = Track("first", "ignored.wav", 20_000)
    val second = Track("second", "ignored2.wav", 10_000)
    check(clock.snapshot().track == null)
    clock.position(first, 2_000)
    time += 1000
    clock.position(first, 3_000)
    time += 450
    check(clock.snapshot().playing && clock.snapshot().positionMs == 3450L)
    clock.playing(first, false)
    time += 1000
    check(!clock.snapshot().playing && clock.snapshot().positionMs == 3450L)
    val beforeSeek = clock.snapshot().revision
    clock.seek(first, 11_000)
    check(clock.snapshot().positionMs == 11_000L && clock.snapshot().revision > beforeSeek)
    clock.playing(first, true)
    time += 250
    check(clock.snapshot().positionMs == 11_250L)
    clock.state(first, State.Buffering)
    time += 1000
    check(!clock.snapshot().playing && clock.snapshot().positionMs == 11_250L)
    clock.state(first, State.Ready)
    clock.position(second, 50)
    time += 200
    check(clock.snapshot().track == second && clock.snapshot().positionMs == 250L)
    clock.state(second, State.Ended)
    check(!clock.snapshot().playing)
    clock.readCurrentTrack(read = { throw PluginPermissionDeniedException("fixture", PluginPermission.LIBRARY_READ) }) {
        error("Permission denial must not be treated as a successful lookup")
    }
    val denied = clock.snapshot()
    check(denied.track == null && !denied.playing)
    FileSpectrum().use { check(it.sample(denied).status == SpectrumStatus.NoLibraryPermission) }
    clock.readCurrentTrack(read = { first }) { state(it, State.Ready); playing(it, true) }
    check(clock.snapshot().track == first && clock.snapshot().playing && clock.snapshot().trackAccess == TrackAccess.Available)
    println("SMOKE: playback clock, track changes and library permission handling OK")
}

private fun checkFileSpectrum() {
    check(localAudioPath("https://example.invalid/music.mp3") == null)
    check(localAudioPath("relative.flac") == null)
    check(localAudioPath("\\\\network\\library\\track.flac") == null)
    val folder = Files.createTempDirectory("盐反应堆 测试")
    try {
        val wav = folder.resolve("本地 曲目.wav")
        val flac = folder.resolve("本地 曲目.flac")
        val mp3 = folder.resolve("本地 曲目.mp3")
        writeFixture(wav)
        val ffmpeg = ffmpegPath()
        if (ffmpeg == null) {
            check(analyseSegment(wav.toString(), 0).status == SpectrumStatus.NoDecoder)
            println("SMOKE: FFmpeg not installed; skipped decode fixtures")
            return
        }
        for (output in listOf(flac, mp3)) {
            val encode = ProcessBuilder(ffmpeg.toString(), "-nostdin", "-v", "error", "-i", wav.toString(), output.toString())
                .inheritIO().start()
            check(encode.waitFor() == 0)
        }
        for (path in listOf(wav, flac, mp3)) {
            val first = analyseSegment(path.toString(), 0)
            checkPeak(first.at(1000), 200.0)
            val sought = analyseSegment(path.toString(), SEGMENT_MS)
            checkPeak(sought.at(1000), 1000.0)
            val silence = sought.at(3500)
            check(silence.bands?.all { it == 0f } == true && silence.energy < .0001f) {
                "Silence must not produce frequency data or brighten the glow"
            }
        }
        FileSpectrum().use { source ->
            val first = Track("tone", flac.toString(), 8_000)
            checkPeak(awaitSample(source, PlaybackFrame(first, 1000, true, 0)), 200.0)
            checkPeak(awaitSample(source, PlaybackFrame(first, 5000, true, 1)), 1000.0)
            val missing = Track("missing", folder.resolve("不存在.flac").toString(), 0)
            check(awaitSample(source, PlaybackFrame(missing, 0, true, 2)).status == SpectrumStatus.Unsupported)
        }
        println("SMOKE: local WAV/FLAC/MP3 decoding, Unicode paths, seek, silence and track isolation OK")
    } finally {
        folder.toFile().deleteRecursively()
    }
}

private fun awaitSample(source: FileSpectrum, frame: PlaybackFrame): SpectrumSample {
    val deadline = System.nanoTime() + 8_000_000_000
    while (System.nanoTime() < deadline) {
        val sample = source.sample(frame)
        if (sample.status != SpectrumStatus.Loading) return sample
        Thread.sleep(20)
    }
    error("Spectrum request timed out")
}

private fun checkPeak(sample: SpectrumSample, expected: Double) {
    check(sample.status == SpectrumStatus.Ready) { "Spectrum not ready: ${sample.status}" }
    check(sample.energy in 0.23f..0.28f) { "Unexpected RMS: ${sample.energy}" }
    val bands = checkNotNull(sample.bands)
    val peak = bands.indices.maxBy { bands[it] }
    check(bands[peak] > 0.65f && abs(bandFrequency(peak) / expected - 1.0) < 0.10) {
        "Expected $expected Hz, got ${bandFrequency(peak)} Hz at ${bands[peak]}"
    }
}

private fun writeFixture(path: Path) {
    val rate = 22_050
    val dataBytes = 8 * rate * 2
    val pcm = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
    pcm.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVEfmt ".toByteArray()).putInt(16)
    pcm.putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
    pcm.put("data".toByteArray()).putInt(dataBytes)
    repeat(8 * rate) { i ->
        val seconds = i.toDouble() / rate
        val f = when {
            seconds < 4.0 -> 200.0
            seconds < 7.0 -> 1000.0
            else -> 0.0
        }
        pcm.putShort((12_000 * sin(2 * PI * f * seconds)).toInt().toShort())
    }
    Files.write(path, pcm.array())
}
