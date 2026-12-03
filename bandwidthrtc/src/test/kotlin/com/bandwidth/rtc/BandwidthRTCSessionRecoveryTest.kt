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
import kotlinx.coroutines.cancel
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
import org.webrtc.MediaStreamTrack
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
    private val heartbeat = slot<() -> Unit>()
    private val streamUnavailableSlot = slot<(String) -> Unit>()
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
        pcm.stubStreamContainers()
        every { sig.onEvent(any(), any()) } answers { handlers[firstArg()] = secondArg() }
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult()
        coEvery { sig.offerSdp(any(), any()) } returns OfferSdpResult("answer")
        coEvery { sig.recoverSession(any()) } returns recovered
        coEvery { pcm.createPublishOffer() } returns "offer"
        coEvery { pcm.answerInitialOffer(any(), any()) } returns "answer"
        every { pcm.onStreamAvailable = capture(streamAvailable) } just Runs
        every { pcm.onSubscribingIceConnectionStateChange = capture(subscribeIce) } just Runs
        every { pcm.onHeartbeat = capture(heartbeat) } just Runs
        every { pcm.onStreamUnavailable = capture(streamUnavailableSlot) } just Runs
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    // -------------------------------------------------------------------------
    // What starts a recovery
    // -------------------------------------------------------------------------

    @Test
    fun `R-01 R-40 an abnormal close mid-session is recovered instead of ending the session`() = runTest {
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
    fun `R-02 R-03 R-04 every close code the application did not ask for starts a recovery`() = runTest {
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
            b.clock = { testScheduler.currentTime }
            b.connect(authParams)

            h["close"]?.invoke(code)
            advanceUntilIdle()

            assertTrue("code '$code' should be recovered", b.isConnected)
            coVerify(exactly = 1) { s.connect(authParams, null, 1) }
        }
    }

    @Test
    fun `R-15 R-80 a new default network while connected starts a recovery at once`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available") }
        brtc.onStreamUnavailable = { events.add("unavailable") }
        brtc.onStreamRecovered = { events.add("recovered") }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            "answer"
        }

        network.change("default network changed")
        runCurrent()

        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
        // The socket bound to the old network is closed without a leave
        verify(atLeast = 1) { sig.closeWithoutLeave() }
        coVerify(exactly = 0) { sig.disconnect() }
        advanceUntilIdle()
        assertTrue(brtc.isConnected)
        assertEquals("SA 0 / SU 0 / SR 1 across the handover", listOf("available", "recovered"), events)
    }

    @Test
    fun `R-05 R-06 reserved close codes 4401 and 4409 end the session without a recovery`() = runTest {
        for (code in listOf("4401", "4409")) {
            val ctx = mockk<Context>(relaxed = true)
            val s = mockk<SignalingClientInterface>(relaxed = true)
            val p = mockk<PeerConnectionManagerInterface>(relaxed = true)
            val h = mutableMapOf<String, (String) -> Unit>()
            every { s.onEvent(any(), any()) } answers { h[firstArg()] = secondArg() }
            val b = BandwidthRTC(context = ctx, signaling = s, peerConnectionManager = p, scope = this)
            b.callStatsTraceIntervalMs = 0
            b.networkMonitor = FakeNetworkMonitor()
            b.clock = { testScheduler.currentTime }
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
    fun `R-13 no recovery after an application initiated disconnect`() = runTest {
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
    fun `R-20 R-92 R-93 a recovery connect sends recover=N and recoverSession first, with the stream ids held`() = runTest {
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
    fun `R-21 a recovery keeps the media factory and the captured track, rebuilds the peers and offers the stream once`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.publish(audio = true)
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        verify(exactly = 0) { pcm.cleanup() }
        verify(exactly = 1) { pcm.closePeerConnections(retainSubscribing = true) }
        // New peer connections, offers answered, both connected, local stream offered again
        verify(exactly = 1) { pcm.setupPublishingPeerConnection() }
        verify(exactly = 1) { pcm.setupSubscribingPeerConnection() }
        coVerify(exactly = 1) { pcm.waitForIceConnected() }
        verify(exactly = 1) { pcm.republishLocalStream("local-1", true) }
        coVerify(exactly = 1) { sig.offerSdp(any(), "publish") }
        // The captured microphone track is reused: no second capture
        verify(exactly = 1) { pcm.addLocalTracks(any()) }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-20 a recovered session does not report itself ready again, even when the gateway announces it during the rebuild`() = runTest {
        val brtc = buildBrtc(this)
        var readyCount = 0
        brtc.onReady = { readyCount++ }
        brtc.connect(authParams)
        // The gateway sends ready on the recovery socket as soon as both rebuilt peers connect
        coEvery { pcm.waitForIceConnected() } coAnswers { handlers["ready"]?.invoke("""{"endpointId":"ep-1"}""") }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 1) { pcm.waitForIceConnected() }
        assertEquals(1, readyCount)
    }

    // -------------------------------------------------------------------------
    // Attempts, window and the fresh connection
    // -------------------------------------------------------------------------

    @Test
    fun `R-45 R-51 G18 refusals during recovery are retried once per interval until the window ends`() = runTest {
        val brtc = buildBrtc(this)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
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
        // Then the fresh phase, refused the same way: a try every second for the 50 s fresh
        // window (G18), then one terminal error. The first connect also had no recover value.
        coVerify(exactly = 51) { sig.connect(any(), any(), null) }
        val error = reported.single() as BandwidthRTCError
        assertTrue(error.terminal)
        assertEquals(BandwidthRTCErrorCode.CONNECTION_LOST, error.errorCode)
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-46 abandons an attempt whose socket has not opened when the window ends`() = runTest {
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
    fun `R-47 never abandons an attempt whose socket opened and awaits the recoverSession reply`() = runTest {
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
    fun `R-47 an open attempt that fails after the window gets the pause, then the fresh connection`() = runTest {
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
    fun `R-42 R-54 cannotRecover ends the attempts and makes one fresh connection`() = runTest {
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
    fun `R-43 a gateway that does not know recoverSession gets the fresh connection`() = runTest {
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
    fun `R-55 a failed fresh connection is reported once as a terminal error`() = runTest {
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
    fun `R-22 a stream that survives keeps the application's object and is not reported again`() = runTest {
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
        assertEquals("call-1", recoveredEvents.single().streamId)
        // The facade is the SDK's container, never the peer's own stream, and now holds the new track
        val facade = available.single().mediaStream
        assertNotSame(original, facade)
        assertEquals(listOf("new-track"), facade.audioTracks.map { it.id() })
        assertTrue(unavailable.isEmpty())
    }

    /**
     * The proof the facade holds: an endpoint in a call loses its connection and is recovered on
     * new peer connections, and the application sees nothing but one recovered event per stream.
     */
    @Test
    fun `R-22 R-23 in a call, a recovery on new peers keeps every stream facade and reports each recovered once`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val unavailable = mutableListOf<String>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.onStreamUnavailable = { unavailable.add(it) }
        brtc.onStreamRecovered = { recoveredEvents.add(it) }
        brtc.connect(authParams)

        // In a call with two remote streams
        val callA = liveStream("call-a", "a-old")
        val callB = liveStream("call-b", "b-old")
        streamAvailable.captured(callA, listOf(MediaType.AUDIO), TrackMetadata(from = "+15550000001"))
        streamAvailable.captured(callB, listOf(MediaType.AUDIO), TrackMetadata(from = "+15550000002"))
        val facadeA = available[0]
        val facadeB = available[1]
        assertTrue(brtc.hasActiveCall)

        // The new subscribing peer connection delivers both streams again, on new tracks
        val newA = liveStream("call-a", "a-new")
        val newB = liveStream("call-b", "b-new")
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(newA, listOf(MediaType.AUDIO), null)
            streamAvailable.captured(newB, listOf(MediaType.AUDIO), null)
            "answer"
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        // Recovered on new peers, not by a fresh connection: the only plain connect is the first one
        verify(exactly = 1) { pcm.closePeerConnections(retainSubscribing = true) }
        verify(exactly = 1) { pcm.setupSubscribingPeerConnection() }
        coVerify(exactly = 1) { sig.connect(any(), any(), null) }
        assertTrue(brtc.isConnected)
        assertTrue(brtc.hasActiveCall)

        assertEquals("onStreamAvailable exactly once per stream in total", 2, available.size)
        assertTrue("no onStreamUnavailable", unavailable.isEmpty())
        assertEquals("one recovered event per stream", listOf("call-a", "call-b"), recoveredEvents.map { it.stream.streamId })
        assertSame(facadeA, recoveredEvents[0].stream)
        assertSame(facadeB, recoveredEvents[1].stream)
        assertEquals(mapOf("a-old" to "a-new"), recoveredEvents[0].trackIds)
        assertEquals(mapOf("b-old" to "b-new"), recoveredEvents[1].trackIds)

        // The application's objects are the SDK's containers and now carry the new, live tracks
        assertNotSame(callA, facadeA.mediaStream)
        assertEquals(listOf("a-new"), facadeA.mediaStream.audioTracks.map { it.id() })
        assertEquals(listOf("b-new"), facadeB.mediaStream.audioTracks.map { it.id() })
        assertTrue(facadeA.mediaStream.audioTracks.all { it.state() == MediaStreamTrack.State.LIVE })
    }

    /**
     * Facade contract point 7: the old subscribing peer keeps feeding the facade through the outage,
     * and its track leaves only once the new peer's track is in.
     */
    @Test
    fun `R-22 the facade keeps the old track until the new subscribing peer has delivered its own`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t-old"), listOf(MediaType.AUDIO), null)
        val facade = available.single().mediaStream

        var tracksWhenNewPeerAnswered: List<String>? = null
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            tracksWhenNewPeerAnswered = facade.audioTracks.map { it.id() }
            streamAvailable.captured(liveStream("call-1", "t-new"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        var tracksWhenOldPeerClosed: List<String>? = null
        every { pcm.closeRetiredSubscribing() } answers { tracksWhenOldPeerClosed = facade.audioTracks.map { it.id() } }
        // The recovery socket takes a moment to open, so there is an outage to look into
        coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }

        handlers["close"]?.invoke("1006")
        runCurrent()
        assertEquals("the outage does not empty the facade", listOf("t-old"), facade.audioTracks.map { it.id() })

        advanceUntilIdle()

        assertEquals(listOf("t-old"), tracksWhenNewPeerAnswered)
        assertEquals("the old peer is closed only once the new track is in", listOf("t-new"), tracksWhenOldPeerClosed)
        verify(exactly = 1) { pcm.closePeerConnections(retainSubscribing = true) }
        verify(exactly = 1) { pcm.closeRetiredSubscribing() }
        assertEquals(listOf("t-new"), facade.audioTracks.map { it.id() })
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-49 an attempt that fails after swapping a track is undone, and the next maps from the track the app last saw`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.onStreamRecovered = { recoveredEvents.add(it) }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        val facade = available.single().mediaStream

        var attempt = 0
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            attempt++
            streamAvailable.captured(liveStream("call-1", "t${attempt + 1}"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        // recovered: true on the first attempt, but its peers never connect
        var waits = 0
        coEvery { pcm.waitForIceConnected() } coAnswers {
            waits++
            if (waits == 1) {
                throw BandwidthRTCError.ConnectionFailed("peers did not connect")
            }
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
        coVerify(exactly = 1) { sig.connect(authParams, null, 2) }
        assertEquals(1, available.size)
        assertEquals("one recovered event, from the successful attempt", 1, recoveredEvents.size)
        assertSame(available.single(), recoveredEvents.single().stream)
        assertEquals("from the track the app last saw to the newest", mapOf("t1" to "t3"), recoveredEvents.single().trackIds)
        assertEquals(listOf("t3"), facade.audioTracks.map { it.id() })
    }

    @Test
    fun `R-27 a known stream renegotiated onto new tracks outside a recovery is rewired silently`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.onStreamRecovered = { recoveredEvents.add(it) }
        brtc.connect(authParams)
        val original = liveStream("call-1", "t-old")
        streamAvailable.captured(original, listOf(MediaType.AUDIO), null)

        val renegotiated = liveStream("call-1", "t-new")
        streamAvailable.captured(renegotiated, listOf(MediaType.AUDIO), null)
        // The same tracks reported again change nothing
        streamAvailable.captured(renegotiated, listOf(MediaType.AUDIO), null)

        // As in the JavaScript SDK: no second onStreamAvailable and no event, the facade just
        // carries the new track
        assertEquals(1, available.size)
        assertTrue(recoveredEvents.isEmpty())
        assertEquals(listOf("t-new"), available.single().mediaStream.audioTracks.map { it.id() })
    }

    // -------------------------------------------------------------------------
    // Heartbeat watchdog
    // -------------------------------------------------------------------------

    @Test
    fun `R-10 the heartbeat watchdog is not armed before the first gateway PING`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)

        advanceTimeBy(60_000)
        runCurrent()

        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-09 steady PINGs keep the session and silence after the last PING is a lost connection`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)

        repeat(10) {
            heartbeat.captured()
            advanceTimeBy(3_000)
            runCurrent()
        }
        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }

        // The last PING came 3 s ago; the watchdog fires 10 s after it
        advanceTimeBy(6_999)
        runCurrent()
        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
        advanceTimeBy(1)
        runCurrent()

        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
        verify(atLeast = 1) { sig.closeWithoutLeave() }
    }

    @Test
    fun `R-95 a heartbeat timeout of zero turns the watchdog off`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions(heartbeatTimeoutMs = 0))

        heartbeat.captured()
        advanceTimeBy(60_000)
        runCurrent()

        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
    }

    @Test
    fun `R-24 a stream whose call ended during the outage is reported ended after recovery`() = runTest {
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
    fun `R-42 call streams are reported ended before the fresh connection`() = runTest {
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
    fun `R-12 a transient ICE disconnect during recovery does not clear the active call`() = runTest {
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
    fun `R-60 a hang-up during recovery is delivered once the session is back`() = runTest {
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
    fun `R-63 DTMF sent during recovery is delivered once the session is back`() = runTest {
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
    fun `R-61 publish during recovery waits for the session`() = runTest {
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
        // Nothing was published before, so the only offer is the one adding the new stream
        coVerify(exactly = 1) { sig.offerSdp(any(), "publish") }
        coVerifyOrder {
            sig.recoverSession(any())
            pcm.waitForIceConnected()
            pcm.addLocalTracks(true)
            sig.offerSdp(any(), "publish")
        }
    }

    @Test
    fun `R-66 disconnect during recovery returns at once, rejects waiting actions and leaves once the session is back`() = runTest {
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
        assertTrue("disconnect() returns at once", disconnect.isCompleted)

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
    fun `R-67 disconnect during a recovery that fails makes no fresh connection`() = runTest {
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
    // G6 / G6a: attempt count, ready, the fresh connection's bound, wall clock
    // -------------------------------------------------------------------------

    @Test
    fun `R-50 R-92 the recover count runs on across losses and starts again only after a fresh connection`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val params = mutableListOf<RecoverSessionParams>()
        coEvery { sig.recoverSession(capture(params)) } returns recovered

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
        coVerify(exactly = 1) { sig.connect(authParams, null, 2) }
        assertEquals(listOf(1, 2), params.map { it.attempt })

        // The third loss cannot be recovered: REC(3), then the fresh connection, a new session
        coEvery { sig.recoverSession(capture(params)) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        coVerify(exactly = 1) { sig.connect(authParams, null, 3) }
        coVerify(exactly = 2) { sig.connect(authParams, null, null) }

        // The new session counts from 1 again
        coEvery { sig.recoverSession(capture(params)) } returns recovered
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        coVerify(exactly = 2) { sig.connect(authParams, null, 1) }
        assertEquals(listOf(1, 2, 3, 1), params.map { it.attempt })
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-92 connect() after a disconnect starts the recover count again`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        brtc.disconnect()

        brtc.connect(authParams)
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 2) { sig.connect(authParams, null, 1) }
        coVerify(exactly = 0) { sig.connect(authParams, null, 2) }
    }

    @Test
    fun `R-20 a gateway ready on a recovery socket is not forwarded to the application`() = runTest {
        val brtc = buildBrtc(this)
        var readyCount = 0
        brtc.onReady = { readyCount++ }
        brtc.connect(authParams)
        assertEquals(1, readyCount)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        // The gateway announces ready once the rebuilt peers connect
        handlers["ready"]?.invoke("""{"endpointId":"ep-1"}""")
        advanceUntilIdle()

        assertEquals("ready fires 0 times on a recovered session", 1, readyCount)
    }

    @Test
    fun `R-56 R-96 G18 a fresh try whose socket has not opened when the fresh window ends is abandoned and ends the session`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        coEvery { sig.connect(any(), any(), null) } coAnswers { awaitCancellation() }
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        coVerify(exactly = 1) { sig.connect(authParams, null, null) }

        // Bounded by the fresh window (G18), not the recovery window
        advanceTimeBy(49_999)
        runCurrent()
        assertTrue(reported.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        advanceUntilIdle()

        assertEquals(1, reported.size)
        val error = reported.single() as BandwidthRTCError
        assertTrue(error.terminal)
        assertEquals(BandwidthRTCErrorCode.CONNECTION_LOST, error.errorCode)
        assertFalse(brtc.isConnected)
        coVerify(exactly = 1) { sig.connect(any(), any(), null) }
    }

    @Test
    fun `R-85 a window that ended while the app was suspended goes straight to the fresh connection`() = runTest {
        val brtc = buildBrtc(this)
        val unavailable = mutableListOf<String>()
        brtc.onStreamUnavailable = { unavailable.add(it) }
        brtc.connect(authParams)
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("offline")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        coVerify(exactly = 1) { sig.connect(any(), any(), 1) }

        // The process is frozen for 25 s: elapsed real time moves on, coroutine time does not
        suspendedMs = 25_000
        advanceTimeBy(1_000)
        runCurrent()
        advanceUntilIdle()

        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        coVerify(exactly = 1) { sig.connect(authParams, null, null) }
        assertEquals("streams are reported ended before the fresh connection", listOf("call-1"), unavailable)
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-84 heartbeat silence is judged on elapsed real time after a suspension`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        heartbeat.captured()

        // Frozen for 11 s between two ticks of coroutine time
        suspendedMs = 11_000
        advanceTimeBy(1_000)
        runCurrent()

        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
    }

    // -------------------------------------------------------------------------
    // Errors: republish after the session is back, and the terminal flag
    // -------------------------------------------------------------------------

    @Test
    fun `R-28 R-96 a republish that fails after a recovery is one non-terminal error and the session stays up`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        val reported = mutableListOf<Throwable>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        brtc.onError = { reported.add(it) }
        brtc.onStreamRecovered = { recoveredEvents.add(it) }
        brtc.connect(authParams)
        brtc.publish(audio = true)
        streamAvailable.captured(liveStream("call-1", "t-old"), listOf(MediaType.AUDIO), null)
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t-new"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        coEvery { sig.offerSdp(any(), "publish") } throws BandwidthRTCError.SignalingError("offer rejected")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(1, recoveredEvents.size)
        assertEquals(1, reported.size)
        val error = reported.single() as BandwidthRTCError
        assertFalse(error.terminal)
        assertEquals(BandwidthRTCErrorCode.REPUBLISH_FAILED, error.errorCode)
        // Not a failed attempt: no second recovery connect, no fresh connection
        coVerify(exactly = 1) { sig.offerSdp(any(), "publish") }
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
    }

    @Test
    fun `R-28 R-96 a republish that fails after the fresh connection is one non-terminal error and the session stays up`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        brtc.connect(authParams)
        brtc.publish(audio = true)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        coEvery { sig.offerSdp(any(), "publish") } throws BandwidthRTCError.SignalingError("offer rejected")

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(1, reported.size)
        val error = reported.single() as BandwidthRTCError
        assertFalse(error.terminal)
        assertEquals(BandwidthRTCErrorCode.REPUBLISH_FAILED, error.errorCode)
    }

    @Test
    fun `R-05 R-06 R-96 a reserved close code reports each call stream ended, then one terminal error`() = runTest {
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

            assertEquals("code $code", listOf("unavailable call-1", "error"), events)
            val e = error as BandwidthRTCError
            assertTrue(e.terminal)
            assertEquals(BandwidthRTCErrorCode.CONNECTION_CLOSED, e.errorCode)
            assertFalse(brtc.isConnected)
        }
    }

    @Test
    fun `R-82 R-96 G18 offline past the recovery window and the fresh window ends the streams, then one terminal error`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        val reported = mutableListOf<Throwable>()
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = {
            events.add("error")
            reported.add(it)
        }
        brtc.connect(authParams)
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)
        coEvery { sig.connect(any(), any(), any()) } throws BandwidthRTCError.ConnectionFailed("offline")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(listOf("unavailable call-1", "error"), events)
        // Offline for the recovery window and then the 50 s fresh window: a fresh try every second (G18)
        coVerify(exactly = 50) { sig.connect(any(), any(), null) }
        val error = reported.single() as BandwidthRTCError
        assertTrue(error.terminal)
        assertEquals(BandwidthRTCErrorCode.CONNECTION_LOST, error.errorCode)
        assertFalse(brtc.isConnected)
    }

    // -------------------------------------------------------------------------
    // G6a: what happens to actions queued during a recovery
    // -------------------------------------------------------------------------

    @Test
    fun `R-73 queued call-bound actions are rejected after the fresh connection and never sent`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")

        handlers["close"]?.invoke("1006")
        runCurrent()
        val hangup = async { runCatching { brtc.hangupConnection("x", EndpointType.CALL_ID) } }
        val accept = async { runCatching { brtc.acceptStream() } }
        val decline = async { runCatching { brtc.declineStream() } }
        brtc.sendDtmf("5")
        runCurrent()

        advanceUntilIdle()

        assertTrue("the fresh connection succeeded", brtc.isConnected)
        assertTrue(hangup.await().exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(accept.await().exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(decline.await().exceptionOrNull() is BandwidthRTCError.NotConnected)
        coVerify(exactly = 0) { sig.hangupConnection(any(), any()) }
        coVerify(exactly = 0) { sig.acceptStream() }
        coVerify(exactly = 0) { sig.declineStream() }
        verify(exactly = 0) { pcm.sendDtmf(any(), any(), any()) }
    }

    @Test
    fun `R-68 queued session-level actions are delivered once to the new session after the fresh connection`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        coEvery { sig.requestOutboundConnection(any(), any()) } returns OutboundConnectionResult(accepted = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        val outbound = async { brtc.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER) }
        val published = async { brtc.publish(audio = true) }
        runCurrent()
        coVerify(exactly = 0) { sig.requestOutboundConnection(any(), any()) }

        advanceUntilIdle()

        assertTrue(outbound.await().accepted)
        assertEquals("local-1", published.await().streamId)
        coVerify(exactly = 1) { sig.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER) }
        coVerifyOrder {
            sig.connect(authParams, null, null)
            sig.requestOutboundConnection(any(), any())
        }
    }

    @Test
    fun `R-69 every queued action is rejected when the session ends for good`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), any()) } throws BandwidthRTCError.ConnectionFailed("offline")

        handlers["close"]?.invoke("1006")
        runCurrent()
        val hangup = async { runCatching { brtc.hangupConnection("x", EndpointType.CALL_ID) } }
        val published = async { runCatching { brtc.publish(audio = true) } }
        val outbound = async { runCatching { brtc.requestOutboundConnection("x", EndpointType.CALL_ID) } }
        brtc.sendDtmf("5")

        advanceUntilIdle()

        assertTrue(hangup.await().exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(published.await().exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(outbound.await().exceptionOrNull() is BandwidthRTCError.NotConnected)
        verify(exactly = 0) { pcm.sendDtmf(any(), any(), any()) }
        verify(exactly = 0) { pcm.addLocalTracks(any()) }
    }

    @Test
    fun `R-72 R-74 R-49 a queued action stays queued through a rebuild that fails and is delivered after the next attempt`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")
        var waits = 0
        coEvery { pcm.waitForIceConnected() } coAnswers {
            waits++
            if (waits == 1) {
                throw BandwidthRTCError.ConnectionFailed("peers did not connect")
            }
        }

        handlers["close"]?.invoke("1006")
        runCurrent()
        val hangup = async { brtc.hangupConnection("x", EndpointType.CALL_ID) }
        brtc.sendDtmf("7")
        runCurrent()

        advanceUntilIdle()

        assertEquals("ok", hangup.await().result)
        coVerify(exactly = 1) { sig.connect(authParams, null, 2) }
        coVerify(exactly = 1) { sig.hangupConnection("x", EndpointType.CALL_ID) }
        verify(exactly = 1) { pcm.sendDtmf("7", 100, 50) }
        coVerifyOrder {
            sig.connect(authParams, null, 2)
            sig.hangupConnection(any(), any())
        }
    }

    @Test
    fun `R-36 an outbound request made during the recovery is sent once the session is back`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }
        coEvery { sig.requestOutboundConnection(any(), any()) } returns OutboundConnectionResult(accepted = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        val outbound = async { brtc.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER) }
        runCurrent()
        coVerify(exactly = 0) { sig.requestOutboundConnection(any(), any()) }

        advanceUntilIdle()

        assertTrue(outbound.await().accepted)
        coVerify(exactly = 1) { sig.requestOutboundConnection(any(), any()) }
        coVerifyOrder {
            sig.recoverSession(any())
            sig.requestOutboundConnection(any(), any())
        }
    }

    // -------------------------------------------------------------------------
    // G6a O-6: connect() while recovering
    // -------------------------------------------------------------------------

    @Test
    fun `R-71 connect() during a recovery starts nothing and returns when the session is back`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }

        handlers["close"]?.invoke("1006")
        runCurrent()
        val second = async { runCatching { brtc.connect(authParams) } }
        runCurrent()
        assertFalse("connect() waits for the recovery", second.isCompleted)

        advanceUntilIdle()

        assertNull(second.await().exceptionOrNull())
        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { sig.connect(any(), any(), null) }
        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
        coVerify(exactly = 1) { sig.recoverSession(any()) }
    }

    @Test
    fun `R-71 G18 connect() during a recovery that ends for good fails with the terminal error`() = runTest {
        val brtc = buildBrtc(this)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), any()) } throws BandwidthRTCError.ConnectionFailed("offline")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        val second = async { runCatching { brtc.connect(authParams) } }

        advanceUntilIdle()

        val error = second.await().exceptionOrNull() as BandwidthRTCError
        assertTrue(error.terminal)
        assertSame(reported.single(), error)
        // Only the recovery's own fresh connection: the second connect() made none of its own
        // The fresh phase's tries for its 50 s window (G18)
        coVerify(exactly = 50) { sig.connect(any(), any(), null) }
    }


    // -------------------------------------------------------------------------
    // More loss triggers
    // -------------------------------------------------------------------------

    @Test
    fun `R-11 a peer connection that fails while the socket is alive starts a recovery, closing the socket without a leave`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)

        subscribeIce.captured(PeerConnection.IceConnectionState.FAILED)
        runCurrent()

        verify(atLeast = 1) { sig.closeWithoutLeave() }
        coVerify(exactly = 0) { sig.disconnect() }
        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
        advanceUntilIdle()
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-12 ICE going disconnected and back to connected changes nothing the application can see`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable") }
        brtc.onError = { events.add("error") }
        @Suppress("DEPRECATION")
        brtc.onRemoteDisconnected = { events.add("remoteDisconnected") }
        brtc.connect(authParams)
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)

        subscribeIce.captured(PeerConnection.IceConnectionState.DISCONNECTED)
        advanceTimeBy(5_000)
        subscribeIce.captured(PeerConnection.IceConnectionState.CONNECTED)
        advanceTimeBy(5_000)
        runCurrent()

        assertTrue(events.isEmpty())
        assertTrue(brtc.isConnected)
        assertTrue(brtc.hasActiveCall)
        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
        verify(exactly = 0) { sig.closeWithoutLeave() }
    }

    @Test
    fun `R-14 a socket that closes while connect() is setting the session up fails connect() and starts no recovery`() = runTest {
        val brtc = buildBrtc(this)
        coEvery { sig.setMediaPreferences(any()) } coAnswers {
            handlers["close"]?.invoke("1006")
            throw BandwidthRTCError.WebSocketDisconnected()
        }

        val result = runCatching { brtc.connect(authParams) }
        advanceUntilIdle()

        assertTrue(result.exceptionOrNull() is BandwidthRTCError.WebSocketDisconnected)
        assertFalse(brtc.isConnected)
        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
        coVerify(exactly = 1) { sig.connect(any(), any(), null) }
    }

    // -------------------------------------------------------------------------
    // Streams across a recovery
    // -------------------------------------------------------------------------

    @Test
    fun `R-23 several remote and several published streams get one recovered event each and one offer for all published`() = runTest {
        var published = 0
        every { pcm.addLocalTracks(any()) } answers { mockStream("local-${++published}") }
        every { pcm.republishLocalStream(any(), any()) } answers { mockStream(firstArg()) }
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.onStreamRecovered = { recoveredEvents.add(it) }
        brtc.connect(authParams)
        brtc.publish(audio = true)
        brtc.publish(audio = true)
        streamAvailable.captured(liveStream("call-a", "a1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-b", "b1"), listOf(MediaType.AUDIO), null)
        every { pcm.remoteStreamRefs() } returns listOf(SubscribeStreamRef("call-a", "1"), SubscribeStreamRef("call-b", "2"))
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-a", "a2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-b", "b2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        val params = slot<RecoverSessionParams>()
        coEvery { sig.recoverSession(capture(params)) } returns recovered
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(listOf("local-1", "local-2"), params.captured.publishStreamIds)
        assertEquals(listOf("call-a", "call-b"), params.captured.subscribeStreams.map { it.streamId })
        assertEquals(2, available.size)
        assertEquals(listOf("call-a", "call-b"), recoveredEvents.map { it.streamId })
        assertSame(available[0], recoveredEvents[0].stream)
        assertSame(available[1], recoveredEvents[1].stream)
        coVerify(exactly = 1) { sig.offerSdp(any(), "publish") }
        verify(exactly = 1) { pcm.republishLocalStream("local-1", true) }
        verify(exactly = 1) { pcm.republishLocalStream("local-2", true) }
    }

    @Test
    fun `R-25 of two call streams the survivor is recovered and the one that ended is reported ended`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val unavailable = mutableListOf<String>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.onStreamUnavailable = { unavailable.add(it) }
        brtc.onStreamRecovered = { recoveredEvents.add(it) }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-a", "a1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-b", "b1"), listOf(MediaType.AUDIO), null)
        val facadeB = available[1].mediaStream
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-a", "a2"), listOf(MediaType.AUDIO), null)
            "answer"
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(2, available.size)
        assertEquals(listOf("call-a"), recoveredEvents.map { it.streamId })
        assertSame(available[0], recoveredEvents.single().stream)
        assertEquals(listOf("call-b"), unavailable)
        // The ended stream's old track left its object before the old peer was closed
        assertTrue(facadeB.audioTracks.isEmpty())
    }

    @Test
    fun `R-26 a stream id the gateway presents after recovery is a new stream, announced once the recovery is done`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        val available = mutableListOf<RtcStream>()
        brtc.onStreamAvailable = {
            available.add(it)
            events.add("available ${it.streamId}")
        }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onStreamRecovered = { events.add("recovered ${it.streamId}") }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        var announcedDuringTheAttempt: List<String>? = null
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-2", "t2"), listOf(MediaType.AUDIO), TrackMetadata(from = "+15550000002"))
            "answer"
        }
        coEvery { pcm.waitForIceConnected() } coAnswers { announcedDuringTheAttempt = events.toList() }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals("nothing is announced before the recovery is complete", emptyList<String>(), announcedDuringTheAttempt)
        assertEquals(listOf("available call-2", "unavailable call-1"), events.sorted())
        assertEquals("+15550000002", available.last().from)
        assertNotSame(available.first(), available.last())
    }

    @Test
    fun `R-26 a new stream from an attempt that then fails is never announced`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.connect(authParams)
        var attempt = 0
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            attempt++
            if (attempt == 1) {
                streamAvailable.captured(liveStream("call-2", "t2"), listOf(MediaType.AUDIO), null)
            }
            "answer"
        }
        var waits = 0
        coEvery { pcm.waitForIceConnected() } coAnswers {
            if (++waits == 1) {
                throw BandwidthRTCError.ConnectionFailed("peers did not connect")
            }
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `R-27 a duplicate offer for a stream already held after recovery causes no stream event`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available") }
        brtc.onStreamUnavailable = { events.add("unavailable") }
        brtc.onStreamRecovered = { events.add("recovered") }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        val fresh = liveStream("call-1", "t2")
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(fresh, listOf(MediaType.AUDIO), null)
            // The same tracks reported twice within the attempt
            streamAvailable.captured(fresh, listOf(MediaType.AUDIO), null)
            "answer"
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        // And again on the live session
        streamAvailable.captured(fresh, listOf(MediaType.AUDIO), null)
        advanceUntilIdle()

        assertEquals(listOf("available", "recovered"), events)
    }

    @Test
    fun `R-29 a stream whose mid is not known is not presented and is reported ended after recovery`() = runTest {
        val brtc = buildBrtc(this)
        val unavailable = mutableListOf<String>()
        brtc.onStreamUnavailable = { unavailable.add(it) }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        // The subscribe description has no mid for it
        every { pcm.remoteStreamRefs() } returns emptyList()
        val params = slot<RecoverSessionParams>()
        coEvery { sig.recoverSession(capture(params)) } returns recovered

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(emptyList<SubscribeStreamRef>(), params.captured.subscribeStreams)
        assertEquals(listOf("call-1"), unavailable)
    }

    // -------------------------------------------------------------------------
    // Incoming-call prompt and outbound request
    // -------------------------------------------------------------------------

    private suspend fun TestScope.promptPending(brtc: BandwidthRTC, available: MutableList<RtcStream>, recoveredEvents: MutableList<StreamRecoveredEvent>) {
        brtc.onStreamAvailable = { available.add(it) }
        brtc.onStreamRecovered = { recoveredEvents.add(it) }
        brtc.connect(authParams, RtcOptions(autoAccept = false))
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), TrackMetadata(from = "+15551230000", autoAccepted = false))
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }
        runCurrent()
    }

    @Test
    fun `R-30 a pending incoming-call prompt survives a recovery and is presented once`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        promptPending(brtc, available, recoveredEvents)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(1, available.size)
        assertEquals(1, recoveredEvents.size)
        assertSame(available.single(), recoveredEvents.single().stream)
        // Caller details are fixed at onStreamAvailable (facade contract point 11)
        assertEquals(false, recoveredEvents.single().stream.autoAccepted)
        assertEquals("+15551230000", recoveredEvents.single().stream.from)
        coVerify(exactly = 0) { sig.acceptStream() }
        coVerify(exactly = 0) { sig.declineStream() }
    }

    /**
     * G9: after a recovery the gateway replays its journal literally, so an offer the SDK already
     * handled arrives again, here for a stream it holds with its prompt pending. The offer is
     * answered like any other; the stream gets no further event and the prompt is not presented
     * again. As in the JavaScript SDK's R-37 test, the replayed offer carries a newer revision: one
     * whose revision is not newer than the subscribing connection's is refused by both SDKs.
     */
    @Test
    fun `R-37 a replayed offer after a recovery, for a stream already held, is answered with no stream event, and the prompt is not presented again`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        val unavailable = mutableListOf<String>()
        brtc.onStreamUnavailable = { unavailable.add(it) }
        promptPending(brtc, available, recoveredEvents)
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        assertEquals(1, recoveredEvents.size)
        val prompt = TrackMetadata(from = "+15551230000", autoAccepted = false)
        // The journal's offer again: it presents the stream on the track it already has
        val held = liveStream("call-1", "t2")
        coEvery { pcm.handleSubscribeSdpOffer(any(), any(), any()) } answers {
            streamAvailable.captured(held, listOf(MediaType.AUDIO), prompt)
            "replayed-answer"
        }

        handlers["sdpOffer"]?.invoke(
            """{"peerType":"subscribe","sdpOffer":"v=0 replayed","sdpRevision":7,"trackMetadata":{"t2":{"from":"+15551230000","autoAccepted":false}}}"""
        )
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("replayed-answer", "subscribe") }
        assertEquals(1, available.size)
        assertEquals(1, recoveredEvents.size)
        assertEquals(emptyList<String>(), unavailable)
        assertTrue(brtc.isConnected)
    }

    /**
     * R-38 at the session level: an offer the subscribing connection drops as not newer gets no
     * answer and changes nothing for the application. The revision check itself is
     * PeerConnectionManagerTest's R-38.
     */
    @Test
    fun `R-38 an offer the subscribing connection drops as not newer gets no answer and no stream event`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available") }
        brtc.onStreamUnavailable = { events.add("unavailable") }
        brtc.onStreamRecovered = { events.add("recovered") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { pcm.handleSubscribeSdpOffer(any(), any(), any()) } throws BandwidthRTCError.SdpNegotiationFailed("Stale SDP offer")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 again","sdpRevision":3}""")
        advanceUntilIdle()

        coVerify(exactly = 0) { sig.answerSdp(any(), "subscribe") }
        assertEquals(emptyList<String>(), events)
        assertTrue(brtc.isConnected)
    }

    /**
     * Pins today's behaviour, which R-54 does not match (open item C11.1 / K6 on the user's list;
     * change this test only with that answer). The gateway creates one device handler per WebSocket
     * and sends `ready` once both of its peers connect (pv-gateway pkg/device/eligibility.go
     * setPeerConnectionReady, readyOnce; pkg/gateway/api.go makes the handler per connection), so
     * the fresh connection's socket gets its own `ready`. That socket is not a recovery socket, so
     * Kotlin forwards it, on top of the onReady it already raised from the setMediaPreferences
     * reply: two for the new session, where R-54 says one.
     */
    @Test
    fun `R-54 K6 today the fresh connection raises onReady twice when the gateway also sends ready`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        advanceUntilIdle()
        var ready = 0
        brtc.onReady = { ready++ }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        assertTrue(brtc.isConnected)
        assertEquals("from the fresh connection's setMediaPreferences reply", 1, ready)

        // The gateway's ready on the fresh socket, once both new peers have connected
        handlers["ready"]?.invoke("""{"endpointId":"endpoint-1","deviceId":"device-new"}""")
        advanceUntilIdle()

        assertEquals("today: a second onReady for the same new session", 2, ready)
    }

    @Test
    fun `R-31 R-64 accepting a prompt during the recovery is sent once the session is back`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        promptPending(brtc, available, recoveredEvents)

        handlers["close"]?.invoke("1006")
        runCurrent()
        val accept = async { brtc.acceptStream() }
        runCurrent()
        coVerify(exactly = 0) { sig.acceptStream() }

        advanceUntilIdle()
        accept.await()

        coVerify(exactly = 1) { sig.acceptStream() }
        coVerifyOrder {
            sig.recoverSession(any())
            sig.acceptStream()
        }
        assertEquals(1, recoveredEvents.size)
        assertEquals(1, available.size)
    }

    @Test
    fun `R-32 R-65 declining a prompt during the recovery is sent once the session is back, then the stream ends`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        val unavailable = mutableListOf<String>()
        promptPending(brtc, available, recoveredEvents)
        brtc.onStreamUnavailable = { unavailable.add(it) }

        handlers["close"]?.invoke("1006")
        runCurrent()
        val decline = async { brtc.declineStream() }
        advanceUntilIdle()
        decline.await()
        // The gateway removes the declined call's track in its next offer
        streamUnavailableSlot.captured("call-1")

        coVerify(exactly = 1) { sig.declineStream() }
        coVerifyOrder {
            sig.recoverSession(any())
            sig.declineStream()
        }
        assertEquals(listOf("call-1"), unavailable)
    }

    @Test
    fun `R-34 a call offered during the outage is presented once after recovery, still as a prompt`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.connect(authParams, RtcOptions(autoAccept = false))
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-new", "t1"), listOf(MediaType.AUDIO), TrackMetadata(autoAccepted = false))
            "answer"
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(1, available.size)
        assertEquals("call-new", available.single().streamId)
        assertEquals(false, available.single().autoAccepted)
    }

    @Test
    fun `R-35 an outbound request in flight when the connection is lost fails and is never sent again`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.requestOutboundConnection(any(), any()) } coAnswers {
            // The socket dies with the request unanswered; the real client fails it
            handlers["close"]?.invoke("1006")
            throw BandwidthRTCError.WebSocketDisconnected()
        }

        val outbound = runCatching { brtc.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER) }
        advanceUntilIdle()

        assertTrue(outbound.exceptionOrNull() is BandwidthRTCError.WebSocketDisconnected)
        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { sig.requestOutboundConnection(any(), any()) }
    }

    // -------------------------------------------------------------------------
    // The attempt loop
    // -------------------------------------------------------------------------

    @Test
    fun `R-41 R-53 R-81 attempts that fail are retried one at a time each interval until one succeeds`() = runTest {
        val brtc = buildBrtc(this)
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        brtc.onStreamRecovered = { recoveredEvents.add(it) }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        // A draining pod, then the network still down, then accepted
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("HTTP 503")
        coEvery { sig.connect(any(), any(), 2) } throws BandwidthRTCError.ConnectionFailed("offline")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        coVerify(exactly = 1) { sig.connect(any(), any(), 1) }
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        advanceTimeBy(1_000)
        runCurrent()
        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        coVerify(exactly = 0) { sig.connect(any(), any(), 3) }
        advanceTimeBy(1_000)
        runCurrent()
        coVerify(exactly = 1) { sig.connect(any(), any(), 3) }
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals("one recovered event, not one per attempt", 1, recoveredEvents.size)
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
    }

    @Test
    fun `R-48 a second loss late in the window does not restart it`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        // Attempt 1's socket opens and waits for its reply until the connection is lost again
        coEvery { sig.recoverSession(any()) } coAnswers { awaitCancellation() }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceTimeBy(19_500)
        runCurrent()
        handlers["close"]?.invoke("1006")
        runCurrent()

        // The pause ends at 20.5 s, after the window that began at the first loss: the fresh
        // connection, not REC(2). A window restarted at 19.5 s would have started REC(2) here.
        advanceTimeBy(999)
        runCurrent()
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        advanceTimeBy(1)
        runCurrent()
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        coVerify(exactly = 1) { sig.connect(authParams, null, null) }
    }

    @Test
    fun `R-44 R-48 a connection lost before the recoverSession reply is a failed attempt, and the window is not restarted`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        // Attempt 1's socket opens, then dies before the reply; every later attempt is refused
        coEvery { sig.recoverSession(any()) } coAnswers { awaitCancellation() }
        coEvery { sig.connect(any(), any(), match { it != null && it >= 2 }) } throws BandwidthRTCError.ConnectionFailed("offline")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        advanceTimeBy(300)
        handlers["close"]?.invoke("1006")
        runCurrent()
        advanceTimeBy(999)
        runCurrent()
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        advanceTimeBy(1)
        runCurrent()
        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }

        advanceUntilIdle()

        // Attempts 2.. start 1 s apart from 1.3 s; the window still ends 20 s after the first loss
        coVerify(exactly = 1) { sig.connect(any(), any(), 20) }
        coVerify(exactly = 0) { sig.connect(any(), any(), 21) }
        coVerify(exactly = 1) { sig.connect(authParams, null, null) }
    }

    @Test
    fun `R-52 G18 recovery connects refused with 409 are retried until the window ends, then the fresh phase`() = runTest {
        val brtc = buildBrtc(this)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 3_000))
        coEvery { sig.connect(any(), any(), any()) } throws BandwidthRTCError.RpcError(409, "Endpoint already connected")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        for (n in 1..3) {
            coVerify(exactly = 1) { sig.connect(any(), any(), n) }
        }
        coVerify(exactly = 0) { sig.connect(any(), any(), 4) }
        // Then the fresh phase (G18): refused the same way, a try every second for the 50 s window
        coVerify(exactly = 50) { sig.connect(any(), any(), null) }
        val error = reported.single() as BandwidthRTCError
        assertTrue(error.terminal)
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-83 a network becoming available during the pause starts the next attempt at once`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("offline")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        advanceTimeBy(200)
        network.change("default network changed")
        runCurrent()

        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        assertEquals(200, testScheduler.currentTime - 0)
    }

    // -------------------------------------------------------------------------
    // App actions
    // -------------------------------------------------------------------------

    @Test
    fun `R-62 unpublish during a recovery releases the stream at once and later attempts do not present it`() = runTest {
        val local = mockStream("local-1")
        every { pcm.addLocalTracks(any()) } returns local
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val stream = brtc.publish(audio = true)
        coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }
        val params = slot<RecoverSessionParams>()
        coEvery { sig.recoverSession(capture(params)) } returns recovered
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        val unpublish = async { brtc.unpublish(stream) }
        runCurrent()
        assertTrue("unpublish returns without waiting for the session", unpublish.isCompleted)
        verify(exactly = 1) { pcm.removeLocalTracks("local-1") }

        advanceUntilIdle()

        assertEquals(emptyList<String>(), params.captured.publishStreamIds)
        coVerify(exactly = 0) { sig.offerSdp(any(), any()) }
        verify(exactly = 0) { pcm.republishLocalStream(any(), any()) }
    }

    @Test
    fun `R-66 disconnect() while the recovered session is still offering its streams again leaves the session`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.publish(audio = true)
        var republishing = false
        coEvery { sig.offerSdp(any(), "publish") } coAnswers {
            republishing = true
            delay(500)
            OfferSdpResult("answer")
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        assertTrue("the republish offer is in flight", republishing)
        brtc.disconnect()
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.disconnect() }
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-75 call-bound actions issued while the fresh connection is connecting are rejected and never sent`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        coEvery { sig.connect(any(), any(), null) } coAnswers { delay(500) }
        coEvery { sig.requestOutboundConnection(any(), any()) } returns OutboundConnectionResult(accepted = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        // The recovery has failed; the fresh connection's socket is still opening
        coVerify(exactly = 2) { sig.connect(any(), any(), null) }
        val hangup = async { runCatching { brtc.hangupConnection("x", EndpointType.CALL_ID) } }
        val accept = async { runCatching { brtc.acceptStream() } }
        val decline = async { runCatching { brtc.declineStream() } }
        brtc.sendDtmf("9")
        val outbound = async { brtc.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER) }
        val published = async { brtc.publish(audio = true) }

        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertTrue(hangup.await().exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(accept.await().exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(decline.await().exceptionOrNull() is BandwidthRTCError.NotConnected)
        coVerify(exactly = 0) { sig.hangupConnection(any(), any()) }
        coVerify(exactly = 0) { sig.acceptStream() }
        coVerify(exactly = 0) { sig.declineStream() }
        verify(exactly = 0) { pcm.sendDtmf(any(), any(), any()) }
        // Session-level actions in the same moment still reach the new session (R-68)
        assertTrue(outbound.await().accepted)
        assertEquals("local-1", published.await().streamId)
    }

    @Test
    fun `R-70 a device RPC with no socket and no recovery under way rejects with not connected`() = runTest {
        val brtc = buildBrtc(this)
        assertTrue(runCatching { brtc.hangupConnection("x", EndpointType.CALL_ID) }.exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(runCatching { brtc.requestOutboundConnection("x", EndpointType.CALL_ID) }.exceptionOrNull() is BandwidthRTCError.NotConnected)

        brtc.connect(authParams)
        handlers["close"]?.invoke("4401")
        advanceUntilIdle()

        assertTrue(runCatching { brtc.hangupConnection("x", EndpointType.CALL_ID) }.exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(runCatching { brtc.acceptStream() }.exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(runCatching { brtc.publish(audio = true) }.exceptionOrNull() is BandwidthRTCError.NotConnected)
        coVerify(exactly = 0) { sig.hangupConnection(any(), any()) }
        coVerify(exactly = 0) { sig.acceptStream() }
    }

    // -------------------------------------------------------------------------
    // Identity, parameters and logging
    // -------------------------------------------------------------------------

    @Test
    fun `R-90 G18 the uniqueId is kept by every recovery connect, replaced once by the fresh connection, and kept by a later connect`() = runTest {
        val ids = mutableListOf<String>()
        val brtc = BandwidthRTC(context = context, signaling = null, peerConnectionManager = pcm, scope = this).also {
            it.callStatsTraceIntervalMs = 0
            it.inCallStatsTraceIntervalMs = 0
            it.networkMonitor = network
            it.clock = { testScheduler.currentTime }
            it.signalingClientFactory = { id ->
                ids.add(id)
                sig
            }
        }
        brtc.connect(authParams)
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        brtc.disconnect()
        brtc.connect(RtcAuthParams(endpointToken = "a-new-token"))

        // First connect, REC(1), REC(2), then the fresh connection with a new id (G18), which the
        // later connect keeps (lead default: an app connect() keeps the instance's id)
        assertEquals(5, ids.size)
        assertEquals(1, ids.take(3).toSet().size)
        assertNotEquals(ids[2], ids[3])
        assertEquals(ids[3], ids[4])
    }

    @Test
    fun `R-91 G18 a new SDK instance gets its own uniqueId (within one instance only the fresh connection replaces it, see R-90 and R-97)`() = runTest {
        val ids = mutableListOf<String>()
        repeat(2) {
            val brtc = BandwidthRTC(context = context, signaling = null, peerConnectionManager = pcm, scope = this).also {
                it.callStatsTraceIntervalMs = 0
                it.inCallStatsTraceIntervalMs = 0
                it.networkMonitor = network
                it.signalingClientFactory = { id ->
                    ids.add(id)
                    sig
                }
            }
            brtc.connect(authParams)
            brtc.disconnect()
        }

        assertEquals(2, ids.size)
        assertNotEquals(ids[0], ids[1])
    }

    @Test
    fun `R-93 the fresh connection sends setMediaPreferences with the configured autoAccept, a recovery socket never does`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions(autoAccept = false))
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        coVerify(exactly = 1) { sig.setMediaPreferences(false) }

        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 2) { sig.setMediaPreferences(false) }
        coVerify(exactly = 0) { sig.setMediaPreferences(true) }
    }

    @Test
    fun `R-94 the endpoint token appears in no log line on the first connect, a recovery or the fresh connection`() = runTest {
        val token = "eyJ-secret-endpoint-token-R94"
        val logged = mutableListOf<String>()
        val sink = com.bandwidth.rtc.util.LogSink { _, _, message -> logged.add(message) }
        com.bandwidth.rtc.util.Logger.addSink(sink)
        try {
            val brtc = buildBrtc(this)
            brtc.setLogLevel(com.bandwidth.rtc.util.LogLevel.TRACE)
            brtc.connect(RtcAuthParams(endpointToken = token))
            handlers["close"]?.invoke("1006")
            advanceUntilIdle()
            coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
            handlers["close"]?.invoke("1006")
            advanceUntilIdle()
            brtc.disconnect()
        } finally {
            com.bandwidth.rtc.util.Logger.removeSink(sink)
            com.bandwidth.rtc.util.Logger.level = com.bandwidth.rtc.util.LogLevel.WARN
        }

        assertTrue("the run logged something", logged.isNotEmpty())
        assertEquals(emptyList<String>(), logged.filter { it.contains(token) })
    }

    @Test
    fun `R-95 the recovery options default to 20 s, 1 s and 10 s and configured values are honoured`() = runTest {
        val defaults = RtcOptions()
        assertEquals(20_000L, defaults.recoveryWindowMs)
        assertEquals(1_000L, defaults.recoveryAttemptIntervalMs)
        assertEquals(10_000L, defaults.heartbeatTimeoutMs)

        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions(heartbeatTimeoutMs = 4_000))
        heartbeat.captured()
        advanceTimeBy(3_999)
        runCurrent()
        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
        advanceTimeBy(1)
        runCurrent()
        coVerify(exactly = 1) { sig.connect(any(), any(), 1) }
    }

    @Test
    fun `R-22 a new track that repeats the old track's id is still swapped in, and the old one is not kept`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.onStreamRecovered = { recoveredEvents.add(it) }
        brtc.connect(authParams)
        val original = liveStream("call-1", "gw-track")
        streamAvailable.captured(original, listOf(MediaType.AUDIO), null)
        val oldTrack = original.audioTracks.single()
        // The gateway may give the new subscribe track the same msid track id (C3)
        val rebuilt = liveStream("call-1", "gw-track")
        val newTrack = rebuilt.audioTracks.single()
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(rebuilt, listOf(MediaType.AUDIO), null)
            "answer"
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(1, available.size)
        assertEquals(1, recoveredEvents.size)
        assertEquals(mapOf("gw-track" to "gw-track"), recoveredEvents.single().trackIds)
        val held = available.single().mediaStream.audioTracks
        assertEquals(1, held.size)
        assertSame("the facade holds the new peer's track, not the closed one's", newTrack, held.single())
        assertNotSame(oldTrack, held.single())
    }

    @Test
    fun `R-42 R-54 the fresh connection keeps the media factory, the audio device and the captured track`() = runTest {
        val local = mockStream("local-1")
        every { pcm.addLocalTracks(any()) } returns local
        every { pcm.republishLocalStream(any(), any()) } returns local
        val mixing = mockk<MixingAudioDevice>(relaxed = true)
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.mixingDevice = mixing
        val published = brtc.publish(audio = true)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        clearMocks(pcm, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        // The first connect and the fresh connection
        coVerify(exactly = 2) { sig.connect(authParams, null, null) }
        verify(exactly = 0) { pcm.cleanup() }
        verify(exactly = 0) { mixing.release() }
        assertSame(mixing, brtc.mixingDevice)
        // New peers for the new session, and the captured track offered again: no second capture
        verify(exactly = 1) { pcm.setupPublishingPeerConnection() }
        verify(exactly = 1) { pcm.setupSubscribingPeerConnection() }
        verify(exactly = 0) { pcm.addLocalTracks(any()) }
        verify(exactly = 1) { pcm.republishLocalStream("local-1", true) }
        assertSame("the application's published stream is still the live one", local, published.mediaStream)
    }

    @Test
    fun `R-05 R-06 R-96 on a real dispatcher every stream is reported ended before the terminal error, every time`() {
        repeat(20) { round ->
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            val done = java.util.concurrent.CountDownLatch(1)
            val realScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
            val brtc = BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = realScope).also {
                it.callStatsTraceIntervalMs = 0
                it.inCallStatsTraceIntervalMs = 0
                it.networkMonitor = FakeNetworkMonitor()
            }
            brtc.onStreamUnavailable = { id ->
                events.add("unavailable $id")
                // A slow handler: nothing may overtake it
                Thread.sleep(5)
                events.add("unavailable $id returned")
            }
            brtc.onError = {
                events.add("error")
                done.countDown()
            }
            kotlinx.coroutines.runBlocking { brtc.connect(authParams) }
            streamAvailable.captured(mockStream("call-a"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(mockStream("call-b"), listOf(MediaType.AUDIO), null)

            handlers["close"]?.invoke(if (round % 2 == 0) "4401" else "4409")

            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(
                "round $round",
                listOf("unavailable call-a", "unavailable call-a returned", "unavailable call-b", "unavailable call-b returned", "error"),
                events.toList()
            )
            realScope.cancel()
        }
    }

    @Test
    fun `R-42 on a real dispatcher every stream is reported ended before the fresh connection starts, every time`() {
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        repeat(20) { round ->
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            val done = java.util.concurrent.CountDownLatch(1)
            var connects = 0
            coEvery { sig.connect(any(), any(), null) } answers {
                if (++connects == 2) {
                    events.add("fresh connect")
                    done.countDown()
                }
            }
            val realScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
            val brtc = BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = realScope).also {
                it.callStatsTraceIntervalMs = 0
                it.inCallStatsTraceIntervalMs = 0
                it.networkMonitor = FakeNetworkMonitor()
            }
            brtc.onStreamUnavailable = { id ->
                events.add("unavailable $id")
                Thread.sleep(5)
            }
            kotlinx.coroutines.runBlocking { brtc.connect(authParams) }
            streamAvailable.captured(mockStream("call-a"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(mockStream("call-b"), listOf(MediaType.AUDIO), null)

            handlers["close"]?.invoke("1006")

            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
            Thread.sleep(50)
            assertEquals("round $round", listOf("unavailable call-a", "unavailable call-b", "fresh connect"), events.toList())
            realScope.cancel()
        }
    }

    /**
     * Stream callbacks after a recovery are delivered once the recovery has finished, so a handler
     * that calls the SDK and waits for the answer (an app bridging with runBlocking) is not left
     * waiting on the very recovery that is calling it.
     */
    @Test
    fun `R-22 R-24 a handler that waits on an SDK call after a recovery is not deadlocked`() {
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")
        val realScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val brtc = BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = realScope).also {
            it.callStatsTraceIntervalMs = 0
            it.inCallStatsTraceIntervalMs = 0
            it.networkMonitor = FakeNetworkMonitor()
        }
        val answers = java.util.Collections.synchronizedList(mutableListOf<String>())
        val done = java.util.concurrent.CountDownLatch(2)
        brtc.onStreamRecovered = {
            answers.add("recovered: " + kotlinx.coroutines.runBlocking { brtc.hangupConnection("a", EndpointType.CALL_ID).result })
            done.countDown()
        }
        brtc.onStreamUnavailable = {
            answers.add("unavailable: " + kotlinx.coroutines.runBlocking { brtc.hangupConnection("b", EndpointType.CALL_ID).result })
            done.countDown()
        }
        kotlinx.coroutines.runBlocking { brtc.connect(authParams) }
        streamAvailable.captured(liveStream("call-a", "a1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-b", "b1"), listOf(MediaType.AUDIO), null)
        // call-a comes back, call-b ended during the outage
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-a", "a2"), listOf(MediaType.AUDIO), null)
            "answer"
        }

        handlers["close"]?.invoke("1006")

        val finished = done.await(5, java.util.concurrent.TimeUnit.SECONDS)
        realScope.cancel()
        assertTrue("both handlers got their answer instead of waiting forever: $answers", finished)
        assertEquals(setOf("recovered: ok", "unavailable: ok"), answers.toSet())
    }

    @Test
    fun `R-20 an idle session recovers with nothing presented and no offer`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available") }
        brtc.onStreamUnavailable = { events.add("unavailable") }
        brtc.onStreamRecovered = { events.add("recovered") }
        brtc.connect(authParams)
        every { pcm.remoteStreamRefs() } returns emptyList()
        val params = slot<RecoverSessionParams>()
        coEvery { sig.recoverSession(capture(params)) } returns recovered
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(emptyList<String>(), params.captured.publishStreamIds)
        assertEquals(emptyList<SubscribeStreamRef>(), params.captured.subscribeStreams)
        coVerify(exactly = 0) { sig.offerSdp(any(), any()) }
        coVerify(exactly = 0) { sig.setMediaPreferences(any()) }
        assertTrue(events.isEmpty())
    }

    @Test
    fun `R-33 a prompt that timed out on the server during the outage is reported ended after recovery`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available ${it.autoAccepted}") }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onStreamRecovered = { events.add("recovered") }
        brtc.connect(authParams, RtcOptions(autoAccept = false))
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), TrackMetadata(autoAccepted = false))
        every { pcm.remoteStreamRefs() } returns listOf(SubscribeStreamRef("call-1", "1"))
        // The prompt ran to its timeout during the outage: the gateway does not bring it back

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("available false", "unavailable call-1"), events)
        coVerify(exactly = 0) { sig.acceptStream() }
    }

    @Test
    fun `R-66 disconnect() while the new peers are being rebuilt returns at once and leaves once they are`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { pcm.waitForIceConnected() } coAnswers { delay(2_000) }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceTimeBy(500)
        runCurrent()
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        val disconnect = launch { brtc.disconnect() }
        runCurrent()
        assertTrue("disconnect() returns at once", disconnect.isCompleted)
        coVerify(exactly = 0) { sig.disconnect() }

        advanceUntilIdle()

        coVerify(exactly = 1) { sig.disconnect() }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-34 a call offered while the recovered session is offering its streams again is announced once`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.connect(authParams, RtcOptions(autoAccept = false))
        brtc.publish(audio = true)
        // The gateway's offer for a call that came in during the outage lands while the republish
        // is in flight
        coEvery { sig.offerSdp(any(), "publish") } coAnswers {
            streamAvailable.captured(liveStream("call-new", "n1"), listOf(MediaType.AUDIO), TrackMetadata(autoAccepted = false))
            delay(200)
            OfferSdpResult("answer")
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("call-new"), available.map { it.streamId })
        assertEquals(false, available.single().autoAccepted)
    }

    @Test
    fun `R-27 a known stream renegotiated while the recovered session offers its streams again gets one recovered event`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        brtc.onStreamAvailable = { available.add(it) }
        brtc.onStreamRecovered = { recoveredEvents.add(it) }
        brtc.connect(authParams)
        brtc.publish(audio = true)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        coEvery { sig.offerSdp(any(), "publish") } coAnswers {
            streamAvailable.captured(liveStream("call-1", "t3"), listOf(MediaType.AUDIO), null)
            OfferSdpResult("answer")
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(1, available.size)
        assertEquals(1, recoveredEvents.size)
        assertSame(available.single(), recoveredEvents.single().stream)
        val held = available.single().mediaStream.audioTracks.map { it.id() }
        assertEquals(listOf("t3"), held)
        assertEquals("the map ends at the track the facade holds when the event is delivered", mapOf("t1" to "t3"), recoveredEvents.single().trackIds)
    }

    @Test
    fun `R-49 a connection lost just as an attempt completes is a failed attempt, not a session on a dead socket`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        var lostOnce = false
        brtc.beforeSessionUp = {
            if (!lostOnce) {
                lostOnce = true
                handlers["close"]?.invoke("1006")
            }
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
        coVerify(exactly = 1) { sig.connect(authParams, null, 2) }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-54 G17 a connection lost once the fresh connection's media is built starts a recovery of the new session`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        var lostOnce = false
        brtc.beforeSessionUp = {
            if (!lostOnce) {
                lostOnce = true
                coEvery { sig.recoverSession(any()) } returns recovered
                handlers["close"]?.invoke("1006")
            }
        }
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        // REC(1) of the old session, the fresh connection, then REC(1) of the new session
        coVerify(exactly = 1) { sig.connect(authParams, null, null) }
        coVerify(exactly = 2) { sig.connect(authParams, null, 1) }
        assertTrue(reported.isEmpty())
        assertTrue(brtc.isConnected)
    }

    /**
     * The ended session is torn down before the application hears about it, so a handler that
     * starts a new session right away (connect() from onStreamUnavailable or onError) is not taken
     * apart by the rest of the old session's teardown.
     */
    @Test
    fun `R-05 R-06 a new session started from the stream-ended or error callback survives the old session's teardown`() = runTest {
        for (from in listOf("onStreamUnavailable", "onError")) {
            val brtc = buildBrtc(this)
            brtc.connect(authParams)
            streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)
            val seenInHandler = mutableListOf<String>()
            val reconnect: () -> Unit = {
                seenInHandler.add("pcm=${brtc.peerConnectionManager != null} signaling=${brtc.signaling != null} connected=${brtc.isConnected}")
                kotlinx.coroutines.runBlocking { brtc.connect(authParams) }
            }
            if (from == "onStreamUnavailable") {
                brtc.onStreamUnavailable = { reconnect() }
            } else {
                brtc.onError = { reconnect() }
            }

            handlers["close"]?.invoke("4401")
            advanceUntilIdle()

            assertEquals(from, listOf("pcm=false signaling=false connected=false"), seenInHandler)
            assertTrue(from, brtc.isConnected)
            assertNotNull("$from: the new session keeps its media", brtc.peerConnectionManager)
            assertNotNull("$from: the new session keeps its signaling", brtc.signaling)
            brtc.disconnect()
        }
    }

    /**
     * Facade contract point 13: what the application's stream object wraps stays valid until
     * onStreamUnavailable returns, on every path that ends a stream, and the media factory that
     * made it outlives it.
     */
    @Test
    fun `R-05 R-24 R-42 the stream object stays valid until onStreamUnavailable returns`() = runTest {
        for (path in listOf("terminal close", "ended during the outage", "before the fresh connection")) {
            clearMocks(pcm, answers = false, recordedCalls = true)
            val brtc = buildBrtc(this)
            val available = mutableListOf<RtcStream>()
            brtc.onStreamAvailable = { available.add(it) }
            val disposedDuringCallback = mutableListOf<Boolean>()
            brtc.onStreamUnavailable = { _ ->
                val container = available.single().mediaStream
                disposedDuringCallback.add(
                    runCatching { verify(exactly = 0) { container.dispose() } }.isFailure
                )
            }
            brtc.connect(authParams)
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
            val container = available.single().mediaStream
            when (path) {
                "terminal close" -> handlers["close"]?.invoke("4409")
                "ended during the outage" -> {
                    coEvery { sig.recoverSession(any()) } returns recovered
                    handlers["close"]?.invoke("1006")
                }
                else -> {
                    coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
                    handlers["close"]?.invoke("1006")
                }
            }
            advanceUntilIdle()

            assertEquals(path, listOf(false), disposedDuringCallback)
            verify(exactly = 1) { container.dispose() }
            if (path == "terminal close") {
                verifyOrder {
                    container.dispose()
                    pcm.cleanup()
                }
            }
            brtc.disconnect()
        }
    }

    @Test
    fun `R-05 the ended session puts the audio routing back before the application is told`() = runTest {
        val mixing = mockk<MixingAudioDevice>(relaxed = true)
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.mixingDevice = mixing
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)
        val routingRestoredInCallback = mutableListOf<Boolean>()
        val check = {
            routingRestoredInCallback.add(runCatching { verify(exactly = 1) { mixing.restoreAudioRouting() } }.isSuccess)
        }
        brtc.onStreamUnavailable = { check() }
        brtc.onError = { check() }

        handlers["close"]?.invoke("4401")
        advanceUntilIdle()

        assertEquals(listOf(true, true), routingRestoredInCallback)
        // The audio device module itself goes after the media factory that uses it
        verifyOrder {
            pcm.cleanup()
            mixing.release()
        }
    }

    @Test
    fun `R-77 R-66 disconnect() while the recovered session republishes is followed by no stream callback and no publish error`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.connect(authParams)
        brtc.publish(audio = true)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onStreamRecovered = { events.add("recovered ${it.streamId}") }
        brtc.onError = { events.add("error") }
        // call-1 comes back, call-2 does not, and a new call-3 is presented
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-3", "v1"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        var republishing = false
        coEvery { sig.offerSdp(any(), "publish") } coAnswers {
            republishing = true
            delay(500)
            // The offer the application's leave abandoned
            throw BandwidthRTCError.ConnectionFailed("socket closed")
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        assertTrue(republishing)
        brtc.disconnect()
        val afterDisconnect = events.size
        advanceUntilIdle()

        assertEquals("no stream event and no publish error for a session the application left", emptyList<String>(), events.drop(afterDisconnect))
        coVerify(exactly = 1) { sig.offerSdp(any(), "publish") }
        coVerify(exactly = 1) { sig.disconnect() }
        assertFalse(brtc.isConnected)
    }

    /**
     * A disconnect() from another thread after the recovered session was found not left, but
     * before its call stats traces start, must not leave those traces running on the session it
     * ended. The log line in between stands in for the other thread.
     */
    @Test
    fun `R-66 disconnect() racing the start of the recovered session leaves no stats trace running`() = runTest {
        val brtc = buildBrtc(this).also {
            it.callStatsTraceIntervalMs = 1_000
            it.inCallStatsTraceIntervalMs = 1_000
        }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        var disconnected = false
        val tracedAfterDisconnect = mutableListOf<String>()
        val sink = com.bandwidth.rtc.util.LogSink { _, _, message ->
            if (message.endsWith("Session recovered") && !disconnected) {
                disconnected = true
                kotlinx.coroutines.runBlocking { brtc.disconnect() }
            }
            if (disconnected && (message.startsWith("Call stats") || message.startsWith("In-call stats"))) {
                tracedAfterDisconnect.add(message)
            }
        }
        com.bandwidth.rtc.util.Logger.addSink(sink)
        var activeCallAfterRecovery: Boolean? = null
        try {
            handlers["close"]?.invoke("1006")
            // Bounded: a trace left running would keep a run to idle going for ever
            advanceTimeBy(5_000)
            assertTrue("the recovery reached the recovered session", disconnected)
            advanceTimeBy(5_000)
            // Read before the clean-up below, which resets it either way
            activeCallAfterRecovery = brtc.hasActiveCall
        } finally {
            com.bandwidth.rtc.util.Logger.removeSink(sink)
            // Ends whatever the run left behind, so the test itself can finish
            brtc.disconnect()
        }

        assertEquals("no stats trace on a session that was left", emptyList<String>(), tracedAfterDisconnect)
        assertEquals(false, activeCallAfterRecovery)
        assertFalse(brtc.isConnected)
    }

    // -------------------------------------------------------------------------
    // G16: silence after disconnect(). Once the application has called disconnect(), no stream
    // callback and no terminal error for that session, wherever disconnect() came from; its
    // streams are released quietly.
    // -------------------------------------------------------------------------

    @Test
    fun `R-76 G16 disconnect() during a recovery that then succeeds gives no stream callback and releases the streams quietly`() = runTest {
        val containers = pcm.stubStreamContainers()
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onStreamRecovered = { events.add("recovered ${it.streamId}") }
        brtc.onError = { events.add("error") }
        // call-1 comes back, call-2 ended during the outage, and a new call-3 is presented
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-3", "v1"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        brtc.disconnect()
        advanceUntilIdle()

        assertEquals(emptyList<String>(), events)
        for (id in listOf("call-1", "call-2", "call-3")) {
            verify { containers.getValue(id).dispose() }
        }
        // REC, then the leave on the recovered session; no fresh connection
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(exactly = 1) { sig.disconnect() }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-67 G16 a recovery the app left and that then fails reports no stream ended and releases the streams quietly`() = runTest {
        val containers = pcm.stubStreamContainers()
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = { events.add("error") }
        coEvery { sig.connect(any(), any(), any()) } throws BandwidthRTCError.ConnectionFailed("network down")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        brtc.disconnect()
        advanceUntilIdle()

        assertEquals(emptyList<String>(), events)
        verify { containers.getValue("call-1").dispose() }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-67 G16 a reserved close after disconnect() during a recovery reports nothing`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = { events.add("error") }
        // The attempt's socket is closed with a reserved code after the application left
        coEvery { sig.connect(any(), any(), 1) } coAnswers {
            delay(500)
            handlers["close"]?.invoke("4401")
            throw BandwidthRTCError.ConnectionFailed("closed")
        }

        handlers["close"]?.invoke("1006")
        runCurrent()
        brtc.disconnect()
        advanceUntilIdle()

        assertEquals(emptyList<String>(), events)
        // The reserved code ended the recovery: no second attempt was made
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-78 G16 disconnect() from inside a successful recovery's first stream callback stops the rest and starts no trace`() = runTest {
        val brtc = buildBrtc(this).also {
            it.callStatsTraceIntervalMs = 1_000
            it.inCallStatsTraceIntervalMs = 1_000
        }
        val events = mutableListOf<String>()
        var left = false
        val tracedAfterLeaving = mutableListOf<String>()
        val sink = com.bandwidth.rtc.util.LogSink { _, _, message ->
            if (left && (message.startsWith("Call stats") || message.startsWith("In-call stats"))) {
                tracedAfterLeaving.add(message)
            }
        }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
        brtc.onStreamUnavailable = { id ->
            events.add("unavailable $id connected=${brtc.isConnected}")
            kotlinx.coroutines.runBlocking { brtc.disconnect() }
            left = true
        }
        brtc.onStreamRecovered = { events.add("recovered ${it.streamId}") }
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onError = { events.add("error") }
        // call-1 comes back, call-2 does not, and a new call-3 is presented
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-3", "v1"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        com.bandwidth.rtc.util.Logger.addSink(sink)
        try {
            handlers["close"]?.invoke("1006")
            // Bounded: a trace left running would keep a run to idle going for ever
            advanceTimeBy(10_000)
        } finally {
            com.bandwidth.rtc.util.Logger.removeSink(sink)
            brtc.disconnect()
        }

        assertEquals(listOf("unavailable call-2 connected=true"), events)
        assertEquals("no stats trace on a session that was left", emptyList<String>(), tracedAfterLeaving)
        // The leave went out on the recovered session
        coVerify(atLeast = 1) { sig.disconnect() }
        assertFalse(brtc.isConnected)
        assertNull(brtc.signaling)
    }

    @Test
    fun `R-79 G16 disconnect() from inside a terminal end's first stream-ended callback stops the rest and the terminal error`() = runTest {
        for (code in listOf("4401", "4409")) {
            val brtc = buildBrtc(this)
            val events = mutableListOf<String>()
            brtc.connect(authParams)
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
            brtc.onStreamUnavailable = {
                events.add("unavailable")
                kotlinx.coroutines.runBlocking { brtc.disconnect() }
            }
            brtc.onError = { events.add("error") }
            clearMocks(sig, answers = false, recordedCalls = true)

            handlers["close"]?.invoke(code)
            advanceUntilIdle()

            assertEquals("code $code", listOf("unavailable"), events)
            coVerify(exactly = 0) { sig.connect(any(), any(), any()) }
            assertFalse(brtc.isConnected)
        }
    }

    /** R-78 from the other two kinds of callback a successful recovery delivers. */
    @Test
    fun `R-78 G16 disconnect() from inside a recovered or available callback stops the rest`() = runTest {
        for (from in listOf("recovered", "available")) {
            val brtc = buildBrtc(this)
            val events = mutableListOf<String>()
            brtc.connect(authParams)
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
            val leave: (String) -> Unit = { kind ->
                events.add(kind)
                if (kind == from) {
                    kotlinx.coroutines.runBlocking { brtc.disconnect() }
                }
            }
            brtc.onStreamUnavailable = { leave("unavailable") }
            brtc.onStreamRecovered = { leave("recovered") }
            brtc.onStreamAvailable = { leave("available") }
            // Both come back, and two new streams are presented
            coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
                streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
                streamAvailable.captured(liveStream("call-2", "u2"), listOf(MediaType.AUDIO), null)
                streamAvailable.captured(liveStream("call-3", "v1"), listOf(MediaType.AUDIO), null)
                streamAvailable.captured(liveStream("call-4", "w1"), listOf(MediaType.AUDIO), null)
                "answer"
            }

            handlers["close"]?.invoke("1006")
            advanceUntilIdle()

            val expected = if (from == "recovered") listOf("recovered") else listOf("recovered", "recovered", "available")
            assertEquals("from $from", expected, events)
            assertFalse(brtc.isConnected)
        }
    }

    /** A new session started from the same handler does not make the old session's error heard. */
    @Test
    fun `R-79 G16 disconnect() then connect() inside a terminal end's stream-ended callback gets no terminal error of the old session`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
        var restarted = false
        brtc.onStreamUnavailable = {
            events.add("unavailable")
            if (!restarted) {
                restarted = true
                kotlinx.coroutines.runBlocking {
                    brtc.disconnect()
                    brtc.connect(authParams)
                }
            }
        }
        brtc.onError = { events.add("error") }

        handlers["close"]?.invoke("4401")
        advanceUntilIdle()

        assertEquals(listOf("unavailable"), events)
        assertTrue("the new session is up", brtc.isConnected)
    }

    /**
     * A reserved close that arrives once the fresh connection is established but before it is
     * marked up ends the session (R-05), as it would a moment later: it is not taken for a plain
     * loss that starts a recovery of the new session.
     */
    @Test
    fun `R-05 G17 a reserved close as the fresh connection is marked up ends the session with one terminal error`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        var closed = false
        brtc.beforeSessionUp = {
            if (!closed) {
                closed = true
                coEvery { sig.recoverSession(any()) } returns recovered
                handlers["close"]?.invoke("4401")
            }
        }
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        // REC(1) of the old session and the fresh connection; no recovery of the new session
        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
        coVerify(exactly = 1) { sig.connect(authParams, null, null) }
        assertEquals(1, reported.size)
        val e = reported.single() as BandwidthRTCError
        assertTrue(e.terminal)
        assertEquals(BandwidthRTCErrorCode.CONNECTION_CLOSED, e.errorCode)
        assertFalse(brtc.isConnected)
    }

    /**
     * G16 (lead ruling: onReady is one more callback of the session): the fresh connection's
     * onReady is delivered on its own coroutine, so a disconnect() made as the fresh connection is
     * set up must keep it from reaching the application.
     */
    @Test
    fun `R-98 G16 disconnect() as the fresh connection is set up keeps its onReady from the app`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        advanceUntilIdle()
        var ready = 0
        brtc.onReady = { ready++ }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        // The fresh connection is set up and its onReady is on its way when the app leaves
        brtc.beforeSessionUp = { kotlinx.coroutines.runBlocking { brtc.disconnect() } }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(0, ready)
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-42 G16 disconnect() from a stream-ended callback before the fresh connection stops the rest and makes no fresh connection`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        brtc.onStreamUnavailable = { id ->
            events.add("unavailable")
            kotlinx.coroutines.runBlocking { brtc.disconnect() }
        }
        brtc.onError = { events.add("error") }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(listOf("unavailable"), events)
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        assertFalse(brtc.isConnected)
    }

    /**
     * Something that throws once the session is back is not a failed attempt: it must not discard
     * what the fields hold, which may by then be a new session, nor start another attempt. Here the
     * left session's media factory fails to release after another thread has connected again (the
     * connect() made from inside the release stands in for that thread). The SDK's own scope logs
     * what escapes; this one collects it.
     */
    @Test
    fun `R-66 a throw after a left recovery has finished does not discard the session connect() started meanwhile`() = runTest {
        val uncaught = mutableListOf<Throwable>()
        val sdkScope = CoroutineScope(
            kotlinx.coroutines.test.StandardTestDispatcher(testScheduler) +
                kotlinx.coroutines.SupervisorJob() +
                kotlinx.coroutines.CoroutineExceptionHandler { _, e -> uncaught.add(e) }
        )
        val brtc = BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = sdkScope).also {
            it.callStatsTraceIntervalMs = 0
            it.inCallStatsTraceIntervalMs = 0
            it.networkMonitor = network
            it.clock = { testScheduler.currentTime + suspendedMs }
        }
        try {
            brtc.connect(authParams)
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
            var cleanups = 0
            every { pcm.cleanup() } answers {
                cleanups++
                if (cleanups == 1) {
                    kotlinx.coroutines.runBlocking { brtc.connect(authParams) }
                    throw IllegalStateException("media factory release failed")
                }
            }
            // The recovery succeeds but brings nothing back
            coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }

            handlers["close"]?.invoke("1006")
            runCurrent()
            brtc.disconnect()
            advanceUntilIdle()

            coVerify(exactly = 1) { sig.recoverSession(any()) }
            assertTrue("the new session survives", brtc.isConnected)
            assertNotNull(brtc.signaling)
            assertNotNull(brtc.peerConnectionManager)
            assertEquals(listOf("media factory release failed"), uncaught.map { it.message })
        } finally {
            sdkScope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // G17: the one fresh connection is terminal until it is established (its media built)
    // -------------------------------------------------------------------------

    @Test
    fun `R-55 G17 a loss while the fresh connection's media is being built ends the session with one terminal error`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val errors = mutableListOf<Throwable>()
        brtc.onError = { errors.add(it) }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        var fresh = false
        var lost = false
        coEvery { sig.connect(any(), any(), null) } answers { fresh = true }
        coEvery { sig.setMediaPreferences(any()) } coAnswers {
            if (fresh && !lost) {
                lost = true
                // The reply came, then the socket closed while the media was being built
                handlers["close"]?.invoke("1006")
            }
            SetMediaPreferencesResult()
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        // The old session's one recovery connect, then the fresh connection, and no REC after it
        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
        coVerify(exactly = 1) { sig.connect(authParams, null, null) }
        assertEquals(1, errors.size)
        val e = errors.single() as BandwidthRTCError
        assertTrue(e.terminal)
        assertEquals(BandwidthRTCErrorCode.CONNECTION_LOST, e.errorCode)
        assertFalse(brtc.isConnected)
    }

    // -------------------------------------------------------------------------
    // G18: the fresh connection is a new device, tried again while refused for the fresh window
    // -------------------------------------------------------------------------

    /** Builds an instance whose every signaling client is made by the factory, recording its id. */
    private fun buildBrtcRecordingIds(scope: TestScope, ids: MutableList<String>): BandwidthRTC =
        BandwidthRTC(context = context, signaling = null, peerConnectionManager = pcm, scope = scope).also {
            it.callStatsTraceIntervalMs = 0
            it.inCallStatsTraceIntervalMs = 0
            it.networkMonitor = network
            it.clock = { scope.testScheduler.currentTime + suspendedMs }
            it.signalingClientFactory = { id ->
                ids.add(id)
                sig
            }
        }

    /** Fresh-connection tries (recover absent) are refused [refusals] times, then admitted. */
    private fun refuseFreshTries(refusals: Int): () -> Int {
        var tries = 0
        coEvery { sig.connect(any(), any(), null) } answers {
            tries++
            if (tries <= refusals) {
                throw BandwidthRTCError.ConnectionFailed("HTTP 409: the device is still connected")
            }
        }
        return { tries }
    }

    @Test
    fun `R-97 G18 one new uniqueId for the whole fresh phase, the same on every try and not the recovery connects' id`() = runTest {
        val ids = mutableListOf<String>()
        val brtc = buildBrtcRecordingIds(this, ids)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        val freshTries = refuseFreshTries(2)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        // First connect, REC(1), then three fresh tries
        assertEquals(3, freshTries())
        assertEquals(5, ids.size)
        val (first, rec, fresh1, fresh2, fresh3) = ids
        assertEquals(first, rec)
        assertNotEquals(rec, fresh1)
        assertEquals(fresh1, fresh2)
        assertEquals(fresh1, fresh3)
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-58 G18 fresh tries refused with 409 are tried again every pause with nothing for the app, then one onReady when admitted`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        advanceUntilIdle()
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onError = { events.add("error") }
        brtc.onReady = { events.add("ready") }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        val freshTries = refuseFreshTries(2)

        handlers["close"]?.invoke("1006")
        runCurrent()
        assertEquals(1, freshTries())
        advanceTimeBy(999)
        runCurrent()
        assertEquals(1, freshTries())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, freshTries())
        assertEquals("nothing per refused try", listOf("unavailable call-1"), events)
        advanceTimeBy(1_000)
        advanceUntilIdle()

        assertEquals(3, freshTries())
        assertEquals(listOf("unavailable call-1", "ready"), events)
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-57 G18 fresh tries refused for the whole fresh window give one terminal error when it ends, and no try at or after it`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions(freshConnectionWindowMs = 5_000))
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        val freshTries = refuseFreshTries(Int.MAX_VALUE)

        handlers["close"]?.invoke("1006")
        advanceTimeBy(4_999)
        runCurrent()
        assertEquals("tries at 0, 1, 2, 3 and 4 s", 5, freshTries())
        assertTrue(reported.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        advanceUntilIdle()

        assertEquals(5, freshTries())
        assertEquals(1, reported.size)
        val e = reported.single() as BandwidthRTCError
        assertTrue(e.terminal)
        assertEquals(BandwidthRTCErrorCode.CONNECTION_LOST, e.errorCode)
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-95 G18 the fresh window defaults to 25 s + 20 s + 5 s and ends the session when it has passed`() = runTest {
        assertEquals(25_000L, RtcOptions.GATEWAY_RECOVERY_HOLD_MS)
        assertEquals(20_000L, RtcOptions.GATEWAY_TAKEOVER_MS)
        assertEquals(5_000L, RtcOptions.GATEWAY_REINVITE_WAIT_MS)
        assertEquals(50_000L, RtcOptions.DEFAULT_FRESH_CONNECTION_WINDOW_MS)
        assertEquals(50_000L, RtcOptions().freshConnectionWindowMs)

        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        val freshTries = refuseFreshTries(Int.MAX_VALUE)

        handlers["close"]?.invoke("1006")
        advanceTimeBy(49_999)
        runCurrent()
        assertTrue(reported.isEmpty())
        assertEquals(50, freshTries())
        advanceTimeBy(1)
        runCurrent()
        advanceUntilIdle()

        assertEquals(1, reported.size)
        assertEquals(50, freshTries())
    }

    @Test
    fun `R-55 G17 G18 a fresh try whose socket opened and then failed ends the session at once with no further try`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        val freshTries = refuseFreshTries(0)
        coEvery { sig.setMediaPreferences(any()) } throws BandwidthRTCError.ConnectionFailed("socket closed")

        handlers["close"]?.invoke("1006")
        runCurrent()

        assertEquals(1, freshTries())
        assertEquals(1, reported.size)
        assertTrue((reported.single() as BandwidthRTCError).terminal)
        advanceUntilIdle()
        assertEquals(1, freshTries())
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-59 G16 G18 disconnect() in the pause between fresh tries stops the phase with no further try and nothing for the app`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = { events.add("error") }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        val freshTries = refuseFreshTries(Int.MAX_VALUE)
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        val disconnect = launch { brtc.disconnect() }
        runCurrent()
        assertTrue("disconnect() returns at once", disconnect.isCompleted)
        advanceUntilIdle()

        assertEquals(1, freshTries())
        assertEquals(listOf("unavailable call-1"), events)
        // No socket opened, so no leave
        coVerify(exactly = 0) { sig.disconnect() }
        assertFalse(brtc.isConnected)
    }

    /**
     * R-59 (b): a fresh try whose socket is still opening when the application calls disconnect()
     * is abandoned at once, whether it would then have been admitted or refused: no setup on it and
     * no leave. One whose socket has already opened gets the leave (the row: a leave only if a
     * fresh socket opened).
     */
    @Test
    fun `R-59 G16 G18 disconnect() while a fresh try is opening abandons it, with a leave only if its socket opened`() = runTest {
        for (case in listOf("opening, would be admitted", "opening, would be refused", "opened, setting up")) {
            // The previous case's stubs must not reach this case's own first connect
            coEvery { sig.connect(any(), any(), any()) } just Runs
            coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult()
            val brtc = buildBrtc(this)
            brtc.connect(authParams)
            val events = mutableListOf<String>()
            brtc.onError = { events.add("error") }
            brtc.onReady = { events.add("ready") }
            coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
            var tries = 0
            coEvery { sig.connect(any(), any(), null) } coAnswers {
                tries++
                if (case != "opened, setting up") {
                    delay(500)
                }
                if (case == "opening, would be refused") {
                    throw BandwidthRTCError.ConnectionFailed("HTTP 409: the device is still connected")
                }
            }
            coEvery { sig.setMediaPreferences(any()) } coAnswers {
                delay(500)
                SetMediaPreferencesResult()
            }
            clearMocks(sig, answers = false, recordedCalls = true)

            handlers["close"]?.invoke("1006")
            runCurrent()
            brtc.disconnect()
            advanceUntilIdle()

            val opened = case == "opened, setting up"
            assertEquals(case, 1, tries)
            assertEquals(case, emptyList<String>(), events)
            coVerify(exactly = if (opened) 1 else 0) { sig.setMediaPreferences(any()) }
            coVerify(exactly = if (opened) 1 else 0) { sig.disconnect() }
            assertFalse(brtc.isConnected)
        }
    }

    @Test
    fun `R-16 G18 a loss once the fresh connection is established starts REC(1) with the new uniqueId`() = runTest {
        val ids = mutableListOf<String>()
        val recovers = mutableListOf<Int?>()
        val brtc = buildBrtcRecordingIds(this, ids)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), any()) } answers { recovers.add(thirdArg()) }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        assertTrue(brtc.isConnected)

        coEvery { sig.recoverSession(any()) } returns recovered
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        // REC(1) of the old session, the fresh connection, then REC(1) of the new session
        assertEquals(listOf<Int?>(1, null, 1), recovers)
        assertEquals(4, ids.size)
        assertNotEquals(ids[1], ids[2])
        assertEquals(ids[2], ids[3])
        assertTrue(brtc.isConnected)
    }

    // -------------------------------------------------------------------------
    // Fresh-phase guards (rows the auditor read as met but untested)
    // -------------------------------------------------------------------------

    /** Fresh tries (recover absent) are counted; setMediaPreferences on a fresh socket runs [onFresh]. */
    private fun onFreshSetup(onFresh: suspend () -> SetMediaPreferencesResult): () -> Int {
        var tries = 0
        var fresh = false
        coEvery { sig.connect(any(), any(), null) } answers {
            tries++
            fresh = true
        }
        coEvery { sig.setMediaPreferences(any()) } coAnswers {
            if (fresh) {
                onFresh()
            } else {
                SetMediaPreferencesResult()
            }
        }
        return { tries }
    }

    /**
     * The reply timeout itself is SignalingClient's (RPC_REPLY_TIMEOUT_MS, 45 s; see
     * SignalingClientTest's R-55): here the fresh socket opened and its setMediaPreferences failed
     * with that timeout's error 45 s later, which ends the session at once (G17) with no further try.
     */
    @Test
    fun `R-55 G17 G18 an open fresh try whose setMediaPreferences is never answered ends the session at the 45 s reply timeout with no further try`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        val freshTries = onFreshSetup {
            delay(45_000)
            throw BandwidthRTCError.SignalingError("No reply to setMediaPreferences within 45000ms")
        }

        handlers["close"]?.invoke("1006")
        advanceTimeBy(44_999)
        runCurrent()
        assertTrue(reported.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        advanceUntilIdle()

        assertEquals(1, freshTries())
        assertEquals(1, reported.size)
        val e = reported.single() as BandwidthRTCError
        assertTrue(e.terminal)
        assertEquals(BandwidthRTCErrorCode.CONNECTION_LOST, e.errorCode)
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-05 G17 G18 a reserved close on an open fresh try ends the session with CONNECTION_CLOSED and no further try`() = runTest {
        for (code in listOf("4401", "4409")) {
            coEvery { sig.connect(any(), any(), any()) } just Runs
            coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult()
            val brtc = buildBrtc(this)
            brtc.connect(authParams)
            val reported = mutableListOf<Throwable>()
            brtc.onError = { reported.add(it) }
            coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
            val freshTries = onFreshSetup {
                handlers["close"]?.invoke(code)
                throw BandwidthRTCError.ConnectionFailed("socket closed")
            }

            handlers["close"]?.invoke("1006")
            advanceUntilIdle()

            assertEquals("code $code", 1, freshTries())
            assertEquals("code $code", 1, reported.size)
            val e = reported.single() as BandwidthRTCError
            assertTrue(e.terminal)
            assertEquals("code $code", BandwidthRTCErrorCode.CONNECTION_CLOSED, e.errorCode)
            assertFalse(brtc.isConnected)
        }
    }

    @Test
    fun `R-83 G18 a network becoming available during the fresh pause starts the next try at once`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        val freshTries = refuseFreshTries(1)

        handlers["close"]?.invoke("1006")
        runCurrent()
        assertEquals(1, freshTries())
        advanceTimeBy(100)
        runCurrent()
        network.change("wifi available")
        runCurrent()

        assertEquals("the next try at 0.1 s, not 1 s", 2, freshTries())
        advanceUntilIdle()
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-68 G18 a session-level request queued through refused fresh tries is delivered once to the new session`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        coEvery { sig.requestOutboundConnection(any(), any()) } returns OutboundConnectionResult(accepted = true)
        val freshTries = refuseFreshTries(2)

        handlers["close"]?.invoke("1006")
        runCurrent()
        assertEquals(1, freshTries())
        val outbound = async { brtc.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER) }
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, freshTries())
        coVerify(exactly = 0) { sig.requestOutboundConnection(any(), any()) }

        advanceUntilIdle()

        assertEquals(3, freshTries())
        assertTrue(outbound.await().accepted)
        coVerify(exactly = 1) { sig.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER) }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-98 G16 no onReady for a first connect the app left while it was set up, nor for a gateway ready after disconnect()`() = runTest {
        // A first connect left while its setMediaPreferences is in flight
        coEvery { sig.setMediaPreferences(any()) } coAnswers {
            delay(500)
            SetMediaPreferencesResult()
        }
        val first = buildBrtc(this)
        var ready = 0
        first.onReady = { ready++ }
        val connecting = async { runCatching { first.connect(authParams) } }
        runCurrent()
        first.disconnect()
        advanceUntilIdle()
        connecting.await()
        assertEquals("first connect left while it was set up", 0, ready)

        // The gateway's ready arriving after disconnect() on a session that was up
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult()
        val second = buildBrtc(this)
        second.connect(authParams)
        advanceUntilIdle()
        second.onReady = { ready++ }
        val lateReady = handlers.getValue("ready")
        second.disconnect()
        lateReady("""{"endpointId":"endpoint-1","deviceId":"device-1"}""")
        advanceUntilIdle()
        assertEquals("a gateway ready after disconnect()", 0, ready)
    }

    // -------------------------------------------------------------------------
    // Gateway offers that arrive while the SDK is setting up its peers (JS reference fix, PR #31
    // 2d5a67e and 04b8921): applied once the peers are installed, in arrival order, one at a time;
    // the recovered callback waits for them; an offer left waiting when the app leaves is dropped.
    // -------------------------------------------------------------------------

    /** A subscribe offer for a new call, as the gateway sends it right after it gets our answers. */
    private fun callOffer(revision: Int = 2, from: String = "+15550002222") =
        """{"peerType":"subscribe","sdpOffer":"v=0 call","sdpRevision":$revision,"trackMetadata":{"c2":{"from":"$from","autoAccepted":false}}}"""

    @Test
    fun `R-37 a subscribe offer that arrives while the first connect's answer is in flight is applied and answered`() = runTest {
        coEvery { sig.setMediaPreferences(any()) } returns
            SetMediaPreferencesResult(subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer"))
        // The gateway has not yet replied to our answer when it sends its next offer
        coEvery { sig.answerSdp("answer", "subscribe") } coAnswers { delay(500) }
        coEvery { pcm.handleSubscribeSdpOffer(any(), any(), any()) } answers {
            streamAvailable.captured(liveStream("call-2", "c2"), listOf(MediaType.AUDIO), TrackMetadata(from = "+15550002222", autoAccepted = false))
            "call-answer"
        }
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        brtc.onStreamAvailable = { available.add(it) }

        val connecting = async { brtc.connect(authParams) }
        runCurrent()
        handlers["sdpOffer"]?.invoke(callOffer())
        advanceUntilIdle()
        connecting.await()

        coVerify(exactly = 1) { sig.answerSdp("call-answer", "subscribe") }
        assertEquals(listOf("call-2"), available.map { it.streamId })
        assertEquals("+15550002222", available.single().from)
    }

    @Test
    fun `R-37 a subscribe offer that arrives while the recovery's answer is in flight is applied to the new peer and answered`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available ${it.streamId} from=${it.from}") }
        brtc.onStreamRecovered = { events.add("recovered ${it.streamId}") }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        coEvery { sig.answerSdp("answer", "subscribe") } coAnswers { delay(500) }
        coEvery { pcm.handleSubscribeSdpOffer(any(), any(), any()) } answers {
            streamAvailable.captured(liveStream("call-2", "c2"), listOf(MediaType.AUDIO), TrackMetadata(from = "+15550002222", autoAccepted = false))
            "call-answer"
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        handlers["sdpOffer"]?.invoke(callOffer())
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer", "subscribe") }
        coVerify(exactly = 1) { sig.answerSdp("call-answer", "subscribe") }
        assertEquals(1, events.count { it == "recovered call-1" })
        assertEquals(1, events.count { it == "available call-2 from=+15550002222" })
        assertTrue(events.none { it.startsWith("unavailable") })
    }

    @Test
    fun `R-37 a publish offer that arrives while the recovery's publish answer is in flight is applied to the new peer and answered`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val recoveredEvents = mutableListOf<String>()
        brtc.onStreamRecovered = { recoveredEvents.add(it.streamId) }
        coEvery { sig.answerSdp("answer", "publish") } coAnswers { delay(500) }
        coEvery { pcm.handlePublishSdpOffer(any(), any()) } returns "pub-answer-2"
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        handlers["sdpOffer"]?.invoke("""{"peerType":"publish","sdpOffer":"v=0 publish again","sdpRevision":2}""")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer", "publish") }
        coVerify(exactly = 1) { sig.answerSdp("pub-answer-2", "publish") }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-37 the recovered callback waits until a gateway offer of the recovery round has been applied`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        val recoveredEvents = mutableListOf<String>()
        brtc.onStreamRecovered = { recoveredEvents.add(it.streamId) }
        // The gateway sends its next offer right after our answer to the recoverSession offer
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            handlers["sdpOffer"]?.invoke(callOffer())
            "answer"
        }
        coEvery { pcm.handleSubscribeSdpOffer(any(), any(), any()) } returns "call-answer"
        // and its reply to our answer to that offer is slow
        coEvery { sig.answerSdp("call-answer", "subscribe") } coAnswers { delay(2_000) }

        handlers["close"]?.invoke("1006")
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("not recovered while the round's offer is still being applied", emptyList<String>(), recoveredEvents)

        advanceUntilIdle()
        assertEquals(listOf("call-1"), recoveredEvents)
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-37 G18 a subscribe offer that arrives while the fresh connection's answer is in flight is applied and answered`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val available = mutableListOf<RtcStream>()
        brtc.onStreamAvailable = { available.add(it) }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        onFreshSetup { SetMediaPreferencesResult(subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer")) }
        coEvery { sig.answerSdp("answer", "subscribe") } coAnswers { delay(500) }
        coEvery { pcm.handleSubscribeSdpOffer(any(), any(), any()) } answers {
            streamAvailable.captured(liveStream("call-2", "c2"), listOf(MediaType.AUDIO), TrackMetadata(from = "+15550002222", autoAccepted = false))
            "call-answer"
        }

        handlers["close"]?.invoke("1006")
        runCurrent()
        handlers["sdpOffer"]?.invoke(callOffer())
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("call-answer", "subscribe") }
        assertEquals(listOf("call-2"), available.map { it.streamId })
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `R-37 gateway offers are applied one at a time in the order they arrived`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        advanceUntilIdle()
        var inFlight = 0
        var mostAtOnce = 0
        val applied = mutableListOf<Long?>()
        coEvery { pcm.handleSubscribeSdpOffer(any(), any(), any()) } coAnswers {
            inFlight++
            mostAtOnce = maxOf(mostAtOnce, inFlight)
            delay(100)
            applied.add(secondArg())
            inFlight--
            "answer"
        }

        handlers["sdpOffer"]?.invoke(callOffer(revision = 2))
        handlers["sdpOffer"]?.invoke(callOffer(revision = 3))
        advanceUntilIdle()

        assertEquals(listOf<Long?>(2, 3), applied)
        assertEquals("never two offers applied at once", 1, mostAtOnce)
    }

    @Test
    fun `R-78 G16 an offer waiting for the new peers when the app disconnects is discarded quietly`() = runTest {
        coEvery { sig.setMediaPreferences(any()) } returns
            SetMediaPreferencesResult(subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer"))
        coEvery { sig.answerSdp("answer", "subscribe") } coAnswers { delay(500) }
        coEvery { pcm.handleSubscribeSdpOffer(any(), any(), any()) } answers {
            streamAvailable.captured(liveStream("call-2", "c2"), listOf(MediaType.AUDIO), null)
            "call-answer"
        }
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onError = { events.add("error") }

        val connecting = async { runCatching { brtc.connect(authParams) } }
        runCurrent()
        handlers["sdpOffer"]?.invoke(callOffer())
        runCurrent()
        brtc.disconnect()
        advanceUntilIdle()
        connecting.await()

        coVerify(exactly = 0) { sig.answerSdp("call-answer", any()) }
        coVerify(exactly = 0) { pcm.handleSubscribeSdpOffer(any(), any(), any()) }
        assertEquals(emptyList<String>(), events)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** How far elapsed real time has run ahead of coroutine time, as while the process is frozen. */
    private var suspendedMs = 0L

    private fun buildBrtc(scope: TestScope): BandwidthRTC =
        BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = scope).also {
            it.callStatsTraceIntervalMs = 0
            it.inCallStatsTraceIntervalMs = 0
            it.networkMonitor = network
            it.clock = { scope.testScheduler.currentTime + suspendedMs }
        }

    private fun mockStream(id: String, trackIds: List<String> = emptyList()): MediaStream = mockMediaStream(id, trackIds)

    /**
     * A stream whose removeTrack/addTrack really change its track list, holding one live track, so a
     * test can see which tracks end up behind the application's object.
     */
    private fun liveStream(id: String, trackId: String): MediaStream {
        val stream = mockStream(id, trackIds = listOf(trackId))
        @Suppress("UNCHECKED_CAST")
        val tracks = MediaStream::class.java.getDeclaredField("audioTracks")
            .also { it.isAccessible = true }
            .get(stream) as MutableList<AudioTrack>
        tracks.forEach { every { it.state() } returns MediaStreamTrack.State.LIVE }
        every { stream.removeTrack(any<AudioTrack>()) } answers { tracks.remove(firstArg<AudioTrack>()) }
        every { stream.addTrack(any<AudioTrack>()) } answers { tracks.add(firstArg<AudioTrack>()) }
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
