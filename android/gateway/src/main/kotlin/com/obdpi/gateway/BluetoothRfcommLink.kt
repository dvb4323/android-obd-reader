package com.obdpi.gateway

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.obdpi.core.Log
import com.obdpi.core.config.LinkConfig
import com.obdpi.core.elm.ByteLink
import com.obdpi.core.elm.LinkException
import com.obdpi.core.elm.LinkFactory
import com.obdpi.core.elm.TcpLink
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Bluetooth Classic SPP (RFCOMM) tới Vgate iCar Pro 2S — tương đương RfcommLink (socket AF_BLUETOOTH) của bản Python.
 *
 * Kinh nghiệm với adapter ELM327 trên Android (đã gặp ở bản smart-obd-android gốc):
 *  - thử lần lượt: SPP UUID (secure) -> SPP insecure -> kênh RFCOMM cố định (reflection); nhiều clone chỉ nhận 1 kiểu;
 *  - kết nối thất bại thì NÉM LỖI (bản gốc đánh dấu "đã kết nối" dù fail);
 *  - InputStream của BluetoothSocket không có timeout -> đọc ở thread riêng, [read] chờ trên hàng đợi có timeout.
 *  - Vgate chỉ nhận MỘT kết nối RFCOMM. [close] cắt cả socket đang connect() dở: nếu không, socket đó có thể kết
 *    nối xong SAU khi gateway đã dừng và giữ Vgate, làm lần Start / khởi động lại sau không kết nối được nữa.
 *  - Mở lại ngay sau khi vừa đóng thì adapter có thể chưa kịp nhả kết nối cũ -> chờ đủ [SETTLE_MS] cho cùng MAC.
 */
