package com.obdpi.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * SDK cho UI của teammate — kết nối gateway obdpi qua WebSocket theo hợp đồng v1 (docs/CONTRACT.md).
 *
 * ```kotlin
 * val client = VehicleClient("ws://127.0.0.1:8765").start()
 * lifecycleScope.launch { client.snapshots.collect { s -> render(s) } }          // 30 Hz
 * lifecycleScope.launch { client.events.collect { e -> if (e.name == "brake_pressed") ... } }
 * val s = client.latest()                       // null nếu mất dữ liệu > 0,5 s (quy tắc 3)
 * if (s != null && s.interlockOk && s.isValid("steer_deg")) { val angle = s.steerDeg!! }
 * client.request("mark", mapOf("label" to "challenge_3_start"))   // suspend
 * client.close()
 * ```
 * Tự kết nối lại khi mất kết nối (backoff 0,5 -> 5 s). An toàn khi gọi từ nhiều thread.
 *
 * Android: app UI cần quyền INTERNET và cho phép cleartext tới 127.0.0.1
 * (`android:usesCleartextTraffic="true"` hoặc network_security_config) — xem android/README.md.
 */
class VehicleClient(
    val url: String = DEFAULT_URL,
    private val staleAfterMs: Long = 500,
    private val reconnectMinMs: Long = 500,
    private val reconnectMaxMs: Long = 5000,
    http: OkHttpClient? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val http: OkHttpClient = http ?: OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private val _snapshots = MutableStateFlow<VehicleSnapshot?>(null)
    private val _statePackets = MutableSharedFlow<VehicleSnapshot>(
        extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val _events = MutableSharedFlow<VehicleEvent>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val _connection = MutableStateFlow(ConnectionState.DISCONNECTED)
    private val _hello = MutableStateFlow<Hello?>(null)

    /** Bản tin `state` mới nhất (giữ cả khi đã cũ — dùng [latest] nếu cần kiểm tra độ tươi). */
    val snapshots: StateFlow<VehicleSnapshot?> = _snapshots.asStateFlow()

    /** Ordered state packets for measurements. Check seq for gaps if a consumer falls behind. */
    val statePackets: SharedFlow<VehicleSnapshot> = _statePackets.asSharedFlow()

    /** Event (gear_changed, brake_pressed, interlock_changed, ...). Chỉ nhận event phát SAU khi collect. */
    val events: SharedFlow<VehicleEvent> = _events.asSharedFlow()
    val connection: StateFlow<ConnectionState> = _connection.asStateFlow()
    val hello: StateFlow<Hello?> = _hello.asStateFlow()

    @Volatile
    private var ws: WebSocket? = null

    @Volatile
    private var closed = false
    private var loopJob: Job? = null
    private val ids = AtomicLong()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Reply>>()

    @Volatile
    var messagesReceived = 0L
        private set

    fun start(): VehicleClient {
        synchronized(this) {
            if (loopJob == null && !closed) loopJob = scope.launch { connectLoop() }
        }
        return this
    }

    /** Snapshot mới nhất nếu còn tươi (nhận trong [staleAfterMs]) và đang kết nối; ngược lại null. */
    fun latest(): VehicleSnapshot? {
        val s = _snapshots.value ?: return null
        if (_connection.value != ConnectionState.CONNECTED) return null
        return if (clock() - s.receivedAtMs <= staleAfterMs) s else null
    }

    /** Gửi lệnh và chờ `reply`. Không ném lỗi: mất kết nối / quá giờ -> Reply(ok=false). */
    suspend fun request(cmd: String, params: Map<String, Any?> = emptyMap(), timeoutMs: Long = 3000): Reply {
        val id = "c${ids.incrementAndGet()}"
        val deferred = CompletableDeferred<Reply>()
        pending[id] = deferred
        val body = LinkedHashMap<String, Any?>(params).apply {
            put("cmd", cmd)
            put("id", id)
        }
        val socket = ws
        if (socket == null || !socket.send(toJsonElement(body).toString())) {
            pending.remove(id)
            return Reply(cmd, id, false, "not_connected", JsonObject(emptyMap()))
        }
        val r = withTimeoutOrNull(timeoutMs) { deferred.await() }
        pending.remove(id)
        return r ?: Reply(cmd, id, false, "timeout", JsonObject(emptyMap()))
    }

    /** Bản chặn của [request] — tiện cho code không dùng coroutine (KHÔNG gọi trên main thread Android). */
    fun requestBlocking(cmd: String, params: Map<String, Any?> = emptyMap(), timeoutMs: Long = 3000): Reply =
        runBlocking { request(cmd, params, timeoutMs) }

    override fun close() {
        closed = true
        ws?.close(1000, "client close")
        ws = null
        failPending("closed")
        _connection.value = ConnectionState.DISCONNECTED
        scope.cancel()
    }

    // ------------------------------------------------------------------ internals

    private suspend fun connectLoop() {
        var backoff = reconnectMinMs
        while (!closed) {
            _connection.value = ConnectionState.CONNECTING
            val done = CompletableDeferred<Unit>()
            val opened = CompletableDeferred<Boolean>()
            val socket = http.newWebSocket(Request.Builder().url(url).build(), Listener(done, opened))
            ws = socket
            if (opened.await()) backoff = reconnectMinMs
            done.await()
            ws = null
            _connection.value = ConnectionState.DISCONNECTED
            failPending("disconnected")
            if (closed) break
            delay(backoff)
            backoff = minOf(backoff * 2, reconnectMaxMs)
        }
    }

    private fun failPending(reason: String) {
        for ((id, d) in pending) d.complete(Reply(null, id, false, reason, JsonObject(emptyMap())))
        pending.clear()
    }

    private inner class Listener(val done: CompletableDeferred<Unit>, val opened: CompletableDeferred<Boolean>) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // A reconnected gateway may use a different source or protocol version.
            _hello.value = null
            _snapshots.value = null
            _connection.value = ConnectionState.CONNECTED
            opened.complete(true)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            messagesReceived++
            val obj = try {
                json.parseToJsonElement(text) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return
            when (obj.str("type")) {
                "state" -> {
                    val snapshot = VehicleSnapshot(obj, clock())
                    _snapshots.value = snapshot
                    _statePackets.tryEmit(snapshot)
                }
                "event" -> _events.tryEmit(VehicleEvent(obj.str("name") ?: "", obj.double("ts") ?: 0.0, obj))
                "hello" -> _hello.value = Hello(obj)
                "reply" -> {
                    val id = (obj["id"] as? JsonPrimitive)?.contentOrNull
                    val reply = Reply(obj.str("cmd"), id, obj.bool("ok") == true, obj.str("error"), obj)
                    if (id != null) pending.remove(id)?.complete(reply)
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            opened.complete(false)
            done.complete(Unit)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            opened.complete(false)
            done.complete(Unit)
        }
    }

    companion object {
        const val DEFAULT_URL = "ws://127.0.0.1:8765"
    }
}
