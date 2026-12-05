package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.SdpOffer
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.*
import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import io.mockk.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.webrtc.MediaStream

/**
 * VAPI-4678: one stateless offer rule, as the JavaScript SDK has.
 * Every gateway offer is applied and answered, and every stream that is new to the SDK is shown.
 * Nothing is remembered about hang-ups, and nothing gates on the session-wide hasActiveCall, which
 * keeps the values it has always had. After a hang-up the gateway sends an offer that removes the
 * ended call's track, and it sends no further subscribe offer while one is unanswered, so an offer
 * the SDK drops stalls every later one.
 *
 * Here the peer connection manager is a mock: a test says which streams applying an offer delivers,
 * as the real one reports them from onAddTrack. An offer that still carries a stream the app holds,
 * with its track unchanged, adds no track, so nothing is delivered for it.
 *
 * Scenario rows R-110 (cases a, b, c), R-118 and R-103; the Swift SDK tests the same rows.
 */
class BandwidthRTCInboundAfterHangupTest {
    private lateinit var context: Context
    private lateinit var sig: SignalingClientInterface
    private lateinit var pcm: PeerConnectionManagerInterface
    private val handlers = mutableMapOf<String, (String) -> Unit>()
    private val streamAvailable = slot<(MediaStream, List<MediaType>, TrackMetadata?) -> Unit>()
    private val streamUnavailable = slot<(String) -> Unit>()
    private val available = mutableListOf<String>()
    private val unavailable = mutableListOf<String>()
    private val fromOf = mutableMapOf<String, String?>()
    private val errors = mutableListOf<Throwable>()

    @Before
    fun setUp() {
        context = mockk(relaxed = true)
        sig = mockk(relaxed = true)
        pcm = mockk(relaxed = true)
        // Stream objects are containers the SDK makes per stream id (RemoteStreamRegistry)
        pcm.stubStreamContainers()
        // connect() completes at the gateway's first ready (R-136): the mocked gateway sends it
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

    private suspend fun connected(scope: TestScope): BandwidthRTC {
        val brtc = BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = scope)
        brtc.callStatsTraceIntervalMs = 0
        brtc.inCallStatsTraceIntervalMs = 0
        brtc.onStreamAvailable = {
            available.add(it.streamId)
            fromOf[it.streamId] = it.from
        }
        brtc.onStreamUnavailable = { unavailable.add(it) }
        brtc.onError = { errors.add(it) }
        brtc.connect(RtcAuthParams(endpointToken = "t"))
        return brtc
    }

    /** A native stream as WebRTC reports it: [id], with one audio track. */
    private fun stream(id: String): MediaStream = mockMediaStream(id, listOf("track-$id"))

    /** The subscribing peer connection delivers [id], as applying an offer that adds its track does. */
    private fun delivered(id: String, from: String? = null) {
        streamAvailable.captured(stream(id), listOf(MediaType.AUDIO), from?.let { TrackMetadata(from = it) })
    }

