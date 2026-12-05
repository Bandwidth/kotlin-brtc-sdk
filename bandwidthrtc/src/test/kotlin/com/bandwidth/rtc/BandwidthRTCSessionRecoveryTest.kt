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
import com.bandwidth.rtc.util.LogLevel
import com.bandwidth.rtc.util.LogSink
import com.bandwidth.rtc.util.Logger
import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.webrtc.AudioTrack
import java.util.Collections
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Session recovery: any loss of the gateway connection the application did not ask for is
 * recovered rather than ending the session. Timing runs on the test scheduler's virtual clock.
 */
class BandwidthRTCSessionRecoveryTest {
    /**
     * A test that blocks the test thread (a runBlocking waiting on the test scheduler, say) fails
     * after this long instead of holding the whole run: each test runs on its own thread under it.
     */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)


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

    /**
     * connect() completes at the gateway's first ready (R-136). The mocked clients send it as the
     * gateway does, when connect() opens the session's first socket (not a recovery socket). Tests
     * about ready itself turn this off and send it themselves.
     */
    private var autoReady = true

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
        sig.sendsReadyOnConnect(handlers) { autoReady }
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
            s.sendsReadyOnConnect(h)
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
            s.sendsReadyOnConnect(h)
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

    /**
     * The streams held at a loss are read from the subscribing peer connection, and WebRTC answers
     * that read only on its signaling thread. Here that thread is reporting a failed peer connection
     * at the same moment: it has already taken the failure for a loss and is on its way into the
     * SDK (held at the hook until the read has started) while the socket close is handled on another
     * thread. The read must not wait for that thread with an SDK lock held, or neither gets out.
     */
    @Test
    fun `R-01 R-20 a socket close and a failed peer connection at the same moment do not wait for each other`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val signalingThreadInSdk = CountDownLatch(1)
        val readStarted = CountDownLatch(1)
        val signalingThreadDone = CountDownLatch(1)
        // WebRTC's signaling thread, delivering the failed peer connection
        val signalingThread = Thread({
            subscribeIce.captured(PeerConnection.IceConnectionState.FAILED)
            signalingThreadDone.countDown()
        }, "fake-signaling-thread")
        brtc.beforeConnectionLostLocked = {
            if (Thread.currentThread() === signalingThread) {
                signalingThreadInSdk.countDown()
                readStarted.await(5, TimeUnit.SECONDS)
            }
        }
        var readGotItsAnswer = false
        every { pcm.remoteStreamRefs() } answers {
            readStarted.countDown()
            // As the library's read does: answered once WebRTC's thread is free
            readGotItsAnswer = signalingThreadDone.await(5, TimeUnit.SECONDS)
            listOf(SubscribeStreamRef("remote-1", "1"))
        }
        signalingThread.start()
        // The failure was taken for a loss of the connected session before the close below
        assertTrue(signalingThreadInSdk.await(5, TimeUnit.SECONDS))

        handlers["close"]?.invoke("1006")
        signalingThread.join(10_000)

        assertTrue("the read of the streams held at the loss waited on WebRTC's thread, which waited on the SDK", readGotItsAnswer)
        assertFalse("WebRTC's thread got out", signalingThread.isAlive)
        advanceUntilIdle()
        // One recovery, with the streams read, and the session back
        val params = slot<RecoverSessionParams>()
        coVerify(exactly = 1) { sig.recoverSession(capture(params)) }
        assertEquals(listOf(SubscribeStreamRef("remote-1", "1")), params.captured.subscribeStreams)
        assertTrue(brtc.isConnected)
        brtc.beforeConnectionLostLocked = null
        brtc.disconnect()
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
        // The first connect's own ready (R-113)
        handlers["ready"]?.invoke("""{"endpointId":"ep-1"}""")
        // The gateway sends ready on the recovery socket as soon as both rebuilt peers connect
        coEvery { pcm.waitForIceConnected() } coAnswers { handlers["ready"]?.invoke("""{"endpointId":"ep-1"}""") }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 1) { pcm.waitForIceConnected() }
        assertEquals(1, readyCount)
    }

    // -------------------------------------------------------------------------
    // Attempts and the window (nothing follows the window but the terminal error)
    // -------------------------------------------------------------------------

    @Test
    fun `R-45 R-51 refusals during recovery are retried once per interval until the window ends, then one terminal error`() = runTest {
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
        // Then nothing: no connect without recover beyond the application's own first one
        coVerify(exactly = 1) { sig.connect(any(), any(), null) }
        val error = reported.single() as BandwidthRTCError
        assertTrue(error.terminal)
        assertEquals(BandwidthRTCErrorCode.CONNECTION_LOST, error.errorCode)
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-46 abandons an attempt whose socket has not opened when the window ends, and the session ends`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 20_000))
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)
        // The first attempt's socket never opens
        coEvery { sig.connect(any(), any(), 1) } coAnswers { awaitCancellation() }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        advanceTimeBy(19_999)
        runCurrent()
        assertEquals(emptyList<String>(), events)

        advanceTimeBy(1)
        runCurrent()

        // The hung socket is closed and the session ends at once, at the end of the window
        verify(atLeast = 2) { sig.closeWithoutLeave() }
        assertEquals(listOf("unavailable call-1", "error"), events)
        advanceUntilIdle()
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-47 never abandons an attempt whose socket opened and awaits the recoverSession reply`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 20_000))
        coEvery { sig.recoverSession(any()) } coAnswers {
            delay(30_000)
            recovered
        }
        var reported: Throwable? = null
        brtc.onError = { reported = it }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceTimeBy(20_001)
        runCurrent()
        assertNull(reported)

        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        assertNull(reported)
    }

    @Test
    fun `R-47 an open attempt that fails after the window ends the session at once, with no further attempt`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 20_000))
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)
        coEvery { sig.recoverSession(any()) } coAnswers {
            delay(25_000)
            throw BandwidthRTCError.WebSocketDisconnected()
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceTimeBy(24_999)
        runCurrent()
        assertEquals(emptyList<String>(), events)

        advanceTimeBy(1)
        runCurrent()

        assertEquals(listOf("unavailable call-1", "error"), events)
        advanceUntilIdle()
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
    }

    /**
     * R-42: a refused recoverSession is a failed attempt of the same
     * recovery: the pause, then the next attempt with the same id. Never setMediaPreferences, never
     * a connect without recover.
     */
    @Test
    fun `R-42 a refused recoverSession is a failed attempt, followed after the pause by the next one`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } returnsMany listOf(RecoverSessionResult(recovered = false, reason = "cannotRecover"), recovered)
        var readyCount = 0
        brtc.onReady = { readyCount++ }
        var reported: Throwable? = null
        brtc.onError = { reported = it }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        coVerify(exactly = 1) { sig.connect(authParams, null, 1) }
        // The socket the gateway refused on is closed
        verify(atLeast = 1) { sig.closeWithoutLeave() }
        advanceTimeBy(999)
        runCurrent()
        coVerify(exactly = 0) { sig.connect(authParams, null, 2) }
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.connect(authParams, null, 2) }
        coVerify(exactly = 2) { sig.recoverSession(any()) }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        coVerify(exactly = 0) { sig.setMediaPreferences(any()) }
        assertTrue(brtc.isConnected)
        assertNull(reported)
        assertEquals("a recovered session is the same session", 0, readyCount)
    }

    /**
     * R-43: a gateway from before session recovery answers recoverSession with
     * method-not-found. The SDK sets that same socket up as a first connect would, with the same id:
     * setMediaPreferences, an answer per offer, one offerSdp for what is published. For the app it
     * is R-105: each held stream ended once the setup is done, no error, and no second onReady
     * although the gateway sends ready for this setup (R-108). A later loss is REC(n+1).
     */
    @Test
    fun `R-43 a gateway that does not know recoverSession gets an ordinary setup on the same connection`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val ids = mutableListOf<String>()
        val brtc = buildBrtcRecordingIds(this, ids)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = { events.add("error") }
        var ready = 0
        brtc.onReady = { ready++ }
        // connect() returns at the first connect's own ready: the session's one onReady (R-113, R-136)
        brtc.connect(authParams, RtcOptions(autoAccept = false))
        brtc.publish(audio = true)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        // The JSON-RPC reply to an unknown method, from a gateway without recoverSession
        coEvery { sig.recoverSession(any()) } throws BandwidthRTCError.RpcError(-32601, "method not found")
        coEvery { sig.setMediaPreferences(any()) } coAnswers {
            handlers["ready"]?.invoke("""{"endpointId":"ep-1","deviceId":"dev-2"}""")
            SetMediaPreferencesResult(
                publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer-2"),
                subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer-2")
            )
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(exactly = 1) { sig.setMediaPreferences(false) }
        coVerify(exactly = 1) { sig.answerSdp(any(), "publish") }
        coVerify(exactly = 1) { sig.answerSdp(any(), "subscribe") }
        coVerify(exactly = 1) { sig.offerSdp(any(), "publish") }
        coVerify(exactly = 1) { sig.connect(any(), any(), 1) }
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        assertEquals(listOf("unavailable call-1"), events)
        assertEquals("the gateway's ready for this setup is a repeat: no second onReady", 1, ready)

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()
        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        assertEquals("one id throughout", 1, ids.toSet().size)
    }

    @Test
    fun `R-42 an error reply to recoverSession other than method-not-found is a failed attempt`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        var replies = 0
        coEvery { sig.recoverSession(any()) } coAnswers {
            if (++replies == 1) {
                throw BandwidthRTCError.RpcError(-32000, "recovery failed")
            }
            recovered
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 2) { sig.recoverSession(any()) }
        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        coVerify(exactly = 0) { sig.setMediaPreferences(any()) }
        assertTrue(brtc.isConnected)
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
    fun `R-45 call streams are reported ended before the terminal error`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(listOf("unavailable call-1", "error"), events)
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

    /**
     * R-60: nothing is queued during a recovery. A hang-up made while the
     * session is recovering fails at once with NotConnected and is never sent, then or after the
     * recovery; the call is untouched and comes back. Made again afterwards, it goes out as usual.
     */
    @Test
    fun `R-60 a hang-up during a recovery fails at once and is never sent, then or after the recovery`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onStreamRecovered = { events.add("recovered ${it.streamId}") }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")

        handlers["close"]?.invoke("1006")
        runCurrent()
        val during = runCatching { brtc.hangupConnection("+15551234567", EndpointType.PHONE_NUMBER) }
        assertFalse(brtc.isConnected)
        advanceUntilIdle()

        assertTrue(during.exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(brtc.isConnected)
        assertEquals("the call is untouched and comes back", listOf("recovered call-1"), events)
        coVerify(exactly = 0) { sig.hangupConnection(any(), any()) }

        // Made again after the recovery: sent as usual
        assertEquals("ok", brtc.hangupConnection("+15551234567", EndpointType.PHONE_NUMBER).result)
        coVerify(exactly = 1) { sig.hangupConnection("+15551234567", EndpointType.PHONE_NUMBER) }
    }

    /**
     * R-63: DTMF sent during a recovery is dropped at once and logged: no tone then or after
     * the recovery, and no throw, as with no session at all. A tone sent afterwards is played.
     */
    @Test
    fun `R-63 DTMF sent during a recovery is dropped, not played then or after the recovery`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")

        handlers["close"]?.invoke("1006")
        runCurrent()
        brtc.sendDtmf("5")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        verify(exactly = 0) { pcm.sendDtmf(any(), any(), any()) }
        brtc.sendDtmf("6")
        verify(exactly = 1) { pcm.sendDtmf("6", 100, 50) }
    }

    /**
     * R-105: the gateway found no call to bring back and set the session up afresh on this
     * connection, so recoverSession answers recovered with no surviving streams. The session goes
     * on: each held stream is reported ended once the recovery has completed, published streams
     * are offered again, no error and no ready, and a later loss is an ordinary recovery with the
     * next recover count and the same id.
     */
    @Test
    fun `R-105 a recovery with no surviving streams ends those streams and the session continues`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val ids = mutableListOf<String>()
        val brtc = buildBrtcRecordingIds(this, ids)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onStreamRecovered = { events.add("recovered ${it.streamId}") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams)
        var ready = 0
        brtc.onReady = { ready++ }
        brtc.publish(audio = true)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
        events.clear()
        clearMocks(sig, answers = false, recordedCalls = true)

        // The recovery's offers carry no call track: nothing comes back
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("unavailable call-1", "unavailable call-2"), events)
        assertEquals(0, ready)
        coVerify(exactly = 1) { sig.offerSdp(any(), "publish") }
        coVerify(exactly = 0) { sig.setMediaPreferences(any()) }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }

        // A call offered afterwards arrives as usual, and a later loss is an ordinary recovery
        streamAvailable.captured(liveStream("call-3", "v1"), listOf(MediaType.AUDIO), null)
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        assertTrue(events.contains("available call-3"))
        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        assertEquals("one id throughout", 1, ids.toSet().size)
        assertTrue(events.none { it == "error" })
    }

    /**
     * R-117: an action made at any point of a recovery fails at once with
     * NotConnected, and nothing of it is sent on any socket, whatever the recovery's outcome:
     * (a) in the pause between attempts, (b) while an attempt's socket opens, (c) while the
     * recoverSession reply is awaited, (d) after recovered:true while the new peers are rebuilt.
     * isConnected reads false throughout.
     */
    @Test
    fun `R-117 an action made at any point of a recovery fails at once and nothing of it is sent`() = runTest {
        for (point in listOf("a pause", "a socket opening", "the recoverSession reply", "the rebuild")) {
            clearMocks(sig, pcm, answers = false, recordedCalls = true)
            coEvery { sig.connect(any(), any(), any()) } returns Unit
            // The session's first socket still gets the gateway's ready (R-136)
            sig.sendsReadyOnConnect(handlers) { autoReady }
            coEvery { sig.recoverSession(any()) } returns recovered
            coEvery { pcm.waitForIceConnected() } returns Unit
            every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
            val brtc = buildBrtc(this)
            brtc.connect(authParams)
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
            when (point) {
                "a pause" -> coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("offline")
                "a socket opening" -> coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(1_000) }
                "the recoverSession reply" -> coEvery { sig.recoverSession(any()) } coAnswers {
                    delay(1_000)
                    recovered
                }
                else -> coEvery { pcm.waitForIceConnected() } coAnswers { delay(1_000) }
            }
            clearMocks(sig, pcm, answers = false, recordedCalls = true)

            handlers["close"]?.invoke("1006")
            runCurrent()
            if (point == "the rebuild") {
                // recovered:true has been answered; the new peers are still connecting
                coVerify(exactly = 1) { sig.recoverSession(any()) }
            }
            val results = listOf(
                runCatching { brtc.hangupConnection("call-1", EndpointType.CALL_ID) },
                runCatching { brtc.acceptStream() },
                runCatching { brtc.declineStream() },
                runCatching { brtc.publish(audio = true) },
                runCatching { brtc.requestOutboundConnection("+15557654321", EndpointType.PHONE_NUMBER) }
            )
            assertFalse("$point: isConnected reads false", brtc.isConnected)
            advanceUntilIdle()

            for (result in results) {
                assertTrue("$point: ${result.exceptionOrNull()}", result.exceptionOrNull() is BandwidthRTCError.NotConnected)
            }
            assertTrue("$point: the session recovered", brtc.isConnected)
            coVerify(exactly = 0) { sig.hangupConnection(any(), any()) }
            coVerify(exactly = 0) { sig.acceptStream() }
            coVerify(exactly = 0) { sig.declineStream() }
            coVerify(exactly = 0) { sig.requestOutboundConnection(any(), any()) }
            coVerify(exactly = 0) { sig.offerSdp(any(), any()) }
            verify(exactly = 0) { pcm.addLocalTracks(any()) }
            brtc.disconnect()
        }
    }

    /** R-117 (e): the same action made from inside onStreamRecovered, or after it, is sent at once. */
    @Test
    fun `R-117 an action made from inside onStreamRecovered is sent at once`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")
        val results = mutableListOf<Result<HangupResult>>()
        brtc.onStreamRecovered = { event ->
            launch { results.add(runCatching { brtc.hangupConnection(event.streamId, EndpointType.CALL_ID) }) }
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(1, results.size)
        assertEquals("ok", results.single().getOrThrow().result)
        coVerify(exactly = 1) { sig.hangupConnection("call-1", EndpointType.CALL_ID) }
    }

    /** R-61: publish during a recovery fails at once; no local capture starts, then or later. */
    @Test
    fun `R-61 publish during a recovery fails at once and starts no local capture`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")

        handlers["close"]?.invoke("1006")
        runCurrent()
        val during = runCatching { brtc.publish(audio = true) }
        advanceUntilIdle()

        assertTrue(during.exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(brtc.isConnected)
        verify(exactly = 0) { pcm.addLocalTracks(any()) }
        coVerify(exactly = 0) { sig.offerSdp(any(), "publish") }
    }

    /**
     * R-66: disconnect() during a recovery returns at once and the app reads
     * disconnected. The attempts go on quietly with the same id; on the first recoverSession
     * answered recovered the leave goes out on that socket, with NO rebuild: no new peer
     * connections, no answerSdp, no offerSdp. A hang-up made during the recovery has already
     * failed and is never sent.
     */
    @Test
    fun `R-66 disconnect during recovery returns at once and leaves without rebuilding once recovered`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        val mixing = mockk<MixingAudioDevice>(relaxed = true)
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.publish(audio = true)
        brtc.mixingDevice = mixing
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")
        clearMocks(sig, pcm, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        val hangup = runCatching { brtc.hangupConnection("x", EndpointType.CALL_ID) }
        val disconnect = launch { brtc.disconnect() }
        runCurrent()
        assertTrue("disconnect() returns at once", disconnect.isCompleted)
        assertFalse("the app reads disconnected at once", brtc.isConnected)

        assertTrue(hangup.exceptionOrNull() is BandwidthRTCError.NotConnected)
        // R-129: the media goes with the return, not when the quiet attempts end
        verifyOrder {
            pcm.cleanup()
            mixing.release()
        }

        advanceUntilIdle()
        disconnect.join()
        verify(exactly = 1) { mixing.release() }

        // The second attempt was answered recovered; the leave then went out on it
        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(exactly = 1) { sig.disconnect() }
        coVerifyOrder {
            sig.recoverSession(any())
            sig.disconnect()
        }
        // Nothing rebuilt for a session that is only left
        verify(exactly = 0) { pcm.setupPublishingPeerConnection() }
        verify(exactly = 0) { pcm.setupSubscribingPeerConnection() }
        coVerify(exactly = 0) { sig.answerSdp(any(), any()) }
        coVerify(exactly = 0) { sig.offerSdp(any(), any()) }
        coVerify(exactly = 0) { sig.hangupConnection(any(), any()) }
        assertFalse(brtc.isConnected)
    }

    /**
     * R-114: connect() while the leave of a left session is still owed stops the background
     * attempts at once, abandoning one in flight with no leave for the old session, and is a new
     * session's first connect: no recover, the same id, setMediaPreferences, onReady once, and
     * recover=1 on its first loss. Nothing of the old session reaches the app.
     */
    @Test
    fun `R-114 connect() while the leave is owed stops the background attempts and starts a new session`() = runTest {
        for (case in listOf("in a pause", "while an attempt's socket opens", "while an attempt awaits its reply")) {
            clearMocks(sig, pcm, answers = false, recordedCalls = true)
            coEvery { sig.connect(any(), any(), any()) } returns Unit
            // The session's first socket still gets the gateway's ready (R-136)
            sig.sendsReadyOnConnect(handlers) { autoReady }
            coEvery { sig.recoverSession(any()) } returns recovered
            val ids = mutableListOf<String>()
            val brtc = buildBrtcRecordingIds(this, ids)
            val events = mutableListOf<String>()
            brtc.onStreamAvailable = { events.add("available") }
            brtc.onStreamUnavailable = { events.add("unavailable") }
            brtc.onStreamRecovered = { events.add("recovered") }
            brtc.onError = { events.add("error") }
            brtc.connect(authParams)
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
            events.clear()
            when (case) {
                "in a pause" -> coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("offline")
                "while an attempt's socket opens" -> coEvery { sig.connect(any(), any(), 1) } coAnswers { awaitCancellation() }
                else -> coEvery { sig.recoverSession(any()) } coAnswers { awaitCancellation() }
            }

            handlers["close"]?.invoke("1006")
            runCurrent()
            brtc.disconnect()
            runCurrent()
            clearMocks(sig, answers = false, recordedCalls = true)
            coEvery { sig.connect(any(), any(), any()) } returns Unit
            // The session's first socket still gets the gateway's ready (R-136)
            sig.sendsReadyOnConnect(handlers) { autoReady }
            coEvery { sig.recoverSession(any()) } returns recovered
            var ready = 0
            brtc.onReady = { ready++ }
            brtc.connect(authParams)
            handlers["ready"]?.invoke("""{"endpointId":"ep-1","deviceId":"dev-1"}""")
            advanceUntilIdle()

            assertTrue(case, brtc.isConnected)
            coVerify(exactly = 1) { sig.connect(any(), any(), null) }
            coVerify(exactly = 1) { sig.setMediaPreferences(any()) }
            coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
            coVerify(exactly = 0) { sig.recoverSession(any()) }
            // No leave for the old session
            coVerify(exactly = 0) { sig.disconnect() }
            assertEquals(case, 1, ready)
            assertEquals("$case: nothing of the old session reaches the app", emptyList<String>(), events)
            assertEquals("$case: one id", 1, ids.toSet().size)

            handlers["close"]?.invoke("1006")
            advanceUntilIdle()
            coVerify(exactly = 1) { sig.connect(any(), any(), 1) }
            brtc.disconnect()
        }
    }

    /**
     * R-115: no callback of any kind once disconnect() has returned: not when the leave is
     * delivered on a later attempt, nor for a gateway ready on that recovery socket before it.
     */
    @Test
    fun `R-115 no callback of any kind after disconnect() returned, as the leave is delivered on a later attempt`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available") }
        brtc.onStreamUnavailable = { events.add("unavailable") }
        brtc.onStreamRecovered = { events.add("recovered") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams)
        brtc.onReady = { events.add("ready") }
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("offline")
        coEvery { sig.recoverSession(any()) } coAnswers {
            handlers["ready"]?.invoke("""{"endpointId":"ep-1","deviceId":"dev-1"}""")
            handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 late","sdpRevision":7}""")
            recovered
        }

        handlers["close"]?.invoke("1006")
        runCurrent()
        brtc.disconnect()
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(atLeast = 1) { sig.disconnect() }
        // The offer on the socket kept only for the leave is not applied or answered
        coVerify(exactly = 0) { pcm.handleSubscribeSdpOffer(any(), any(), any()) }
        coVerify(exactly = 0) { sig.answerSdp(any(), any()) }
        assertEquals(emptyList<String>(), events)
    }

    /**
     * R-66: a background attempt after disconnect() answered method-not-found, by a
     * gateway from before session recovery, which has no session of ours to leave: no setup, no
     * leave; the socket is closed bare and the attempts stop, with no callback.
     */
    @Test
    fun `R-66 method-not-found on a background attempt after disconnect() closes the socket with no setup, no leave and no further attempt`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams)
        brtc.onReady = { events.add("ready") }
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("offline")
        coEvery { sig.recoverSession(any()) } throws BandwidthRTCError.RpcError(-32601, "method not found")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        brtc.disconnect()
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(exactly = 0) { sig.setMediaPreferences(any()) }
        coVerify(exactly = 0) { sig.disconnect() }
        verify(atLeast = 1) { sig.closeWithoutLeave() }
        coVerify(exactly = 0) { sig.connect(any(), any(), 3) }
        assertEquals(emptyList<String>(), events)
        assertFalse(brtc.isConnected)
    }

    /**
     * R-104: a call that needs the user's accept reaches the app with
     * autoAccepted false when its trackMetadata entry has no autoAccepted field (gateways already
     * deployed omit it when false), and when it has no entry at all.
     */
    @Test
    fun `R-104 a missing autoAccepted reaches the app as false`() = runTest {
        val brtc = buildBrtc(this)
        val accepted = mutableMapOf<String, Boolean?>()
        brtc.onStreamAvailable = { accepted[it.streamId] = it.autoAccepted }
        brtc.connect(authParams)

        streamAvailable.captured(liveStream("no-field", "t1"), listOf(MediaType.AUDIO), TrackMetadata(from = "+15550001111"))
        streamAvailable.captured(liveStream("no-entry", "t2"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("accepted", "t3"), listOf(MediaType.AUDIO), TrackMetadata(autoAccepted = true))

        assertEquals(mapOf("no-field" to false, "no-entry" to false, "accepted" to true), accepted)
    }

    /**
     * R-26: a call the recovery presents that the SDK did not hold gets its caller details. The
     * recoverSession answer's subscribe offer carries them in trackMetadata and, from newer
     * gateways, in streamMetadata; both reach the new
     * subscribing peer with that offer.
     */
    @Test
    fun `R-26 the caller details in the recoverSession answer's subscribe offer reach the new subscribing peer`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val byTrack = mapOf("ep-1-c9-t1-audio" to TrackMetadata(from = "+15550009999", autoAccepted = false))
        val byStream = mapOf("ep-1-c9-t1-stream" to TrackMetadata(from = "+15550009999", fromType = "PHONE_NUMBER", autoAccepted = false))
        coEvery { sig.recoverSession(any()) } returns recovered.copy(
            subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer", trackMetadata = byTrack, streamMetadata = byStream)
        )

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 1) { pcm.answerInitialOffer("sub-offer", PeerConnectionType.SUBSCRIBE, byTrack, byStream) }
        assertTrue(brtc.isConnected)
    }

    /**
     * R-119 (split from R-103): a call already waiting for the device at its first connect is presented by the
     * setMediaPreferences answer's subscribe offer, which carries its caller details in trackMetadata
     * and, from newer gateways, streamMetadata. Named as JS #31 names it.
     */
    @Test
    fun `R-119 a call waiting at the first connect gets the details its setMediaPreferences answer carries`() = runTest {
        val byTrack = mapOf("ep-1-c3-t1-audio" to TrackMetadata(from = "+15550003333", autoAccepted = false))
        val byStream = mapOf("ep-1-c3-t1-stream" to TrackMetadata(from = "+15550003333", fromType = "PHONE_NUMBER", autoAccepted = false))
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
            publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer"),
            subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer", trackMetadata = byTrack, streamMetadata = byStream)
        )
        val brtc = buildBrtc(this)

        brtc.connect(authParams)

        coVerify(exactly = 1) { pcm.answerInitialOffer("sub-offer", PeerConnectionType.SUBSCRIBE, byTrack, byStream) }
        assertTrue(brtc.isConnected)
    }

    /**
     * R-26 with R-43: the ordinary setup on a gateway without recoverSession is answered like a
     * recovery answer, so a call its subscribe offer presents gets the details beside it. A guard:
     * the setup already goes through the recovery's rebuild. Named as JS #31 names it.
     */
    @Test
    fun `R-26 R-43 a call the setup on a gateway without recoverSession presents gets the details its setMediaPreferences answer carries`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val byTrack = mapOf("ep-1-c4-t1-audio" to TrackMetadata(from = "+15550004444", autoAccepted = false))
        val byStream = mapOf("ep-1-c4-t1-stream" to TrackMetadata(from = "+15550004444", fromType = "PHONE_NUMBER", autoAccepted = false))
        coEvery { sig.recoverSession(any()) } throws BandwidthRTCError.RpcError(-32601, "method not found")
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
            publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer-2"),
            subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer-2", trackMetadata = byTrack, streamMetadata = byStream)
        )

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 1) { pcm.answerInitialOffer("sub-offer-2", PeerConnectionType.SUBSCRIBE, byTrack, byStream) }
        assertTrue(brtc.isConnected)
    }

    /** R-66: disconnect() while the subscribe answer is being made: that answer is never sent. */
    @Test
    fun `R-66 disconnect() while the subscribe answer is being made leaves at once and sends nothing more of the rebuild`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available") }
        brtc.onStreamUnavailable = { events.add("unavailable") }
        brtc.onStreamRecovered = { events.add("recovered") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams)
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } coAnswers {
            delay(1_000)
            "late-answer"
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceTimeBy(500)
        runCurrent()
        coVerify(exactly = 1) { sig.answerSdp(any(), "publish") }
        brtc.disconnect()
        runCurrent()
        coVerify(exactly = 1) { sig.disconnect() }

        advanceUntilIdle()
        coVerify(exactly = 0) { sig.answerSdp("late-answer", "subscribe") }
        coVerify(exactly = 0) { sig.offerSdp(any(), any()) }
        coVerify(exactly = 0) { pcm.waitForIceConnected() }
        assertEquals(emptyList<String>(), events)
    }

    /**
     * R-115, every case from the row's start (two call streams, one published stream): once
     * disconnect() has returned, no callback of any kind, (a) when the leave is delivered on a
     * later attempt, (b) when the window ends, (c) for a ready and an sdpOffer on the recovery
     * socket before the leave, (d) when a recovery connect is closed with 4401 or 4409, which also
     * ends the background attempts with no further one.
     */
    @Test
    fun `R-115 no callback of any kind after disconnect() returned, in each of its four cases`() = runTest {
        for (case in listOf("a leave on a later attempt", "the window ends", "ready and offer before the leave", "4401", "4409")) {
            clearMocks(sig, pcm, answers = false, recordedCalls = true)
            coEvery { sig.connect(any(), any(), any()) } returns Unit
            // The session's first socket still gets the gateway's ready (R-136)
            sig.sendsReadyOnConnect(handlers) { autoReady }
            coEvery { sig.recoverSession(any()) } returns recovered
            every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
            val brtc = buildBrtc(this)
            val events = mutableListOf<String>()
            brtc.onStreamAvailable = { events.add("available") }
            brtc.onStreamUnavailable = { events.add("unavailable") }
            brtc.onStreamRecovered = { events.add("recovered") }
            brtc.onError = { events.add("error") }
            brtc.onReady = { events.add("ready") }
            brtc.connect(authParams, RtcOptions(recoveryWindowMs = 5_000))
            brtc.publish(audio = true)
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
            val before = events.toList()
            when (case) {
                "a leave on a later attempt" -> coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("offline")
                "the window ends" -> coEvery { sig.connect(any(), any(), match { it != null }) } throws BandwidthRTCError.ConnectionFailed("offline")
                "ready and offer before the leave" -> {
                    // The attempt is still connecting when disconnect() returns; only then do the
                    // ready, the offer and the recovered answer arrive on that socket. Without the
                    // delay the whole recovery ends before disconnect() is called, and the held
                    // streams it did not bring back end, as R-105 says they should.
                    coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(1_000) }
                    coEvery { sig.recoverSession(any()) } coAnswers {
                        handlers["ready"]?.invoke("""{"endpointId":"ep-1","deviceId":"dev-1"}""")
                        handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 late","sdpRevision":7}""")
                        recovered
                    }
                }
                else -> coEvery { sig.connect(any(), any(), 1) } coAnswers {
                    // The reserved close comes after disconnect() has returned: the first attempt
                    // starts at once, so without the delay it would end the session before the app left
                    delay(1_000)
                    handlers["close"]?.invoke(case)
                    throw BandwidthRTCError.WebSocketDisconnected()
                }
            }

            handlers["close"]?.invoke("1006")
            runCurrent()
            brtc.disconnect()
            advanceUntilIdle()

            // connect() returned at the first connect's own ready (R-136)
            assertEquals("$case: before", listOf("ready", "available", "available"), before)
            assertEquals("$case: nothing after disconnect() returned", before, events)
            assertFalse(case, brtc.isConnected)
            when (case) {
                "a leave on a later attempt" -> coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
                "the window ends" -> coVerify(exactly = 0) { sig.disconnect() }
                "ready and offer before the leave" -> {
                    coVerify(exactly = 1) { sig.recoverSession(any()) }
                    coVerify(exactly = 1) { sig.disconnect() }
                    coVerify(exactly = 0) { pcm.handleSubscribeSdpOffer(any(), any(), any()) }
                }
                else -> {
                    // The reserved close ends the background attempts: no further one
                    coVerify(exactly = 1) { sig.connect(any(), any(), 1) }
                    coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
                }
            }
        }
    }

    /**
     * R-67: a recovery the app left that never succeeds goes on quietly, an attempt every
     * pause from the loss, until the window measured from the loss ends; then nothing, no leave.
     */
    @Test
    fun `R-67 a left recovery that never succeeds tries every pause until the window ends, then nothing`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 5_000, recoveryAttemptIntervalMs = 1_000))
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        val attemptTimes = mutableMapOf<Int, Long>()
        coEvery { sig.connect(any(), any(), any()) } answers {
            thirdArg<Int?>()?.let { attemptTimes[it] = testScheduler.currentTime }
            throw BandwidthRTCError.ConnectionFailed("offline")
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        advanceTimeBy(1_500)
        brtc.disconnect()
        advanceUntilIdle()

        // From the loss at 0: attempts at 0, 1, 2, 3 and 4 s; disconnect() at 1.5 s neither stops
        // nor extends them; the window ends at 5 s
        assertEquals(mapOf(1 to 0L, 2 to 1_000L, 3 to 2_000L, 4 to 3_000L, 5 to 4_000L), attemptTimes)
        coVerify(exactly = 0) { sig.disconnect() }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        assertEquals(emptyList<String>(), events)
    }

    /** R-43: a setMediaPreferences that fails on that socket is a failed attempt, followed by the next one. */
    @Test
    fun `R-43 a failed setup after method-not-found is a failed attempt`() = runTest {
        val brtc = buildBrtc(this)
        var reported: Throwable? = null
        brtc.onError = { reported = it }
        brtc.connect(authParams)
        coEvery { sig.recoverSession(any()) } throws BandwidthRTCError.RpcError(-32601, "method not found")
        var setups = 0
        coEvery { sig.setMediaPreferences(any()) } coAnswers {
            if (++setups == 1) {
                throw BandwidthRTCError.WebSocketDisconnected()
            }
            SetMediaPreferencesResult()
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1001")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.connect(any(), any(), 1) }
        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        coVerify(exactly = 2) { sig.setMediaPreferences(any()) }
        assertTrue(brtc.isConnected)
        assertNull(reported)
    }

    /**
     * R-104 at the wire: a trackMetadata entry without autoAccepted, as deployed gateways send it
     * when false, decodes with the field missing, and the app reads false.
     */
    @Test
    fun `R-104 an sdpOffer entry without autoAccepted decodes with it missing and reaches the app as false`() = runTest {
        val decoded = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.decodeFromString(
            com.bandwidth.rtc.signaling.rpc.SDPOfferNotification.serializer(),
            """{"peerType":"subscribe","sdpOffer":"v=0","sdpRevision":2,"trackMetadata":{"ep-1-c-t1-audio":{"from":"+15550001111"}}}"""
        )
        val entry = decoded.trackMetadata!!.getValue("ep-1-c-t1-audio")
        assertNull("the field is missing on the wire", entry.autoAccepted)

        val brtc = buildBrtc(this)
        var accepted: Boolean? = null
        brtc.onStreamAvailable = { accepted = it.autoAccepted }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), entry)

        assertEquals(false, accepted)
    }

    /** R-116: every recoverSession carries the autoAccept this session's setMediaPreferences did. */
    @Test
    fun `R-116 every recoverSession carries this session's autoAccept`() = runTest {
        for (autoAccept in listOf(false, true)) {
            clearMocks(sig, answers = false, recordedCalls = true)
            val params = mutableListOf<RecoverSessionParams>()
            coEvery { sig.recoverSession(capture(params)) } returnsMany listOf(
                RecoverSessionResult(recovered = false, reason = "cannotRecover"),
                recovered
            )
            val brtc = buildBrtc(this)
            brtc.connect(authParams, RtcOptions(autoAccept = autoAccept))

            handlers["close"]?.invoke("1006")
            advanceUntilIdle()

            coVerify(exactly = 1) { sig.setMediaPreferences(autoAccept) }
            assertEquals("on every attempt", listOf(autoAccept, autoAccept), params.map { it.autoAccept })
            brtc.disconnect()
        }
    }

    /**
     * R-26: the gateway brings back a different call and none of the old ones: the old call ends,
     * the new one is presented, and the session goes on.
     */
    @Test
    fun `R-26 a recovery that brings back only a different call ends the old one and presents the new one`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-9", "n1"), listOf(MediaType.AUDIO), null)
            "answer"
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("unavailable call-1", "available call-9"), events)
    }

    @Test
    fun `R-67 disconnect during a recovery that fails reports nothing`() = runTest {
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
    // Attempt count, ready, wall clock
    // -------------------------------------------------------------------------

    @Test
    fun `R-50 R-92 R-105 the recover count runs on across losses, also after a recovery with no surviving streams, and starts again only with the app's connect()`() = runTest {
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

        // The third loss is recovered with no call stream to bring back (the gateway set the session
        // up afresh): the same session, so the count runs on
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        coVerify(exactly = 1) { sig.connect(authParams, null, 3) }
        coVerify(exactly = 1) { sig.connect(authParams, null, 4) }
        coVerify(exactly = 1) { sig.connect(authParams, null, null) }

        // Only the application's connect() starts a new session, which counts from 1 again
        brtc.disconnect()
        brtc.connect(authParams)
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        coVerify(exactly = 2) { sig.connect(authParams, null, 1) }
        assertEquals(listOf(1, 2, 3, 4, 1), params.map { it.attempt })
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
    fun `R-20 R-108 a repeated gateway ready on a recovery socket is not forwarded to the application`() = runTest {
        val brtc = buildBrtc(this)
        var readyCount = 0
        brtc.onReady = { readyCount++ }
        brtc.connect(authParams)
        handlers["ready"]?.invoke("""{"endpointId":"ep-1"}""")
        assertEquals(1, readyCount)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        // The gateway announces ready once the rebuilt peers connect
        handlers["ready"]?.invoke("""{"endpointId":"ep-1"}""")
        advanceUntilIdle()

        assertEquals("ready fires 0 times on a recovered session", 1, readyCount)
    }

    /**
     * R-113 (b): the first connection is lost before the gateway's ready. The recovery connection
     * brings the session's first ready, and onReady fires once with it: the app's ready is once per
     * session, at the first gateway ready on whichever socket. A repeat on that socket, and the
     * ready of a later recovery, are dropped (R-108).
     */
    @Test
    fun `R-113 (b) a session whose first connection is lost before ready gets onReady once, from the recovery connection`() = runTest {
        autoReady = false
        val brtc = buildBrtc(this)
        val received = mutableListOf<ReadyMetadata>()
        brtc.onReady = { received.add(it) }
        val connecting = async { runCatching { brtc.connect(authParams) } }
        runCurrent()
        // No ready on the first connection: it is lost first, while connect() waits for it
        // (R-136 (b)). The gateway sends ready on the recovery connection once the rebuilt peers
        // connect.
        coEvery { pcm.waitForIceConnected() } coAnswers {
            handlers["ready"]?.invoke("""{"endpointId":"ep-1","deviceId":"dev-1"}""")
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(connecting.await().isSuccess)
        assertTrue(brtc.isConnected)
        assertEquals("onReady once, from the recovery connection", 1, received.size)
        assertEquals("ep-1", received.single().endpointId)

        // A repeat on the same socket, then a second loss whose recovery brings ready again
        handlers["ready"]?.invoke("""{"endpointId":"ep-1","deviceId":"dev-1"}""")
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals("never a second onReady in the session", 1, received.size)
    }

    @Test
    fun `R-85 a window that ended while the app was suspended ends the session on resume`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 20_000))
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
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        assertEquals("streams are reported ended before the terminal error", listOf("unavailable call-1", "error"), events)
        assertFalse(brtc.isConnected)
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
    fun `R-28 R-96 R-105 a republish that fails after a recovery with no surviving streams is one non-terminal error and the session stays up`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        val reported = mutableListOf<Throwable>()
        brtc.onError = { reported.add(it) }
        brtc.connect(authParams)
        brtc.publish(audio = true)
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
    fun `R-82 R-96 offline past the recovery window ends the streams, then one terminal error`() = runTest {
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
        // A recovery connect every pause for the whole window, then nothing
        val attempts = (RtcOptions().recoveryWindowMs / RtcOptions().recoveryAttemptIntervalMs).toInt()
        coVerify(exactly = attempts) { sig.connect(any(), any(), any()) }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        val error = reported.single() as BandwidthRTCError
        assertTrue(error.terminal)
        assertEquals(BandwidthRTCErrorCode.CONNECTION_LOST, error.errorCode)
        assertFalse(brtc.isConnected)
    }

    // -------------------------------------------------------------------------
    // Nothing is queued: an outbound request during a recovery
    // -------------------------------------------------------------------------

    /** R-36: an outbound request made during a recovery fails at once and is never sent. */
    @Test
    fun `R-36 an outbound request made during a recovery fails at once and is never sent`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }
        coEvery { sig.requestOutboundConnection(any(), any()) } returns OutboundConnectionResult(accepted = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        val during = runCatching { brtc.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER) }
        advanceUntilIdle()

        assertTrue(during.exceptionOrNull() is BandwidthRTCError.NotConnected)
        assertTrue(brtc.isConnected)
        coVerify(exactly = 0) { sig.requestOutboundConnection(any(), any()) }
    }

    // -------------------------------------------------------------------------
    // One stateless offer rule. The same gate removal and rows are on VAPI-4678
    // (off main); whichever merges second takes the removal as an empty change.
    // -------------------------------------------------------------------------

    /** A gateway subscribe offer; applying it delivers [streams] (stream id, track id, caller). */
    private fun gatewayOffer(revision: Int, answer: String, vararg streams: Triple<String, String, String?>) {
        coEvery { pcm.handleSubscribeSdpOffer(any(), revision.toLong(), any()) } answers {
            for ((id, track, from) in streams) {
                streamAvailable.captured(liveStream(id, track), listOf(MediaType.AUDIO), from?.let { TrackMetadata(from = it) })
            }
            answer
        }
        handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 rev $revision","sdpRevision":$revision}""")
    }

    /** The caller each announced stream came with. */
    private fun recordCallers(brtc: BandwidthRTC): MutableMap<String, String?> {
        val fromOf = mutableMapOf<String, String?>()
        val record = brtc.onStreamAvailable
        brtc.onStreamAvailable = {
            fromOf[it.streamId] = it.from
            record?.invoke(it)
        }
        return fromOf
    }

    @Test
    fun `R-110 (a) after hangupConnection() and streamUnavailable for call 1, an offer for call 2 is applied, answered and shown with its details`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        val fromOf = recordCallers(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), TrackMetadata(from = "+15550001111"))
        events.clear()
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")

        brtc.hangupConnection("call-1", EndpointType.CALL_ID)
        // The gateway's re-offer without call 1
        streamUnavailableSlot.captured("call-1")
        assertFalse("hasActiveCall keeps its value after a hang-up, and gates nothing", brtc.hasActiveCall)
        gatewayOffer(5, "answer-call-2", Triple("call-2", "u1", "+15550002222"))
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer-call-2", "subscribe") }
        assertEquals(listOf("unavailable call-1", "available call-2"), events)
        assertEquals("+15550002222", fromOf["call-2"])
    }

    /** R-110 (b): call 1 is still held, so an offer that carries it again is a duplicate (as R-27). */
    @Test
    fun `R-110 (b) an offer that still carries call 1 before its streamUnavailable is answered, call 1 is not shown again (RemoteStreamRegistry, as R-27) and call 2 is`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        val fromOf = recordCallers(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")

        brtc.hangupConnection("call-1", EndpointType.CALL_ID)
        // Sent before the gateway saw the hang-up: it carries call 1 alone, then call 1 and call 2
        gatewayOffer(5, "answer-a", Triple("call-1", "t1", null))
        advanceUntilIdle()
        gatewayOffer(6, "answer-b", Triple("call-1", "t1", null), Triple("call-2", "u1", "+15550002222"))
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer-a", "subscribe") }
        coVerify(exactly = 1) { sig.answerSdp("answer-b", "subscribe") }
        assertEquals("no second streamAvailable for call 1; call 2 is shown", listOf("available call-2"), events)
        assertEquals("+15550002222", fromOf["call-2"])
    }

    @Test
    fun `R-110 (c) after streamUnavailable for call 1, the id call 1 offered again is shown`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")

        brtc.hangupConnection("call-1", EndpointType.CALL_ID)
        streamUnavailableSlot.captured("call-1")
        gatewayOffer(5, "answer", Triple("call-1", "t9", "+15550003333"))
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer", "subscribe") }
        assertEquals("the id is new to the SDK again", listOf("unavailable call-1", "available call-1"), events)
    }

    @Test
    fun `R-118 a hangupConnection() while holding no call changes nothing, and a stream offered afterwards is another call, shown with its details`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        val fromOf = recordCallers(brtc)
        brtc.connect(authParams)
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")
        brtc.requestOutboundConnection("+15550004444", EndpointType.PHONE_NUMBER)

        brtc.hangupConnection("+15550004444", EndpointType.PHONE_NUMBER)
        assertEquals("the hang-up shows the app nothing", emptyList<String>(), events)
        gatewayOffer(5, "answer", Triple("call-1", "t1", "+15550004444"))
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer", "subscribe") }
        assertEquals(listOf("available call-1"), events)
        assertEquals("+15550004444", fromOf["call-1"])
    }

    @Test
    fun `R-118 a stream offered while that hangupConnection() is in flight is another call, shown with its details`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        val fromOf = recordCallers(brtc)
        brtc.connect(authParams)
        brtc.requestOutboundConnection("+15550004444", EndpointType.PHONE_NUMBER)
        coEvery { pcm.handleSubscribeSdpOffer(any(), 5L, any()) } answers {
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), TrackMetadata(from = "+15550004444"))
            "answer"
        }
        coEvery { sig.hangupConnection(any(), any()) } coAnswers {
            // The gateway offers the call at the same moment as the hang-up
            handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 rev 5","sdpRevision":5}""")
            HangupResult(result = "ok")
        }

        brtc.hangupConnection("+15550004444", EndpointType.PHONE_NUMBER)
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer", "subscribe") }
        assertEquals("not suppressed, ended or delayed by the hang-up", listOf("available call-1"), events)
        assertEquals("+15550004444", fromOf["call-1"])
    }

    /**
     * R-103: a call waiting for the device is offered at once, in an sdpOffer that arrives while the
     * first setup is still finishing (its answers sent, connect() not yet returned). It is applied,
     * answered and shown with its details. The subscribe answerSdp yields after the offer arrives,
     * so the offer is handled inside that window, as it can be on a device.
     */
    @Test
    fun `R-103 an sdpOffer that arrives during the first setup is applied, answered and shown with its details`() = runTest {
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
            publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer"),
            subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer")
        )
        coEvery { pcm.handleSubscribeSdpOffer(any(), 2L, any()) } answers {
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), TrackMetadata(from = "+15550005555"))
            "answer-call-1"
        }
        var offered = false
        coEvery { sig.answerSdp(any(), "subscribe") } coAnswers {
            if (!offered) {
                offered = true
                handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 waiting call","sdpRevision":2}""")
                yield()
            }
        }
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        val fromOf = recordCallers(brtc)

        brtc.connect(authParams)
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { sig.answerSdp("answer-call-1", "subscribe") }
        assertEquals(listOf("available call-1"), events)
        assertEquals("+15550005555", fromOf["call-1"])
    }

    // -------------------------------------------------------------------------
    // onReconnecting and onReconnected
    // -------------------------------------------------------------------------

    /** Every app callback, in order, as one list. */
    private fun recordEvents(brtc: BandwidthRTC): MutableList<String> {
        val events = Collections.synchronizedList(mutableListOf<String>())
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onStreamRecovered = { events.add("recovered ${it.streamId}") }
        brtc.onReconnecting = { events.add("reconnecting") }
        brtc.onReconnected = { events.add("reconnected") }
        brtc.onError = { events.add("error") }
        return events
    }

    /**
     * onReconnecting once per loss, not per attempt; onReconnected once the recovery has
     * completed, after the onStreamRecovered batch and before the onStreamAvailable of a call
     * offered while the connection was being rebuilt.
     */
    @Test
    fun `R-120 R-124 onReconnecting once per loss, not per attempt, and onReconnected after the recovered streams, before a call offered during the rebuild`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        // The first attempt fails: still one onReconnecting
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-9", "n1"), listOf(MediaType.AUDIO), null)
            "answer"
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        assertEquals(listOf("reconnecting", "recovered call-1", "reconnected", "available call-9"), events)
    }

    /** With R-105: no stream came back; the session goes on and onReconnected follows the ends. */
    @Test
    fun `R-121 (b) R-105 onReconnected also when no stream came back, after their onStreamUnavailable`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("reconnecting", "unavailable call-1", "reconnected"), events)
    }

    /** With R-43: the ordinary setup on a gateway without recoverSession completes a recovery too. */
    @Test
    fun `R-121 (c) R-43 onReconnected after the ordinary setup on a gateway without recoverSession`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { sig.recoverSession(any()) } throws BandwidthRTCError.RpcError(-32601, "method not found")
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
            publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer-2"),
            subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer-2")
        )

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("reconnecting", "unavailable call-1", "reconnected"), events)
    }

    /** A recovery that fails ends with the terminal error and no onReconnected. */
    @Test
    fun `R-122 a failed recovery gives the terminal error and no onReconnected`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { sig.connect(any(), any(), any()) } throws BandwidthRTCError.ConnectionFailed("network down")

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertEquals(listOf("reconnecting", "unavailable call-1", "error"), events)
    }

    /** Neither callback after disconnect(), although the background leave is delivered on a recovered answer. */
    @Test
    fun `R-123 (b) neither callback after disconnect() during a recovery, and the new session's first connect fires neither`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")

        handlers["close"]?.invoke("1006")
        runCurrent()
        assertEquals(listOf("reconnecting"), events)
        brtc.disconnect()
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.recoverSession(any()) }
        assertEquals("nothing after disconnect() returned", listOf("reconnecting"), events)

        // (e) The new session's first connect fires neither; a loss of it gives one onReconnecting
        coEvery { sig.connect(any(), any(), any()) } returns Unit
        // The session's first socket still gets the gateway's ready (R-136)
        sig.sendsReadyOnConnect(handlers) { autoReady }
        brtc.connect(authParams)
        advanceUntilIdle()
        assertEquals(listOf("reconnecting"), events)
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        assertEquals(listOf("reconnecting", "reconnecting", "reconnected"), events)
    }

    /** Each loss is its own recovery, with its own pair of callbacks. */
    @Test
    fun `R-121 (d) R-125 (b) idle, a loss after onReconnected gives a second onReconnecting and onReconnected`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(listOf("reconnecting", "reconnected", "reconnecting", "reconnected"), events)
    }

    /**
     * R-120: onReconnecting fires only when a loss starts a recovery: not on connect(), not for an
     * ICE blip (R-12), not for a reserved close while connected (R-05), not on disconnect() (R-13).
     */
    @Test
    fun `R-120 no onReconnecting on connect(), an ICE blip, a reserved close or disconnect()`() = runTest {
        for (case in listOf("ICE blip", "reserved close", "disconnect")) {
            clearMocks(sig, pcm, answers = false, recordedCalls = true)
            val brtc = buildBrtc(this)
            val events = recordEvents(brtc)
            brtc.connect(authParams)
            when (case) {
                "ICE blip" -> {
                    subscribeIce.captured(PeerConnection.IceConnectionState.DISCONNECTED)
                    subscribeIce.captured(PeerConnection.IceConnectionState.CONNECTED)
                }
                "reserved close" -> handlers["close"]?.invoke("4401")
                else -> brtc.disconnect()
            }
            advanceUntilIdle()

            assertTrue("$case: ${events}", events.none { it == "reconnecting" || it == "reconnected" })
            if (case == "ICE blip") {
                brtc.disconnect()
            }
        }
    }

    /** R-121 (e) with R-28: the rebuild's republish fails; onReconnected still fires once and the error is reported. */
    @Test
    fun `R-121 (e) R-28 onReconnected once when the republish fails, and the error is the non-terminal publish error`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        brtc.publish(audio = true)
        streamAvailable.captured(liveStream("call-1", "t-old"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t-new"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        coEvery { sig.offerSdp(any(), "publish") } throws BandwidthRTCError.SignalingError("offer rejected")

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("reconnecting", "recovered call-1", "reconnected", "error"), events)
    }

    /** R-123 (c): disconnect() from inside onReconnecting; the callback finishes and none follows. */
    @Test
    fun `R-123 (c) disconnect() from inside onReconnecting, and nothing follows`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        brtc.onReconnecting = {
            events.add("reconnecting")
            launch { brtc.disconnect() }
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertEquals(listOf("reconnecting"), events)
    }

    /** R-123 (d): disconnect() while the new peers are rebuilt after recovered:true: no onReconnected. */
    @Test
    fun `R-123 (d) disconnect() during the rebuild gives no onReconnected`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { pcm.waitForIceConnected() } coAnswers { delay(1_000) }

        handlers["close"]?.invoke("1006")
        runCurrent()
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        brtc.disconnect()
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.disconnect() }
        assertEquals(listOf("reconnecting"), events)
    }

    /**
     * R-124: a call offered during the rebuild is applied and answered at once, but announced only
     * once the recovery completes; one whose stream ends before then is never announced, and gets
     * no onStreamUnavailable either.
     */
    @Test
    fun `R-124 a call offered during the rebuild that ends before completion is never announced`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-9", "n1"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        coEvery { pcm.waitForIceConnected() } coAnswers {
            // The new call ends while the peers are still connecting
            streamUnavailableSlot.captured("call-9")
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("reconnecting", "recovered call-1", "reconnected"), events)
    }

    /** R-124: an action made from inside onReconnected or the held onStreamAvailable is sent. */
    @Test
    fun `R-124 an action made from inside onReconnected or the held onStreamAvailable is sent`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams, RtcOptions(autoAccept = false))
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-9", "n1"), listOf(MediaType.AUDIO), TrackMetadata(autoAccepted = false))
            "answer"
        }
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")
        val results = mutableListOf<Result<Any>>()
        brtc.onReconnected = {
            events.add("reconnected")
            launch { results.add(runCatching { brtc.hangupConnection("call-1", EndpointType.CALL_ID) }) }
        }
        brtc.onStreamAvailable = { stream ->
            events.add("available ${stream.streamId}")
            launch { results.add(runCatching { brtc.acceptStream() }) }
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(listOf("reconnecting", "recovered call-1", "reconnected", "available call-9"), events)
        assertTrue("$results", results.size == 2 && results.all { it.isSuccess })
        coVerify(exactly = 1) { sig.hangupConnection("call-1", EndpointType.CALL_ID) }
        coVerify(exactly = 1) { sig.acceptStream() }
    }

    /**
     * R-124 with R-102: a call carried by an offer of the recovery's round that is applied once the
     * new peers are connected, while the recovery waits for that round, is still part of the
     * recovery: announced after onReconnected, not before it.
     */
    @Test
    fun `R-124 R-102 a call in the recovery's round applied after the peers connect is announced after onReconnected`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        // The gateway sends its next offer right after our answer to the recoverSession offer
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 call 7","sdpRevision":7}""")
            "answer"
        }
        // It is applied once the peers are connected and the session is marked up again
        coEvery { pcm.handleSubscribeSdpOffer(any(), 7L, any()) } coAnswers {
            delay(500)
            streamAvailable.captured(liveStream("call-7", "s1"), listOf(MediaType.AUDIO), null)
            "answer-call-7"
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { sig.answerSdp("answer-call-7", "subscribe") }
        assertEquals(listOf("reconnecting", "recovered call-1", "reconnected", "available call-7"), events)
    }

    /**
     * R-124 R-49: a call new in an attempt that then fails is dropped with that attempt, with no
     * callback. The next attempt lists only the streams the app holds (exactly the call streams
     * held), and the gateway's new offer of the
     * call is announced once, after onReconnected, with that offer's details.
     */
    @Test
    fun `R-124 R-49 a call new in an attempt that then fails is dropped with that attempt, and announced once after onReconnected with the next offer's details`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        val fromOf = recordCallers(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        val held = listOf(SubscribeStreamRef("call-1", "0"))
        every { pcm.remoteStreamRefs() } returns held
        val params = mutableListOf<RecoverSessionParams>()
        coEvery { sig.recoverSession(capture(params)) } returns recovered
        var attempt = 0
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            attempt++
            streamAvailable.captured(liveStream("call-1", "t${attempt + 1}"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-9", "n$attempt"), listOf(MediaType.AUDIO), TrackMetadata(from = "+1555000000$attempt"))
            "answer"
        }
        var waits = 0
        coEvery { pcm.waitForIceConnected() } coAnswers {
            waits++
            if (waits == 1) {
                throw BandwidthRTCError.ConnectionFailed("peers did not connect")
            }
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(2, params.size)
        assertEquals("only the streams the app holds, on every attempt", listOf(held, held), params.map { it.subscribeStreams })
        assertEquals(listOf("reconnecting", "recovered call-1", "reconnected", "available call-9"), events)
        assertEquals("the next offer's details", "+15550000002", fromOf["call-9"])
    }

    /** R-124 R-49: a call offered during a rebuild that then fails, and not brought back by the next attempt, is never announced and gets no onStreamUnavailable. */
    @Test
    fun `R-124 R-49 a call offered during a rebuild that then fails, not brought back, is never announced and gets no onStreamUnavailable`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        var attempt = 0
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            attempt++
            streamAvailable.captured(liveStream("call-1", "t${attempt + 1}"), listOf(MediaType.AUDIO), null)
            if (attempt == 1) {
                streamAvailable.captured(liveStream("call-9", "n1"), listOf(MediaType.AUDIO), null)
            }
            "answer"
        }
        var waits = 0
        coEvery { pcm.waitForIceConnected() } coAnswers {
            waits++
            if (waits == 1) {
                throw BandwidthRTCError.ConnectionFailed("peers did not connect")
            }
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("reconnecting", "recovered call-1", "reconnected"), events)
    }

    /** R-120: an onReconnecting that throws is caught and logged; the recovery goes on. */
    @Test
    fun `R-120 an onReconnecting that throws does not stop the recovery`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        brtc.onReconnecting = {
            events.add("reconnecting")
            throw IllegalStateException("app bug")
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("reconnecting", "reconnected"), events)
    }

    /** R-124: an onReconnected that throws is caught and logged; the held announcement still follows. */
    @Test
    fun `R-124 an onReconnected that throws does not keep back the new call's announcement`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-9", "n1"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        brtc.onReconnected = {
            events.add("reconnected")
            throw IllegalStateException("app bug")
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("reconnecting", "reconnected", "available call-9"), events)
    }

    // -------------------------------------------------------------------------
    // R-132: an app callback that throws inside a recovery's two ends
    // -------------------------------------------------------------------------

    /**
     * R-132 (c): an onStreamUnavailable of a recovery's completion batch that throws is caught and
     * logged; the rest of the batch, onReconnected and the held announcement still follow, once each.
     */
    @Test
    fun `R-132 (c) an onStreamUnavailable of the completion batch that throws does not stop the rest of the batch`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
        events.clear()
        // call-1 does not come back, call-2 does, and call-9 is new
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-2", "u2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-9", "n1"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        brtc.onStreamUnavailable = {
            events.add("unavailable $it")
            throw IllegalStateException("app bug")
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(
            listOf("reconnecting", "unavailable call-1", "recovered call-2", "reconnected", "available call-9"),
            events
        )
    }

    /**
     * R-132 (c): an onStreamRecovered that throws, with another one still to come, is caught and
     * logged; the next onStreamRecovered, onReconnected and the held announcement still follow.
     */
    @Test
    fun `R-132 (c) an onStreamRecovered that throws does not stop the next one, onReconnected or the held call`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-2", "u2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-9", "n1"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        brtc.onStreamRecovered = {
            events.add("recovered ${it.streamId}")
            throw IllegalStateException("app bug")
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(
            listOf("reconnecting", "recovered call-1", "recovered call-2", "reconnected", "available call-9"),
            events
        )
    }

    /**
     * R-132 (d): a held onStreamAvailable that throws, with another held call after it, is caught
     * and logged; the next held call is still announced, once.
     */
    @Test
    fun `R-132 (d) a held onStreamAvailable that throws does not keep back the next held call`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-8", "m1"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-9", "n1"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        brtc.onStreamAvailable = {
            events.add("available ${it.streamId}")
            throw IllegalStateException("app bug")
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(listOf("reconnecting", "reconnected", "available call-8", "available call-9"), events)
    }

    /**
     * R-132 (e): at the terminal end of a recovery (R-45), an onStreamUnavailable that throws is
     * caught and logged; the other stream's onStreamUnavailable and then the terminal onError are
     * still delivered, once each.
     */
    @Test
    fun `R-132 (e) an onStreamUnavailable of the terminal end that throws does not stop the next one or the terminal error`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(mockStream("call-2"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        brtc.onStreamUnavailable = {
            events.add("unavailable $it")
            throw IllegalStateException("app bug")
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertEquals(listOf("reconnecting", "unavailable call-1", "unavailable call-2", "error"), events)
    }

    /**
     * R-66: disconnect() at the instant a recovery attempt completes sends exactly one leave. Here
     * the attempt completes, and the session would be marked up, right after disconnect() has
     * decided where its leave goes (the test hook), on the SDK's own thread. Whichever comes first,
     * exactly one leave goes out and the client reads disconnected.
     */
    @Test
    fun `R-66 disconnect() at the instant a recovery attempt completes sends exactly one leave`() {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "brtc-sdk-scope") }
        val sdkScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            val brtc = BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = sdkScope).also {
                it.callStatsTraceIntervalMs = 0
                it.inCallStatsTraceIntervalMs = 0
                it.networkMonitor = FakeNetworkMonitor()
                it.clock = { System.nanoTime() / 1_000_000 }
            }
            kotlinx.coroutines.runBlocking { brtc.connect(authParams) }
            // The attempt waits for its new peers until the test lets them connect
            val peersConnect = kotlinx.coroutines.CompletableDeferred<Unit>()
            val waiting = java.util.concurrent.CountDownLatch(1)
            coEvery { pcm.waitForIceConnected() } coAnswers {
                waiting.countDown()
                peersConnect.await()
            }
            handlers["close"]?.invoke("1006")
            assertTrue("the attempt waits for its peers", waiting.await(5, java.util.concurrent.TimeUnit.SECONDS))
            clearMocks(sig, answers = false, recordedCalls = true)
            brtc.afterDisconnectDecided = {
                // The peers connect now: the attempt completes and marks the session up, unless
                // the leave was already decided
                peersConnect.complete(Unit)
                val until = System.nanoTime() + 1_000_000_000L
                while (!brtc.isConnected && System.nanoTime() < until) {
                    Thread.sleep(5)
                }
            }

            kotlinx.coroutines.runBlocking { brtc.disconnect() }
            // Long enough for the recovery's own leave (immediate here) or a missing one to show
            Thread.sleep(2_000)

            coVerify(exactly = 1) { sig.disconnect() }
            assertFalse("the client reads disconnected", brtc.isConnected)
        } finally {
            sdkScope.cancel()
            executor.shutdownNow()
        }
    }

    /**
     * R-128, a plain call end on the live session, as on a device: WebRTC disposes the ended call's
     * remote track when the offer removes it from its stream, before it reports the stream removed,
     * so that track can no longer be reached natively (removeTrack and id() throw "MediaStreamTrack
     * has been disposed"). onStreamUnavailable is still called, once, and nothing escapes the
     * handler (on a device an exception there aborts the app). The stream's container is released
     * only after the callback has returned.
     */
    @Test
    fun `R-128 a plain call end whose remote track WebRTC already disposed reaches onStreamUnavailable once, before the stream is released`() = runTest {
        val containers = pcm.stubStreamContainers()
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val native = liveStream("call-1", "t1")
        streamAvailable.captured(native, listOf(MediaType.AUDIO), null)
        val container = containers.getValue("call-1")
        val events = mutableListOf<String>()
        every { container.dispose() } answers { events.add("container disposed") }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        // WebRTC disposed the remote track when the offer removed it from its stream
        val disposed = native.audioTracks.single()
        every { disposed.id() } throws IllegalStateException("MediaStreamTrack has been disposed.")
        every { container.removeTrack(disposed) } throws IllegalStateException("MediaStreamTrack has been disposed.")

        // A plain call end is not a fault: nothing at WARN or above, which an app developer would
        // read as one (the disposed track is the expected case here)
        val warnings = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sink = LogSink { level, _, message ->
            if (level <= LogLevel.WARN && level != LogLevel.OFF) {
                warnings.add("$level $message")
            }
        }
        Logger.addSink(sink)
        try {
            streamUnavailableSlot.captured("call-1")
            advanceUntilIdle()
        } finally {
            Logger.removeSink(sink)
        }

        assertEquals(listOf("unavailable call-1", "container disposed"), events)
        assertTrue("the container keeps no remote track", container.audioTracks.isEmpty())
        assertEquals("no warning at a plain call end", emptyList<String>(), warnings)
    }

    /**
     * The same disposal on a renegotiation of the live session: a call's stream gets a new track
     * after WebRTC has disposed the old one. The stream object is rewired onto the new track, and
     * nothing escapes (this runs inside WebRTC's track callback on a device).
     */
    @Test
    fun `R-27 a stream renegotiated onto a new track after WebRTC disposed the old one is rewired, and nothing escapes`() = runTest {
        val containers = pcm.stubStreamContainers()
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val available = mutableListOf<RtcStream>()
        brtc.onStreamAvailable = { available.add(it) }
        val first = liveStream("call-1", "t1")
        streamAvailable.captured(first, listOf(MediaType.AUDIO), null)
        val container = containers.getValue("call-1")
        val disposed = first.audioTracks.single()
        every { disposed.id() } throws IllegalStateException("MediaStreamTrack has been disposed.")
        every { container.removeTrack(disposed) } throws IllegalStateException("MediaStreamTrack has been disposed.")

        streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
        advanceUntilIdle()

        assertEquals("announced once", 1, available.size)
        assertEquals(listOf("t2"), container.audioTracks.map { it.id() })
    }

    /**
     * R-66 with a call held, as on a device: disconnect() during a recovery releases the media at
     * once (R-129), and closing the peer connections disposes the call's remote track, which the
     * stream object still holds. Once a recoverSession is answered recovered the leave must still
     * go out on that socket, exactly once: taking the disposed track out of the stream object
     * throws, and nothing may stop the leave.
     */
    @Test
    fun `R-66 R-128 the leave after a recovery goes out although the media released at disconnect() disposed the call's track`() = runTest {
        val containers = pcm.stubStreamContainers()
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val native = liveStream("call-1", "t1")
        streamAvailable.captured(native, listOf(MediaType.AUDIO), null)
        val container = containers.getValue("call-1")
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        val disconnect = launch { brtc.disconnect() }
        runCurrent()
        assertTrue("disconnect() returns at once", disconnect.isCompleted)
        // The peer connections closed at disconnect() disposed the call's remote track
        val disposed = native.audioTracks.single()
        every { disposed.id() } throws IllegalStateException("MediaStreamTrack has been disposed.")
        every { container.removeTrack(disposed) } throws IllegalStateException("MediaStreamTrack has been disposed.")

        advanceUntilIdle()

        // The second attempt was answered recovered; the leave then went out on it
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(exactly = 1) { sig.disconnect() }
        coVerifyOrder {
            sig.recoverSession(any())
            sig.disconnect()
        }
        assertFalse(brtc.isConnected)
    }

    /**
     * R-110: WebRTC reports an ordinary new call twice (onAddStream and onAddTrack). The
     * application hears of it once, with the caller details the first report carried.
     */
    @Test
    fun `R-110 a new call reported twice on the live session is announced once, with its caller details`() = runTest {
        val brtc = buildBrtc(this)
        val announced = mutableListOf<String>()
        brtc.onStreamAvailable = { announced.add("${it.streamId} from=${it.from}") }
        brtc.connect(authParams)

        streamAvailable.captured(liveStream("call-2", "t2"), listOf(MediaType.AUDIO), TrackMetadata(from = "+15550002222"))
        streamAvailable.captured(liveStream("call-2", "t2"), listOf(MediaType.AUDIO), null)
        advanceUntilIdle()

        assertEquals(listOf("call-2 from=+15550002222"), announced)
    }

    /**
     * R-110 R-124: the same during a recovery. A call offered during it, reported twice, is
     * announced once, after onReconnected, with its caller details, and never reported recovered:
     * the second report of a call new during the recovery is not a rewire.
     */
    @Test
    fun `R-110 R-124 a new call reported twice during a recovery is announced once after onReconnected`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available ${it.streamId} from=${it.from}") }
        brtc.onStreamRecovered = { events.add("recovered ${it.streamId}") }
        brtc.onReconnected = { events.add("reconnected") }
        brtc.connect(authParams)
        coEvery { pcm.waitForIceConnected() } coAnswers {
            streamAvailable.captured(liveStream("call-9", "t9"), listOf(MediaType.AUDIO), TrackMetadata(from = "+15550009999"))
            streamAvailable.captured(liveStream("call-9", "t9"), listOf(MediaType.AUDIO), null)
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(listOf("reconnected", "available call-9 from=+15550009999"), events)
    }

    // -------------------------------------------------------------------------
    // The media layer throwing where a mock never does. On a device, WebRTC and the audio device
    // throw once an object was released on their side (e.g. "MediaStreamTrack has been disposed.").
    // Nothing they throw may stop a leave, skip an application callback, or leave a recovery
    // without an outcome.
    // -------------------------------------------------------------------------

    private fun disposedTrack() = IllegalStateException("MediaStreamTrack has been disposed.")

    private fun disposedStream() = IllegalStateException("MediaStream has been disposed.")

    /**
     * R-42: a failed attempt is followed by the next one, also when closing the failed attempt's
     * peer connections throws. Before, the exception left the attempt loop: no further attempt,
     * no terminal error, and the session read recovering for good.
     */
    @Test
    fun `R-42 a failed attempt whose peer connections throw as they close is followed by the next attempt, which recovers`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onReconnected = { events.add("reconnected") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")
        // The first close is the loss's own (the subscribing connection retired); the second is
        // the failed attempt's
        var closes = 0
        every { pcm.closePeerConnections(any()) } answers {
            if (++closes == 2) {
                throw disposedTrack()
            }
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        assertTrue("the session is back", brtc.isConnected)
        assertEquals(listOf("reconnected"), events)
    }

    /**
     * R-42 with R-124: a stream that a failed attempt brought, never announced, goes with that
     * attempt; disposing its stream object throws. The next attempt still runs and recovers, and the
     * stream is never announced.
     */
    @Test
    fun `R-42 R-124 a failed attempt whose unannounced stream throws as it is disposed is followed by the next attempt, which recovers`() = runTest {
        val containers = pcm.stubStreamContainers()
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onReconnected = { events.add("reconnected") }
        brtc.onError = { events.add("error") }
        brtc.connect(authParams)
        var waits = 0
        coEvery { pcm.waitForIceConnected() } coAnswers {
            if (++waits == 1) {
                // The first attempt's new subscribing connection brings a call, then fails
                streamAvailable.captured(liveStream("call-9", "t9"), listOf(MediaType.AUDIO), null)
                every { containers.getValue("call-9").dispose() } throws disposedStream()
                throw BandwidthRTCError.ConnectionFailed("the new peer connections did not connect")
            }
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        assertTrue("the session is back", brtc.isConnected)
        assertEquals(listOf("reconnected"), events)
    }

    /**
     * R-05 R-06: a reserved close while connected tears the session down before its callbacks, and
     * every media call of that teardown throws (closing the peer connections, restoring the audio
     * routing, and after the callbacks disposing the stream object and releasing the media). Each
     * call stream is still reported ended, then the one terminal error, and nothing escapes to the
     * thread that delivered the close.
     */
    @Test
    fun `R-05 R-06 a reserved close still reports every stream ended and the terminal error when the media teardown throws`() = runTest {
        val containers = pcm.stubStreamContainers()
        val mixing = mockk<MixingAudioDevice>(relaxed = true)
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        var error: Throwable? = null
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = {
            events.add("error")
            error = it
        }
        brtc.connect(authParams)
        brtc.mixingDevice = mixing
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        every { pcm.closePeerConnections(any()) } throws disposedTrack()
        every { pcm.closeRetiredSubscribing() } throws disposedTrack()
        every { pcm.cleanup() } throws disposedTrack()
        every { mixing.restoreAudioRouting() } throws IllegalStateException("audio device released")
        every { mixing.release() } throws IllegalStateException("audio device released")
        every { containers.getValue("call-1").dispose() } throws disposedStream()

        handlers["close"]?.invoke("4401")
        advanceUntilIdle()

        assertEquals(listOf("unavailable call-1", "error"), events)
        assertTrue((error as BandwidthRTCError).terminal)
        assertFalse(brtc.isConnected)
    }

    /**
     * R-66 R-129: disconnect() on a connected session sends the leave, exactly once, although the
     * held call's stream object and the peer connections throw as they are released; the audio
     * device is still released by the time disconnect() returns, and the release's failure reaches
     * disconnect()'s caller, as at every session end the application asked for.
     */
    @Test
    fun `R-66 R-129 disconnect() sends the leave and releases the audio device although releasing the media throws`() = runTest {
        val containers = pcm.stubStreamContainers()
        val mixing = mockk<MixingAudioDevice>(relaxed = true)
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.mixingDevice = mixing
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        every { containers.getValue("call-1").dispose() } throws disposedStream()
        every { pcm.cleanup() } throws disposedTrack()

        val left = runCatching { brtc.disconnect() }

        assertEquals("MediaStreamTrack has been disposed.", left.exceptionOrNull()?.message)
        coVerify(exactly = 1) { sig.disconnect() }
        verify(exactly = 1) { mixing.release() }
        assertFalse(brtc.isConnected)
    }

    /**
     * R-66 after a recovery: the leave goes out exactly once although taking the held call's track
     * out of its stream object throws something other than the disposed-track error, and disposing
     * the stream object throws; the recovery still ends, so a later connect() starts a new session.
     */
    @Test
    fun `R-66 the leave after a recovery goes out and the recovery ends although the stream object throws as it is emptied and disposed`() = runTest {
        val containers = pcm.stubStreamContainers()
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val native = liveStream("call-1", "t1")
        streamAvailable.captured(native, listOf(MediaType.AUDIO), null)
        val container = containers.getValue("call-1")
        coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        brtc.disconnect()
        every { container.removeTrack(any<AudioTrack>()) } throws RuntimeException("native failure")
        every { container.dispose() } throws disposedStream()
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.disconnect() }
        coVerifyOrder {
            sig.recoverSession(any())
            sig.disconnect()
        }
        // The recovery has ended: a new session starts without waiting on it
        coEvery { sig.connect(any(), any(), any()) } returns Unit
        // The session's first socket still gets the gateway's ready (R-136)
        sig.sendsReadyOnConnect(handlers) { autoReady }
        brtc.connect(authParams)
        assertTrue(brtc.isConnected)
    }

    /**
     * R-24 R-121: the streams that did not come back are reported ended in the completion's batch,
     * then onReconnected, although disposing the first stream object throws. Before, the exception
     * skipped the rest of the batch and onReconnected.
     */
    @Test
    fun `R-24 R-121 the completion batch reports every stream ended and onReconnected although a stream object throws as it is disposed`() = runTest {
        val containers = pcm.stubStreamContainers()
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onReconnected = { events.add("reconnected") }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-2", "t2"), listOf(MediaType.AUDIO), null)
        every { containers.getValue("call-1").dispose() } throws disposedStream()

        // The new subscribe offer brings nothing back
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(listOf("unavailable call-1", "unavailable call-2", "reconnected"), events)
        assertTrue(brtc.isConnected)
    }

    /**
     * R-27: a stream offered onto a track that the media layer cannot attach (addTrack throws), and
     * a new stream whose track cannot be read (id() throws): nothing escapes (on a device this runs
     * inside WebRTC's track callback), the first stream stays announced once, and the second is
     * announced with what could be attached.
     */
    @Test
    fun `R-27 a stream offered onto a track the media layer cannot attach or read is handled and nothing escapes`() = runTest {
        val containers = pcm.stubStreamContainers()
        val brtc = buildBrtc(this)
        val available = mutableListOf<String>()
        brtc.onStreamAvailable = { available.add(it.streamId) }
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        every { containers.getValue("call-1").addTrack(any<AudioTrack>()) } throws disposedTrack()

        streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
        val unreadable = liveStream("call-2", "t3")
        every { unreadable.audioTracks.single().id() } throws disposedTrack()
        streamAvailable.captured(unreadable, listOf(MediaType.AUDIO), null)
        advanceUntilIdle()

        assertEquals(listOf("call-1", "call-2"), available)
    }

    // -------------------------------------------------------------------------
    // R-133: where a recovery's callbacks run
    // -------------------------------------------------------------------------

    /**
     * R-133: every callback of a recovery, at its completion and at its terminal end, runs on the
     * SDK's own coroutine scope (in an app: a background thread of Dispatchers.IO, never the main
     * thread), one after the other, and not on the thread that reported the lost connection. Here
     * the scope runs on one named thread, and the loss is reported from the test thread.
     */
    @Test
    fun `R-133 a recovery's callbacks at its completion and at its terminal end all run on the SDK's scope, not on the thread that reported the loss`() {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "brtc-sdk-scope") }
        val sdkScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            val brtc = BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = sdkScope).also {
                it.callStatsTraceIntervalMs = 0
                it.inCallStatsTraceIntervalMs = 0
                it.networkMonitor = FakeNetworkMonitor()
                // SystemClock reads 0 in a unit test, so the window would never end on it
                it.clock = { System.nanoTime() / 1_000_000 }
            }
            kotlinx.coroutines.runBlocking {
                brtc.connect(authParams, RtcOptions(recoveryWindowMs = 200, recoveryAttemptIntervalMs = 10))
            }
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)

            val calls = Collections.synchronizedList(mutableListOf<String>())
            val threads = Collections.synchronizedSet(mutableSetOf<String>())
            fun record(name: String) {
                calls.add(name)
                // In tests, coroutine debug mode appends " @coroutine#N" to the thread's name
                threads.add(Thread.currentThread().name.substringBefore(" @coroutine"))
            }
            val completed = java.util.concurrent.CountDownLatch(1)
            val ended = java.util.concurrent.CountDownLatch(1)
            brtc.onReconnecting = { record("reconnecting") }
            brtc.onStreamUnavailable = { record("unavailable $it") }
            brtc.onStreamRecovered = { record("recovered ${it.streamId}") }
            brtc.onReconnected = { record("reconnected") }
            brtc.onStreamAvailable = {
                record("available ${it.streamId}")
                completed.countDown()
            }
            brtc.onError = {
                record("error")
                ended.countDown()
            }

            // A completed recovery: call-1 comes back, call-2 does not, call-9 is new
            coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
                streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
                streamAvailable.captured(liveStream("call-9", "n1"), listOf(MediaType.AUDIO), null)
                "answer"
            }
            handlers["close"]?.invoke("1006")
            assertTrue("the recovery completes", completed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(
                listOf("reconnecting", "unavailable call-2", "recovered call-1", "reconnected", "available call-9"),
                calls.toList()
            )

            // Then a recovery that fails: every attempt refused until the window ends
            calls.clear()
            coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
            handlers["close"]?.invoke("1006")
            assertTrue("the session ends", ended.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf("reconnecting", "unavailable call-1", "unavailable call-9", "error"), calls.toList())

            assertEquals("every recovery callback on the SDK's scope", setOf("brtc-sdk-scope"), threads.toSet())
        } finally {
            sdkScope.cancel()
            executor.shutdownNow()
        }
    }

    /** R-125 (a): a loss before the recovery completes is a failed attempt of the same recovery. */
    @Test
    fun `R-125 (a) a loss before completion gives no second onReconnecting, and one onReconnected`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        var waits = 0
        coEvery { pcm.waitForIceConnected() } coAnswers {
            waits++
            if (waits == 1) {
                // The new peers do not connect: the attempt fails, as a loss before completion
                throw BandwidthRTCError.ConnectionFailed("peers did not connect")
            }
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        assertEquals(listOf("reconnecting", "reconnected"), events)
    }

    // -------------------------------------------------------------------------
    // Mobile only: what a native dialer relies on
    // -------------------------------------------------------------------------

    /**
     * R-125 (a) with R-124: a loss while the recovered peers offer the published streams again is
     * a failed attempt of the same recovery, inside the same window: no second onReconnecting, and
     * one onReconnected once the next attempt completes. The session reads recovering until then.
     */
    @Test
    fun `R-125 (a) R-124 a loss during the republish continues the same recovery, with one onReconnecting and one onReconnected`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        brtc.publish(audio = true)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        var offers = 0
        var connectedDuringRepublish: Boolean? = null
        coEvery { sig.offerSdp(any(), "publish") } coAnswers {
            offers++
            if (offers == 1) {
                connectedDuringRepublish = brtc.isConnected
                // The first attempt's connection is lost while it offers the published stream again
                handlers["close"]?.invoke("1006")
                throw BandwidthRTCError.ConnectionFailed("socket closed")
            }
            OfferSdpResult("answer")
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals("recovering during the republish", false, connectedDuringRepublish)
        coVerify(exactly = 1) { sig.connect(any(), any(), 1) }
        coVerify(exactly = 1) { sig.connect(any(), any(), 2) }
        assertEquals(listOf("reconnecting", "recovered call-1", "reconnected"), events)
    }

    /**
     * R-117 (d): an action made while the recovered peers offer the published streams again fails
     * at once with NotConnected and is never sent, as anywhere else in the recovery.
     */
    @Test
    fun `R-117 (d) an action made during the republish fails at once and is never sent`() = runTest {
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        every { pcm.republishLocalStream(any(), any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.publish(audio = true)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        var republishing = false
        coEvery { sig.offerSdp(any(), "publish") } coAnswers {
            republishing = true
            delay(500)
            OfferSdpResult("answer")
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        assertTrue(republishing)
        assertFalse(brtc.isConnected)
        val result = runCatching { brtc.hangupConnection("call-1", EndpointType.CALL_ID) }
        advanceUntilIdle()

        assertTrue("${result.exceptionOrNull()}", result.exceptionOrNull() is BandwidthRTCError.NotConnected)
        coVerify(exactly = 0) { sig.hangupConnection(any(), any()) }
        assertTrue(brtc.isConnected)
    }

    /**
     * R-117 (f): publish() waiting across a loss (here for the publish peer's ICE) never writes its
     * offer on the reconnection's connection: it keeps the signaling client it read when it checked
     * the session, the loss closed that client without a leave, and a closed client refuses every
     * request (SignalingClientTest, R-117 (f)). The caller gets NotConnected, whether the wait ends
     * while the reconnection is still waiting for its recoverSession answer or only after the
     * session is back, and nothing stays published: the local stream it added is taken back, so the
     * recovery neither presents nor republishes it. Each socket has its own client, made by the
     * factory, as in the SDK.
     */
    @Test
    fun `R-117 (f) publish() waiting across a loss never sends its offer on the reconnection's connection and fails with NotConnected`() = runTest {
        for (wait in listOf("ends before the recoverSession answer", "outlasts the reconnection")) {
            val clients = OwnClients(this)
            every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
            clients.brtc.connect(authParams)
            val iceWait = holdNextPublishIceWait()
            val publishing = async { runCatching { clients.brtc.publish(audio = true) } }
            runCurrent()

            clients.handlers[0]["close"]?.invoke("1006")
            runCurrent()
            assertEquals(wait, 2, clients.made.size)
            if (wait == "outlasts the reconnection") {
                clients.recoverAnswer.complete(Unit)
                advanceUntilIdle()
                assertTrue(wait, clients.brtc.isConnected)
            }
            iceWait.complete(Unit)
            runCurrent()

            val error = publishing.await().exceptionOrNull()
            assertTrue("$wait: $error", error is BandwidthRTCError.NotConnected)
            // Failed before any step on a peer connection: nothing added, so nothing to take back
            verify(exactly = 0) { pcm.addLocalTracks(any()) }
            verify(exactly = 0) { pcm.removeLocalTracks(any()) }
            coVerify(exactly = 0) { clients.made[1].offerSdp(any(), any()) }
            clients.recoverAnswer.complete(Unit)
            advanceUntilIdle()
            assertTrue(wait, clients.brtc.isConnected)
            coVerify(exactly = 0) { clients.made[1].offerSdp(any(), any()) }
            verify(exactly = 0) { pcm.republishLocalStream(any(), any()) }
            clients.brtc.disconnect()
            clearMocks(pcm, answers = false, recordedCalls = true)
        }
    }

    /**
     * R-117 (f) for unpublish(): one waiting across a loss never writes its offer on the
     * reconnection's connection, and returns normally: the stream is released locally before the
     * wait and nothing is sent, as for an unpublish() made during the recovery. unpublish() always
     * succeeds locally.
     */
    @Test
    fun `R-117 (f) unpublish() waiting across a loss never sends its offer on the reconnection's connection`() = runTest {
        for (wait in listOf("ends before the recoverSession answer", "outlasts the reconnection")) {
            val clients = OwnClients(this)
            every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
            clients.brtc.connect(authParams)
            val stream = clients.brtc.publish(audio = true)
            val iceWait = holdNextPublishIceWait()
            val unpublishing = async { runCatching { clients.brtc.unpublish(stream) } }
            runCurrent()

            clients.handlers[0]["close"]?.invoke("1006")
            runCurrent()
            assertEquals(wait, 2, clients.made.size)
            if (wait == "outlasts the reconnection") {
                clients.recoverAnswer.complete(Unit)
                advanceUntilIdle()
                assertTrue(wait, clients.brtc.isConnected)
            }
            iceWait.complete(Unit)
            runCurrent()

            val error = unpublishing.await().exceptionOrNull()
            assertNull("$wait: unpublish() returns normally", error)
            verify(exactly = 1) { pcm.removeLocalTracks("local-1") }
            coVerify(exactly = 0) { clients.made[1].offerSdp(any(), any()) }
            clients.recoverAnswer.complete(Unit)
            advanceUntilIdle()
            assertTrue(wait, clients.brtc.isConnected)
            coVerify(exactly = 0) { clients.made[1].offerSdp(any(), any()) }
            clients.brtc.disconnect()
            clearMocks(pcm, answers = false, recordedCalls = true)
        }
    }

    /**
     * R-117 (f): the wait for the publishing connection polls a flag that the reconnection's new
     * publishing connection sets too, so a publish() held in it across a loss can only resume once
     * the session is back. It must then fail with NotConnected before any step on a peer
     * connection: no track added to the new connection, no offer made on it or sent on the new
     * client. A publish() made after onReconnected is sent as usual.
     */
    @Test
    fun `R-117 (f) publish() waiting for the publishing connection across a completed recovery touches no peer connection, and a publish() after onReconnected is sent`() = runTest {
        val clients = OwnClients(this)
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        var reconnected = false
        clients.brtc.onReconnected = { reconnected = true }
        clients.brtc.connect(authParams)
        val iceWait = holdNextPublishIceWait()
        val publishing = async { runCatching { clients.brtc.publish(audio = true) } }
        runCurrent()

        clients.handlers[0]["close"]?.invoke("1006")
        runCurrent()
        assertEquals(2, clients.made.size)
        clients.recoverAnswer.complete(Unit)
        advanceUntilIdle()
        assertTrue(clients.brtc.isConnected)
        assertTrue(reconnected)
        // The wait ends now, as the new publishing connection's ICE connects
        iceWait.complete(Unit)
        runCurrent()

        val error = publishing.await().exceptionOrNull()
        assertTrue("$error", error is BandwidthRTCError.NotConnected)
        verify(exactly = 0) { pcm.addLocalTracks(any()) }
        coVerify(exactly = 0) { pcm.createPublishOffer() }
        verify(exactly = 0) { pcm.removeLocalTracks(any()) }
        coVerify(exactly = 0) { clients.made[1].offerSdp(any(), any()) }

        val stream = clients.brtc.publish(audio = true)
        assertEquals("local-1", stream.streamId)
        verify(exactly = 1) { pcm.addLocalTracks(true) }
        coVerify(exactly = 1) { clients.made[1].offerSdp(any(), "publish") }
        coVerify(exactly = 0) { clients.made[0].offerSdp(any(), any()) }
        clients.brtc.disconnect()
    }

    /**
     * The same for unpublish(): one held in the wait across a completed recovery makes no offer on
     * the new publishing connection and sends nothing; it returns normally, the stream released.
     */
    @Test
    fun `R-117 (f) unpublish() waiting for the publishing connection across a completed recovery makes no offer on the new connection`() = runTest {
        val clients = OwnClients(this)
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        clients.brtc.connect(authParams)
        val stream = clients.brtc.publish(audio = true)
        clearMocks(pcm, answers = false, recordedCalls = true)
        val iceWait = holdNextPublishIceWait()
        val unpublishing = async { runCatching { clients.brtc.unpublish(stream) } }
        runCurrent()

        clients.handlers[0]["close"]?.invoke("1006")
        runCurrent()
        clients.recoverAnswer.complete(Unit)
        advanceUntilIdle()
        assertTrue(clients.brtc.isConnected)
        iceWait.complete(Unit)
        runCurrent()

        assertNull(unpublishing.await().exceptionOrNull())
        verify(exactly = 1) { pcm.removeLocalTracks("local-1") }
        coVerify(exactly = 0) { pcm.createPublishOffer() }
        coVerify(exactly = 0) { clients.made[1].offerSdp(any(), any()) }
        clients.brtc.disconnect()
    }

    /**
     * An sdpOffer is applied and answered only on the connection it came on: a handler launched
     * for an offer of the lost connection that starts only once the reconnection has installed its
     * own client applies nothing and answers nothing, on either connection.
     */
    @Test
    fun `R-117 (f) an offer of the lost connection handled after the reconnection installed its client is neither applied nor answered`() = runTest {
        val clients = OwnClients(this)
        coEvery { pcm.handleSubscribeSdpOffer(any(), any(), any()) } returns "late-answer"
        clients.brtc.connect(authParams)
        clients.handlers[0]["close"]?.invoke("1006")
        runCurrent()
        assertEquals(2, clients.made.size)

        // The lost connection's offer, its handler starting now
        clients.handlers[0]["sdpOffer"]?.invoke("{\"sdpOffer\":\"late-offer\",\"peerType\":\"subscribe\",\"sdpRevision\":9}")
        runCurrent()

        coVerify(exactly = 0) { pcm.handleSubscribeSdpOffer("late-offer", any(), any()) }
        coVerify(exactly = 0) { clients.made[1].answerSdp("late-answer", any()) }
        coVerify(exactly = 0) { clients.made[0].answerSdp("late-answer", any()) }
        clients.recoverAnswer.complete(Unit)
        advanceUntilIdle()
        assertTrue(clients.brtc.isConnected)
        clients.brtc.disconnect()
    }

    /** Holds the next wait for the publish peer's ICE until the returned deferred completes. */
    private fun holdNextPublishIceWait(): CompletableDeferred<Unit> {
        val released = CompletableDeferred<Unit>()
        var armed = true
        coEvery { pcm.waitForPublishIceConnected() } coAnswers {
            if (armed) {
                armed = false
                released.await()
            }
        }
        return released
    }

    /**
     * An instance whose every signaling client, the connect's and each recovery attempt's, is a
     * client of its own made by the factory, as in the SDK (an injected client is reused across
     * attempts instead). A client closed without a leave refuses every request with NotConnected,
     * as SignalingClient does; a reconnection's recoverSession is answered once [recoverAnswer]
     * completes.
     */
    private inner class OwnClients(scope: TestScope) {
        val made = mutableListOf<SignalingClientInterface>()
        val handlers = mutableListOf<MutableMap<String, (String) -> Unit>>()
        val recoverAnswer = CompletableDeferred<Unit>()
        val brtc = BandwidthRTC(context = context, signaling = null, peerConnectionManager = pcm, scope = scope).also {
            it.callStatsTraceIntervalMs = 0
            it.inCallStatsTraceIntervalMs = 0
            it.networkMonitor = network
            it.clock = { scope.testScheduler.currentTime + suspendedMs }
            it.signalingClientFactory = { _ -> newClient() }
        }

        private fun newClient(): SignalingClientInterface {
            val own = mutableMapOf<String, (String) -> Unit>()
            var closed = false
            val client = mockk<SignalingClientInterface>(relaxed = true)
            client.sendsReadyOnConnect(own) { autoReady }
            every { client.closeWithoutLeave() } answers { closed = true }
            coEvery { client.setMediaPreferences(any()) } returns SetMediaPreferencesResult()
            coEvery { client.recoverSession(any()) } coAnswers {
                recoverAnswer.await()
                recovered
            }
            coEvery { client.offerSdp(any(), any()) } answers {
                if (closed) {
                    throw BandwidthRTCError.NotConnected()
                }
                OfferSdpResult("answer")
            }
            made.add(client)
            handlers.add(own)
            return client
        }
    }

    /** R-126 (unit level; the device test asserts the platform's state): a recovery leaves the audio device alone. */
    @Test
    fun `R-126 a recovery never releases, rebuilds or reroutes the audio device, also via R-43 and R-105`() = runTest {
        for (path in listOf("recovered", "R-105", "R-43")) {
            clearMocks(sig, pcm, answers = false, recordedCalls = true)
            coEvery { sig.recoverSession(any()) } returns recovered
            val mixing = mockk<MixingAudioDevice>(relaxed = true)
            val brtc = buildBrtc(this)
            brtc.connect(authParams)
            brtc.mixingDevice = mixing
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
            when (path) {
                "recovered" -> coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
                    streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
                    "answer"
                }
                "R-105" -> coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } returns "answer"
                else -> coEvery { sig.recoverSession(any()) } throws BandwidthRTCError.RpcError(-32601, "method not found")
            }

            handlers["close"]?.invoke("1006")
            advanceUntilIdle()

            assertTrue(path, brtc.isConnected)
            assertSame(path, mixing, brtc.mixingDevice)
            verify(exactly = 0) { mixing.release() }
            verify(exactly = 0) { mixing.restoreAudioRouting() }
            verify(exactly = 0) { mixing.setSpeakerphoneOn(any()) }
            verify(exactly = 0) { mixing.setMicrophoneMute(any()) }
            verify(exactly = 0) { pcm.cleanup() }
            brtc.disconnect()
        }
    }

    /** R-127: no audio state changes because a stream arrives or ends, or because the app hangs up. */
    @Test
    fun `R-127 no audio change because a stream arrives or ends or the app hangs up`() = runTest {
        val mixing = mockk<MixingAudioDevice>(relaxed = true)
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        brtc.mixingDevice = mixing
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")

        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        brtc.hangupConnection("call-1", EndpointType.CALL_ID)
        streamUnavailableSlot.captured("call-1")
        gatewayOffer(5, "answer", Triple("call-2", "u1", null))
        advanceUntilIdle()

        verify(exactly = 0) { mixing.release() }
        verify(exactly = 0) { mixing.restoreAudioRouting() }
        verify(exactly = 0) { mixing.setSpeakerphoneOn(any()) }
        verify(exactly = 0) { mixing.setMicrophoneMute(any()) }
    }

    /** R-128: after the app's own hang-up, the removal offer is answered and onStreamUnavailable fires once; call 2 follows. */
    @Test
    fun `R-128 after the app's hang-up the removal offer is answered and onStreamUnavailable fires exactly once`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")

        brtc.hangupConnection("call-1", EndpointType.CALL_ID)
        coEvery { pcm.handleSubscribeSdpOffer(any(), 5L, any()) } answers {
            streamUnavailableSlot.captured("call-1")
            "answer-removal"
        }
        handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 removal","sdpRevision":5}""")
        advanceUntilIdle()
        gatewayOffer(6, "answer-call-2", Triple("call-2", "u1", null))
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer-removal", "subscribe") }
        coVerify(exactly = 1) { sig.answerSdp("answer-call-2", "subscribe") }
        assertEquals(listOf("unavailable call-1", "available call-2"), events)
    }

    /**
     * R-129: disconnect() during a recovery releases the media with its return, not
     * when the quiet attempts end: the peer connections first, then the audio device (which
     * restores the audio mode from before connect() and clears the communication device). The
     * leave is still delivered, in the background, on a recovered answer; also when disconnect()
     * comes during the rebuild.
     */
    @Test
    fun `R-129 disconnect() during a recovery releases the media with its return, and the leave still goes out`() = runTest {
        for (point in listOf("a pause", "the rebuild")) {
            clearMocks(sig, pcm, answers = false, recordedCalls = true)
            coEvery { sig.connect(any(), any(), any()) } returns Unit
            // The session's first socket still gets the gateway's ready (R-136)
            sig.sendsReadyOnConnect(handlers) { autoReady }
            coEvery { pcm.waitForIceConnected() } returns Unit
            val mixing = mockk<MixingAudioDevice>(relaxed = true)
            val brtc = buildBrtc(this)
            brtc.connect(authParams)
            brtc.mixingDevice = mixing
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
            if (point == "a pause") {
                coEvery { sig.connect(any(), any(), 1) } throws BandwidthRTCError.ConnectionFailed("no network yet")
            } else {
                coEvery { pcm.waitForIceConnected() } coAnswers { delay(1_000) }
            }
            clearMocks(sig, pcm, answers = false, recordedCalls = true)

            handlers["close"]?.invoke("1006")
            runCurrent()
            brtc.disconnect()

            // With the return, before anything else runs
            verifyOrder {
                pcm.cleanup()
                mixing.release()
            }
            assertNull(point, brtc.mixingDevice)

            advanceUntilIdle()
            coVerify(exactly = 1) { sig.disconnect() }
            verify(exactly = 1) { mixing.release() }
        }
    }

    /**
     * R-129 R-66: disconnect() during a recovery disposes the application's stream objects before it
     * releases the media factory that made them, and the leave once the recovery is answered
     * disposes none. On a device a stream object disposed after its factory crashes the app (the
     * leave after the recovery did, on a connect() made at once after the disconnect()).
     */
    @Test
    fun `R-129 R-66 disconnect() during a recovery disposes the stream objects before the media factory, and the leave after the recovery disposes none`() = runTest {
        val containers = pcm.stubStreamContainers()
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        val container = containers.getValue("call-1")
        coEvery { sig.recoverSession(any()) } coAnswers {
            delay(1_000)
            recovered
        }

        handlers["close"]?.invoke("1006")
        runCurrent()
        brtc.disconnect()

        verifyOrder {
            container.dispose()
            pcm.cleanup()
        }
        advanceUntilIdle()
        // The leave went out once the recovery was answered, and nothing was disposed after the media
        coVerify(exactly = 1) { sig.disconnect() }
        verify(exactly = 1) { container.dispose() }
        brtc.connect(authParams)
        assertTrue(brtc.isConnected)
        brtc.disconnect()
    }

    /**
     * R-130 (Kotlin only): hasActiveCall keeps main's values and gates nothing: true from connect()
     * (with no call at all) and from requestOutboundConnection(), false after a successful
     * hang-up and at the session's end. Only these four points here; an ICE
     * blip and a recovery are tested separately.
     */
    @Test
    fun `R-130 hasActiveCall keeps main's values at connect(), the outbound request, a hang-up and the session's end`() = runTest {
        val brtc = buildBrtc(this)
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")
        assertFalse("before connect()", brtc.hasActiveCall)

        brtc.connect(authParams)
        assertTrue("from connect(), with no call held", brtc.hasActiveCall)
        brtc.hangupConnection("+15550001111", EndpointType.PHONE_NUMBER)
        assertFalse("after a successful hang-up", brtc.hasActiveCall)
        brtc.requestOutboundConnection("+15550001111", EndpointType.PHONE_NUMBER)
        assertTrue("from the outbound request", brtc.hasActiveCall)
        brtc.disconnect()
        assertFalse("at the session's end", brtc.hasActiveCall)
    }

    /**
     * R-130: a recovery does not change hasActiveCall: after a completed recovery it
     * reads what it read before the loss, also when that was false after a hang-up.
     */
    @Test
    fun `R-130 a recovery leaves hasActiveCall as it was before the loss`() = runTest {
        for (before in listOf(true, false)) {
            clearMocks(sig, pcm, answers = false, recordedCalls = true)
            coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")
            val brtc = buildBrtc(this)
            brtc.connect(authParams)
            if (!before) {
                brtc.hangupConnection("+15550001111", EndpointType.PHONE_NUMBER)
            }
            assertEquals(before, brtc.hasActiveCall)

            handlers["close"]?.invoke("1006")
            advanceUntilIdle()

            assertTrue(brtc.isConnected)
            assertEquals("after the recovery, as before the loss", before, brtc.hasActiveCall)
            brtc.disconnect()
        }
    }

    /**
     * R-124: the held announcement and its order hold for every way a stream becomes
     * new during a recovery: (i) a call offered on the recovery socket during the rebuild (R-100);
     * (ii) a new stream id in the recovery's own answer (R-26, the R-120 R-124 test above); (iii) a
     * call in the setup answer after a method-not-found (R-43, R-119).
     */
    @Test
    fun `R-124 (i) (iii) a call offered during the rebuild, or carried by the R-43 setup answer, is announced after onReconnected`() = runTest {
        for (way in listOf("offered during the rebuild", "in the R-43 setup answer")) {
            clearMocks(sig, pcm, answers = false, recordedCalls = true)
            coEvery { sig.recoverSession(any()) } returns recovered
            coEvery { pcm.waitForIceConnected() } returns Unit
            coEvery { pcm.answerInitialOffer(any(), any()) } returns "answer"
            val brtc = buildBrtc(this)
            val events = recordEvents(brtc)
            brtc.connect(authParams)
            streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
            events.clear()
            if (way == "offered during the rebuild") {
                coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
                    streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
                    "answer"
                }
                coEvery { pcm.handleSubscribeSdpOffer(any(), 7L, any()) } answers {
                    streamAvailable.captured(liveStream("call-7", "s1"), listOf(MediaType.AUDIO), null)
                    "answer-call-7"
                }
                coEvery { pcm.waitForIceConnected() } coAnswers {
                    handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 call 7","sdpRevision":7}""")
                }
            } else {
                coEvery { sig.recoverSession(any()) } throws BandwidthRTCError.RpcError(-32601, "method not found")
                coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
                    publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer-2"),
                    subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer-2")
                )
                coEvery { pcm.answerInitialOffer("sub-offer-2", PeerConnectionType.SUBSCRIBE, any(), any()) } answers {
                    streamAvailable.captured(liveStream("call-7", "s1"), listOf(MediaType.AUDIO), null)
                    "answer"
                }
            }

            handlers["close"]?.invoke("1006")
            advanceUntilIdle()

            assertTrue(way, brtc.isConnected)
            val expected = if (way == "offered during the rebuild") {
                listOf("reconnecting", "recovered call-1", "reconnected", "available call-7")
            } else {
                listOf("reconnecting", "unavailable call-1", "reconnected", "available call-7")
            }
            assertEquals(way, expected, events)
            brtc.disconnect()
        }
    }

    /** R-131: onRemoteDisconnected stays declared and is never called. */
    @Suppress("DEPRECATION")
    @Test
    fun `R-131 onRemoteDisconnected is never called for an ICE blip, a recovery, a failed recovery or a call ending`() = runTest {
        val brtc = buildBrtc(this)
        var called = 0
        brtc.onRemoteDisconnected = { called++ }
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)

        // An ICE blip on the subscribing peer
        subscribeIce.captured(PeerConnection.IceConnectionState.DISCONNECTED)
        subscribeIce.captured(PeerConnection.IceConnectionState.CONNECTED)
        // A peer fails and the recovery completes
        subscribeIce.captured(PeerConnection.IceConnectionState.FAILED)
        advanceUntilIdle()
        assertTrue(brtc.isConnected)
        // A call ends
        streamUnavailableSlot.captured("call-1")
        // A loss and a recovery that fails
        coEvery { sig.connect(any(), any(), any()) } throws BandwidthRTCError.ConnectionFailed("network down")
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertFalse(brtc.isConnected)
        assertEquals(0, called)
    }

    // -------------------------------------------------------------------------
    // connect() while recovering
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
        // The second connect() made no connect of its own
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
    }

    /**
     * The terminal error is marked (terminal, its code) before a connect() waiting on the recovery
     * can see it. That connect() resumes as soon as the recovery is settled; on an unconfined
     * dispatcher, as on any thread of the application's, that is before the session's end has run.
     */
    @Test
    fun `a connect() during a recovery that ends for good is given its error already marked terminal, however soon it resumes`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        coEvery { sig.connect(any(), any(), any()) } throws BandwidthRTCError.ConnectionFailed("offline")
        handlers["close"]?.invoke("1006")
        runCurrent()

        var seen: Pair<Boolean, BandwidthRTCErrorCode?>? = null
        launch(Dispatchers.Unconfined) {
            try {
                brtc.connect(authParams)
            } catch (e: BandwidthRTCError) {
                // Read at once, where the application's code would first see the error
                seen = e.terminal to e.errorCode
            }
        }
        advanceUntilIdle()

        assertEquals(true to BandwidthRTCErrorCode.CONNECTION_LOST, seen)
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

    /** The setup reply with both offers; the first publish answer goes out on a socket that closes with [code]. */
    private fun closeDuringTheSetupAnswers(code: String) {
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
            publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer"),
            subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer")
        )
        var closed = false
        coEvery { sig.answerSdp(any(), "publish") } coAnswers {
            if (!closed) {
                closed = true
                handlers["close"]?.invoke(code)
                throw BandwidthRTCError.WebSocketDisconnected()
            }
        }
    }

    /**
     * R-14 (b): after the reply to setMediaPreferences, a close the app did not ask for is a
     * recovery, also inside connect(): here the socket closes while connect() sends its setup
     * answers. connect() returns once the recovery has completed, and the session is up.
     */
    @Test
    fun `R-14 (b) a close after the setup reply, while connect() sends its answers, is recovered and connect() returns once the session is back`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        closeDuringTheSetupAnswers("1006")

        val result = runCatching { brtc.connect(authParams) }
        advanceUntilIdle()

        assertTrue("connect() returned: ${result.exceptionOrNull()}", result.isSuccess)
        assertTrue(brtc.isConnected)
        assertTrue(brtc.hasActiveCall)
        coVerify(exactly = 1) { sig.connect(any(), any(), null) }
        coVerify(exactly = 1) { sig.connect(any(), any(), 1) }
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        assertEquals(listOf("reconnecting", "reconnected"), events)
    }

    /** R-14 (b): the recovery started inside connect() fails: connect() throws the terminal error the app gets. */
    @Test
    fun `R-14 (b) a close after the setup reply whose recovery fails makes connect() throw the terminal error`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        var reported: Throwable? = null
        brtc.onError = {
            events.add("error")
            reported = it
        }
        closeDuringTheSetupAnswers("1006")
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")

        val result = runCatching { brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000)) }
        advanceUntilIdle()

        assertTrue(result.isFailure)
        assertSame("connect() throws the error the app was given", reported, result.exceptionOrNull())
        assertFalse(brtc.isConnected)
        assertEquals(listOf("reconnecting", "error"), events)
    }

    /**
     * R-14 (b) with R-05, R-06: a reserved close code (4401, 4409) after the setup reply stays final:
     * no recovery, one terminal error to the app, and connect() throws that error.
     */
    @Test
    fun `R-14 (b) a reserved close code after the setup reply ends the session, with one terminal error, and connect() throws it`() = runTest {
        for (code in listOf("4401", "4409")) {
            val brtc = buildBrtc(this)
            val events = recordEvents(brtc)
            var reported: BandwidthRTCError? = null
            brtc.onError = {
                events.add("error")
                reported = it as BandwidthRTCError
            }
            closeDuringTheSetupAnswers(code)
            clearMocks(sig, answers = false, recordedCalls = true)

            val result = runCatching { brtc.connect(authParams) }
            advanceUntilIdle()

            assertTrue(code, result.isFailure)
            assertSame(code, reported, result.exceptionOrNull())
            assertEquals(code, listOf("error"), events)
            assertTrue(code, reported!!.terminal)
            assertEquals(code, BandwidthRTCErrorCode.CONNECTION_CLOSED, reported!!.errorCode)
            assertFalse(code, brtc.isConnected)
            coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
        }
    }

    /**
     * R-14 (b), the other order: the socket ends after the setup reply, and the request connect()
     * is waiting for (its first answer) fails before the socket's "close" event is delivered (that
     * event comes on another thread). Forced here: the request fails, connect() runs, and only
     * then is the close delivered. The loss is still the session's: recovered, connect() returns
     * once the session is back, and the late close does nothing more. A reserved code carried by
     * the failure stays final, as from the close event. Each socket has its own client.
     */
    @Test
    fun `R-14 (b) a loss after the setup reply that connect()'s request sees before the close event is recovered once, and a reserved code stays final`() = runTest {
        for (code in listOf(1006, 4409)) {
            val clients = OwnClients(this)
            val events = recordEvents(clients.brtc)
            val ownClient = clients.brtc.signalingClientFactory
            clients.brtc.signalingClientFactory = { id ->
                ownClient(id).also { client ->
                    if (clients.made.size == 1) {
                        coEvery { client.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
                            publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer"),
                            subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer")
                        )
                        // The socket ended: the pending answer fails first, with the close code
                        coEvery { client.answerSdp(any(), any()) } throws BandwidthRTCError.WebSocketDisconnected(code)
                    }
                }
            }

            val connecting = async { runCatching { clients.brtc.connect(authParams) } }
            runCurrent()
            // The close event, delivered only now
            clients.handlers[0]["close"]?.invoke(code.toString())
            runCurrent()
            clients.recoverAnswer.complete(Unit)
            advanceUntilIdle()

            val result = connecting.await()
            if (code == 1006) {
                assertTrue("$code: connect() returned: ${result.exceptionOrNull()}", result.isSuccess)
                assertTrue(clients.brtc.isConnected)
                assertEquals("$code: one recovery, one attempt", 2, clients.made.size)
                assertEquals(listOf("reconnecting", "reconnected"), events)
                clients.brtc.disconnect()
            } else {
                val error = result.exceptionOrNull() as? BandwidthRTCError
                assertTrue("$code: $error", error is BandwidthRTCError.ConnectionFailed)
                assertTrue(error!!.terminal)
                assertEquals(BandwidthRTCErrorCode.CONNECTION_CLOSED, error.errorCode)
                assertFalse(clients.brtc.isConnected)
                assertEquals("$code: no recovery", 1, clients.made.size)
                assertEquals(listOf("error"), events)
            }
        }
    }

    /**
     * R-14 (b): after the setup reply, a request of connect()'s is refused because its socket
     * is ending (the client stopped accepting requests, or the socket refused the send), before
     * the socket's "close" event is delivered. The refusal carries the end's code, and connect()
     * hands it to the same decision the close event makes: recovered once, and a reserved code
     * stays final.
     */
    @Test
    fun `R-14 (b) a request of connect() refused after the setup reply because its socket is ending is recovered once, and a reserved code stays final`() = runTest {
        for (code in listOf(1006, 4409)) {
            val clients = OwnClients(this)
            val events = recordEvents(clients.brtc)
            val ownClient = clients.brtc.signalingClientFactory
            clients.brtc.signalingClientFactory = { id ->
                ownClient(id).also { client ->
                    if (clients.made.size == 1) {
                        coEvery { client.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
                            publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer"),
                            subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer")
                        )
                        // The socket is ending: its first answer is refused, nothing written
                        coEvery { client.answerSdp(any(), any()) } throws BandwidthRTCError.NotConnected(code)
                    }
                }
            }

            val connecting = async { runCatching { clients.brtc.connect(authParams) } }
            runCurrent()
            // The close event, delivered only now
            clients.handlers[0]["close"]?.invoke(code.toString())
            runCurrent()
            clients.recoverAnswer.complete(Unit)
            advanceUntilIdle()

            val result = connecting.await()
            if (code == 1006) {
                assertTrue("$code: connect() returned: ${result.exceptionOrNull()}", result.isSuccess)
                assertTrue(clients.brtc.isConnected)
                assertEquals("$code: one recovery, one attempt", 2, clients.made.size)
                assertEquals(listOf("reconnecting", "reconnected"), events)
                clients.brtc.disconnect()
            } else {
                val error = result.exceptionOrNull() as? BandwidthRTCError
                assertTrue("$code: $error", error is BandwidthRTCError.ConnectionFailed)
                assertTrue(error!!.terminal)
                assertEquals(BandwidthRTCErrorCode.CONNECTION_CLOSED, error.errorCode)
                assertFalse(clients.brtc.isConnected)
                assertEquals("$code: no recovery", 1, clients.made.size)
                assertEquals(listOf("error"), events)
            }
        }
    }

    /**
     * R-117 (f), with the SDK's own signaling client over a socket that has failed and not yet
     * reported it: the socket refuses the offer, so nothing was written. publish() throws
     * NotConnected, the documented error for an action that never went out, and takes its stream
     * back, so the app's retry after onReconnected is the only publish.
     */
    @Test
    fun `R-117 (f) a publish() whose offer the ending socket refuses throws NotConnected and takes its stream back`() = runTest {
        val socket = mockk<com.bandwidth.rtc.signaling.WebSocketInterface>(relaxed = true)
        var listener: com.bandwidth.rtc.signaling.WebSocketEventListener? = null
        var failed = false
        val sent = mutableListOf<String>()
        val rpcJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        every { socket.connect(any(), any()) } answers {
            listener = secondArg()
            secondArg<com.bandwidth.rtc.signaling.WebSocketEventListener>().onOpen()
        }
        every { socket.send(any()) } answers {
            val message = firstArg<String>()
            if (failed) {
                // OkHttp refuses every send once the socket has failed
                return@answers false
            }
            sent.add(message)
            if (message.contains("\"setMediaPreferences\"")) {
                val request = rpcJson.decodeFromString(com.bandwidth.rtc.signaling.rpc.JsonRpcRequest.serializer(), message)
                listener!!.onMessage("""{"jsonrpc":"2.0","id":"${request.id}","result":{}}""")
                listener!!.onMessage("""{"jsonrpc":"2.0","method":"ready","params":{}}""")
            }
            true
        }
        val client = com.bandwidth.rtc.signaling.SignalingClient(webSocketFactory = { socket }).also {
            it.dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        }
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        val brtc = BandwidthRTC(context = context, signaling = client, peerConnectionManager = pcm, scope = this).also {
            it.callStatsTraceIntervalMs = 0
            it.inCallStatsTraceIntervalMs = 0
            it.networkMonitor = network
            it.clock = { testScheduler.currentTime }
        }
        try {
            brtc.connect(authParams)
            assertTrue(brtc.isConnected)

            // The socket has failed; OkHttp reports it only after releasing its lock
            failed = true
            val result = runCatching { brtc.publish(audio = true) }

            val error = result.exceptionOrNull()
            assertTrue("NotConnected, got $error", error is BandwidthRTCError.NotConnected)
            verify(exactly = 1) { pcm.removeLocalTracks("local-1") }
            assertTrue("the offer was never written", sent.none { it.contains("\"offerSdp\"") })
            brtc.disconnect()
        } finally {
            // Stops the client's ping loop, which runs on this test's clock, whatever happened
            client.closeWithoutLeave()
        }
    }

    // -------------------------------------------------------------------------
    // R-135: a publish() whose offer was written and whose answer was lost with the connection is
    // kept, republished, and completes with the recovery
    // -------------------------------------------------------------------------

    /**
     * publish() of [local] writes its offer on the session's socket, and the connection is lost
     * before the answer. With [requestFailsFirst] the pending request fails with the socket's code
     * before the close event is delivered (that event comes on another thread); otherwise the close
     * event comes first. Offers after it (the republish) are answered. Returns the publish() in flight.
     */
    private fun TestScope.publishWrittenThenLost(
        brtc: BandwidthRTC,
        local: MediaStream,
        requestFailsFirst: Boolean = false
    ): Deferred<Result<RtcStream>> {
        every { pcm.addLocalTracks(any()) } returns local
        every { pcm.republishLocalStream(any(), any()) } returns local
        val answer = CompletableDeferred<OfferSdpResult>()
        coEvery { sig.offerSdp(any(), "publish") } coAnswers { answer.await() }
        val publishing = async { runCatching { brtc.publish(audio = true) } }
        runCurrent()
        coVerify(exactly = 1) { sig.offerSdp(any(), "publish") }
        coEvery { sig.offerSdp(any(), "publish") } returns OfferSdpResult("answer")
        answer.completeExceptionally(BandwidthRTCError.WebSocketDisconnected(1006))
        if (requestFailsFirst) {
            runCurrent()
        }
        handlers["close"]?.invoke("1006")
        return publishing
    }

    @Test
    fun `R-135 (a) at the loss publish() does not fail - it stays pending while the recovery runs`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val recoverAnswer = CompletableDeferred<Unit>()
        coEvery { sig.recoverSession(any()) } coAnswers {
            recoverAnswer.await()
            recovered
        }

        val publishing = publishWrittenThenLost(brtc, mockStream("local-1"))
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.recoverSession(any()) }
        assertFalse("publish() stays pending while the recovery runs", publishing.isCompleted)
        recoverAnswer.complete(Unit)
        advanceUntilIdle()
        assertTrue(publishing.await().isSuccess)
        brtc.disconnect()
    }

    /**
     * Each socket has its own client here, so the close event of the lost socket, whenever it is
     * delivered, is that socket's and not the recovery's.
     */
    @Test
    fun `R-135 (b) its stream is kept, presented in recoverSession and republished once by the recovery, with no second stream`() = runTest {
        for (requestFailsFirst in listOf(false, true)) {
            clearMocks(pcm, answers = false, recordedCalls = true)
            val clients = OwnClients(this)
            val brtc = clients.brtc
            brtc.connect(authParams)
            val first = clients.made.single()
            val local = mockStream("local-1")
            every { pcm.addLocalTracks(any()) } returns local
            every { pcm.republishLocalStream(any(), any()) } returns local
            val answer = CompletableDeferred<OfferSdpResult>()
            coEvery { first.offerSdp(any(), "publish") } coAnswers { answer.await() }
            val publishing = async { runCatching { brtc.publish(audio = true) } }
            runCurrent()

            // The loss: the written offer's request fails with the socket's code, and the close
            // event comes after it or before it
            answer.completeExceptionally(BandwidthRTCError.WebSocketDisconnected(1006))
            if (requestFailsFirst) {
                runCurrent()
            }
            clients.handlers[0]["close"]?.invoke("1006")
            clients.recoverAnswer.complete(Unit)
            advanceUntilIdle()

            val order = "requestFailsFirst=$requestFailsFirst"
            assertEquals("$order: one recovery, one attempt", 2, clients.made.size)
            val attempt = clients.made[1]
            coVerify(exactly = 1) { attempt.recoverSession(match { it.publishStreamIds == listOf("local-1") }) }
            // The recovery's one republish offer
            coVerify(exactly = 1) { attempt.offerSdp(any(), "publish") }
            verify(exactly = 1) { pcm.republishLocalStream("local-1", true) }
            // No second stream: the track was added once
            verify(exactly = 1) { pcm.addLocalTracks(any()) }
            assertTrue(order, publishing.await().isSuccess)
            brtc.disconnect()
        }
    }

    @Test
    fun `R-135 (c) once the recovery has republished it, publish() completes with that same stream - no unavailable notice, the session callbacks as today`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        val local = mockStream("local-1")

        val publishing = publishWrittenThenLost(brtc, local)
        advanceUntilIdle()

        val result = publishing.await()
        assertTrue("publish() completed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals("local-1", result.getOrThrow().streamId)
        assertSame(local, result.getOrThrow().mediaStream)
        assertEquals(listOf("reconnecting", "reconnected"), events)
        assertTrue(brtc.isConnected)
        brtc.disconnect()
    }

    @Test
    fun `R-135 (d) if the recovery ends for good, publish() fails with the terminal error and the media the SDK captured for it is released`() = runTest {
        val brtc = buildBrtc(this)
        var reported: Throwable? = null
        brtc.onError = { reported = it }
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")

        val publishing = publishWrittenThenLost(brtc, mockStream("local-1"))
        advanceUntilIdle()

        val error = publishing.await().exceptionOrNull() as? BandwidthRTCError
        assertNotNull(error)
        assertSame("the terminal error the app was given", reported, error)
        assertTrue(error!!.terminal)
        assertEquals(BandwidthRTCErrorCode.CONNECTION_LOST, error.errorCode)
        // The session's media, the captured microphone track included, is released
        verify(exactly = 1) { pcm.cleanup() }
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-135 (e) disconnect() while it is pending - publish() fails with the not-connected error and its media is released`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val recoverAnswer = CompletableDeferred<Unit>()
        coEvery { sig.recoverSession(any()) } coAnswers {
            recoverAnswer.await()
            recovered
        }
        val publishing = publishWrittenThenLost(brtc, mockStream("local-1"))
        advanceUntilIdle()
        assertFalse(publishing.isCompleted)

        brtc.disconnect()
        runCurrent()

        assertTrue("publish() failed as disconnect() was called", publishing.isCompleted)
        val error = publishing.await().exceptionOrNull()
        assertTrue("NotConnected, got $error", error is BandwidthRTCError.NotConnected)
        verify(atLeast = 1) { pcm.removeLocalTracks("local-1") }
        recoverAnswer.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `R-135 (f) a second loss during the recovery - publish() stays pending across it and completes once, when the recovery completes`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val params = mutableListOf<RecoverSessionParams>()
        coEvery { sig.recoverSession(capture(params)) } returns recovered
        val local = mockStream("local-1")

        val publishing = publishWrittenThenLost(brtc, local)
        // The first attempt's republish offer is lost with that attempt's connection (R-125)
        var republishOffers = 0
        coEvery { sig.offerSdp(any(), "publish") } coAnswers {
            republishOffers++
            if (republishOffers == 1) {
                handlers["close"]?.invoke("1006")
                throw BandwidthRTCError.WebSocketDisconnected(1006)
            }
            OfferSdpResult("answer")
        }
        advanceUntilIdle()

        assertEquals("two attempts, both presenting the stream", listOf(listOf("local-1"), listOf("local-1")), params.map { it.publishStreamIds })
        assertEquals(2, republishOffers)
        val result = publishing.await()
        assertTrue("completed once: ${result.exceptionOrNull()}", result.isSuccess)
        assertSame(local, result.getOrThrow().mediaStream)
        assertTrue(brtc.isConnected)
        brtc.disconnect()
    }

    @Test
    fun `R-135 (g) nothing else is kept - a hang-up waiting for its reply at the same loss fails and is never sent again`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val hangupReply = CompletableDeferred<HangupResult>()
        coEvery { sig.hangupConnection(any(), any()) } coAnswers { hangupReply.await() }
        val hangingUp = async { runCatching { brtc.hangupConnection("call-1", EndpointType.CALL_ID) } }
        runCurrent()
        // The same loss fails the hang-up waiting for its reply
        hangupReply.completeExceptionally(BandwidthRTCError.WebSocketDisconnected(1006))

        val publishing = publishWrittenThenLost(brtc, mockStream("local-1"))
        advanceUntilIdle()

        assertTrue(hangingUp.await().isFailure)
        assertTrue(publishing.await().isSuccess)
        coVerify(exactly = 1) { sig.hangupConnection(any(), any()) }
        brtc.disconnect()
    }

    @Test
    fun `R-135 (h) the recovery completes but the republish of that stream fails - publish() fails once with that republish error, and the stream is taken off the peer`() = runTest {
        val brtc = buildBrtc(this)
        val errors = mutableListOf<Throwable>()
        brtc.onError = { errors.add(it) }
        brtc.connect(authParams)

        val publishing = publishWrittenThenLost(brtc, mockStream("local-1"))
        coEvery { sig.offerSdp(any(), "publish") } throws BandwidthRTCError.RpcError(500, "offer rejected")
        advanceUntilIdle()

        val error = publishing.await().exceptionOrNull() as? BandwidthRTCError
        assertNotNull(error)
        assertEquals(BandwidthRTCErrorCode.REPUBLISH_FAILED, error!!.errorCode)
        assertEquals("the same error the app got in onError", listOf<Throwable>(error), errors)
        verify(exactly = 1) { pcm.removeLocalTracks("local-1") }
        // The session stays up
        assertTrue(brtc.isConnected)
        brtc.disconnect()
    }

    @Test
    fun `R-135 (i) the stream is unpublished while its publish() is pending - publish() fails with the not-connected error and the recovery does not offer it`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val params = mutableListOf<RecoverSessionParams>()
        coEvery { sig.recoverSession(capture(params)) } returns recovered
        val socketOpens = CompletableDeferred<Unit>()
        coEvery { sig.connect(any(), any(), 1) } coAnswers { socketOpens.await() }
        val local = mockStream("local-1")
        val publishing = publishWrittenThenLost(brtc, local)
        runCurrent()
        assertFalse(publishing.isCompleted)

        // By the stream's id: the app has no stream object until publish() returns
        brtc.unpublish(RtcStream(mediaStream = local, mediaTypes = listOf(MediaType.AUDIO)))
        runCurrent()

        val error = publishing.await().exceptionOrNull()
        assertTrue("NotConnected, got $error", error is BandwidthRTCError.NotConnected)
        socketOpens.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(emptyList<String>()), params.map { it.publishStreamIds })
        // Only the written offer: nothing republished
        coVerify(exactly = 1) { sig.offerSdp(any(), "publish") }
        assertTrue(brtc.isConnected)
        brtc.disconnect()
    }

    // -------------------------------------------------------------------------
    // R-136: connect() completes at the gateway's first ready
    // -------------------------------------------------------------------------

    /** R-136 (a): with no loss, connect() returns once the gateway's first ready has arrived, after onReady. */
    @Test
    fun `R-136 (a) connect() completes at the gateway's first ready, not when the setup is answered`() = runTest {
        autoReady = false
        val brtc = buildBrtc(this)
        val events = Collections.synchronizedList(mutableListOf<String>())
        brtc.onReady = { events.add("ready ${it.endpointId}") }

        val connecting = async {
            brtc.connect(authParams)
            events.add("connect() returned")
        }
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.setMediaPreferences(any()) }
        assertFalse("connect() waits for the gateway's ready after the setup is answered", connecting.isCompleted)
        // Up from the setup answer: actions work while connect() waits (R-136 (e))
        assertTrue(brtc.isConnected)

        handlers["ready"]?.invoke("""{"endpointId":"ep-1"}""")
        advanceUntilIdle()

        assertTrue("connect() returned at the ready", connecting.isCompleted)
        connecting.await()
        assertEquals(listOf("ready ep-1", "connect() returned"), events)
        assertTrue(brtc.isConnected)
        brtc.disconnect()
    }

    /**
     * R-136 (b): the connection is lost after the setup reply and before the gateway's ready. The
     * loss is recovered inside connect(): the app gets onReconnecting and onReconnected, and
     * connect() returns once the recovery has completed, not before.
     */
    @Test
    fun `R-136 (b) a loss after the setup reply and before ready is recovered inside connect(), which returns once the recovery has completed`() = runTest {
        autoReady = false
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        val recoverAnswer = CompletableDeferred<Unit>()
        coEvery { sig.recoverSession(any()) } coAnswers {
            recoverAnswer.await()
            recovered
        }

        val connecting = async { runCatching { brtc.connect(authParams) } }
        advanceUntilIdle()
        assertFalse("connect() waits for the gateway's ready", connecting.isCompleted)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        assertFalse("connect() waits for the recovery", connecting.isCompleted)
        assertEquals(listOf("reconnecting"), events)

        recoverAnswer.complete(Unit)
        advanceUntilIdle()

        val result = connecting.await()
        assertTrue("connect() returned: ${result.exceptionOrNull()}", result.isSuccess)
        assertTrue(brtc.isConnected)
        assertEquals(listOf("reconnecting", "reconnected"), events)
        coVerify(exactly = 1) { sig.connect(any(), any(), 1) }
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        brtc.disconnect()
    }

    /**
     * R-136: the app's coroutine is cancelled while connect() waits for the gateway's ready. The
     * session it set up stays, and a loss after that, or one connect() had already been handed, is
     * recovered as in a connected session: never left waiting for a connect() that is gone.
     */
    @Test
    fun `R-136 a connect() cancelled while it waits for ready leaves a session whose loss is recovered`() = runTest {
        for (lossFirst in listOf(false, true)) {
            autoReady = false
            val brtc = buildBrtc(this)
            val events = recordEvents(brtc)
            val connecting = launch { brtc.connect(authParams) }
            advanceUntilIdle()
            if (lossFirst) {
                // Lost while connect() still waits: handed to it, and it is cancelled before it
                // resumes
                handlers["close"]?.invoke("1006")
            }
            connecting.cancel()
            advanceUntilIdle()
            if (!lossFirst) {
                handlers["close"]?.invoke("1006")
                advanceUntilIdle()
            }

            assertTrue("lossFirst=$lossFirst: the session recovered", brtc.isConnected)
            assertEquals("lossFirst=$lossFirst", listOf("reconnecting", "reconnected"), events)
            brtc.disconnect()
        }
    }

    /** R-136 (c): the recovery started while connect() waited for ready ends for good: connect() throws the terminal error the app gets. */
    @Test
    fun `R-136 (c) a loss before ready whose recovery ends for good makes connect() throw the terminal error`() = runTest {
        autoReady = false
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        var reported: Throwable? = null
        brtc.onError = {
            events.add("error")
            reported = it
        }
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")

        val connecting = async { runCatching { brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000)) } }
        advanceUntilIdle()
        assertFalse("connect() waits for the gateway's ready", connecting.isCompleted)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        val result = connecting.await()
        assertTrue(result.isFailure)
        assertNotNull(reported)
        assertSame("connect() throws the error the app was given", reported, result.exceptionOrNull())
        assertTrue((reported as BandwidthRTCError).terminal)
        assertFalse(brtc.isConnected)
        assertEquals(listOf("reconnecting", "error"), events)
    }

    /**
     * R-136 (d): a loss before the setup reply is unchanged: connect() fails with no recovery.
     * Unchanged behaviour, so this passes on the code before R-136 too.
     */
    @Test
    fun `R-136 (d) a loss before the setup reply still fails connect() with no recovery`() = runTest {
        autoReady = false
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        coEvery { sig.setMediaPreferences(any()) } coAnswers {
            handlers["close"]?.invoke("1006")
            throw BandwidthRTCError.WebSocketDisconnected()
        }

        val result = runCatching { brtc.connect(authParams) }
        advanceUntilIdle()

        assertTrue(result.exceptionOrNull() is BandwidthRTCError.WebSocketDisconnected)
        assertFalse(brtc.isConnected)
        coVerify(exactly = 0) { sig.connect(any(), any(), 1) }
        assertEquals(emptyList<String>(), events)
    }

    /**
     * R-136 (e): as in the JavaScript SDK, the session is up from the setup answer: an action the
     * app makes while connect() waits for ready goes out at once, and connect() still returns at
     * the ready.
     */
    @Test
    fun `R-136 (e) a publish() made while connect() waits for ready is sent at once, and connect() still returns at the ready`() = runTest {
        autoReady = false
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)

        val connecting = async { brtc.connect(authParams) }
        advanceUntilIdle()
        assertFalse("connect() waits for the gateway's ready", connecting.isCompleted)

        val stream = brtc.publish(audio = true)

        assertEquals("local-1", stream.streamId)
        coVerify(exactly = 1) { sig.offerSdp(any(), "publish") }
        assertFalse("connect() still waits for the ready", connecting.isCompleted)

        handlers["ready"]?.invoke("""{"endpointId":"ep-1"}""")
        advanceUntilIdle()

        assertTrue(connecting.isCompleted)
        connecting.await()
        brtc.disconnect()
    }

    /**
     * A publish() made while connect() waits for ready, whose written offer is lost with a reserved
     * close code: the session ends, and publish() fails with the session's terminal error, already
     * marked (terminal, CONNECTION_CLOSED) when publish() throws it, before connect() has resumed
     * to end the session.
     */
    @Test
    fun `a publish() whose offer is lost with a reserved close while connect() waits for ready gets its error already marked terminal`() = runTest {
        autoReady = false
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        val brtc = buildBrtc(this)
        var reported: Throwable? = null
        brtc.onError = { reported = it }
        val connecting = async { runCatching { brtc.connect(authParams) } }
        advanceUntilIdle()
        val answer = CompletableDeferred<OfferSdpResult>()
        coEvery { sig.offerSdp(any(), "publish") } coAnswers { answer.await() }

        var thrown: BandwidthRTCError? = null
        var seen: Pair<Boolean, BandwidthRTCErrorCode?>? = null
        launch {
            try {
                brtc.publish(audio = true)
            } catch (e: BandwidthRTCError) {
                // Read at once, where the application's code would first see the error
                thrown = e
                seen = e.terminal to e.errorCode
            }
        }
        runCurrent()
        answer.completeExceptionally(BandwidthRTCError.WebSocketDisconnected(4401))
        advanceUntilIdle()

        assertEquals(true to BandwidthRTCErrorCode.CONNECTION_CLOSED, seen)
        assertSame("the session's terminal error", reported, thrown)
        assertSame("connect() throws the same error", thrown, connecting.await().exceptionOrNull())
    }

    /**
     * R-136 (g): disconnect() while connect() waits for ready. connect() fails with NotConnected
     * (the JavaScript SDK's promise never settles there; this one does), the session ends with its
     * leave, and a late ready is not forwarded.
     */
    @Test
    fun `R-136 (g) disconnect() while connect() waits for ready makes connect() fail with NotConnected`() = runTest {
        autoReady = false
        val brtc = buildBrtc(this)
        var readyCount = 0
        brtc.onReady = { readyCount++ }

        val connecting = async { runCatching { brtc.connect(authParams) } }
        advanceUntilIdle()
        assertFalse("connect() waits for the gateway's ready", connecting.isCompleted)

        brtc.disconnect()
        advanceUntilIdle()

        assertTrue("connect() settled at the disconnect()", connecting.isCompleted)
        val error = connecting.await().exceptionOrNull()
        assertTrue("NotConnected, got $error", error is BandwidthRTCError.NotConnected)
        assertFalse(brtc.isConnected)
        coVerify(exactly = 1) { sig.disconnect() }

        handlers["ready"]?.invoke("""{"endpointId":"ep-1"}""")
        advanceUntilIdle()
        assertEquals("no onReady after disconnect()", 0, readyCount)
    }

    /**
     * A publish() finishing its renegotiation while disconnect() releases the media: the media
     * release disposes the published stream objects, and WebRTC then throws IllegalStateException
     * from the stream object's id, which publish() reads to make the stream it returns. publish()
     * fails with the documented PublishFailed, never with that raw error, and nothing is published.
     * Forced here: disconnect() runs, and the stream object is disposed, just as the answer is applied.
     */
    @Test
    fun `R-134 (b) a publish() whose media disconnect() releases as it finishes fails with PublishFailed, not a raw IllegalStateException`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val stream = mockStream("local-1")
        var disposed = false
        every { stream.id } answers {
            if (disposed) {
                throw IllegalStateException("MediaStream has been disposed.")
            }
            "local-1"
        }
        every { pcm.addLocalTracks(any()) } returns stream
        coEvery { pcm.applyPublishAnswer(any()) } coAnswers {
            brtc.disconnect()
            disposed = true
        }

        val result = runCatching { brtc.publish(audio = true) }
        advanceUntilIdle()

        val error = result.exceptionOrNull()
        assertTrue("$error", error is BandwidthRTCError.PublishFailed)
        assertFalse(brtc.isConnected)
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
     * After a recovery the gateway may send an offer again, so an offer the SDK already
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
        // The same offer again: it presents the stream on the track it already has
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
     * R-31, R-64: accepting a prompt during a recovery fails at once and is never sent. The
     * prompt is untouched and comes back; accepted then, the accept goes out.
     */
    @Test
    fun `R-31 R-64 accepting a prompt during a recovery fails at once, and accepting it after the recovery is sent`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        promptPending(brtc, available, recoveredEvents)

        handlers["close"]?.invoke("1006")
        runCurrent()
        val during = runCatching { brtc.acceptStream() }
        advanceUntilIdle()

        assertTrue(during.exceptionOrNull() is BandwidthRTCError.NotConnected)
        coVerify(exactly = 0) { sig.acceptStream() }
        assertEquals("the prompt comes back", 1, recoveredEvents.size)
        assertEquals(1, available.size)

        brtc.acceptStream()
        coVerify(exactly = 1) { sig.acceptStream() }
    }

    /**
     * R-32, R-65: declining a prompt during a recovery fails at once and is never sent; the
     * prompt is untouched and comes back. Declined then, the decline goes out.
     */
    @Test
    fun `R-32 R-65 declining a prompt during a recovery fails at once, and declining it after the recovery is sent`() = runTest {
        val brtc = buildBrtc(this)
        val available = mutableListOf<RtcStream>()
        val recoveredEvents = mutableListOf<StreamRecoveredEvent>()
        val unavailable = mutableListOf<String>()
        promptPending(brtc, available, recoveredEvents)
        brtc.onStreamUnavailable = { unavailable.add(it) }

        handlers["close"]?.invoke("1006")
        runCurrent()
        val during = runCatching { brtc.declineStream() }
        advanceUntilIdle()

        assertTrue(during.exceptionOrNull() is BandwidthRTCError.NotConnected)
        coVerify(exactly = 0) { sig.declineStream() }
        assertEquals("the prompt comes back", 1, recoveredEvents.size)
        assertEquals(emptyList<String>(), unavailable)

        brtc.declineStream()
        coVerify(exactly = 1) { sig.declineStream() }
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
        // A server going away, then the network still down, then accepted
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
        var reported: Throwable? = null
        brtc.onError = { reported = it }
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 20_000))
        // Attempt 1's socket opens and waits for its reply until the connection is lost again
        coEvery { sig.recoverSession(any()) } coAnswers { awaitCancellation() }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceTimeBy(19_500)
        runCurrent()
        handlers["close"]?.invoke("1006")
        runCurrent()

        // Attempt 1 failed at 19.5 s, before the window that began at the first loss ended at 20 s:
        // the pause to 20.5 s, then the session ends. A window restarted at 19.5 s would have
        // started REC(2) here.
        advanceTimeBy(999)
        runCurrent()
        assertNull(reported)
        advanceTimeBy(1)
        runCurrent()
        coVerify(exactly = 0) { sig.connect(any(), any(), 2) }
        assertTrue((reported as BandwidthRTCError).terminal)
    }

    @Test
    fun `R-44 R-48 a connection lost before the recoverSession reply is a failed attempt, and the window is not restarted`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 20_000))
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
        // Then the session ends: nothing more after the window
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
    }

    @Test
    fun `R-52 recovery connects refused with 409 are retried until the window ends, then one terminal error`() = runTest {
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
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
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
    fun `R-90 the uniqueId is the same on every connect the instance makes, through recoveries, a failed recovery and a later connect`() = runTest {
        val ids = mutableListOf<String>()
        val brtc = buildBrtcRecordingIds(this, ids)
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        assertFalse("the second recovery failed", brtc.isConnected)
        brtc.connect(RtcAuthParams(endpointToken = "a-new-token"))
        brtc.disconnect()
        brtc.connect(authParams)

        // First connect, REC(1), REC(2) and REC(3) of the failed recovery, then two connect() calls
        assertEquals(6, ids.size)
        assertEquals("one id for the life of the instance", 1, ids.toSet().size)
    }

    @Test
    fun `R-91 only a new SDK instance has another uniqueId`() = runTest {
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
    fun `R-93 setMediaPreferences goes with the app's connect() and on a recovery socket only after method-not-found`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams, RtcOptions(autoAccept = false, recoveryWindowMs = 2_000))
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        coVerify(exactly = 1) { sig.setMediaPreferences(false) }

        // A recovery refused for its whole window: still none on a recovery socket
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        coVerify(exactly = 1) { sig.setMediaPreferences(false) }

        // The application's next connect() is a new session
        brtc.connect(authParams, RtcOptions(autoAccept = false))
        coVerify(exactly = 2) { sig.setMediaPreferences(false) }

        // A gateway without recoverSession: the one case on a recovery socket (R-43)
        coEvery { sig.recoverSession(any()) } throws BandwidthRTCError.RpcError(-32601, "method not found")
        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        coVerify(exactly = 3) { sig.setMediaPreferences(false) }
        coVerify(exactly = 0) { sig.setMediaPreferences(true) }
    }

    @Test
    fun `R-94 the endpoint token appears in no log line on the first connect, a recovery or a recovery that fails`() = runTest {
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
            brtc.connect(RtcAuthParams(endpointToken = token))
            brtc.disconnect()
        } finally {
            com.bandwidth.rtc.util.Logger.removeSink(sink)
            com.bandwidth.rtc.util.Logger.level = com.bandwidth.rtc.util.LogLevel.WARN
        }

        assertTrue("the run logged something", logged.isNotEmpty())
        assertEquals(emptyList<String>(), logged.filter { it.contains(token) })
    }

    @Test
    fun `R-95 the recovery options default to 60 s, 1 s and 10 s and configured values are honoured`() = runTest {
        val defaults = RtcOptions()
        assertEquals(60_000L, defaults.recoveryWindowMs)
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
        // The gateway may give the new subscribe track the same msid track id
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
    fun `R-45 on a real dispatcher every stream is reported ended before the terminal error at the end of the window, every time`() {
        coEvery { sig.recoverSession(any()) } returns RecoverSessionResult(recovered = false, reason = "cannotRecover")
        repeat(20) { round ->
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            val done = java.util.concurrent.CountDownLatch(1)
            val realScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
            val brtc = BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = realScope).also {
                it.callStatsTraceIntervalMs = 0
                it.inCallStatsTraceIntervalMs = 0
                it.networkMonitor = FakeNetworkMonitor()
                // SystemClock reads 0 in a unit test, so the window would never end on it
                it.clock = { System.nanoTime() / 1_000_000 }
            }
            brtc.onStreamUnavailable = { id ->
                events.add("unavailable $id")
                Thread.sleep(5)
            }
            brtc.onError = {
                events.add("error")
                done.countDown()
            }
            kotlinx.coroutines.runBlocking {
                brtc.connect(authParams, RtcOptions(recoveryWindowMs = 50, recoveryAttemptIntervalMs = 10))
            }
            streamAvailable.captured(mockStream("call-a"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(mockStream("call-b"), listOf(MediaType.AUDIO), null)

            handlers["close"]?.invoke("1006")

            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
            Thread.sleep(50)
            assertEquals("round $round", listOf("unavailable call-a", "unavailable call-b", "error"), events.toList())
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
    fun `R-66 disconnect() while the new peers are being rebuilt returns at once and leaves on that socket at once`() = runTest {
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

        // The leave goes out now, not when the rebuild would have finished at 2.5 s
        coVerify(exactly = 1) { sig.disconnect() }
        assertTrue("still before the rebuild would have finished", testScheduler.currentTime < 2_500)

        advanceUntilIdle()
        coVerify(exactly = 1) { sig.disconnect() }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        coVerify(exactly = 0) { sig.offerSdp(any(), any()) }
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
        for (path in listOf("terminal close", "ended during the outage", "the end of the window")) {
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
            brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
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
    // Silence after disconnect(). Once the application has called disconnect(), no stream
    // callback and no terminal error for that session, wherever disconnect() came from; its
    // streams are released quietly.
    // -------------------------------------------------------------------------

    @Test
    fun `R-76 disconnect() during a recovery that then succeeds gives no stream callback and releases the streams quietly`() = runTest {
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
        coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        runCurrent()
        brtc.disconnect()
        advanceUntilIdle()

        assertEquals(emptyList<String>(), events)
        for (id in listOf("call-1", "call-2")) {
            verify { containers.getValue(id).dispose() }
        }
        // REC, then the leave on the recovered session, with nothing rebuilt for it
        coVerify(exactly = 1) { sig.recoverSession(any()) }
        coVerify(exactly = 1) { sig.disconnect() }
        coVerify(exactly = 0) { sig.answerSdp(any(), any()) }
        coVerify(exactly = 0) { sig.connect(any(), any(), null) }
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `R-67 a recovery the app left and that then fails reports no stream ended and releases the streams quietly`() = runTest {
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
    fun `R-67 a reserved close after disconnect() during a recovery reports nothing`() = runTest {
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
    fun `R-78 disconnect() from inside a successful recovery's first stream callback stops the rest and starts no trace`() = runTest {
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
    fun `R-79 disconnect() from inside a terminal end's first stream-ended callback stops the rest and the terminal error`() = runTest {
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
    /**
     * R-78, the launched form: disconnect() is a suspend function, so an app may launch it from a
     * recovery callback without waiting for it. What holds is what holds for every disconnect():
     * nothing is delivered once it has set its flag, and it takes effect when it runs, so callbacks
     * already under way may be delivered first. Here the recovery delivers its completion without a
     * pause, so all of it comes before the launched disconnect() runs, and nothing after it; the
     * leave goes out once.
     */
    @Test
    fun `R-78 a disconnect() launched from a recovery callback takes effect when it runs, and nothing is delivered after it`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
        events.clear()
        // call-1 comes back, call-2 does not, and a new call-3 is presented
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-3", "v1"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        var eventsWhenDisconnected = -1
        brtc.onStreamUnavailable = { id ->
            events.add("unavailable $id")
            launch {
                brtc.disconnect()
                eventsWhenDisconnected = events.size
            }
        }
        clearMocks(sig, answers = false, recordedCalls = true)

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertEquals(
            "the completion under way is delivered before the launched disconnect() runs",
            listOf("reconnecting", "unavailable call-2", "recovered call-1", "reconnected", "available call-3"),
            events
        )
        assertEquals("nothing after it", events.size, eventsWhenDisconnected)
        assertFalse(brtc.isConnected)
        coVerify(exactly = 1) { sig.disconnect() }
    }

    @Test
    fun `R-78 disconnect() from inside a recovered or available callback stops the rest`() = runTest {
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
    fun `R-79 disconnect() then connect() inside a terminal end's stream-ended callback gets no terminal error of the old session`() = runTest {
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

    @Test
    fun `R-45 disconnect() from a stream-ended callback at the end of the window stops the rest and gives no terminal error`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.connect(authParams, RtcOptions(recoveryWindowMs = 2_000))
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
     * R-129 with R-114: disconnect() during a recovery releases the media with its return, so a
     * release that throws reaches disconnect()'s caller, as at any session end, after the leave was
     * asked for. A connect() started meanwhile (launched from inside the release, as another thread
     * would) stops the left recovery and keeps its new session: nothing of the left one touches it,
     * and no recoverSession is sent for it.
     *
     * Before the release moved into disconnect(), this test called runBlocking { connect() } from
     * inside the release; on the test thread that waited for the test scheduler it was blocking, and
     * the run hung. A connect() on the SDK's scope is what another thread's call amounts to here.
     */
    @Test
    fun `R-129 R-114 a media release that throws in disconnect() during a recovery reaches its caller, and a connect() started meanwhile keeps its session`() = runTest {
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
                    // Another thread connects again while the release runs
                    sdkScope.launch { brtc.connect(authParams) }
                    throw IllegalStateException("media factory release failed")
                }
            }
            // The recovery attempt is still connecting when the app leaves
            coEvery { sig.connect(any(), any(), 1) } coAnswers { delay(500) }

            handlers["close"]?.invoke("1006")
            runCurrent()
            val left = runCatching { brtc.disconnect() }
            advanceUntilIdle()

            assertEquals("media factory release failed", left.exceptionOrNull()?.message)
            coVerify(exactly = 0) { sig.recoverSession(any()) }
            assertTrue("the new session survives", brtc.isConnected)
            assertNotNull(brtc.signaling)
            assertNotNull(brtc.peerConnectionManager)
            assertEquals(emptyList<String>(), uncaught.map { it.message })
        } finally {
            sdkScope.cancel()
        }
    }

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

    @Test
    fun `R-98 no onReady for a first connect the app left while it was set up, nor for a gateway ready after disconnect()`() = runTest {
        // A first connect left while its setMediaPreferences is in flight
        coEvery { sig.setMediaPreferences(any()) } coAnswers {
            delay(500)
            // The gateway's ready for this setup, arriving after the app has left
            handlers["ready"]?.invoke("""{"endpointId":"endpoint-1","deviceId":"device-1"}""")
            SetMediaPreferencesResult()
        }
        // The ready is the one this test sends
        autoReady = false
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
        autoReady = true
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
    // R-100 to R-102: a gateway offer that arrives between the recovery's answers and the end of the
    // rebuild (as the JavaScript SDK). The offer is applied to the new peer
    // and answered, and the recovered callback waits until it has been. R-103 (the same window on a
    // first connect) has its own test, with the stateless offer rule.
    // -------------------------------------------------------------------------

    /** A subscribe offer for a new call, as the gateway sends it right after it gets our answers. */
    private fun callOffer(revision: Int = 2, from: String = "+15550002222") =
        """{"peerType":"subscribe","sdpOffer":"v=0 call","sdpRevision":$revision,"trackMetadata":{"c2":{"from":"$from","autoAccepted":false}}}"""

    @Test
    fun `R-100 a subscribe offer that arrives while the recovery's answer is in flight is applied to the new peer and answered`() = runTest {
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

    /**
     * R-100 (b): the recovery's offer brings call 1 back; the next offer of the same rebuild removes
     * call 1 and adds call 2. Call 1 is ended: its onStreamUnavailable comes in the completion batch,
     * before onReconnected, with no onStreamRecovered and nothing later for it. Call 2 is announced
     * after onReconnected (R-124).
     */
    @Test
    fun `R-100 (b) a stream the recovery brought back that an offer of the same rebuild then removed is ended in the completion batch, never recovered`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        coEvery { sig.answerSdp("answer", "subscribe") } coAnswers { delay(500) }
        coEvery { pcm.handleSubscribeSdpOffer(any(), any(), any()) } answers {
            // The offer removes call 1's track and adds call 2
            streamUnavailableSlot.captured("call-1")
            streamAvailable.captured(liveStream("call-2", "c2"), listOf(MediaType.AUDIO), null)
            "call-answer"
        }

        handlers["close"]?.invoke("1006")
        runCurrent()
        handlers["sdpOffer"]?.invoke(callOffer())
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { sig.answerSdp("call-answer", "subscribe") }
        assertEquals(listOf("reconnecting", "unavailable call-1", "reconnected", "available call-2"), events)
    }

    /**
     * R-100 (b) with R-102: the removing offer is of the recovery's round but applied once the new
     * peers are connected, while the recovery waits for that round. Call 1 is still ended in the
     * completion batch, before onReconnected, and never reported recovered.
     */
    @Test
    fun `R-100 (b) R-102 a returned stream that an offer of the recovery's round removes after the peers connect is ended in the completion batch`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        events.clear()
        // The gateway sends its next offer right after our answer to the recoverSession offer
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 call 7","sdpRevision":7}""")
            "answer"
        }
        // It is applied once the peers are connected and the session is marked up again
        coEvery { pcm.handleSubscribeSdpOffer(any(), 7L, any()) } coAnswers {
            delay(500)
            streamUnavailableSlot.captured("call-1")
            streamAvailable.captured(liveStream("call-7", "s1"), listOf(MediaType.AUDIO), null)
            "answer-call-7"
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { sig.answerSdp("answer-call-7", "subscribe") }
        assertEquals(listOf("reconnecting", "unavailable call-1", "reconnected", "available call-7"), events)
    }

    @Test
    fun `R-101 a publish offer that arrives while the recovery's publish answer is in flight is applied to the new peer and answered`() = runTest {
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
    fun `R-102 the recovered callback waits until a gateway offer of the recovery round has been applied`() = runTest {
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
