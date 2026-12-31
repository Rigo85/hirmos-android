package org.hirmos.android.online

import android.util.Log
import io.socket.client.AckWithTimeout
import io.socket.client.IO
import io.socket.client.Manager
import io.socket.client.Socket
import io.socket.engineio.client.EngineIOException
import io.socket.thread.EventThread
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Cookie
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.hirmos.android.network.AccessRecord
import org.hirmos.android.network.ServerAddress
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

enum class SocketStatus { CONNECTING, CONNECTED, DISCONNECTED, CLOSED }

/** Engine.IO 2.1 waits for onClosed. Complete a peer-initiated close so OkHttp
 * delivers that callback without waiting for the peer's TCP timeout. */
internal class PlaybackWebSockets(
    private val client: WebSocket.Factory, private val timing: ControlTiming? = null,
) : WebSocket.Factory {
    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
        val channel = Any()
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen(webSocket, response)
            override fun onMessage(webSocket: WebSocket, text: String) {
                timing?.received(channel, text)
                listener.onMessage(webSocket, text)
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = listener.onMessage(webSocket, bytes)
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosing(webSocket, code, reason)
                // A peer may omit the status (1005), which cannot be echoed on the wire.
                webSocket.close(1000, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
                listener.onClosed(webSocket, code, reason)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                listener.onFailure(webSocket, t, response)
        })
        val probe = timing ?: return socket
        return object : WebSocket by socket {
            override fun send(text: String): Boolean {
                probe.sending(channel, text)
                return socket.send(text)
            }
        }
    }
}

interface PlaybackTransport {
    val status: kotlinx.coroutines.flow.StateFlow<SocketStatus>
    /** Only a transient failure may start a new connection on foreground return. */
    val recoverableClose: Boolean get() = false
    /** Changes on every successful handshake, even if StateFlow conflates a brief outage. */
    val connectionId: Long
    fun sync()
    /** Stop the watchdog only after the reducer accepts a complete queue for this handshake. */
    fun queueAccepted(connection: Long)
    suspend fun deliver(command: PlaybackCommand): JSONObject?
    fun close()
}

