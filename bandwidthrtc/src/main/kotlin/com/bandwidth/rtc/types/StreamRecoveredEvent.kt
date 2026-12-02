package com.bandwidth.rtc.types

/**
 * A remote stream that came through a session recovery. [stream] is the same object the
 * application received in onStreamAvailable; the new remote tracks have been moved into its
 * MediaStream. [trackIds] maps each old remote track id to its replacement, because track ids are
 * not kept across a recovery.
 */
data class StreamRecoveredEvent(
    val stream: RtcStream,
    val trackIds: Map<String, String>
)
