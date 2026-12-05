package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.*
import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import io.mockk.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.webrtc.MediaStream

/**
 * R-137: a second call takes over the endpoint. The endpoint is in call 1 (stream S1, announced);
 * call 2 arrives as stream S2. The application tells the calls apart by stream id: no new message
 * and no new field.
 *
 * The peer connection manager is a mock: a test says which streams applying each gateway offer
 * delivers or removes, as the real one reports them from WebRTC. What the media carries (call 2's
 * audio before the switch) is not visible to the SDK and is not asserted here.
 *
 * On the wire: every offer is applied and answered; acceptStream() and declineStream() name no
 * stream; hangupConnection() sends the id the application passes.
 */
class BandwidthRTCSecondCallTest {
    private lateinit var context: Context
    private lateinit var sig: SignalingClientInterface
    private lateinit var pcm: PeerConnectionManagerInterface
    private val handlers = mutableMapOf<String, (String) -> Unit>()
    private val streamAvailable = slot<(MediaStream, List<MediaType>, TrackMetadata?) -> Unit>()
    private val streamUnavailable = slot<(String) -> Unit>()
    private val events = mutableListOf<String>()
    private val streams = mutableMapOf<String, RtcStream>()
    private val errors = mutableListOf<Throwable>()

    @Before
    fun setUp() {
        context = mockk(relaxed = true)
        sig = mockk(relaxed = true)
        pcm = mockk(relaxed = true)
        pcm.stubStreamContainers()
        sig.sendsReadyOnConnect(handlers)
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult()
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")
        every { pcm.onStreamAvailable = capture(streamAvailable) } just Runs
        every { pcm.onStreamUnavailable = capture(streamUnavailable) } just Runs
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    /** Connected, in call 1: S1 announced with its details. */
    private suspend fun inCall1(scope: TestScope): BandwidthRTC {
        val brtc = BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = scope)
        brtc.callStatsTraceIntervalMs = 0
        brtc.inCallStatsTraceIntervalMs = 0
        brtc.onStreamAvailable = {
            events.add("available ${it.streamId}")
            streams[it.streamId] = it
        }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onReconnecting = { events.add("reconnecting") }
        brtc.onError = { errors.add(it) }
        brtc.connect(RtcAuthParams(endpointToken = "t"))
        delivered("S1", TrackMetadata(from = "+15550001111", autoAccepted = true))
        events.clear()
        return brtc
    }

    /** A native stream as WebRTC reports it: [id], with one audio track [trackId]. */
    private fun stream(id: String, trackId: String = "track-$id"): MediaStream = mockMediaStream(id, listOf(trackId))

    private fun delivered(id: String, details: TrackMetadata? = null, trackId: String = "track-$id") {
        streamAvailable.captured(stream(id, trackId), listOf(MediaType.AUDIO), details)
    }

