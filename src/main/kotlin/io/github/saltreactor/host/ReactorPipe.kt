/*
 * Salt Reactor - 插件侧的控制通道。
 * SPDX-License-Identifier: MIT
 *
 * 使用两条单向命名管道，而不是一条双向管道：
 *   <name>-in   插件 → 辅助进程（命令）
 *   <name>-out  辅助进程 → 插件（ready / status / settings）
 *
 * 这样每个方向各有一个只读 / 只写的客户端句柄，读线程与写线程不会
 * 争抢同一句柄的 I/O 路径。之前用单个双向句柄时，阻塞读会卡住关闭命令，
 * 只能靠超时强制结束进程。
 *
 * send() 永不阻塞调用线程：写入进入有界队列，由独立写线程完成。
 * 调用方是 Salt Player 的配置回调线程，阻塞它等于卡死播放器。
 */
package io.github.saltreactor.host

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class ReactorPipe(
    baseName: String,
    private val onMessage: (String) -> Unit,
    private val onClosed: () -> Unit,
    private val log: (String) -> Unit
) {
    private val inboundName = "$baseName-in"
    private val outboundName = "$baseName-out"
    private val disposed = AtomicBoolean(false)
    private val outgoing = ArrayBlockingQueue<String>(64)
    private val writeGate = Any()
    @Volatile
    private var writeStream: OutputStream? = null
    @Volatile
    private var readStream: InputStream? = null
    private var writerThread: Thread? = null
    private var readerThread: Thread? = null
    @Volatile
    private var readConnected = false
    @Volatile
    private var writeConnected = false

    fun start() {
        writerThread = Thread(::writeLoop, "salt-reactor-pipe-writer").apply {
            isDaemon = true
            start()
        }
        readerThread = Thread(::readLoop, "salt-reactor-pipe-reader").apply {
            isDaemon = true
            start()
        }
    }

    /** 出站方向：辅助进程 → 插件（只读客户端句柄）。 */
    private fun readLoop() {
        var attempt = 0
        while (!disposed.get() && attempt < 300) {
            var input: InputStream? = null
            try {
                input = BufferedInputStream(FileInputStream("\\\\.\\pipe\\$outboundName"))
                readStream = input
                readConnected = true
                log("pipe reading on $outboundName")
                val buffer = ByteArray(4096)
                val line = StringBuilder()
                while (!disposed.get()) {
                    val count = try {
                        input.read(buffer)
                    } catch (error: IOException) {
                        if (!disposed.get()) log("pipe read ended: ${error.message}")
                        break
                    }
                    if (count <= 0) break
                    var start = 0
                    for (i in 0 until count) {
                        if (buffer[i] == '\n'.code.toByte()) {
                            line.append(String(buffer, start, i - start, Charsets.UTF_8))
                            start = i + 1
                            val text = line.toString().trim()
                            line.setLength(0)
                            if (text.isNotEmpty()) onMessage(text)
                        }
                    }
                    if (start < count) {
                        line.append(String(buffer, start, count - start, Charsets.UTF_8))
                    }
                }
            } catch (error: IOException) {
                if (disposed.get()) return
                attempt++
                try { Thread.sleep(100) } catch (_: InterruptedException) { return }
            } catch (error: SecurityException) {
                log("pipe access denied: ${error.message}")
                break
            } finally {
                readConnected = false
                readStream = null
                try { input?.close() } catch (_: IOException) { }
            }
            if (!disposed.get()) {
                try { Thread.sleep(120) } catch (_: InterruptedException) { return }
                attempt++
            }
        }
        if (!disposed.get()) {
            log("pipe reader finished")
            onClosed()
        }
    }

    /** 入站方向：插件 → 辅助进程（只写客户端句柄）。 */
    private fun writeLoop() {
        var attempt = 0
        while (!disposed.get() && attempt < 300) {
            if (writeStream == null) {
                try {
                    val stream = BufferedOutputStream(FileOutputStream("\\\\.\\pipe\\$inboundName"))
                    synchronized(writeGate) { writeStream = stream }
                    writeConnected = true
                    log("pipe writing on $inboundName")
                    attempt = 0
                } catch (error: IOException) {
                    attempt++
                    try { Thread.sleep(100) } catch (_: InterruptedException) { return }
                    continue
                } catch (error: SecurityException) {
                    log("pipe access denied: ${error.message}")
                    return
                }
            }

            val message = try {
                outgoing.poll(500, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return
            } ?: continue

            val target = synchronized(writeGate) { writeStream }
            if (target == null) {
                requeue(message)
                continue
            }
            try {
                target.write((message + "\n").toByteArray(Charsets.UTF_8))
                target.flush()
                if (message.contains("\"cmd\":\"close\"")) log("close command delivered")
            } catch (error: IOException) {
                log("pipe write failed: ${error.message}; reconnecting")
                writeConnected = false
                synchronized(writeGate) {
                    try { writeStream?.close() } catch (_: IOException) { }
                    writeStream = null
                }
                // 重连后补发，避免丢失关闭 / 设置命令
                requeue(message)
            }
        }
        log("pipe writer finished")
    }

    private fun requeue(message: String) {
        if (!outgoing.offer(message)) {
            outgoing.poll()
            outgoing.offer(message)
        }
    }

    val isConnected: Boolean
        get() = (readConnected || writeConnected) && !disposed.get()

    /** 非阻塞入队；close 命令清空积压优先执行。 */
    fun send(json: String) {
        if (disposed.get()) return
        if (json.contains("\"cmd\":\"close\"")) {
            outgoing.clear()
            outgoing.offer(json)
            return
        }
        if (!outgoing.offer(json)) {
            outgoing.poll()
            outgoing.offer(json)
        }
    }

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        outgoing.clear()
        synchronized(writeGate) {
            try { writeStream?.close() } catch (_: IOException) { }
            writeStream = null
        }
        try { readStream?.close() } catch (_: IOException) { }
        writeConnected = false
        readConnected = false
        try { writerThread?.join(300) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try { readerThread?.join(300) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
