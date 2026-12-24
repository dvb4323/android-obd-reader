package com.obdpi.core.transport

import com.obdpi.core.LinkState
import com.obdpi.core.LinkStatus
import com.obdpi.core.Log
import com.obdpi.core.Sink
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Interface chung cho mọi nguồn dữ liệu (bản Kotlin của src/obdpi/transports/base.py).
 * Transport chạy trong thread riêng và ĐẨY event ra [Sink] thay vì để tầng trên gọi hàm đọc đồng bộ.
 */
abstract class Transport(val kind: String) {
    @Volatile
    var stopping = false
        private set
    private var stopLatch = CountDownLatch(1)
    private var thread: Thread? = null
    private val statsLock = Any()
    private val stats = LinkedHashMap<String, Any?>()

    /**
     * Gọi khi thread transport chết vì lỗi KHÔNG lường trước (bug...). Trên Android, GatewayService dùng để
     * khởi động lại gateway (tương đương systemd Restart=always của bản Raspberry Pi OS).
     */
    @Volatile
    var onFatal: ((Throwable) -> Unit)? = null

    @Volatile
    var fatalError: String? = null
        private set

    /** Tên các tín hiệu transport tự đẩy ra (không qua DBC) — dùng để đặt cột cho CSV tín hiệu. */
    open val signalNames: List<String> get() = emptyList()

    fun start(sink: Sink) {
        check(thread == null) { "Transport đã chạy" }
        stopping = false
        stopLatch = CountDownLatch(1)
        thread = Thread({ safeRun(sink) }, "transport-$kind").apply {
            isDaemon = true
            start()
        }
    }

    private fun safeRun(sink: Sink) {
        try {
            run(sink)
        } catch (e: Throwable) {
            if (stopping) {
                Log.d(TAG, "Transport $kind dừng: $e")
                return
            }
            Log.e(TAG, "Transport $kind bị lỗi không mong đợi", e)
            fatalError = "${e.javaClass.simpleName}: ${e.message}"
            try {
                sink.accept(LinkStatus(LinkState.DOWN, "crash: ${e.message}"))
            } catch (_: Throwable) {
            }
            try {
                onFatal?.invoke(e)
            } catch (_: Throwable) {
            }
        }
    }

    fun stop(timeoutS: Double = 5.0) {
        stopping = true
        stopLatch.countDown()
        interrupt()
        val t = thread ?: return
        t.join((timeoutS * 1000).toLong())
        if (t.isAlive) Log.w(TAG, "Transport $kind không dừng trong ${timeoutS}s")
        thread = null
    }

    /** Ngủ tối đa [seconds]; trả true nếu được yêu cầu dừng trong lúc ngủ. */
    protected fun waitStop(seconds: Double): Boolean {
        if (seconds <= 0) return stopping
        return stopLatch.await((seconds * 1e6).toLong(), TimeUnit.MICROSECONDS) || stopping
    }

    /** Ghi đè để gỡ các lệnh đang block (đóng socket...). */
    protected open fun interrupt() {}

    /** Lệnh điều khiển từ WebSocket (sim_set...). Mặc định: không hỗ trợ. */
    open fun control(cmd: String, msg: JsonObject): Map<String, Any?> =
        throw IllegalArgumentException("Transport '$kind' không hỗ trợ lệnh '$cmd'")

    protected abstract fun run(sink: Sink)

    fun statsSnapshot(): Map<String, Any?> = synchronized(statsLock) { LinkedHashMap(stats) }

    protected fun stat(key: String, value: Any?) = synchronized(statsLock) { stats[key] = value }

    protected fun inc(key: String, by: Long = 1) = synchronized(statsLock) {
        stats[key] = ((stats[key] as? Long) ?: 0L) + by
    }

    protected fun statLong(key: String): Long = synchronized(statsLock) { (stats[key] as? Long) ?: 0L }

    companion object {
        private const val TAG = "transport"
    }
}