/** One transport per account generation; never buffers commands across a disconnected socket. */
class PlaybackSocket(access: AccessRecord, deviceId: String, allowLabHttp: Boolean, private val clock: LeaseClock,
    private val scope: CoroutineScope, private val snapshot: (JSONObject) -> Unit,
    private val terminal: (String) -> Unit,
    private val ackTimeoutMs: Long = 4000,
    private val metrics: PlaybackMetrics? = null,
    private val route: StateFlow<Long?>? = null,
    private val checkServer: () -> Unit = {},
) : PlaybackTransport {
    private val timing = metrics?.control
    private val mutable = MutableStateFlow(SocketStatus.CONNECTING)
    override val status = mutable.asStateFlow()
    @Volatile override var connectionId = 0L
        private set
    override var recoverableClose = false
        private set
    @Volatile private var closed = false
    private var budget: Job? = null
    private var routes: Job? = null
    private fun reachable() = route == null || route.value != null
    private val server = ServerAddress.parse(access.server, allowLabHttp)
    private val cookie = requireNotNull(access.cookie?.let { Cookie.parse(server.url, it) })
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS).writeTimeout(5, TimeUnit.SECONDS).callTimeout(40, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            if (!reachable()) throw java.io.IOException("No default network")
            chain.proceed(chain.request())
        }
        .addNetworkInterceptor { chain ->
            val started = clock.monotonic()
            chain.proceed(chain.request()).also { response ->
                if (response.request.url.host == server.url.host) clock.observe(response.header("Date"), started)
            }
        }.build()
    private val socket: Socket

    init {
        require(cookie.matches(server.url) && cookie.expiresAt > System.currentTimeMillis())
        // The Java library declares String values, but its JSON encoder supports numbers.
        // Protocol version MUST remain numeric to satisfy the server's literal schema.
        @Suppress("UNCHECKED_CAST")
        val auth = mapOf("deviceId" to deviceId, "deviceName" to "Hirmos Android", "deviceType" to "mobile",
            "protocolVersion" to PROTOCOL_VERSION) as Map<String, String>
        val options = IO.Options.builder().setForceNew(true).setMultiplex(false).setPath("/socket.io")
            .setReconnection(true).setReconnectionAttempts(3).setReconnectionDelay(500)
            .setReconnectionDelayMax(2000).setRandomizationFactor(.4).setTimeout(5000)
            .setExtraHeaders(mapOf("Cookie" to listOf("${cookie.name}=${cookie.value}")))
            .setAuth(auth).build().apply { callFactory = client; webSocketFactory = PlaybackWebSockets(client, timing) }
        socket = IO.socket(URI.create(server.origin), options)
        socket.on(Socket.EVENT_CONNECT) { scope.launch {
            if (!closed && reachable()) {
                connectionId++
                mutable.value = SocketStatus.CONNECTED
                // A transport handshake alone does not restore the player's queue.
                startBudget()
                sync()
                log("connected")
            }
        } }
        socket.on(Socket.EVENT_DISCONNECT) { args -> scope.launch {
            if (!closed) {
                mutable.value = SocketStatus.DISCONNECTED
                val reason = args.firstOrNull()?.toString()
                metrics?.channel(when (reason) {
                    "ping timeout" -> PlaybackMetrics.Channel.HEARTBEAT
                    "io server disconnect" -> PlaybackMetrics.Channel.SERVER
                    "transport error", "transport close" -> PlaybackMetrics.Channel.TRANSPORT
                    else -> PlaybackMetrics.Channel.OTHER
                })
                log("disconnected")
                if (reason == "io server disconnect") fail("El servidor cerró el acceso de reproducción.") else {
                    if (reachable()) checkServer()
                    startBudget()
                }
            }
        } }
        socket.on(Socket.EVENT_CONNECT_ERROR) { args -> scope.launch {
            if (!closed) {
                mutable.value = SocketStatus.DISCONNECTED; log("connect_error")
                when (val category = failureCategory(args.firstOrNull())) {
                    null -> {
                        if (reachable()) checkServer()
                        startBudget()
                    }
                    else -> {
                        metrics?.channel(category)
                        fail(when (category) {
                            PlaybackMetrics.Channel.AUTH -> "No pudimos autorizar este dispositivo. Comprueba o renueva el acceso."
                            PlaybackMetrics.Channel.TLS -> "No pudimos verificar la conexión segura con el servidor."
                            else -> "El servidor rechazó la conexión. Comprueba el servidor y la versión de Hirmos."
                        })
                    }
                }
            }
        } }
        socket.io().on(Manager.EVENT_RECONNECT_ATTEMPT) { scope.launch {
            if (!closed) metrics?.channel(PlaybackMetrics.Channel.RETRY)
        } }
        socket.io().on(Manager.EVENT_RECONNECT_FAILED) { scope.launch {
            if (!closed && status.value != SocketStatus.CONNECTED) {
                metrics?.channel(PlaybackMetrics.Channel.EXHAUSTED)
                // Preserve buffered playback and the original time budget during short outages.
                startBudget()
            }
        } }
        for (name in listOf("playback:snapshot", "playback:state")) socket.on(name) { args ->
            val value = args.firstOrNull() as? JSONObject
            if (value != null && name == "playback:snapshot") timing?.decoded(value, ack = false)
            scope.launch { if (!closed && reachable() && mutable.value == SocketStatus.CONNECTED) {
                if (value != null) snapshot(value) else fail("El servidor envió un estado incompatible.")
            } }
        }
        socket.on("playback:error") { args -> scope.launch {
            if (!closed) {
                val error = args.firstOrNull() as? JSONObject
                when (error?.optString("code")) {
                    "UNAUTHENTICATED", "UNAUTHORIZED", "SESSION_EXPIRED", "AUTHENTICATION_REQUIRED" ->
                        fail("Tu acceso online terminó. Puedes renovarlo en la biblioteca.")
                    // The API emits these alongside a conflict ACK/current snapshot,
                    // or when a temporary session lookup fails. They do not revoke
                    // authority. Let the bounded command/reconciliation path handle
                    // the result; never cancel its ACK because of this advisory event.
                    "PLAYBACK_CONFLICT" -> log("revision_conflict")
                    "PLAYBACK_COMMAND_FAILED" -> log("command_failed")
                    "PLAYBACK_UNAVAILABLE" -> log("service_unavailable")
                    else -> { log("server_error"); fail("No pudimos confirmar el estado de reproducción.") }
                }
            }
        } }
        startBudget()
        if (route == null) socket.connect()
        else routes = scope.launch {
            var first = true
            route.collect { handle ->
                if (closed) return@collect
                if (handle == null) {
                    mutable.value = SocketStatus.DISCONNECTED
                    socket.disconnect()
                    startBudget()
                } else if (status.value != SocketStatus.CONNECTED) {
                    if (!first) delay(350)
                    if (!closed && route.value == handle && status.value != SocketStatus.CONNECTED) socket.connect()
                }
                first = false
            }
        }
    }
    override fun queueAccepted(connection: Long) {
        if (!closed && connection == connectionId && status.value == SocketStatus.CONNECTED) budget?.cancel()
    }
    private fun startBudget() {
        if (budget?.isActive == true) return
        budget = scope.launch {
            delay(30_000)
            if (!closed) {
                metrics?.channel(PlaybackMetrics.Channel.TIMEOUT)
                exhausted()
            }
        }
    }
    private fun exhausted() {
        recoverableClose = true
        fail("No pudimos reconectar. Conservamos tu cola en el servidor.")
    }
    private fun fail(message: String) { close(); terminal(message) }
    override fun sync() {
        EventThread.exec { if (!closed && reachable() && socket.connected()) socket.emit("playback:sync", JSONObject().put("lastRevision", JSONObject.NULL)) }
    }
    override suspend fun deliver(command: PlaybackCommand): JSONObject? = withTimeoutOrNull(12_000) {
        val issuedOn = connectionId
        // The coordinator owns the two sends across reconnects, resyncs and revision conflicts.
        val attempts = if (command.event == "playback:failure") 1 else 2
        for (attempt in 1..attempts) {
            if (closed || !reachable() || status.value != SocketStatus.CONNECTED || issuedOn != connectionId)
                return@withTimeoutOrNull null
            val result = CompletableDeferred<JSONObject?>()
            EventThread.exec {
                if (closed || !reachable() || !socket.connected() || issuedOn != connectionId || !result.isActive) result.complete(null)
                else socket.emit(command.event, arrayOf(JSONObject(command.body)), object : AckWithTimeout(ackTimeoutMs) {
                    override fun onSuccess(vararg args: Any?) {
                        val reply = args.firstOrNull() as? JSONObject
                        if (command.event == "playback:control" && result.isActive) {
                            reply?.optJSONObject("snapshot")?.let { timing?.decoded(it, ack = true) }
                        }
                        result.complete(reply)
                    }
                    override fun onTimeout() { result.complete(null) }
                })
            }
            val reply = try { withTimeoutOrNull(ackTimeoutMs + 100) { result.await() } }
                finally { result.cancel() }
            if (reply != null) return@withTimeoutOrNull reply
            if (reachable()) checkServer()
            log("ack_timeout_$attempt")
            if (attempt < attempts) delay(250L + kotlin.random.Random.nextLong(250))
        }
        if (attempts > 1) sync()
        null
    }
    override fun close() {
        if (closed) return
        closed = true; routes?.cancel(); budget?.cancel(); mutable.value = SocketStatus.CLOSED
        socket.io().off(Manager.EVENT_RECONNECT_ATTEMPT)
        socket.io().off(Manager.EVENT_RECONNECT_FAILED)
        socket.off(); socket.disconnect()
        client.retireConnections()
    }
    private fun log(outcome: String) { Log.i("HirmosSocket", "provider=hirmos outcome=$outcome") }
}

