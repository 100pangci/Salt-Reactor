// SPDX-License-Identifier: GPL-3.0-only
// This file is part of Salt Reactor.
// Copyright (C) 2026 Salt Reactor contributors.
// See LICENSE in the project root.
package io.github.saltreactor.host

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.State
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.PluginPermissionDeniedException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.util.jar.Manifest
import java.util.zip.ZipFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

fun main(args: Array<String>) {
    checkPackage(Path.of(args.first()))
    checkHostDiscovery(args.drop(1))
    checkPlaybackClock()
    checkPcmSpectrum()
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
    check(license.startsWith("GNU GENERAL PUBLIC LICENSE")) { "The package must carry the GPL-3.0 license" }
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
    val windows = System.getProperty("os.name").lowercase().contains("windows")
    val helper = zip.getEntry("classes/native/salt-reactor-spectrum.exe")
    if (windows) {
        check(helper != null && helper.size > 0L) { "The Windows package must include the audio helper" }
    } else {
        check(helper == null) { "Non-Windows packages should not carry a Windows helper" }
        println("SMOKE: non-Windows build; audio helper not packaged")
    }
    val unexpected = zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.filter {
        it.startsWith("classes/webgl/") || it.startsWith("classes/androidx/") ||
            it.endsWith("/ReactorProcess.class") || it.endsWith("/FileSpectrumKt.class") ||
            (it.startsWith("classes/native/") && it != "classes/native/salt-reactor-spectrum.exe")
    }.toList()
    check(unexpected.isEmpty()) { "Package includes obsolete or host-supplied code: $unexpected" }
    println("SMOKE: manifest, GPL license, permission, playback extension and native package OK")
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
    check(denied.track == null && !denied.playing && denied.trackAccess == TrackAccess.PermissionDenied)
    clock.readCurrentTrack(read = { first }) { state(it, State.Ready); playing(it, true) }
    check(clock.snapshot().track == first && clock.snapshot().playing && clock.snapshot().trackAccess == TrackAccess.Available)
    println("SMOKE: playback clock, track changes and library permission handling OK")
}

private fun checkPcmSpectrum() {
    val source = PcmSpectrum()
    check(source.latest().status == SpectrumStatus.Connecting)
    pushTone(source, 200.0)
    checkPeak(source.latest(), 200.0)
    pushTone(source, 1000.0)
    checkPeak(source.latest(), 1000.0)
    // Two windows of silence clear the ring and produce an empty spectrum.
    source.push(ByteArray(8_192), 8_192)
    val silence = source.latest()
    check(silence.status == SpectrumStatus.Ready)
    check(silence.bands?.all { it == 0f } == true) { "Silence must not produce frequency data" }
    check(silence.energy < .0001f) { "Silence must not brighten the glow" }
    source.reset()
    pushTone(source, 200.0)
    checkPeak(source.latest(), 200.0)
    println("SMOKE: streaming PCM FFT, odd chunk boundaries, silence and reset OK")
}

/** Pushes an amplitude test tone in uneven chunks to exercise the pending-byte carry. */
private fun pushTone(source: PcmSpectrum, hz: Double, seconds: Double = .5, amplitude: Int = 12_000) {
    val samples = (SAMPLE_RATE * seconds).toInt()
    val pcm = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
    repeat(samples) { i ->
        pcm.putShort((amplitude * sin(2 * PI * hz * i / SAMPLE_RATE)).toInt().toShort())
    }
    val data = pcm.array()
    var offset = 0
    var chunk = 1_001
    while (offset < data.size) {
        val length = minOf(chunk, data.size - offset)
        source.push(data.copyOfRange(offset, offset + length), length)
        offset += length
        chunk = if (chunk == 1_001) 3_733 else 1_001
    }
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
