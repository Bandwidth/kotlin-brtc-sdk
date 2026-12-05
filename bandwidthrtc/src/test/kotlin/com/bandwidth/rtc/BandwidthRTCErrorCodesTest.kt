package com.bandwidth.rtc

import com.bandwidth.rtc.signaling.rpc.RecoverSessionResult
import com.bandwidth.rtc.signaling.rpc.SdpOffer
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.*
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/**
 * R-139: the four error codes, when each is set, on which error, and who gets it; and a connect()
 * that fails, by moment. Every error given to onError carries a code and `terminal`; the error a
 * failed call and onError get is one object, delivered once to each.
 *
 * (h), a setup the SDK retries until the retries run out, is JavaScript only: this SDK does not
 * retry the setup, so it has no test here.
 */
class BandwidthRTCErrorCodesTest : BandwidthRTCSessionRecoveryTestBase() {

    /** A connect() made with [failure] in place; returns what it threw and what onError got. */
    private suspend fun TestScope.failedConnect(
        events: MutableList<String> = mutableListOf(),
        failure: () -> Unit
    ): Pair<Throwable?, List<Throwable>> {
        autoReady = false
        val brtc = buildBrtc(this)
        val reported = mutableListOf<Throwable>()
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onReconnecting = { events.add("reconnecting") }
        brtc.onReady = { events.add("ready") }
        brtc.onError = {
            events.add("error")
            reported.add(it)
        }
        failure()
        val thrown = runCatching { brtc.connect(authParams) }.exceptionOrNull()
        advanceUntilIdle()
        assertFalse(brtc.isConnected)
        return thrown to reported
    }

    /** [thrown] is a BandwidthRTCError with [code], terminal, and onError got that same object once. */
    private fun assertReported(thrown: Throwable?, reported: List<Throwable>, code: BandwidthRTCErrorCode) {
        val error = thrown as? BandwidthRTCError
        assertNotNull("a BandwidthRTCError, got $thrown", error)
        assertEquals(code, error!!.errorCode)
        assertTrue("terminal", error.terminal)
        assertEquals("onError once", 1, reported.size)
        assertSame("the same object", error, reported.single())
    }

    @Test
    fun `R-139 (a) CONNECT_FAILED - the failed connect() and onError get one error, and nothing else happens`() = runTest {
        val events = mutableListOf<String>()
        val (thrown, reported) = failedConnect(events) {
            coEvery { sig.setMediaPreferences(any()) } throws BandwidthRTCError.RpcError(-32000, "setup refused")
        }

        assertReported(thrown, reported, BandwidthRTCErrorCode.CONNECT_FAILED)
        assertEquals("RPC error (-32000): setup refused", thrown?.message)
        // No stream callback, no onReconnecting, no ready, no recovery
        assertEquals(listOf("error"), events)
        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
    }

