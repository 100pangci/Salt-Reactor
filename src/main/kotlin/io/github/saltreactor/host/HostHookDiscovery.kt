// SPDX-License-Identifier: GPL-3.0-only
// This file is part of Salt Reactor.
// Copyright (C) 2026 Salt Reactor contributors.
// See LICENSE in the project root.
package io.github.saltreactor.host

import com.xuncorp.spw.workshop.api.WorkshopApi
import java.lang.classfile.ClassFile
import java.lang.classfile.ClassModel
import java.lang.classfile.Instruction
import java.lang.classfile.MethodModel
import java.lang.classfile.Opcode
import java.lang.classfile.constantpool.MemberRefEntry
import java.lang.classfile.constantpool.MethodHandleEntry
import java.lang.classfile.constantpool.StringEntry
import java.lang.classfile.constantpool.Utf8Entry
import java.lang.classfile.instruction.ConstantInstruction.LoadConstantInstruction
import java.lang.classfile.instruction.InvokeDynamicInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.invoke.MethodHandleInfo
import java.lang.invoke.MethodType
import java.lang.reflect.Method
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.zip.ZipFile

internal data class HostMethod(val owner: String, val name: String, val descriptor: String) {
    val className: String get() = owner.replace('/', '.')

    fun resolve(loader: ClassLoader = WorkshopApi::class.java.classLoader): Method {
        val type = MethodType.fromMethodDescriptorString(descriptor, loader)
        val method = Class.forName(className, false, loader).getDeclaredMethod(name, *type.parameterArray())
        check(method.returnType == type.returnType()) { "Unexpected return type for $className.$name" }
        return method
    }
}

internal data class ComposableTarget(val caller: String, val callee: HostMethod) {
    // The final three JVM parameters are Composer, changed-flags and default-mask.
    fun parameterTypes(original: Method): List<String> = original.parameterTypes.dropLast(3).map { it.name }
}

internal data class SliderTarget(val call: ComposableTarget, val preferenceKey: HostMethod)

internal data class HostHooks(val lyrics: ComposableTarget?, val bars: HostMethod?, val sliders: SliderTarget?) {
    companion object {
        // Scan once per plugin class loader. Read the host's archived bytecode, not already patched classes.
        val current: Result<HostHooks> by lazy {
            runCatching { discover(Path.of(WorkshopApi::class.java.protectionDomain.codeSource.location.toURI())) }
        }

        fun discover(archive: Path): HostHooks =
            JarFile(archive.toFile(), false, ZipFile.OPEN_READ, JarFile.runtimeVersion()).use { Finder(it).find() }
    }
}

private const val LYRICS_PANEL = "com.xuncorp.voxzen.ui.player.PlayerLyricsPanel (PlayerScreen.kt:"
private const val LYRICS_CONTENT = "com.xuncorp.voxzen.ui.player.component.lyrics.PlayerLyrics (PlayerLyrics.kt:"
private const val PLAYER_BARS = "com.xuncorp.voxzen.ui.player.PlayerAudioVisualizer (PlayerScreen.kt:"
private const val HORIZONTAL_BARS = "com.xuncorp.voxzen.ui.screen.audioengine.visualization.AudioVisualizer (AudioVisualizer.kt:"
private const val CONFIG_RENDERER = "com.xuncorp.voxzen.ui.screen.workshop.ConfigItemRenderer (ModConfigScreen.kt:"
private const val ITEM_SLIDER = "com.moriafly.salt.ui.ItemSlider (Item.kt:"
private const val SLIDER = "com.moriafly.salt.ui.Slider (Slider.kt:"

private const val MODIFIER = "Landroidx/compose/ui/Modifier;"
private const val COMPOSE_TAIL = "Landroidx/compose/runtime/Composer;II)V"
private const val MUTABLE_STATE = "Landroidx/compose/runtime/MutableState;"
private const val FUNCTION_1 = "Lkotlin/jvm/functions/Function1;"
private const val RANGE = "Lkotlin/ranges/ClosedFloatingPointRange;"
private const val INTERACTION = "Landroidx/compose/foundation/interaction/MutableInteractionSource;"
private const val CONFIG = "com/xuncorp/spw/workshop/api/config/ConfigHelper"
private const val LYRICS_TYPE = "(${MODIFIER}Z$COMPOSE_TAIL"
private const val HORIZONTAL_BARS_TYPE = "([F${MODIFIER}IFFF$COMPOSE_TAIL"
private const val DRAW_BARS_TYPE = "(FFFLandroidx/compose/animation/core/Animatable;" +
    "$MUTABLE_STATE${MUTABLE_STATE}Landroidx/compose/ui/graphics/drawscope/DrawScope;Z)Lkotlin/Unit;"