/** Socket.IO can deliver a middleware refusal as JSON, not only as an exception. */
internal fun failureCategory(error: Any?): PlaybackMetrics.Channel? {
    val message = when (error) {
        is JSONObject -> error.optString("message")
        is Throwable -> error.message.orEmpty()
        is String -> error
        else -> ""
    }
    val causes = generateSequence(error as? Throwable) { it.cause }.take(8).toList()
    val code = causes.filterIsInstance<EngineIOException>().firstNotNullOfOrNull { it.code?.toString()?.toIntOrNull() }
    return when {
        causes.any { it is SSLException } -> PlaybackMetrics.Channel.TLS
        code == 401 || code == 403 || message.contains("Authentication required") || message.contains("Device unavailable") ->
            PlaybackMetrics.Channel.AUTH
        message.contains("update required") || (code != null && code in 400..499 && code !in setOf(408, 425, 429)) ->
            PlaybackMetrics.Channel.CONFIGURATION
        error is JSONObject && message != "Service unavailable" -> PlaybackMetrics.Channel.CONFIGURATION
        else -> null
    }
}

/** A TLS close may write to the network. Never do it on Media3's application thread. */
internal fun OkHttpClient.retireConnections() {
    dispatcher.executorService.execute {
        try {
            dispatcher.cancelAll()
            connectionPool.evictAll()
        } catch (_: RuntimeException) {
            Log.w("HirmosOnline", "provider=hirmos outcome=retire_failed")
        }
    }
}
