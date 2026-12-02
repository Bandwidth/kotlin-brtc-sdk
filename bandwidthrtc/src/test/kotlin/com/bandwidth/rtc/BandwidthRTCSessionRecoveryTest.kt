package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.media.MixingAudioDevice
import com.bandwidth.rtc.net.NetworkChangeMonitor
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.OfferSdpResult
import com.bandwidth.rtc.signaling.rpc.RecoverSessionParams
import com.bandwidth.rtc.signaling.rpc.RecoverSessionResult
import com.bandwidth.rtc.signaling.rpc.SdpOffer
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.signaling.rpc.SubscribeStreamRef
import com.bandwidth.rtc.types.*
import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import io.mockk.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.webrtc.AudioTrack
import org.webrtc.MediaStream
import org.webrtc.PeerConnection

/**
 * Session recovery: any loss of the gateway connection the application did not ask for is
 * recovered rather than ending the session. Timing runs on the test scheduler's virtual clock.
 */
class BandwidthRTCSessionRecoveryTest {

    private lateinit var context: Context
    private lateinit var sig: SignalingClientInterface
    private lateinit var pcm: PeerConnectionManagerInterface

    private val authParams = RtcAuthParams(endpointToken = "test-token")
    private val handlers = mutableMapOf<String, (String) -> Unit>()
    private val streamAvailable = slot<(MediaStream, List<MediaType>, TrackMetadata?) -> Unit>()
    private val subscribeIce = slot<(PeerConnection.IceConnectionState) -> Unit>()
    private val network = FakeNetworkMonitor()

    private val recovered = RecoverSessionResult(
        endpointId = "ep-1",
        publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer"),
        subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer"),
        recovered = true
    )

    @Before
    fun setUp() {
        context = mockk(relaxed = true)
        sig = mockk(relaxed = true)
        pcm = mockk(relaxed = true)
        every { sig.onEvent(any(), any()) } answers { handlers[firstArg()] = secondArg() }
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult()
        coEvery { sig.offerSdp(any(), any()) } returns OfferSdpResult("answer")
        coEvery { sig.recoverSession(any()) } returns recovered
        coEvery { pcm.createPublishOffer() } returns "offer"
        coEvery { pcm.answerInitialOffer(any(), any()) } returns "answer"
        every { pcm.onStreamAvailable = capture(streamAvailable) } just Runs
        every { pcm.onSubscribingIceConnectionStateChange = capture(subscribeIce) } just Runs
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    // -------------------------------------------------------------------------
    // What starts a recovery
    // -------------------------------------------------------------------------

    @Test
    fun `an abnormal close mid-session is recovered instead of ending the session`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)

        var reported: Throwable? = null
        brtc.onError = { reported = it }

