package com.bandwidth.rtc.types

/**
 * A remote stream that came through a session recovery. [stream] is the same object the
 * application received in onStreamAvailable, for the gateway stream [streamId]; the new remote
 * tracks are already attached to its MediaStream. [trackIds] maps each old remote track id to its
 * replacement, because track ids are not kept across a recovery. Informational: audio resumes
 * without the application doing anything.
 */
data class StreamRecoveredEvent(
    val streamId: String,
    val stream: RtcStream,
    val trackIds: Map<String, String>
)
