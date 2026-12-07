package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.media.MixingAudioDevice
import com.bandwidth.rtc.net.NetworkChangeMonitor
import com.bandwidth.rtc.recovery.Recovery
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
 * Session recovery: the callbacks at a recovery's two ends, the errors it reports, and where its callbacks run.
 */
class BandwidthRTCRecoveryCallbacksTest : BandwidthRTCSessionRecoveryTestBase() {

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
    // onReconnecting and onReconnected
    // -------------------------------------------------------------------------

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

    /**
     * R-100 (c): a stream held at the loss and brought back by the recovery ends after the
     * recovery has decided its batch and before its onStreamRecovered is delivered. The end is the
     * live session's: the application gets onStreamUnavailable once for it and no
     * onStreamRecovered, never one after the other on a stream object already released.
     *
     * The end is delivered from inside the application's onStreamRecovered for the other stream,
     * which runs after the batch was taken and before that stream's turn.
     */
    @Test
    fun `R-100 (c) a stream brought back that ends after the batch is decided gets onStreamUnavailable once and no onStreamRecovered`() = runTest {
        val brtc = buildBrtc(this)
        val events = recordEvents(brtc)
        brtc.connect(authParams)
        streamAvailable.captured(liveStream("call-1", "t1"), listOf(MediaType.AUDIO), null)
        streamAvailable.captured(liveStream("call-2", "u1"), listOf(MediaType.AUDIO), null)
        events.clear()
        coEvery { pcm.answerInitialOffer(any(), PeerConnectionType.SUBSCRIBE) } answers {
            streamAvailable.captured(liveStream("call-1", "t2"), listOf(MediaType.AUDIO), null)
            streamAvailable.captured(liveStream("call-2", "u2"), listOf(MediaType.AUDIO), null)
            "answer"
        }
        brtc.onStreamRecovered = { event ->
            events.add("recovered ${event.streamId}")
            if (event.streamId == "call-1") {
                // call-2's call ends now: WebRTC reports its stream removed
                streamUnavailableSlot.captured("call-2")
            }
        }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        assertEquals(
            listOf("reconnecting", "recovered call-1", "unavailable call-2", "reconnected"),
            events
        )
    }

    /**
     * R-124: a call offered during the rebuild whose stream ends on WebRTC's thread just as the
     * recovery completes. That thread has already seen the recovery in progress, but its removal
     * lands only once the calls held back have been taken for announcing. The call is announced
     * then, so it must also be ended: the application gets onStreamAvailable and then
     * onStreamUnavailable, and is never left holding an announced stream that never ends.
     *
     * Forced without a sleep: the test holds the recovery's completion lock while WebRTC's thread
     * delivers the end, so that thread stops at the lock after it has read the recovery. The
     * recovery runs on the test's own thread, which can take the lock again, and completes while
     * that thread waits.
     */
    @Test
    fun `R-124 a call offered during the rebuild that ends as the recovery completes is announced and then ended`() = runTest {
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
        val peersConnected = CompletableDeferred<Unit>()
        coEvery { pcm.waitForIceConnected() } coAnswers { peersConnected.await() }

        handlers["close"]?.invoke("1006")
        advanceUntilIdle()
        // The rebuild is waiting for the peers, with call-9 held back
        assertEquals(listOf("reconnecting"), events)
        val recovery = BandwidthRTC::class.java.getDeclaredField("recovery")
            .also { it.isAccessible = true }
            .get(brtc) as Recovery
        // WebRTC's thread, delivering the end of call-9
        val webRtcThread = Thread({ streamUnavailableSlot.captured("call-9") }, "fake-webrtc-thread")
        synchronized(recovery.completionLock) {
            webRtcThread.start()
            // Waits for a state, not for a time: the thread has read the recovery and stopped at
            // the lock this test holds
            while (webRtcThread.state != Thread.State.BLOCKED) {
                Thread.yield()
            }
            peersConnected.complete(Unit)
            advanceUntilIdle()
        }
        webRtcThread.join(10_000)

        assertFalse("WebRTC's thread got out", webRtcThread.isAlive)
        assertEquals(
            listOf("reconnecting", "recovered call-1", "reconnected", "available call-9", "unavailable call-9"),
            events
        )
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
    // R-132 (f) to (i): every other app callback, at any time. A callback that throws is caught and
    // logged; the SDK finishes the work in hand and its state is as if the callback had returned.
    // -------------------------------------------------------------------------

    @Test
    fun `R-132 (f) an ordinary stream callback that throws does not stop the other stream of the same offer, and the offer is answered`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = {
            events.add("available ${it.streamId}")
            throw IllegalStateException("app bug in onStreamAvailable")
        }
        brtc.onStreamUnavailable = {
            events.add("unavailable $it")
            throw IllegalStateException("app bug in onStreamUnavailable")
        }
        val errors = mutableListOf<Throwable>()
        brtc.onError = { errors.add(it) }
        brtc.connect(authParams)

        gatewayOffer(5, "answer-two", Triple("call-1", "t1", null), Triple("call-2", "u1", null))
        advanceUntilIdle()
        streamUnavailableSlot.captured("call-1")
        streamUnavailableSlot.captured("call-2")

        assertEquals(listOf("available call-1", "available call-2", "unavailable call-1", "unavailable call-2"), events)
        coVerify(exactly = 1) { sig.answerSdp("answer-two", "subscribe") }
        assertEquals("not sent to onError", emptyList<Throwable>(), errors)
        assertTrue(brtc.isConnected)
        brtc.disconnect()
    }