private const val ITEM_SLIDER_TYPE = "(F${FUNCTION_1}Ljava/lang/String;${MODIFIER}Landroidx/compose/ui/graphics/painter/Painter;" +
    "Landroidx/compose/foundation/layout/PaddingValues;Landroidx/compose/ui/graphics/Color;Ljava/lang/String;Z" +
    "${RANGE}ILkotlin/jvm/functions/Function0;$INTERACTION" + "Landroidx/compose/runtime/Composer;III)V"
private const val SLIDER_TYPE = "(F$FUNCTION_1${MODIFIER}Z${RANGE}ILkotlin/jvm/functions/Function0;$INTERACTION$COMPOSE_TAIL"

private class Finder(private val jar: JarFile) {
    private val classFile = ClassFile.of()

    fun find(): HostHooks {
        val screens = mutableListOf<HostClass>()
        val configs = mutableListOf<HostClass>()
        // The markers are ASCII. Prefilter raw bytes so only candidate classes need parsing.
        jar.versionedStream().use { entries ->
            entries.filter { it.name.endsWith(".class") && !it.name.startsWith("META-INF/") }.forEach { entry ->
                val bytes = jar.getInputStream(entry).use { it.readAllBytes() }
                val text = String(bytes, Charsets.ISO_8859_1)
                if (LYRICS_PANEL in text || PLAYER_BARS in text) {
                    HostClass(classFile.parse(bytes)).takeIf { it.name + ".class" == entry.name }?.let(screens::add)
                }
                if (CONFIG_RENDERER in text) {
                    HostClass(classFile.parse(bytes)).takeIf { it.name + ".class" == entry.name }?.let(configs::add)
                }
            }
        }
        return HostHooks(
            lyrics = screens.singleOrNull { it.hasMarker(LYRICS_PANEL) }?.let(::lyrics),
            bars = screens.singleOrNull { it.hasMarker(PLAYER_BARS) }?.let(::bars),
            sliders = configs.singleOrNull { it.hasMarker(CONFIG_RENDERER) }?.let(::sliders)
        )
    }

    private fun read(owner: String): HostClass? {
        val entry = jar.getJarEntry("$owner.class") ?: return null
        return HostClass(jar.getInputStream(entry).use { classFile.parse(it.readAllBytes()) }).takeIf { it.name == owner }
    }

    private fun lyrics(screen: HostClass): ComposableTarget? {
        val panel = screen.marked(LYRICS_PANEL) ?: return null
        val (call, _) = componentCall(screen, screen.reachable(panel), LYRICS_TYPE, LYRICS_CONTENT, explicitArgs = true)
            ?: return null
        return call
    }

    private fun bars(screen: HostClass): HostMethod? {
        val start = screen.marked(PLAYER_BARS) ?: return null
        val (call, painter) = componentCall(screen, screen.reachable(start), HORIZONTAL_BARS_TYPE, HORIZONTAL_BARS)
            ?: return null
        val draw = painter.reachable(call.callee)
        val helper = draw.singleOrNull { it.descriptor == DRAW_BARS_TYPE && painter.methods.getValue(it).isStatic() }
            ?: return null
        // The circular visualizer must not share the helper being hooked.
        if (painter.methods.any { (method, body) -> method !in draw && helper in body.references() }) return null
        return helper
    }

    private fun sliders(config: HostClass): SliderTarget? {
        val renderer = config.marked(CONFIG_RENDERER) ?: return null
        val methods = config.reachable(renderer)
        val (itemCall, item) = componentCall(config, methods, ITEM_SLIDER_TYPE, ITEM_SLIDER) ?: return null
        val (sliderCall, _) = componentCall(item, item.reachable(itemCall.callee), SLIDER_TYPE, SLIDER, explicitArgs = true)
            ?: return null
        val key = methods.asSequence().filter {
            it.descriptor.startsWith("(L$CONFIG;") && it.descriptor.endsWith("${MUTABLE_STATE}F)Lkotlin/Unit;")
        }.flatMap { writer ->
            config.methods.getValue(writer).instructions().filterIsInstance<InvokeInstruction>().map { it.method().ref() }
                .windowed(3).mapNotNull { (key, box, store) ->
                    key.takeIf {
                        box == HostMethod("java/lang/Float", "valueOf", "(F)Ljava/lang/Float;") &&
                            store == HostMethod(CONFIG, "set", "(Ljava/lang/String;Ljava/lang/Object;)V") &&
                            key.descriptor == "()Ljava/lang/String;"
                    }
                }
        }.toList().singleOrNull() ?: return null
        val seekBar = read(key.owner) ?: return null
        val getter = seekBar.methods[key] ?: return null
        if (!getter.isPublic() || getter.isStatic() || !seekBar.hasSeekBarMarker()) return null
        return SliderTarget(sliderCall, key)
    }

