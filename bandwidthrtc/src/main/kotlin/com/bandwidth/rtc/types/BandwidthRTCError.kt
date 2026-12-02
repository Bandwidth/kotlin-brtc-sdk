package com.bandwidth.rtc.types

/**
 * What an error delivered to `onError` means for the session.
 *
 * PROVISIONAL: the names follow the JavaScript SDK's `BandwidthRtcErrorCode`, which are the same
 * strings on all three SDKs. They are public API and wait for the user's confirmation.
 */
enum class BandwidthRTCErrorCode {
    /** Terminal. The connection was lost, and neither a recovery nor the one fresh connection got it back. */
    CONNECTION_LOST,

    /** Terminal. The gateway closed the connection with a reserved code (4401 or 4409). */
    CONNECTION_CLOSED,

    /** Terminal. connect() could not set the session up. */
    CONNECT_FAILED,

    /** Not terminal. A published stream could not be offered again after the session came back; the session stays up. */
    REPUBLISH_FAILED
}

sealed class BandwidthRTCError(message: String) : Exception(message) {

    /**
     * True when the session has ended with this error: nothing more happens until [connect][com.bandwidth.rtc.BandwidthRTC.connect]
     * is called again. False for an error that leaves the session up. Set on every error delivered
     * to `onError`.
     *
     * PROVISIONAL: the name follows the JavaScript SDK and waits for the user's confirmation.
     */
    var terminal: Boolean = false
        internal set

    /**
     * What the error means for the session, on every error delivered to `onError`; see
     * [BandwidthRTCErrorCode]. Null on an error thrown straight to the caller of an SDK method.
     *
     * PROVISIONAL: the JavaScript SDK calls this `code`. Kotlin cannot, because [RpcError] already
     * has a public `code` (the JSON-RPC error number). The name waits for the user's confirmation.
     */
    var errorCode: BandwidthRTCErrorCode? = null
        internal set

    class InvalidToken : BandwidthRTCError("Invalid or expired endpoint token")
    class ConnectionFailed(detail: String) : BandwidthRTCError("Connection failed: $detail")
    class SignalingError(detail: String) : BandwidthRTCError("Signaling error: $detail")
    class WebSocketDisconnected : BandwidthRTCError("WebSocket disconnected unexpectedly")
    class SdpNegotiationFailed(detail: String) : BandwidthRTCError("SDP negotiation failed: $detail")
    class MediaAccessDenied : BandwidthRTCError("Camera or microphone access denied")
    class AlreadyConnected : BandwidthRTCError("Already connected to BRTC")
    class NotConnected : BandwidthRTCError("Not connected to BRTC")
    class PublishFailed(detail: String) : BandwidthRTCError("Publish failed: $detail")
    class RpcError(val code: Int, val rpcMessage: String) : BandwidthRTCError("RPC error ($code): $rpcMessage")
    class NotSupported(detail: String) : BandwidthRTCError("Operation not supported: $detail")
    class NoActiveCall : BandwidthRTCError("No active call to answer or end")
}
