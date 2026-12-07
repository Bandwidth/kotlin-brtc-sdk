package com.bandwidth.rtc.webrtc

import com.bandwidth.rtc.webrtc.SdpMediaSection.Msid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The SDK's one reader of SDP media sections and their msid lines. */
class SdpMediaSectionTest {

    @Test
    fun `each m= section is read for its mid, port, direction and msid entries in line order`() {
        val sdp = listOf(
            "v=0",
            "o=- 1 2 IN IP4 127.0.0.1",
            "s=-",
            "t=0 0",
            // Session-level msid semantics belong to no section
            "a=msid-semantic: WMS",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=mid:0",
            "a=sendonly",
            "a=ssrc:1111 msid:stream-old track-old",
            "a=msid:stream-a track-a",
            "m=audio 0 UDP/TLS/RTP/SAVPF 111",
            "a=mid:1",
            "a=inactive",
            "a=msid:- track-b",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=recvonly",
            "a=msid:stream-c",
            ""
        ).joinToString("\r\n")

        val sections = SdpMediaSection.parse(sdp)

        assertEquals(3, sections.size)
        val (first, second, third) = sections
        assertEquals("0", first.mid)
        assertFalse(first.rejected)
        assertTrue(first.writerSends)
        assertEquals(
            listOf(
                Msid(streamId = "stream-old", trackId = "track-old", fromSsrcLine = true),
                Msid(streamId = "stream-a", trackId = "track-a", fromSsrcLine = false)
            ),
            first.msids
        )
        assertEquals("1", second.mid)
        assertTrue(second.rejected)
        assertFalse(second.writerSends)
        assertEquals(listOf(Msid(streamId = "-", trackId = "track-b", fromSsrcLine = false)), second.msids)
        assertNull(third.mid)
        assertFalse(third.writerSends)
        assertEquals(listOf(Msid(streamId = "stream-c", trackId = null, fromSsrcLine = false)), third.msids)
    }

    @Test
    fun `lines ending in LF only and a description with no media sections`() {
        val lf = "v=0\nm=audio 9 UDP/TLS/RTP/SAVPF 111\na=mid:0\na=msid:s t\n"
        assertEquals(listOf(Msid("s", "t", false)), SdpMediaSection.parse(lf).single().msids)
        assertEquals(emptyList<SdpMediaSection>(), SdpMediaSection.parse("v=0\r\ns=-\r\n"))
        assertEquals(emptyList<SdpMediaSection>(), SdpMediaSection.parse(""))
    }
}
