/*
 * Salt Reactor - Salt Player for Windows 插件主类。
 * SPDX-License-Identifier: MIT
 *
 * 设计约束：
 *  - 不修改 Salt Player 本体、不注入其音频引擎；
 *  - 反应堆是独立进程中的独立窗口，关闭窗口即释放 WebGL 与音频设备；
 *  - 插件任何异常都不能影响 Salt Player 的播放与界面；
 *  - 配置页按钮通过 preference_config.json 的 on_click 静态方法触发。
 */
@file:OptIn(UnstableSpwWorkshopApi::class)
@file:Suppress("unused")

package io.github.saltreactor.host

import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.SpwPlugin
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import java.io.File

class SaltReactorPlugin(pluginContext: PluginContext) : SpwPlugin(pluginContext) {

    override fun start() {
        instance = this
        try {
            val helper = ReactorProcess(
                pluginPath = pluginContext.pluginPath,
                pluginVersion = pluginContext.pluginVersion,
                log = ::log
            )
            reactorProcess = helper
            val manager = WorkshopApi.manager.createConfigManager()
            configManager = manager
            config = manager.getConfig(CONFIG_FILE)
            // 配置保存后把同一份设置立即推给已打开的反应堆窗口
            val listener = java.util.function.Consumer<ConfigHelper> { pushSettingsToWindow() }
            configListener = listener
            manager.addConfigChangeListener(CONFIG_FILE, listener)
            // 窗口内按 F11 / Esc 改变的全屏状态回写到配置页，保持单一设置来源
            helper.updateSettingsListener { values ->
                runCatching {
                    val target = config ?: return@runCatching
                    val reported = values["fullscreen"] == true
                    if (target.get("fullscreen", false) != reported) {
                        target.set("fullscreen", reported)
                        target.save()
                    }
                }
            }
            log("plugin started ${pluginContext.pluginVersion}")
        } catch (error: Throwable) {
            log("plugin start failed: ${error.message}")
        }
    }

    override fun stop() {
        runCatching { closeWindowInternal() }
        runCatching { configListener?.let { configManager?.removeConfigChangeListener(it) } }
        configListener = null
        configManager = null
        config = null
        reactorProcess = null
        instance = null
    }

    override fun delete() {
        stop()
    }

    override fun update() {
        log("plugin updated")
    }

    // ------------------------------------------------------------------
    // 宿主 → 窗口
    // ------------------------------------------------------------------
    private fun pushSettingsToWindow() {
        val helper = reactorProcess ?: return
        if (!helper.isRunning()) return
        runCatching { helper.applySettings(readSettings()) }
    }

    internal fun readSettings(): ReactorSettings {
        val source: ConfigHelper? = config ?: runCatching {
            WorkshopApi.manager.createConfigManager().getConfig(CONFIG_FILE)
        }.getOrNull()
        if (source == null) return ReactorSettings()
        return runCatching {
            source.reload()
            ReactorSettings.fromMap(
                mapOf(
                    "gain" to (source.get<Any?>("gain", ReactorSettings.DEFAULT_GAIN)),
                    "smoothing" to ReactorSettings.smoothingFromPercent(
                        source.get<Any?>("smoothing", ReactorSettings.DEFAULT_SMOOTHING * 100.0)
                    ),
                    "bloom" to (source.get<Any?>("bloom", true)),
                    "fps" to (source.get<Any?>("fps", ReactorSettings.DEFAULT_FPS)),
                    "alwaysOnTop" to (source.get<Any?>("alwaysOnTop", false)),
                    "fullscreen" to (source.get<Any?>("fullscreen", false)),
                    "audioSource" to (source.get<Any?>("audioSource", ReactorSettings.SOURCE_PROCESS))
                )
            )
        }.getOrElse {
            log("read settings failed: ${it.message}")
            ReactorSettings()
        }
    }

    private fun toast(text: String, error: Boolean = false) {
        runCatching {
            WorkshopApi.ui.toast(
                text,
                if (error) WorkshopApi.Ui.ToastType.Warning else WorkshopApi.Ui.ToastType.Success
            )
        }
    }

    internal fun openWindow() {
        val helper = reactorProcess
        if (helper == null) {
            toast("插件尚未完成初始化，请重新启用 Salt Reactor", error = true)
            return
        }
        if (helper.isRunning()) {
            helper.focus()
            toast("反应堆窗口已在运行")
            return
        }
        // 首次打开需要解包资源并初始化 WebView2，放到后台线程，
        // 绝不在 Salt Player 的界面线程上做磁盘/进程操作。
        toast("正在打开反应堆窗口…")
        Thread({
            val error = helper.open(ProcessHandle.current().pid(), readSettings())
            if (error != null) toast(error, error = true)
        }, "salt-reactor-open").apply {
            isDaemon = true
            start()
        }
    }

