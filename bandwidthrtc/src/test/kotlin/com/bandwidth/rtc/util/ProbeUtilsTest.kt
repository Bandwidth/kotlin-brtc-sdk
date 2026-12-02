package com.bandwidth.rtc.util

import com.bandwidth.rtc.types.PeerConnectionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeUtilsTest {

    @Test
    fun `decodeBase64Url decodes unpadded URL-safe payloads`() {
        // {"iat":1700000000,"exp":1700003600} -> eyJpYXQiOjE3MDAwMDAwMDAsImV4cCI6MTcwMDAwMzYwMH0
        val decoded = decodeBase64Url("eyJpYXQiOjE3MDAwMDAwMDAsImV4cCI6MTcwMDAwMzYwMH0")
        assertNotNull(decoded)
        assertEquals("""{"iat":1700000000,"exp":1700003600}""", decoded!!.toString(Charsets.UTF_8))
    }

    @Test
    fun `decodeBase64Url returns null on invalid characters`() {
        assertNull(decodeBase64Url("not!valid@base64"))
    }

    @Test
    fun `parseEndpointTokenTiming extracts iat, exp, ttl, and remaining seconds`() {
        val token = "eyJhbGciOiJIUzI1NiJ9.eyJpYXQiOjE3MDAwMDAwMDAsImV4cCI6MTcwMDAwMzYwMH0.signature"
        val timing = parseEndpointTokenTiming(token, nowMs = 1_700_001_000_000L)

        assertNotNull(timing)
        assertEquals(1_700_000_000L, timing!!.iatSeconds)
        assertEquals(1_700_003_600L, timing.expSeconds)
        assertEquals(3_600L, timing.ttlSeconds)
        assertEquals(2_600L, timing.remainingSeconds)
    }

    @Test
    fun `parseEndpointTokenTiming returns null safely for non-JWT tokens`() {
        assertNull(parseEndpointTokenTiming("test-token"))
        assertNull(parseEndpointTokenTiming("a.b"))
        assertNull(parseEndpointTokenTiming("a.not-json.c"))
    }

    @Test
    fun `extractCandidateType parses standard ICE candidate types without leaking IPs`() {
        assertEquals("host", extractCandidateType("candidate:1 1 udp 2122260223 192.168.1.5 54321 typ host"))
        assertEquals("srflx", extractCandidateType("candidate:2 1 udp 1686052607 198.51.100.1 40000 typ srflx raddr 10.0.0.2 rport 54321"))
        assertEquals("prflx", extractCandidateType("candidate:3 1 udp 1853824767 203.0.113.9 50000 typ prflx"))
        assertEquals("relay", extractCandidateType("candidate:4 1 udp 41885439 192.0.2.8 60000 typ relay"))
        assertEquals("unknown", extractCandidateType(null))
    }

    @Test
    fun `hasIceLite and extractIceUfrag inspect SDP attributes`() {
        val sdp = "v=0\r\no=- 12345 2 IN IP4 127.0.0.1\r\na=ice-lite\r\na=ice-ufrag:abcd1234\r\n"
        assertTrue(hasIceLite(sdp))
        assertEquals("abcd1234", extractIceUfrag(sdp))
        assertFalse(hasIceLite("v=0\r\na=ice-ufrag:xyz\r\n"))
    }

    @Test
    fun `compareSdpOffers reports structural diffs without leaking secrets or IPs`() {
        val oldSdp = """
            v=0
            o=- 11111 2 IN IP4 198.51.100.10
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=mid:0
            a=fingerprint:sha-256 AA:BB:CC
            a=ice-ufrag:secretUfrag1
        """.trimIndent()
        val newSdp = """
            v=0
            o=- 22222 2 IN IP4 198.51.100.20
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=mid:0
            a=fingerprint:sha-256 DD:EE:FF
            a=ice-ufrag:secretUfrag2
            a=ice-lite
        """.trimIndent()

        val summary = compareSdpOffers(PeerConnectionType.SUBSCRIBE, oldSdp, newSdp)
        assertTrue(summary.contains("mLinesSame=true"))
        assertTrue(summary.contains("midsSame=true"))
        assertTrue(summary.contains("originSessionIdSame=false"))
        assertTrue(summary.contains("fingerprintSame=false"))
        assertTrue(summary.contains("ufragSame=false"))
        assertTrue(summary.contains("iceLite=true"))
        assertFalse("must not leak IP", summary.contains("198.51.100"))
        assertFalse("must not leak ufrag", summary.contains("secretUfrag"))
        assertFalse("must not leak fingerprint", summary.contains("AA:BB:CC"))
    }
}
