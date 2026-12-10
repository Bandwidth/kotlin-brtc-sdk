package com.bandwidth.rtc.signaling.rpc

import com.bandwidth.rtc.types.TrackMetadata
import kotlinx.serialization.Serializable

@Serializable
data class SDPOfferNotification(
    val endpointId: String? = null,
    val peerType: String? = null,
    val sdpOffer: String,
    // A signaling-side revision id, not a small sequence counter - the gateway sends values
    // large enough to overflow Int (observed: millisecond timestamps), so this must stay Long.
    val sdpRevision: Long? = null,
    val trackMetadata: Map<String, TrackMetadata>? = null,
    /**
     * A call's caller details keyed by its stream id, the msid stream id of the call's track.
     * Optional and additive: older gateways do not send it, and then the details are found through
     * trackMetadata and the offer's SDP (VAPI-4677).
     */
    val streamMetadata: Map<String, TrackMetadata>? = null
)
