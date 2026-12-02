package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.SdpOffer
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.BandwidthRTCError
import com.bandwidth.rtc.types.PeerConnectionType
import com.bandwidth.rtc.types.ResilienceOptions
import com.bandwidth.rtc.types.RtcAuthParams
import com.bandwidth.rtc.types.RtcOptions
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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory

class BandwidthRTCProbeTest {

    private lateinit var mockContext: Context
    private lateinit var mockSignaling: SignalingClientInterface
    private lateinit var mockPCManager: PeerConnectionManagerInterface
    private val eventHandlers = mutableMapOf<String, (String) -> Unit>()
    private val authParams = RtcAuthParams(endpointToken = "test-token")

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

    @Test
    fun `keepMediaOnSignalingLoss preserves media and active call on 1006 close`() = runTest {
        val brtc = BandwidthRTC(mockContext, signaling = mockSignaling, peerConnectionManager = mockPCManager, scope = this)
        brtc.callStatsTraceIntervalMs = 0
        brtc.inCallStatsTraceIntervalMs = 0
        var errorCount = 0
        brtc.onError = { errorCount++ }

        brtc.connect(authParams, RtcOptions(resilience = ResilienceOptions(keepMediaOnSignalingLoss = true)))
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
        val brtc = BandwidthRTC(mockContext, signaling = mockSignaling, peerConnectionManager = mockPCManager, scope = this)
        brtc.callStatsTraceIntervalMs = 0
        brtc.inCallStatsTraceIntervalMs = 0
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
    fun `keepActiveCallOnIceDisconnect keeps hasActiveCall on DISCONNECTED and FAILED so restart offers are answered`() = runTest {
        val iceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        every { mockPCManager.onSubscribingIceConnectionStateChange = capture(iceSlot) } just Runs
        coEvery { mockPCManager.handleSubscribeSdpOffer(any(), any(), any()) } returns "restart-answer"

        val brtc = BandwidthRTC(mockContext, signaling = mockSignaling, peerConnectionManager = mockPCManager, scope = this)
        brtc.callStatsTraceIntervalMs = 0
        brtc.inCallStatsTraceIntervalMs = 0
        var remoteDisconnectedCount = 0
        brtc.onRemoteDisconnected = { remoteDisconnectedCount++ }

        brtc.connect(authParams, RtcOptions(resilience = ResilienceOptions(keepActiveCallOnIceDisconnect = true)))

        iceSlot.captured.invoke(PeerConnection.IceConnectionState.DISCONNECTED)
        assertTrue(brtc.hasActiveCall)
        assertEquals(0, remoteDisconnectedCount)

        iceSlot.captured.invoke(PeerConnection.IceConnectionState.FAILED)
        assertTrue("hasActiveCall must remain true on FAILED so ICE restart offers are answered", brtc.hasActiveCall)
        assertEquals(1, remoteDisconnectedCount)

        eventHandlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0\r\na=ice-ufrag:new\r\n","sdpRevision":2}""")
        advanceUntilIdle()

        coVerify(exactly = 1) { mockPCManager.handleSubscribeSdpOffer(any(), 2L, any()) }
        coVerify(exactly = 1) { mockSignaling.answerSdp("restart-answer", "subscribe") }
    }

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

        val brtc = BandwidthRTC(mockContext, signaling = mockSignaling, peerConnectionManager = mockPCManager, scope = this)
        brtc.callStatsTraceIntervalMs = 0
        brtc.inCallStatsTraceIntervalMs = 0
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
        val replacementSig = mockk<SignalingClientInterface>(relaxed = true)
        coEvery { replacementSig.connect(any(), any()) } just Runs
        val brtc = BandwidthRTC(mockContext, signaling = mockSignaling, peerConnectionManager = mockPCManager, scope = this)
        brtc.callStatsTraceIntervalMs = 0
        brtc.inCallStatsTraceIntervalMs = 0
        brtc.signalingFactory = { replacementSig }

        var readyCount = 0
        brtc.onReady = { readyCount++ }
        brtc.connect(authParams, RtcOptions())
        assertEquals(1, readyCount)

        // Replace signaling via probe reconnect
        assertTrue(brtc.debugProbeReconnect(skipSetMediaPreferences = true))

