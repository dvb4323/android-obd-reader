package com.obdpi.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logging tối giản, không phụ thuộc thư viện: trên PC in ra stderr, trên Android module :gateway
 * gán [Log.output] = android.util.Log. Giữ thêm các dòng gần nhất ([recent]) để hiện trên màn hình chẩn đoán
 * (Raspberry Pi chạy Android không có terminal để xem log).
 */
object Log {
    enum class Level { DEBUG, INFO, WARN, ERROR }

    fun interface Output {
        fun write(level: Level, tag: String, message: String, error: Throwable?)
    }

    @Volatile
    var minLevel: Level = Level.INFO

    @Volatile
    var output: Output = Output { level, tag, message, error ->
        System.err.println("${level.name.padEnd(5)} $tag: $message")
        error?.printStackTrace()
    }

    private const val RECENT_MAX = 200
    private val recentLines = ArrayDeque<String>()
    private val timeFmt = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.ROOT) }

    fun d(tag: String, message: String) = log(Level.DEBUG, tag, message, null)
    fun i(tag: String, message: String) = log(Level.INFO, tag, message, null)
    fun w(tag: String, message: String, error: Throwable? = null) = log(Level.WARN, tag, message, error)
    fun e(tag: String, message: String, error: Throwable? = null) = log(Level.ERROR, tag, message, error)

    fun log(level: Level, tag: String, message: String, error: Throwable?) {
        if (level < minLevel) return
        if (level >= Level.INFO) {
            val suffix = error?.let { " (${it.javaClass.simpleName}: ${it.message})" } ?: ""
            val line = "${timeFmt.get()!!.format(Date())} ${level.name[0]} $tag: $message$suffix"
            synchronized(recentLines) {
                recentLines.addLast(line)
                while (recentLines.size > RECENT_MAX) recentLines.removeFirst()
            }
        }
        try {
            output.write(level, tag, message, error)
        } catch (_: Throwable) {
            // log không bao giờ được làm hỏng luồng dữ liệu
        }
    }

    /** Các dòng log gần nhất (INFO trở lên), cũ trước mới sau. */
    fun recent(max: Int = 50): List<String> = synchronized(recentLines) { recentLines.toList().takeLast(max) }

    fun parseLevel(name: String): Level =
        when (name.trim().uppercase()) {
            "DEBUG" -> Level.DEBUG
            "WARNING", "WARN" -> Level.WARN
            "ERROR", "CRITICAL" -> Level.ERROR
            else -> Level.INFO
        }
}

/** Đồng hồ: monotonic (đo khoảng thời gian) và epoch (timestamp gửi cho UI / ghi log). */
object Clock {
    fun monotonic(): Double = System.nanoTime() / 1e9
    fun epoch(): Double = System.currentTimeMillis() / 1000.0
}
