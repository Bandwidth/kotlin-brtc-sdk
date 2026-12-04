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
     * `inactive` or `recvonly` from the offerer's side). A section with no msid is skipped.
     */
    fun trackIdsByStreamId(sdp: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (section in mediaSections(sdp)) {
            if (section.any { it == "a=inactive" || it == "a=recvonly" }) {
                continue
            }
            val msid = section.firstNotNullOfOrNull { msidOf(it) } ?: continue
            result[msid.first] = msid.second
        }
        return result
    }

    /** The lines of each `m=` section, without the session-level lines before the first one. */
    private fun mediaSections(sdp: String): List<List<String>> {
        val sections = mutableListOf<MutableList<String>>()
        for (raw in sdp.split('\n')) {
            val line = raw.trimEnd('\r').trim()
            if (line.startsWith("m=")) {
                sections.add(mutableListOf(line))
            } else if (sections.isNotEmpty() && line.isNotEmpty()) {
                sections.last().add(line)
            }
        }
        return sections
    }

    /**
     * `a=msid:<stream> <track>` (Unified Plan), or the older `a=ssrc:<n> msid:<stream> <track>`.
     * A stream id of `-` means the track is in no stream, so there is nothing to match it by.
     */
    private fun msidOf(line: String): Pair<String, String>? {
        val value = when {
            line.startsWith("a=msid:") -> line.removePrefix("a=msid:")
            line.startsWith("a=ssrc:") && line.contains(" msid:") -> line.substringAfter(" msid:")
            else -> return null
        }
        val parts = value.trim().split(Regex("\\s+"))
        if (parts.size < 2 || parts[0].isEmpty() || parts[0] == "-") {
            return null
        }
        return parts[0] to parts[1]
    }
}
