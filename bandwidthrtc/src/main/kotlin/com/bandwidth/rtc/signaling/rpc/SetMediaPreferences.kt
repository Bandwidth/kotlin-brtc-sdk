package com.bandwidth.rtc.signaling.rpc

import com.bandwidth.rtc.types.TrackMetadata
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SetMediaPreferencesParams(
    @SerialName("protocol") val protocol_: String = "WEBRTC",
    val autoAccept: Boolean = true,
    // Opts this SDK into session recovery: without it a later recovery connect finds no session
    // to recover.
    val supportsRecovery: Boolean = true
)

@Serializable
data class SdpOffer(
    val peerType: String? = null,
    val sdpOffer: String,
    /**
     * Caller details of the calls this offer carries, by track id. Sent on the subscribe offer of a
     * recoverSession answer when the session is in a call (R-26), and of a setMediaPreferences answer
     * when a call is already waiting for the device (R-103): either way the calls that first offer
     * presents get their details from it.
     */
    val trackMetadata: Map<String, TrackMetadata>? = null,
    /** The same details by stream id, from newer gateways. */
    val streamMetadata: Map<String, TrackMetadata>? = null
)

@Serializable
data class SetMediaPreferencesResult(
    val endpointId: String? = null,
    val deviceId: String? = null,
    val publishSdpOffer: SdpOffer? = null,
    val subscribeSdpOffer: SdpOffer? = null
)
