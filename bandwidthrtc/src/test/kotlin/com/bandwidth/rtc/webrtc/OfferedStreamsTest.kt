package com.bandwidth.rtc.webrtc

import org.junit.Assert.assertEquals
import org.junit.Test

/** VAPI-4677: which stream and track each sending media section of a gateway offer names. */
class OfferedStreamsTest {
    private fun sdp(vararg sections: List<String>): String =
        (listOf("v=0", "o=- 1 2 IN IP4 127.0.0.1", "s=-", "t=0 0", "a=msid-semantic: WMS *") + sections.flatMap { it })
            .joinToString("\r\n", postfix = "\r\n")

    private fun audio(mid: Int, vararg attributes: String) =
        listOf("m=audio 9 UDP/TLS/RTP/SAVPF 111", "a=mid:$mid") + attributes

    @Test
    fun `each sending section's msid gives its stream and track`() {
        val offer = sdp(
            audio(0, "a=sendonly", "a=msid:call-a-stream call-a-audio"),
            audio(1, "a=sendrecv", "a=msid:call-b-stream call-b-audio")
        )
        assertEquals(
            mapOf("call-a-stream" to "call-a-audio", "call-b-stream" to "call-b-audio"),
            OfferedStreams.trackIdsByStreamId(offer)
        )
    }

    @Test
    fun `a section that sends nothing to us is not a stream`() {
        val offer = sdp(
            audio(0, "a=inactive", "a=msid:ended-stream ended-audio"),
            audio(1, "a=recvonly", "a=msid:our-stream our-audio"),
            audio(2, "a=sendonly", "a=msid:call-stream call-audio")
        )
        assertEquals(mapOf("call-stream" to "call-audio"), OfferedStreams.trackIdsByStreamId(offer))
    }

    @Test
    fun `the ssrc form is read, and a track in no stream or with no msid is skipped`() {
        val offer = sdp(
            audio(0, "a=sendonly", "a=ssrc:1234 cname:x", "a=ssrc:1234 msid:ssrc-stream ssrc-audio"),
            audio(1, "a=sendonly", "a=msid:- loose-audio"),
            audio(2, "a=sendonly")
        )
        assertEquals(mapOf("ssrc-stream" to "ssrc-audio"), OfferedStreams.trackIdsByStreamId(offer))
    }

    @Test
    fun `lines ending in LF only are read the same`() {
        val offer = sdp(audio(0, "a=sendonly", "a=msid:s t")).replace("\r\n", "\n")
        assertEquals(mapOf("s" to "t"), OfferedStreams.trackIdsByStreamId(offer))
    }
}
