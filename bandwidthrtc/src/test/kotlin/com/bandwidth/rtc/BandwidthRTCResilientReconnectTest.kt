package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.network.NetworkMonitorInterface
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.OfferSdpResult
import com.bandwidth.rtc.signaling.rpc.SdpOffer
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.BandwidthRTCError
import com.bandwidth.rtc.types.PeerConnectionType
import com.bandwidth.rtc.types.ReadyMetadata
import com.bandwidth.rtc.types.ResilienceOptions
import com.bandwidth.rtc.types.RtcAuthParams
import com.bandwidth.rtc.types.RtcOptions
import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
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
import org.webrtc.MediaStream
import org.webrtc.PeerConnection

@OptIn(ExperimentalCoroutinesApi::class)
class BandwidthRTCResilientReconnectTest {

    private lateinit var mockContext: Context
    private lateinit var mockPCManager: PeerConnectionManagerInterface
    private lateinit var fakeNetworkMonitor: FakeNetworkMonitor
    private val authParams = RtcAuthParams(endpointToken = "test-token")

    private val reconnectOptions = RtcOptions(
        resilience = ResilienceOptions(
            enabled = true,
            reconnectOnSignalingLoss = true,
            mediaRecoveryBudgetMs = 15_000L,
            wsReconnectBudgetMs = 15_000L,
        )
    )