@SuppressLint("MissingPermission") // quyền BLUETOOTH_CONNECT được kiểm tra trong open()
class BluetoothRfcommLink(
    context: Context,
    private val mac: String,
    private val channel: String = "1",
    private val connectTimeoutS: Double = 10.0,
) : ByteLink {
    private val ctx = context.applicationContext

    @Volatile
    private var socket: BluetoothSocket? = null

    @Volatile
    private var connecting: BluetoothSocket? = null // socket đang connect() dở (close() phải cắt được)

    @Volatile
    private var closed = false // đã close(): open() dừng, không thử cách kết nối tiếp theo
    private var output: OutputStream? = null
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val eof = ByteArray(1) // đánh dấu "mất kết nối" (so sánh theo tham chiếu)

    @Volatile
    private var readerError: String? = null
    private var deviceName: String? = null

    override fun open() {
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw LinkException("Thiết bị này không có Bluetooth")
        if (Build.VERSION.SDK_INT >= 31 &&
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            throw LinkException("Chưa cấp quyền Bluetooth (Thiết bị ở gần) cho OBD Gateway")
        }
        if (!adapter.isEnabled) throw LinkException("Bluetooth đang tắt")
        val addr = mac.trim().uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(addr) || addr == "00:00:00:00:00:00") {
            throw LinkException("Chưa chọn Vgate: MAC '$mac' không hợp lệ — bấm \"Chọn thiết bị\" trên OBD Gateway")
        }
        val device = adapter.getRemoteDevice(addr)
        deviceName = try {
            device.name
        } catch (_: SecurityException) {
            null
        }
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            Log.w(TAG, "$addr chưa ghép đôi — vào Cài đặt > Bluetooth ghép đôi Vgate (PIN 1234) trước")
        }
        try {
            adapter.cancelDiscovery() // đang quét thiết bị thì RFCOMM connect rất chậm / lỗi
        } catch (_: SecurityException) {
        }
        waitSettle(addr)

        val channels = if (channel.equals("auto", true)) listOf(1, 2, 3) else listOfNotNull(channel.toIntOrNull())
        val attempts = buildList<Pair<String, () -> BluetoothSocket>> {
            add("SPP" to { device.createRfcommSocketToServiceRecord(SPP_UUID) })
            add("SPP insecure" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) })
            for (ch in channels) {
                add("kênh $ch" to {
                    device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(device, ch) as BluetoothSocket
                })
            }
        }
        var last: Throwable? = null
        for ((name, make) in attempts) {
            if (closed) throw LinkException(CLOSED_MSG)
            val s = try {
                make()
            } catch (e: Throwable) {
                last = e
                continue
            }
            connecting = s
            try {
                if (closed) throw IOException(CLOSED_MSG) // close() chen vào giữa make() và connecting = s
                connectWithTimeout(s)
                if (closed) throw IOException(CLOSED_MSG) // kết nối xong đúng lúc bị đóng -> không giữ lại
                socket = s
                output = s.outputStream
                startReader(s.inputStream)
                Log.i(TAG, "Bluetooth đã kết nối ${deviceName ?: ""} $addr ($name)")
                return
            } catch (e: IOException) {
                last = e
                try {
                    s.close()
                } catch (_: IOException) {
                }
                if (closed) throw LinkException(CLOSED_MSG, e)
                Log.i(TAG, "RFCOMM $name tới $addr lỗi: ${e.message} -> thử cách tiếp theo")
            } finally {
                connecting = null
            }
        }
        throw LinkException(
            "Không kết nối được Vgate $addr (${attempts.joinToString { it.first }}): ${last?.message}. " +
                "Vgate đã cắm vào xe, bật khoá điện, đã ghép đôi (PIN 1234), không app nào khác đang chiếm?",
        )
    }

    /** Vừa đóng kết nối tới [addr] (lần chạy trước / gateway vừa khởi động lại) -> chờ adapter nhả hẳn rồi mới mở. */
    private fun waitSettle(addr: String) {
        val last = lastClosedNs[addr] ?: return
        var waitMs = SETTLE_MS - (System.nanoTime() - last) / 1_000_000
        if (waitMs <= 0) return
        Log.i(TAG, "Vừa đóng kết nối tới $addr -> chờ ${waitMs} ms cho Vgate nhả kết nối cũ")
        try {
            while (waitMs > 0 && !closed) {
                val step = minOf(waitMs, 100L)
                Thread.sleep(step)
                waitMs -= step
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LinkException("bluetooth: bị ngắt khi chờ Vgate", e)
        }
        if (closed) throw LinkException(CLOSED_MSG)
    }

    /** connect() của BluetoothSocket không có timeout -> đóng socket từ thread khác khi quá hạn. */
    private fun connectWithTimeout(s: BluetoothSocket) {
        val done = java.util.concurrent.CountDownLatch(1)
        Thread({
            if (!done.await((connectTimeoutS * 1000).toLong(), TimeUnit.MILLISECONDS)) {
                try {
                    s.close()
                } catch (_: IOException) {
                }
            }
        }, "bt-connect-timeout").apply {
            isDaemon = true
            start()
        }
        try {
            s.connect()
        } finally {
            // countDown() là đủ để watchdog thoát. KHÔNG interrupt(): ngắt trúng lúc đang await() -> InterruptedException
            // không ai bắt -> chết cả app ngay sau khi kết nối thành công (gặp trên Vgate thật, 24-12-2026).
            done.countDown()
        }
    }

    private fun startReader(input: InputStream) {
        queue.clear()
        readerError = null
        Thread({
            val buf = ByteArray(4096)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) {
                        readerError = "adapter đóng kết nối"
                        break
                    }
                    if (n > 0) queue.put(buf.copyOf(n))
                }
            } catch (e: IOException) {
                readerError = e.message ?: "mất kết nối Bluetooth"
            } finally {
                queue.put(eof)
            }
        }, "bt-reader").apply {
            isDaemon = true
            start()
        }
    }

    override fun read(timeoutS: Double): ByteArray {
        if (socket == null) throw LinkException("bluetooth chưa mở")
        val first = queue.poll((timeoutS * 1000).toLong().coerceAtLeast(1), TimeUnit.MILLISECONDS) ?: return ByteArray(0)
        if (first === eof) {
            queue.put(eof)
            throw LinkException("bluetooth: ${readerError ?: "mất kết nối"}")
        }
        var out = first
        while (true) { // gom thêm những gì đã có sẵn, không chờ
            val more = queue.peek() ?: break
            if (more === eof) break
            out += queue.poll()!!
        }
        return out
    }

    override fun write(data: ByteArray) {
        val out = output ?: throw LinkException("bluetooth chưa mở")
        try {
            out.write(data)
            out.flush()
        } catch (e: IOException) {
            throw LinkException("bluetooth write lỗi: ${e.message}", e)
        }
    }

    /** An toàn khi gọi từ thread khác (Transport.stop): cắt cả kết nối đang thành lập. */
    override fun close() {
        closed = true
        val open = listOfNotNull(connecting, socket)
        for (s in open) {
            try {
                s.close()
            } catch (_: IOException) {
            }
        }
        if (open.isNotEmpty()) lastClosedNs[mac.trim().uppercase()] = System.nanoTime()
        socket = null
        output = null
    }

    override fun describe(): String = "bt://${mac.uppercase()}" + (deviceName?.let { " ($it)" } ?: "")

    companion object {
        private const val TAG = "bluetooth"
        private const val CLOSED_MSG = "bluetooth: đã đóng (gateway dừng / khởi động lại) trong lúc kết nối"
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        /** Thời gian tối thiểu giữa lần đóng và lần mở lại tới cùng một adapter. */
        const val SETTLE_MS = 1000L

        /** MAC -> lúc đóng kết nối gần nhất (System.nanoTime), dùng chung cho mọi link (gateway, màn hình dò DID). */
        private val lastClosedNs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    }
}

/** rfcomm -> Bluetooth (Android); tcp -> TcpLink (ELM327-emulator / adapter WiFi). */
class AndroidLinkFactory(private val context: Context) : LinkFactory {
    override fun create(cfg: LinkConfig): ByteLink = when (cfg.type) {
        "rfcomm" -> BluetoothRfcommLink(context, cfg.mac, cfg.channel, cfg.connectTimeoutS)
        "tcp" -> TcpLink(cfg.host, cfg.tcpPort, cfg.connectTimeoutS)
        else -> throw LinkException("link.type '${cfg.type}' không dùng được trên Android — đổi thành rfcomm (Bluetooth) hoặc tcp")
    }
}
