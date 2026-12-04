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
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

private const val DEFAULT_GATEWAY_URL =
    "wss://gateway.pv.prod.global.aws.bandwidth.com/prod/gateway-service/api/v1/endpoints"

private const val SDK_VERSION = "0.1.0"

private const val PING_INTERVAL_MS = 60_000L

private const val DIAGNOSTICS_FLUSH_INTERVAL_MS = 5 * 60 * 1_000L

// A request with no reply by then fails, so a socket that is open but no longer answering cannot
// hold a caller (a recovery attempt included) forever. Matches the JavaScript SDK.
private const val RPC_REPLY_TIMEOUT_MS = 45_000L

// OkHttp's onFailure gives no close code (no close frame was ever received), so this synthesizes
// the code browsers/rpc-websockets use for the same case, keeping this SDK's "close" event
// consistent for callers regardless of which failure path produced it.
private const val CLOSE_CODE_ABNORMAL = 1006

internal class SignalingClient(
    private val webSocketFactory: () -> WebSocketInterface = { OkHttpWebSocket() },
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

    private var webSocket: WebSocketInterface? = null
    private var pingJob: Job? = null
    private var scope: CoroutineScope? = null

    private val pendingRequests = ConcurrentHashMap<String, Continuation<JsonElement?>>()
    private var nextRequestId = 1

    private val eventHandlers = ConcurrentHashMap<String, (String) -> Unit>()

    // Overridable so tests need not wait five minutes
    internal var diagnosticsFlushIntervalMs: Long = DIAGNOSTICS_FLUSH_INTERVAL_MS

    internal var rpcReplyTimeoutMs: Long = RPC_REPLY_TIMEOUT_MS

    // Overridable so tests need not wait a minute
    internal var pingIntervalMs: Long = PING_INTERVAL_MS

    // Overridable so tests can run the ping and diagnostics loops on virtual time
    internal var dispatcher: CoroutineDispatcher = Dispatchers.IO

    var isConnected = false
        private set

    /**
     * The close code this client's socket ended with, recorded as soon as the end begins: at the
     * peer's close frame ([WebSocketEventListener.onClosing]) or when the end is reported
     * ([handleDisconnect]). Null while the socket is up and when the SDK closed it. A request
     * refused because the socket is ending carries it, so connect() can act on that refusal as
     * the "close" event would (R-14).
     */
    @Volatile
    private var endCloseCode: Int? = null

    override suspend fun connect(authParams: RtcAuthParams, options: RtcOptions?, recoverAttempt: Int?) {
        log.info("SignalingClient.connect() called (recoverAttempt=$recoverAttempt)")
        if (isConnected) throw BandwidthRTCError.AlreadyConnected()

        val baseUrl = options?.websocketUrl ?: DEFAULT_GATEWAY_URL

        val separator = if (baseUrl.contains("?")) "&" else "?"
        val url = buildString {
            append(baseUrl)
            append(separator)
            append("client=android")
            append("&sdkVersion=$SDK_VERSION")
            append("&uniqueId=$uniqueId")
            append("&endpointToken=${authParams.endpointToken}")
            if (recoverAttempt != null) {
                append("&recover=$recoverAttempt")
            }
        }

        // The full URL is never logged: it carries the endpoint token
        log.debug("Signaling Gateway URL: $baseUrl (uniqueId=$uniqueId, recover=$recoverAttempt)")

        val ws = webSocketFactory()
        this.webSocket = ws
        endCloseCode = null

        scope = CoroutineScope(dispatcher + SupervisorJob())

        // Cancellable so a recovery attempt whose socket never opens can be abandoned when the
        // recovery window ends; the socket being opened is closed with it.
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                log.info("Connect cancelled before the socket opened - closing it")
                ws.close()
            }
            log.debug("Connecting WebSocket...")
            // Whether this socket's handshake finished. Only before that may a failure resume the
            // connect() call: afterwards it was resumed already, and resuming it again throws on
            // OkHttp's thread and takes the app down.
            var opened = false
            ws.connect(url, object : WebSocketEventListener {
                override fun onOpen() {
                    opened = true
                    isConnected = true
                    log.info("WebSocket connection opened successfully")
                    continuation.resume(Unit)
                }

                override fun onMessage(text: String) {
                    handleMessage(text)
                }

                override fun onClosing(code: Int, reason: String) {
                    log.info("WebSocket closing: code=$code, reason=$reason")
                    // The end has begun: the reply below makes the socket refuse every send from
                    // now on, while the close event comes only once the handshake completes
                    // (onClosed). A request refused in between carries this code
                    if (webSocket === ws) {
                        endCloseCode = code
                    }
                    // The remote peer (the gateway, e.g. evicting this endpoint during a deploy
                    // drain) has sent a close frame and is waiting for us to reciprocate before
                    // completing the closing handshake. Without this, OkHttp holds the
                    // connection half-open indefinitely - onClosed() never fires, so
                    // handleDisconnect() (and the reconnect loop it drives) never runs.
                    ws.close(code, reason)
                }

                override fun onClosed(code: Int, reason: String) {
                    log.info("WebSocket closed: code=$code, reason=$reason")
                    if (webSocket !== ws) {
                        log.debug("Ignoring the close of a socket that was already closed")
                        return
                    }
                    handleDisconnect(code)
                }

                override fun onFailure(throwable: Throwable, httpStatusCode: Int?) {
                    log.error("WebSocket failure: ${throwable.message} (httpStatus=$httpStatusCode)")
                    when {
                        !opened -> {
                            if (continuation.isActive) {
                                continuation.resumeWithException(handshakeError(throwable, httpStatusCode))
                            }
                        }
                        // A socket this client already let go (disconnect(), closeWithoutLeave(),
                        // or replaced by a later connect): its failure is no news to anyone
                        webSocket !== ws -> log.debug("Ignoring a failure of a socket that was already closed")
                        else -> handleDisconnect(CLOSE_CODE_ABNORMAL)
                    }
                }
            })
        }

        startPingLoop()
        startDiagnosticsLoop()
        log.info("SignalingClient connected and ping loop started")
    }

    override suspend fun disconnect() {
        log.info("SignalingClient.disconnect() called")

        try {
            sendNotification("leave", json.encodeToJsonElement(EmptyParams()))
            log.debug("Leave notification sent")
        } catch (e: Exception) {
            log.warn("Failed to send leave notification: ${e.message}")
        }

        // The final batch goes out while the socket is still open
        if (isConnected) {
            diagnostics?.flush(::sendDiagnostics)
        }

        pingJob?.cancel()
        pingJob = null
        scope?.cancel()
        scope = null

        webSocket?.close()
        webSocket = null
        isConnected = false

        log.debug("Failing ${pendingRequests.size} pending requests due to disconnect")
        failPendingRequests()
        eventHandlers.clear()
        nextRequestId = 1
        log.info("SignalingClient disconnected")
    }

    override fun closeWithoutLeave() {
        log.info("SignalingClient.closeWithoutLeave() called")
        pingJob?.cancel()
        pingJob = null
        scope?.cancel()
        scope = null
        // Handlers go first so this deliberate close is not reported back as a lost connection
        eventHandlers.clear()
        webSocket?.close()
        webSocket = null
        isConnected = false
        failPendingRequests()
    }

    override suspend fun recoverSession(params: RecoverSessionParams): RecoverSessionResult {
        log.info("SignalingClient.recoverSession(attempt=${params.attempt}, publish=${params.publishStreamIds.size}, subscribe=${params.subscribeStreams.size})")
        val result = call("recoverSession", json.encodeToJsonElement(params))
            ?: return RecoverSessionResult().also { log.warn("recoverSession returned null result") }
        return json.decodeFromJsonElement(RecoverSessionResult.serializer(), result)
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
        val result = call("setMediaPreferences", params)
            ?: return SetMediaPreferencesResult().also { log.warn("setMediaPreferences returned null result") }
        return json.decodeFromJsonElement(SetMediaPreferencesResult.serializer(), result)
    }

    override suspend fun offerSdp(sdpOffer: String, peerType: String): OfferSdpResult {
        log.debug("SignalingClient.offerSdp() peerType=$peerType")
        val params = json.encodeToJsonElement(OfferSdpParams(sdpOffer = sdpOffer, peerType = peerType))
        val result = call("offerSdp", params)
            ?: throw BandwidthRTCError.SdpNegotiationFailed("No result from offerSdp")
        return json.decodeFromJsonElement(OfferSdpResult.serializer(), result)
    }

    override suspend fun answerSdp(sdpAnswer: String, peerType: String) {
        log.debug("SignalingClient.answerSdp() peerType=$peerType")
        val params = json.encodeToJsonElement(AnswerSdpParams(peerType = peerType, sdpAnswer = sdpAnswer))
        call("answerSdp", params)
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

    private suspend fun call(method: String, params: JsonElement): JsonElement? =
        try {
            callOrTimeOut(method, params)
        } catch (e: ReplyTimeout) {
            // Reported as an ordinary failure: a timeout is a failed request, not a cancellation of
            // the caller
            throw BandwidthRTCError.SignalingError("No reply to $method within ${rpcReplyTimeoutMs}ms")
        }

    /** A request that got no reply within [rpcReplyTimeoutMs]. */
    private class ReplyTimeout : Exception()

    private suspend fun callOrTimeOut(method: String, params: JsonElement): JsonElement? {
        val ws = webSocket
        if (ws == null || !isConnected) {
            log.error("Cannot call RPC method '$method': Not connected")
            // Marked with the end's code when the socket ended rather than the SDK closing it
            throw BandwidthRTCError.NotConnected(if (ws == null) null else endCloseCode)
        }

        val id = generateRequestId()
        val request = JsonRpcRequest(id = id, method = method, params = params)
        val message = json.encodeToString(request)

        log.debug(">>> RPC call: $method (id=$id)")

        return try {
            withTimeout(rpcReplyTimeoutMs) {
                suspendCancellableCoroutine { continuation ->
                    pendingRequests[id] = continuation
                    continuation.invokeOnCancellation { pendingRequests.remove(id) }

                    if (!ws.send(message)) {
                        log.error("Failed to send RPC message for id=$id")
                        // The socket refuses a send only once it is ending: it failed, or a close
                        // is under way (OkHttp also closes it first when its outgoing queue is
                        // full). Nothing was written: NotConnected, the documented error for a
                        // request that never went out, with the end's code (the abnormal-closure
                        // code if the end has not been reported yet). None when the SDK itself
                        // let the socket go. Only if a disconnect has not failed it meanwhile
                        // (see failPendingRequests)
                        val closeCode = if (webSocket === ws) endCloseCode ?: CLOSE_CODE_ABNORMAL else null
                        pendingRequests.remove(id)?.resumeWithException(BandwidthRTCError.NotConnected(closeCode))
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            log.error("No reply to RPC '$method' (id=$id) within ${rpcReplyTimeoutMs}ms")
            throw ReplyTimeout()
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
        log.debug("<<< WS received: ${if (text.length > 500) text.take(500) + "..." else text}")

        val incoming = try {
            json.decodeFromString(JsonRpcIncoming.serializer(), text)
        } catch (e: Exception) {
            log.warn("Failed to decode incoming JSON-RPC message: ${e.message}")
            return
        }

        if (incoming.isResponse) {
            handleResponse(incoming)
        } else if (incoming.isNotification) {
            handleNotification(incoming, text)
        } else {
            log.warn("Received unknown JSON-RPC message type: $text")
        }
    }

    /**
     * Fails every pending request with WebSocketDisconnected. A request is completed exactly once:
     * by whichever of its reply ([handleResponse]), a disconnect (here) or a failed send removes it
     * from [pendingRequests] first. Removal is atomic, so a reply and a disconnect arriving together
     * (on OkHttp's thread and on the thread closing the socket) never both resume it: resuming twice
     * throws IllegalStateException into whoever comes second, the caller of connect() or disconnect()
     * included. A timed-out request removes itself too (its cancellation handler), and a resume of a
     * cancelled one is ignored. Requests registered while this runs that it does not see are left to
     * their own reply or timeout, never dropped unresumed.
     *
     * [closeCode]: the socket's own close code when the socket ended (see [handleDisconnect]), null
     * when the SDK closed it. The failure carries it, so a caller that sees the loss before the
     * "close" event is delivered can act on it exactly as that event would.
     */
    private fun failPendingRequests(closeCode: Int? = null) {
        for (id in pendingRequests.keys.toList()) {
            pendingRequests.remove(id)?.resumeWithException(BandwidthRTCError.WebSocketDisconnected(closeCode))
        }
    }

    private fun handleResponse(response: JsonRpcIncoming) {
        val id = response.id ?: return

        val continuation = pendingRequests.remove(id)
        if (continuation == null) {
            log.warn("Received response for unknown request id=$id")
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
            continuation.resume(response.result)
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
    private fun handleDisconnect(closeCode: Int) {
        // First: a request refused from here on carries the code (see callOrTimeOut). The order
        // stays: no request is accepted once the end is reported, and the "close" event comes last
        endCloseCode = closeCode
        val wasConnected = isConnected
        isConnected = false

        log.info("SignalingClient.handleDisconnect() wasConnected=$wasConnected, closeCode=$closeCode")

        if (pendingRequests.isNotEmpty()) {
            log.debug("Failing ${pendingRequests.size} pending requests due to disconnect")
            // Each caller is resumed on its own dispatcher and may run before the "close" event
            // below is delivered: the close code goes with the failure (R-14)
            failPendingRequests(closeCode)
        }

        if (wasConnected) {
            eventHandlers["close"]?.invoke(closeCode.toString())
        }
    }

    private fun startDiagnosticsLoop() {
        val batcher = diagnostics ?: return
        val intervalMs = diagnosticsFlushIntervalMs
        scope?.launch {
            while (isActive) {
                delay(intervalMs)
                batcher.flush(::sendDiagnostics)
            }
        }
    }

    /**
     * Pings the gateway as a request that expects a reply. A socket can look open long after the
     * path behind it died (a NAT or other middlebox that dropped it silently); no reply within the
     * request timeout means the connection is lost, and it is reported like a socket that closed
     * with no close frame. Matches the JavaScript SDK.
     */
    private fun startPingLoop() {
        val ws = webSocket
        pingJob = scope?.launch {
            while (isActive) {
                delay(pingIntervalMs)
                log.debug("Sending periodic ping...")
                try {
                    callOrTimeOut("ping", json.encodeToJsonElement(EmptyParams()))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ReplyTimeout) {
                    if (webSocket === ws && isConnected) {
                        log.warn("No reply to ping within ${rpcReplyTimeoutMs}ms - the connection is lost")
                        handleDisconnect(CLOSE_CODE_ABNORMAL)
                        ws?.close()
                    }
                    return@launch
                } catch (e: Exception) {
                    // An error reply still proves the gateway is there; a closed socket is reported
                    // by its own close event
                    log.debug("Ping failed: ${e.message}")
                }
            }
        }
    }
}

@kotlinx.serialization.Serializable
private class EmptyParams
