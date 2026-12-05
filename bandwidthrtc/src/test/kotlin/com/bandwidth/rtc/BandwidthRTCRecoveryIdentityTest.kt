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
 * Session recovery: the device identity, the recovery parameters and logging.
 */
class BandwidthRTCRecoveryIdentityTest : BandwidthRTCSessionRecoveryTestBase() {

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
}
