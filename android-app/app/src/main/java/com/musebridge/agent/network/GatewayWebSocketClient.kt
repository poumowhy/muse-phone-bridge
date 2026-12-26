package com.musebridge.agent.network

import com.musebridge.agent.protocol.BridgeJson
import com.musebridge.agent.protocol.DeviceInfoPayload
import com.musebridge.agent.protocol.DeviceStateEvent
import com.musebridge.agent.protocol.RpcRequest
import com.musebridge.agent.protocol.RpcResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * Live WebSocket link state surfaced to the foreground notification, overlay pill, and UI.
 */
sealed class ConnectionState {
    data object Disconnected : ConnectionState()
    data object Connecting : ConnectionState()
    data object Connected : ConnectionState()
    data class Error(val message: String) : ConnectionState()
}

/**
 * OkHttp WebSocket client connecting the Android companion app to `gateway`'s `/ws/device`.
 *
 * Authenticates via `Authorization: Bearer <deviceToken>`, `X-Device-Id`, and `X-Device-Name`,
 * pushes `device_state` telemetry events on open and via [sendDeviceState], dispatches incoming
 * JSON-RPC requests through [RpcDispatcher], and reconnects with exponential backoff
 * (`1s -> 2s -> 4s ... capped at 30s`) until [disconnect] is called.
 */
