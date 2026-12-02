package com.bandwidth.rtc.webrtc

import com.bandwidth.rtc.signaling.rpc.SubscribeStreamRef
import org.junit.Assert.assertEquals
import org.junit.Test

/** The (stream id, mid) pairs a recovery hands the gateway, read from the subscribe remote description. */
class RemoteStreamRefsTest {

    @Test
    fun `R-29 reads stream id and mid of every section still sending to us`() {
        val sdp = listOf(
            "v=0",
            "o=- 1 2 IN IP4 127.0.0.1",
            "s=-",
            "t=0 0",
            "a=group:BUNDLE 0 1 2 3",
            "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
            "a=mid:0",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=mid:1",
            "a=sendonly",
            "a=msid:call-1 track-a",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=mid:2",
            "a=inactive",
            "a=msid:call-old track-b",
            "m=audio 0 UDP/TLS/RTP/SAVPF 111",
            "a=mid:3",
            "a=msid:call-rejected track-c",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=mid:4",
            "a=sendrecv",
            "a=msid:call-2 track-d",
            // No mid: the gateway could not rebuild it, so it is not presented (G6)
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=sendonly",
            "a=msid:call-no-mid track-e",
            ""
        ).joinToString("\r\n")

        assertEquals(
            listOf(SubscribeStreamRef("call-1", "1"), SubscribeStreamRef("call-2", "4")),
            parseRemoteStreamRefs(sdp)
        )
    }

    @Test
    fun `an empty description has no streams`() {
        assertEquals(emptyList<SubscribeStreamRef>(), parseRemoteStreamRefs(""))
    }
}