    /** A subscribe offer; applying it runs [apply] (streams delivered or removed), answered with [answer]. */
    private fun offer(revision: Int, answer: String, apply: () -> Unit) {
        coEvery { pcm.handleSubscribeSdpOffer(any(), revision.toLong(), any(), any()) } answers {
            apply()
            answer
        }
        handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 rev $revision","sdpRevision":$revision}""")
    }

    private val call2 = TrackMetadata(from = "+15550002222", autoAccepted = false)

    /** Call 2 offered as a prompt beside call 1 (S1 untouched). */
    private fun TestScope.promptForCall2() {
        offer(5, "answer-prompt") { delivered("S2", call2) }
        advanceUntilIdle()
    }

    @Test
    fun `R-137 (a) auto-accept - S1 taken away, then S2 added - unavailable S1 then available S2 with call 2's details, each once`() = runTest {
        val brtc = inCall1(this)

        offer(5, "answer-1") { streamUnavailable.captured("S1") }
        advanceUntilIdle()
        offer(6, "answer-2") { delivered("S2", TrackMetadata(from = "+15550002222", autoAccepted = true)) }
        advanceUntilIdle()

        assertEquals(listOf("unavailable S1", "available S2"), events)
        assertEquals("+15550002222", streams["S2"]?.from)
        assertEquals(true, streams["S2"]?.autoAccepted)
        coVerify(exactly = 1) { sig.answerSdp("answer-1", "subscribe") }
        coVerify(exactly = 1) { sig.answerSdp("answer-2", "subscribe") }
        assertTrue(errors.isEmpty())
        brtc.disconnect()
    }

    @Test
    fun `R-137 (b) prompt - S2 offered beside S1 - available S2 not auto-accepted, once, nothing for S1`() = runTest {
        val brtc = inCall1(this)

        promptForCall2()

        assertEquals(listOf("available S2"), events)
        assertEquals(false, streams["S2"]?.autoAccepted)
        assertEquals("+15550002222", streams["S2"]?.from)
        coVerify(exactly = 1) { sig.answerSdp("answer-prompt", "subscribe") }
        assertTrue(errors.isEmpty())
        brtc.disconnect()
    }

    @Test
    fun `R-137 (b1) the app accepts - unavailable S1 once when the switch has happened, no second available for S2`() = runTest {
        val brtc = inCall1(this)
        promptForCall2()

        brtc.acceptStream()
        // The switch: S1 goes, and S2 is renegotiated onto its live media (a new track, same stream)
        offer(6, "answer-switch") {
            streamUnavailable.captured("S1")
            delivered("S2", call2, trackId = "track-S2-live")
        }
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.acceptStream() }
        assertEquals(listOf("available S2", "unavailable S1"), events)
        coVerify(exactly = 1) { sig.answerSdp("answer-switch", "subscribe") }
        assertTrue(errors.isEmpty())
        brtc.disconnect()
    }

    @Test
    fun `R-137 (b2) the app declines - call 1 continues, nothing for S1, S2 ends as a declined call ends`() = runTest {
        val brtc = inCall1(this)
        promptForCall2()

        brtc.declineStream()
        offer(6, "answer-declined") { streamUnavailable.captured("S2") }
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.declineStream() }
        assertEquals(listOf("available S2", "unavailable S2"), events)
        assertTrue(errors.isEmpty())
        brtc.disconnect()
    }

    @Test
    fun `R-137 (b3) hangupConnection() with call 2's id - as a decline - nothing for S1, S2 ends`() = runTest {
        val brtc = inCall1(this)
        promptForCall2()

        brtc.hangupConnection("call-2", EndpointType.CALL_ID)
        offer(6, "answer-hung-up") { streamUnavailable.captured("S2") }
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.hangupConnection("call-2", EndpointType.CALL_ID) }
        assertEquals(listOf("available S2", "unavailable S2"), events)
        assertTrue(errors.isEmpty())
        brtc.disconnect()
    }

    @Test
    fun `R-137 (b4) hangupConnection() with call 1's id - unavailable S1 once, and the prompt for S2 can still be accepted`() = runTest {
        val brtc = inCall1(this)
        promptForCall2()

        brtc.hangupConnection("call-1", EndpointType.CALL_ID)
        offer(6, "answer-call-1-gone") { streamUnavailable.captured("S1") }
        advanceUntilIdle()
        brtc.acceptStream()
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.hangupConnection("call-1", EndpointType.CALL_ID) }
        assertEquals(listOf("available S2", "unavailable S1"), events)
        coVerify(exactly = 1) { sig.acceptStream() }
        assertTrue(errors.isEmpty())
        brtc.disconnect()
    }

    @Test
    fun `R-137 (b5) hangupConnection() with an id matching neither call - sent as given, then as a decline`() = runTest {
        val brtc = inCall1(this)
        promptForCall2()

        brtc.hangupConnection("", EndpointType.CALL_ID)
        offer(6, "answer-after") { streamUnavailable.captured("S2") }
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.hangupConnection("", EndpointType.CALL_ID) }
        assertEquals(listOf("available S2", "unavailable S2"), events)
        assertTrue(errors.isEmpty())
        brtc.disconnect()
    }

    /** Stated limit: both callbacks are delivered, each once; their order is not guaranteed. */
    @Test
    fun `R-137 (c) S1 taken away and S2 added in one offer - unavailable S1 and available S2, each once, in either order`() = runTest {
        val brtc = inCall1(this)

        offer(5, "answer-both") {
            streamUnavailable.captured("S1")
            delivered("S2", TrackMetadata(from = "+15550002222", autoAccepted = true))
        }
        advanceUntilIdle()

        assertEquals(setOf("unavailable S1", "available S2"), events.toSet())
        assertEquals(2, events.size)
        assertEquals("+15550002222", streams["S2"]?.from)
        coVerify(exactly = 1) { sig.answerSdp("answer-both", "subscribe") }
        assertFalse(events.contains("reconnecting"))
        assertTrue(errors.isEmpty())
        brtc.disconnect()
    }
}
