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
 * Session recovery: what the application's own actions do during a recovery.
 */
class BandwidthRTCRecoveryAppActionsTest : BandwidthRTCSessionRecoveryTestBase() {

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
}