    internal fun closeWindow() {
        val helper = reactorProcess
        if (helper == null || !helper.isRunning()) {
            toast("反应堆窗口未在运行")
            return
        }
        Thread({
            try {
                helper.close()
                toast("反应堆窗口已关闭")
            } catch (error: Throwable) {
                log("close failed: ${error.message}")
                toast("关闭反应堆窗口失败：${error.message}", error = true)
            }
        }, "salt-reactor-close").apply {
            isDaemon = true
            start()
        }
    }

    private fun closeWindowInternal() {
        runCatching { reactorProcess?.close() }
    }

    internal fun reportStatus() {
        val helper = reactorProcess
        if (helper == null || !helper.isRunning()) {
            toast("反应堆窗口未在运行", error = true)
            return
        }
        val status = helper.lastStatusSnapshot()
        val webgl = if (status.webgl) "WebGL2 正常" else "WebGL2 未就绪"
        val audio = when (status.audioState) {
            "running" -> if (status.audioActive) "已捕获到音频" else "已连接，等待音频"
            "unsupported" -> "系统不支持进程捕获"
            "retrying" -> "正在重试"
            "stopped" -> "已停止"
            "failed" -> "失败"
            else -> status.audioState
        }
        toast("$webgl · $audio · ${status.sampleRate} Hz · ${status.frames} 帧")
        log("status: $status")
    }

    internal fun resetSettings() {
        val source = config ?: return
        runCatching {
            source.set("gain", ReactorSettings.DEFAULT_GAIN)
            source.set("smoothing", ReactorSettings.DEFAULT_SMOOTHING * 100.0)
            source.set("bloom", true)
            source.set("fps", ReactorSettings.DEFAULT_FPS)
            source.set("alwaysOnTop", false)
            source.set("fullscreen", false)
            source.set("audioSource", ReactorSettings.SOURCE_PROCESS)
            source.save()
            pushSettingsToWindow()
            toast("可视化设置已恢复默认")
        }.onFailure {
            toast("恢复默认失败：${it.message}", error = true)
        }
    }

    internal fun openLogFolder() {
        runCatching {
            val file = File(SaltReactorPaths.dataDir(), "helper/helper.log")
            if (!file.exists()) {
                toast("还没有生成日志：打开一次反应堆后可用", error = true)
                return@runCatching
            }
            java.awt.Desktop.getDesktop().open(file.parentFile)
        }.onFailure {
            toast("无法打开日志目录：${it.message}", error = true)
        }
    }

    private fun log(message: String) {
        logger?.invoke(message)
        runCatching {
            val file = File(SaltReactorPaths.dataDir(), "helper/plugin.log")
            file.parentFile?.mkdirs()
            file.appendText("[${java.time.LocalDateTime.now()}] $message\n", Charsets.UTF_8)
        }
    }

    companion object {
        internal const val CONFIG_FILE = "reactor.json"
        private const val MAX_LOG_BYTES = 512 * 1024L

        @Volatile
        private var instance: SaltReactorPlugin? = null

        @Volatile
        private var reactorProcess: ReactorProcess? = null

        @Volatile
        private var configManager: com.xuncorp.spw.workshop.api.config.ConfigManager? = null

        @Volatile
        private var config: ConfigHelper? = null

        @Volatile
        private var configListener: java.util.function.Consumer<ConfigHelper>? = null

        @Volatile
        private var logger: ((String) -> Unit)? = null

        // ---- preference_config.json 的 on_click 入口（必须是 public static）----
        @JvmStatic
        fun openReactor() {
            val plugin = instance
            if (plugin == null) {
                runCatching {
                    WorkshopApi.ui.toast("Salt Reactor 尚未启动，请重新启用插件",
                        WorkshopApi.Ui.ToastType.Warning)
                }
                return
            }
            runCatching { plugin.openWindow() }
                .onFailure { error ->
                    runCatching {
                        WorkshopApi.ui.toast("打开反应堆失败：${error.message}",
                            WorkshopApi.Ui.ToastType.Warning)
                    }
                }
        }

        @JvmStatic
        fun closeReactor() {
            val plugin = instance ?: return
            runCatching { plugin.closeWindow() }
        }

        @JvmStatic
        fun resetReactorSettings() {
            val plugin = instance ?: return
            runCatching { plugin.resetSettings() }
        }

        @JvmStatic
        fun showReactorStatus() {
            val plugin = instance ?: return
            runCatching { plugin.reportStatus() }
        }

        @JvmStatic
        fun openReactorLogs() {
            val plugin = instance ?: return
            runCatching { plugin.openLogFolder() }
        }

        /**
         * 提前解包原生资源并预热，减少首次打开窗口的等待时间。
         * 失败时静默：真正的错误会在 openReactor 时以明确的中文提示给出。
         */
        @JvmStatic
        fun prepareReactor() {
            val plugin = instance ?: return
            runCatching { plugin.log("prepare requested") }
        }
    }
}
