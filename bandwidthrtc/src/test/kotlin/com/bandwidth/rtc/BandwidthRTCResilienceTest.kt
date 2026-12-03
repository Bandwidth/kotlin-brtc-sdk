package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.signaling.SignalingClient
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.WebSocketEventListener
import com.bandwidth.rtc.signaling.WebSocketInterface
import com.bandwidth.rtc.signaling.rpc.SdpOffer
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.BandwidthRTCError
import com.bandwidth.rtc.types.PeerConnectionType
import com.bandwidth.rtc.types.ResilienceOptions
import com.bandwidth.rtc.types.RtcAuthParams
import com.bandwidth.rtc.types.RtcOptions
import com.bandwidth.rtc.util.LogSink
import com.bandwidth.rtc.util.Logger
import com.bandwidth.rtc.webrtc.PeerConnectionManager
import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class BandwidthRTCResilienceTest {

    private lateinit var mockContext: Context
    private lateinit var mockSignaling: SignalingClientInterface
    private lateinit var mockPCManager: PeerConnectionManagerInterface
    private val eventHandlers = mutableMapOf<String, (String) -> Unit>()
    private val authParams = RtcAuthParams(endpointToken = "test-token")

    private val resilienceOptions = RtcOptions(
        resilience = ResilienceOptions(enabled = true, mediaRecoveryBudgetMs = 15_000L)
    )

    @Before
    fun setUp() {
        mockContext = mockk(relaxed = true)
        mockSignaling = mockk(relaxed = true)
        mockPCManager = mockk(relaxed = true)
        eventHandlers.clear()

        every { mockSignaling.onEvent(any(), any()) } answers {
            eventHandlers[firstArg()] = secondArg()
        }
        coEvery { mockSignaling.connect(any(), any()) } just Runs
        coEvery { mockSignaling.disconnect() } just Runs
        coEvery { mockSignaling.beginDisconnect() } returns null
        coEvery { mockSignaling.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
            endpointId = "ep-1",
            deviceId = "dev-1",
            publishSdpOffer = SdpOffer(sdpOffer = "v=0\r\na=ice-ufrag:pub1\r\n"),
            subscribeSdpOffer = SdpOffer(sdpOffer = "v=0\r\na=ice-ufrag:sub1\r\n"),
        )
        coEvery { mockPCManager.answerInitialOffer(any(), any()) } returns "answer-sdp"
        coEvery { mockSignaling.answerSdp(any(), any()) } just Runs
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun buildBrtc(
        scope: TestScope,
        sig: SignalingClientInterface? = mockSignaling,
        pcm: PeerConnectionManagerInterface? = mockPCManager,
    ): BandwidthRTC = BandwidthRTC(
        context = mockContext,
        signaling = sig,
        peerConnectionManager = pcm,
        scope = scope,
    ).apply {
        callStatsTraceIntervalMs = 0
        inCallStatsTraceIntervalMs = 0
        monotonicClockMs = { scope.testScheduler.currentTime }
    }

    // =========================================================================
    // 1006 / 1001 close handling & connect() after suppressed 1006
    // =========================================================================

    @Test
    fun `resilience enabled keeps media and active call on 1006 close without firing onError`() = runTest {
        val brtc = buildBrtc(this)
        var errorCount = 0
        brtc.onError = { errorCount++ }

        brtc.connect(authParams, resilienceOptions)
        eventHandlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertTrue(brtc.hasActiveCall)
        assertEquals(0, errorCount)
        verify(exactly = 0) { mockPCManager.cleanup() }
        coVerify(exactly = 0) { mockSignaling.disconnect() }
    }

    @Test
    fun `default options still tear down media and fire onError on 1006 close`() = runTest {
        val brtc = buildBrtc(this)
        var errorCount = 0
        brtc.onError = { errorCount++ }

        brtc.connect(authParams, RtcOptions())
        eventHandlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertFalse(brtc.hasActiveCall)
        assertEquals(1, errorCount)
        verify(exactly = 1) { mockPCManager.cleanup() }
    }

    @Test
    fun `first connect on internal test constructor does not tear down injected mock PCM`() = runTest {
        val brtc = buildBrtc(this)

        brtc.connect(authParams, resilienceOptions)

        verify(exactly = 0) { mockPCManager.cleanup() }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `connect after suppressed 1006 tears down old PCM and wires fresh session`() = runTest {
        val sig1 = mockk<SignalingClientInterface>(relaxed = true)
        val sig2 = mockk<SignalingClientInterface>(relaxed = true)
        val pcm1 = mockk<PeerConnectionManagerInterface>(relaxed = true)
        val pcm2 = mockk<PeerConnectionManagerInterface>(relaxed = true)

        val sig1Handlers = mutableMapOf<String, (String) -> Unit>()
        every { sig1.onEvent(any(), any()) } answers { sig1Handlers[firstArg()] = secondArg() }
        coEvery { sig1.setMediaPreferences(any()) } returns SetMediaPreferencesResult(endpointId = "ep-1")
        coEvery { sig2.setMediaPreferences(any()) } returns SetMediaPreferencesResult(endpointId = "ep-2")

        val sigQueue = ArrayDeque(listOf(sig1, sig2))
        val pcmQueue = ArrayDeque(listOf(pcm1, pcm2))

        val brtc = buildBrtc(this, sig = null, pcm = null)
        brtc.signalingFactory = { sigQueue.removeFirst() }
        brtc.mediaFactory = { pcmQueue.removeFirst() }

        brtc.connect(authParams, resilienceOptions)
        assertEquals(pcm1, brtc.peerConnectionManager)

        sig1Handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        assertFalse(brtc.isConnected)
        verify(exactly = 0) { pcm1.cleanup() }

        // Fresh connect() must clean up old live media before wiring the new session
        brtc.connect(authParams, resilienceOptions)

        verify(exactly = 1) { pcm1.cleanup() }
        assertEquals(sig2, brtc.signaling)
        assertEquals(pcm2, brtc.peerConnectionManager)
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `close code 1001 in ICE-only resilience mode runs terminal teardown without reconnecting`() = runTest {
        val brtc = buildBrtc(this)
        var errorCount = 0
        var lastError: Throwable? = null
        brtc.onError = {
            errorCount++
            lastError = it
        }

        brtc.connect(authParams, resilienceOptions)
        eventHandlers["close"]?.invoke("1001")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertFalse(brtc.hasActiveCall)
        assertEquals(1, errorCount)
        assertNotNull(lastError)
        verify(exactly = 1) { mockPCManager.cleanup() }
        verify(exactly = 1) { mockSignaling.abort(null) }
        coVerify(exactly = 1) { mockSignaling.connect(any(), any()) }
    }

    // =========================================================================
    // Bounded per-PC ICE media recovery & terminal teardown
    // =========================================================================

    @Test
    fun `resilience preserves hasActiveCall on subscribe DISCONNECTED and FAILED and answers ICE restart offers`() = runTest {
        val subIceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        every { mockPCManager.onSubscribingIceConnectionStateChange = capture(subIceSlot) } just Runs
        coEvery { mockPCManager.handleSubscribeSdpOffer(any(), any(), any()) } returns "restart-answer"

        val brtc = buildBrtc(this)
        var remoteDisconnectedCount = 0
        brtc.onRemoteDisconnected = { remoteDisconnectedCount++ }

        brtc.connect(authParams, resilienceOptions)

        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.DISCONNECTED)
        assertTrue(brtc.hasActiveCall)
        assertEquals(0, remoteDisconnectedCount)

        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.FAILED)
        assertTrue(brtc.hasActiveCall)
        assertEquals(0, remoteDisconnectedCount)

        eventHandlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0\r\na=ice-ufrag:new\r\n","sdpRevision":2}""")
        runCurrent()

        coVerify(exactly = 1) { mockPCManager.handleSubscribeSdpOffer(any(), 2L, any()) }
        coVerify(exactly = 1) { mockSignaling.answerSdp("restart-answer", "subscribe") }

        // Recover before deadline so no teardown runs
        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.CONNECTED)
        advanceUntilIdle()
        verify(exactly = 0) { mockPCManager.cleanup() }
    }

    @Test
    fun `media recovery deadline does not reset across DISCONNECTED, FAILED, CHECKING and fires one terminal teardown`() = runTest {
        val subIceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        every { mockPCManager.onSubscribingIceConnectionStateChange = capture(subIceSlot) } just Runs

        val brtc = buildBrtc(this)
        var errorCount = 0
        brtc.onError = { errorCount++ }

        brtc.connect(authParams, resilienceOptions)

        // Armed at t=0 for t=15_000
        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.DISCONNECTED)

        advanceTimeBy(5_000L)
        runCurrent()
        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.FAILED)

        advanceTimeBy(4_000L)
        runCurrent()
        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.CHECKING)

        advanceTimeBy(4_000L)
        runCurrent()
        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.DISCONNECTED)

        // At t=14_999 (1ms before original deadline), still alive
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(0, errorCount)
        assertTrue(brtc.hasActiveCall)

        // At t=15_000, original deadline expires -> terminal teardown with open socket sends leave
        advanceTimeBy(1L)
        advanceUntilIdle()

        assertEquals(1, errorCount)
        assertFalse(brtc.isConnected)
        assertFalse(brtc.hasActiveCall)
        coVerify(exactly = 1) { mockSignaling.disconnect() }
        verify(exactly = 1) { mockPCManager.cleanup() }
    }

    @Test
    fun `one PC recovering does not cancel the other PC deadline`() = runTest {
        val pubIceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        val subIceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        every { mockPCManager.onPublishingIceConnectionStateChange = capture(pubIceSlot) } just Runs
        every { mockPCManager.onSubscribingIceConnectionStateChange = capture(subIceSlot) } just Runs

        val brtc = buildBrtc(this)
        var errorCount = 0
        brtc.onError = { errorCount++ }

        brtc.connect(authParams, resilienceOptions)

        // Publish drops at t=0 (deadline 15s); Subscribe drops at t=5s (deadline 20s)
        pubIceSlot.captured.invoke(PeerConnection.IceConnectionState.DISCONNECTED)
        advanceTimeBy(5_000L)
        runCurrent()
        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.DISCONNECTED)

        // Publish recovers at t=10s; Subscribe stays down
        advanceTimeBy(5_000L)
        runCurrent()
        pubIceSlot.captured.invoke(PeerConnection.IceConnectionState.CONNECTED)

        // Past Publish's old 15s deadline -> still waiting for Subscribe's 20s deadline
        advanceTimeBy(9_999L)
        runCurrent()
        assertEquals(0, errorCount)

        // At t=20s Subscribe deadline expires -> terminal teardown
        advanceTimeBy(1L)
        advanceUntilIdle()
        assertEquals(1, errorCount)
        verify(exactly = 1) { mockPCManager.cleanup() }
    }

    @Test
    fun `publish PC deadline expiry runs terminal teardown even when subscribe PC is healthy`() = runTest {
        val pubIceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        every { mockPCManager.onPublishingIceConnectionStateChange = capture(pubIceSlot) } just Runs

        val brtc = buildBrtc(this)
        var errorCount = 0
        brtc.onError = { errorCount++ }

        brtc.connect(authParams, resilienceOptions)
        pubIceSlot.captured.invoke(PeerConnection.IceConnectionState.DISCONNECTED)

        advanceTimeBy(15_000L)
        advanceUntilIdle()

        assertEquals(1, errorCount)
        verify(exactly = 1) { mockPCManager.cleanup() }
    }

    @Test
    fun `ICE CLOSED arms no deadline and triggers no teardown`() = runTest {
        val pubIceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        val subIceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        every { mockPCManager.onPublishingIceConnectionStateChange = capture(pubIceSlot) } just Runs
        every { mockPCManager.onSubscribingIceConnectionStateChange = capture(subIceSlot) } just Runs

        val brtc = buildBrtc(this)
        var errorCount = 0
        brtc.onError = { errorCount++ }

        brtc.connect(authParams, resilienceOptions)

        pubIceSlot.captured.invoke(PeerConnection.IceConnectionState.CLOSED)
        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.CLOSED)
        advanceTimeBy(60_000L)
        advanceUntilIdle()

        assertEquals(0, errorCount)
        assertTrue(brtc.isConnected)
        assertTrue(brtc.hasActiveCall)
        verify(exactly = 0) { mockPCManager.cleanup() }
    }

    @Test
    fun `racing close event and media recovery deadline fires terminal teardown and onError exactly once`() = runTest {
        val subIceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        every { mockPCManager.onSubscribingIceConnectionStateChange = capture(subIceSlot) } just Runs

        val brtc = buildBrtc(this)
        var errorCount = 0
        brtc.onError = { errorCount++ }

        brtc.connect(authParams, resilienceOptions)
        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.DISCONNECTED)

        // Advance right up to deadline, then fire close 1000 right as timer expires
        advanceTimeBy(15_000L)
        eventHandlers["close"]?.invoke("1000")
        advanceUntilIdle()

        assertEquals(1, errorCount)
        verify(exactly = 1) { mockPCManager.cleanup() }
    }

    @Test
    fun `disconnect during armed media recovery cancels deadline and never fires onError`() = runTest {
        val subIceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        every { mockPCManager.onSubscribingIceConnectionStateChange = capture(subIceSlot) } just Runs

        val brtc = buildBrtc(this)
        var errorCount = 0
        brtc.onError = { errorCount++ }

        brtc.connect(authParams, resilienceOptions)
        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.DISCONNECTED)

        advanceTimeBy(10_000L)
        brtc.disconnect()
        advanceTimeBy(30_000L)
        advanceUntilIdle()

        assertEquals(0, errorCount)
        verify(exactly = 1) { mockPCManager.cleanup() }
    }

    @Test
    fun `after suppressed 1006, media recovery expiry tears down media and fires one onError without signaling disconnect`() = runTest {
        val subIceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        every { mockPCManager.onSubscribingIceConnectionStateChange = capture(subIceSlot) } just Runs

        val brtc = buildBrtc(this)
        var errorCount = 0
        brtc.onError = { errorCount++ }

        brtc.connect(authParams, resilienceOptions)
        eventHandlers["close"]?.invoke("1006")
        runCurrent()

        subIceSlot.captured.invoke(PeerConnection.IceConnectionState.DISCONNECTED)
        advanceTimeBy(15_000L)
        advanceUntilIdle()

        assertEquals(1, errorCount)
        assertFalse(brtc.hasActiveCall)
        verify(exactly = 1) { mockPCManager.cleanup() }
        coVerify(exactly = 0) { mockSignaling.disconnect() }
    }

    // =========================================================================
    // Hangup order & lastDisconnectDeliveredLeave
    // =========================================================================

    @Test
    fun `disconnect under resilience releases media before awaiting close-frame ack`() = runTest {
        val order = mutableListOf<String>()
        val ack = CompletableDeferred<Boolean>()

        coEvery { mockSignaling.beginDisconnect() } answers {
            order.add("beginDisconnect")
            ack
        }
        every { mockPCManager.cleanup() } answers {
            order.add("releaseMedia")
        }

        val brtc = buildBrtc(this)
        brtc.connect(authParams, resilienceOptions)

        val disconnectJob = async { brtc.disconnect() }
        runCurrent()

        // Media MUST already be released while still waiting for the close-frame ack
        assertEquals(listOf("beginDisconnect", "releaseMedia"), order)
        assertFalse(disconnectJob.isCompleted)

        ack.complete(true)
        disconnectJob.await()

        assertTrue(brtc.lastDisconnectDeliveredLeave)
    }

    @Test
    fun `lastDisconnectDeliveredLeave is true only on onClosed 1000 within 2s`() = runTest {
        val fakeWs = FakeLeaveWebSocket(autoAckCode = 1000)
        val realSig = SignalingClient(webSocketFactory = { fakeWs.ws })
        val brtc = buildBrtc(this, sig = realSig)

        brtc.connect(authParams, resilienceOptions)
        brtc.disconnect()

        assertTrue(brtc.lastDisconnectDeliveredLeave)
        assertTrue(fakeWs.sent.any { it.contains("\"method\":\"leave\"") })
    }

    @Test
    fun `lastDisconnectDeliveredLeave is false on non-1000 close code`() = runTest {
        val fakeWs = FakeLeaveWebSocket(autoAckCode = 1001)
        val realSig = SignalingClient(webSocketFactory = { fakeWs.ws })
        val brtc = buildBrtc(this, sig = realSig)

        brtc.connect(authParams, resilienceOptions)
        brtc.disconnect()

        assertFalse(brtc.lastDisconnectDeliveredLeave)
    }

    @Test
    fun `lastDisconnectDeliveredLeave is false on socket failure during close handshake`() = runTest {
        val fakeWs = FakeLeaveWebSocket(failOnClose = true)
        val realSig = SignalingClient(webSocketFactory = { fakeWs.ws })
        val brtc = buildBrtc(this, sig = realSig)

        brtc.connect(authParams, resilienceOptions)
        brtc.disconnect()

        assertFalse(brtc.lastDisconnectDeliveredLeave)
    }

    @Test
    fun `lastDisconnectDeliveredLeave is false and cancels socket on 2s close-ack timeout`() = runTest {
        val fakeWs = FakeLeaveWebSocket(autoAckCode = null)
        val realSig = SignalingClient(webSocketFactory = { fakeWs.ws })
        val brtc = buildBrtc(this, sig = realSig)

        brtc.connect(authParams, resilienceOptions)
        val disconnectJob = async { brtc.disconnect() }

        advanceTimeBy(1_999L)
        runCurrent()
        assertFalse(disconnectJob.isCompleted)

        advanceTimeBy(2L)
        disconnectJob.await()

        assertFalse(brtc.lastDisconnectDeliveredLeave)
        verify(exactly = 1) { fakeWs.ws.cancel() }
    }

    @Test
    fun `lastDisconnectDeliveredLeave is false without waiting when leave could not be sent`() = runTest {
        val fakeWs = FakeLeaveWebSocket(autoAckCode = null, failLeaveSend = true)
        val realSig = SignalingClient(webSocketFactory = { fakeWs.ws })
        val brtc = buildBrtc(this, sig = realSig)

        brtc.connect(authParams, resilienceOptions)
        val before = testScheduler.currentTime
        brtc.disconnect()

        assertFalse(brtc.lastDisconnectDeliveredLeave)
        assertEquals("Should not wait 2s when leave was never sent", before, testScheduler.currentTime)
    }

    @Test
    fun `lastDisconnectDeliveredLeave is false without waiting after suppressed 1006`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, resilienceOptions)

        eventHandlers["close"]?.invoke("1006")
        runCurrent()

        val before = testScheduler.currentTime
        brtc.disconnect()

        assertFalse(brtc.lastDisconnectDeliveredLeave)
        assertEquals(before, testScheduler.currentTime)
        verify(exactly = 1) { mockPCManager.cleanup() }
    }

    @Test
    fun `disconnect with resilience disabled uses upstream order, never waits, and keeps lastDisconnectDeliveredLeave false`() = runTest {
        val fakeWs = FakeLeaveWebSocket(autoAckCode = 1000)
        val realSig = SignalingClient(webSocketFactory = { fakeWs.ws })
        val brtc = buildBrtc(this, sig = realSig)

        brtc.connect(authParams, RtcOptions())
        brtc.disconnect()

        assertFalse(brtc.lastDisconnectDeliveredLeave)
    }

    // =========================================================================
    // Unconditional fixes: subscribeMutex, stale-sig guard, SDP decode redaction
    // =========================================================================

    @Test
    fun `subscribeMutex serializes concurrent subscribe SDP offers`() = runTest {
        val firstOfferGate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()

        coEvery { mockPCManager.handleSubscribeSdpOffer(any(), 2L, any()) } coAnswers {
            order.add("start-2")
            firstOfferGate.await()
            order.add("end-2")
            "ans-2"
        }
        coEvery { mockPCManager.handleSubscribeSdpOffer(any(), 3L, any()) } coAnswers {
            order.add("start-3")
            order.add("end-3")
            "ans-3"
        }

        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions())

        eventHandlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"offer-2","sdpRevision":2}""")
        eventHandlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"offer-3","sdpRevision":3}""")
        runCurrent()

        assertEquals(listOf("start-2"), order)
        firstOfferGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("start-2", "end-2", "start-3", "end-3"), order)
    }

    @Test
    fun `stale sdpOffer and ready from replaced signaling client are ignored`() = runTest {
        val sig1 = mockk<SignalingClientInterface>(relaxed = true)
        val sig2 = mockk<SignalingClientInterface>(relaxed = true)
        val sig1Handlers = mutableMapOf<String, (String) -> Unit>()
        every { sig1.onEvent(any(), any()) } answers { sig1Handlers[firstArg()] = secondArg() }
        coEvery { sig1.setMediaPreferences(any()) } returns SetMediaPreferencesResult(endpointId = "ep-1")
        coEvery { sig2.setMediaPreferences(any()) } returns SetMediaPreferencesResult(endpointId = "ep-2")

        val sigQueue = ArrayDeque(listOf(sig1, sig2))
        val brtc = buildBrtc(this, sig = null, pcm = mockPCManager)
        brtc.signalingFactory = { sigQueue.removeFirst() }

        var readyCount = 0
        brtc.onReady = { readyCount++ }
        brtc.connect(authParams, resilienceOptions)
        assertEquals(1, readyCount)

        // Drop sig1 with suppressed 1006, then connect fresh session on sig2
        sig1Handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        brtc.connect(authParams, resilienceOptions)
        assertEquals(2, readyCount)

        // Late events from sig1 must be ignored
        sig1Handlers["ready"]?.invoke("""{"endpointId":"ep-old"}""")
        sig1Handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"stale","sdpRevision":9}""")
        advanceUntilIdle()

        assertEquals(2, readyCount)
        coVerify(exactly = 0) { mockPCManager.handleSubscribeSdpOffer("stale", 9L, any()) }
    }

    @Test
    fun `handleSdpOffer decode failure does not log raw SDP payload`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions())

        val logs = CopyOnWriteArrayList<String>()
        val sink = LogSink { _, _, msg -> logs.add(msg) }
        Logger.addSink(sink)
        try {
            val secret = "SECRET_SDP_ICE_PWD_12345"
            eventHandlers["sdpOffer"]?.invoke("not-valid-json-$secret")
            advanceUntilIdle()

            assertTrue(
                "SDP decode failure logs must not expose raw payload, got: $logs",
                logs.none { it.contains(secret) }
            )
            assertTrue(
                "Expected length-only decode error log, got: $logs",
                logs.any { it.contains("Failed to decode SDPOfferNotification (length=") }
            )
        } finally {
            Logger.removeSink(sink)
        }
    }

    // =========================================================================
    // PeerConnectionManager resilience RTCConfiguration options
    // =========================================================================

    @Test
    fun `PeerConnectionManager applies continualGathering and backupPingIntervalMs only when resilience is enabled`() {
        mockkStatic(PeerConnectionFactory::class)
        every { PeerConnectionFactory.initialize(any()) } just Runs
        val mockFactory = mockk<PeerConnectionFactory>(relaxed = true)
        val mockBuilder = mockk<PeerConnectionFactory.Builder>(relaxed = true)
        every { PeerConnectionFactory.builder() } returns mockBuilder
        every { mockBuilder.setAudioDeviceModule(any()) } returns mockBuilder
        every { mockBuilder.createPeerConnectionFactory() } returns mockFactory

        val capturedConfigs = mutableListOf<PeerConnection.RTCConfiguration>()
        every {
            mockFactory.createPeerConnection(capture(capturedConfigs), any<PeerConnection.Observer>())
        } returns mockk(relaxed = true)

        // Default (enabled=false): upstream GATHER_ONCE and -1
        PeerConnectionManager(mockContext, RtcOptions()).setupPublishingPeerConnection()
        assertEquals(PeerConnection.ContinualGatheringPolicy.GATHER_ONCE, capturedConfigs[0].continualGatheringPolicy)
        assertEquals(-1, capturedConfigs[0].iceBackupCandidatePairPingInterval)

        // enabled=true with defaults: GATHER_CONTINUALLY and 5_000ms
        PeerConnectionManager(mockContext, RtcOptions(resilience = ResilienceOptions(enabled = true)))
            .setupPublishingPeerConnection()
        assertEquals(PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY, capturedConfigs[1].continualGatheringPolicy)
        assertEquals(5_000, capturedConfigs[1].iceBackupCandidatePairPingInterval)

        // enabled=true, continualGathering only (backupPingIntervalMs=null)
        PeerConnectionManager(
            mockContext,
            RtcOptions(resilience = ResilienceOptions(enabled = true, continualGathering = true, backupPingIntervalMs = null))
        ).setupPublishingPeerConnection()
        assertEquals(PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY, capturedConfigs[2].continualGatheringPolicy)
        assertEquals(-1, capturedConfigs[2].iceBackupCandidatePairPingInterval)

        // enabled=true, backupPingIntervalMs only (continualGathering=false)
        PeerConnectionManager(
            mockContext,
            RtcOptions(resilience = ResilienceOptions(enabled = true, continualGathering = false, backupPingIntervalMs = 8_000))
        ).setupPublishingPeerConnection()
        assertEquals(PeerConnection.ContinualGatheringPolicy.GATHER_ONCE, capturedConfigs[3].continualGatheringPolicy)
        assertEquals(8_000, capturedConfigs[3].iceBackupCandidatePairPingInterval)
    }

    private class FakeLeaveWebSocket(
        private val autoAckCode: Int? = null,
        private val failOnClose: Boolean = false,
        private val failLeaveSend: Boolean = false,
    ) {
        val ws: WebSocketInterface = mockk(relaxed = true)
        var listener: WebSocketEventListener? = null
        val sent = CopyOnWriteArrayList<String>()

        init {
            every { ws.connect(any(), any()) } answers {
                listener = secondArg()
                listener?.onOpen()
            }
            every { ws.send(any()) } answers {
                val msg = firstArg<String>()
                sent.add(msg)
                if (msg.contains("\"method\":\"setMediaPreferences\"")) {
                    val id = Regex("\"id\":\"([^\"]+)\"").find(msg)!!.groupValues[1]
                    listener?.onMessage("""{"jsonrpc":"2.0","id":"$id","result":{"endpointId":"ep-1"}}""")
                    true
                } else if (failLeaveSend && msg.contains("\"method\":\"leave\"")) {
                    false
                } else {
                    true
                }
            }
            every { ws.close(any(), any()) } answers {
                when {
                    failOnClose -> listener?.onFailure(RuntimeException("close failed"))
                    autoAckCode != null -> listener?.onClosed(autoAckCode, "bye")
                }
            }
        }
    }
}
