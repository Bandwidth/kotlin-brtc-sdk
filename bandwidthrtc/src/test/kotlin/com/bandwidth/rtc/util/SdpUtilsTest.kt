package com.bandwidth.rtc.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SdpUtilsTest {

    @Test
    fun `decodeBase64Url decodes padded and unpadded URL-safe payloads`() {
        val decoded = decodeBase64Url("eyJpYXQiOjE3MDAwMDAwMDAsImV4cCI6MTcwMDAwMzYwMH0")
        assertEquals("""{"iat":1700000000,"exp":1700003600}""", decoded?.toString(Charsets.UTF_8))

        val withUrlChars = decodeBase64Url("Pz8_---_")
        assertTrue(withUrlChars != null && withUrlChars.isNotEmpty())
        assertNull(decodeBase64Url("not*valid!base64"))
    }

    @Test
    fun `parseEndpointTokenTiming extracts iat, exp, ttl, and remaining without touching raw token`() {
        val token = "eyJhbGciOiJIUzI1NiJ9.eyJpYXQiOjE3MDAwMDAwMDAsImV4cCI6MTcwMDAwMzYwMH0.sig"
        val timing = parseEndpointTokenTiming(token, nowMs = 1_700_001_000_000L)

        assertEquals(1_700_000_000L, timing?.iatSeconds)
        assertEquals(1_700_003_600L, timing?.expSeconds)
        assertEquals(3_600L, timing?.ttlSeconds)
        assertEquals(2_600L, timing?.remainingSeconds)
    }

    @Test
    fun `parseEndpointTokenTiming safely returns null for non-JWT tokens`() {
        assertNull(parseEndpointTokenTiming("test-token"))
        assertNull(parseEndpointTokenTiming("a.not-json.c"))
        assertNull(parseEndpointTokenTiming("eyJ9.e30.sig"))
    }

    @Test
    fun `extractCandidateType parses candidate typ token without exposing IPs`() {
        assertEquals(
            "host",
            extractCandidateType("candidate:1 1 udp 2122260223 192.168.1.10 51234 typ host generation 0")
        )
        assertEquals(
            "srflx",
            extractCandidateType("candidate:2 1 udp 1686052607 203.0.113.5 40000 typ srflx raddr 10.0.0.2 rport 51234")
        )
        assertEquals("unknown", extractCandidateType("candidate without typ"))
        assertEquals("unknown", extractCandidateType(null))
    }

    @Test
    fun `hasIceLite detects ice-lite attribute`() {
        assertTrue(hasIceLite("v=0\r\na=ice-lite\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"))
        assertFalse(hasIceLite("v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"))
        assertFalse(hasIceLite(null))
    }

    @Test
    fun `extractIceUfrag returns first ice-ufrag value`() {
        assertEquals("ufrag1", extractIceUfrag("v=0\r\na=ice-ufrag:ufrag1\r\na=ice-pwd:secret\r\n"))
        assertNull(extractIceUfrag("v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"))
        assertNull(extractIceUfrag(null))
    }
}
