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
            b.clock = { testScheduler.currentTime }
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
        verify(exactly = 1) { pcm.closePeerConnections(retainSubscribing = true) }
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
    fun `in a call, a recovery on new peers keeps every stream facade and reports each recovered once`() = runTest {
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
    fun `a known stream renegotiated onto new tracks outside a recovery is rewired silently`() = runTest {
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
    fun `the heartbeat watchdog is not armed before the first gateway PING`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)

        advanceTimeBy(60_000)
        runCurrent()

        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `steady PINGs keep the session and silence after the last PING is a lost connection`() = runTest {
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
    fun `a heartbeat timeout of zero turns the watchdog off`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions(heartbeatTimeoutMs = 0))

        heartbeat.captured()
        advanceTimeBy(60_000)
        runCurrent()

        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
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
    fun `R-56 R-96 a fresh connection whose socket has not opened within the window ends the session`() = runTest {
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

        advanceTimeBy(19_999)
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
    fun `R-55 R-82 R-96 offline past the window ends the streams, makes one fresh connection, then one terminal error`() = runTest {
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
        coVerify(exactly = 1) { sig.connect(any(), any(), null) }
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
    fun `R-74 R-49 a queued action stays queued through a rebuild that fails and is delivered after the next attempt`() = runTest {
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
    fun `R-71 connect() during a recovery that ends for good fails with the terminal error`() = runTest {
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
        coVerify(exactly = 1) { sig.connect(any(), any(), null) }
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
