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
 * Session recovery: silence after disconnect().
 */
class BandwidthRTCRecoveryDisconnectTest : BandwidthRTCSessionRecoveryTestBase() {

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
}
