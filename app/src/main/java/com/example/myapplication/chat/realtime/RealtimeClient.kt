package com.example.myapplication.chat.realtime

import com.example.myapplication.chat.model.Message
import com.example.myapplication.chat.model.RealtimeConfig
import com.example.myapplication.data.ApiResult
import com.example.myapplication.data.repository.ChatRepository
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

sealed interface RealtimeEvent {
    data object ConnectedAndJoined : RealtimeEvent
    data object Disconnected : RealtimeEvent
    data class MessageNew(val conversationId: String, val message: Message) : RealtimeEvent
    data class MessageStatus(val conversationId: String, val status: String) : RealtimeEvent
    data class Presence(val userId: Int, val online: Boolean, val lastSeenAt: String?) : RealtimeEvent
}

/**
 * Lightweight Pusher protocol 7 WebSocket client (Laravel Reverb) built directly on OkHttp.
 */
class RealtimeClient(
    private val chatRepositoryProvider: () -> ChatRepository,
    private val onEvent: (RealtimeEvent) -> Unit
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()
    private val lock = Any()

    private val wsHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // Idle keepalive is driven by Pusher's activity_timeout ping/pong frames.
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val _isJoined = MutableStateFlow(false)
    val isJoined: StateFlow<Boolean> = _isJoined.asStateFlow()

    private var isRunning = false
    private var activeUserId = 0
    private var generation = 0L
    private var reconnectAttempt = 0
    private var cachedConfig: RealtimeConfig? = null

    private var currentWebSocket: WebSocket? = null
    private var connectJob: Job? = null
    private var pingJob: Job? = null
    private var subscribeJob: Job? = null
    private var joinWatchdogJob: Job? = null

    fun start(userId: Int) {
        if (userId <= 0) return
        val gen: Long
        synchronized(lock) {
            if (isRunning && activeUserId == userId) {
                if (cachedConfig != null && !cachedConfig!!.enabled) return
                if (currentWebSocket != null || connectJob?.isActive == true) return
            }
            if (activeUserId != 0 && activeUserId != userId) {
                cachedConfig = null
            }
            teardownSocketLocked()
            isRunning = true
            activeUserId = userId
            reconnectAttempt = 0
            gen = ++generation
            connectJob = scope.launch {
                connectOnce(gen, userId)
            }
        }
        _isJoined.value = false
    }

    fun stop(clearConfig: Boolean = false) {
        val wasJoined = _isJoined.value
        synchronized(lock) {
            isRunning = false
            activeUserId = 0
            reconnectAttempt = 0
            generation++
            if (clearConfig || cachedConfig?.enabled == false) {
                cachedConfig = null
            }
            teardownSocketLocked()
        }
        _isJoined.value = false
        if (wasJoined) {
            onEvent(RealtimeEvent.Disconnected)
        }
    }

    private fun teardownSocketLocked() {
        connectJob?.cancel()
        connectJob = null
        pingJob?.cancel()
        pingJob = null
        subscribeJob?.cancel()
        subscribeJob = null
        joinWatchdogJob?.cancel()
        joinWatchdogJob = null
        val ws = currentWebSocket
        currentWebSocket = null
        if (ws != null) {
            runCatching { ws.close(1000, null) }
        }
    }

    private suspend fun connectOnce(gen: Long, userId: Int) {
        var config = synchronized(lock) {
            if (!isRunning || gen != generation) return
            cachedConfig
        }

        if (config == null) {
            when (val res = chatRepositoryProvider().realtimeConfig()) {
                is ApiResult.Success -> {
                    val data = res.data
                    if (data == null || !data.enabled || data.key.isNullOrBlank() || data.host.isNullOrBlank()) {
                        synchronized(lock) {
                            if (gen == generation) {
                                cachedConfig = RealtimeConfig(enabled = false)
                            }
                        }
                        return
                    }
                    synchronized(lock) {
                        if (!isRunning || gen != generation) return
                        cachedConfig = data
                    }
                    config = data
                }
                is ApiResult.HttpError -> {
                    if (res.code in 400..499) {
                        // Endpoint unavailable or unauthorized — fall back to polling only.
                        synchronized(lock) {
                            if (gen == generation) {
                                cachedConfig = RealtimeConfig(enabled = false)
                            }
                        }
                        return
                    }
                    scheduleReconnect(gen, userId)
                    return
                }
                is ApiResult.NetworkError -> {
                    scheduleReconnect(gen, userId)
                    return
                }
            }
        }

        val activeConfig = config ?: return
        val wsUrl = buildWebSocketUrl(activeConfig) ?: return

        synchronized(lock) {
            if (!isRunning || gen != generation) return
            val request = Request.Builder().url(wsUrl).build()
            val ws = wsHttpClient.newWebSocket(request, createListener(gen, userId, activeConfig))
            currentWebSocket = ws
            joinWatchdogJob?.cancel()
            joinWatchdogJob = scope.launch {
                delay(JOIN_TIMEOUT_MS)
                val timedOut = synchronized(lock) {
                    isRunning && gen == generation && currentWebSocket === ws && !_isJoined.value
                }
                if (timedOut) {
                    handleSocketClosedOrFailed(gen, userId, ws)
                }
            }
        }
    }

    private fun createListener(
        gen: Long,
        userId: Int,
        config: RealtimeConfig
    ) = object : WebSocketListener() {

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrentSocket(gen, webSocket)) return
            when (val frame = parsePusherFrame(text, gson)) {
                is ParsedPusherFrame.ConnectionEstablished -> {
                    startPingLoop(gen, webSocket, frame.activityTimeoutSeconds)
                    authorizeAndSubscribe(gen, webSocket, userId, frame.socketId, config)
                }
                is ParsedPusherFrame.ServerPing -> {
                    webSocket.send(PONG_FRAME)
                }
                is ParsedPusherFrame.ServerPong -> Unit
                is ParsedPusherFrame.SubscriptionSucceeded -> {
                    val accepted = synchronized(lock) {
                        if (!isCurrentSocket(gen, webSocket)) false else {
                            reconnectAttempt = 0
                            joinWatchdogJob?.cancel()
                            joinWatchdogJob = null
                            true
                        }
                    }
                    if (accepted) {
                        _isJoined.value = true
                        onEvent(RealtimeEvent.ConnectedAndJoined)
                    }
                }
                is ParsedPusherFrame.PusherError -> {
                    val code = frame.code
                    if (code != null && code in 4000..4099) {
                        // Permanent Pusher app/key error — disable realtime for this session.
                        synchronized(lock) {
                            if (isCurrentSocket(gen, webSocket)) {
                                cachedConfig = RealtimeConfig(enabled = false)
                                teardownSocketLocked()
                            }
                        }
                        _isJoined.value = false
                    } else {
                        handleSocketClosedOrFailed(gen, userId, webSocket)
                    }
                }
                is ParsedPusherFrame.AppEvent -> {
                    onEvent(frame.event)
                }
                null -> Unit
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(code, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            handleSocketClosedOrFailed(gen, userId, webSocket)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            handleSocketClosedOrFailed(gen, userId, webSocket)
        }
    }

    private fun startPingLoop(gen: Long, webSocket: WebSocket, activityTimeoutSeconds: Long) {
        val pingIntervalMs = (activityTimeoutSeconds - 5L).coerceAtLeast(10L) * 1000L
        synchronized(lock) {
            if (!isCurrentSocket(gen, webSocket)) return
            pingJob?.cancel()
            pingJob = scope.launch {
                while (isActive) {
                    delay(pingIntervalMs)
                    if (!isCurrentSocket(gen, webSocket)) break
                    val sent = webSocket.send(PING_FRAME)
                    if (!sent) break
                }
            }
        }
    }

    private fun authorizeAndSubscribe(
        gen: Long,
        webSocket: WebSocket,
        userId: Int,
        socketId: String,
        config: RealtimeConfig
    ) {
        val channelName = "private-user.$userId"
        val authEndpoint = config.authEndpoint?.takeIf { it.isNotBlank() } ?: DEFAULT_AUTH_ENDPOINT
        synchronized(lock) {
            if (!isCurrentSocket(gen, webSocket)) return
            subscribeJob?.cancel()
            subscribeJob = scope.launch {
                val result = chatRepositoryProvider().authorizeChannel(
                    authEndpoint = authEndpoint,
                    socketId = socketId,
                    channelName = channelName
                )
                if (!isCurrentSocket(gen, webSocket)) return@launch
                val auth = (result as? ApiResult.Success)?.data?.takeIf { it.isNotBlank() }
                if (auth != null) {
                    val frameJson = buildSubscribeFrame(channelName, auth, gson)
                    if (!webSocket.send(frameJson)) {
                        handleSocketClosedOrFailed(gen, userId, webSocket)
                    }
                } else {
                    if (result is ApiResult.HttpError && result.code in listOf(401, 403)) {
                        synchronized(lock) {
                            if (gen == generation) cachedConfig = null
                        }
                    }
                    handleSocketClosedOrFailed(gen, userId, webSocket)
                }
            }
        }
    }

    private fun handleSocketClosedOrFailed(gen: Long, userId: Int, webSocket: WebSocket) {
        val shouldReconnect = synchronized(lock) {
            if (!isRunning || gen != generation || currentWebSocket !== webSocket) {
                false
            } else {
                pingJob?.cancel()
                pingJob = null
                subscribeJob?.cancel()
                subscribeJob = null
                joinWatchdogJob?.cancel()
                joinWatchdogJob = null
                currentWebSocket = null
                runCatching { webSocket.close(1000, null) }
                true
            }
        }
        if (!shouldReconnect) return

        val wasJoined = _isJoined.value
        _isJoined.value = false
        if (wasJoined) {
            onEvent(RealtimeEvent.Disconnected)
        }
        scheduleReconnect(gen, userId)
    }

    private fun scheduleReconnect(gen: Long, userId: Int) {
        synchronized(lock) {
            if (!isRunning || gen != generation) return
            val delaySec = computeBackoffSeconds(reconnectAttempt)
            reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(10)
            connectJob?.cancel()
            connectJob = scope.launch {
                delay(delaySec * 1000L)
                val nextGen = synchronized(lock) {
                    if (!isRunning || gen != generation) return@launch
                    ++generation
                }
                connectOnce(nextGen, userId)
            }
        }
    }

    private fun isCurrentSocket(gen: Long, webSocket: WebSocket): Boolean =
        synchronized(lock) { isRunning && gen == generation && currentWebSocket === webSocket }

    companion object {
        private const val DEFAULT_AUTH_ENDPOINT = "https://api.finds.sa/api/broadcasting/auth"
        private const val JOIN_TIMEOUT_MS = 25_000L
        private const val PING_FRAME = """{"event":"pusher:ping","data":{}}"""
        private const val PONG_FRAME = """{"event":"pusher:pong","data":{}}"""

        internal fun computeBackoffSeconds(attempt: Int): Long =
            minOf(30L, 1L shl attempt.coerceIn(0, 5))

        internal fun buildWebSocketUrl(config: RealtimeConfig): String? {
            if (!config.enabled) return null
            val key = config.key?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val host = config.host?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val wsScheme = if (
                config.scheme.equals("http", ignoreCase = true) ||
                config.scheme.equals("ws", ignoreCase = true)
            ) "ws" else "wss"
            val port = config.port ?: if (wsScheme == "wss") 443 else 80
            return "$wsScheme://$host:$port/app/$key?protocol=7&client=finds-android&version=1.0"
        }

        internal fun buildSubscribeFrame(channelName: String, auth: String, gson: Gson = Gson()): String {
            val subData = JsonObject().apply {
                addProperty("channel", channelName)
                addProperty("auth", auth)
            }
            val frame = JsonObject().apply {
                addProperty("event", "pusher:subscribe")
                add("data", subData)
            }
            return gson.toJson(frame)
        }

        internal fun parseDataJsonObject(rawData: JsonElement?, gson: Gson = Gson()): JsonObject? {
            if (rawData == null || rawData.isJsonNull) return null
            if (rawData.isJsonObject) return rawData.asJsonObject
            if (rawData.isJsonPrimitive && rawData.asJsonPrimitive.isString) {
                val str = rawData.asString.trim()
                if (str.isEmpty()) return null
                return runCatching { gson.fromJson(str, JsonElement::class.java) }
                    .getOrNull()
                    ?.takeIf { it.isJsonObject }
                    ?.asJsonObject
            }
            return null
        }

        internal fun parsePusherFrame(rawJson: String, gson: Gson = Gson()): ParsedPusherFrame? {
            val root: JsonObject = runCatching { gson.fromJson(rawJson, JsonElement::class.java) }
                .getOrNull()
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject ?: return null

            val eventName = root.get("event")
                ?.takeIf { !it.isJsonNull }
                ?.asString
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null

            val rawData: JsonElement? = root.get("data")

            return when (eventName) {
                "pusher:connection_established" -> {
                    val dataObj = parseDataJsonObject(rawData, gson) ?: return null
                    val socketId = dataObj.get("socket_id")
                        ?.takeIf { !it.isJsonNull }
                        ?.asString
                        ?.takeIf { it.isNotBlank() } ?: return null
                    val timeout = runCatching {
                        dataObj.get("activity_timeout")?.takeIf { !it.isJsonNull }?.asLong
                    }.getOrNull() ?: 60L
                    ParsedPusherFrame.ConnectionEstablished(socketId, timeout)
                }
                "pusher:ping" -> ParsedPusherFrame.ServerPing
                "pusher:pong" -> ParsedPusherFrame.ServerPong
                "pusher_internal:subscription_succeeded",
                "pusher:subscription_succeeded" -> ParsedPusherFrame.SubscriptionSucceeded
                "pusher:error" -> {
                    val dataObj = parseDataJsonObject(rawData, gson)
                    val code = runCatching {
                        dataObj?.get("code")?.takeIf { !it.isJsonNull }?.asInt
                    }.getOrNull()
                    val msg = runCatching {
                        dataObj?.get("message")?.takeIf { !it.isJsonNull }?.asString
                    }.getOrNull()
                    ParsedPusherFrame.PusherError(code, msg)
                }
                "message.new", ".message.new" -> {
                    val dataObj = parseDataJsonObject(rawData, gson) ?: return null
                    val msgElem = dataObj.get("message") ?: return null
                    val message = runCatching {
                        when {
                            msgElem.isJsonObject -> gson.fromJson(msgElem, Message::class.java)
                            msgElem.isJsonPrimitive && msgElem.asJsonPrimitive.isString ->
                                gson.fromJson(msgElem.asString, Message::class.java)
                            else -> null
                        }
                    }.getOrNull() ?: return null
                    val convId = dataObj.get("conversation_id")
                        ?.takeIf { !it.isJsonNull }
                        ?.asString
                        ?.takeIf { it.isNotBlank() }
                        ?: message.conversationId?.takeIf { it.isNotBlank() }
                        ?: return null
                    if (message.id.isBlank()) return null
                    ParsedPusherFrame.AppEvent(RealtimeEvent.MessageNew(convId, message))
                }
                "message.status", ".message.status" -> {
                    val dataObj = parseDataJsonObject(rawData, gson) ?: return null
                    val convId = dataObj.get("conversation_id")
                        ?.takeIf { !it.isJsonNull }
                        ?.asString
                        ?.takeIf { it.isNotBlank() } ?: return null
                    val status = dataObj.get("status")
                        ?.takeIf { !it.isJsonNull }
                        ?.asString
                        ?.takeIf { it.isNotBlank() } ?: return null
                    ParsedPusherFrame.AppEvent(RealtimeEvent.MessageStatus(convId, status))
                }
                "presence", ".presence" -> {
                    val dataObj = parseDataJsonObject(rawData, gson) ?: return null
                    val targetUserId = runCatching {
                        dataObj.get("user_id")?.takeIf { !it.isJsonNull }?.asInt
                    }.getOrNull() ?: return null
                    val online = runCatching {
                        dataObj.get("online")?.takeIf { !it.isJsonNull }?.asBoolean
                    }.getOrNull() ?: return null
                    val lastSeenAt = runCatching {
                        dataObj.get("last_seen_at")?.takeIf { !it.isJsonNull }?.asString
                    }.getOrNull()
                    ParsedPusherFrame.AppEvent(RealtimeEvent.Presence(targetUserId, online, lastSeenAt))
                }
                else -> null
            }
        }
    }
}

internal sealed interface ParsedPusherFrame {
    data class ConnectionEstablished(val socketId: String, val activityTimeoutSeconds: Long) : ParsedPusherFrame
    data object ServerPing : ParsedPusherFrame
    data object ServerPong : ParsedPusherFrame
    data object SubscriptionSucceeded : ParsedPusherFrame
    data class PusherError(val code: Int?, val message: String?) : ParsedPusherFrame
    data class AppEvent(val event: RealtimeEvent) : ParsedPusherFrame
}
