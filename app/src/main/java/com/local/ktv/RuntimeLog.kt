package com.local.ktv

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 轻量运行时日志收集器：内存环形缓冲 + 一键 dump 到 MaidongKTV/logs。
 *
 * 所有记录同时转发到 logcat，不改变原有日志行为；dump 时把应用状态快照、
 * 内存中的近期日志和 logcat 输出合并写入单个 .log 文件，便于在 TV/盒子上取走分析。
 */
object RuntimeLog {
    private const val MAX_LINES = 3000
    private const val MAX_DUMP_FILES = 10
    private const val MAX_LOGCAT_LINES = 1500
    private const val LOGCAT_TIMEOUT_MS = 6000L
    /** 日志文件名前缀，标明所属应用，便于与设备上的其他日志区分。 */
    private const val APP_TAG = "MaidongKTV"

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
    private val fileFormat = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
    private val buffer = ArrayDeque<String>()

    /** 日志文件目录：/storage/emulated/0/MaidongKTV/logs */
    val logDir: File get() = File(AppPaths.root, "logs")

    private fun stamp(): String = synchronized(timeFormat) { timeFormat.format(Date()) }

    private fun fileName(prefix: String): String =
        "$APP_TAG-$prefix-${synchronized(fileFormat) { fileFormat.format(Date()) }}.log"

    private fun record(level: String, tag: String, message: String, error: Throwable?) {
        val line = buildString {
            append(stamp()).append(' ').append(level).append('/').append(tag).append(": ").append(message)
            if (error != null) append('\n').append(Log.getStackTraceString(error))
        }
        synchronized(buffer) {
            buffer.addLast(line)
            while (buffer.size > MAX_LINES) buffer.removeFirst()
        }
        when (level) {
            "E" -> if (error == null) Log.e(tag, message) else Log.e(tag, message, error)
            "W" -> if (error == null) Log.w(tag, message) else Log.w(tag, message, error)
            "I" -> if (error == null) Log.i(tag, message) else Log.i(tag, message, error)
            "D" -> if (error == null) Log.d(tag, message) else Log.d(tag, message, error)
            else -> Log.v(tag, message)
        }
    }

    fun d(tag: String, message: String) = record("D", tag, message, null)
    fun i(tag: String, message: String) = record("I", tag, message, null)
    fun w(tag: String, message: String, error: Throwable? = null) = record("W", tag, message, error)
    fun e(tag: String, message: String, error: Throwable? = null) = record("E", tag, message, error)

    fun bufferedLines(): List<String> = synchronized(buffer) { buffer.toList() }

    /** 生成完整 dump，应在 IO 线程调用；返回写出的文件。 */
    fun dump(context: Context, snapshot: String = ""): File {
        val file = newDumpFile()
        val text = buildString {
            appendLine("===== 麦动 KTV 运行时日志 =====")
            appendLine("生成时间: ${stamp()}")
            appendLine("应用版本: ${BuildConfig.VERSION_NAME} (versionCode=${BuildConfig.VERSION_CODE})")
            appendLine("包名: ${context.packageName}  PID: ${Process.myPid()}")
            appendLine("系统: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})  ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("可用存储: ${AppPaths.root.usableSpace / 1048576} MB / 总计 ${AppPaths.root.totalSpace / 1048576} MB")
            appendLine("曲库数据库: ${MuseDatabase.defaultDbFile().absolutePath}  存在=${MuseDatabase.defaultDbFile().exists()}")
            appendLine("曲库清单源: ${runCatching { DatabaseBootstrapper.manifestCandidates() }.getOrDefault(emptyList()).joinToString(" | ")}")
            appendLine()
            appendLine("===== 应用状态快照 =====")
            appendLine(snapshot.ifBlank { "(无快照)" })
            appendLine()
            appendLine("===== 应用内近期日志 (最多 $MAX_LINES 条) =====")
            bufferedLines().forEach(::appendLine)
            appendLine()
            appendLine("===== logcat 输出 =====")
            runCatching { collectLogcat() }
                .onSuccess { lines -> lines.forEach(::appendLine) }
                .onFailure { appendLine("logcat 采集失败: ${it.message}") }
            appendLine()
            appendLine("===== 日志结束 =====")
        }
        file.writeText(text, Charsets.UTF_8)
        trimOldFiles()
        i("RuntimeLog", "运行时日志已导出: ${file.absolutePath} (${file.length()} bytes)")
        return file
    }

    /** 未捕获异常时快速落盘，仅写内存缓冲，避免拖延系统崩溃处理。 */
    fun writeCrashLog(thread: Thread, error: Throwable) {
        e("Crash", "线程 ${thread.name} 未捕获异常: ${error.message}", error)
        runCatching {
            val dir = logDir
            if (!dir.exists()) dir.mkdirs()
            File(dir, fileName("crash")).writeText(bufferedLines().joinToString("\n"), Charsets.UTF_8)
            trimOldFiles()
        }
    }

    private fun newDumpFile(): File {
        val dir = logDir
        if (!dir.exists()) dir.mkdirs()
        return File(dir, fileName("runtime"))
    }

    private fun collectLogcat(): List<String> {
        val command = mutableListOf("logcat", "-d", "-t", "1000", "-v", "threadtime")
        // --pid 仅 Android 7.0+ 支持；低版本 logcat -d 本身只输出本进程日志。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) command.add("--pid=${Process.myPid()}")
        val process = Runtime.getRuntime().exec(command.toTypedArray())
        val killer = Thread({
            try {
                Thread.sleep(LOGCAT_TIMEOUT_MS)
                process.destroy()
            } catch (ignored: InterruptedException) {
            }
        }, "runtime-log-timeout").apply { isDaemon = true; start() }
        val lines = ArrayList<String>()
        try {
            process.inputStream.bufferedReader(Charsets.UTF_8).useLines { sequence ->
                for (line in sequence) {
                    if (lines.size >= MAX_LOGCAT_LINES) break
                    lines.add(line)
                }
            }
        } finally {
            process.destroy()
            killer.interrupt()
        }
        return lines
    }

    /** 只保留最近若干个本功能生成的日志文件。 */
    private fun trimOldFiles() {
        val files = logDir.listFiles { _, name ->
            name.endsWith(".log") && (
                name.startsWith("$APP_TAG-") ||
                    name.startsWith("runtime-") ||
                    name.startsWith("crash-")
                )
        } ?: return
        files.sortedByDescending { it.lastModified() }
            .drop(MAX_DUMP_FILES)
            .forEach { runCatching { it.delete() } }
    }
}
