package com.bandwidth.rtc.signaling.rpc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SetMediaPreferencesParams(
    @SerialName("protocol") val protocol_: String = "WEBRTC",
    val autoAccept: Boolean = true,
    // Opts this SDK into session recovery: without it the gateway keeps today's behaviour and
    // never holds a session for a recovery connect.
    val supportsRecovery: Boolean = true
)

@Serializable
data class SdpOffer(
    val peerType: String? = null,
    val sdpOffer: String
)

@Serializable
data class SetMediaPreferencesResult(
    val endpointId: String? = null,
    val deviceId: String? = null,
    val publishSdpOffer: SdpOffer? = null,
    val subscribeSdpOffer: SdpOffer? = null
)
