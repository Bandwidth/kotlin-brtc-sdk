package com.bandwidth.rtc.webrtc

/**
 * One `m=` section of an SDP, read once for what the SDK needs from it: its mid, whether the side
 * that wrote the SDP sends on it, and the streams and tracks its msid lines name.
 *
 * This is the SDK's one reader of `a=msid`. Each caller keeps its own rule for which sections
 * count: [parseRemoteStreamRefs] (a stream still playing, by mid) and [OfferedStreams] (the track
 * id an offer gives each stream).
 */
internal class SdpMediaSection(
    /** The section's `a=mid`, or null when it has none. */
    val mid: String?,
    /** True when the `m=` line's port is 0: the section was rejected and carries nothing. */
    val rejected: Boolean,
    /**
     * False when the section is `a=inactive` or `a=recvonly`: the side that wrote this SDP does
     * not send on it.
     */
    val writerSends: Boolean,
    /** The section's msid entries, in line order: `a=msid` lines and the older `a=ssrc ... msid:` form. */
    val msids: List<Msid>,
) {
    /**
     * One `<stream id> <track id>` pair. [trackId] is null when the line names a stream only.
     * A stream id of `-` means the track is in no stream.
     */
    data class Msid(val streamId: String, val trackId: String?, val fromSsrcLine: Boolean)

    companion object {
        /** The media sections of [sdp], without the session-level lines before the first `m=`. */
        fun parse(sdp: String): List<SdpMediaSection> {
            val sections = mutableListOf<MutableList<String>>()
            for (raw in sdp.split('\n')) {
                val line = raw.trim()
                if (line.startsWith("m=")) {
                    sections.add(mutableListOf(line))
                } else if (sections.isNotEmpty() && line.isNotEmpty()) {
                    sections.last().add(line)
                }
            }
            return sections.map { fromLines(it) }
        }

        private fun fromLines(lines: List<String>): SdpMediaSection {
            val msids = mutableListOf<Msid>()
            for (line in lines) {
                val msid = msidOf(line)
                if (msid != null) {
                    msids.add(msid)
                }
            }
            return SdpMediaSection(
                mid = lines.firstOrNull { it.startsWith("a=mid:") }?.removePrefix("a=mid:"),
                rejected = lines.first().split(" ").getOrNull(1) == "0",
                writerSends = lines.none { it == "a=inactive" || it == "a=recvonly" },
                msids = msids,
            )
        }

        /** `a=msid:<stream> [<track>]` (Unified Plan), or the older `a=ssrc:<n> msid:<stream> [<track>]`. */
        private fun msidOf(line: String): Msid? {
            val fromSsrc: Boolean
            val value = when {
                line.startsWith("a=msid:") -> {
                    fromSsrc = false
                    line.removePrefix("a=msid:")
                }
                line.startsWith("a=ssrc:") && line.contains(" msid:") -> {
                    fromSsrc = true
                    line.substringAfter(" msid:")
                }
                else -> return null
            }
            val parts = value.trim().split(Regex("\\s+"))
            return Msid(streamId = parts[0], trackId = parts.getOrNull(1), fromSsrcLine = fromSsrc)
        }
    }
}
