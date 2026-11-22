/*
 * Salt Reactor - 原生辅助进程的资源解包与启动。
 * SPDX-License-Identifier: MIT
 *
 * .spmod 会被 Salt Player 解压到插件目录，`pluginContext.pluginPath` 指向该目录。
 * 原生 exe / DLL 无法直接从压缩包内加载，因此首次打开时把 resources/native 与
 * resources/webgl 复制到本机缓存目录（%LOCALAPPDATA%\SaltReact\helper\<版本>），
 * 之后直接复用；不向 Salt Player 安装目录写入任何文件。
 */
package io.github.saltreactor.host

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class ReactorProcess(
    private val pluginPath: String,
    private val pluginVersion: String,
    private val log: (String) -> Unit
) {
    private val gate = Any()
    private var process: Process? = null
    private var pipe: ReactorPipe? = null
    private var settings: ReactorSettings = ReactorSettings()
    private var lastStatus: ReactorStatus = ReactorStatus()
    @Volatile
    private var statusListener: ((ReactorStatus) -> Unit)? = null
    @Volatile
    private var settingsListener: ((Map<String, Any?>) -> Unit)? = null

    fun isRunning(): Boolean {
        synchronized(gate) {
            val current = process
            if (current != null && current.isAlive) return true
            // 单实例互斥体挡住了重复启动时，控制管道仍然连接在既有窗口上
            return pipe?.isConnected == true
        }
    }

    fun updateStatusListener(listener: ((ReactorStatus) -> Unit)?) {
        statusListener = listener
    }

    /** 窗口内发生的设置变化（F11 全屏等）会通过管道回报，插件据此回写配置。 */
    fun updateSettingsListener(listener: ((Map<String, Any?>) -> Unit)?) {
        settingsListener = listener
    }

    fun lastStatusSnapshot(): ReactorStatus = synchronized(gate) { lastStatus }

    /**
     * 打开反应堆窗口。重复调用只会聚焦现有窗口，不会启动第二个进程。
     * 返回 null 表示成功，否则返回面向用户的中文错误说明。
     */
    fun open(parentPid: Long, settings: ReactorSettings): String? {
        synchronized(gate) {
            this.settings = settings
            val existing = process
            // 进程活着，或控制管道仍连着（插件重启后接管的既有窗口）都不再启动
            if ((existing != null && existing.isAlive) || pipe?.isConnected == true) {
                pipe?.send("{\"cmd\":\"focus\"}")
                pipe?.send("{\"cmd\":\"settings\"," + settings.toJson().substring(1))
                if (existing == null || !existing.isAlive) launchRecoveryPipe()
                return null
            }
            return try {
                launch(parentPid)
                null
            } catch (error: Throwable) {
                log("launch failed: ${error.message}")
                cleanupLocked()
                "无法启动反应堆窗口：${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    fun applySettings(settings: ReactorSettings) {
        synchronized(gate) {
            this.settings = settings
            pipe?.send("{\"cmd\":\"settings\"," + settings.toJson().substring(1))
        }
    }

    fun focus() {
        synchronized(gate) { pipe?.send("{\"cmd\":\"focus\"}") }
    }

    fun close() {
        val current: Process?
        synchronized(gate) {
            current = process
            pipe?.send("{\"cmd\":\"close\"}")
        }
        if (current == null) return
        // 给窗口 3 秒时间自行释放 WebGL 与音频设备，再强制结束
        try {
            if (!current.waitFor(3, TimeUnit.SECONDS)) {
                log("helper did not exit in time; destroying")
                current.destroy()
                if (!current.waitFor(2, TimeUnit.SECONDS)) current.destroyForcibly()
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            current.destroy()
        }
        synchronized(gate) {
            if (process === current) cleanupLocked()
        }
    }

    /**
     * 控制管道名在同一个 Salt Player 进程内恒定（按 JVM PID），
     * 因此插件被停用后重新启用时能接管仍然存活的窗口；不同用户/会话互不冲突。
     */
    private fun controlPipeName(): String = "salt-reactor-control-" + ProcessHandle.current().pid()

    /** 插件重启后接管既有窗口：管道可能已断，重新连接同一端点。 */
    private fun launchRecoveryPipe() {
        if (pipe?.isConnected == true) return
        pipe?.dispose()
        val client = ReactorPipe(
            baseName = controlPipeName(),
            onMessage = ::onMessage,
            onClosed = ::onPipeClosed,
            log = log
        )
        pipe = client
        client.start()
    }

    private fun cleanupLocked() {
        pipe?.dispose()
        pipe = null
        val current = process
        process = null
        if (current != null && current.isAlive) current.destroy()
    }

    // ------------------------------------------------------------------
    // 启动
    // ------------------------------------------------------------------
    private fun launch(parentPid: Long) {
        val helperDir = prepareHelper()
        val exe = File(helperDir, "SaltReactor.Window.exe")
        if (!exe.isFile) throw IOException("缺少 SaltReactor.Window.exe（资源解包不完整）")

        // 新窗口的状态必须从零开始，不能继承上一个窗口的快照
        synchronized(gate) { lastStatus = ReactorStatus() }

        val dataDir = File(SaltReactorPaths.dataDir(), "helper")
        dataDir.mkdirs()
        val pipeName = controlPipeName()
        val settingsPath = File(dataDir, "settings.json")
        settingsPath.writeText(settings.toJson(), Charsets.UTF_8)
        val placementPath = File(dataDir, "window.json").absolutePath
        val logPath = File(dataDir, "helper.log").absolutePath

        val command = listOf(
            exe.absolutePath,
            parentPid.toString(),
            pipeName,
            File(helperDir, "webgl").absolutePath,
            settingsPath.absolutePath,
            logPath,
            placementPath
        )
        log("launching helper: $command")
        val builder = ProcessBuilder(command)
        builder.directory(helperDir)
        builder.redirectErrorStream(true)
        val started = builder.start()
        process = started
        drainLogs(started)
        // 单实例互斥体：已有窗口在运行时，本次进程会以 3 立即退出。
        // 控制管道名称固定，此时仍能连上既有窗口，无需向用户报错。
        started.onExit().thenAccept { exiting ->
            if (exiting.exitValue() == 3) {
                log("duplicate helper refused; attached to the existing window over the control pipe")
            }
        }
        val pipeClient = ReactorPipe(
            baseName = pipeName,
            onMessage = ::onMessage,
            onClosed = ::onPipeClosed,
            log = log
        )
        pipe = pipeClient
        pipeClient.start()
        log("helper started, pid=${started.pid()}")
    }

    private fun drainLogs(started: Process) {
        Thread({
            try {
                started.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line -> if (line.isNotBlank()) log("helper: $line") }
                }
            } catch (_: IOException) {
                // 进程结束时流关闭，属正常情况
            }
        }, "salt-reactor-helper-log").apply {
            isDaemon = true
            start()
        }
    }

    private fun onMessage(line: String) {
        val map = try {
            FlatJson.parse(line)
        } catch (error: IllegalArgumentException) {
            log("unreadable helper message: ${error.message}")
            return
        }
        // 辅助进程连上后先发 {"cmd":"ready"}，随后才是各类 {"evt":...} 事件
        if (map["cmd"] == "ready") {
            log("pipe ready; pushing settings")
            synchronized(gate) {
                pipe?.send("{\"cmd\":\"settings\"," + settings.toJson().substring(1))
            }
            return
        }
        when (map["evt"]) {
            "status" -> {
                val status = ReactorStatus(
                    audioState = map["audioState"] as? String ?: "starting",
                    audioText = map["audioText"] as? String ?: "",
                    audioHResult = (map["audioHResult"] as? Number)?.toInt() ?: 0,
                    frames = (map["frames"] as? Number)?.toLong() ?: 0L,
                    webgl = map["webgl"] == true,
                    audioActive = map["active"] == true,
                    energy = (map["energy"] as? Number)?.toDouble() ?: 0.0,
                    sampleRate = (map["sampleRate"] as? Number)?.toInt() ?: 44100
                )
                synchronized(gate) { lastStatus = status }
                statusListener?.invoke(status)
            }
            "settings" -> {
                settingsListener?.invoke(map)
            }
            "closed" -> log("helper reported closed")
            "pong" -> log("pong")
        }
    }

    private fun onPipeClosed() {
        log("control pipe closed")
    }

    // ------------------------------------------------------------------
    // 资源解包
    // ------------------------------------------------------------------
    private fun prepareHelper(): File {
        val root = File(SaltReactorPaths.dataDir(), "helper/runtime")
        val expected = expectedFiles()
        if (isUpToDate(root, expected)) return root

        log("extracting helper runtime to ${root.absolutePath} (version $pluginVersion)")
        val staging = File(root.parentFile, "runtime-staging-${System.nanoTime()}")
        staging.mkdirs()
        try {
            for (relative in expected) {
                copyFromPlugin(relative, File(staging, File(relative).name))
            }
            copyWebgl(File(staging, "webgl"))
            File(staging, ".version").writeText(pluginVersion, Charsets.UTF_8)
        } catch (error: Throwable) {
            staging.deleteRecursively()
            throw IOException("解包原生资源失败：${error.message}", error)
        }

        if (root.exists()) {
            // Windows 下被占用的旧 exe 不能覆盖：尽量整体换名，失败再逐文件覆盖
            val retired = File(root.parentFile, "runtime-old-${System.nanoTime()}")
            if (root.renameTo(retired)) {
                retired.deleteRecursively()
            }
        }
        if (!staging.renameTo(root)) {
            copyRecursively(staging, root)
            staging.deleteRecursively()
        }
        return root
    }

    private fun expectedFiles(): List<String> = listOf(
        "native/SaltReactor.Window.exe",
        "native/Microsoft.Web.WebView2.Core.dll",
        "native/Microsoft.Web.WebView2.WinForms.dll",
        "native/WebView2Loader.dll"
    )

    /** 插件目录布局为 <pluginPath>/classes/...，与打包时的资源路径一一对应。 */
    private fun sourceFile(relative: String): File? {
        val root = File(pluginPath)
        return listOf(File(root, "classes/$relative"), File(root, relative))
            .firstOrNull { it.isFile }
    }

    private fun isUpToDate(root: File, expected: List<String>): Boolean {
        if (!root.isDirectory) return false
        val stamp = File(root, ".version")
        if (!stamp.isFile || stamp.readText(Charsets.UTF_8).trim() != pluginVersion) return false
        val names = expected.map { File(it).name } + listOf("webgl/index.html", "webgl/app.js",
            "webgl/bridge.js", "webgl/style.css")
        for (name in names) {
            val target = File(root, name)
            if (!target.isFile) return false
            val relative = if (name.startsWith("webgl/")) name
            else expected.firstOrNull { File(it).name == name } ?: continue
            val source = sourceFile(relative)
            if (source != null && source.length() != target.length()) return false
        }
        return true
    }

    private fun copyFromPlugin(relative: String, target: File) {
        target.parentFile?.mkdirs()
        // PF4J 把 .spmod 解压为插件目录下的 classes/ 与 lib/；
        // 先按磁盘布局查找，找不到再退回类加载器资源。
        val root = File(pluginPath)
        val candidates = listOf(File(root, "classes/$relative"), File(root, relative))
        val fromDisk = candidates.firstOrNull { it.isFile }
        if (fromDisk != null) {
            Files.copy(fromDisk.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return
        }
        val stream: InputStream = javaClass.classLoader.getResourceAsStream(relative)
            ?: throw IOException("插件包中缺少资源 $relative")
        stream.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
    }

    private fun copyWebgl(targetDir: File) {
        val assets = listOf("index.html", "app.js", "bridge.js", "style.css")
        targetDir.mkdirs()
        for (asset in assets) copyFromPlugin("webgl/$asset", File(targetDir, asset))
    }

    private fun copyRecursively(source: File, target: File) {
        if (source.isDirectory) {
            target.mkdirs()
            source.listFiles()?.forEach { child -> copyRecursively(child, File(target, child.name)) }
        } else {
            target.parentFile?.mkdirs()
            Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

internal data class ReactorStatus(
    val audioState: String = "starting",
    val audioText: String = "",
    val audioHResult: Int = 0,
    val frames: Long = 0,
    val webgl: Boolean = false,
    val audioActive: Boolean = false,
    val energy: Double = 0.0,
    val sampleRate: Int = 44100
)

internal object SaltReactorPaths {
    fun dataDir(): File {
        val local = System.getenv("LOCALAPPDATA")
        val base = if (!local.isNullOrBlank()) File(local) else File(System.getProperty("java.io.tmpdir"))
        return File(base, "SaltReact")
    }
}
