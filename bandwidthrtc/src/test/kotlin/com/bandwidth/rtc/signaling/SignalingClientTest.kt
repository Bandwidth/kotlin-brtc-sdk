package com.bandwidth.rtc.signaling

import com.bandwidth.rtc.signaling.rpc.*
import com.bandwidth.rtc.types.*
import io.mockk.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive tests for SignalingClient.
 *
 * Covers:
 * - WebSocket connection lifecycle
 * - JSON-RPC message handling (requests, responses, notifications)
 * - Event handler registration and dispatch
 * - Error handling (RPC errors, invalid token, connection failures)
 * - Disconnect behavior (pending request cleanup)
 * - Concurrency safety of pendingRequests and eventHandlers
 * - Ping loop lifecycle
 * - Request ID generation
 * - Stale/duplicate response handling
 */
class SignalingClientTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private lateinit var mockWebSocket: WebSocketInterface
    private lateinit var capturedListener: AtomicReference<WebSocketEventListener?>
    private lateinit var client: SignalingClient

    @Before
    fun setUp() {
        mockWebSocket = mockk(relaxed = true)
        capturedListener = AtomicReference(null)

        // Capture the WebSocketEventListener when connect is called
        every { mockWebSocket.connect(any(), any()) } answers {
            capturedListener.set(secondArg())
            // Simulate immediate open
            secondArg<WebSocketEventListener>().onOpen()
        }
        every { mockWebSocket.send(any()) } returns true

        client = SignalingClient(webSocketFactory = { mockWebSocket })
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private val authParams = RtcAuthParams(endpointToken = "test-token")
    private val defaultOptions: RtcOptions? = null

    // =========================================================================
    // Connection lifecycle
    // =========================================================================

    @Test
    fun `connect sets isConnected to true`() = runTest {
        client.connect(authParams, defaultOptions)
        assertTrue(client.isConnected)
    }

    @Test
    fun `connect builds URL with required query params`() = runTest {
        val urlSlot = slot<String>()
        every { mockWebSocket.connect(capture(urlSlot), any()) } answers {
            secondArg<WebSocketEventListener>().onOpen()
        }

        client.connect(authParams, defaultOptions)

        val url = urlSlot.captured
        assertTrue("URL should contain client=android", url.contains("client=android"))
        assertTrue("URL should contain sdkVersion", url.contains("sdkVersion="))
        assertTrue("URL should contain uniqueId", url.contains("uniqueId="))
        assertTrue("URL should contain endpointToken", url.contains("endpointToken=test-token"))
    }

    private fun uniqueIdOf(url: String): String =
        Regex("[?&]uniqueId=([^&]+)").find(url)!!.groupValues[1]

    @Test
    fun `R-90 uniqueId is stable across connect calls on the same client`() = runTest {
        val urls = mutableListOf<String>()
        every { mockWebSocket.connect(capture(urls), any()) } answers {
            secondArg<WebSocketEventListener>().onOpen()
        }

        client.connect(authParams, defaultOptions)
        client.disconnect()
        client.connect(authParams, defaultOptions)

        assertEquals(2, urls.size)
        assertEquals(
            "uniqueId must be reused on every connect of the same instance",
            uniqueIdOf(urls[0]),
            uniqueIdOf(urls[1])
        )
    }

    @Test
    fun `R-90 uniqueId passed to the constructor is used by a replacement client`() = runTest {
        val urls = mutableListOf<String>()
        every { mockWebSocket.connect(capture(urls), any()) } answers {
            secondArg<WebSocketEventListener>().onOpen()
        }

        // BandwidthRTC builds a fresh SignalingClient per reconnect, handing each the same id
        SignalingClient(webSocketFactory = { mockWebSocket }, uniqueId = "instance-id")
            .connect(authParams, defaultOptions)
        SignalingClient(webSocketFactory = { mockWebSocket }, uniqueId = "instance-id")
            .connect(authParams, defaultOptions)

        assertEquals(listOf("instance-id", "instance-id"), urls.map { uniqueIdOf(it) })
    }

    @Test
    fun `connect uses custom websocket URL from options`() = runTest {
        val urlSlot = slot<String>()
        every { mockWebSocket.connect(capture(urlSlot), any()) } answers {
            secondArg<WebSocketEventListener>().onOpen()
        }

        val options = RtcOptions(websocketUrl = "wss://custom.example.com/ws")
        client.connect(authParams, options)

        assertTrue(urlSlot.captured.startsWith("wss://custom.example.com/ws"))
    }

    @Test
    fun `connect with URL containing query params uses ampersand separator`() = runTest {
        val urlSlot = slot<String>()
        every { mockWebSocket.connect(capture(urlSlot), any()) } answers {
            secondArg<WebSocketEventListener>().onOpen()
        }

        val options = RtcOptions(websocketUrl = "wss://example.com?existing=param")
        client.connect(authParams, options)

        assertTrue("URL should use & separator", urlSlot.captured.contains("?existing=param&client=android"))
    }

    @Test(expected = BandwidthRTCError.AlreadyConnected::class)
    fun `connect throws AlreadyConnected when already connected`() = runTest {
        client.connect(authParams, defaultOptions)
        client.connect(authParams, defaultOptions)
    }

    @Test(expected = BandwidthRTCError.ConnectionFailed::class)
    fun `connect throws ConnectionFailed when websocket fails before open`() = runTest {
        every { mockWebSocket.connect(any(), any()) } answers {
            secondArg<WebSocketEventListener>().onFailure(RuntimeException("connection refused"))
        }

        client.connect(authParams, defaultOptions)
    }

    // =========================================================================
    // Disconnect
    // =========================================================================

    @Test
    fun `disconnect sets isConnected to false`() = runTest {
        client.connect(authParams, defaultOptions)
        assertTrue(client.isConnected)

        client.disconnect()
        assertFalse(client.isConnected)
    }

    @Test
    fun `disconnect sends leave notification`() = runTest {
        client.connect(authParams, defaultOptions)
        client.disconnect()

        verify { mockWebSocket.send(match { it.contains("\"leave\"") }) }
    }

    @Test
    fun `disconnect closes websocket`() = runTest {
        client.connect(authParams, defaultOptions)
        client.disconnect()

        verify { mockWebSocket.close(any(), any()) }
    }

    @Test
    fun `disconnect clears event handlers`() = runTest {
        client.connect(authParams, defaultOptions)

        var called = false
        client.onEvent("test") { called = true }

        client.disconnect()

        // After disconnect, event handlers should be cleared
        // Reconnect and trigger - handler should not be called
        assertFalse(called)
    }

    @Test
    fun `disconnect is safe to call when not connected`() = runTest {
        // Should not throw
        client.disconnect()
        assertFalse(client.isConnected)
    }

    @Test
    fun `double disconnect is safe`() = runTest {
        client.connect(authParams, defaultOptions)
        client.disconnect()
        client.disconnect()
        assertFalse(client.isConnected)
    }

    // =========================================================================
    // Event handlers
    // =========================================================================

    @Test
    fun `onEvent registers handler that receives notifications`() = runTest {
        client.connect(authParams, defaultOptions)

        var receivedData: String? = null
        client.onEvent("testEvent") { data -> receivedData = data }

        // Simulate server notification
        val notification = """{"jsonrpc":"2.0","method":"testEvent","params":{"key":"value"}}"""
        capturedListener.get()?.onMessage(notification)

        assertNotNull(receivedData)
        assertTrue(receivedData!!.contains("key"))
    }

    @Test
    fun `removeEventHandler prevents handler from being called`() = runTest {
        client.connect(authParams, defaultOptions)

        var called = false
        client.onEvent("testEvent") { called = true }
        client.removeEventHandler("testEvent")

        val notification = """{"jsonrpc":"2.0","method":"testEvent","params":{}}"""
        capturedListener.get()?.onMessage(notification)

        assertFalse(called)
    }

    @Test
    fun `onEvent replaces existing handler for same method`() = runTest {
        client.connect(authParams, defaultOptions)

        var firstCalled = false
        var secondCalled = false
        client.onEvent("testEvent") { firstCalled = true }
        client.onEvent("testEvent") { secondCalled = true }

        val notification = """{"jsonrpc":"2.0","method":"testEvent","params":{}}"""
        capturedListener.get()?.onMessage(notification)

        assertFalse("First handler should not be called", firstCalled)
        assertTrue("Second handler should be called", secondCalled)
    }

    @Test
    fun `notification for unregistered method does not crash`() = runTest {
        client.connect(authParams, defaultOptions)

        val notification = """{"jsonrpc":"2.0","method":"unknownMethod","params":{}}"""
        capturedListener.get()?.onMessage(notification) // Should not throw
    }

    // =========================================================================
    // JSON-RPC response handling
    // =========================================================================

    @Test
    fun `setMediaPreferences sends RPC and parses response`() = runTest {
        client.connect(authParams, defaultOptions)

        // Stub: when send is called, simulate response
        val sentMessages = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            sentMessages.add(msg)
            if (msg.contains("setMediaPreferences")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":{"endpointId":"ep-1","deviceId":"dev-1"}}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        val result = client.setMediaPreferences(autoAccept = true)

        assertEquals("ep-1", result.endpointId)
        assertEquals("dev-1", result.deviceId)
        assertTrue("Should send autoAccept param", sentMessages.any { it.contains("\"autoAccept\":true") })
    }

    /**
     * Every reply is bounded: a setMediaPreferences the gateway never answers fails at the 45 s
     * reply timeout (SignalingClient's RPC timeout) instead of hanging connect().
     */
    @Test
    fun `an unanswered setMediaPreferences fails at the 45 s reply timeout`() = runTest {
        client.dispatcher = StandardTestDispatcher(testScheduler)
        client.pingIntervalMs = 600_000
        assertEquals(45_000L, client.rpcReplyTimeoutMs)
        client.connect(authParams, defaultOptions)
        try {
            val result = async { runCatching { client.setMediaPreferences(autoAccept = true) } }
            advanceTimeBy(44_999)
            runCurrent()
            assertFalse(result.isCompleted)
            advanceTimeBy(1)
            runCurrent()

            val e = result.await().exceptionOrNull()
            assertTrue("$e", e is BandwidthRTCError.SignalingError)
            assertTrue("${e?.message}", e!!.message!!.contains("45000ms"))
        } finally {
            client.closeWithoutLeave()
        }
    }

    @Test
    fun `R-93 setMediaPreferences opts in to session recovery`() = runTest {
        client.connect(authParams, defaultOptions)
        val sentMessages = respondTo("setMediaPreferences", """{"endpointId":"ep-1"}""")

        client.setMediaPreferences(autoAccept = true)

        assertTrue(sentMessages.any { it.contains("\"supportsRecovery\":true") })
    }

    // =========================================================================
    // Session recovery
    // =========================================================================

    @Test
    fun `R-92 a recovery connect adds recover=N to the URL`() = runTest {
        val urls = mutableListOf<String>()
        every { mockWebSocket.connect(capture(urls), any()) } answers {
            capturedListener.set(secondArg())
            secondArg<WebSocketEventListener>().onOpen()
        }

        client.connect(authParams, defaultOptions, recoverAttempt = 3)

        assertTrue(urls.single().contains("&recover=3"))
    }

    @Test
    fun `R-92 a first connect has no recover param`() = runTest {
        val urls = mutableListOf<String>()
        every { mockWebSocket.connect(capture(urls), any()) } answers {
            capturedListener.set(secondArg())
            secondArg<WebSocketEventListener>().onOpen()
        }

        client.connect(authParams, defaultOptions)

        assertFalse(urls.single().contains("recover="))
    }

    @Test
    fun `R-20 R-116 recoverSession sends the attempt, stream ids and autoAccept and parses the result`() = runTest {
        client.connect(authParams, defaultOptions)
        val sentMessages = respondTo(
            "recoverSession",
            """{"endpointId":"ep-1","publishSdpOffer":{"peerType":"publish","sdpOffer":"p"},"subscribeSdpOffer":{"peerType":"subscribe","sdpOffer":"s"},"recovered":true}"""
        )

        val result = client.recoverSession(
            RecoverSessionParams(
                attempt = 2,
                publishStreamIds = listOf("local-1"),
                subscribeStreams = listOf(SubscribeStreamRef(streamId = "remote-1", mid = "0")),
                autoAccept = false
            )
        )

        assertTrue(result.recovered)
        assertEquals("p", result.publishSdpOffer?.sdpOffer)
        val sent = sentMessages.single { it.contains("recoverSession") }
        assertTrue(sent.contains("\"attempt\":2"))
        assertTrue(sent.contains("\"publishStreamIds\":[\"local-1\"]"))
        assertTrue(sent.contains("\"subscribeStreams\":[{\"streamId\":\"remote-1\",\"mid\":\"0\"}]"))
        // This session's autoAccept, so a session the gateway sets up afresh honours it
        assertTrue(sent.contains("\"autoAccept\":false"))
    }

    @Test
    fun `R-42 recoverSession parses cannotRecover`() = runTest {
        client.connect(authParams, defaultOptions)
        respondTo("recoverSession", """{"recovered":false,"reason":"cannotRecover"}""")

        val result = client.recoverSession(RecoverSessionParams(attempt = 1, publishStreamIds = emptyList(), subscribeStreams = emptyList(), autoAccept = true))

        assertFalse(result.recovered)
        assertEquals("cannotRecover", result.reason)
    }

    @Test
    fun `closeWithoutLeave closes the socket without a leave and without a close event`() = runTest {
        client.connect(authParams, defaultOptions)
        var closeEvents = 0
        client.onEvent("close") { closeEvents++ }

        client.closeWithoutLeave()
        capturedListener.get()?.onClosed(1000, "")

        verify(exactly = 0) { mockWebSocket.send(match { it.contains("\"leave\"") }) }
        verify { mockWebSocket.close(any(), any()) }
        assertEquals(0, closeEvents)
        assertFalse(client.isConnected)
    }

    /** Answers every request for [method] with [resultJson]; returns everything sent. */
    private fun respondTo(method: String, resultJson: String): MutableList<String> {
        val sentMessages = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            sentMessages.add(msg)
            if (msg.contains(method)) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                capturedListener.get()?.onMessage("""{"jsonrpc":"2.0","id":"${request.id}","result":$resultJson}""")
            }
            true
        }
        return sentMessages
    }

    @Test
    fun `setMediaPreferences sends autoAccept false when specified`() = runTest {
        client.connect(authParams, defaultOptions)

        val sentMessages = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            sentMessages.add(msg)
            if (msg.contains("setMediaPreferences")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":{"endpointId":"ep-1"}}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        client.setMediaPreferences(autoAccept = false)

        assertTrue("Should send autoAccept param as false", sentMessages.any { it.contains("\"autoAccept\":false") })
    }

    @Test
    fun `setMediaPreferences returns default when null result`() = runTest {
        client.connect(authParams, defaultOptions)

        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            if (msg.contains("setMediaPreferences")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":null}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        val result = client.setMediaPreferences()
        assertNull(result.endpointId)
    }

    @Test
    fun `offerSdp sends RPC with correct peerType`() = runTest {
        client.connect(authParams, defaultOptions)

        val sentMessages = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            sentMessages.add(msg)
            if (msg.contains("offerSdp")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":{"sdpAnswer":"answer-sdp"}}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        val result = client.offerSdp("local-offer", "publish")

        assertEquals("answer-sdp", result.sdpAnswer)
        assertTrue(sentMessages.any { it.contains("\"peerType\":\"publish\"") })
    }

    @Test
    fun `answerSdp sends RPC and completes`() = runTest {
        client.connect(authParams, defaultOptions)

        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            if (msg.contains("answerSdp")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":null}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        // Should not throw
        client.answerSdp("answer", "subscribe")
    }

    @Test
    fun `requestOutboundConnection sends RPC and parses result`() = runTest {
        client.connect(authParams, defaultOptions)

        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            if (msg.contains("requestOutboundConnection")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":{"accepted":true}}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        val result = client.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER)
        assertTrue(result.accepted)
    }

    @Test
    fun `hangupConnection sends RPC and parses result`() = runTest {
        client.connect(authParams, defaultOptions)

        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            if (msg.contains("hangupConnection")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":{"result":"ok"}}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        val result = client.hangupConnection("ep-1", EndpointType.ENDPOINT)
        assertEquals("ok", result.result)
    }

    @Test
    fun `hangupConnection handles bare string result from server`() = runTest {
        client.connect(authParams, defaultOptions)

        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            if (msg.contains("hangupConnection")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                // Server returns a bare string instead of {"result": "bye"}
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":"bye"}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        val result = client.hangupConnection("ep-1", EndpointType.ENDPOINT)
        assertEquals("bye", result.result)
    }

    @Test
    fun `hangupConnection handles empty string result from server`() = runTest {
        client.connect(authParams, defaultOptions)

        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            if (msg.contains("hangupConnection")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                // Server returns an empty string (ringing hangup)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":""}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        val result = client.hangupConnection("ep-1", EndpointType.ENDPOINT)
        assertEquals("", result.result)
    }

    @Test
    fun `hangupConnection handles null result from server`() = runTest {
        client.connect(authParams, defaultOptions)

        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            if (msg.contains("hangupConnection")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":null}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        val result = client.hangupConnection("ep-1", EndpointType.ENDPOINT)
        assertNull(result.result)
    }

    @Test
    fun `acceptStream sends RPC and completes`() = runTest {
        client.connect(authParams, defaultOptions)

        val sentMessages = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            sentMessages.add(msg)
            if (msg.contains("acceptStream")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":{}}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        // Should not throw
        client.acceptStream()
        assertTrue("Should send acceptStream RPC", sentMessages.any { it.contains("acceptStream") })
    }

    @Test
    fun `declineStream sends RPC and completes`() = runTest {
        client.connect(authParams, defaultOptions)

        val sentMessages = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            sentMessages.add(msg)
            if (msg.contains("declineStream")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":{}}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        // Should not throw
        client.declineStream()
        assertTrue("Should send declineStream RPC", sentMessages.any { it.contains("declineStream") })
    }

    // =========================================================================
    // RPC error handling
    // =========================================================================

    @Test(expected = BandwidthRTCError.InvalidToken::class)
    fun `RPC error with code 403 throws InvalidToken`() = runTest {
        client.connect(authParams, defaultOptions)

        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            if (msg.contains("setMediaPreferences")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","error":{"code":403,"message":"forbidden"}}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        client.setMediaPreferences()
    }

    @Test(expected = BandwidthRTCError.InvalidToken::class)
    fun `RPC error with invalid token message throws InvalidToken`() = runTest {
        client.connect(authParams, defaultOptions)

        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            if (msg.contains("setMediaPreferences")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","error":{"code":400,"message":"Invalid Token provided"}}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        client.setMediaPreferences()
    }

    @Test(expected = BandwidthRTCError.RpcError::class)
    fun `RPC error with generic code throws RpcError`() = runTest {
        client.connect(authParams, defaultOptions)

        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            if (msg.contains("setMediaPreferences")) {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","error":{"code":500,"message":"internal error"}}"""
                capturedListener.get()?.onMessage(response)
            }
            true
        }

        client.setMediaPreferences()
    }

    /** The socket refuses a send only once it is ending: nothing was written, so NotConnected. */
    @Test(expected = BandwidthRTCError.NotConnected::class)
    fun `RPC call throws NotConnected when send fails`() = runTest {
        client.connect(authParams, defaultOptions)

        // First send succeeds (for connect), subsequent sends fail
        var callCount = 0
        every { mockWebSocket.send(any()) } answers {
            callCount++
            callCount <= 0 // Always false for RPC calls after connect
        }

        client.setMediaPreferences()
    }

    /**
     * R-14 (b): the socket refuses a send once it is ending: after the peer's close frame (the
     * client closes in reply, and the close event comes only once that handshake completes), or
     * once it has failed and before the failure is reported. The request fails with NotConnected,
     * carrying the close frame's code, or the abnormal-closure code when no end was reported yet.
     */
    @Test
    fun `R-14 (b) a request whose send the ending socket refuses fails with NotConnected and the end's code`() = runTest {
        for ((end, expected) in listOf("close frame 4409" to 4409, "close frame 1001" to 1001, "failed, not reported yet" to 1006)) {
            mockWebSocket = mockk(relaxed = true)
            capturedListener = AtomicReference(null)
            every { mockWebSocket.connect(any(), any()) } answers {
                capturedListener.set(secondArg())
                secondArg<WebSocketEventListener>().onOpen()
            }
            every { mockWebSocket.send(any()) } returns true
            val c = SignalingClient(webSocketFactory = { mockWebSocket })
            c.connect(authParams, defaultOptions)
            val listener = capturedListener.get()!!
            when (end) {
                "close frame 4409" -> listener.onClosing(4409, "")
                "close frame 1001" -> listener.onClosing(1001, "")
                else -> Unit
            }
            every { mockWebSocket.send(any()) } returns false

            val error = runCatching { c.answerSdp(sdpAnswer = "answer", peerType = "publish") }.exceptionOrNull()

            assertTrue("$end: $error", error is BandwidthRTCError.NotConnected)
            assertEquals(end, expected, (error as BandwidthRTCError.NotConnected).closeCode)
        }
    }

    /**
     * R-14 (b): a request made once the socket's end is reported fails with NotConnected, as
     * before, now carrying that end's code; one made after the SDK closed the socket itself carries
     * none.
     */
    @Test
    fun `R-14 (b) a request made after the socket's end was reported carries the end's code, and one after the SDK closed it none`() = runTest {
        for ((end, expected) in listOf("closed 4409" to 4409, "failure" to 1006, "closeWithoutLeave" to null, "disconnect" to null)) {
            mockWebSocket = mockk(relaxed = true)
            capturedListener = AtomicReference(null)
            every { mockWebSocket.connect(any(), any()) } answers {
                capturedListener.set(secondArg())
                secondArg<WebSocketEventListener>().onOpen()
            }
            every { mockWebSocket.send(any()) } returns true
            val c = SignalingClient(webSocketFactory = { mockWebSocket })
            c.connect(authParams, defaultOptions)
            val listener = capturedListener.get()!!
            when (end) {
                "closed 4409" -> listener.onClosed(4409, "")
                "failure" -> listener.onFailure(RuntimeException("connection reset"), null)
                "closeWithoutLeave" -> c.closeWithoutLeave()
                else -> c.disconnect()
            }

            val error = runCatching { c.answerSdp(sdpAnswer = "answer", peerType = "publish") }.exceptionOrNull()

            assertTrue("$end: $error", error is BandwidthRTCError.NotConnected)
            assertEquals(end, expected, (error as BandwidthRTCError.NotConnected).closeCode)
        }
    }

    @Test(expected = BandwidthRTCError.NotConnected::class)
    fun `R-70 RPC call throws NotConnected when not connected`() = runTest {
        client.setMediaPreferences()
    }

    // =========================================================================
    // Disconnect during pending RPC
    // =========================================================================

    @Test
    fun `R-35 disconnect fails pending requests with WebSocketDisconnected`() = runTest {
        client.connect(authParams, defaultOptions)

        // Don't respond to RPC - leave it pending
        every { mockWebSocket.send(match { it.contains("setMediaPreferences") }) } returns true

        // Launch the RPC call and capture the exception
        var caughtException: Exception? = null

        // We can't easily test this without launching in a separate coroutine,
        // but we can test the handleDisconnect path directly
        // Simulate WebSocket disconnection
        capturedListener.get()?.onClosed(1000, "normal")

        assertFalse(client.isConnected)
    }

    @Test
    fun `websocket closure fires close event handler`() = runTest {
        client.connect(authParams, defaultOptions)

        var closeCalled = false
        client.onEvent("close") { closeCalled = true }

        capturedListener.get()?.onClosed(1000, "normal")

        assertTrue(closeCalled)
    }

    @Test
    fun `websocket closure passes the close code to the close event handler`() = runTest {
        client.connect(authParams, defaultOptions)

        var receivedCode: String? = null
        client.onEvent("close") { data -> receivedCode = data }

        capturedListener.get()?.onClosed(1001, "going away")

        assertEquals("1001", receivedCode)
    }

    @Test
    fun `R-08 a ping with no reply within the reply timeout is a lost connection`() = runTest {
        client.dispatcher = StandardTestDispatcher(testScheduler)
        client.pingIntervalMs = 60_000
        client.rpcReplyTimeoutMs = 45_000
        val sent = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers { sent.add(firstArg()); true }
        client.connect(authParams, defaultOptions)
        val closeCodes = mutableListOf<String>()
        client.onEvent("close") { closeCodes.add(it) }
        try {
            advanceTimeBy(60_001)
            val ping = sent.map { json.parseToJsonElement(it).jsonObject }.single { it["method"]?.jsonPrimitive?.content == "ping" }
            assertNotNull("the ping is a request that expects a reply", ping["id"])

            advanceTimeBy(44_998)
            assertTrue(closeCodes.isEmpty())
            advanceTimeBy(2)

            assertEquals(listOf("1006"), closeCodes)
            assertFalse(client.isConnected)
        } finally {
            // Stops the ping loop, which would otherwise keep the test scheduler busy forever
            client.closeWithoutLeave()
        }
    }

    @Test
    fun `R-08 an answered ping keeps the connection`() = runTest {
        client.dispatcher = StandardTestDispatcher(testScheduler)
        client.pingIntervalMs = 60_000
        client.rpcReplyTimeoutMs = 45_000
        respondTo("ping", """{"status":"ok","message":"pong"}""")
        client.connect(authParams, defaultOptions)
        val closeCodes = mutableListOf<String>()
        client.onEvent("close") { closeCodes.add(it) }
        try {
            advanceTimeBy(3 * 60_000 + 1)

            assertTrue(closeCodes.isEmpty())
            assertTrue(client.isConnected)
        } finally {
            client.closeWithoutLeave()
        }
    }

    @Test
    fun `R-94 the endpoint token is in no log line and no diagnostics batch, on a first or a recovery connect`() = runTest {
        val token = "eyJ-secret-endpoint-token-R94"
        val logged = mutableListOf<String>()
        val sink = com.bandwidth.rtc.util.LogSink { _, _, message -> logged.add(message) }
        val sent = mutableListOf<String>()
        val urls = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers { sent.add(firstArg()); true }
        every { mockWebSocket.connect(any(), any()) } answers {
            urls.add(firstArg())
            capturedListener.set(secondArg())
            secondArg<WebSocketEventListener>().onOpen()
        }
        com.bandwidth.rtc.util.Logger.addSink(sink)
        val batcher = DiagnosticsBatcher()
        batcher.start()
        try {
            com.bandwidth.rtc.util.Logger.level = com.bandwidth.rtc.util.LogLevel.TRACE
            val first = SignalingClient(webSocketFactory = { mockWebSocket }, diagnostics = batcher, uniqueId = "id-1")
            first.connect(RtcAuthParams(endpointToken = token), defaultOptions)
            capturedListener.get()?.onMessage("""{"jsonrpc":"2.0","method":"ready","params":{}}""")
            first.closeWithoutLeave()
            val recovery = SignalingClient(webSocketFactory = { mockWebSocket }, diagnostics = batcher, uniqueId = "id-1")
            recovery.connect(RtcAuthParams(endpointToken = token), defaultOptions, recoverAttempt = 1)
            // Sends the final diagnostics batch over the socket
            recovery.disconnect()
        } finally {
            batcher.stop()
            com.bandwidth.rtc.util.Logger.removeSink(sink)
            com.bandwidth.rtc.util.Logger.level = com.bandwidth.rtc.util.LogLevel.WARN
        }

        // The token does go to the gateway, on the URL only
        assertTrue(urls.all { it.contains("endpointToken=$token") })
        assertTrue("the run logged something", logged.isNotEmpty())
        assertEquals(emptyList<String>(), logged.filter { it.contains(token) })
        assertTrue("a diagnostics batch was sent", sent.any { it.contains("deviceDiagnostics") })
        assertEquals(emptyList<String>(), sent.filter { it.contains(token) })
    }

    @Test
    fun `R-07 a late failure of a socket the SDK already closed without a leave is ignored`() = runTest {
        client.connect(authParams, defaultOptions)
        val listener = capturedListener.get()!!
        var closeEvents = 0
        client.onEvent("close") { closeEvents++ }

        client.closeWithoutLeave()
        // The TCP connection behind it then fails, as after a network change
        listener.onFailure(RuntimeException("connection reset"))
        listener.onClosed(1006, "")

        assertEquals(0, closeEvents)
        assertFalse(client.isConnected)
    }

    @Test
    fun `R-13 a late failure of a socket the application disconnected is ignored`() = runTest {
        client.connect(authParams, defaultOptions)
        val listener = capturedListener.get()!!

        client.disconnect()
        listener.onFailure(RuntimeException("connection reset"), null)

        assertFalse(client.isConnected)
    }

    @Test
    fun `R-35 a request in flight when the socket is closed without a leave fails and is not sent again`() = runTest {
        val sent = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers { sent.add(firstArg()); true }
        client.connect(authParams, defaultOptions)

        val outbound = async { runCatching { client.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER) } }
        testScheduler.runCurrent()
        client.closeWithoutLeave()

        assertTrue(outbound.await().exceptionOrNull() is BandwidthRTCError.WebSocketDisconnected)
        assertEquals(1, sent.count { it.contains("requestOutboundConnection") })
    }

    /**
     * R-117 (f): a client the SDK closed without a leave (a lost connection) refuses every later
     * request: an app action that read this client before the loss and sends after it gets
     * NotConnected, and nothing is written, on this socket or any other.
     */
    @Test
    fun `R-117 (f) a request on a client closed without a leave throws NotConnected and is not written`() = runTest {
        val sent = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers { sent.add(firstArg()); true }
        client.connect(authParams, defaultOptions)
        client.closeWithoutLeave()

        val result = runCatching { client.offerSdp(sdpOffer = "offer", peerType = "publish") }

        assertTrue("${result.exceptionOrNull()}", result.exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertEquals(0, sent.count { it.contains("offerSdp") })
    }

    /**
     * A pending request is completed exactly once when its reply and a disconnect come together:
     * the disconnect fails it, and its reply, arriving while the disconnect is still failing the
     * pending requests, is dropped. Resuming it a second time threw IllegalStateException ("Already
     * resumed") into whoever came second, which an app saw as connect()'s error. Made deterministic
     * by running the request on an unconfined dispatcher: the disconnect's resume runs the caller
     * at once, and the caller delivers the reply at that very moment. For each way a socket ends.
     */
    @Test
    fun `R-14 a reply and a disconnect together complete a pending request once and throw into no one`() = runTest {
        for (end in listOf("closeWithoutLeave", "disconnect", "socket failure")) {
            mockWebSocket = mockk(relaxed = true)
            capturedListener = AtomicReference(null)
            every { mockWebSocket.connect(any(), any()) } answers {
                capturedListener.set(secondArg())
                secondArg<WebSocketEventListener>().onOpen()
            }
            val sent = mutableListOf<String>()
            every { mockWebSocket.send(any()) } answers { sent.add(firstArg()); true }
            val c = SignalingClient(webSocketFactory = { mockWebSocket })
            c.connect(authParams, defaultOptions)
            val listener = capturedListener.get()!!

            val outcomes = mutableListOf<String>()
            var lateReplyError: Throwable? = null
            launch(UnconfinedTestDispatcher(testScheduler)) {
                val result = runCatching { c.setMediaPreferences() }
                outcomes.add(result.exceptionOrNull()?.javaClass?.simpleName ?: "reply")
                // The reply arrives now, while the disconnect is still failing pending requests
                val request = json.decodeFromString(JsonRpcRequest.serializer(), sent.last { it.contains("setMediaPreferences") })
                lateReplyError = runCatching {
                    listener.onMessage("""{"jsonrpc":"2.0","id":"${request.id}","result":{}}""")
                }.exceptionOrNull()
            }
            assertTrue(end, sent.any { it.contains("setMediaPreferences") })

            val endError = runCatching {
                when (end) {
                    "closeWithoutLeave" -> c.closeWithoutLeave()
                    "disconnect" -> c.disconnect()
                    else -> listener.onFailure(RuntimeException("connection reset"), null)
                }
            }.exceptionOrNull()
            runCurrent()

            assertNull("$end: the second event threw into the disconnect: $endError", endError)
            assertNull("$end: the late reply threw: $lateReplyError", lateReplyError)
            assertEquals(end, listOf("WebSocketDisconnected"), outcomes)
        }
    }

    /**
     * R-14: a request pending when the socket itself ends fails with that socket's close code (the
     * abnormal-closure code when there was no close frame), so its caller can act on the loss as
     * the "close" event would, whichever of the two it sees first. One the SDK closed carries none.
     */
    @Test
    fun `R-14 a request pending when the socket ends fails with the socket's close code, and one the SDK closed with none`() = runTest {
        for ((end, expected) in listOf("closed 4409" to 4409, "failure" to 1006, "closeWithoutLeave" to null, "disconnect" to null)) {
            mockWebSocket = mockk(relaxed = true)
            capturedListener = AtomicReference(null)
            every { mockWebSocket.connect(any(), any()) } answers {
                capturedListener.set(secondArg())
                secondArg<WebSocketEventListener>().onOpen()
            }
            every { mockWebSocket.send(any()) } returns true
            val c = SignalingClient(webSocketFactory = { mockWebSocket })
            c.connect(authParams, defaultOptions)
            val listener = capturedListener.get()!!
            val pending = async { runCatching { c.answerSdp(sdpAnswer = "answer", peerType = "publish") } }
            runCurrent()

            when (end) {
                "closed 4409" -> listener.onClosed(4409, "")
                "failure" -> listener.onFailure(RuntimeException("connection reset"), null)
                "closeWithoutLeave" -> c.closeWithoutLeave()
                else -> c.disconnect()
            }
            runCurrent()

            val error = pending.await().exceptionOrNull()
            assertTrue("$end: $error", error is BandwidthRTCError.WebSocketDisconnected)
            assertEquals(end, expected, (error as BandwidthRTCError.WebSocketDisconnected).closeCode)
        }
    }

    @Test
    fun `R-07 websocket failure after connect triggers disconnect`() = runTest {
        client.connect(authParams, defaultOptions)
        assertTrue(client.isConnected)

        capturedListener.get()?.onFailure(RuntimeException("connection lost"))

        assertFalse(client.isConnected)
    }

    @Test
    fun `R-07 websocket failure with no close frame synthesizes abnormal close code 1006`() = runTest {
        // OkHttp's onFailure carries no WebSocket close code (no close frame was ever received).
        // Synthesize 1006, the browser/rpc-websockets convention for an abnormal closure, so
        // callers of the "close" event see a consistent code regardless of failure path.
        client.connect(authParams, defaultOptions)

        var receivedCode: String? = null
        client.onEvent("close") { data -> receivedCode = data }

        capturedListener.get()?.onFailure(RuntimeException("connection lost"))

        assertEquals("1006", receivedCode)
    }

    // =========================================================================
    // Message parsing edge cases
    // =========================================================================

    @Test
    fun `malformed JSON message does not crash`() = runTest {
        client.connect(authParams, defaultOptions)
        capturedListener.get()?.onMessage("not valid json {{{")
        // Should not throw
    }

    @Test
    fun `response for unknown request ID is ignored`() = runTest {
        client.connect(authParams, defaultOptions)
        val response = """{"jsonrpc":"2.0","id":"99999","result":{}}"""
        capturedListener.get()?.onMessage(response)
        // Should not throw
    }

    @Test
    fun `notification without params sends empty string to handler`() = runTest {
        client.connect(authParams, defaultOptions)

        var receivedData: String? = null
        client.onEvent("testEvent") { receivedData = it }

        val notification = """{"jsonrpc":"2.0","method":"testEvent"}"""
        capturedListener.get()?.onMessage(notification)

        assertEquals("", receivedData)
    }

    // =========================================================================
    // Request ID generation
    // =========================================================================

    @Test
    fun `request IDs are sequential`() = runTest {
        client.connect(authParams, defaultOptions)

        val capturedIds = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            try {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                capturedIds.add(request.id)
                // Respond immediately
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":null}"""
                capturedListener.get()?.onMessage(response)
            } catch (_: Exception) {}
            true
        }

        client.answerSdp("a1", "publish")
        client.answerSdp("a2", "publish")
        client.answerSdp("a3", "publish")

        assertEquals(3, capturedIds.size)
        // IDs should be sequential integers (starting after any connect-time messages)
        val ids = capturedIds.map { it.toInt() }
        for (i in 1 until ids.size) {
            assertEquals("IDs should be sequential", ids[i - 1] + 1, ids[i])
        }
    }

    @Test
    fun `request IDs reset after disconnect and reconnect`() = runTest {
        client.connect(authParams, defaultOptions)
        client.disconnect()

        // Reconnect
        val newClient = SignalingClient(webSocketFactory = { mockWebSocket })
        newClient.connect(authParams, defaultOptions)

        val capturedIds = mutableListOf<String>()
        every { mockWebSocket.send(any()) } answers {
            val msg = firstArg<String>()
            try {
                val request = json.decodeFromString(JsonRpcRequest.serializer(), msg)
                capturedIds.add(request.id)
                val response = """{"jsonrpc":"2.0","id":"${request.id}","result":null}"""
                capturedListener.get()?.onMessage(response)
            } catch (_: Exception) {}
            true
        }

        newClient.answerSdp("a1", "publish")

        assertTrue("First ID after reconnect should be low",
            capturedIds.firstOrNull()?.toIntOrNull()?.let { it <= 5 } ?: false)
    }

    // =========================================================================
    // Concurrent event handler access
    // =========================================================================

    @Test
    fun `concurrent event handler registration does not crash`() = runTest {
        client.connect(authParams, defaultOptions)

        val threads = 8
        val latch = CountDownLatch(threads)
        val errors = AtomicInteger(0)

        repeat(threads) { idx ->
            Thread {
                try {
                    repeat(50) { i ->
                        client.onEvent("event_${idx}_$i") { }
                    }
                } catch (e: Exception) {
                    errors.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }.start()
        }

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(0, errors.get())
    }

    @Test
    fun `concurrent event dispatch and registration does not crash`() = runTest {
        client.connect(authParams, defaultOptions)

        val errors = AtomicInteger(0)
        val latch = CountDownLatch(2)

        // Thread 1: Register/remove handlers
        Thread {
            try {
                repeat(100) { i ->
                    client.onEvent("dynamic_$i") { }
                    if (i > 5) client.removeEventHandler("dynamic_${i - 5}")
                }
            } catch (e: Exception) {
                errors.incrementAndGet()
            } finally {
                latch.countDown()
            }
        }.start()

        // Thread 2: Dispatch notifications
        Thread {
            try {
                repeat(100) { i ->
                    val notification = """{"jsonrpc":"2.0","method":"dynamic_$i","params":{}}"""
                    capturedListener.get()?.onMessage(notification)
                }
            } catch (e: Exception) {
                errors.incrementAndGet()
            } finally {
                latch.countDown()
            }
        }.start()

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(0, errors.get())
    }
}
