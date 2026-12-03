package com.bandwidth.rtc.signaling

import com.bandwidth.rtc.types.BandwidthRTCError
import com.bandwidth.rtc.types.RtcAuthParams
import com.bandwidth.rtc.util.Logger
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** connect() handshake state: timeout, cancellation, stale sockets and reuse of one client. */
class SignalingClientHandshakeTest {

    private val authParams = RtcAuthParams(endpointToken = "test-token")

    private class FakeSocket(private val openOnConnect: Boolean = true) {
        val ws: WebSocketInterface = mockk(relaxed = true)
        var listener: WebSocketEventListener? = null
        val sent = CopyOnWriteArrayList<String>()

        init {
            every { ws.connect(any(), any()) } answers {
                listener = secondArg()
                if (openOnConnect) listener?.onOpen()
            }
            every { ws.send(any()) } answers { sent.add(firstArg()); true }
        }
    }

    private fun clientFor(vararg sockets: FakeSocket, diagnostics: DiagnosticsBatcher? = null): SignalingClient {
        val queue = ArrayDeque(sockets.toList())
        return SignalingClient(webSocketFactory = { queue.removeFirst().ws }, diagnostics = diagnostics)
    }

    @Test
    fun `connect times out when the handshake never completes`() = runTest {
        val socket = FakeSocket(openOnConnect = false)
        val client = clientFor(socket)

        val result = async { runCatching { client.connect(authParams, null) } }
        advanceTimeBy(9_999)
        runCurrent()
        assertFalse("must still be waiting before the timeout", result.isCompleted)
        advanceTimeBy(2)
        runCurrent()

        val error = result.await().exceptionOrNull()
        assertTrue("got $error", error is BandwidthRTCError.ConnectionFailed)
        assertFalse(client.isConnected)
        verify { socket.ws.cancel() }
    }

    @Test
    fun `a client can connect again after a handshake timeout`() = runTest {
        val stuck = FakeSocket(openOnConnect = false)
        val good = FakeSocket()
        val client = clientFor(stuck, good)

        val first = async { runCatching { client.connect(authParams, null) } }
        advanceTimeBy(10_001)
        runCurrent()
        assertTrue(first.await().isFailure)

        client.connect(authParams, null)

        assertTrue(client.isConnected)
    }

    @Test
    fun `cancelling connect drops the socket and resets the client`() = runTest {
        val stuck = FakeSocket(openOnConnect = false)
        val good = FakeSocket()
        val client = clientFor(stuck, good)

        val job = launch(start = CoroutineStart.UNDISPATCHED) { client.connect(authParams, null) }
        job.cancel()
        runCurrent()

        verify { stuck.ws.cancel() }
        assertFalse(client.isConnected)
        client.connect(authParams, null)
        assertTrue(client.isConnected)
    }

    @Test
    fun `an onOpen arriving after the timeout does not connect the client`() = runTest {
        val socket = FakeSocket(openOnConnect = false)
        val client = clientFor(socket)

        val result = async { runCatching { client.connect(authParams, null) } }
        advanceTimeBy(10_001)
        runCurrent()
        assertTrue(result.await().isFailure)

        socket.listener?.onOpen()

        assertFalse(client.isConnected)
    }

    @Test
    fun `a second connect while one is in flight is rejected`() = runTest {
        val stuck = FakeSocket(openOnConnect = false)
        val client = clientFor(stuck)

        val first = launch(start = CoroutineStart.UNDISPATCHED) { runCatching { client.connect(authParams, null) } }
        try {
            client.connect(authParams, null)
            fail("expected ConnectionFailed")
        } catch (e: BandwidthRTCError.ConnectionFailed) {
            // expected
        }
        first.cancel()
    }

    @Test
    fun `a handshake failure followed by a successful connect leaves the client connected`() = runTest {
        val rejected = FakeSocket(openOnConnect = false)
        every { rejected.ws.connect(any(), any()) } answers {
            secondArg<WebSocketEventListener>().onFailure(RuntimeException("409"), 409)
        }
        val good = FakeSocket()
        val client = clientFor(rejected, good)

        val error = runCatching { client.connect(authParams, null) }.exceptionOrNull()
        assertEquals(409, (error as BandwidthRTCError.RpcError).code)

        client.connect(authParams, null)
        assertTrue(client.isConnected)
    }

    @Test
    fun `a late failure from the previous socket does not disconnect the new one`() = runTest {
        val first = FakeSocket()
        val second = FakeSocket()
        val client = clientFor(first, second)
        var closeEvents = 0

        client.connect(authParams, null)
        client.disconnect()
        client.connect(authParams, null)
        client.onEvent("close") { closeEvents++ }

        first.listener?.onFailure(RuntimeException("late"))
        first.listener?.onClosed(1000, "late")

        assertTrue(client.isConnected)
        assertEquals(0, closeEvents)
    }

    @Test
    fun `messages from a replaced socket are ignored`() = runTest {
        val first = FakeSocket()
        val second = FakeSocket()
        val client = clientFor(first, second)
        var received = 0

        client.connect(authParams, null)
        client.disconnect()
        client.connect(authParams, null)
        client.onEvent("testEvent") { received++ }

        first.listener?.onMessage("""{"jsonrpc":"2.0","method":"testEvent","params":{}}""")
        second.listener?.onMessage("""{"jsonrpc":"2.0","method":"testEvent","params":{}}""")

        assertEquals(1, received)
    }

    @Test
    fun `disconnect during a pending handshake fails connect at once`() = runTest {
        val stuck = FakeSocket(openOnConnect = false)
        val client = clientFor(stuck)

        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.connect(authParams, null) } }
        client.disconnect()
        runCurrent()

        assertTrue(result.isCompleted)
        assertTrue(result.await().exceptionOrNull() is BandwidthRTCError.WebSocketDisconnected)
    }

    @Test
    fun `a server close stops the diagnostics loop`() = runTest {
        val socket = FakeSocket()
        val batcher = DiagnosticsBatcher()
        batcher.start()
        try {
            val client = clientFor(socket, diagnostics = batcher)
            client.diagnosticsFlushIntervalMs = 20
            client.connect(authParams, null)

            socket.listener?.onClosed(1001, "going away")
            Thread.sleep(50)
            val before = socket.sent.count { it.contains("deviceDiagnostics") }
            Logger.info("handshake-test after close")
            Thread.sleep(150)

            assertEquals(before, socket.sent.count { it.contains("deviceDiagnostics") })
        } finally {
            batcher.stop()
        }
    }
}