    @Test
    fun `R-132 (g) an onReady that throws does not stop connect() from completing`() = runTest {
        val brtc = buildBrtc(this)
        var readyCount = 0
        brtc.onReady = {
            readyCount++
            throw IllegalStateException("app bug in onReady")
        }
        val errors = mutableListOf<Throwable>()
        brtc.onError = { errors.add(it) }

        brtc.connect(authParams)
        advanceUntilIdle()

        assertEquals(1, readyCount)
        assertTrue(brtc.isConnected)
        assertEquals("not sent to onError", emptyList<Throwable>(), errors)
        brtc.disconnect()
    }

    @Test
    fun `R-132 (h) an onError that throws raises no second error, and the session's end is torn down`() = runTest {
        val brtc = buildBrtc(this)
        val events = mutableListOf<String>()
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onError = {
            events.add("error")
            throw IllegalStateException("app bug in onError")
        }
        brtc.connect(authParams)
        streamAvailable.captured(mockStream("call-1"), listOf(MediaType.AUDIO), null)

        handlers["close"]?.invoke("4401")
        advanceUntilIdle()

        assertEquals(listOf("unavailable call-1", "error"), events)
        assertFalse(brtc.isConnected)
        verify(exactly = 1) { pcm.cleanup() }
    }

    /**
     * (i) The DTMF-sent and the remote audio-level callbacks. The local audio-level callback is
     * wired through the same guard where the SDK makes its own audio device (BandwidthRTC's
     * establishSession); a test with an injected peer connection manager does not make one, so it
     * is not driven here.
     */
    @Test
    fun `R-132 (i) an onDtmfSent or onRemoteAudioLevel that throws is caught, and the work goes on`() = runTest {
        val dtmfSent = slot<(DtmfSentEvent) -> Unit>()
        every { pcm.onDtmfSent = capture(dtmfSent) } just Runs
        every { pcm.getCallStats(any(), any(), any(), any()) } answers {
            lastArg<(CallStatsSnapshot) -> Unit>().invoke(CallStatsSnapshot(audioLevel = 0.5))
        }
        val brtc = buildBrtc(this)
        var dtmfCount = 0
        brtc.onDtmfSent = {
            dtmfCount++
            throw IllegalStateException("app bug in onDtmfSent")
        }
        brtc.onRemoteAudioLevel = { throw IllegalStateException("app bug in onRemoteAudioLevel") }
        val errors = mutableListOf<Throwable>()
        brtc.onError = { errors.add(it) }
        brtc.connect(authParams)

        val fromWebRtc = runCatching { dtmfSent.captured(DtmfSentEvent(tone = "5", streamId = "local-1")) }.exceptionOrNull()
        var stats: CallStatsSnapshot? = null
        brtc.getCallStats(null) { stats = it }

        assertNull("nothing escapes to WebRTC's thread", fromWebRtc)
        assertEquals(1, dtmfCount)
        assertNotNull("the completion still gets its snapshot", stats)
        assertEquals("not sent to onError", emptyList<Throwable>(), errors)
        brtc.disconnect()
    }
}
