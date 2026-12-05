// SPDX-License-Identifier: GPL-3.0-only
// This file is part of Salt Reactor.
// Copyright (C) 2026 Salt Reactor contributors.
// See LICENSE in the project root.
package io.github.saltreactor.host

import java.lang.classfile.ClassFile
import java.lang.classfile.CodeBuilder
import java.lang.constant.ClassDesc
import java.lang.constant.ConstantDescs
import java.lang.constant.MethodTypeDesc
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.measureTime

private const val FLAGS = ClassFile.ACC_STATIC or ClassFile.ACC_PUBLIC
private const val PANEL_TRACE = "com.xuncorp.voxzen.ui.player.PlayerLyricsPanel (PlayerScreen.kt:400)"
private const val LYRICS_TRACE = "com.xuncorp.voxzen.ui.player.component.lyrics.PlayerLyrics (PlayerLyrics.kt:90)"
private val lyricsType = MethodTypeDesc.ofDescriptor("(Landroidx/compose/ui/Modifier;ZLandroidx/compose/runtime/Composer;II)V")

internal fun checkHostDiscovery(archives: List<String>) {
    for ((screen, lyrics, draw) in listOf(Triple("test/A", "test/B", "m"), Triple("renamed/Ω", "relocated/ժ", "ą"))) {
        val expected = ComposableTarget(screen.replace('/', '.'), HostMethod(lyrics, draw, lyricsType.descriptorString()))
        val found = fixture(screen, lyrics, draw)
        check(found.lyrics == expected && found.bars == null && found.sliders == null)
        check(fixture(screen, lyrics, draw, secondPanel = true).lyrics == null)
        check(fixture(screen, lyrics, draw, extraCall = true).lyrics == null)
        check(fixture(screen, lyrics, draw, defaults = true).lyrics == null)
        check(fixture(screen, lyrics, draw, targetMarker = false).lyrics == null)
    }
    println("SMOKE: host discovery follows renamed targets, rejects ambiguous or incompatible call sites")
    archives.forEach { verifyHostArchive(Path.of(it)) }
}

private fun fixture(
    screen: String, lyrics: String, draw: String,
    secondPanel: Boolean = false, extraCall: Boolean = false, defaults: Boolean = false, targetMarker: Boolean = true
): HostHooks {
    val classFile = ClassFile.of()
    val target = ClassDesc.ofInternalName(lyrics)
    val void = MethodTypeDesc.of(ConstantDescs.CD_void)
    val path = Files.createTempFile("salt-reactor-host-", ".dll")
    try {
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            fun entry(name: String, body: ByteArray) {
                zip.putNextEntry(ZipEntry("$name.class"))
                zip.write(body)
                zip.closeEntry()
            }
            entry(lyrics, classFile.build(target) { cls ->
                cls.withMethodBody(draw, lyricsType, FLAGS) { code ->
                    if (targetMarker) code.loadString(LYRICS_TRACE).pop()
                    code.return_()
                }
            })
            entry(screen, classFile.build(ClassDesc.ofInternalName(screen)) { cls ->
                cls.withMethodBody("panel", void, FLAGS) { code ->
                    code.loadString(PANEL_TRACE).pop()
                    code.invokestatic(ClassDesc.ofInternalName(screen), "content", void).return_()
                }
                cls.withMethodBody("content", void, FLAGS) { it.lyricsCall(target, draw, defaults) }
                if (extraCall) cls.withMethodBody("unrelated", void, FLAGS) { it.lyricsCall(target, draw, false) }
            })
            if (secondPanel) entry("test/Other", classFile.build(ClassDesc.ofInternalName("test/Other")) { cls ->
                cls.withMethodBody("panel", void, FLAGS) { it.loadString(PANEL_TRACE).pop().return_() }
            })
        }
        return HostHooks.discover(path)
    } finally {
        Files.deleteIfExists(path)
    }
}

private fun CodeBuilder.loadString(value: String): CodeBuilder = ldc(constantPool().stringEntry(value))

private fun CodeBuilder.lyricsCall(owner: ClassDesc, name: String, defaults: Boolean) {
    aconst_null().iconst_1().aconst_null().iconst_0()
    if (defaults) iconst_1() else iconst_0()
    invokestatic(owner, name, lyricsType).return_()
}

private fun verifyHostArchive(archive: Path) {
    val hooks: HostHooks
    val elapsed = measureTime { hooks = HostHooks.discover(archive) }
    val lyrics = checkNotNull(hooks.lyrics) { "No lyrics target in $archive" }
    val bars = checkNotNull(hooks.bars) { "No horizontal visualizer target in $archive" }
    val sliders = checkNotNull(hooks.sliders) { "No settings slider target in $archive" }
    URLClassLoader(arrayOf(archive.toUri().toURL()), ClassLoader.getPlatformClassLoader()).use { loader ->
        val api = loader.loadClass("com.xuncorp.spw.workshop.api.WorkshopApi")
        check(Files.isSameFile(Path.of(api.protectionDomain.codeSource.location.toURI()), archive))
        loader.loadClass(lyrics.caller)
        loader.loadClass(sliders.call.caller)
        lyrics.callee.resolve(loader)
        bars.resolve(loader)
        sliders.call.callee.resolve(loader)
        val key = sliders.preferenceKey.resolve(loader)
        val model = key.declaringClass.constructors.single().newInstance("id", "gain", "title", "summary", .3f, 3f, 1.4f, "fixture")
        check(key.invoke(model) == "gain") { "Detected slider accessor does not return the settings key" }
    }
    println("SMOKE: ${archive.fileName} linked all three hooks ($elapsed): $hooks")
}
