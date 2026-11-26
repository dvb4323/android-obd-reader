package com.obdpi.core.elm

import com.obdpi.core.config.LinkConfig
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** Mất kết nối / không mở được kênh byte tới adapter. */
class LinkException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Kênh byte tới adapter ELM327 (bản Kotlin của src/obdpi/elm/link.py).
 * Android cài đặt Bluetooth RFCOMM ở module :gateway (BluetoothRfcommLink); core có sẵn [TcpLink].
 */
interface ByteLink {
    fun open()
    fun close()
    fun write(data: ByteArray)

    /** Trả về mảng rỗng nếu hết [timeoutS] mà không có dữ liệu. Ném [LinkException] nếu mất kết nối. */
    fun read(timeoutS: Double): ByteArray
    fun describe(): String
}

fun interface LinkFactory {
    fun create(cfg: LinkConfig): ByteLink
}

/** TCP: ELM327-emulator trên PC (`python -m elm -n 35000`) hoặc adapter WiFi (192.168.0.10:35000). */
class TcpLink(private val host: String, private val port: Int, private val connectTimeoutS: Double = 10.0) : ByteLink {
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val buf = ByteArray(4096)

    override fun open() {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), (connectTimeoutS * 1000).toInt())
        } catch (e: IOException) {
            s.close()
            throw LinkException("Không kết nối được tcp://$host:$port: ${e.message}", e)
        }
        socket = s
        input = s.getInputStream()
        output = s.getOutputStream()
    }

    override fun close() {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
        socket = null
        input = null
        output = null
    }

    override fun write(data: ByteArray) {
        val out = output ?: throw LinkException("tcp chưa mở")
        try {
            out.write(data)
            out.flush()
        } catch (e: IOException) {
            throw LinkException("tcp write lỗi: ${e.message}", e)
        }
    }

    override fun read(timeoutS: Double): ByteArray {
        val s = socket ?: throw LinkException("tcp chưa mở")
        val inp = input ?: throw LinkException("tcp chưa mở")
        try {
            s.soTimeout = (timeoutS * 1000).toInt().coerceAtLeast(1)
            val n = inp.read(buf)
            if (n < 0) throw LinkException("tcp: adapter đóng kết nối")
            return buf.copyOf(n)
        } catch (_: SocketTimeoutException) {
            return ByteArray(0)
        } catch (e: LinkException) {
            throw e
        } catch (e: IOException) {
            throw LinkException("tcp read lỗi: ${e.message}", e)
        }
    }

    override fun describe(): String = "tcp://$host:$port"
}

/** Factory mặc định của core: chỉ có TCP. Android thêm rfcomm (Bluetooth) trong module :gateway. */
object DefaultLinkFactory : LinkFactory {
    override fun create(cfg: LinkConfig): ByteLink = when (cfg.type) {
        "tcp" -> TcpLink(cfg.host, cfg.tcpPort, cfg.connectTimeoutS)
        "rfcomm" -> throw LinkException("rfcomm (Bluetooth) chỉ có trong app Android — trên PC dùng link.type=tcp hoặc bản Python")
        else -> throw LinkException("link.type '${cfg.type}' không được hỗ trợ trên Android (dùng rfcomm hoặc tcp)")
    }
}
