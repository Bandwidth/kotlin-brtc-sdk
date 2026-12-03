package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.OfferSdpResult
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.*
import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import io.mockk.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.webrtc.MediaStream

/**
 * Reconnect and republish behaviour after a websocket close the application did not ask for. Every
 * such close starts a session recovery; these tests cover the paths where the relaxed mocks make
 * the gateway unable to recover, so the SDK makes its one fresh connection and republishes.
 *
 * The platform only considers an endpoint eligible for calls once it sees RTP on the publishing
 * peer connection, so a reconnect that does not re-publish local media leaves the session alive but
 * permanently unable to place a call.
 */
class BandwidthRTCReconnectTest {

    private lateinit var context: Context
    private lateinit var mockSignaling: SignalingClientInterface
    private lateinit var mockPCManager: PeerConnectionManagerInterface

    private val authParams = RtcAuthParams(endpointToken = "test-token")

    @Before
    fun setUp() {
        context = mockk(relaxed = true)
        mockSignaling = mockk(relaxed = true)
        mockPCManager = mockk(relaxed = true)
        mockPCManager.stubStreamContainers()
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    // -------------------------------------------------------------------------
    // Replay of published streams
    // -------------------------------------------------------------------------

    @Test
    fun `first connect does not replay anything`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)

        brtc.connect(authParams)
        advanceUntilIdle()

