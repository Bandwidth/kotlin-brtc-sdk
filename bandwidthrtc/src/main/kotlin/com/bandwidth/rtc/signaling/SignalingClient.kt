package com.bandwidth.rtc.signaling

import com.bandwidth.rtc.signaling.rpc.*
import com.bandwidth.rtc.types.*
import com.bandwidth.rtc.util.Logger
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val DEFAULT_GATEWAY_URL =
    "wss://gateway.pv.prod.global.aws.bandwidth.com/prod/gateway-service/api/v1/endpoints"

private const val SDK_VERSION = "0.1.0"

private const val PING_INTERVAL_MS = 60_000L

// Bounds the WebSocket upgrade only. OkHttp's callTimeout would apply to the socket's whole lifetime.
private const val HANDSHAKE_TIMEOUT_MS = 10_000L

// Per-method JSON-RPC timeouts. 45s matches the JS SDK's DEFAULT_CALL_TIMEOUT_MS (outbound calls
// can wait ~30s for remote ringing); SDP exchanges and pings fail faster.
internal const val DEFAULT_CALL_TIMEOUT_MS = 45_000L
internal const val SDP_CALL_TIMEOUT_MS = 15_000L
internal const val PING_CALL_TIMEOUT_MS = 5_000L

private const val DIAGNOSTICS_FLUSH_INTERVAL_MS = 5 * 60 * 1_000L

// OkHttp's onFailure gives no close code (no close frame was ever received), so this synthesizes
// the code browsers/rpc-websockets use for the same case, keeping this SDK's "close" event
// consistent for callers regardless of which failure path produced it.
private const val CLOSE_CODE_NORMAL = 1000
private const val CLOSE_CODE_ABNORMAL = 1006