        // Events on the old signaling client must be ignored
        eventHandlers["ready"]?.invoke("""{"endpointId":"ep-old"}""")
        eventHandlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"stale","sdpRevision":9}""")
        advanceUntilIdle()

        assertEquals(1, readyCount)
        coVerify(exactly = 0) { mockPCManager.handleSubscribeSdpOffer("stale", 9L, any()) }
    }

    @Test
    fun `debugAbortSignaling calls abort without leave and leaves isConnected true`() = runTest {
        val brtc = BandwidthRTC(mockContext, signaling = mockSignaling, peerConnectionManager = mockPCManager, scope = this)
        brtc.callStatsTraceIntervalMs = 0
        brtc.inCallStatsTraceIntervalMs = 0
        brtc.connect(authParams, RtcOptions())

        brtc.debugAbortSignaling()

        verify(exactly = 1) { mockSignaling.abort(null) }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `debugPingRpc returns true on reply and false on failure`() = runTest {
        val brtc = BandwidthRTC(mockContext, signaling = mockSignaling, peerConnectionManager = mockPCManager, scope = this)
        brtc.callStatsTraceIntervalMs = 0
        brtc.inCallStatsTraceIntervalMs = 0
        brtc.connect(authParams, RtcOptions())

        coEvery { mockSignaling.pingRpc(any()) } just Runs
        assertTrue(brtc.debugPingRpc())

        coEvery { mockSignaling.pingRpc(any()) } throws BandwidthRTCError.SignalingError("timeout")
        assertFalse(brtc.debugPingRpc())
    }

    @Test
    fun `debugProbeReconnect restores old signaling on failure and cleans up stale old signaling on disconnect`() = runTest {
        val failingSig = mockk<SignalingClientInterface>(relaxed = true)
        coEvery { failingSig.connect(any(), any()) } throws BandwidthRTCError.RpcError(409, "Endpoint already connected")
        val succeedingSig = mockk<SignalingClientInterface>(relaxed = true)
        coEvery { succeedingSig.connect(any(), any()) } just Runs

        val queue = ArrayDeque(listOf(failingSig, succeedingSig))
        val brtc = BandwidthRTC(mockContext, signaling = mockSignaling, peerConnectionManager = mockPCManager, scope = this)
        brtc.callStatsTraceIntervalMs = 0
        brtc.inCallStatsTraceIntervalMs = 0
        brtc.signalingFactory = { queue.removeFirst() }

        brtc.connect(authParams, RtcOptions())

        // First call with retryForMs=0 fails and restores original mockSignaling
        assertFalse(brtc.debugProbeReconnect(skipSetMediaPreferences = true, retryForMs = 0L))
        assertEquals(mockSignaling, brtc.signaling)
        verify(exactly = 1) { failingSig.abort(null) }

        // Second call succeeds and replaces signaling; disconnect aborts the old stale socket
        assertTrue(brtc.debugProbeReconnect(skipSetMediaPreferences = true, retryForMs = 0L))
        assertEquals(succeedingSig, brtc.signaling)
        verify(exactly = 0) { mockSignaling.abort(any()) }

        brtc.disconnect()
        verify(exactly = 1) { mockSignaling.abort(null) }
    }

    @Test
    fun `debugProbeReconnect applyRebuild detaches old PCM callbacks, rebuilds, and answers offers`() = runTest {
        val replacementSig = mockk<SignalingClientInterface>(relaxed = true)
        val replacementPcMgr = mockk<PeerConnectionManagerInterface>(relaxed = true)
        coEvery { replacementSig.connect(any(), any()) } just Runs
        coEvery { replacementSig.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
            endpointId = "ep-1",
            publishSdpOffer = SdpOffer(sdpOffer = "v=0\r\na=ice-ufrag:pub2\r\n"),
            subscribeSdpOffer = SdpOffer(sdpOffer = "v=0\r\na=ice-ufrag:sub2\r\n"),
        )
        coEvery { replacementPcMgr.answerInitialOffer(any(), any()) } returns "rebuilt-answer"
        coEvery { replacementSig.answerSdp(any(), any()) } just Runs

        val brtc = BandwidthRTC(mockContext, signaling = mockSignaling, peerConnectionManager = mockPCManager, scope = this)
        brtc.callStatsTraceIntervalMs = 0
        brtc.inCallStatsTraceIntervalMs = 0
        brtc.signalingFactory = { replacementSig }
        brtc.mediaFactory = { replacementPcMgr }

        brtc.connect(authParams, RtcOptions())

        assertTrue(brtc.debugProbeReconnect(skipSetMediaPreferences = false, applyRebuild = true))

        verify { mockPCManager.onStreamUnavailable = null }
        verify(exactly = 1) { mockPCManager.cleanup() }
        coVerify(exactly = 1) { replacementPcMgr.answerInitialOffer("v=0\r\na=ice-ufrag:pub2\r\n", PeerConnectionType.PUBLISH) }
        coVerify(exactly = 1) { replacementPcMgr.answerInitialOffer("v=0\r\na=ice-ufrag:sub2\r\n", PeerConnectionType.SUBSCRIBE) }
        coVerify(exactly = 1) { replacementSig.answerSdp("rebuilt-answer", "publish") }
        coVerify(exactly = 1) { replacementSig.answerSdp("rebuilt-answer", "subscribe") }
    }

    @Test
    fun `PeerConnectionManager applies continualGathering and backupPingIntervalMs independently`() {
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

        // Default: GATHER_ONCE and -1
        PeerConnectionManager(mockContext, RtcOptions()).setupPublishingPeerConnection()
        assertEquals(PeerConnection.ContinualGatheringPolicy.GATHER_ONCE, capturedConfigs[0].continualGatheringPolicy)
        assertEquals(-1, capturedConfigs[0].iceBackupCandidatePairPingInterval)

        // continualGathering only
        PeerConnectionManager(mockContext, RtcOptions(resilience = ResilienceOptions(continualGathering = true)))
            .setupPublishingPeerConnection()
        assertEquals(PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY, capturedConfigs[1].continualGatheringPolicy)
        assertEquals(-1, capturedConfigs[1].iceBackupCandidatePairPingInterval)

        // backupPingIntervalMs only
        PeerConnectionManager(mockContext, RtcOptions(resilience = ResilienceOptions(backupPingIntervalMs = 5_000)))
            .setupPublishingPeerConnection()
        assertEquals(PeerConnection.ContinualGatheringPolicy.GATHER_ONCE, capturedConfigs[2].continualGatheringPolicy)
        assertEquals(5_000, capturedConfigs[2].iceBackupCandidatePairPingInterval)
    }
}