class GatewayWebSocketClient(
    private val dispatcher: RpcDispatcher,
    private val deviceInfoProvider: () -> DeviceInfoPayload,
    private val deviceModelProvider: () -> String = { deviceInfoProvider().model },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val okHttpClient: OkHttpClient = defaultOkHttpClient(),
) {
    private data class EndpointConfig(
        val wsUrl: String,
        val deviceId: String,
        val deviceToken: String,
    )

    private val lock = Any()
    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private var config: EndpointConfig? = null
    private var shouldReconnect: Boolean = false
    private var reconnectAttempt: Int = 0
    private var connectionGeneration: Long = 0L
    private var activeSocket: WebSocket? = null
    private var reconnectJob: Job? = null

    fun connect(wsUrl: String, deviceId: String, deviceToken: String) {
        val normalizedUrl = wsUrl.trim()
        val normalizedId = deviceId.trim()
        val normalizedToken = deviceToken.trim()

        if (!normalizedUrl.startsWith("wss://") && !normalizedUrl.startsWith("ws://")) {
            synchronized(lock) {
                _connectionState.value = ConnectionState.Error("WebSocket URL must start with wss:// or ws://")
            }
            return
        }
        if (normalizedId.isEmpty()) {
            synchronized(lock) {
                _connectionState.value = ConnectionState.Error("deviceId is required")
            }
            return
        }
        if (normalizedToken.isEmpty()) {
            synchronized(lock) {
                _connectionState.value = ConnectionState.Error("deviceToken is required")
            }
            return
        }

        val previousSocket: WebSocket?
        val previousReconnect: Job?
        val generation: Long
        synchronized(lock) {
            config = EndpointConfig(normalizedUrl, normalizedId, normalizedToken)
            shouldReconnect = true
            reconnectAttempt = 0
            previousReconnect = reconnectJob
            reconnectJob = null
            previousSocket = activeSocket
            activeSocket = null
            connectionGeneration++
            generation = connectionGeneration
        }

        previousReconnect?.cancel()
        previousSocket?.close(CLOSE_NORMAL, "Reconnecting")
        openSocket(generation, EndpointConfig(normalizedUrl, normalizedId, normalizedToken))
    }

    fun disconnect() {
        val socketToClose: WebSocket?
        val jobToCancel: Job?
        synchronized(lock) {
            shouldReconnect = false
            config = null
            reconnectAttempt = 0
            connectionGeneration++
            jobToCancel = reconnectJob
            reconnectJob = null
            socketToClose = activeSocket
            activeSocket = null
            _connectionState.value = ConnectionState.Disconnected
        }

        jobToCancel?.cancel()
        socketToClose?.close(CLOSE_NORMAL, "Disconnected by user")
    }

    /**
     * Sends an unsolicited `device_state` event over the active WebSocket connection.
     *
     * Returns `true` when the frame was enqueued on an active socket, `false` otherwise.
     */
    fun sendDeviceState(): Boolean {
        val socket = synchronized(lock) {
            if (_connectionState.value !== ConnectionState.Connected) {
                return false
            }
            activeSocket
        } ?: return false
        val event = DeviceStateEvent(payload = deviceInfoProvider())
        val payloadJson = BridgeJson.encodeToString(DeviceStateEvent.serializer(), event)
        return try {
            socket.send(payloadJson)
        } catch (ignored: RuntimeException) {
            false
        }
    }

    private fun openSocket(generation: Long, endpoint: EndpointConfig) {
        val canOpen = synchronized(lock) {
            if (connectionGeneration != generation || !shouldReconnect) {
                false
            } else {
                _connectionState.value = ConnectionState.Connecting
                true
            }
        }
        if (!canOpen) {
            return
        }

        val request = try {
            Request.Builder()
                .url(endpoint.wsUrl)
                .header("Authorization", "Bearer ${endpoint.deviceToken}")
                .header(
                    "X-Device-Id",
                    sanitizeHeaderValue(endpoint.deviceId, DEFAULT_DEVICE_ID_HEADER),
                )
                .header(
                    "X-Device-Name",
                    sanitizeHeaderValue(deviceModelProvider(), DEFAULT_DEVICE_NAME_HEADER),
                )
                .build()
        } catch (err: IllegalArgumentException) {
            synchronized(lock) {
                if (connectionGeneration == generation) {
                    shouldReconnect = false
                    _connectionState.value = ConnectionState.Error(err.message ?: "Invalid WebSocket URL")
                }
            }
            return
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val isCurrent = synchronized(lock) {
                    if (connectionGeneration != generation || !shouldReconnect) {
                        false
                    } else {
                        activeSocket = webSocket
                        reconnectAttempt = 0
                        _connectionState.value = ConnectionState.Connected
                        true
                    }
                }
                if (!isCurrent) {
                    webSocket.close(CLOSE_NORMAL, "Superseded")
                    return
                }
                sendDeviceState()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val isCurrent = synchronized(lock) { connectionGeneration == generation }
                if (!isCurrent) {
                    return
                }

                val rpcRequest = try {
                    BridgeJson.decodeFromString(RpcRequest.serializer(), text)
                } catch (ignored: SerializationException) {
                    return
                } catch (ignored: IllegalArgumentException) {
                    return
                }

                scope.launch {
                    val rpcResponse = dispatcher.dispatch(rpcRequest)
                    val encoded = BridgeJson.encodeToString(RpcResponse.serializer(), rpcResponse)
                    val canSend = synchronized(lock) {
                        connectionGeneration == generation && activeSocket === webSocket
                    }
                    if (canSend) {
                        try {
                            webSocket.send(encoded)
                        } catch (ignored: RuntimeException) {
                            // Socket closed while RPC was executing; gateway times out or handles disconnect.
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(CLOSE_NORMAL, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val shouldRetry = synchronized(lock) {
                    if (connectionGeneration != generation) {
                        return
                    }
                    activeSocket = null
                    _connectionState.value = ConnectionState.Disconnected
                    shouldReconnect
                }
                if (shouldRetry) {
                    scheduleReconnect(generation)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val message = t.message?.takeIf { it.isNotBlank() }
                    ?: response?.message?.takeIf { it.isNotBlank() }
                    ?: "WebSocket connection failed"
                val shouldRetry = synchronized(lock) {
                    if (connectionGeneration != generation) {
                        return
                    }
                    activeSocket = null
                    _connectionState.value = ConnectionState.Error(message)
                    shouldReconnect
                }
                if (shouldRetry) {
                    scheduleReconnect(generation)
                }
            }
        }

        val socket = okHttpClient.newWebSocket(request, listener)
        val superseded = synchronized(lock) {
            if (connectionGeneration != generation || !shouldReconnect) {
                true
            } else {
                activeSocket = socket
                false
            }
        }
        if (superseded) {
            socket.close(CLOSE_NORMAL, "Superseded")
        }
    }

    private fun scheduleReconnect(failedGeneration: Long) {
        val delayMs: Long
        val nextGeneration: Long
        val endpoint: EndpointConfig
        synchronized(lock) {
            if (!shouldReconnect || connectionGeneration != failedGeneration) {
                return
            }
            endpoint = config ?: return
            delayMs = computeBackoffMs(reconnectAttempt)
            reconnectAttempt++
            connectionGeneration++
            nextGeneration = connectionGeneration
            reconnectJob?.cancel()
        }

        val job = scope.launch {
            delay(delayMs)
            val activeEndpoint = synchronized(lock) {
                if (!shouldReconnect || connectionGeneration != nextGeneration) {
                    null
                } else {
                    endpoint
                }
            } ?: return@launch
            openSocket(nextGeneration, activeEndpoint)
        }

        synchronized(lock) {
            if (connectionGeneration == nextGeneration) {
                reconnectJob = job
            } else {
                job.cancel()
            }
        }
    }

    companion object {
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L
        private const val HEARTBEAT_INTERVAL_SEC = 25L
        private const val CONNECT_TIMEOUT_SEC = 15L
        private const val CLOSE_NORMAL = 1000
        private const val DEFAULT_DEVICE_ID_HEADER = "android-device"
        private const val DEFAULT_DEVICE_NAME_HEADER = "Android Device"

        /**
         * Sanitizes an HTTP header value to printable ASCII (`0x20..0x7E`) so OkHttp never throws
         * on non-ASCII device names or control characters.
         *
         * Collapses whitespace runs (including `\r`, `\n`, `\t`), strips other characters outside
         * `0x20..0x7E`, trims the result, and returns [fallback] if blank.
         */
        fun sanitizeHeaderValue(raw: String, fallback: String): String {
            val builder = StringBuilder(raw.length)
            var pendingSpace = false
            for (ch in raw) {
                when {
                    ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' -> {
                        if (builder.isNotEmpty()) {
                            pendingSpace = true
                        }
                    }
                    ch.code in 0x21..0x7E -> {
                        if (pendingSpace) {
                            builder.append(' ')
                            pendingSpace = false
                        }
                        builder.append(ch)
                    }
                    // Strip control characters and non-ASCII characters.
                }
            }
            val cleaned = builder.toString()
            return if (cleaned.isNotEmpty()) cleaned else fallback
        }

        fun computeBackoffMs(attempt: Int): Long {
            val safeAttempt = attempt.coerceAtLeast(0).coerceAtMost(5)
            val scaled = INITIAL_BACKOFF_MS shl safeAttempt
            return scaled.coerceAtMost(MAX_BACKOFF_MS)
        }

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .pingInterval(HEARTBEAT_INTERVAL_SEC, TimeUnit.SECONDS)
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(0L, TimeUnit.MILLISECONDS)
            .build()
    }
}