    /** A subscribe offer from the gateway; applying it delivers [streams], answered with [answer]. */
    private fun offer(revision: Int, answer: String, vararg streams: kotlin.Pair<String, String?>) {
        coEvery { pcm.handleSubscribeSdpOffer(any(), revision.toLong(), any(), any()) } answers {
            for ((id, from) in streams) {
                delivered(id, from)
            }
            answer
        }
        handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 rev $revision","sdpRevision":$revision}""")
    }

    @Test
    fun `R-110 (a) after hangupConnection() and streamUnavailable for call 1, an offer for call 2 is applied, answered and shown with its details`() = runTest {
        val brtc = connected(this)
        delivered("call-1", "+15550001111")

        brtc.hangupConnection("call-1", EndpointType.CALL_ID)
        // The gateway's re-offer without call 1
        streamUnavailable.captured("call-1")
        assertFalse("hasActiveCall keeps its value after a hang-up, and gates nothing", brtc.hasActiveCall)
        offer(5, "answer-call-2", "call-2" to "+15550002222")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer-call-2", "subscribe") }
        assertEquals(listOf("call-1", "call-2"), available)
        assertEquals("+15550002222", fromOf["call-2"])
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `R-110 (b) an offer that still carries call 1 before its streamUnavailable is answered, call 1 is not shown again (WebRTC fires no onAddTrack for an unchanged track) and call 2 is`() = runTest {
        val brtc = connected(this)
        delivered("call-1")

        brtc.hangupConnection("call-1", EndpointType.CALL_ID)
        // Sent before the gateway saw the hang-up: it carries call 1 alone, whose track is unchanged
        offer(5, "answer-a")
        advanceUntilIdle()
        // It carries call 1 and a new call
        offer(6, "answer-b", "call-2" to "+15550002222")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer-a", "subscribe") }
        coVerify(exactly = 1) { sig.answerSdp("answer-b", "subscribe") }
        assertEquals("no second streamAvailable for call 1; call 2 is shown", listOf("call-1", "call-2"), available)
        assertEquals("+15550002222", fromOf["call-2"])
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `R-110 (c) after streamUnavailable for call 1, the id call 1 offered again is shown`() = runTest {
        val brtc = connected(this)
        delivered("call-1")

        brtc.hangupConnection("call-1", EndpointType.CALL_ID)
        streamUnavailable.captured("call-1")
        offer(5, "answer", "call-1" to "+15550003333")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer", "subscribe") }
        assertEquals(listOf("call-1"), unavailable)
        assertEquals("the id is new to the SDK again", listOf("call-1", "call-1"), available)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `R-118 a hangupConnection() while holding no call changes nothing, and a stream offered afterwards is another call, shown with its details`() = runTest {
        val brtc = connected(this)
        brtc.requestOutboundConnection("+15550004444", EndpointType.PHONE_NUMBER)

        brtc.hangupConnection("+15550004444", EndpointType.PHONE_NUMBER)
        assertEquals("the hang-up shows the app nothing", emptyList<String>(), available + unavailable)
        offer(5, "answer", "call-1" to "+15550004444")
        advanceUntilIdle()

        coVerify(exactly = 1) { sig.answerSdp("answer", "subscribe") }
        assertEquals(listOf("call-1"), available)
        assertEquals("+15550004444", fromOf["call-1"])
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `R-118 a stream offered while that hangupConnection() is in flight is another call, shown with its details`() = runTest {
        val brtc = connected(this)
        brtc.requestOutboundConnection("+15550004444", EndpointType.PHONE_NUMBER)
        coEvery { pcm.handleSubscribeSdpOffer(any(), 5L, any(), any()) } answers {
            delivered("call-1", "+15550004444")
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
        assertEquals("not suppressed, ended or delayed by the hang-up", listOf("call-1"), available)
        assertEquals(emptyList<String>(), unavailable)
        assertEquals("+15550004444", fromOf["call-1"])
    }

    /**
     * R-103: a call waiting for the device is offered at once, in an sdpOffer that arrives while the
     * SDK is still finishing its first setup (the setMediaPreferences answers sent, connect() not yet
     * returned). It is applied to this session's subscribing peer connection, answered, and shown
     * with its details. The subscribe answerSdp yields after the offer arrives, so the offer is
     * handled inside that window, as it can be on a device.
     */
    @Test
    fun `R-103 an sdpOffer that arrives during the first setup is applied, answered and shown with its details`() = runTest {
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult(
            publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer"),
            subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer")
        )
        coEvery { pcm.handleSubscribeSdpOffer(any(), 2L, any(), any()) } answers {
            delivered("call-1", "+15550005555")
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

        val brtc = connected(this)
        advanceUntilIdle()

        assertTrue(brtc.isConnected)
        coVerify(exactly = 1) { pcm.handleSubscribeSdpOffer(any(), 2L, any(), any()) }
        coVerify(exactly = 1) { sig.answerSdp("answer-call-1", "subscribe") }
        assertEquals(listOf("call-1"), available)
        assertEquals("+15550005555", fromOf["call-1"])
    }
}
