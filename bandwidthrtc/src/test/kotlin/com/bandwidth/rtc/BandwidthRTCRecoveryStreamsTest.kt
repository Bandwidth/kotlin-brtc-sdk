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
 * Session recovery: the application's remote streams across a recovery, and gateway offers during and after it.
 */
class BandwidthRTCRecoveryStreamsTest : BandwidthRTCSessionRecoveryTestBase() {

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
    // One stateless offer rule: every gateway offer is applied and answered (VAPI-4678)
    // -------------------------------------------------------------------------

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
}
