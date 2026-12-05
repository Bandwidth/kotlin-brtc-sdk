package com.bandwidth.rtc.webrtc

/**
 * Reads which stream and track each media section of a gateway offer sends (VAPI-4677).
 *
 * The receiving peer keeps the receiver, and the receiver's track id, when the gateway reuses a
 * media section for a new call, so the track id onAddTrack reports can be the previous call's.
 * The stream id it reports is the new one. The offer's own SDP links the two: each sending media
 * section carries `a=msid:<stream id> <track id>`, and the gateway keys a call's trackMetadata by
 * that track id. This is how a call's caller details are found whatever the receiver's track id.
 */
internal object OfferedStreams {
    /**
     * Stream id to track id, for every media section of [sdp] that sends media to us (not
     * `inactive` or `recvonly` from the offerer's side). Each section gives its first msid entry,
     * of either form, that names both a stream and a track. A section with none is skipped, and so
     * is a track in no stream (`-`): there is nothing to match it by.
     */
    fun trackIdsByStreamId(sdp: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (section in SdpMediaSection.parse(sdp)) {
            if (!section.writerSends) {
                continue
            }
            val msid = section.msids.firstOrNull {
                it.streamId.isNotEmpty() && it.streamId != "-" && it.trackId != null
            } ?: continue
            val trackId = msid.trackId ?: continue
            result[msid.streamId] = trackId
        }
        return result
    }
}
