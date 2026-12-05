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
 * Session recovery: what starts a recovery, its attempts, the window, the attempt loop and the loss triggers.
 */
class BandwidthRTCRecoveryAttemptsTest : BandwidthRTCSessionRecoveryTestBase() {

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
}