        verify(exactly = 0) { mockPCManager.republishLocalStream(any(), any()) }
        coVerify(exactly = 0) { mockSignaling.offerSdp(any(), any()) }
    }

    @Test
    fun `reconnect with nothing published is a no-op replay`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        verify(exactly = 0) { mockPCManager.republishLocalStream(any(), any()) }
        coVerify(exactly = 0) { mockSignaling.offerSdp(any(), any()) }
    }

    @Test
    fun `R-21 R-23 reconnect republishes retained streams with a single renegotiation`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)

        every { mockPCManager.addLocalTracks(any()) } returnsMany
            listOf(buildMockMediaStream("stream-1"), buildMockMediaStream("stream-2"))
        every { mockPCManager.republishLocalStream(any(), any()) } returns buildMockMediaStream("stream-new")

        brtc.publish(audio = true, alias = "first")
        brtc.publish(audio = true, alias = "second")
        clearMocks(mockSignaling, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        verify(exactly = 1) { mockPCManager.republishLocalStream("stream-1", true) }
        verify(exactly = 1) { mockPCManager.republishLocalStream("stream-2", true) }
        // One renegotiation covers both streams, not one per stream.
        coVerify(exactly = 1) { mockSignaling.offerSdp(any(), "publish") }
    }

    @Test
    fun `R-62 unpublished streams are not replayed on reconnect`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)

        every { mockPCManager.addLocalTracks(any()) } returns buildMockMediaStream("stream-1")
        val stream = brtc.publish(audio = true)
        brtc.unpublish(stream)

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        verify(exactly = 0) { mockPCManager.republishLocalStream(any(), any()) }
    }

    // -------------------------------------------------------------------------
    // Reconnect triggering and suppression
    // -------------------------------------------------------------------------

    @Test
    fun `R-01 R-42 a server initiated close starts a recovery, and one not recovered gets the fresh connection`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)

        handlers["close"]?.invoke("1001")
        assertFalse(brtc.isConnected)

        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        // This suite's gateway answers "not recovered": REC(1), then the one fresh connection
        coVerifyOrder {
            mockSignaling.connect(authParams, null, 1)
            mockSignaling.recoverSession(any())
            mockSignaling.connect(authParams, null, null)
        }
        coVerify(exactly = 2) { mockSignaling.connect(authParams, null) }
    }

    @Test
    fun `R-03 R-42 close code 1001 starts a recovery before the fresh connection`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        coVerify(exactly = 1) { mockSignaling.connect(authParams, null, 1) }
        coVerify(exactly = 2) { mockSignaling.connect(authParams, null) }
    }

    @Test
    fun `R-02 close code 1000 is recovered`() = runTest {
        assertRecoveredCloseCode(this, "1000")
    }

    @Test
    fun `R-06 close code 4409 (reserved for displacement by another device) does not reconnect and surfaces an error`() = runTest {
        assertNonRetryableCloseCode(this, "4409")
    }

    @Test
    fun `R-05 close code 4401 (reserved for an auth failure) does not reconnect and surfaces an error`() = runTest {
        assertNonRetryableCloseCode(this, "4401")
    }

    @Test
    fun `R-04 close code 1011 (internal gateway error) is recovered`() = runTest {
        assertRecoveredCloseCode(this, "1011")
    }

    @Test
    fun `R-04 unrecognized close code is recovered`() = runTest {
        assertRecoveredCloseCode(this, "9999")
    }

    @Test
    fun `R-04 missing close code is recovered`() = runTest {
        assertRecoveredCloseCode(this, "")
    }

    @Test
    fun `R-01 abnormal closure with no close frame (1006) is recovered`() = runTest {
        // OkHttp's onFailure carries no close code; SignalingClient synthesizes 1006 for it
        // (see CLOSE_CODE_ABNORMAL), matching the browser/rpc-websockets convention.
        assertRecoveredCloseCode(this, "1006")
    }

    /** Builds a fresh instance (and mocks) per call so verification counts aren't cross-contaminated. */
    private suspend fun assertNonRetryableCloseCode(scope: TestScope, code: String) {
        val ctx = mockk<Context>(relaxed = true)
        val sig = mockk<SignalingClientInterface>(relaxed = true)
        val pcm = mockk<PeerConnectionManagerInterface>(relaxed = true)
        val handlers = mutableMapOf<String, (String) -> Unit>()
        every { sig.onEvent(any(), any()) } answers { handlers[firstArg()] = secondArg() }
        coEvery { sig.setMediaPreferences() } returns SetMediaPreferencesResult()

        val brtc = BandwidthRTC(context = ctx, signaling = sig, peerConnectionManager = pcm, scope = scope)
        brtc.callStatsTraceIntervalMs = 0
        brtc.connect(authParams)

        var reported: Throwable? = null
        brtc.onError = { reported = it }

        handlers["close"]?.invoke(code)
        scope.advanceUntilIdle()

        assertFalse("code $code should leave the session disconnected", brtc.isConnected)
        assertNotNull("code $code should surface an error", reported)
        // Only the initial connect() - no reconnect attempt was made.
        coVerify(exactly = 1) { sig.connect(any(), any(), any()) }
    }

    private suspend fun assertRecoveredCloseCode(scope: TestScope, code: String) {
        val ctx = mockk<Context>(relaxed = true)
        val sig = mockk<SignalingClientInterface>(relaxed = true)
        val pcm = mockk<PeerConnectionManagerInterface>(relaxed = true)
        val handlers = mutableMapOf<String, (String) -> Unit>()
        every { sig.onEvent(any(), any()) } answers { handlers[firstArg()] = secondArg() }
        coEvery { sig.setMediaPreferences() } returns SetMediaPreferencesResult()

        val brtc = BandwidthRTC(context = ctx, signaling = sig, peerConnectionManager = pcm, scope = scope)
        brtc.callStatsTraceIntervalMs = 0
        brtc.connect(authParams)

        var reported: Throwable? = null
        brtc.onError = { reported = it }

        handlers["close"]?.invoke(code)
        scope.advanceUntilIdle()

        assertTrue("code '$code' should be reconnected", brtc.isConnected)
        assertNull("code '$code' should not surface an error", reported)
        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
    }

    @Test
    fun `non-retryable close does not surface an error when disconnect was application initiated`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)
        brtc.disconnect()

        var reported: Throwable? = null
        brtc.onError = { reported = it }

        // A close racing disconnect() would already be ignored (this.signaling was replaced with
        // null), but assert the outcome directly rather than relying on that timing.
        handlers["close"]?.invoke("1000")
        advanceUntilIdle()

        assertNull(reported)
    }

    @Test
    fun `close closes the peer connections but keeps the manager for the recovery`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)

        handlers["close"]?.invoke("")

        verify(exactly = 1) { mockPCManager.closePeerConnections(retainSubscribing = true) }
        verify(exactly = 0) { mockPCManager.cleanup() }
    }

    @Test
    fun `R-13 no reconnect after application initiated disconnect`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)
        brtc.disconnect()

        handlers["close"]?.invoke("")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        coVerify(exactly = 1) { mockSignaling.connect(any(), any()) }
    }

    @Test
    fun `R-51 R-57 G18 a fresh connection refused for a bad token is tried again for the fresh window, then reports the error`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)

        var reported: Throwable? = null
        brtc.onError = { reported = it }
        coEvery { mockSignaling.connect(any(), any()) } throws BandwidthRTCError.InvalidToken()

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        // The initial connect, then a fresh try every second for the 50 s fresh window, 403 included
        // (G18, lead ruling); recovery attempts carry recover=N
        coVerify(exactly = 51) { mockSignaling.connect(any(), any()) }
        assertTrue(reported is BandwidthRTCError.InvalidToken)
    }

    @Test
    fun `R-52 R-57 G18 a fresh connection refused because the endpoint is already connected is tried again for the fresh window, then reports the error`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)

        var reported: Throwable? = null
        brtc.onError = { reported = it }
        coEvery { mockSignaling.connect(any(), any()) } throws
            BandwidthRTCError.RpcError(409, "Endpoint already connected")

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        coVerify(exactly = 51) { mockSignaling.connect(any(), any()) }
        assertEquals(409, (reported as BandwidthRTCError.RpcError).code)
    }

    @Test
    fun `R-55 a failed fresh connection reports an error instead of failing silently`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)

        var reported: Throwable? = null
        brtc.onError = { reported = it }
        coEvery { mockSignaling.connect(any(), any()) } throws
            BandwidthRTCError.ConnectionFailed("network down")

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertTrue(reported is BandwidthRTCError.ConnectionFailed)
    }

    @Test
    fun `R-28 republish failure surfaces an error`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)

        every { mockPCManager.addLocalTracks(any()) } returns buildMockMediaStream("stream-1")
        brtc.publish(audio = true)

        var reported: Throwable? = null
        brtc.onError = { reported = it }
        every { mockPCManager.republishLocalStream(any(), any()) } throws
            BandwidthRTCError.PublishFailed("no publishing peer connection")

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        assertTrue(reported is BandwidthRTCError.PublishFailed)
    }

    @Test
    fun `R-54 repeated fresh connections keep one peer connection manager and close the old peers every time`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val brtc = buildBrtc(this, handlers)
        brtc.connect(authParams)

        repeat(3) {
            handlers["close"]?.invoke("1001")
            advanceUntilIdle()
        }

        // Each loss here is not recovered, so each ends in a fresh connection. As in the JS SDK the
        // fresh connection keeps the media (factory, audio device, captured tracks) and replaces
        // only the peer connections, so nothing is built that could leak: one manager throughout,
        // its old peers closed, the retired subscribing one included, on every loss.
        verify(exactly = 0) { mockPCManager.cleanup() }
        verify(exactly = 3) { mockPCManager.closePeerConnections(retainSubscribing = true) }
        verify(atLeast = 3) { mockPCManager.closeRetiredSubscribing() }
        assertSame(mockPCManager, brtc.peerConnectionManager)
        assertTrue(brtc.isConnected)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** Builds an instance wired to the mocks, capturing the signaling event handlers it registers. */
    private fun buildBrtc(
        scope: CoroutineScope,
        handlers: MutableMap<String, (String) -> Unit>
    ): BandwidthRTC {
        every { mockSignaling.onEvent(any(), any()) } answers { handlers[firstArg()] = secondArg() }
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        coEvery { mockSignaling.offerSdp(any(), any()) } returns OfferSdpResult("answer")
        coEvery { mockPCManager.createPublishOffer() } returns "offer"
        return BandwidthRTC(
            context = context,
            signaling = mockSignaling,
            peerConnectionManager = mockPCManager,
            scope = scope
        ).also {
            // A periodic trace would keep advanceUntilIdle() and runTest from ever finishing
            it.callStatsTraceIntervalMs = 0
            // Time-bounded phases (the recovery window, the fresh window) are judged on this clock;
            // the default reads SystemClock, which is 0 in a unit test, so they would never end
            (scope as? kotlinx.coroutines.test.TestScope)?.let { test -> it.clock = { test.testScheduler.currentTime } }
        }
    }

    private fun buildMockMediaStream(id: String): MediaStream = mockMediaStream(id)
}
