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
 * Session recovery: connect() during a recovery and before the gateway's ready, and a publish() whose answer was lost with the connection.
 */
class BandwidthRTCRecoveryConnectPublishTest : BandwidthRTCSessionRecoveryTestBase() {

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
    fun `R-138 (f) R-135 (e) disconnect() while it is pending - publish() fails with the not-connected error and its media is released`() = runTest {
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
        // No recovery: the one event is the failed connect()'s CONNECT_FAILED error (R-139 (g))
        assertEquals(listOf("error"), events)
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
    fun `R-138 (e) a publish() whose media disconnect() releases as it finishes fails with PublishFailed, not a raw IllegalStateException`() = runTest {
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
    // R-138: a publish() in progress when the application calls disconnect(). These pin what
    // publish() throws today at each step; nothing here changes behaviour. Each case is forced
    // through the mocked manager or signaling client, at the step where disconnect() lands: no
    // sleep and no timing luck.
    // -------------------------------------------------------------------------

    /**
     * R-138 (a): disconnect() while publish() waits for publish ICE. disconnect() cleans the manager
     * up, and the wait throws PublishFailed (PeerConnectionManagerTest pins that throw on the real
     * manager; the mock throws the same). publish() fails with it, before any track is added or
     * any offer is made.
     */
    @Test
    fun `R-138 (a) disconnect() during the publish ICE wait - publish() fails with PublishFailed and adds nothing`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val cleanedUp = CompletableDeferred<Unit>()
        every { pcm.cleanup() } answers { cleanedUp.complete(Unit) }
        coEvery { pcm.waitForPublishIceConnected() } coAnswers {
            cleanedUp.await()
            throw BandwidthRTCError.PublishFailed("Peer connection manager was cleaned up while waiting for publish ICE")
        }

        val publishing = async { runCatching { brtc.publish(audio = true) } }
        runCurrent()
        assertFalse("publish() waits for publish ICE", publishing.isCompleted)
        brtc.disconnect()
        advanceUntilIdle()

        val error = publishing.await().exceptionOrNull()
        assertTrue("$error", error is BandwidthRTCError.PublishFailed)
        assertEquals("Publish failed: Peer connection manager was cleaned up while waiting for publish ICE", error?.message)
        verify(exactly = 0) { pcm.addLocalTracks(any()) }
        coVerify(exactly = 0) { sig.offerSdp(any(), "publish") }
    }

    /**
     * R-138 (b): the publish ICE wait returns (ICE connected) and disconnect() runs before publish()
     * takes the publish lock. Under the lock, publish() sees that the session's signaling client is
     * no longer the one it started on and fails with NotConnected, before any track is added.
     */
    @Test
    fun `R-138 (b) disconnect() after the ICE wait and before the publish lock - publish() fails with NotConnected and adds nothing`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        val iceConnected = CompletableDeferred<Unit>()
        coEvery { pcm.waitForPublishIceConnected() } coAnswers { iceConnected.await() }

        val publishing = async { runCatching { brtc.publish(audio = true) } }
        runCurrent()
        brtc.disconnect()
        iceConnected.complete(Unit)
        advanceUntilIdle()

        val error = publishing.await().exceptionOrNull()
        assertTrue("$error", error is BandwidthRTCError.NotConnected)
        verify(exactly = 0) { pcm.addLocalTracks(any()) }
        coVerify(exactly = 0) { sig.offerSdp(any(), "publish") }
    }

    /**
     * R-138 (c): disconnect() while publish() makes its offer, after its tracks were added. The
     * cleaned-up manager refuses the media step with PublishFailed (as createPublishOffer does once
     * the manager is cleaned up). publish() fails with it, takes its tracks back, and sends no offer.
     */
    @Test
    fun `R-138 (c) disconnect() during the media step - publish() fails with PublishFailed and takes its tracks back`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        coEvery { pcm.createPublishOffer() } coAnswers {
            brtc.disconnect()
            throw BandwidthRTCError.PublishFailed("Peer connection manager has been cleaned up")
        }

        val result = runCatching { brtc.publish(audio = true) }
        advanceUntilIdle()

        val error = result.exceptionOrNull()
        assertTrue("$error", error is BandwidthRTCError.PublishFailed)
        assertEquals("Publish failed: Peer connection manager has been cleaned up", error?.message)
        verify(exactly = 1) { pcm.removeLocalTracks("local-1") }
        coVerify(exactly = 0) { sig.offerSdp(any(), "publish") }
        assertFalse(brtc.isConnected)
    }

    /**
     * R-138 (d): disconnect() after publish() wrote its offer and before the answer. disconnect()
     * closes the socket, which fails the pending request with WebSocketDisconnected and no close
     * code (the SDK closed it). The session was left, so publish() fails with NotConnected (not
     * kept as in R-135) and its tracks are taken back.
     */
    @Test
    fun `R-138 (d) disconnect() while the offer waits for its answer - publish() fails with NotConnected and takes its tracks back`() = runTest {
        val brtc = buildBrtc(this)
        brtc.connect(authParams)
        every { pcm.addLocalTracks(any()) } returns mockStream("local-1")
        coEvery { sig.offerSdp(any(), "publish") } coAnswers {
            brtc.disconnect()
            throw BandwidthRTCError.WebSocketDisconnected()
        }

        val result = runCatching { brtc.publish(audio = true) }
        advanceUntilIdle()

        val error = result.exceptionOrNull()
        assertTrue("$error", error is BandwidthRTCError.NotConnected)
        verify(exactly = 1) { pcm.removeLocalTracks("local-1") }
        assertFalse(brtc.isConnected)
    }

}
