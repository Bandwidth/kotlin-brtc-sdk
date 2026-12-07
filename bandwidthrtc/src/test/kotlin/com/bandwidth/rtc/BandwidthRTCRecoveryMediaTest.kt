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
 * Session recovery: the media layer throwing where a mock never does, and what a native dialer relies on.
 */
class BandwidthRTCRecoveryMediaTest : BandwidthRTCSessionRecoveryTestBase() {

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
}
