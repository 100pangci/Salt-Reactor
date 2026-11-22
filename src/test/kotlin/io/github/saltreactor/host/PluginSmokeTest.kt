/*
 * Salt Reactor - 发布物烟雾测试（不随分发包发布）。
 * SPDX-License-Identifier: MIT
 *
 * 直接校验最终 .spmod：
 *   1. PF4J 清单、extensions.idx、preference_config.json 的 on_click 目标；
 *   2. WebGL 资源与原生 exe / WebView2 DLL 是否存在；
 *   3. 把 classes/ 解压到临时插件目录，走真实的 PluginContext 布局；
 *   4. 启动辅助进程，等待 WebGL2 就绪，下发设置，再关闭并确认进程退出。
 *
 * 运行：gradlew smokeTest
 */
package io.github.saltreactor.host

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

fun main(args: Array<String>) {
    val spmod = File(args[0])
    require(spmod.isFile) { "缺少 .spmod 产物：$spmod" }

    val pluginDir = Files.createTempDirectory("salt-reactor-plugin").toFile()
    try {
        verifyPackage(spmod)
        extractClasses(spmod, File(pluginDir, "classes"))
        runHelperTest(pluginDir)
        println("SMOKE: PASS")
    } finally {
        runCatching { pluginDir.deleteRecursively() }
    }
}

/** 校验 PF4J 元数据；这些错误只有 Salt Player 真正加载插件时才会暴露。 */
private fun verifyPackage(spmod: File) {
    ZipFile(spmod).use { zip ->
        val manifestEntry = zip.getEntry("classes/META-INF/MANIFEST.MF")
            ?: error("缺少 classes/META-INF/MANIFEST.MF")
        val attributes = zip.getInputStream(manifestEntry).bufferedReader().readLines()
            .filter { it.contains(':') && it[0] != ' ' }
            .associate { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
        check(attributes["Plugin-Class"] == SaltReactorPlugin::class.java.name) {
            "Manifest Plugin-Class 与实现类不一致：${attributes["Plugin-Class"]}"
        }
        check(attributes["Plugin-Id"] == "io.github.saltreactor") { "Plugin-Id 异常" }
        check(attributes["Plugin-Has-Config"] == "true") { "Plugin-Has-Config 必须为 true" }
        check(attributes["Plugin-Version"]?.isNotBlank() == true) { "Plugin-Version 为空" }
        println("SMOKE: manifest OK (${attributes["Plugin-Class"]} ${attributes["Plugin-Version"]})")

        val index = zip.getEntry("classes/META-INF/extensions.idx")
        check(index != null && zip.getInputStream(index).readBytes().isNotEmpty()) {
            "缺少 extensions.idx"
        }

        for (required in listOf(
            "classes/preference_config.json",
            "classes/webgl/index.html",
            "classes/webgl/app.js",
            "classes/webgl/bridge.js",
            "classes/webgl/style.css",
            "classes/native/SaltReactor.Window.exe",
            "classes/native/Microsoft.Web.WebView2.Core.dll",
            "classes/native/Microsoft.Web.WebView2.WinForms.dll",
            "classes/native/WebView2Loader.dll",
            "LICENSE",
            "THIRD_PARTY_NOTICES.md"
        )) {
            check(zip.getEntry(required) != null) { "分发包缺少 $required" }
        }
        val exe = zip.getEntry("classes/native/SaltReactor.Window.exe")
        check(exe.size > 20_000) { "原生 exe 大小异常：${exe.size}" }

        val preferences = zip.getInputStream(zip.getEntry("classes/preference_config.json"))
            .bufferedReader().readText()
        verifyPreferences(preferences)
    }
}

private fun verifyPreferences(text: String) {
    val staticEntries = SaltReactorPlugin::class.java.methods
        .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.parameterCount == 0 }
        .map { it.name }
        .toSet()
    val targets = Regex("\"on_click\"\\s*:\\s*\"([^\"]+)\"").findAll(text)
        .map { it.groupValues[1] }.toList()
    check(targets.size >= 4) { "配置页按钮过少：${targets.size}" }
    for (target in targets) {
        check(target.substringBeforeLast('.') == SaltReactorPlugin::class.java.name) {
            "on_click 指向了错误的类：$target"
        }
        check(target.substringAfterLast('.') in staticEntries) {
            "on_click 目标不是 public static 无参方法：$target"
        }
    }
    val configs = Regex("\"config\"\\s*:\\s*\"([^\"]+)\"").findAll(text)
        .map { it.groupValues[1] }.toSet()
    check(configs == setOf(SaltReactorPlugin.CONFIG_FILE)) {
        "配置组必须全部指向 ${SaltReactorPlugin.CONFIG_FILE}，实际为 $configs"
    }
    println("SMOKE: preference_config OK (${targets.size} 个按钮，单一配置文件)")
}

