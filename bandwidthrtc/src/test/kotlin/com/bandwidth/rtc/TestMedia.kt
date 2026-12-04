package com.bandwidth.rtc

import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import io.mockk.every
import io.mockk.mockk
import org.webrtc.AudioTrack
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack

/**
 * A mocked native stream with [trackIds] live audio tracks, whose addTrack/removeTrack really
 * change its track list. audioTracks is a public final Java field, which a plain mock leaves null.
 */
internal fun mockMediaStream(id: String, trackIds: List<String> = emptyList()): MediaStream {
    val stream = mockk<MediaStream>(relaxed = true)
    every { stream.id } returns id
    val tracks = trackIds.map { trackId ->
        mockk<AudioTrack>(relaxed = true).also {
            every { it.id() } returns trackId
            every { it.state() } returns MediaStreamTrack.State.LIVE
        }
    }.toMutableList()
    MediaStream::class.java.getDeclaredField("audioTracks").also { it.isAccessible = true }.set(stream, tracks)
    // As the library's streams: never null, empty for an audio call
    MediaStream::class.java.getDeclaredField("videoTracks").also { it.isAccessible = true }.set(stream, mutableListOf<org.webrtc.VideoTrack>())
    every { stream.addTrack(any<AudioTrack>()) } answers { tracks.add(firstArg<AudioTrack>()) }
    every { stream.removeTrack(any<AudioTrack>()) } answers { tracks.remove(firstArg<AudioTrack>()) }
    return stream
}

/** Makes the mocked manager hand out containers the way the media factory does: one per stream id. */
internal fun PeerConnectionManagerInterface.stubStreamContainers(): MutableMap<String, MediaStream> {
    val containers = mutableMapOf<String, MediaStream>()
    every { createStreamContainer(any()) } answers {
        val id = firstArg<String>()
        mockMediaStream(id).also { containers[id] = it }
    }
    return containers
}
