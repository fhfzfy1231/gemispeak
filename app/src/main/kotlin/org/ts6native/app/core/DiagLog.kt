package org.ts6native.app.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 带时间戳的诊断日志 + 崩溃栈持久化（写入 `filesDir/last-crash.log`）。
 */
object DiagLog {
    private const val MAX_LINES = 500
    private const val CRASH_FILE = "last-crash.log"
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val buffer = ArrayDeque<String>(MAX_LINES)
    private var crashFile: File? = null

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        val file = File(context.applicationContext.filesDir, CRASH_FILE)
        crashFile = file
        if (file.exists()) {
            val prev = runCatching { file.readText() }.getOrDefault("").trim()
            if (prev.isNotEmpty()) {
                append("E", "CRASH", "===== 上次闪退堆栈 =====")
                prev.lineSequence().take(80).forEach { append("E", "CRASH", it) }
                append("E", "CRASH", "========================")
            }
            runCatching { file.delete() }
        }

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                file.writeText("Thread: ${thread.name}\n$sw")
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    @Synchronized
    fun info(tag: String, message: String) {
        append("I", tag, message)
    }

    @Synchronized
    fun warn(tag: String, message: String) {
        append("W", tag, message)
    }

    @Synchronized
    fun error(tag: String, message: String, throwable: Throwable? = null) {
        val suffix = throwable?.let { " (${it.javaClass.simpleName}: ${it.message})" }.orEmpty()
        append("E", tag, message + suffix)
    }

    @Synchronized
    fun clear() {
        buffer.clear()
        _lines.value = emptyList()
    }

    @Synchronized
    fun exportText(): String = buffer.joinToString("\n")

    private fun append(level: String, tag: String, message: String) {
        val line = "${fmt.format(Date())} [$level/$tag] $message"
        if (buffer.size >= MAX_LINES) {
            buffer.removeFirst()
        }
        buffer.addLast(line)
        _lines.value = buffer.toList()
    }
}