internal class SignalingClient(
    private val webSocketFactory: (RtcOptions?) -> WebSocketInterface = { options ->
        val pingSeconds = if (options?.resilience?.enabled == true) {
            options.resilience.wsPingIntervalSeconds
        } else {
            DEFAULT_OKHTTP_PING_INTERVAL_SECONDS
        }
        OkHttpWebSocket(OkHttpWebSocket.createClient(pingSeconds))
    },
    // Owned by the caller so buffered logs survive this client being replaced on a reconnect
    private val diagnostics: DiagnosticsBatcher? = null,
    // Sent as the `uniqueId` query param on every connect(). It identifies this SDK instance to the
    // gateway, so it must not change between connects. BandwidthRTC creates a new SignalingClient
    // for each reconnect and therefore passes its own per-instance id in; the default only covers
    // a client used standalone, where it is still generated once per client rather than per connect.
    private val uniqueId: String = UUID.randomUUID().toString()
) : SignalingClientInterface {

    private val log = Logger
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private enum class State { IDLE, CONNECTING, OPEN, CLOSED }

    /** Boxed RPC reply so a valid null JSON-RPC result is distinguishable from a timeout. */
    private class RpcReply(val value: JsonElement?)

    /** One connect() attempt. [settled] is claimed by whichever of open, failure or teardown ends the handshake first. */
    private class Handshake(val ws: WebSocketInterface, val continuation: CancellableContinuation<Unit>) {
        val settled = AtomicBoolean(false)
        val closeAck = CompletableDeferred<Boolean>()
        @Volatile
        var openedAtMs = 0L
    }

    // Guards state, webSocket, scope and handshake against the socket's callback thread
    private val stateLock = Any()
    private var state = State.IDLE
    private var handshake: Handshake? = null
    private var closingHandshake: Handshake? = null

    @Volatile
    private var webSocket: WebSocketInterface? = null
    private var pingJob: Job? = null
    private var scope: CoroutineScope? = null

    private val pendingRequests = ConcurrentHashMap<String, CancellableContinuation<RpcReply>>()
    private var nextRequestId = 1

    private val eventHandlers = ConcurrentHashMap<String, (String) -> Unit>()

    // Overridable so tests need not wait five minutes
    internal var diagnosticsFlushIntervalMs: Long = DIAGNOSTICS_FLUSH_INTERVAL_MS

    // Overridable so tests can exercise resilient ping-RPC liveness without waiting 15s
    internal var pingIntervalMsOverride: Long? = null
    internal var pingRpcTimeoutMsOverride: Long? = null

    @Volatile
    private var activeOptions: RtcOptions? = null

    @Volatile
    var isConnected = false
        private set

    override suspend fun connect(authParams: RtcAuthParams, options: RtcOptions?) {
        log.info("SignalingClient.connect() called")
        synchronized(stateLock) {
            if (isConnected) throw BandwidthRTCError.AlreadyConnected()
            if (state == State.CONNECTING) throw BandwidthRTCError.ConnectionFailed("connect() is already in progress")
            state = State.CONNECTING
            activeOptions = options
        }

        val baseUrl = options?.websocketUrl ?: DEFAULT_GATEWAY_URL

        val separator = if (baseUrl.contains("?")) "&" else "?"
        val url = buildString {
            append(baseUrl)
            append(separator)
            append("client=android")
            append("&sdkVersion=$SDK_VERSION")
            append("&uniqueId=$uniqueId")
            append("&endpointToken=${authParams.endpointToken}")
        }

        log.debug("Signaling Gateway URL: $baseUrl (uniqueId=$uniqueId)")

        val ws = webSocketFactory(options)
        val connectScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        synchronized(stateLock) {
            webSocket = ws
            scope = connectScope
        }

        try {
            val opened = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
                suspendCancellableCoroutine { continuation ->
                    val attempt = Handshake(ws, continuation)
                    synchronized(stateLock) { handshake = attempt }
                    continuation.invokeOnCancellation { ws.cancel() }
                    log.debug("Connecting WebSocket...")
                    ws.connect(url, listenerFor(attempt))
                }
            }
            if (opened == null) {
                log.error("WebSocket handshake timed out after ${HANDSHAKE_TIMEOUT_MS}ms")
                throw BandwidthRTCError.ConnectionFailed("WebSocket handshake timed out")
            }
        } catch (e: Throwable) {
            // Cancellation included: onOpen() may have won the race and left an open socket behind
            resetAfterFailedConnect(ws, connectScope)
            throw e
        }

        startPingLoop()
        startDiagnosticsLoop()
        log.info("SignalingClient connected and ping loop started")
    }

    private fun listenerFor(attempt: Handshake) = object : WebSocketEventListener {
        private val ws = attempt.ws

        private fun uptimeMs(): Long? {
            val openedAt = attempt.openedAtMs
            return if (openedAt > 0L) System.currentTimeMillis() - openedAt else null
        }

        override fun onOpen() {
            val opened = synchronized(stateLock) {
                if (webSocket !== ws || !attempt.settled.compareAndSet(false, true)) {
                    return@synchronized false
                }
                attempt.openedAtMs = System.currentTimeMillis()
                state = State.OPEN
                isConnected = true
                true
            }
            if (!opened) {
                log.warn("Ignoring onOpen from an abandoned socket")
                ws.cancel()
                return
            }
            log.info("WebSocket connection opened successfully")
            if (attempt.continuation.isActive) {
                attempt.continuation.resume(Unit)
            }
        }

        override fun onMessage(text: String) {
            if (webSocket !== ws) return
            handleMessage(text)
        }

        override fun onClosing(code: Int, reason: String) {
            // Log before any ownership guard so close frames from local hangup or replaced sockets stay visible.
            log.info("WebSocket closing: code=$code, reason=$reason, uptimeMs=${uptimeMs()}")
            // The remote peer (the gateway, e.g. evicting this endpoint during a deploy
            // drain) has sent a close frame and is waiting for us to reciprocate before
            // completing the closing handshake. Without this, OkHttp holds the
            // connection half-open indefinitely - onClosed() never fires, so
            // handleDisconnect() (and the reconnect loop it drives) never runs.
            ws.close(code, reason)
        }

        override fun onClosed(code: Int, reason: String) {
            // Log and complete closeAck before the stale-socket guard: disconnect() nulls webSocket before the ack arrives.
            log.info("WebSocket closed: code=$code, reason=$reason, uptimeMs=${uptimeMs()}")
            attempt.closeAck.complete(code == CLOSE_CODE_NORMAL)
            synchronized(stateLock) {
                if (closingHandshake === attempt) closingHandshake = null
            }
            handleDisconnect(ws, code)
        }

        override fun onFailure(throwable: Throwable, httpStatusCode: Int?) {
            log.error("WebSocket failure: ${throwable.message} (httpStatus=$httpStatusCode, uptimeMs=${uptimeMs()})")
            attempt.closeAck.complete(false)
            synchronized(stateLock) {
                if (closingHandshake === attempt) closingHandshake = null
            }
            val handshakeFailed = synchronized(stateLock) {
                webSocket === ws && attempt.settled.compareAndSet(false, true)
            }
            if (handshakeFailed) {
                if (attempt.continuation.isActive) {
                    attempt.continuation.resumeWithException(handshakeError(throwable, httpStatusCode))
                }
            } else {
                handleDisconnect(ws, CLOSE_CODE_ABNORMAL)
            }
        }
    }

    /** Returns this client to CLOSED after a connect() that failed, timed out or was cancelled. */
    private fun resetAfterFailedConnect(ws: WebSocketInterface, connectScope: CoroutineScope) {
        synchronized(stateLock) {
            handshake?.takeIf { it.ws === ws }?.settled?.set(true)
            if (webSocket === ws) {
                webSocket = null
                scope = null
                handshake = null
                state = State.CLOSED
                isConnected = false
            }
        }
        connectScope.cancel()
        ws.cancel()
    }

    /**
     * Claims a handshake still in flight so its connect() fails instead of waiting for the timeout.
     * Must be called holding [stateLock]; the caller resumes the returned continuation outside it.
     */
    private fun claimPendingHandshake(): CancellableContinuation<Unit>? {
        val pending = handshake ?: return null
        handshake = null
        return if (pending.settled.compareAndSet(false, true)) pending.continuation else null
    }

    private fun stopLoops() {
        val loops = synchronized(stateLock) { scope.also { scope = null } }
        pingJob?.cancel()
        pingJob = null
        loops?.cancel()
    }

    private fun failAllPendingRequests(reason: String) {
        val keys = pendingRequests.keys.toList()
        if (keys.isEmpty()) return
        log.debug("Failing ${keys.size} pending request(s) due to $reason")
        for (id in keys) {
            val continuation = pendingRequests.remove(id) ?: continue
            if (continuation.isActive) {
                continuation.resumeWithException(BandwidthRTCError.WebSocketDisconnected())
            }
        }
    }

    override suspend fun beginDisconnect(): Deferred<Boolean>? {
        log.info("SignalingClient.disconnect() called")

        val leaveSent = try {
            sendNotification("leave", json.encodeToJsonElement(EmptyParams())).also { sent ->
                if (sent) log.debug("Leave notification sent")
            }
        } catch (e: Exception) {
            log.warn("Failed to send leave notification: ${e.message}")
            false
        }

        // The final batch goes out while the socket is still open
        if (isConnected) {
            diagnostics?.flush(::sendDiagnostics)
        }

        var pendingHandshake: CancellableContinuation<Unit>? = null
        var currentAttempt: Handshake? = null
        val ws = synchronized(stateLock) {
            currentAttempt = handshake
            pendingHandshake = claimPendingHandshake()
            state = State.CLOSED
            isConnected = false
            if (leaveSent && currentAttempt != null) {
                closingHandshake = currentAttempt
            }
            webSocket.also { webSocket = null }
        }
        stopLoops()
        ws?.close()
        pendingHandshake?.takeIf { it.isActive }?.resumeWithException(BandwidthRTCError.WebSocketDisconnected())

        failAllPendingRequests("disconnect")
        eventHandlers.clear()
        nextRequestId = 1
        log.info("SignalingClient disconnected")
        return if (leaveSent) currentAttempt?.closeAck else null
    }

    override suspend fun disconnect() {
        beginDisconnect()
    }

    /**
     * Tears down this client locally without sending "leave", flushing diagnostics, or performing a
     * WebSocket close handshake. Suppresses the "close" event when [emitCloseCode] is null.
     * Also cancels any closing socket left waiting for a server close-frame acknowledgement.
     */
    override fun abort(emitCloseCode: Int?) {
        log.info("SignalingClient.abort(emitCloseCode=$emitCloseCode)")
        var pendingHandshake: CancellableContinuation<Unit>? = null
        var wasConnected = false
        var closingToCancel: Handshake? = null
        val ws = synchronized(stateLock) {
            wasConnected = isConnected
            pendingHandshake = claimPendingHandshake()
            closingToCancel = closingHandshake
            closingHandshake = null
            state = State.CLOSED
            isConnected = false
            webSocket.also { webSocket = null }
        }
        stopLoops()
        ws?.cancel()
        closingToCancel?.also { closing ->
            closing.closeAck.complete(false)
            if (closing.ws !== ws) closing.ws.cancel()
        }
        pendingHandshake?.takeIf { it.isActive }?.resumeWithException(BandwidthRTCError.WebSocketDisconnected())
        failAllPendingRequests("abort")
        if (emitCloseCode != null && wasConnected) {
            eventHandlers["close"]?.invoke(emitCloseCode.toString())
        }
    }

    override suspend fun pingRpc(timeoutMs: Long) {
        log.debug("SignalingClient.pingRpc(timeoutMs=$timeoutMs)")
        call("ping", json.encodeToJsonElement(EmptyParams()), timeoutMs = timeoutMs)
    }

    override fun onEvent(method: String, handler: (String) -> Unit) {
        log.debug("Registering event handler for: $method")
        eventHandlers[method] = handler
    }

    override fun removeEventHandler(method: String) {
        log.debug("Removing event handler for: $method")
        eventHandlers.remove(method)
    }

    override suspend fun setMediaPreferences(autoAccept: Boolean): SetMediaPreferencesResult {
        log.debug("SignalingClient.setMediaPreferences(autoAccept=$autoAccept)")
        val params = json.encodeToJsonElement(SetMediaPreferencesParams(autoAccept = autoAccept))
        val result = call("setMediaPreferences", params, timeoutMs = SDP_CALL_TIMEOUT_MS)
            ?: return SetMediaPreferencesResult().also { log.warn("setMediaPreferences returned null result") }
        return json.decodeFromJsonElement(SetMediaPreferencesResult.serializer(), result)
    }

    override suspend fun offerSdp(sdpOffer: String, peerType: String): OfferSdpResult {
        log.debug("SignalingClient.offerSdp() peerType=$peerType")
        val params = json.encodeToJsonElement(OfferSdpParams(sdpOffer = sdpOffer, peerType = peerType))
        val result = call("offerSdp", params, timeoutMs = SDP_CALL_TIMEOUT_MS)
            ?: throw BandwidthRTCError.SdpNegotiationFailed("No result from offerSdp")
        return json.decodeFromJsonElement(OfferSdpResult.serializer(), result)
    }

    override suspend fun answerSdp(sdpAnswer: String, peerType: String) {
        log.debug("SignalingClient.answerSdp() peerType=$peerType")
        val params = json.encodeToJsonElement(AnswerSdpParams(peerType = peerType, sdpAnswer = sdpAnswer))
        call("answerSdp", params, timeoutMs = SDP_CALL_TIMEOUT_MS)
    }

    override suspend fun requestOutboundConnection(id: String, type: EndpointType): OutboundConnectionResult {
        log.info("SignalingClient.requestOutboundConnection(id=$id, type=$type)")
        val params = json.encodeToJsonElement(RequestOutboundConnectionParams(id = id, type = type))
        val result = call("requestOutboundConnection", params)
            ?: return OutboundConnectionResult(accepted = false).also { log.warn("requestOutboundConnection returned null") }
        return json.decodeFromJsonElement(OutboundConnectionResult.serializer(), result)
    }

    override suspend fun hangupConnection(endpoint: String, type: EndpointType): HangupResult {
        log.info("SignalingClient.hangupConnection(endpoint=$endpoint, type=$type)")
        val params = json.encodeToJsonElement(HangupConnectionParams(endpoint = endpoint, type = type))
        val result = call("hangupConnection", params)
            ?: return HangupResult().also { log.warn("hangupConnection returned null") }
        // When hanging up a ringing call, the server may return a bare string
        // (e.g. "bye") instead of an object like {"result": "bye"}.
        if (result is JsonPrimitive && result.isString) {
            return HangupResult(result = result.content)
        }
        return json.decodeFromJsonElement(HangupResult.serializer(), result)
    }

    override suspend fun acceptStream() {
        log.info("SignalingClient.acceptStream()")
        val params = json.encodeToJsonElement(StreamControlParams())
        call("acceptStream", params)
    }

    override suspend fun declineStream() {
        log.info("SignalingClient.declineStream()")
        val params = json.encodeToJsonElement(StreamControlParams())
        call("declineStream", params)
    }

    internal suspend fun call(
        method: String,
        params: JsonElement,
        timeoutMs: Long? = DEFAULT_CALL_TIMEOUT_MS,
    ): JsonElement? {
        val ws = webSocket
        if (ws == null || !isConnected) {
            log.error("Cannot call RPC method '$method': Not connected")
            throw BandwidthRTCError.NotConnected()
        }

        val id = generateRequestId()
        val request = JsonRpcRequest(id = id, method = method, params = params)
        val message = json.encodeToString(request)

        log.debug(">>> RPC call: $method (id=$id)")

        suspend fun sendAndAwait(): RpcReply = suspendCancellableCoroutine { continuation ->
            pendingRequests[id] = continuation
            continuation.invokeOnCancellation {
                pendingRequests.remove(id)
            }

            if (!ws.send(message)) {
                log.error("Failed to send RPC message for id=$id")
                val removed = pendingRequests.remove(id)
                if (removed != null && removed.isActive) {
                    removed.resumeWithException(
                        BandwidthRTCError.SignalingError("Failed to send message")
                    )
                }
            }
        }

        return if (timeoutMs != null) {
            val reply = withTimeoutOrNull(timeoutMs) { sendAndAwait() }
                ?: throw BandwidthRTCError.SignalingError("RPC '$method' timed out after ${timeoutMs}ms")
            reply.value
        } else {
            sendAndAwait().value
        }
    }

    /** Returns whether the message was handed to the socket. */
    private fun sendNotification(method: String, params: JsonElement): Boolean {
        val ws = webSocket ?: return false
        if (!isConnected) return false

        val notification = JsonRpcNotification(method = method, params = params)
        val message = json.encodeToString(notification)

        log.debug(">>> RPC notify: $method")
        return ws.send(message)
    }

    private fun sendDiagnostics(logs: List<DiagnosticsLogEntry>): Boolean =
        sendNotification("deviceDiagnostics", json.encodeToJsonElement(DeviceDiagnosticsParams(logs = logs)))

    @Synchronized
    private fun generateRequestId(): String {
        val id = nextRequestId
        nextRequestId++
        return id.toString()
    }

    private fun handleMessage(text: String) {
        val incoming = try {
            json.decodeFromString(JsonRpcIncoming.serializer(), text)
        } catch (e: Exception) {
            // Do not log e.message: kotlinx.serialization embeds raw JSON input in decode errors.
            log.warn("Failed to decode incoming JSON-RPC message (length=${text.length}, error=${e.javaClass.simpleName})")
            return
        }

        if (incoming.isResponse) {
            log.debug("<<< WS response: id=${incoming.id}, error=${incoming.error != null} (length=${text.length})")
            handleResponse(incoming)
        } else if (incoming.isNotification) {
            log.debug("<<< WS notification: method=${incoming.method} (length=${text.length})")
            handleNotification(incoming, text)
        } else {
            log.warn("Received unknown JSON-RPC message type (length=${text.length})")
        }
    }

    private fun handleResponse(response: JsonRpcIncoming) {
        val id = response.id ?: return

        val continuation = pendingRequests.remove(id)
        if (continuation == null) {
            log.warn("Received response for unknown request id=$id")
            return
        }
        if (!continuation.isActive) {
            log.debug("Ignoring RPC response for cancelled request id=$id")
            return
        }

        val error = response.error
        if (error != null) {
            log.error("RPC error response (id=$id): code=${error.code}, message=${error.message}")
            if (error.code == 403 || error.message.lowercase().contains("invalid token")) {
                continuation.resumeWithException(BandwidthRTCError.InvalidToken())
            } else {
                continuation.resumeWithException(BandwidthRTCError.RpcError(error.code, error.message))
            }
        } else {
            log.debug("<<< RPC response (id=$id) SUCCESS")
            continuation.resume(RpcReply(response.result))
        }
    }

    private fun handleNotification(notification: JsonRpcIncoming, @Suppress("UNUSED_PARAMETER") rawText: String) {
        val method = notification.method ?: return
        log.debug("<<< Server notification: $method")

        val handler = eventHandlers[method]
        if (handler != null) {
            val paramsText = notification.params?.toString() ?: ""
            handler(paramsText)
        } else {
            log.warn("No handler registered for notification: $method")
        }
    }

    /**
     * Maps a rejected websocket upgrade to an error. 403 means the token is bad and 409 means the
     * gateway still has a device marked connected for this endpoint; neither resolves on a retry.
     */
    private fun handshakeError(throwable: Throwable, httpStatusCode: Int?): BandwidthRTCError = when (httpStatusCode) {
        403 -> BandwidthRTCError.InvalidToken()
        409 -> BandwidthRTCError.RpcError(409, "Endpoint already connected")
        else -> BandwidthRTCError.ConnectionFailed(throwable.message ?: "Unknown error")
    }

    /**
     * [closeCode] is the WebSocket close code (or [CLOSE_CODE_ABNORMAL] when there was no close
     * frame at all) - forwarded to the "close" event so callers can decide whether this is worth
     * retrying rather than always assuming it is.
     */
    private fun handleDisconnect(ws: WebSocketInterface, closeCode: Int) {
        val wasConnected = synchronized(stateLock) {
            if (webSocket !== ws) {
                log.debug("Ignoring close from a replaced socket (code=$closeCode)")
                return
            }
            val was = isConnected
            state = State.CLOSED
            isConnected = false
            was
        }
        stopLoops()

        log.info("SignalingClient.handleDisconnect() wasConnected=$wasConnected, closeCode=$closeCode")
        failAllPendingRequests("disconnect")

        if (wasConnected) {
            eventHandlers["close"]?.invoke(closeCode.toString())
        }
    }

    private fun startDiagnosticsLoop() {
        val batcher = diagnostics ?: return
        val intervalMs = diagnosticsFlushIntervalMs
        val activeScope = synchronized(stateLock) {
            if (state == State.OPEN) scope else null
        } ?: return
        activeScope.launch {
            while (isActive) {
                delay(intervalMs)
                batcher.flush(::sendDiagnostics)
            }
        }
    }

    private fun startPingLoop() {
        val activeScope = synchronized(stateLock) {
            if (state == State.OPEN) scope else null
        } ?: return
        val resilience = activeOptions?.resilience
        val usePingRpc = resilience?.enabled == true && resilience.reconnectOnSignalingLoss
        if (usePingRpc) {
            val intervalMs = pingIntervalMsOverride ?: (resilience.wsPingIntervalSeconds * 1_000L)
            val timeoutMs = pingRpcTimeoutMsOverride ?: PING_CALL_TIMEOUT_MS
            pingJob = activeScope.launch {
                while (isActive) {
                    delay(intervalMs)
                    if (!isConnected) break
                    log.debug("Sending periodic ping RPC...")
                    try {
                        pingRpc(timeoutMs = timeoutMs)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (isConnected) {
                            log.warn("Signaling ping RPC failed (${e.message}) — aborting stale WebSocket")
                            abort(emitCloseCode = CLOSE_CODE_ABNORMAL)
                        }
                        break
                    }
                }
            }
            return
        }
        pingJob = activeScope.launch {
            while (isActive) {
                delay(PING_INTERVAL_MS)
                log.debug("Sending periodic ping...")
                sendNotification("ping", json.encodeToJsonElement(EmptyParams()))
            }
        }
    }
}

@kotlinx.serialization.Serializable
private class EmptyParams