        // 1006: the socket died with no close frame, e.g. a Wi-Fi to cellular handover
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertNull("a recoverable loss must not surface a terminal error", reported)
        assertTrue("the session should be back after the loss", brtc.isConnected)
    }

    @Test
    fun `every close code the application did not ask for starts a recovery`() = runTest {
        for (code in listOf("1000", "1001", "1006", "1011", "9999", "")) {
            val ctx = mockk<Context>(relaxed = true)
            val s = mockk<SignalingClientInterface>(relaxed = true)
            val p = mockk<PeerConnectionManagerInterface>(relaxed = true)
            val h = mutableMapOf<String, (String) -> Unit>()
            every { s.onEvent(any(), any()) } answers { h[firstArg()] = secondArg() }
            coEvery { s.recoverSession(any()) } returns recovered
            val b = BandwidthRTC(context = ctx, signaling = s, peerConnectionManager = p, scope = this)
            b.callStatsTraceIntervalMs = 0
            b.networkMonitor = FakeNetworkMonitor()
            b.connect(authParams)

            h["close"]?.invoke(code)
            advanceUntilIdle()

            assertTrue("code '$code' should be recovered", b.isConnected)
            coVerify(exactly = 1) { s.connect(authParams, null, 1) }
        }
    }

    @Test
    fun `a network change while connected starts a recovery at once`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)

        network.change("default network changed")
        runCurrent()

        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
        // The socket bound to the old network is closed without a leave
        verify(atLeast = 1) { sig.closeWithoutLeave() }
        coVerify(exactly = 0) { sig.disconnect() }
        advanceUntilIdle()
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `reserved close codes 4401 and 4409 end the session without a recovery`() = runTest {
        for (code in listOf("4401", "4409")) {
            val ctx = mockk<Context>(relaxed = true)
            val s = mockk<SignalingClientInterface>(relaxed = true)
            val p = mockk<PeerConnectionManagerInterface>(relaxed = true)
            val h = mutableMapOf<String, (String) -> Unit>()
            every { s.onEvent(any(), any()) } answers { h[firstArg()] = secondArg() }
            val b = BandwidthRTC(context = ctx, signaling = s, peerConnectionManager = p, scope = this)
            b.callStatsTraceIntervalMs = 0
            b.networkMonitor = FakeNetworkMonitor()
            b.connect(authParams)
            var reported: Throwable? = null
            b.onError = { reported = it }

            h["close"]?.invoke(code)
            advanceUntilIdle()

            assertFalse(b.isConnected)
            assertNotNull("code $code should surface an error", reported)
            coVerify(exactly = 0) { s.recoverSession(any()) }
            coVerify(exactly = 1) { s.connect(any(), any(), any()) }
        }
    }

    @Test
    fun `no recovery after an application initiated disconnect`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.disconnect()

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        coVerify(exactly = 0) { sig.recoverSession(any()) }
    }

    // -------------------------------------------------------------------------
    // One recovery attempt
    // -------------------------------------------------------------------------

    @Test
    fun `a recovery connect sends recover=N and recoverSession first, with the stream ids held`() = runTest {
        every { pcm.remoteStreamRefs() } returns listOf(SubscribeStreamRef(streamId = "remote-1", mid = "1"))
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.publish(audio = true)
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        val params = slot<RecoverSessionParams>()
        coVerifyOrder {
            sig.connect(authParams, null, 1)
            sig.recoverSession(capture(params))
            sig.answerSdp("answer", "publish")
            sig.answerSdp("answer", "subscribe")
        }
        assertEquals(1, params.captured.attempt)
        assertEquals(listOf("local-1"), params.captured.publishStreamIds)
        assertEquals(listOf(SubscribeStreamRef("remote-1", "1")), params.captured.subscribeStreams)
        // setMediaPreferences is not sent on a recovery socket
        coVerify(exactly = 0) { sig.setMediaPreferences(any()) }
    }

    @Test
    fun `a recovery keeps the media factory and rebuilds the peer connections`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.publish(audio = true)
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        verify(exactly = 0) { pcm.cleanup() }
        verify(exactly = 1) { pcm.closePeerConnections() }
        // New peer connections, offers answered, both connected, local stream offered again
        verify(exactly = 1) { pcm.setupPublishingPeerConnection() }
        verify(exactly = 1) { pcm.setupSubscribingPeerConnection() }
        coVerify(exactly = 1) { pcm.waitForIceConnected() }
        verify(exactly = 1) { pcm.republishLocalStream("local-1", true) }
        coVerify(exactly = 1) { sig.offerSdp(any(), "publish") }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `a recovered session does not report itself ready again`() = runTest {
        val brtc = buildBrtc(this)
        var readyCount = 0
        brtc.onReady = { readyCount++ }
        brtc.connect(authParams)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(1, readyCount)
    }

    // -------------------------------------------------------------------------
    // Attempts, window and the fresh connection
    // -------------------------------------------------------------------------

    @Test
    fun `refusals during recovery are retried once per interval until the window ends`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 5_000, recoveryAttemptIntervalMs = 1_000))
        // A bad token is refused before the upgrade: a failed attempt, not a reason to stop early
        coEvery { sig.connect(any(), any(), any()) } throws BandwidthRTCError.InvalidToken()

        handlers["close"]?.invoke("1006")
        runCurrent()
        coVerify(exactly = 1) { sig.connect(any(), any(), 1) }

        advanceTimeBy(999)
        runCurrent()
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        advanceTimeBy(1)
        runCurrent()
        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }

        advanceUntilIdle()
        // Attempts started at 0, 1, 2, 3 and 4 seconds; the window ends at 5
        for (n in 1..5) {
            coVerify(exactly = 1) { sig.connect(any(), any(), n) }
        }
        coVerify(exactly = 0) { sig.connect(any(), any(), 6) }
    }

    @Test
    fun `abandons an attempt whose socket has not opened when the window ends`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        // The first attempt's socket never opens
        coEvery { sig.connect(any(), any(), 1) } coAnswers { awaitCancellation() }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        advanceTimeBy(19_999)
        runCurrent()
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }

        advanceTimeBy(1)
        runCurrent()

        // The hung socket is closed and the fresh connection starts at once, with no pause
        verify(atLeast = 2) { sig.closeWithoutLeave() }
        coVerify(exactly = 1) { sig.connect(authParams, null, null) }
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        advanceUntilIdle()
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `never abandons an attempt whose socket opened and awaits the recoverSession reply`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } coAnswers {
            delay(30_000)
            recovered
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceTimeBy(20_001)
        runCurrent()
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }

        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
    }

    @Test
    fun `an open attempt that fails after the window gets the pause, then the fresh connection`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } coAnswers {
            delay(25_000)
            throw BandwidthRTCError.WebSocketDisconnected()
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceTimeBy(25_999)
        runCurrent()
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }

        advanceTimeBy(1)
        runCurrent()

        coVerify(exactly = 1) { sig.connect(authParams, null, null) }
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
    }

    @Test
    fun `cannotRecover ends the attempts and makes one fresh connection`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        var readyCount = 0
        brtc.onReady = { readyCount++ }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.recoverSession(any()) }
        // The fresh connection: no recover param, setMediaPreferences as on a first connect
        coVerify(exactly = 1) { sig.connect(authParams, null, null) }
        coVerify(exactly = 1) { sig.setMediaPreferences(any()) }
        assertTrue(brtc.isConnected)
        assertEquals("the fresh session is a new session", 1, readyCount)
    }

    @Test
    fun `a gateway that does not know recoverSession gets the fresh connection`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } throws BandwidthRTCError.RpcError(-32601, "Method not found")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(exactly = 1) { sig.connect(authParams, null, null) }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `a failed fresh connection is reported once as a terminal error`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
        coEvery { sig.connect(any(), any(), any()) } throws BandwidthRTCError.ConnectionFailed("network down")
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertEquals(1, reported.size)
        assertTrue(reported.single() is BandwidthRTCError.ConnectionFailed)
        verify(atLeast = 1) { pcm.cleanup() }
    }

    // -------------------------------------------------------------------------
    // Stream continuity
    // -------------------------------------------------------------------------

    @Test
    fun `a stream that survives keeps the application's object and is not reported again`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        val unavailable = mutableListOf<String>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.onStreamRecovered = { recoveredEvents.add(it) }
        brtc.onStreamUnavailable = { unavailable.add(it) }
        brtc.connect(authParams)

        val original = mockStream("call-1", trackIds = listOf("old-track"))
        streamAvailable.captured(original, listOf(MediaType.AUDIO), TrackMetadata(from = "+15551234567"))
        assertEquals(1, available.size)

        val fresh = mockStream("call-1", trackIds = listOf("new-track"))
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(fresh, listOf(MediaType.AUDIO), null)
            "answer"
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals("no second onStreamAvailable", 1, available.size)
        assertEquals(1, recoveredEvents.size)
        assertSame(available.single(), recoveredEvents.single().stream)
        assertEquals(mapOf("old-track" to "new-track"), recoveredEvents.single().trackIds)
        verify { original.removeTrack(any<AudioTrack>()) }
        verify { original.addTrack(any<AudioTrack>()) }
        assertTrue(unavailable.isEmpty())
    }

    @Test
    fun `a stream whose call ended during the outage is reported ended after recovery`() = runTest {
        val brtc = buildBrtc(this)
        val unavailable = mutableListOf<String>()
        brtc.onStreamUnavailable = { unavailable.add(it) }
        brtc.connect(authParams)
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)

        // The new subscribe offer brings nothing back
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("call-1"), unavailable)
    }

    @Test
    fun `call streams are reported ended before the fresh connection`() = runTest {
        val brtc = buildBrtc(this)
        val unavailable = mutableListOf<String>()
        brtc.onStreamUnavailable = { unavailable.add(it) }
        brtc.connect(authParams)
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(listOf("call-1"), unavailable)
    }

    // -------------------------------------------------------------------------
    // The active call flag
    // -------------------------------------------------------------------------

    @Test
    fun `a transient ICE disconnect during recovery does not clear the active call`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { pcm.waitForIceConnected() } coAnswers {
            // The old subscribing peer reports its drop while the recovery is still running
            subscribeIce.captured(PeerConnection.IceConnectionState.DISCONNECTED)
        }
        var remoteDisconnected = false
        brtc.onRemoteDisconnected = { remoteDisconnected = true }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertTrue(brtc.hasActiveCall)
        assertFalse(remoteDisconnected)
    }

    // -------------------------------------------------------------------------
    // Application actions during a recovery
    // -------------------------------------------------------------------------

    @Test
    fun `a hang-up during recovery is delivered once the session is back`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")

        handlers["close"]?.invoke("1006")
        runCurrent()
        val hangup = async { brtc.hangupConnection("+15551234567", EndpointType.PHONE_NUMBER) }
        runCurrent()
        coVerify(exactly = 0) { sig.hangupConnection(any(), any()) }

        advanceUntilIdle()

        assertEquals("ok", hangup.await().result)
        coVerify(exactly = 1) { sig.hangupConnection("+15551234567", EndpointType.PHONE_NUMBER) }
    }

    @Test
    fun `DTMF sent during recovery is delivered once the session is back`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")

        handlers["close"]?.invoke("1006")
        runCurrent()
        brtc.sendDtmf("5")
        verify(exactly = 0) { pcm.sendDtmf(any(), any(), any()) }

        advanceUntilIdle()

        verify(exactly = 1) { pcm.sendDtmf("5", 100, 50) }
    }

    @Test
    fun `publish during recovery waits for the session`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")

        handlers["close"]?.invoke("1006")
        runCurrent()
        val published = async { brtc.publish(audio = true) }
        runCurrent()
        verify(exactly = 0) { pcm.addLocalTracks(any()) }

        advanceUntilIdle()

        assertEquals("local-1", published.await().streamId)
    }

    @Test
    fun `disconnect during recovery rejects waiting actions and leaves once the session is back`() = runTest {
        val mixing = mockk<MixingAudioDevice>(relaxed = true)
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.mixingDevice = mixing
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")

        handlers["close"]?.invoke("1006")
        runCurrent()
        val hangup = async { runCatching { brtc.hangupConnection("x", EndpointType.CALL_ID) } }
        runCurrent()
        val disconnect = launch { brtc.disconnect() }
        runCurrent()

        assertTrue(hangup.await().exceptionOrNull() is BandwidthRTCError.NotConnected)
        verify { mixing.setMicrophoneMute(true) }

        advanceUntilIdle()
        disconnect.join()

        // The second attempt recovered the session; the leave then went out on it
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(exactly = 1) { sig.disconnect() }
        coVerify(exactly = 0) { sig.hangupConnection(any(), any()) }
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `disconnect during a recovery that fails makes no fresh connection`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
        coEvery { sig.connect(any(), any(), any()) } throws BandwidthRTCError.ConnectionFailed("network down")
        var reported: Throwable? = null
        brtc.onError = { reported = it }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        val disconnect = launch { brtc.disconnect() }
        advanceUntilIdle()
        disconnect.join()

        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        assertNull(reported)
        assertFalse(brtc.isConnected)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun buildBrtc(scope: CoroutineScope): BandwidthRTC =
        BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = scope).also {
            it.callStatsTraceIntervalMs = 0
            it.inCallStatsTraceIntervalMs = 0
            it.networkMonitor = network
        }

    private fun mockStream(id: String, trackIds: List<String> = emptyList()): MediaStream {
        val stream = mockk<MediaStream>(relaxed = true)
        every { stream.id } returns id
        val tracks = trackIds.map { trackId ->
            mockk<AudioTrack>(relaxed = true).also { every { it.id() } returns trackId }
        }
        // audioTracks is a public final Java field, which a mock leaves unset
        val field = MediaStream::class.java.getDeclaredField("audioTracks")
        field.isAccessible = true
        field.set(stream, tracks.toMutableList())
        return stream
    }

    private class FakeNetworkMonitor : NetworkChangeMonitor {
        private var onChange: ((String) -> Unit)? = null
        override fun start(onChange: (String) -> Unit) {
            this.onChange = onChange
        }
        override fun stop() {
            onChange = null
        }
        fun change(reason: String) {
            onChange?.invoke(reason)
        }
    }
}