    @Test
    fun `R-139 (b) CONNECTION_LOST - not recovered within the window, onError once after each call stream ended`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        var error: Throwable? = null
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = {
            events.add("error")
            error = it
        }
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(listOf("unavailable call-1", "error"), events)
        val e = error as BandwidthRTCError
        assertTrue(e.terminal)
        assertEquals(BandwidthRTCErrorCode.CONNECTION_LOST, e.errorCode)
    }

    @Test
    fun `R-139 (c) CONNECTION_CLOSED - a reserved close on a set-up session, onError once after each call stream ended`() = runTest {
        for (code in listOf("4401", "4409")) {
            val brtc = buildBrtc(this)
            val events = mutableListOf<String>()
            var error: Throwable? = null
            brtc.onStreamUnavailable = { events.add("unavailable $it") }
            brtc.onError = {
                events.add("error")
                error = it
            }
            brtc.connect(authParams)
            streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)

            handlers["close"]?.invoke(code)
            advanceUntilIdle()

            assertEquals(code, listOf("unavailable call-1", "error"), events)
            val e = error as BandwidthRTCError
            assertTrue(code, e.terminal)
            assertEquals(code, BandwidthRTCErrorCode.CONNECTION_CLOSED, e.errorCode)
        }
    }

    @Test
    fun `R-139 (d) REPUBLISH_FAILED - not terminal, onError once, the session stays up, an error only thrown carries no code`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        val refused = runCatching { brtc.publish(audio = true) }.exceptionOrNull() as BandwidthRTCError
        assertNull("an error only thrown by a method carries no code", refused.errorCode)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        brtc.connect(authParams)
        brtc.publish(audio = true)
        coEvery { sig.offerSdp(any(), "publish") } throws BandwidthRTCError.SignalingError("offer rejected")

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        val error = reported.single() as BandwidthRTCError
        assertFalse(error.terminal)
        assertEquals(BandwidthRTCErrorCode.REPUBLISH_FAILED, error.errorCode)
        brtc.disconnect()
    }

    @Test
    fun `R-139 (e) a connect() whose upgrade is refused (403, 409) throws CONNECT_FAILED, the same error to onError`() = runTest {
        for (refusal in listOf(BandwidthRTCError.InvalidToken(), BandwidthRTCError.RpcError(409, "Endpoint already connected"))) {
            val (thrown, reported) = failedConnect {
                coEvery { sig.connect(any(), any(), null) } throws refusal
            }
            assertSame(refusal, thrown)
            assertReported(thrown, reported, BandwidthRTCErrorCode.CONNECT_FAILED)
        }
    }

    @Test
    fun `R-139 (f) a connect() whose setup is answered with an error throws CONNECT_FAILED, the same error to onError`() = runTest {
        val (thrown, reported) = failedConnect {
            coEvery { sig.setMediaPreferences(any()) } throws BandwidthRTCError.InvalidToken()
        }
        assertTrue("$thrown", thrown is BandwidthRTCError.InvalidToken)
        assertReported(thrown, reported, BandwidthRTCErrorCode.CONNECT_FAILED)
    }

    @Test
    fun `R-139 (g) a connect() whose connection closes before the setup answer, any code, throws CONNECT_FAILED, the same error to onError`() = runTest {
        for (code in listOf(1006, 1000, 4401, 4409)) {
            val (thrown, reported) = failedConnect {
                coEvery { sig.setMediaPreferences(any()) } coAnswers {
                    handlers["close"]?.invoke(code.toString())
                    throw BandwidthRTCError.WebSocketDisconnected(code)
                }
            }
            assertTrue("$code: $thrown", thrown is BandwidthRTCError.WebSocketDisconnected)
            assertReported(thrown, reported, BandwidthRTCErrorCode.CONNECT_FAILED)
            coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
        }
    }

    @Test
    fun `R-139 (i) a connect() whose connection is lost before ready and not recovered throws CONNECTION_LOST, the same error to onError`() = runTest {
        autoReady = false
        val brtc = buildBrtc(this)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")

        val connecting = async { runCatching { brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000)) } }
        advanceUntilIdle()
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertReported(connecting.await().exceptionOrNull(), reported, BandwidthRTCErrorCode.CONNECTION_LOST)
    }

    @Test
    fun `R-139 (j) a connect() waiting for ready at a reserved close throws CONNECTION_CLOSED, the same error to onError`() = runTest {
        for (code in listOf("4401", "4409")) {
            autoReady = false
            val brtc = buildBrtc(this)
            val reported = mutableListOf<Throwable>()
            brtc.onError = { reported.add(it) }

            val connecting = async { runCatching { brtc.connect(authParams) } }
            advanceUntilIdle()
            assertFalse("$code: connect() waits for ready", connecting.isCompleted)
            handlers["close"]?.invoke(code)
            advanceUntilIdle()

            assertTrue("$code: connect() settles", connecting.isCompleted)
            assertReported(connecting.await().exceptionOrNull(), reported, BandwidthRTCErrorCode.CONNECTION_CLOSED)
        }
    }

    /**
     * (k): the setup is answered, then an initial offer cannot be applied or answered, with no loss.
     * Today connect() throws that error with no code and does not call onError; it does end the
     * session it began (the leave goes out with the socket's close) and retries nothing.
     */
    @Test
    fun `R-139 (k) a setup that fails after the setup answer without a loss throws CONNECT_FAILED, the same error to onError, and ends the session`() = runTest {
        val events = mutableListOf<String>()
        val (thrown, reported) = failedConnect(events) {
            coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
                endpointId = "ep-1",
                subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer")
            )
            coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE, any(), any()) } throws
                BandwidthRTCError.SdpNegotiationFailed("subscribe offer could not be applied")
        }

        assertTrue("$thrown", thrown is BandwidthRTCError.SdpNegotiationFailed)
        assertReported(thrown, reported, BandwidthRTCErrorCode.CONNECT_FAILED)
        assertEquals(listOf("error"), events)
        // The session it began is ended (leave, then the socket closed), and nothing is retried
        coVerify(exactly = 1) { sig.disconnect() }
        coVerify(exactly = 1) { sig.connect(any(), any(), null) }
        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
    }

    /**
     * R-140, also R-139's error of the app's own doing: connect() called while connected throws
     * AlreadyConnected at once, with no code and nothing to onError, and the live session is
     * untouched (no new socket, no leave, no media torn down).
     */
    @Test
    fun `R-140 connect() while connected throws AlreadyConnected at once, unreported, and the live session is untouched`() = runTest {
        val brtc = buildBrtc(this)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        brtc.connect(authParams)

        val thrown = runCatching { brtc.connect(authParams) }.exceptionOrNull()
        advanceUntilIdle()

        assertTrue("$thrown", thrown is BandwidthRTCError.AlreadyConnected)
        assertNull((thrown as BandwidthRTCError).errorCode)
        assertFalse(thrown.terminal)
        assertEquals(emptyList<Throwable>(), reported)
        assertTrue("the live session is untouched", brtc.isConnected)
        coVerify(exactly = 1) { sig.connect(any(), any(), any()) }
        coVerify(exactly = 0) { sig.disconnect() }
        verify(exactly = 0) { pcm.cleanup() }
        brtc.disconnect()
    }

    @Test
    fun `R-139 an error of the app's own doing - a connect() abandoned with disconnect() - is not reported`() = runTest {
        autoReady = false
        val brtc = buildBrtc(this)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        val answer = CompletableDeferred<SetMediaPreferencesResult>()
        coEvery { sig.setMediaPreferences(any()) } coAnswers { answer.await() }

        val connecting = async { runCatching { brtc.connect(authParams) } }
        runCurrent()
        brtc.disconnect()
        // The SDK closed the socket: the pending setup request fails with no close code
        answer.completeExceptionally(BandwidthRTCError.WebSocketDisconnected())
        advanceUntilIdle()

        val thrown = connecting.await().exceptionOrNull() as? BandwidthRTCError
        assertNotNull(thrown)
        assertNull("no code on the app's own doing", thrown!!.errorCode)
        assertEquals(emptyList<Throwable>(), reported)
        assertFalse(brtc.isConnected)
    }
}
