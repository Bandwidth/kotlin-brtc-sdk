package com.bandwidth.rtc.signaling.rpc

import kotlinx.serialization.Serializable

/**
 * The first request on a recovery connect. It carries the stream ids this SDK holds so the gateway
 * can rebuild the peer connections. It deliberately carries no call state. It carries this
 * session's autoAccept, so a session the gateway sets up afresh behaves as the application asked.
 */
@Serializable
data class RecoverSessionParams(
    /** The same attempt number as the `recover` query param on the connect URL. */
    val attempt: Int,
    val publishStreamIds: List<String>,
    val subscribeStreams: List<SubscribeStreamRef>,
    /**
     * The autoAccept this session's setMediaPreferences carried, on every attempt (R-116), so a
     * session the gateway sets up afresh behaves the way the app asked.
     */
    val autoAccept: Boolean
)

@Serializable
data class SubscribeStreamRef(
    val streamId: String,
    val mid: String
)

/**
 * The setMediaPreferences result shape plus [recovered]. On failure the gateway replies with
 * `recovered: false` and `reason: "cannotRecover"`, then closes the socket.
 */
@Serializable
data class RecoverSessionResult(
    val endpointId: String? = null,
    val deviceId: String? = null,
    val publishSdpOffer: SdpOffer? = null,
    val subscribeSdpOffer: SdpOffer? = null,
    val recovered: Boolean = false,
    val reason: String? = null
)
