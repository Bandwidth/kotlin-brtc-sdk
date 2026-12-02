package com.bandwidth.rtc.signaling

import com.bandwidth.rtc.types.BandwidthRTCError
import com.bandwidth.rtc.types.ResilienceOptions
import com.bandwidth.rtc.types.RtcAuthParams
import com.bandwidth.rtc.types.RtcOptions
import com.bandwidth.rtc.util.LogSink
import com.bandwidth.rtc.util.Logger
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class SignalingClientAbortAndCallTest {

    private val authParams = RtcAuthParams(endpointToken = "test-token")
    private val json = Json { ignoreUnknownKeys = true }

    private class FakeSocket {
        val ws: WebSocketInterface = mockk(relaxed = true)
        var listener: WebSocketEventListener? = null
        val sent = CopyOnWriteArrayList<String>()

        init {
            every { ws.connect(any(), any()) } answers {
                listener = secondArg()
                listener?.onOpen()
            }
            every { ws.send(any()) } answers {
                sent.add(firstArg())
                true
            }
        }
    }

    @Test
    fun `abort with null close code sends no leave, suppresses close event, and cancels socket`() = runTest {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws })
        var closeCount = 0

        client.connect(authParams, null)
        client.onEvent("close") { closeCount++ }

        client.abort(emitCloseCode = null)

        assertFalse(client.isConnected)
        assertEquals(0, closeCount)
        assertTrue(socket.sent.none { it.contains("\"leave\"") })
        verify(exactly = 1) { socket.ws.cancel() }
        verify(exactly = 0) { socket.ws.close(any(), any()) }
    }

    @Test
    fun `abort with non-null close code emits that code when connected`() = runTest {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws })
        var closeCode: String? = null

        client.connect(authParams, null)
        client.onEvent("close") { closeCode = it }

        client.abort(emitCloseCode = 1006)

        assertEquals("1006", closeCode)
    }

    @Test
    fun `late onFailure after abort is ignored`() = runTest {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws })
        var closeCount = 0

        client.connect(authParams, null)
        client.onEvent("close") { closeCount++ }
        client.abort(emitCloseCode = null)

        socket.listener?.onFailure(RuntimeException("cancelled"))

        assertEquals(0, closeCount)
    }

    @Test
    fun `abort fails pending requests exactly once even if a late response or failure arrives`() = runTest {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws })
        client.connect(authParams, null)

        val deferred = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { client.setMediaPreferences() }
        }
        client.abort(emitCloseCode = null)
        runCurrent()

        // Late response and late failure must not throw Already resumed
        socket.listener?.onMessage("""{"jsonrpc":"2.0","id":"1","result":{}}""")
        socket.listener?.onFailure(RuntimeException("late"))

        val err = deferred.await().exceptionOrNull()
        assertTrue("expected WebSocketDisconnected, got $err", err is BandwidthRTCError.WebSocketDisconnected)
    }

    @Test
    fun `call timeout throws SignalingError and ignores late response`() = runTest {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws })
        client.connect(authParams, null)

        val deferred = async { runCatching { client.pingRpc(timeoutMs = 5_000L) } }
        advanceTimeBy(4_999L)
        runCurrent()
        assertFalse(deferred.isCompleted)

        advanceTimeBy(2L)
        runCurrent()
        val err = deferred.await().exceptionOrNull()
        assertTrue("expected SignalingError, got $err", err is BandwidthRTCError.SignalingError)

        // Late response for the timed-out request must be safely ignored
        socket.listener?.onMessage("""{"jsonrpc":"2.0","id":"1","result":{}}""")
    }

    @Test
    fun `pingRpc succeeds when gateway replies before timeout`() = runTest {
        val socket = FakeSocket()
        every { socket.ws.send(any()) } answers {
            val msg = firstArg<String>()
            socket.sent.add(msg)
            if (msg.contains("\"method\":\"ping\"")) {
                val id = Regex("\"id\":\"([^\"]+)\"").find(msg)!!.groupValues[1]
                socket.listener?.onMessage("""{"jsonrpc":"2.0","id":"$id","result":{}}""")
            }
            true
        }
        val client = SignalingClient(webSocketFactory = { socket.ws })
        client.connect(authParams, null)

        client.pingRpc(timeoutMs = 5_000L)
        assertTrue(socket.sent.any { it.contains("\"method\":\"ping\"") })
    }

    @Test
    fun `send failure racing handleDisconnect does not double-resume`() = runTest {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws })
        client.connect(authParams, null)

        // Simulate disconnect firing synchronously inside ws.send() before send() returns false
        every { socket.ws.send(any()) } answers {
            socket.listener?.onFailure(RuntimeException("broken pipe"))
            false
        }

        val err = runCatching { client.call("ping", JsonObject(emptyMap()), timeoutMs = 5_000L) }.exceptionOrNull()
        assertTrue("expected WebSocketDisconnected or SignalingError, got $err", err is BandwidthRTCError)
    }

    @Test
    fun `cancelling an in-flight call cleans up pending request`() = runTest {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws })
        client.connect(authParams, null)

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            client.call("setMediaPreferences", JsonObject(emptyMap()), timeoutMs = 10_000L)
        }
        job.cancel()
        runCurrent()

        // Late response after cancellation must not throw
        socket.listener?.onMessage("""{"jsonrpc":"2.0","id":"1","result":{}}""")
    }

    @Test
    fun `onClosed logs raw close code even after disconnect cleared webSocket`() = runTest {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws })
        val logs = CopyOnWriteArrayList<String>()
        val sink = LogSink { _, _, msg -> logs.add(msg) }
        Logger.addSink(sink)
        try {
            client.connect(authParams, null)
            client.disconnect()
            // Server close-frame ack arrives after disconnect() nulled webSocket
            socket.listener?.onClosed(1000, "bye")

            assertTrue(
                "expected raw close code 1000 in logs, got: $logs",
                logs.any { it.contains("WebSocket closed: code=1000") }
            )
        } finally {
            Logger.removeSink(sink)
        }
    }

    @Test
    fun `setMediaPreferences defaults to 15s timeout and throws SignalingError`() = runTest {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws })
        client.connect(authParams, null)

        val deferred = async { runCatching { client.setMediaPreferences() } }
        advanceTimeBy(SDP_CALL_TIMEOUT_MS - 1)
        runCurrent()
        assertFalse(deferred.isCompleted)

        advanceTimeBy(2)
        runCurrent()
        val err = deferred.await().exceptionOrNull()
        assertTrue("expected SignalingError, got $err", err is BandwidthRTCError.SignalingError)
    }

    @Test
    fun `requestOutboundConnection defaults to 45s timeout and throws SignalingError`() = runTest {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws })
        client.connect(authParams, null)

        val deferred = async {
            runCatching {
                client.requestOutboundConnection("+15551234567", com.bandwidth.rtc.types.EndpointType.PHONE_NUMBER)
            }
        }
        advanceTimeBy(DEFAULT_CALL_TIMEOUT_MS - 1)
        runCurrent()
        assertFalse(deferred.isCompleted)

        advanceTimeBy(2)
        runCurrent()
        val err = deferred.await().exceptionOrNull()
        assertTrue("expected SignalingError, got $err", err is BandwidthRTCError.SignalingError)
    }

    @Test
    fun `handleMessage redacts raw SDP and unknown message payloads from logs`() = runTest {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws })
        val logs = CopyOnWriteArrayList<String>()
        val sink = LogSink { _, _, msg -> logs.add(msg) }
        Logger.addSink(sink)
        try {
            client.connect(authParams, null)
            val secretIcePwd = "SECRET_ICE_PASSWORD_DO_NOT_LOG"
            val secretUnknown = "SECRET_UNKNOWN_PAYLOAD_DO_NOT_LOG"

            socket.listener?.onMessage(
                """{"jsonrpc":"2.0","method":"sdpOffer","params":{"sdpOffer":"a=ice-pwd:$secretIcePwd"}}"""
            )
            socket.listener?.onMessage(
                """{"jsonrpc":"2.0","unexpected":"$secretUnknown"}"""
            )
            socket.listener?.onMessage("not-json-$secretUnknown")

            assertTrue(
                "raw SDP/secrets must not appear in Logger output, got: $logs",
                logs.none { it.contains(secretIcePwd) || it.contains(secretUnknown) }
            )
            assertTrue(
                "expected notification method in logs, got: $logs",
                logs.any { it.contains("method=sdpOffer") }
            )
            assertTrue(
                "expected unknown message type warning with length, got: $logs",
                logs.any { it.contains("unknown JSON-RPC message type (length=") }
            )
        } finally {
            Logger.removeSink(sink)
        }
    }

    @Test
    fun `resilient ping RPC loop aborts stale socket with 1006 when ping times out`() = runBlocking {
        val socket = FakeSocket()
        val client = SignalingClient(webSocketFactory = { socket.ws }).apply {
            pingIntervalMsOverride = 30L
            pingRpcTimeoutMsOverride = 50L
        }
        val closedCode = CompletableDeferred<String>()
        client.onEvent("close") { code -> closedCode.complete(code) }

        val options = RtcOptions(
            resilience = ResilienceOptions(enabled = true, reconnectOnSignalingLoss = true)
        )
        client.connect(authParams, options)

        // Never reply to ping RPC -> should time out and abort socket emitting close 1006.
        val code = withTimeout(2_000L) { closedCode.await() }
        assertEquals("1006", code)
        assertFalse(client.isConnected)
        assertTrue(
            "expected ping RPC request to be sent, got ${socket.sent}",
            socket.sent.any { it.contains("\"method\":\"ping\"") && it.contains("\"id\":\"") }
        )
        verify(atLeast = 1) { socket.ws.cancel() }
    }

    @Test
    fun `resilient ping RPC loop keeps socket connected when server replies to pings`() = runBlocking {
        val socket = FakeSocket()
        val pingCount = java.util.concurrent.atomic.AtomicInteger(0)
        val twoPingsAnswered = CompletableDeferred<Unit>()
        every { socket.ws.send(any()) } answers {
            val msg = firstArg<String>()
            socket.sent.add(msg)
            if (msg.contains("\"method\":\"ping\"")) {
                val id = Regex("\"id\":\"([^\"]+)\"").find(msg)?.groupValues?.get(1)
                if (id != null) {
                    socket.listener?.onMessage("""{"jsonrpc":"2.0","id":"$id","result":{"status":"ok"}}""")
                    if (pingCount.incrementAndGet() >= 2) {
                        twoPingsAnswered.complete(Unit)
                    }
                }
            }
            true
        }

        val client = SignalingClient(webSocketFactory = { socket.ws }).apply {
            pingIntervalMsOverride = 25L
            pingRpcTimeoutMsOverride = 200L
        }
        var closed = false
        client.onEvent("close") { closed = true }

        val options = RtcOptions(
            resilience = ResilienceOptions(enabled = true, reconnectOnSignalingLoss = true)
        )
        client.connect(authParams, options)

        withTimeout(2_000L) { twoPingsAnswered.await() }
        assertTrue(client.isConnected)
        assertFalse(closed)

        client.abort(emitCloseCode = null)
    }
}
