package com.obdpi.core.server

import com.obdpi.core.Log
import com.obdpi.core.config.PublisherConfig
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * WebSocket server — cửa giao tiếp DUY NHẤT với UI của teammate (hợp đồng: docs/CONTRACT.md).
 * Chỉ lo vận chuyển; nội dung bản tin do [com.obdpi.core.Gateway] tạo trên thread engine.
 */
class WsServer(
    private val cfg: PublisherConfig,
    private val onClientOpen: (WebSocket) -> Unit,
    private val onClientText: (WebSocket, String) -> Unit,
) {
    private val started = CountDownLatch(1)

    @Volatile
    private var startError: Exception? = null

    private val server = object : WebSocketServer(InetSocketAddress(cfg.host, cfg.port)) {
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            Log.i(TAG, "Client kết nối: ${conn.remoteSocketAddress} (tổng ${connections.size})")
            onClientOpen(conn)
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
            Log.i(TAG, "Client ngắt: ${conn.remoteSocketAddress} (còn ${connections.size})")
        }

        override fun onMessage(conn: WebSocket, message: String) = onClientText(conn, message)

        override fun onError(conn: WebSocket?, ex: Exception) {
            if (conn == null) { // lỗi của server (ví dụ cổng đã bị chiếm) chứ không phải của 1 client
                startError = ex
                started.countDown()
                Log.e(TAG, "WebSocket server lỗi: ${ex.message}", ex)
            } else {
                Log.w(TAG, "WebSocket client ${conn.remoteSocketAddress} lỗi: ${ex.message}")
            }
        }

        override fun onStart() {
            started.countDown()
        }
    }.apply {
        isReuseAddr = true          // service Android khởi động lại ngay được, không chờ TIME_WAIT
        connectionLostTimeout = 10  // ping 10 s -> dọn client chết (giống ping_interval của bản Python)
        isTcpNoDelay = true
    }

    val port: Int get() = server.port
    val clientCount: Int get() = server.connections.size

    /** Mở cổng; ném IOException nếu không bind được (cổng bị chiếm, thiếu quyền INTERNET...). */
    fun start(timeoutS: Double = 5.0) {
        server.start()
        if (!started.await((timeoutS * 1000).toLong(), TimeUnit.MILLISECONDS)) {
            throw IOException("WebSocket server không khởi động được trong ${timeoutS}s")
        }
        startError?.let { throw IOException("Không mở được ws://${cfg.host}:${cfg.port}: ${it.message}", it) }
        Log.i(TAG, "WebSocket: ws://${cfg.host}:$port (${cfg.rateHz} Hz)")
    }

    fun broadcast(text: String) {
        if (server.connections.isEmpty()) return
        try {
            server.broadcast(text)
        } catch (e: Exception) {
            Log.d(TAG, "broadcast lỗi: ${e.message}")
        }
    }

    fun send(conn: WebSocket, text: String) {
        try {
            if (conn.isOpen) conn.send(text)
        } catch (e: Exception) {
            Log.d(TAG, "send lỗi: ${e.message}")
        }
    }

    fun stop() {
        try {
            server.stop(1000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.w(TAG, "Dừng WebSocket server lỗi: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "ws"
    }
}
