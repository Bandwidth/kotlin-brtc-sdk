package com.bandwidth.rtc.types

/**
 * What an error delivered to `onError` means for the session.
 *
 * The names follow the JavaScript SDK's `BandwidthRtcErrorCode`: the same strings on all three SDKs.
 */
enum class BandwidthRTCErrorCode {
    /** Terminal. The connection was lost, and the session could not be recovered within the recovery window. */
    CONNECTION_LOST,

    /** Terminal. The gateway closed the connection with a reserved code (4401 or 4409). */
    CONNECTION_CLOSED,

    /**
     * Terminal. connect() could not set the session up. Not delivered today: a connect() that fails
     * throws its error to its caller, with no [BandwidthRTCError.errorCode], and does not call `onError`.
     */
    CONNECT_FAILED,

    /** Not terminal. A published stream could not be offered again after the session came back; the session stays up. */
    REPUBLISH_FAILED
}

sealed class BandwidthRTCError(message: String) : Exception(message) {

    /**
     * True when the session has ended with this error: nothing more happens until [connect][com.bandwidth.rtc.BandwidthRTC.connect]
     * is called again. False for an error that leaves the session up. Set on every error delivered
     * to `onError`. The name follows the JavaScript SDK.
     */
    var terminal: Boolean = false
        internal set

    /**
     * What the error means for the session, on every error delivered to `onError`; see
     * [BandwidthRTCErrorCode]. Null on an error thrown straight to the caller of an SDK method.
     *
     * The JavaScript SDK calls this `code`. Kotlin cannot, because [RpcError] already has a public
     * `code` (the JSON-RPC error number).
     */
    var errorCode: BandwidthRTCErrorCode? = null
        internal set

    class InvalidToken : BandwidthRTCError("Invalid or expired endpoint token")
    class ConnectionFailed(detail: String) : BandwidthRTCError("Connection failed: $detail")
    class SignalingError(detail: String) : BandwidthRTCError("Signaling error: $detail")
    /**
     * The socket ended under a pending request. [closeCode] is internal: the close code when the
     * socket itself ended (the abnormal-closure code when there was no close frame), null when the
     * SDK closed it. A connect() that sees a lost connection first, through its pending request,
     * hands it on with this code to the same decision the socket's close event makes (R-14).
     */
    class WebSocketDisconnected internal constructor(internal val closeCode: Int?) :
        BandwidthRTCError("WebSocket disconnected unexpectedly") {
        constructor() : this(null)
    }
    class SdpNegotiationFailed(detail: String) : BandwidthRTCError("SDP negotiation failed: $detail")
    class MediaAccessDenied : BandwidthRTCError("Camera or microphone access denied")
    class AlreadyConnected : BandwidthRTCError("Already connected to BRTC")
    /**
     * Not connected: the request was not sent. [closeCode] is internal: set when the request was
     * refused because its socket was ending, to the code that end was reported with (the
     * abnormal-closure code when it had not been reported yet); null otherwise, a socket the SDK
     * closed itself included. connect() hands a refusal that carries it to the same decision the
     * socket's close event makes (R-14).
     */
    class NotConnected internal constructor(internal val closeCode: Int?) : BandwidthRTCError("Not connected to BRTC") {
        constructor() : this(null)
    }
    class PublishFailed(detail: String) : BandwidthRTCError("Publish failed: $detail")
    class RpcError(val code: Int, val rpcMessage: String) : BandwidthRTCError("RPC error ($code): $rpcMessage")
    class NotSupported(detail: String) : BandwidthRTCError("Operation not supported: $detail")
    class NoActiveCall : BandwidthRTCError("No active call to answer or end")
}
