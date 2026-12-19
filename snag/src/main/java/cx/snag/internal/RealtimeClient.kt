package cx.snag.internal

import cx.snag.SnagJson
import cx.snag.SnagRealtimeEvent
import cx.snag.objAt
import cx.snag.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URLEncoder
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/** One WebSocket per process while the app is in the foreground. Reconnects with jittered backoff. */
internal class RealtimeClient(
    private val baseUrl: String,
    private val appKey: String,
    private val session: TokenProvider,
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
) {
    private val _events = MutableSharedFlow<SnagRealtimeEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<SnagRealtimeEvent> = _events

    @Volatile var isConnected = false; private set
    @Volatile private var socket: WebSocket? = null
    private var loop: Job? = null
    private var pinger: Job? = null
    @Volatile private var attempt = 0
    val isRunning: Boolean get() = loop?.isActive == true
    /** False while the SDK is dormant (kill switch): no connecting or reconnecting. */
    var allowed: () -> Boolean = { true }

    companion object {
        fun socketUrl(base: String, appKey: String, token: String): String {
            val b = base.trimEnd('/')
            val ws = when {
                b.startsWith("http://") -> "ws://" + b.removePrefix("http://")
                b.startsWith("https://") -> "wss://" + b.removePrefix("https://")
                else -> "wss://" + b.substringAfter("://")
            }
            fun e(s: String) = URLEncoder.encode(s, "UTF-8")
            return "$ws/v1/realtime?app_key=${e(appKey)}&user_token=${e(token)}"
        }
    }

    fun start() {
        if (isRunning || !allowed()) return
        loop = scope.launch {
            while (isActive && allowed()) {
                val closed = kotlinx.coroutines.CompletableDeferred<Int>()
                try {
                    val token = session.ready()
                    val req = Request.Builder().url(socketUrl(baseUrl, appKey, token)).build()
                    socket = http.newWebSocket(req, Listener(closed))
                    val code = closed.await()
                    // 4401 = bad credentials (Channels rejects before accept, which OkHttp sees as a 403 handshake).
                    if (code == 4401 || code == 403) session.reauthenticate()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.d { "Realtime connect failed: ${e.message}" }
                }
                setDisconnected()
                attempt += 1
                val secs = min(2.0.pow(min(attempt, 5)), 30.0) * Random.nextDouble(0.8, 1.2)
                delay((secs * 1000).toLong())
            }
        }
    }

    fun stop() {
        loop?.cancel(); loop = null
        socket?.close(1000, "background"); socket = null
        setDisconnected()
    }

    fun restart() { if (isRunning) { stop(); start() } }

    /** Tests: deliver an event as if it came from the socket. */
    internal fun inject(event: SnagRealtimeEvent, connected: Boolean? = null) {
        connected?.let { isConnected = it }
        _events.tryEmit(event)
    }

    fun send(type: String, data: JsonObject = JsonObject(emptyMap())): Boolean {
        if (!isConnected) return false
        val frame = buildJsonObject { put("v", 1); put("type", type); put("data", data) }
        return socket?.send(frame.toString()) ?: false
    }

    private fun setDisconnected() {
        pinger?.cancel(); pinger = null
        if (isConnected) { isConnected = false; _events.tryEmit(SnagRealtimeEvent.Disconnected) }
    }

    private inner class Listener(private val closed: kotlinx.coroutines.CompletableDeferred<Int>) : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val o = try { SnagJson.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null } ?: return
            val type = o.str("type") ?: return
            val data = o.objAt("data") ?: JsonObject(emptyMap())
            if (type == "ready") {
                attempt = 0
                isConnected = true
                pinger?.cancel()
                pinger = scope.launch { while (isActive) { delay(30_000); send("ping") } }
                _events.tryEmit(SnagRealtimeEvent.Connected)
            }
            SnagRealtimeEvent.parse(type, data)?.let { _events.tryEmit(it) }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null); closed.complete(code) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.complete(code) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.complete(response?.code ?: -1) }
    }
}