    private fun componentCall(
        caller: HostClass, from: Set<HostMethod>, type: String, trace: String, explicitArgs: Boolean = false
    ): Pair<ComposableTarget, HostClass>? {
        val (target, owner) = from.asSequence().flatMap { caller.methods.getValue(it).instructions().zipWithNext() }
            .mapNotNull { (previous, next) ->
                val invoke = next as? InvokeInstruction ?: return@mapNotNull null
                if (invoke.opcode() != Opcode.INVOKESTATIC || !invoke.type().equalsString(type)) return@mapNotNull null
                if (explicitArgs && previous.opcode() != Opcode.ICONST_0) return@mapNotNull null
                val target = invoke.method().ref()
                val owner = read(target.owner) ?: return@mapNotNull null
                val impl = owner.methods[target] ?: return@mapNotNull null
                (target to owner).takeIf { impl.isPublic() && impl.isStatic() && impl.hasTrace(trace) }
            }.toList().singleOrNull() ?: return null
        // Workshop rewrites call sites by class, not by enclosing method. Reject additional sites in the class.
        if (caller.methods.values.sumOf { method ->
                method.instructions().filterIsInstance<InvokeInstruction>().count { it.method().ref() == target }
            } != 1) return null
        return ComposableTarget(caller.name.replace('/', '.'), target) to owner
    }
}

private class HostClass(private val model: ClassModel) {
    val name: String = model.thisClass().asInternalName()
    val methods: Map<HostMethod, MethodModel> = model.methods().associateBy {
        HostMethod(name, it.methodName().stringValue(), it.methodType().stringValue())
    }

    fun hasMarker(trace: String): Boolean = methods.values.any { it.hasTrace(trace) }
    fun marked(trace: String): HostMethod? = methods.entries.singleOrNull { it.value.hasTrace(trace) }?.key

    fun hasSeekBarMarker(): Boolean = model.constantPool().any {
        it is Utf8Entry && it.stringValue().startsWith("SeekBar(id=")
    }

    // Follow same-class calls and lambda bodies. Compose may emit the actual call inside a lambda.
    fun reachable(start: HostMethod): Set<HostMethod> {
        val seen = mutableSetOf<HostMethod>()
        val pending = ArrayDeque(listOf(start))
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            val method = methods[next] ?: continue
            if (seen.add(next)) pending.addAll(method.references().filter { it.owner == name })
        }
        return seen
    }
}

private fun MethodModel.isStatic(): Boolean = flags().flagsMask() and ClassFile.ACC_STATIC != 0
private fun MethodModel.isPublic(): Boolean = flags().flagsMask() and ClassFile.ACC_PUBLIC != 0
private fun MethodModel.instructions(): Sequence<Instruction> =
    code().orElse(null)?.elementList()?.asSequence()?.filterIsInstance<Instruction>() ?: emptySequence()

private fun MethodModel.hasTrace(trace: String): Boolean = instructions().any {
    it is LoadConstantInstruction && (it.constantEntry() as? StringEntry)?.stringValue()?.startsWith(trace) == true
}

private fun MethodModel.references(): Sequence<HostMethod> = instructions().flatMap {
    when (it) {
        is InvokeInstruction -> sequenceOf(it.method().ref())
        is InvokeDynamicInstruction -> it.invokedynamic().bootstrap().arguments().asSequence()
            .filterIsInstance<MethodHandleEntry>().filter { handle -> handle.kind() == MethodHandleInfo.REF_invokeStatic }
            .map { handle -> handle.reference().ref() }
        else -> emptySequence()
    }
}

private fun MemberRefEntry.ref() = HostMethod(owner().asInternalName(), name().stringValue(), type().stringValue())
