package com.bandwidth.rtc.signaling

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import org.junit.Assert.assertFalse
import org.junit.Test

class OkHttpWebSocketTest {

    private val socket = mockk<WebSocket>(relaxed = true)
    private val client = mockk<OkHttpClient> {
        every { newWebSocket(any(), any()) } returns socket
    }
    private val listener = mockk<WebSocketEventListener>(relaxed = true)

    @Test
    fun `cancel drops the socket`() {
        val ws = OkHttpWebSocket(client)
        ws.connect("wss://example.com", listener)

        ws.cancel()

        verify(exactly = 1) { socket.cancel() }
    }

    @Test
    fun `cancel after close still drops the socket`() {
        val ws = OkHttpWebSocket(client)
        ws.connect("wss://example.com", listener)

        ws.close(1000, null)
        ws.cancel()

        verify(exactly = 1) { socket.close(1000, null) }
        verify(exactly = 1) { socket.cancel() }
    }

    @Test
    fun `send fails after cancel`() {
        every { socket.send(any<String>()) } returns true
        val ws = OkHttpWebSocket(client)
        ws.connect("wss://example.com", listener)

        ws.cancel()

        assertFalse(ws.send("hello"))
    }

    @Test
    fun `cancel before connect is a no-op`() {
        OkHttpWebSocket(client).cancel()

        verify(exactly = 0) { socket.cancel() }
    }

    @Test
    fun `createClient derives from shared base client with configured ping interval`() {
        val defaultClient = OkHttpWebSocket.createClient()
        val fastPingClient = OkHttpWebSocket.createClient(pingIntervalSeconds = 15L)

        org.junit.Assert.assertSame(OkHttpWebSocket.sharedBaseClient.dispatcher, defaultClient.dispatcher)
        org.junit.Assert.assertSame(OkHttpWebSocket.sharedBaseClient.connectionPool, defaultClient.connectionPool)
        org.junit.Assert.assertSame(OkHttpWebSocket.sharedBaseClient.dispatcher, fastPingClient.dispatcher)
        org.junit.Assert.assertEquals(5_000, defaultClient.connectTimeoutMillis)
        org.junit.Assert.assertEquals(60_000, defaultClient.pingIntervalMillis)
        org.junit.Assert.assertEquals(15_000, fastPingClient.pingIntervalMillis)
    }
}