private fun copyDirectory(source: File, target: File) {
    if (source.isDirectory) {
        target.mkdirs()
        source.listFiles()?.forEach { copyDirectory(it, File(target, it.name)) }
    } else if (source.isFile) {
        target.parentFile?.mkdirs()
        Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

/** 按 Salt Player 的安装布局解压 classes/，验证资源解包路径。 */
private fun extractClasses(spmod: File, target: File) {
    ZipFile(spmod).use { zip ->
        for (entry in zip.entries()) {
            if (entry.isDirectory || !entry.name.startsWith("classes/")) continue
            val out = File(target, entry.name.removePrefix("classes/"))
            out.parentFile?.mkdirs()
            zip.getInputStream(entry).use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
        }
    }
}

private fun runHelperTest(pluginDir: File) {
    val started = System.currentTimeMillis()
    val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
    val helper = ReactorProcess(pluginDir.absolutePath, "1.0.0") { line ->
        val stamp = String.format("%6.2fs", (System.currentTimeMillis() - started) / 1000.0)
        logs += line
        println("[helper $stamp] $line")
    }
    try {
        val error = helper.open(ProcessHandle.current().pid(), ReactorSettings())
        check(error == null) { "open() 返回错误：$error" }
        check(helper.isRunning()) { "启动后 isRunning() 为 false" }

        var status = ReactorStatus()
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            status = helper.lastStatusSnapshot()
            if (status.webgl) break
            Thread.sleep(250)
        }
        check(status.webgl) { "WebGL 页面未就绪，日志：\n${logs.joinToString("\n")}" }
        println("SMOKE: WebGL2 就绪，音频状态=${status.audioState}（${status.audioText}）")

        helper.applySettings(ReactorSettings(gain = 2.0, smoothing = 0.4, bloom = false, fps = 30))
        Thread.sleep(1500)
        check(helper.isRunning()) { "下发设置后辅助进程意外退出" }

        // 重复打开必须复用现有窗口而不是启动第二个进程
        check(helper.open(ProcessHandle.current().pid(), ReactorSettings()) == null) { "重复打开失败" }
        Thread.sleep(500)
        check(helper.isRunning()) { "重复打开后窗口消失" }
        val helpers = ProcessHandle.allProcesses()
            .filter { it.info().command().orElse("").endsWith("SaltReactor.Window.exe", true) }
            .count()
        check(helpers <= 1) { "同时存在 $helpers 个反应堆窗口进程" }
        println("SMOKE: 重复打开只保留 1 个窗口进程")

        val started = System.currentTimeMillis()
        helper.close()
        val exitDeadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < exitDeadline) {
            if (!helper.isRunning()) break
            Thread.sleep(100)
        }
        check(!helper.isRunning()) { "关闭后辅助进程仍在运行" }
        println("SMOKE: 关闭耗时 ${System.currentTimeMillis() - started} ms，进程已退出")

        // 重新打开：验证资源缓存、状态重置与第二次启动路径
        check(helper.open(ProcessHandle.current().pid(), ReactorSettings()) == null) { "重新打开失败" }
        var reopened = false
        val reopenDeadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < reopenDeadline) {
            if (helper.lastStatusSnapshot().webgl) { reopened = true; break }
            Thread.sleep(250)
        }
        check(reopened) { "重新打开的窗口 WebGL 未就绪" }
        val reopenClosed = System.currentTimeMillis()
        helper.close()
        val reopenExit = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < reopenExit) {
            if (!helper.isRunning()) break
            Thread.sleep(100)
        }
        check(!helper.isRunning()) { "重新打开后关闭超时" }
        println("SMOKE: 重新打开与关闭正常（${System.currentTimeMillis() - reopenClosed} ms）")

        // 中文与空格路径：把插件目录复制到含中文与空格的临时路径再完整跑一次
        val tricky = Files.createTempDirectory("盐反应堆 测试").toFile()
        try {
            val trickyPlugin = File(tricky, "含 空格 的目录/插件")
            copyDirectory(pluginDir, trickyPlugin)
            val pathHelper = ReactorProcess(trickyPlugin.absolutePath, "1.0.0") { println("[path] $it") }
            try {
                val pathError = pathHelper.open(ProcessHandle.current().pid(), ReactorSettings())
                check(pathError == null) { "中文路径下打开失败：$pathError" }
                var pathReady = false
                val pathDeadline = System.currentTimeMillis() + 30_000
                while (System.currentTimeMillis() < pathDeadline) {
                    if (pathHelper.lastStatusSnapshot().webgl) { pathReady = true; break }
                    Thread.sleep(250)
                }
                check(pathReady) { "中文/空格路径下 WebGL 未就绪" }
                pathHelper.close()
                println("SMOKE: 中文与空格路径正常")
            } finally {
                runCatching { pathHelper.close() }
            }
        } finally {
            runCatching { tricky.deleteRecursively() }
        }
    } finally {
        runCatching { helper.close() }
    }
}