    @Before
    fun setUp() {
        mockContext = mockk(relaxed = true)
        mockPCManager = mockk(relaxed = true)
        fakeNetworkMonitor = FakeNetworkMonitor()

        coEvery { mockPCManager.answerInitialOffer(any(), any()) } returns "answer-sdp"
        coEvery { mockPCManager.waitForPublishIceConnected() } just Runs
        coEvery { mockPCManager.createPublishOffer() } returns "publish-offer-sdp"
        coEvery { mockPCManager.applyPublishAnswer(any(), any()) } just Runs
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun buildSignaling(
        endpointId: String = "ep-1",
        connectBehavior: suspend () -> Unit = {},
        setPrefsBehavior: (suspend () -> SetMediaPreferencesResult)? = null,
    ): Pair<SignalingClientInterface, MutableMap<String, (String) -> Unit>> {
        val sig = mockk<SignalingClientInterface>(relaxed = true)
        val handlers = mutableMapOf<String, (String) -> Unit>()
        every { sig.onEvent(any(), any()) } answers {
            handlers[firstArg()] = secondArg()
        }
        coEvery { sig.connect(any(), any()) } coAnswers { connectBehavior() }
        coEvery { sig.disconnect() } just Runs
        coEvery { sig.beginDisconnect() } returns null
        coEvery { sig.setMediaPreferences(any()) } coAnswers {
            setPrefsBehavior?.invoke() ?: SetMediaPreferencesResult(
                endpointId = endpointId,
                deviceId = "dev-1",
                publishSdpOffer = SdpOffer(sdpOffer = "v=0\r\na=ice-ufrag:pub-$endpointId\r\n"),
                subscribeSdpOffer = SdpOffer(sdpOffer = "v=0\r\na=ice-ufrag:sub-$endpointId\r\n"),
            )
        }
        coEvery { sig.answerSdp(any(), any()) } just Runs
        coEvery { sig.offerSdp(any(), any()) } returns OfferSdpResult(sdpAnswer = "publish-answer-sdp")
        coEvery { sig.pingRpc(any()) } just Runs
        return sig to handlers
    }

    private fun buildBrtc(
        scope: TestScope,
        signalingClients: List<SignalingClientInterface>,
        pcm: PeerConnectionManagerInterface = mockPCManager,
    ): BandwidthRTC {
        var index = 0
        return BandwidthRTC(
            context = mockContext,
            signaling = null,
            peerConnectionManager = pcm,
            scope = scope,
        ).apply {
            callStatsTraceIntervalMs = 0
            inCallStatsTraceIntervalMs = 0
            resilientReconnectJitterMs = 0L
            monotonicClockMs = { scope.testScheduler.currentTime }
            networkMonitorFactory = { fakeNetworkMonitor }
            signalingFactory = {
                val next = signalingClients.getOrElse(index) { signalingClients.last() }
                index++
                next
            }
        }
    }

    @Test
    fun `1006 reconnects while keeping media across retries, resets PCs without cleanup, republishes, and fires callbacks`() = runTest {
        val (sig1, handlers1) = buildSignaling(endpointId = "ep-1")
        val (sig2, _) = buildSignaling(connectBehavior = { throw BandwidthRTCError.RpcError(409, "Endpoint already connected") })
        val (sig3, _) = buildSignaling(endpointId = "ep-1")

        val localStream = mockk<MediaStream>(relaxed = true) { every { id } returns "local-stream-1" }
        val republishedStream = mockk<MediaStream>(relaxed = true) { every { id } returns "local-stream-1" }
        every { mockPCManager.addLocalTracks(audio = true) } returns localStream
        every { mockPCManager.republishLocalStream("local-stream-1", audio = true) } returns republishedStream

        val brtc = buildBrtc(this, listOf(sig1, sig2, sig3))
        var reconnectingCount = 0
        var reconnectedCount = 0
        val readyEvents = mutableListOf<ReadyMetadata>()
        val errors = mutableListOf<Throwable>()
        brtc.onReconnecting = { reconnectingCount++ }
        brtc.onReconnected = { reconnectedCount++ }
        brtc.onReady = { readyEvents.add(it) }
        brtc.onError = { errors.add(it) }

        brtc.connect(authParams, reconnectOptions)
        brtc.publish(audio = true)
        assertTrue(fakeNetworkMonitor.started)

        // Trigger abnormal close 1006.
        handlers1["close"]?.invoke("1006")
        runCurrent()

        // Attempt 1 (sig2) threw transient 409: existing media MUST still be untouched (no cleanup, no reset yet).
        assertEquals(1, reconnectingCount)
        assertEquals(0, reconnectedCount)
        assertFalse(brtc.isConnected)
        assertTrue(brtc.hasActiveCall)
        verify(exactly = 0) { mockPCManager.cleanup() }
        verify(exactly = 0) { mockPCManager.resetPeerConnections() }

        // Advance 500ms backoff -> attempt 2 (sig3) succeeds, resets PCs in-place, republishes stream.
        advanceTimeBy(500L)
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertTrue(brtc.hasActiveCall)
        assertEquals(1, reconnectingCount)
        assertEquals(1, reconnectedCount)
        assertEquals(2, readyEvents.size)
        assertTrue(errors.isEmpty())
        verify(exactly = 0) { mockPCManager.cleanup() }
        verify(exactly = 1) { mockPCManager.resetPeerConnections() }
        verify(exactly = 1) { mockPCManager.republishLocalStream("local-stream-1", audio = true) }
        coVerify(exactly = 1) { sig3.answerSdp("answer-sdp", "publish") }
        coVerify(exactly = 1) { sig3.answerSdp("answer-sdp", "subscribe") }
        coVerify(exactly = 1) { sig3.offerSdp("publish-offer-sdp", "publish") }
    }

    @Test
    fun `1001 server drain uses resilient reconnect path when reconnectOnSignalingLoss is true`() = runTest {
        val (sig1, handlers1) = buildSignaling()
        val (sig2, _) = buildSignaling()

        val brtc = buildBrtc(this, listOf(sig1, sig2))
        var reconnectingCount = 0
        var reconnectedCount = 0
        brtc.onReconnecting = { reconnectingCount++ }
        brtc.onReconnected = { reconnectedCount++ }

        brtc.connect(authParams, reconnectOptions)
        handlers1["close"]?.invoke("1001")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(1, reconnectingCount)
        assertEquals(1, reconnectedCount)
        verify(exactly = 1) { mockPCManager.resetPeerConnections() }
        verify(exactly = 0) { mockPCManager.cleanup() }
    }

    @Test
    fun `non-retryable close 1000 tears down immediately without reconnecting`() = runTest {
        val (sig1, handlers1) = buildSignaling()
        val (sig2, _) = buildSignaling()

        val brtc = buildBrtc(this, listOf(sig1, sig2))
        var reconnectingCount = 0
        val errors = mutableListOf<Throwable>()
        brtc.onReconnecting = { reconnectingCount++ }
        brtc.onError = { errors.add(it) }

        brtc.connect(authParams, reconnectOptions)
        handlers1["close"]?.invoke("1000")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertFalse(brtc.hasActiveCall)
        assertEquals(0, reconnectingCount)
        assertEquals(1, errors.size)
        assertTrue(fakeNetworkMonitor.stopped)
        verify(exactly = 1) { mockPCManager.cleanup() }
        coVerify(exactly = 0) { sig2.connect(any(), any()) }
    }

    @Test
    fun `fatal 403 InvalidToken aborts resilient reconnect immediately and fires onError once`() = runTest {
        val (sig1, handlers1) = buildSignaling()
        val (sig2, _) = buildSignaling(connectBehavior = { throw BandwidthRTCError.InvalidToken() })
        val (sig3, _) = buildSignaling()

        val brtc = buildBrtc(this, listOf(sig1, sig2, sig3))
        val errors = mutableListOf<Throwable>()
        brtc.onError = { errors.add(it) }

        brtc.connect(authParams, reconnectOptions)
        handlers1["close"]?.invoke("1006")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertFalse(brtc.hasActiveCall)
        assertEquals(1, errors.size)
        assertTrue(errors[0] is BandwidthRTCError.InvalidToken)
        assertTrue(fakeNetworkMonitor.stopped)
        verify(exactly = 1) { mockPCManager.cleanup() }
        coVerify(exactly = 0) { sig3.connect(any(), any()) }
    }

    @Test
    fun `exhausting wsReconnectBudgetMs triggers terminal teardown and fires onError once`() = runTest {
        val (sig1, handlers1) = buildSignaling()
        val (failingSig, _) = buildSignaling(connectBehavior = {
            throw BandwidthRTCError.ConnectionFailed("network unreachable")
        })

        val brtc = buildBrtc(this, listOf(sig1, failingSig))
        val errors = mutableListOf<Throwable>()
        brtc.onError = { errors.add(it) }

        brtc.connect(authParams, reconnectOptions)
        handlers1["close"]?.invoke("1006")

        advanceTimeBy(14_999L)
        runCurrent()
        assertTrue("should still be retrying before 15s budget expires", errors.isEmpty())
        verify(exactly = 0) { mockPCManager.cleanup() }

        advanceTimeBy(1L)
        advanceUntilIdle()
        assertEquals(1, errors.size)
        assertFalse(brtc.isConnected)
        assertFalse(brtc.hasActiveCall)
        assertTrue(fakeNetworkMonitor.stopped)
        verify(exactly = 1) { mockPCManager.cleanup() }
    }

    @Test
    fun `network availability wakes backoff sleep immediately`() = runTest {
        val (sig1, handlers1) = buildSignaling()
        val (sig2, _) = buildSignaling(connectBehavior = { throw BandwidthRTCError.ConnectionFailed("offline") })
        val (sig3, _) = buildSignaling()

        val brtc = buildBrtc(this, listOf(sig1, sig2, sig3)).apply {
            resilientReconnectInitialDelayMs = 4_000L
        }
        var reconnected = false
        brtc.onReconnected = { reconnected = true }

        brtc.connect(authParams, reconnectOptions)
        handlers1["close"]?.invoke("1006")
        runCurrent()

        // Attempt 1 failed and loop is now sleeping 4_000ms.
        assertFalse(reconnected)

        // Advance only 100ms, then notify default network available -> wakes immediately!
        advanceTimeBy(100L)
        fakeNetworkMonitor.emitAvailable()
        advanceUntilIdle()

        assertTrue(reconnected)
        assertTrue(brtc.isConnected)
        assertTrue("should have reconnected well before 4000ms backoff", testScheduler.currentTime < 1_000L)
    }

    @Test
    fun `network change while connected probes pingRpc and aborts into reconnect on failure`() = runTest {
        val (sig1, handlers1) = buildSignaling()
        val (sig2, _) = buildSignaling()

        coEvery { sig1.pingRpc(any()) } throws BandwidthRTCError.SignalingError("ping timeout")
        every { sig1.abort(any()) } answers {
            val code = firstArg<Int?>()
            if (code != null) handlers1["close"]?.invoke(code.toString())
        }

        val brtc = buildBrtc(this, listOf(sig1, sig2))
        var reconnectedCount = 0
        brtc.onReconnected = { reconnectedCount++ }

        brtc.connect(authParams, reconnectOptions)
        fakeNetworkMonitor.emitChanged()
        advanceUntilIdle()

        coVerify(exactly = 1) { sig1.pingRpc(any()) }
        verify(atLeast = 1) { sig1.abort(1006) }
        assertEquals(1, reconnectedCount)
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `network change while connected keeps session when pingRpc succeeds`() = runTest {
        val (sig1, _) = buildSignaling()
        val (sig2, _) = buildSignaling()

        val brtc = buildBrtc(this, listOf(sig1, sig2))
        var reconnectingCount = 0
        brtc.onReconnecting = { reconnectingCount++ }

        brtc.connect(authParams, reconnectOptions)
        fakeNetworkMonitor.emitChanged()
        advanceUntilIdle()

        coVerify(exactly = 1) { sig1.pingRpc(any()) }
        verify(exactly = 0) { sig1.abort(any()) }
        assertEquals(0, reconnectingCount)
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `racing ICE recovery timeout and WS reconnect budget fire onError once`() = runTest {
        val pubIceSlot = slot<(PeerConnection.IceConnectionState) -> Unit>()
        every { mockPCManager.onPublishingIceConnectionStateChange = capture(pubIceSlot) } just Runs

        val (sig1, handlers1) = buildSignaling()
        val (failingSig, _) = buildSignaling(connectBehavior = {
            throw BandwidthRTCError.ConnectionFailed("offline")
        })

        val brtc = buildBrtc(this, listOf(sig1, failingSig))
        val errors = mutableListOf<Throwable>()
        brtc.onError = { errors.add(it) }

        brtc.connect(authParams, reconnectOptions)
        pubIceSlot.captured(PeerConnection.IceConnectionState.DISCONNECTED)
        handlers1["close"]?.invoke("1006")

        advanceTimeBy(15_000L)
        advanceUntilIdle()

        assertEquals(1, errors.size)
        verify(exactly = 1) { mockPCManager.cleanup() }
    }

    @Test
    fun `disconnect during active resilient reconnect stops retries cleanly without callbacks`() = runTest {
        val (sig1, handlers1) = buildSignaling()
        val connectStarted = CompletableDeferred<Unit>()
        val (hangingSig, _) = buildSignaling(connectBehavior = {
            connectStarted.complete(Unit)
            awaitCancellation()
        })

        val brtc = buildBrtc(this, listOf(sig1, hangingSig))
        var reconnectedCount = 0
        val errors = mutableListOf<Throwable>()
        brtc.onReconnected = { reconnectedCount++ }
        brtc.onError = { errors.add(it) }

        brtc.connect(authParams, reconnectOptions)
        handlers1["close"]?.invoke("1006")
        connectStarted.await()

        brtc.disconnect()
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertFalse(brtc.hasActiveCall)
        assertFalse(brtc.lastDisconnectDeliveredLeave)
        assertTrue(fakeNetworkMonitor.stopped)
        assertEquals(0, reconnectedCount)
        assertTrue(errors.isEmpty())
        verify(exactly = 1) { mockPCManager.cleanup() }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ResilienceOptions rejects non-positive wsReconnectBudgetMs`() {
        ResilienceOptions(enabled = true, wsReconnectBudgetMs = 0L)
    }

    private class FakeNetworkMonitor : NetworkMonitorInterface {
        var started = false
        var stopped = false
        private var availableCb: (() -> Unit)? = null
        private var changedCb: (() -> Unit)? = null

        override fun start(onNetworkAvailable: () -> Unit, onNetworkChanged: () -> Unit) {
            started = true
            stopped = false
            availableCb = onNetworkAvailable
            changedCb = onNetworkChanged
        }

        override fun stop() {
            stopped = true
            availableCb = null
            changedCb = null
        }

        fun emitAvailable() {
            availableCb?.invoke()
        }

        fun emitChanged() {
            changedCb?.invoke()
        }
    }
}
