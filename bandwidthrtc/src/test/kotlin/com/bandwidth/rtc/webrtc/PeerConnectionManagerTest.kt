package com.bandwidth.rtc.webrtc

import android.content.Context
import com.bandwidth.rtc.types.*
import io.mockk.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.webrtc.*

class PeerConnectionManagerTest {

    private lateinit var mockContext: Context
    private lateinit var mockFactory: PeerConnectionFactory
    private lateinit var mockPublishPc: PeerConnection
    private lateinit var mockSubscribePc: PeerConnection
    private lateinit var manager: PeerConnectionManager

    @Before
    fun setUp() {
        mockContext = mockk(relaxed = true)
        mockFactory = mockk(relaxed = true)
        mockPublishPc = mockk(relaxed = true)
        mockSubscribePc = mockk(relaxed = true)

        mockkStatic(PeerConnectionFactory::class)
        // Prevent native factory initialization from running (only needed on first test;
        // after that the companion flag is true and this block is skipped automatically)
        every { PeerConnectionFactory.initialize(any()) } just Runs

        val mockBuilder = mockk<PeerConnectionFactory.Builder>(relaxed = true)
        every { PeerConnectionFactory.builder() } returns mockBuilder
        every { mockBuilder.setAudioDeviceModule(any()) } returns mockBuilder
        every { mockBuilder.createPeerConnectionFactory() } returns mockFactory

        // First createPeerConnection call → publish PC, second → subscribe PC
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), any<PeerConnection.Observer>())
        } returnsMany listOf(mockPublishPc, mockSubscribePc)

        manager = PeerConnectionManager(mockContext, null)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    // -------------------------------------------------------------------------
    // setupPublishingPeerConnection()
    // -------------------------------------------------------------------------

    @Test
    fun `setupPublishingPeerConnection returns the created peer connection`() {
        val pc = manager.setupPublishingPeerConnection()

        assertEquals(mockPublishPc, pc)
        verify { mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), any<PeerConnection.Observer>()) }
    }

    @Test(expected = BandwidthRTCError.ConnectionFailed::class)
    fun `setupPublishingPeerConnection throws ConnectionFailed when factory returns null`() {
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), any<PeerConnection.Observer>())
        } returns null

        manager.setupPublishingPeerConnection()
    }

    // -------------------------------------------------------------------------
    // setupSubscribingPeerConnection()
    // -------------------------------------------------------------------------

    @Test
    fun `setupSubscribingPeerConnection returns the created peer connection`() {
        manager.setupPublishingPeerConnection()
        val pc = manager.setupSubscribingPeerConnection()

        assertEquals(mockSubscribePc, pc)
    }

    @Test(expected = BandwidthRTCError.ConnectionFailed::class)
    fun `setupSubscribingPeerConnection throws ConnectionFailed when factory returns null`() {
        manager.setupPublishingPeerConnection()
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), any<PeerConnection.Observer>())
        } returns null

        manager.setupSubscribingPeerConnection()
    }

    // -------------------------------------------------------------------------
    // waitForPublishIceConnected()
    // -------------------------------------------------------------------------

    @Test
    fun `waitForPublishIceConnected returns immediately when already connected`() = runTest {
        setPublishIceConnected(true)

        // Should complete without looping
        manager.waitForPublishIceConnected()
    }

    /**
     * R-138 (a), the manager's side: a publish() waiting for publish ICE when disconnect() releases
     * the media. cleanup() marks the manager disposed, and the wait's next poll throws PublishFailed
     * instead of waiting out its timeout. Driven on virtual time: one poll interval after cleanup().
     */
    @Test
    fun `R-138 (a) the publish ICE wait throws PublishFailed once the manager is cleaned up`() = runTest {
        manager.setupPublishingPeerConnection()
        var error: Throwable? = null
        val waiting = launch {
            error = runCatching { manager.waitForPublishIceConnected() }.exceptionOrNull()
        }
        runCurrent()
        assertTrue("the wait polls while publish ICE is not connected", waiting.isActive)

        manager.cleanup()
        advanceTimeBy(51)
        runCurrent()

        assertTrue("$error", error is BandwidthRTCError.PublishFailed)
        assertEquals(
            "Publish failed: Peer connection manager was cleaned up while waiting for publish ICE",
            error?.message
        )
    }

    // -------------------------------------------------------------------------
    // answerInitialOffer()
    // -------------------------------------------------------------------------

    @Test(expected = BandwidthRTCError.SdpNegotiationFailed::class)
    fun `answerInitialOffer throws SdpNegotiationFailed when PUBLISH PC not set up`() = runTest {
        manager.answerInitialOffer("offer", PeerConnectionType.PUBLISH)
    }

    @Test(expected = BandwidthRTCError.SdpNegotiationFailed::class)
    fun `answerInitialOffer throws SdpNegotiationFailed when SUBSCRIBE PC not set up`() = runTest {
        manager.answerInitialOffer("offer", PeerConnectionType.SUBSCRIBE)
    }

    @Test
    fun `answerInitialOffer for PUBLISH returns answer SDP`() = runTest {
        manager.setupPublishingPeerConnection()

        val mockAnswer = buildRealSdp("pub-answer-sdp")
        stubSdpAnswerFlow(mockPublishPc, mockAnswer)

        val result = manager.answerInitialOffer("pub-offer", PeerConnectionType.PUBLISH)

        assertEquals("pub-answer-sdp", result)
    }

    @Test
    fun `answerInitialOffer for SUBSCRIBE returns answer SDP`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        val mockAnswer = buildRealSdp("sub-answer-sdp")
        stubSdpAnswerFlow(mockSubscribePc, mockAnswer)

        val result = manager.answerInitialOffer("sub-offer", PeerConnectionType.SUBSCRIBE)

        assertEquals("sub-answer-sdp", result)
    }

    @Test
    fun `answerInitialOffer throws on setRemoteDescription failure`() = runTest {
        manager.setupPublishingPeerConnection()

        every { mockPublishPc.setRemoteDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetFailure("remote desc error")
        }

        try {
            manager.answerInitialOffer("offer", PeerConnectionType.PUBLISH)
            fail("Expected SdpNegotiationFailed")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            assertTrue(e.message!!.contains("remote desc error"))
        }
    }

    @Test
    fun `answerInitialOffer throws on createAnswer failure`() = runTest {
        manager.setupPublishingPeerConnection()

        every { mockPublishPc.setRemoteDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetSuccess()
        }
        every { mockPublishPc.createAnswer(any(), any()) } answers {
            firstArg<SdpObserver>().onCreateFailure("create answer error")
        }

        try {
            manager.answerInitialOffer("offer", PeerConnectionType.PUBLISH)
            fail("Expected SdpNegotiationFailed")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            assertTrue(e.message!!.contains("create answer error"))
        }
    }

    @Test
    fun `answerInitialOffer throws when createAnswer returns null SDP`() = runTest {
        manager.setupPublishingPeerConnection()

        every { mockPublishPc.setRemoteDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetSuccess()
        }
        every { mockPublishPc.createAnswer(any(), any()) } answers {
            firstArg<SdpObserver>().onCreateSuccess(null)
        }

        try {
            manager.answerInitialOffer("offer", PeerConnectionType.PUBLISH)
            fail("Expected SdpNegotiationFailed")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            assertTrue(e.message!!.contains("No SDP answer"))
        }
    }

    @Test
    fun `answerInitialOffer throws on setLocalDescription failure`() = runTest {
        manager.setupPublishingPeerConnection()

        val mockAnswer = buildRealSdp("answer")
        every { mockPublishPc.setRemoteDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetSuccess()
        }
        every { mockPublishPc.createAnswer(any(), any()) } answers {
            firstArg<SdpObserver>().onCreateSuccess(mockAnswer)
        }
        every { mockPublishPc.setLocalDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetFailure("local desc error")
        }

        try {
            manager.answerInitialOffer("offer", PeerConnectionType.PUBLISH)
            fail("Expected SdpNegotiationFailed")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            assertTrue(e.message!!.contains("local desc error"))
        }
    }

    // -------------------------------------------------------------------------
    // addLocalTracks()
    // -------------------------------------------------------------------------

    @Test(expected = BandwidthRTCError.PublishFailed::class)
    fun `addLocalTracks throws PublishFailed when publishing PC not set up`() {
        manager.addLocalTracks(audio = true)
    }

    @Test
    fun `addLocalTracks returns a MediaStream`() {
        manager.setupPublishingPeerConnection()

        val mockStream = mockk<MediaStream>(relaxed = true)
        every { mockFactory.createLocalMediaStream(any()) } returns mockStream

        val result = manager.addLocalTracks(audio = false)

        assertEquals(mockStream, result)
    }

    @Test
    fun `addLocalTracks with audio true creates and adds an audio track`() {
        manager.setupPublishingPeerConnection()

        val mockStream = mockk<MediaStream>(relaxed = true)
        val mockAudioSource = mockk<AudioSource>(relaxed = true)
        val mockAudioTrack = mockk<AudioTrack>(relaxed = true)
        every { mockFactory.createLocalMediaStream(any()) } returns mockStream
        every { mockFactory.createAudioSource(any()) } returns mockAudioSource
        every { mockFactory.createAudioTrack(any(), mockAudioSource) } returns mockAudioTrack

        manager.addLocalTracks(audio = true)

        verify { mockFactory.createAudioSource(any()) }
        verify { mockFactory.createAudioTrack(any(), mockAudioSource) }
        verify { mockStream.addTrack(mockAudioTrack) }
        verify { mockPublishPc.addTrack(mockAudioTrack, any()) }
    }

    @Test
    fun `addLocalTracks with audio false skips audio source and track creation`() {
        manager.setupPublishingPeerConnection()

        val mockStream = mockk<MediaStream>(relaxed = true)
        every { mockFactory.createLocalMediaStream(any()) } returns mockStream

        manager.addLocalTracks(audio = false)

        verify(exactly = 0) { mockFactory.createAudioSource(any()) }
        verify(exactly = 0) { mockFactory.createAudioTrack(any(), any()) }
    }

    // -------------------------------------------------------------------------
    // createPublishOffer()
    // -------------------------------------------------------------------------

    @Test(expected = BandwidthRTCError.PublishFailed::class)
    fun `createPublishOffer throws PublishFailed when publishing PC not set up`() = runTest {
        manager.createPublishOffer()
    }

    @Test
    fun `createPublishOffer returns offer SDP`() = runTest {
        manager.setupPublishingPeerConnection()

        val mockOffer = buildRealSdp("offer-sdp-content")
        every { mockPublishPc.createOffer(any(), any()) } answers {
            firstArg<SdpObserver>().onCreateSuccess(mockOffer)
        }
        every { mockPublishPc.setLocalDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetSuccess()
        }

        val result = manager.createPublishOffer()

        assertEquals("offer-sdp-content", result)
    }

    @Test
    fun `createPublishOffer throws on createOffer failure`() = runTest {
        manager.setupPublishingPeerConnection()

        every { mockPublishPc.createOffer(any(), any()) } answers {
            firstArg<SdpObserver>().onCreateFailure("offer failed")
        }

        try {
            manager.createPublishOffer()
            fail("Expected SdpNegotiationFailed")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            assertTrue(e.message!!.contains("offer failed"))
        }
    }

    @Test
    fun `createPublishOffer throws when createOffer returns null SDP`() = runTest {
        manager.setupPublishingPeerConnection()

        every { mockPublishPc.createOffer(any(), any()) } answers {
            firstArg<SdpObserver>().onCreateSuccess(null)
        }

        try {
            manager.createPublishOffer()
            fail("Expected SdpNegotiationFailed")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            assertTrue(e.message!!.contains("No SDP offer"))
        }
    }

    // -------------------------------------------------------------------------
    // applyPublishAnswer()
    // -------------------------------------------------------------------------

    @Test(expected = BandwidthRTCError.PublishFailed::class)
    fun `applyPublishAnswer throws PublishFailed when publishing PC not set up`() = runTest {
        manager.applyPublishAnswer("answer")
    }

    @Test
    fun `applyPublishAnswer calls setRemoteDescription on publishing PC`() = runTest {
        manager.setupPublishingPeerConnection()

        every { mockPublishPc.setRemoteDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetSuccess()
        }

        manager.applyPublishAnswer("remote-answer")

        verify { mockPublishPc.setRemoteDescription(any(), any()) }
    }

    @Test
    fun `applyPublishAnswer throws on setRemoteDescription failure`() = runTest {
        manager.setupPublishingPeerConnection()

        every { mockPublishPc.setRemoteDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetFailure("apply answer error")
        }

        try {
            manager.applyPublishAnswer("remote-answer")
            fail("Expected SdpNegotiationFailed")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            assertTrue(e.message!!.contains("apply answer error"))
        }
    }

    // -------------------------------------------------------------------------
    // handleSubscribeSdpOffer()
    // -------------------------------------------------------------------------

    @Test(expected = BandwidthRTCError.SdpNegotiationFailed::class)
    fun `handleSubscribeSdpOffer throws when subscribe PC not set up`() = runTest {
        manager.handleSubscribeSdpOffer("offer", sdpRevision = 1, metadata = null)
    }

    @Test
    fun `handleSubscribeSdpOffer returns answer SDP and updates revision`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        val mockAnswer = buildRealSdp("sub-answer")
        stubSdpAnswerFlow(mockSubscribePc, mockAnswer)

        assertEquals(0, manager.subscribeSdpRevision)

        val result = manager.handleSubscribeSdpOffer("offer", sdpRevision = 1, metadata = null)

        assertEquals("sub-answer", result)
        assertEquals(1, manager.subscribeSdpRevision)
    }

    @Test
    fun `handleSubscribeSdpOffer uses incremented revision when sdpRevision is null`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        val mockAnswer = buildRealSdp("sub-answer")
        stubSdpAnswerFlow(mockSubscribePc, mockAnswer)

        manager.handleSubscribeSdpOffer("offer", sdpRevision = null, metadata = null)

        // null revision → subscribeSdpRevision + 1, which is 0 + 1 = 1
        assertEquals(1, manager.subscribeSdpRevision)
    }

    @Test
    fun `handleSubscribeSdpOffer accepts first offer regardless of revision being 0`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        val mockAnswer = buildRealSdp("sub-answer")
        stubSdpAnswerFlow(mockSubscribePc, mockAnswer)

        // Even with a high revision on first call (subscribeSdpRevision == 0), it should be accepted
        val result = manager.handleSubscribeSdpOffer("offer", sdpRevision = 5, metadata = null)
        assertEquals("sub-answer", result)
        assertEquals(5, manager.subscribeSdpRevision)
    }

    /**
     * R-38: an offer whose revision is not higher than the last one applied on that
     * peer connection is dropped, an equal one as well as an older one. A subscribing connection
     * rebuilt by a recovery starts again, so the first offer after a recovery, whose counter may
     * start fresh, is applied whatever its revision.
     */
    @Test
    fun `R-38 an offer whose revision is not newer is dropped, and a rebuilt subscribing connection starts again`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        stubSdpAnswerFlow(mockSubscribePc, buildRealSdp("sub-answer"))
        manager.handleSubscribeSdpOffer("offer1", sdpRevision = 5, metadata = null)

        for (stale in listOf(5L, 3L)) {
            try {
                manager.handleSubscribeSdpOffer("offer-$stale", sdpRevision = stale, metadata = null)
                fail("Expected SdpNegotiationFailed for revision $stale")
            } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
                assertTrue(e.message!!.contains("Stale"))
            }
        }
        assertEquals(5, manager.subscribeSdpRevision)

        // A recovery retires the subscribing connection and builds a new one
        manager.closePeerConnections(retainSubscribing = true)
        assertEquals(0, manager.subscribeSdpRevision)
        val rebuiltSubscribePc = mockk<PeerConnection>(relaxed = true)
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), any<PeerConnection.Observer>())
        } returnsMany listOf(mockPublishPc, rebuiltSubscribePc)
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        stubSdpAnswerFlow(rebuiltSubscribePc, buildRealSdp("sub-answer-2"))

        manager.handleSubscribeSdpOffer("offer-after-recovery", sdpRevision = 2, metadata = null)
        assertEquals(2, manager.subscribeSdpRevision)
    }

    @Test
    fun `handleSubscribeSdpOffer rejects stale offer after first is accepted`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        val mockAnswer = buildRealSdp("sub-answer")
        stubSdpAnswerFlow(mockSubscribePc, mockAnswer)

        // Accept first offer at revision 5
        manager.handleSubscribeSdpOffer("offer1", sdpRevision = 5, metadata = null)
        assertEquals(5, manager.subscribeSdpRevision)

        // Attempt to apply a stale offer (revision <= 5)
        try {
            manager.handleSubscribeSdpOffer("offer2", sdpRevision = 3, metadata = null)
            fail("Expected SdpNegotiationFailed for stale offer")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            assertTrue(e.message!!.contains("Stale"))
        }

        // Revision should remain 5
        assertEquals(5, manager.subscribeSdpRevision)
    }

    @Test
    fun `handleSubscribeSdpOffer rejects offer with same revision as current`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        val mockAnswer = buildRealSdp("sub-answer")
        stubSdpAnswerFlow(mockSubscribePc, mockAnswer)

        manager.handleSubscribeSdpOffer("offer1", sdpRevision = 3, metadata = null)

        try {
            manager.handleSubscribeSdpOffer("offer2", sdpRevision = 3, metadata = null)
            fail("Expected SdpNegotiationFailed")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            // expected
        }
    }

    @Test
    fun `handleSubscribeSdpOffer accepts higher revision after first`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        val mockAnswer = buildRealSdp("sub-answer")
        stubSdpAnswerFlow(mockSubscribePc, mockAnswer)

        manager.handleSubscribeSdpOffer("offer1", sdpRevision = 3, metadata = null)
        manager.handleSubscribeSdpOffer("offer2", sdpRevision = 4, metadata = null)

        assertEquals(4, manager.subscribeSdpRevision)
    }

    // -------------------------------------------------------------------------
    // handlePublishSdpOffer() - gateway-initiated ICE restart on the publishing connection
    // -------------------------------------------------------------------------

    /**
     * R-100 and R-101 at the manager: the order is the recovery's own (BandwidthRTC.runAttempt).
     * The old connections are retired, new ones built and the recoverSession offers answered; the
     * gateway's next offer then arrives before the retired subscribing connection has been closed.
     * It must be applied to the new connection, never the old one. The session-level recovery tests
     * (the BandwidthRTCRecovery*Test classes) mock this manager, so they cannot see which peer it used.
     */
    private fun rebuildAsARecovery(): Pair<PeerConnection, PeerConnection> = run {
        manager.closePeerConnections(retainSubscribing = true)
        val newPublishPc = mockk<PeerConnection>(relaxed = true)
        val newSubscribePc = mockk<PeerConnection>(relaxed = true)
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), any<PeerConnection.Observer>())
        } returnsMany listOf(newPublishPc, newSubscribePc)
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        newPublishPc to newSubscribePc
    }

    @Test
    fun `R-100 a subscribe offer during the recovery's answer is applied to the new subscribing peer, not the retired one`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        stubSdpAnswerFlow(mockPublishPc, buildRealSdp("pub-answer"))
        stubSdpAnswerFlow(mockSubscribePc, buildRealSdp("sub-answer"))
        manager.answerInitialOffer("pub-offer", PeerConnectionType.PUBLISH)
        manager.answerInitialOffer("sub-offer", PeerConnectionType.SUBSCRIBE)
        manager.handleSubscribeSdpOffer("call-1", sdpRevision = 4, metadata = null)

        val (newPublishPc, newSubscribePc) = rebuildAsARecovery()
        stubSdpAnswerFlow(newPublishPc, buildRealSdp("pub-answer-2"))
        stubSdpAnswerFlow(newSubscribePc, buildRealSdp("sub-answer-2"))
        clearMocks(mockSubscribePc, answers = false, recordedCalls = true)
        manager.answerInitialOffer("recover-pub-offer", PeerConnectionType.PUBLISH)
        manager.answerInitialOffer("recover-sub-offer", PeerConnectionType.SUBSCRIBE)

        // The gateway's next offer, before closeRetiredSubscribing(): a call that came in during the outage
        val answer = manager.handleSubscribeSdpOffer("call-2", sdpRevision = 1, metadata = null)

        assertEquals("sub-answer-2", answer)
        val applied = mutableListOf<SessionDescription>()
        verify(exactly = 2) { newSubscribePc.setRemoteDescription(any(), capture(applied)) }
        assertEquals(listOf("recover-sub-offer", "call-2"), applied.map { it.description })
        verify(exactly = 0) { mockSubscribePc.setRemoteDescription(any(), any()) }
        assertEquals(1, manager.subscribeSdpRevision)
    }

    @Test
    fun `R-101 a publish offer during the recovery's answer is applied to the new publishing peer, not the retired one`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        stubSdpAnswerFlow(mockPublishPc, buildRealSdp("pub-answer"))
        stubSdpAnswerFlow(mockSubscribePc, buildRealSdp("sub-answer"))
        manager.answerInitialOffer("pub-offer", PeerConnectionType.PUBLISH)
        manager.answerInitialOffer("sub-offer", PeerConnectionType.SUBSCRIBE)
        manager.handlePublishSdpOffer("pub-again", sdpRevision = 3)

        val (newPublishPc, newSubscribePc) = rebuildAsARecovery()
        stubSdpAnswerFlow(newPublishPc, buildRealSdp("pub-answer-2"))
        stubSdpAnswerFlow(newSubscribePc, buildRealSdp("sub-answer-2"))
        clearMocks(mockPublishPc, answers = false, recordedCalls = true)
        manager.answerInitialOffer("recover-pub-offer", PeerConnectionType.PUBLISH)
        manager.answerInitialOffer("recover-sub-offer", PeerConnectionType.SUBSCRIBE)

        val answer = manager.handlePublishSdpOffer("pub-offer-after-recovery", sdpRevision = 1)

        assertEquals("pub-answer-2", answer)
        val applied = mutableListOf<SessionDescription>()
        verify(exactly = 2) { newPublishPc.setRemoteDescription(any(), capture(applied)) }
        assertEquals(listOf("recover-pub-offer", "pub-offer-after-recovery"), applied.map { it.description })
        verify(exactly = 0) { mockPublishPc.setRemoteDescription(any(), any()) }
        assertEquals(1, manager.publishSdpRevision)
    }

    /**
     * R-26: the caller details a recoverSession answer's subscribe offer carries reach the stream
     * its tracks arrive with, by stream id first, else by track id, each used once.
     */
    @Test
    fun `R-26 an initial subscribe offer's caller details reach its streams, by stream id first, else by track id`() = runTest {
        val observers = mutableListOf<PeerConnection.Observer>()
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), capture(observers))
        } returnsMany listOf(mockPublishPc, mockSubscribePc)
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        stubSdpAnswerFlow(mockSubscribePc, buildRealSdp("sub-answer"))
        val delivered = mutableMapOf<String, TrackMetadata?>()
        manager.onStreamAvailable = { stream, _, metadata -> delivered[stream.id] = metadata }
        fun receiverWith(trackId: String) = mockk<RtpReceiver>(relaxed = true).also { r ->
            val track = mockk<AudioTrack>(relaxed = true)
            every { track.id() } returns trackId
            every { track.kind() } returns MediaStreamTrack.AUDIO_TRACK_KIND
            every { r.track() } returns track
        }
        fun stream(id: String) = mockk<MediaStream>(relaxed = true).also { every { it.id } returns id }

        manager.answerInitialOffer(
            "sub-offer",
            PeerConnectionType.SUBSCRIBE,
            metadata = mapOf("a-audio" to TrackMetadata(from = "+1555000AAAA"), "b-audio" to TrackMetadata(from = "track-entry")),
            streamMetadata = mapOf("b-stream" to TrackMetadata(from = "+1555000BBBB", fromType = "PHONE_NUMBER"))
        )
        observers[1].onAddTrack(receiverWith("a-audio"), arrayOf(stream("a-stream")))
        observers[1].onAddTrack(receiverWith("b-audio"), arrayOf(stream("b-stream")))
        observers[1].onAddTrack(receiverWith("b-audio"), arrayOf(stream("b-stream-again")))

        assertEquals("+1555000AAAA", delivered["a-stream"]?.from)
        assertEquals("the streamMetadata entry wins", "PHONE_NUMBER", delivered["b-stream"]?.fromType)
        assertNull("used once: nothing left under b's track id", delivered["b-stream-again"])
    }

    /**
     * R-110 R-118, a call the gateway moves onto a media section that is already receiving (one
     * call's stream replaced by another's in one offer): WebRTC reports it only through onAddStream,
     * never onAddTrack. It still reaches the SDK, with the caller details the offer carries.
     */
    @Test
    fun `R-110 R-118 a stream reported only by onAddStream on the subscribe connection is delivered with its caller details`() = runTest {
        val observers = mutableListOf<PeerConnection.Observer>()
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), capture(observers))
        } returnsMany listOf(mockPublishPc, mockSubscribePc)
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        stubSdpAnswerFlow(mockSubscribePc, buildRealSdp("sub-answer"))
        val delivered = mutableListOf<kotlin.Pair<String, TrackMetadata?>>()
        manager.onStreamAvailable = { stream, _, metadata -> delivered.add(stream.id to metadata) }

        manager.handleSubscribeSdpOffer(
            "sub-offer",
            sdpRevision = 2,
            metadata = mapOf("t1" to TrackMetadata(from = "+15550002222"))
        )
        // The moved call: the old one is removed, the new one only added as a stream
        observers[1].onRemoveStream(com.bandwidth.rtc.mockMediaStream("call-1", listOf("t1")))
        observers[1].onAddStream(com.bandwidth.rtc.mockMediaStream("call-2", listOf("t1")))

        assertEquals(listOf("call-2" to TrackMetadata(from = "+15550002222")), delivered)
    }

    /**
     * An ordinary new call is reported by both onAddStream and onAddTrack, in either order. Both are
     * delivered (the SDK's stream registry makes the second a duplicate), and the first carries the
     * caller details: they are stored before the offer is applied, and both callbacks run while it
     * is applied.
     */
    @Test
    fun `R-110 a new stream reported by both callbacks carries its caller details on the first, in either order`() = runTest {
        val observers = mutableListOf<PeerConnection.Observer>()
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), capture(observers))
        } returnsMany listOf(mockPublishPc, mockSubscribePc)
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        stubSdpAnswerFlow(mockSubscribePc, buildRealSdp("sub-answer"))
        val delivered = mutableListOf<kotlin.Pair<String, TrackMetadata?>>()
        manager.onStreamAvailable = { stream, _, metadata -> delivered.add(stream.id to metadata) }
        fun receiverWith(trackId: String) = mockk<RtpReceiver>(relaxed = true).also { r ->
            val track = mockk<AudioTrack>(relaxed = true)
            every { track.id() } returns trackId
            every { track.kind() } returns MediaStreamTrack.AUDIO_TRACK_KIND
            every { r.track() } returns track
        }

        manager.handleSubscribeSdpOffer(
            "sub-offer",
            sdpRevision = 2,
            metadata = mapOf("ta" to TrackMetadata(from = "+1555000AAAA"), "tb" to TrackMetadata(from = "+1555000BBBB"))
        )
        // Call a: onAddStream first; call b: onAddTrack first
        observers[1].onAddStream(com.bandwidth.rtc.mockMediaStream("call-a", listOf("ta")))
        observers[1].onAddTrack(receiverWith("ta"), arrayOf(com.bandwidth.rtc.mockMediaStream("call-a", listOf("ta"))))
        observers[1].onAddTrack(receiverWith("tb"), arrayOf(com.bandwidth.rtc.mockMediaStream("call-b", listOf("tb"))))
        observers[1].onAddStream(com.bandwidth.rtc.mockMediaStream("call-b", listOf("tb")))

        assertEquals(
            listOf(
                "call-a" to TrackMetadata(from = "+1555000AAAA"),
                "call-a" to null,
                "call-b" to TrackMetadata(from = "+1555000BBBB"),
                "call-b" to null
            ),
            delivered
        )
    }

    /** The publish connection is unchanged: its streams still come through onAddStream only. */
    @Test
    fun `a stream added on the publish connection is still delivered once, through onAddStream`() = runTest {
        val observers = mutableListOf<PeerConnection.Observer>()
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), capture(observers))
        } returnsMany listOf(mockPublishPc, mockSubscribePc)
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        val delivered = mutableListOf<String>()
        manager.onStreamAvailable = { stream, _, _ -> delivered.add(stream.id) }

        observers[0].onAddStream(com.bandwidth.rtc.mockMediaStream("pub-1", listOf("p1")))

        assertEquals(listOf("pub-1"), delivered)
    }

    @Test(expected = BandwidthRTCError.SdpNegotiationFailed::class)
    fun `handlePublishSdpOffer throws when publish PC not set up`() = runTest {
        manager.handlePublishSdpOffer("offer", sdpRevision = 1)
    }

    @Test
    fun `handlePublishSdpOffer returns answer SDP and updates publishSdpRevision`() = runTest {
        manager.setupPublishingPeerConnection()

        val mockAnswer = buildRealSdp("pub-answer")
        stubSdpAnswerFlow(mockPublishPc, mockAnswer)

        assertEquals(0, manager.publishSdpRevision)

        val result = manager.handlePublishSdpOffer("offer", sdpRevision = 1)

        assertEquals("pub-answer", result)
        assertEquals(1, manager.publishSdpRevision)
    }

    @Test
    fun `handlePublishSdpOffer does not disturb subscribeSdpRevision`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        stubSdpAnswerFlow(mockPublishPc, buildRealSdp("pub-answer"))
        stubSdpAnswerFlow(mockSubscribePc, buildRealSdp("sub-answer"))

        manager.handleSubscribeSdpOffer("sub-offer", sdpRevision = 9, metadata = null)
        manager.handlePublishSdpOffer("pub-offer", sdpRevision = 1)

        assertEquals(9, manager.subscribeSdpRevision)
        assertEquals(1, manager.publishSdpRevision)
    }

    @Test
    fun `handlePublishSdpOffer rejects stale offer after first is accepted`() = runTest {
        manager.setupPublishingPeerConnection()

        val mockAnswer = buildRealSdp("pub-answer")
        stubSdpAnswerFlow(mockPublishPc, mockAnswer)

        manager.handlePublishSdpOffer("offer1", sdpRevision = 5)
        assertEquals(5, manager.publishSdpRevision)

        try {
            manager.handlePublishSdpOffer("offer2", sdpRevision = 3)
            fail("Expected SdpNegotiationFailed for stale offer")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            assertTrue(e.message!!.contains("Stale"))
        }

        assertEquals(5, manager.publishSdpRevision)
    }

    @Test
    fun `handlePublishSdpOffer accepts higher revision after first`() = runTest {
        manager.setupPublishingPeerConnection()

        stubSdpAnswerFlow(mockPublishPc, buildRealSdp("pub-answer"))

        manager.handlePublishSdpOffer("offer1", sdpRevision = 3)
        manager.handlePublishSdpOffer("offer2", sdpRevision = 4)

        assertEquals(4, manager.publishSdpRevision)
    }

    @Test
    fun `cleanup resets publishSdpRevision to zero`() = runTest {
        manager.setupPublishingPeerConnection()

        stubSdpAnswerFlow(mockPublishPc, buildRealSdp("pub-answer"))
        manager.handlePublishSdpOffer("offer", sdpRevision = 7)
        assertEquals(7, manager.publishSdpRevision)

        manager.cleanup()

        assertEquals(0, manager.publishSdpRevision)
    }

    // -------------------------------------------------------------------------
    // removeLocalTracks()
    // -------------------------------------------------------------------------

    @Test
    fun `removeLocalTracks is a no-op when stream ID not found`() {
        manager.setupPublishingPeerConnection()
        manager.removeLocalTracks("nonexistent-stream-id") // should not throw
    }

    /**
     * An unpublished stream's sender goes and its capture stops at once, but its track and source
     * are disposed only in cleanup(): a recovery's republish may have read the track just before the
     * stream was taken out, and would call into a disposed track, a native crash.
     */
    @Test
    fun `removeLocalTracks removes the senders and stops the capture at once, and disposes the track and source only at cleanup`() {
        manager.setupPublishingPeerConnection()

        val mockAudioTrack = mockk<AudioTrack>(relaxed = true)
        val mockAudioSource = mockk<AudioSource>(relaxed = true)
        val mockSender = mockk<RtpSender>(relaxed = true)

        // MediaStream.audioTracks is a public final Java field (not a method), so we use a real
        // MediaStream instance and add tracks directly to the list.
        val streamId = "remove-test-stream"
        val realStream = MediaStream(0L)
        realStream.audioTracks.add(mockAudioTrack)

        every { mockAudioTrack.id() } returns "track-1"
        every { mockSender.track() } returns mockAudioTrack
        every { mockPublishPc.senders } returns listOf(mockSender)

        injectPublishedStream(streamId, realStream)
        injectPublishedAudioSource(streamId, mockAudioSource)

        manager.removeLocalTracks(streamId)

        verify { mockPublishPc.removeTrack(mockSender) }
        verify { mockAudioTrack.setEnabled(false) }
        verify(exactly = 0) { mockAudioTrack.dispose() }
        verify(exactly = 0) { mockAudioSource.dispose() }

        manager.cleanup()
        verify(exactly = 1) { mockAudioTrack.dispose() }
        verify(exactly = 1) { mockAudioSource.dispose() }
    }

    // -------------------------------------------------------------------------
    // sendDtmf()
    // -------------------------------------------------------------------------

    @Test
    fun `sendDtmf is a no-op when publishing PC not set up`() {
        manager.sendDtmf("5") // should not throw
    }

    @Test
    fun `sendDtmf inserts DTMF on audio sender`() {
        manager.setupPublishingPeerConnection()

        val mockTrack = mockk<MediaStreamTrack>(relaxed = true)
        val mockDtmf = mockk<DtmfSender>(relaxed = true)
        val mockSender = mockk<RtpSender>(relaxed = true)
        every { mockTrack.kind() } returns "audio"
        every { mockSender.track() } returns mockTrack
        every { mockSender.dtmf() } returns mockDtmf
        every { mockDtmf.canInsertDtmf() } returns true
        every { mockDtmf.insertDtmf(any(), any(), any()) } returns true
        every { mockPublishPc.senders } returns listOf(mockSender)

        manager.sendDtmf("3")

        verify { mockDtmf.insertDtmf("3", 100, 50) }
    }

    @Test
    fun `sendDtmf passes custom duration and interToneGap`() {
        manager.setupPublishingPeerConnection()

        val mockTrack = mockk<MediaStreamTrack>(relaxed = true)
        val mockDtmf = mockk<DtmfSender>(relaxed = true)
        val mockSender = mockk<RtpSender>(relaxed = true)
        every { mockTrack.kind() } returns "audio"
        every { mockSender.track() } returns mockTrack
        every { mockSender.dtmf() } returns mockDtmf
        every { mockDtmf.canInsertDtmf() } returns true
        every { mockDtmf.insertDtmf(any(), any(), any()) } returns true
        every { mockPublishPc.senders } returns listOf(mockSender)

        manager.sendDtmf("5", duration = 300, interToneGap = 80)

        verify { mockDtmf.insertDtmf("5", 300, 80) }
    }

    @Test
    fun `sendDtmf is a no-op when DTMF sender not ready`() {
        manager.setupPublishingPeerConnection()

        val mockTrack = mockk<MediaStreamTrack>(relaxed = true)
        val mockDtmf = mockk<DtmfSender>(relaxed = true)
        val mockSender = mockk<RtpSender>(relaxed = true)
        every { mockTrack.kind() } returns "audio"
        every { mockSender.track() } returns mockTrack
        every { mockSender.dtmf() } returns mockDtmf
        every { mockDtmf.canInsertDtmf() } returns false
        every { mockPublishPc.senders } returns listOf(mockSender)

        manager.sendDtmf("5")

        verify(exactly = 0) { mockDtmf.insertDtmf(any(), any(), any()) }
    }

    @Test
    fun `sendDtmf is a no-op when no audio sender found`() {
        manager.setupPublishingPeerConnection()

        val mockTrack = mockk<MediaStreamTrack>(relaxed = true)
        val mockSender = mockk<RtpSender>(relaxed = true)
        every { mockTrack.kind() } returns "video"
        every { mockSender.track() } returns mockTrack
        every { mockPublishPc.senders } returns listOf(mockSender)

        manager.sendDtmf("9") // should not throw
    }

    @Test
    fun `sendDtmf fires onDtmfSent once per valid character with the published stream id`() {
        manager.setupPublishingPeerConnection()

        val mockTrack = mockk<AudioTrack>(relaxed = true)
        every { mockTrack.kind() } returns "audio"
        every { mockTrack.id() } returns "track-1"

        val mockDtmf = mockk<DtmfSender>(relaxed = true)
        val mockSender = mockk<RtpSender>(relaxed = true)
        every { mockSender.track() } returns mockTrack
        every { mockSender.dtmf() } returns mockDtmf
        every { mockDtmf.canInsertDtmf() } returns true
        every { mockDtmf.insertDtmf(any(), any(), any()) } returns true
        every { mockPublishPc.senders } returns listOf(mockSender)

        val realStream = MediaStream(0L)
        realStream.audioTracks.add(mockTrack)
        injectPublishedStream("stream-1", realStream)

        val events = mutableListOf<DtmfSentEvent>()
        manager.onDtmfSent = { events.add(it) }

        manager.sendDtmf("1#x2") // 'x' is not a valid DTMF character and should be skipped

        assertEquals(listOf("1", "#", "2"), events.map { it.tone })
        assertTrue(events.all { it.streamId == "stream-1" })
    }

    @Test
    fun `sendDtmf does not fire onDtmfSent when the track has no published stream`() {
        manager.setupPublishingPeerConnection()

        val mockTrack = mockk<MediaStreamTrack>(relaxed = true)
        val mockDtmf = mockk<DtmfSender>(relaxed = true)
        val mockSender = mockk<RtpSender>(relaxed = true)
        every { mockTrack.kind() } returns "audio"
        every { mockSender.track() } returns mockTrack
        every { mockSender.dtmf() } returns mockDtmf
        every { mockDtmf.canInsertDtmf() } returns true
        every { mockDtmf.insertDtmf(any(), any(), any()) } returns true
        every { mockPublishPc.senders } returns listOf(mockSender)

        var fired = false
        manager.onDtmfSent = { fired = true }

        manager.sendDtmf("3")

        assertFalse(fired)
    }

    // -------------------------------------------------------------------------
    // cleanup()
    // -------------------------------------------------------------------------

    @Test
    fun `cleanup closes both peer connections`() {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        manager.cleanup()

        verify { mockPublishPc.close() }
        verify { mockSubscribePc.close() }
    }

    @Test
    fun `cleanup disposes the factory`() {
        manager.cleanup()

        verify { mockFactory.dispose() }
    }

    @Test
    fun `cleanup resets subscribeSdpRevision to zero`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        val mockAnswer = buildRealSdp("answer")
        stubSdpAnswerFlow(mockSubscribePc, mockAnswer)
        manager.handleSubscribeSdpOffer("offer", sdpRevision = 7, metadata = null)
        assertEquals(7, manager.subscribeSdpRevision)

        manager.cleanup()

        assertEquals(0, manager.subscribeSdpRevision)
    }

    @Test
    fun `cleanup disposes published audio tracks and sources`() {
        manager.setupPublishingPeerConnection()

        val mockTrack = mockk<AudioTrack>(relaxed = true)
        val mockSource = mockk<AudioSource>(relaxed = true)
        val realStream = MediaStream(0L)
        realStream.audioTracks.add(mockTrack)
        injectPublishedStream("s1", realStream)
        injectPublishedAudioSource("s1", mockSource)

        manager.cleanup()

        verify { mockTrack.setEnabled(false) }
        verify { mockTrack.dispose() }
        verify { mockSource.dispose() }
    }

    // -------------------------------------------------------------------------
    // getCallStats()
    // -------------------------------------------------------------------------

    @Test
    fun `getCallStats completes immediately when neither PC is set up`() {
        var called = false
        manager.getCallStats(0, 0, 0.0) { called = true }
        assertTrue(called)
    }

    private fun statsReport(vararg stats: Pair<String, Map<String, Any>>): RTCStatsReport {
        // An "id" member becomes the map key; otherwise the index keeps same-type entries distinct.
        val map = stats.withIndex().associate { (index, entry) ->
            val (type, members) = entry
            val stat = mockk<RTCStats>()
            every { stat.type } returns type
            every { stat.members } returns members
            ((members["id"] as? String) ?: "$type-${members["kind"]}-$index") to stat
        }
        val report = mockk<RTCStatsReport>()
        every { report.statsMap } returns map
        return report
    }

    private fun publishSnapshot(report: RTCStatsReport): CallStatsSnapshot {
        manager.setupPublishingPeerConnection()
        every { mockPublishPc.getStats(any<RTCStatsCollectorCallback>()) } answers {
            firstArg<RTCStatsCollectorCallback>().onStatsDelivered(report)
        }
        var snapshot: CallStatsSnapshot? = null
        manager.getCallStats(0, 0, 0.0) { snapshot = it }
        return snapshot!!
    }

    private fun subscribeSnapshot(report: RTCStatsReport): CallStatsSnapshot {
        // The factory hands out the publishing PC first, then the subscribing PC.
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        every { mockPublishPc.getStats(any<RTCStatsCollectorCallback>()) } answers {
            firstArg<RTCStatsCollectorCallback>().onStatsDelivered(statsReport())
        }
        every { mockSubscribePc.getStats(any<RTCStatsCollectorCallback>()) } answers {
            firstArg<RTCStatsCollectorCallback>().onStatsDelivered(report)
        }
        var snapshot: CallStatsSnapshot? = null
        manager.getCallStats(0, 0, 0.0) { snapshot = it }
        return snapshot!!
    }

    @Test
    fun `getCallStats sums inbound audio counters and keeps the highest jitter and audio level`() {
        val snapshot = subscribeSnapshot(
            statsReport(
                "inbound-rtp" to mapOf(
                    "kind" to "audio", "packetsReceived" to 100L, "packetsLost" to 2L, "bytesReceived" to 8000L,
                    "jitter" to 0.01, "audioLevel" to 0.2, "codecId" to "codec-1"
                ),
                "inbound-rtp" to mapOf(
                    "kind" to "audio", "packetsReceived" to 50L, "packetsLost" to 3L, "bytesReceived" to 4000L,
                    "jitter" to 0.03, "audioLevel" to 0.1, "codecId" to "codec-2"
                ),
                "codec" to mapOf("id" to "codec-1", "mimeType" to "audio/opus"),
                "codec" to mapOf("id" to "codec-2", "mimeType" to "audio/PCMU")
            )
        )

        assertEquals(150, snapshot.packetsReceived)
        assertEquals(5, snapshot.packetsLost)
        assertEquals(12000, snapshot.bytesReceived)
        assertEquals(0.03, snapshot.jitter, 0.0)
        assertEquals(0.2, snapshot.audioLevel, 0.0)
        assertEquals("opus", snapshot.codec)
    }

    @Test
    fun `getCallStats sums outbound audio and keeps the highest remote-inbound values`() {
        val snapshot = publishSnapshot(
            statsReport(
                "outbound-rtp" to mapOf("kind" to "audio", "packetsSent" to 10L, "bytesSent" to 800L),
                "outbound-rtp" to mapOf("kind" to "audio", "packetsSent" to 5L, "bytesSent" to 400L),
                "remote-inbound-rtp" to mapOf(
                    "kind" to "audio", "fractionLost" to 0.25, "jitter" to 0.004, "roundTripTime" to 0.08
                ),
                "remote-inbound-rtp" to mapOf(
                    "kind" to "audio", "fractionLost" to 0.1, "jitter" to 0.009, "roundTripTime" to 0.05
                )
            )
        )

        assertEquals(15, snapshot.packetsSent)
        assertEquals(1200, snapshot.bytesSent)
        assertEquals(0.25, snapshot.remoteFractionLost, 0.0)
        assertEquals(0.009, snapshot.remoteJitter, 0.0)
        assertEquals(0.08, snapshot.rtcpRoundTripTime, 0.0)
    }

    @Test
    fun `getCallStats takes roundTripTime from the transport's selected candidate pair`() {
        val snapshot = subscribeSnapshot(
            statsReport(
                "transport" to mapOf("selectedCandidatePairId" to "pair-selected"),
                "candidate-pair" to mapOf(
                    "id" to "pair-other", "state" to "succeeded", "nominated" to true, "currentRoundTripTime" to 0.5
                ),
                "candidate-pair" to mapOf(
                    "id" to "pair-selected", "state" to "succeeded", "nominated" to true, "currentRoundTripTime" to 0.04
                )
            )
        )

        assertEquals(0.04, snapshot.roundTripTime, 0.0)
    }

    @Test
    fun `getCallStats falls back to a nominated succeeded pair when no pair is selected`() {
        val snapshot = subscribeSnapshot(
            statsReport(
                "candidate-pair" to mapOf(
                    "id" to "pair-1", "state" to "succeeded", "nominated" to true, "currentRoundTripTime" to 0.06
                )
            )
        )

        assertEquals(0.06, snapshot.roundTripTime, 0.0)
    }

    @Test
    fun `getCallStats ignores a succeeded candidate pair that is not nominated`() {
        val snapshot = subscribeSnapshot(
            statsReport(
                "candidate-pair" to mapOf(
                    "id" to "pair-1", "state" to "succeeded", "nominated" to false, "currentRoundTripTime" to 0.9
                )
            )
        )

        assertEquals(0.0, snapshot.roundTripTime, 0.0)
    }

    @Test
    fun `getCallStats reads RTCP receiver report from remote-inbound-rtp`() {
        val snapshot = publishSnapshot(
            statsReport(
                "outbound-rtp" to mapOf("kind" to "audio", "packetsSent" to 10L, "bytesSent" to 800L),
                "remote-inbound-rtp" to mapOf(
                    "kind" to "audio", "fractionLost" to 0.25, "jitter" to 0.004, "roundTripTime" to 0.08
                )
            )
        )

        assertEquals(10, snapshot.packetsSent)
        assertEquals(0.25, snapshot.remoteFractionLost, 0.0)
        assertEquals(0.004, snapshot.remoteJitter, 0.0)
        assertEquals(0.08, snapshot.rtcpRoundTripTime, 0.0)
    }

    @Test
    fun `getCallStats leaves RTCP fields at zero when remote-inbound-rtp is absent`() {
        val snapshot = publishSnapshot(
            statsReport("outbound-rtp" to mapOf("kind" to "audio", "packetsSent" to 10L, "bytesSent" to 800L))
        )

        assertEquals(10, snapshot.packetsSent)
        assertEquals(0.0, snapshot.remoteFractionLost, 0.0)
        assertEquals(0.0, snapshot.remoteJitter, 0.0)
        assertEquals(0.0, snapshot.rtcpRoundTripTime, 0.0)
    }

    private fun bothPeersSnapshot(publishReport: RTCStatsReport, subscribeReport: RTCStatsReport): CallStatsSnapshot {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        every { mockPublishPc.getStats(any<RTCStatsCollectorCallback>()) } answers {
            firstArg<RTCStatsCollectorCallback>().onStatsDelivered(publishReport)
        }
        every { mockSubscribePc.getStats(any<RTCStatsCollectorCallback>()) } answers {
            firstArg<RTCStatsCollectorCallback>().onStatsDelivered(subscribeReport)
        }
        var snapshot: CallStatsSnapshot? = null
        manager.getCallStats(0, 0, 0.0) { snapshot = it }
        return snapshot!!
    }

    @Test
    fun `getCallStats keeps per-peer counters separate in both directions`() {
        val snapshot = bothPeersSnapshot(
            publishReport = statsReport(
                "outbound-rtp" to mapOf("kind" to "audio", "packetsSent" to 10L, "bytesSent" to 800L),
                "outbound-rtp" to mapOf("kind" to "audio", "packetsSent" to 5L, "bytesSent" to 400L),
                "inbound-rtp" to mapOf("kind" to "audio", "packetsReceived" to 3L, "bytesReceived" to 240L)
            ),
            subscribeReport = statsReport(
                "inbound-rtp" to mapOf("kind" to "audio", "packetsReceived" to 100L, "bytesReceived" to 8000L),
                "inbound-rtp" to mapOf("kind" to "audio", "packetsReceived" to 50L, "bytesReceived" to 4000L),
                "outbound-rtp" to mapOf("kind" to "audio", "packetsSent" to 7L, "bytesSent" to 560L)
            )
        )

        assertEquals(PeerCallStats(packetsSent = 15, bytesSent = 1200, packetsReceived = 3, bytesReceived = 240), snapshot.publishPeer)
        assertEquals(PeerCallStats(packetsSent = 7, bytesSent = 560, packetsReceived = 150, bytesReceived = 12000), snapshot.subscribePeer)
    }

    @Test
    fun `getCallStats leaves flat fields unchanged when per-peer counters are filled`() {
        val snapshot = bothPeersSnapshot(
            publishReport = statsReport(
                "outbound-rtp" to mapOf("kind" to "audio", "packetsSent" to 15L, "bytesSent" to 1200L),
                "inbound-rtp" to mapOf("kind" to "audio", "packetsReceived" to 3L, "bytesReceived" to 240L)
            ),
            subscribeReport = statsReport(
                "inbound-rtp" to mapOf("kind" to "audio", "packetsReceived" to 150L, "bytesReceived" to 12000L),
                "outbound-rtp" to mapOf("kind" to "audio", "packetsSent" to 7L, "bytesSent" to 560L)
            )
        )

        // The flat fields still read inbound from the subscribe PC and outbound from the publish PC.
        assertEquals(150, snapshot.packetsReceived)
        assertEquals(12000, snapshot.bytesReceived)
        assertEquals(15, snapshot.packetsSent)
        assertEquals(1200, snapshot.bytesSent)
    }

    @Test
    fun `getCallStats ignores non-audio RTP in per-peer counters`() {
        val snapshot = bothPeersSnapshot(
            publishReport = statsReport(
                "outbound-rtp" to mapOf("kind" to "video", "packetsSent" to 99L, "bytesSent" to 9900L),
                "inbound-rtp" to mapOf("kind" to "video", "packetsReceived" to 99L, "bytesReceived" to 9900L)
            ),
            subscribeReport = statsReport(
                "inbound-rtp" to mapOf("kind" to "video", "packetsReceived" to 99L, "bytesReceived" to 9900L),
                "outbound-rtp" to mapOf("kind" to "video", "packetsSent" to 99L, "bytesSent" to 9900L)
            )
        )

        assertEquals(PeerCallStats(), snapshot.publishPeer)
        assertEquals(PeerCallStats(), snapshot.subscribePeer)
    }

    @Test
    fun `getCallStats reports zero per-peer counters for a peer connection that is not set up`() {
        val snapshot = publishSnapshot(
            statsReport("outbound-rtp" to mapOf("kind" to "audio", "packetsSent" to 10L, "bytesSent" to 800L))
        )

        assertEquals(PeerCallStats(packetsSent = 10, bytesSent = 800), snapshot.publishPeer)
        assertEquals(PeerCallStats(), snapshot.subscribePeer)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** Use a real SessionDescription — its `description` field is public final and can't be mocked. */

    // -------------------------------------------------------------------------
    // republishLocalStream()
    // -------------------------------------------------------------------------

    @Test(expected = BandwidthRTCError.PublishFailed::class)
    fun `republishLocalStream throws PublishFailed when publishing PC not set up`() {
        manager.republishLocalStream("stream-1", audio = true)
    }

    @Test
    fun `republishLocalStream re-attaches a still live track`() {
        manager.setupPublishingPeerConnection()

        val liveTrack = mockk<AudioTrack>(relaxed = true)
        every { liveTrack.state() } returns MediaStreamTrack.State.LIVE
        val realStream = MediaStream(0L)
        realStream.audioTracks.add(liveTrack)

        injectPublishedStream("live-stream", realStream)
        injectPublishedAudioTrack("live-stream", liveTrack)

        val result = manager.republishLocalStream("live-stream", audio = true)

        assertEquals(realStream, result)
        verify { mockPublishPc.addTrack(liveTrack, listOf("live-stream")) }
        verify(exactly = 0) { mockFactory.createAudioTrack(any(), any()) }
    }

    @Test
    fun `republishLocalStream re-acquires a track that ended while disconnected`() {
        manager.setupPublishingPeerConnection()

        val endedTrack = mockk<AudioTrack>(relaxed = true)
        every { endedTrack.state() } returns MediaStreamTrack.State.ENDED
        every { endedTrack.id() } returns "ended-track"
        val realStream = MediaStream(0L)
        realStream.audioTracks.add(endedTrack)

        injectPublishedStream("dead-stream", realStream)
        injectPublishedAudioTrack("dead-stream", endedTrack)
        every { mockPublishPc.senders } returns emptyList()

        val freshStream = mockk<MediaStream>(relaxed = true)
        val freshSource = mockk<AudioSource>(relaxed = true)
        val freshTrack = mockk<AudioTrack>(relaxed = true)
        every { mockFactory.createLocalMediaStream(any()) } returns freshStream
        every { mockFactory.createAudioSource(any()) } returns freshSource
        every { mockFactory.createAudioTrack(any(), freshSource) } returns freshTrack

        val result = manager.republishLocalStream("dead-stream", audio = true)

        // A re-attached ended track produces a sender that never sends RTP, so it must be replaced.
        assertEquals(freshStream, result)
        verify { mockPublishPc.addTrack(freshTrack, any()) }
        verify(exactly = 0) { mockPublishPc.addTrack(endedTrack, any()) }
        // The ended track is disposed at the session's end, not while a republish may still read it
        verify(exactly = 0) { endedTrack.dispose() }
        // The fresh stream is a mock without a track list, which cleanup() would walk
        publishedStreamsMap().clear()
        manager.cleanup()
        verify(exactly = 1) { endedTrack.dispose() }
    }

    @Test
    fun `republishLocalStream acquires new tracks when nothing was retained`() {
        manager.setupPublishingPeerConnection()

        val freshStream = mockk<MediaStream>(relaxed = true)
        every { mockFactory.createLocalMediaStream(any()) } returns freshStream

        val result = manager.republishLocalStream("unknown-stream", audio = false)

        assertEquals(freshStream, result)
    }

    // -------------------------------------------------------------------------
    // cleanup() vs. concurrent access
    // -------------------------------------------------------------------------

    @Test
    fun `cleanup disposes native objects only once when called twice`() {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        // disconnect() and a gateway-initiated close can both reach cleanup(); disposing the same
        // native object twice is a JNI double free, not a harmless no-op.
        manager.cleanup()
        manager.cleanup()

        verify(exactly = 1) { mockPublishPc.dispose() }
        verify(exactly = 1) { mockSubscribePc.dispose() }
        verify(exactly = 1) { mockFactory.dispose() }
    }

    @Test
    fun `application entry points stop touching peer connections after cleanup`() {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        manager.cleanup()

        // An application polling stats or sending DTMF does not know the session just died, so
        // these must degrade to no-ops rather than dereference freed peer connections.
        var snapshot: CallStatsSnapshot? = null
        manager.getCallStats(0, 0, 0.0) { snapshot = it }
        manager.sendDtmf("5")
        manager.removeLocalTracks("any-stream")

        assertNotNull(snapshot)
        verify(exactly = 0) { mockPublishPc.getStats(any()) }
        verify(exactly = 0) { mockSubscribePc.getStats(any()) }
    }

    @Test
    fun `cleanup waits for an in-flight native call before disposing`() {
        manager.setupPublishingPeerConnection()

        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val inFlight = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)

        val mockTrack = mockk<MediaStreamTrack>(relaxed = true)
        val mockDtmf = mockk<DtmfSender>(relaxed = true)
        val mockSender = mockk<RtpSender>(relaxed = true)
        every { mockTrack.kind() } returns "audio"
        every { mockSender.track() } returns mockTrack
        every { mockSender.dtmf() } returns mockDtmf
        every { mockDtmf.canInsertDtmf() } returns true
        every { mockPublishPc.senders } returns listOf(mockSender)
        every { mockDtmf.insertDtmf(any(), any(), any()) } answers {
            order.add("dtmf-start")
            inFlight.countDown()
            release.await()
            order.add("dtmf-end")
            true
        }
        every { mockFactory.dispose() } answers { order.add("dispose") }

        val dtmfThread = Thread { manager.sendDtmf("7") }.apply { start() }
        inFlight.await()
        val cleanupThread = Thread { manager.cleanup() }.apply { start() }

        // cleanup() must still be blocked draining: an undrained one would be finished by now,
        // microseconds after it started. The 2s drain timeout leaves ample room for this wait.
        cleanupThread.join(300)
        assertTrue("cleanup() disposed while a native call was in flight", cleanupThread.isAlive)

        release.countDown()
        dtmfThread.join()
        cleanupThread.join()

        // Disposing the factory out from under a call that is already inside WebRTC is the crash
        // this guard exists to prevent, so the ordering is the whole point.
        assertEquals(listOf("dtmf-start", "dtmf-end", "dispose"), order.toList())
    }

    @Test
    fun `subscribe negotiation stops short when cleanup lands mid-suspension`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        val observer = slot<SdpObserver>()
        every { mockSubscribePc.setRemoteDescription(capture(observer), any()) } just Runs
        // Resumes immediately so the negotiation terminates either way: if the guard ever
        // regresses, this test has to fail rather than hang on a suspension that never resumes
        // (a non-cancellable one cannot be unstuck, in a test or in production).
        every { mockSubscribePc.createAnswer(any(), any()) } answers {
            firstArg<SdpObserver>().onCreateFailure("createAnswer should not have been reached")
        }

        var error: Throwable? = null
        val job = launch {
            error = runCatching {
                manager.handleSubscribeSdpOffer("offer", sdpRevision = 1, metadata = null)
            }.exceptionOrNull()
        }
        runCurrent()

        // The "sdpOffer" signaling handler launches an untracked coroutine, so a gateway close can
        // dispose the subscribing PC while a renegotiation sits here, suspended on WebRTC's
        // callback - the entry check passed long before disposal happened.
        manager.cleanup()
        observer.captured.onSetSuccess()
        job.join()

        verify(exactly = 0) { mockSubscribePc.createAnswer(any(), any()) }
        assertTrue("expected SdpNegotiationFailed, got $error", error is BandwidthRTCError.SdpNegotiationFailed)
    }

    @Test(expected = BandwidthRTCError.PublishFailed::class)
    fun `createPublishOffer fails fast after cleanup`() = runTest {
        manager.setupPublishingPeerConnection()
        manager.cleanup()

        manager.createPublishOffer()
    }

    /**
     * VAPI-4677. The gateway puts a second call on the media section the first call used, and keys
     * that offer's trackMetadata by the new call track's own id. The receiving
     * peer keeps the receiver and its track on a reused media section, so onAddTrack reports the
     * first call's track id with the second call's stream. The offer's a=msid names the new track,
     * which is how the caller details can be found. Today they are looked up by the receiver's
     * track id only, so the second call is announced with none.
     */
    @Test
    fun `R-39 VAPI-4677 a second call on the first call's reused receiver gets the caller details its offer carries`() = runTest {
        val observers = mutableListOf<PeerConnection.Observer>()
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), capture(observers))
        } returnsMany listOf(mockPublishPc, mockSubscribePc)
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        val subscribeObserver = observers[1]
        stubSdpAnswerFlow(mockSubscribePc, buildRealSdp("sub-answer"))
        val delivered = mutableListOf<kotlin.Pair<String, TrackMetadata?>>()
        manager.onStreamAvailable = { stream, _, metadata -> delivered.add(stream.id to metadata) }

        // The one receiver the subscribing peer has: its track keeps the first call's id
        val receiverTrack = mockk<AudioTrack>(relaxed = true)
        every { receiverTrack.id() } returns "ep-1-call-a-t1-audio"
        every { receiverTrack.kind() } returns MediaStreamTrack.AUDIO_TRACK_KIND
        val receiver = mockk<RtpReceiver>(relaxed = true)
        every { receiver.track() } returns receiverTrack

        // Call 1
        manager.handleSubscribeSdpOffer(
            offerFor("call-a-stream", "ep-1-call-a-t1-audio"),
            sdpRevision = 1,
            metadata = mapOf("ep-1-call-a-t1-audio" to TrackMetadata(from = "+15550001111", autoAccepted = false))
        )
        subscribeObserver.onAddTrack(receiver, arrayOf(remoteStream("call-a-stream")))

        // Call 2 on the same media section: a new stream and track in the offer, the same receiver
        manager.handleSubscribeSdpOffer(
            offerFor("call-b-stream", "ep-1-call-b-t2-audio"),
            sdpRevision = 2,
            metadata = mapOf("ep-1-call-b-t2-audio" to TrackMetadata(from = "+15550002222", autoAccepted = false))
        )
        subscribeObserver.onAddTrack(receiver, arrayOf(remoteStream("call-b-stream")))

        assertEquals(listOf("call-a-stream", "call-b-stream"), delivered.map { it.first })
        assertEquals("+15550001111", delivered[0].second?.from)
        val second = delivered[1].second
        assertNotNull("the second call's caller details", second)
        assertEquals("+15550002222", second?.from)
        assertEquals(false, second?.autoAccepted)
    }


    /**
     * R-112: newer gateways also list a call's details in the offer's
     * `streamMetadata`, keyed by the stream id. Listed only there, keyed by nothing the offer's
     * msid or the receiver names, the details are found.
     */
    @Test
    fun `R-112 VAPI-4677 caller details listed only in streamMetadata are found`() = runTest {
        val (observer, receiver) = subscribeWithReusedReceiver("ep-1-call-a-t1-audio")
        val delivered = mutableListOf<kotlin.Pair<String, TrackMetadata?>>()
        manager.onStreamAvailable = { stream, _, metadata -> delivered.add(stream.id to metadata) }

        manager.handleSubscribeSdpOffer(
            offerFor("call-b-stream", "ep-1-call-b-t2-audio"),
            sdpRevision = 2,
            metadata = null,
            streamMetadata = mapOf("call-b-stream" to TrackMetadata(from = "+15550002222", autoAccepted = true))
        )
        observer.onAddTrack(receiver, arrayOf(remoteStream("call-b-stream")))

        assertEquals("+15550002222", delivered.single().second?.from)
        assertEquals(true, delivered.single().second?.autoAccepted)
    }

    /**
     * R-112: with the details both in `trackMetadata` (by track id, as today) and in
     * `streamMetadata` (by stream id), the call gets them once, the stream-id entry first, and
     * nothing is left behind for a later call that brings no details of its own.
     */
    @Test
    fun `R-112 VAPI-4677 caller details in both trackMetadata and streamMetadata are used once and not given to a later call`() = runTest {
        val (observer, receiver) = subscribeWithReusedReceiver("ep-1-call-a-t1-audio")
        val delivered = mutableListOf<kotlin.Pair<String, TrackMetadata?>>()
        manager.onStreamAvailable = { stream, _, metadata -> delivered.add(stream.id to metadata) }

        manager.handleSubscribeSdpOffer(
            offerFor("call-a-stream", "ep-1-call-a-t1-audio"),
            sdpRevision = 1,
            metadata = mapOf("ep-1-call-a-t1-audio" to TrackMetadata(from = "+15550001111", autoAccepted = false)),
            streamMetadata = mapOf("call-a-stream" to TrackMetadata(from = "+15550001111", fromType = "PHONE_NUMBER", autoAccepted = false))
        )
        observer.onAddTrack(receiver, arrayOf(remoteStream("call-a-stream")))
        manager.handleSubscribeSdpOffer(offerFor("call-c-stream", "ep-1-call-c-t3-audio"), sdpRevision = 3, metadata = null)
        observer.onAddTrack(receiver, arrayOf(remoteStream("call-c-stream")))

        assertEquals(listOf("call-a-stream", "call-c-stream"), delivered.map { it.first })
        assertEquals("the streamMetadata entry", "PHONE_NUMBER", delivered[0].second?.fromType)
        assertNull("a later call with no details of its own", delivered[1].second)
    }

    /**
     * R-99: two calls offered at once, each on a media section whose receiver the SDK already has,
     * so neither receiver's track id is a key of the offer's trackMetadata. Each call gets its own
     * details, none missing and none swapped.
     */
    @Test
    fun `R-99 VAPI-4677 two calls offered at once on reused receivers each get their own caller details`() = runTest {
        val (observer, receiverA) = subscribeWithReusedReceiver("ep-1-old-t1-audio")
        val oldTrackB = mockk<AudioTrack>(relaxed = true)
        every { oldTrackB.id() } returns "ep-1-old-t2-audio"
        every { oldTrackB.kind() } returns MediaStreamTrack.AUDIO_TRACK_KIND
        val receiverB = mockk<RtpReceiver>(relaxed = true)
        every { receiverB.track() } returns oldTrackB
        val delivered = mutableMapOf<String, TrackMetadata?>()
        manager.onStreamAvailable = { stream, _, metadata -> delivered[stream.id] = metadata }
        val offer = listOf(
            "v=0", "o=- 1 2 IN IP4 127.0.0.1", "s=-", "t=0 0", "a=group:BUNDLE 0 1",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111", "c=IN IP4 0.0.0.0", "a=mid:0", "a=sendonly",
            "a=msid:call-c-stream ep-1-call-c-t3-audio", "a=rtpmap:111 opus/48000/2",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111", "c=IN IP4 0.0.0.0", "a=mid:1", "a=sendonly",
            "a=msid:call-d-stream ep-1-call-d-t4-audio", "a=rtpmap:111 opus/48000/2", ""
        ).joinToString("\r\n")

        manager.handleSubscribeSdpOffer(
            offer,
            sdpRevision = 4,
            metadata = mapOf(
                "ep-1-call-c-t3-audio" to TrackMetadata(from = "+15550003333", fromType = "PHONE_NUMBER", autoAccepted = true, tags = "c"),
                "ep-1-call-d-t4-audio" to TrackMetadata(from = "ep-4", fromType = "ENDPOINT", autoAccepted = false, tags = "d")
            )
        )
        // In the reverse order of the offer's sections, so a positional match would swap them
        observer.onAddTrack(receiverB, arrayOf(remoteStream("call-d-stream")))
        observer.onAddTrack(receiverA, arrayOf(remoteStream("call-c-stream")))

        assertEquals(TrackMetadata(from = "+15550003333", fromType = "PHONE_NUMBER", autoAccepted = true, tags = "c"), delivered["call-c-stream"])
        assertEquals(TrackMetadata(from = "ep-4", fromType = "ENDPOINT", autoAccepted = false, tags = "d"), delivered["call-d-stream"])
    }

    /**
     * The first subscribe offer (a setup's or a recovery's, applied by answerInitialOffer) finds a
     * call's caller details through its own `a=msid` lines, as every later offer does: the details
     * are keyed by the track id the offer names, and the receiver reports another one.
     */
    @Test
    fun `the first subscribe offer finds caller details through its own msid like later offers`() = runTest {
        val (observer, receiver) = subscribeWithReusedReceiver("ep-1-call-a-t1-audio")
        val delivered = mutableListOf<kotlin.Pair<String, TrackMetadata?>>()
        manager.onStreamAvailable = { stream, _, metadata -> delivered.add(stream.id to metadata) }
        every { mockSubscribePc.setRemoteDescription(any(), any()) } answers {
            observer.onAddTrack(receiver, arrayOf(remoteStream("call-b-stream")))
            firstArg<SdpObserver>().onSetSuccess()
        }

        manager.answerInitialOffer(
            offerFor("call-b-stream", "ep-1-call-b-t2-audio"),
            PeerConnectionType.SUBSCRIBE,
            mapOf("ep-1-call-b-t2-audio" to TrackMetadata(from = "+15550002222", autoAccepted = true)),
            null
        )

        assertEquals("call-b-stream", delivered.single().first)
        assertEquals("+15550002222", delivered.single().second?.from)
    }

    /** Sets up both peers with the subscribing peer's one receiver holding [receiverTrackId]. */
    private fun subscribeWithReusedReceiver(receiverTrackId: String): kotlin.Pair<PeerConnection.Observer, RtpReceiver> {
        val observers = mutableListOf<PeerConnection.Observer>()
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), capture(observers))
        } returnsMany listOf(mockPublishPc, mockSubscribePc)
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        stubSdpAnswerFlow(mockSubscribePc, buildRealSdp("sub-answer"))
        val receiverTrack = mockk<AudioTrack>(relaxed = true)
        every { receiverTrack.id() } returns receiverTrackId
        every { receiverTrack.kind() } returns MediaStreamTrack.AUDIO_TRACK_KIND
        val receiver = mockk<RtpReceiver>(relaxed = true)
        every { receiver.track() } returns receiverTrack
        return observers[1] to receiver
    }
    /** A subscribe offer with one audio media section sending [trackId] in stream [streamId]. */
    private fun offerFor(streamId: String, trackId: String): String = listOf(
        "v=0",
        "o=- 1 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "a=group:BUNDLE 0",
        "m=audio 9 UDP/TLS/RTP/SAVPF 111",
        "c=IN IP4 0.0.0.0",
        "a=mid:0",
        "a=sendonly",
        "a=msid:$streamId $trackId",
        "a=rtpmap:111 opus/48000/2",
        ""
    ).joinToString("\r\n")

    private fun remoteStream(id: String): MediaStream = mockk<MediaStream>(relaxed = true).also {
        every { it.id } returns id
    }

    private fun buildRealSdp(description: String): SessionDescription =
        SessionDescription(SessionDescription.Type.ANSWER, description)

    // -------------------------------------------------------------------------
    // Media objects closed at a lost connection, and data channel observers
    // -------------------------------------------------------------------------

    /**
     * A data channel's observer is unregistered before the channel is closed and disposed. Closing
     * makes WebRTC report a state change on its own thread; an observer still registered then reads
     * a channel that another thread is disposing, which crashes the app on a device.
     */
    @Test
    fun `a data channel's observer is unregistered before the channel is closed or disposed, at a lost connection and at cleanup`() {
        val observers = mutableListOf<PeerConnection.Observer>()
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), capture(observers))
        } returnsMany listOf(mockPublishPc, mockSubscribePc)
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()
        val heartbeat = dataChannel("__heartbeat__")
        val diagnostics = dataChannel("__diagnostics__")
        observers[0].onDataChannel(heartbeat)
        observers[1].onDataChannel(diagnostics)

        manager.closePeerConnections(retainSubscribing = true)

        for (dc in listOf(heartbeat, diagnostics)) {
            verifyOrder {
                dc.unregisterObserver()
                dc.close()
            }
            verify(exactly = 0) { dc.dispose() }
        }
        manager.cleanup()
        for (dc in listOf(heartbeat, diagnostics)) {
            verify(exactly = 1) { dc.dispose() }
        }
    }

    /**
     * B2: the peer connections closed at a lost connection, and the retired subscribing one once the
     * recovery replaces it, are closed at once and disposed only in cleanup(), once every call that
     * took one has left: a publish() that read the publishing connection just before the loss then
     * meets a closed connection, which throws, instead of a disposed one, which crashes the app.
     */
    @Test
    fun `peer connections closed at a lost connection are disposed only at cleanup`() {
        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        manager.closePeerConnections(retainSubscribing = true)
        verify(exactly = 1) { mockPublishPc.close() }
        verify(exactly = 0) { mockPublishPc.dispose() }
        manager.closeRetiredSubscribing()
        verify(exactly = 1) { mockSubscribePc.close() }
        verify(exactly = 0) { mockSubscribePc.dispose() }

        manager.cleanup()
        verify(exactly = 1) { mockPublishPc.dispose() }
        verify(exactly = 1) { mockSubscribePc.dispose() }
    }

    /**
     * B2: a publish() whose publishing connection was closed after it read it (a loss at that
     * moment) fails with PublishFailed, and nothing of the stream is kept.
     */
    @Test
    fun `a publish onto a connection closed after it was read fails with PublishFailed and keeps nothing`() {
        manager.setupPublishingPeerConnection()
        val source = mockk<AudioSource>(relaxed = true)
        val stream = mockk<MediaStream>(relaxed = true)
        every { mockFactory.createAudioSource(any()) } returns source
        every { mockFactory.createLocalMediaStream(any()) } returns stream
        every { mockPublishPc.addTrack(any(), any()) } throws IllegalStateException("C++ addTrack failed.")

        val result = runCatching { manager.addLocalTracks(audio = true) }

        assertTrue("${result.exceptionOrNull()}", result.exceptionOrNull() is BandwidthRTCError.PublishFailed)
        verify(exactly = 1) { source.dispose() }
        verify(exactly = 1) { stream.dispose() }
        manager.cleanup()
        verify(exactly = 1) { source.dispose() }
    }

    private fun dataChannel(label: String): DataChannel = mockk(relaxed = true) {
        every { label() } returns label
    }

    /** Stubs setRemoteDescription → onSetSuccess, createAnswer → onCreateSuccess(sdp), setLocalDescription → onSetSuccess. */
    private fun stubSdpAnswerFlow(pc: PeerConnection, answerSdp: SessionDescription) {
        every { pc.setRemoteDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetSuccess()
        }
        every { pc.createAnswer(any(), any()) } answers {
            firstArg<SdpObserver>().onCreateSuccess(answerSdp)
        }
        every { pc.setLocalDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetSuccess()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun injectPublishedStream(streamId: String, stream: MediaStream) {
        val field = PeerConnectionManager::class.java.getDeclaredField("publishedStreams")
        field.isAccessible = true
        (field.get(manager) as java.util.concurrent.ConcurrentHashMap<String, MediaStream>)[streamId] = stream
    }

    @Suppress("UNCHECKED_CAST")
    private fun publishedStreamsMap(): java.util.concurrent.ConcurrentHashMap<String, MediaStream> {
        val field = PeerConnectionManager::class.java.getDeclaredField("publishedStreams")
        field.isAccessible = true
        return field.get(manager) as java.util.concurrent.ConcurrentHashMap<String, MediaStream>
    }

    @Suppress("UNCHECKED_CAST")
    private fun injectPublishedAudioSource(streamId: String, source: AudioSource) {
        val field = PeerConnectionManager::class.java.getDeclaredField("publishedAudioSources")
        field.isAccessible = true
        (field.get(manager) as java.util.concurrent.ConcurrentHashMap<String, AudioSource>)[streamId] = source
    }

    @Suppress("UNCHECKED_CAST")
    private fun injectPublishedAudioTrack(streamId: String, track: AudioTrack) {
        val field = PeerConnectionManager::class.java.getDeclaredField("publishedAudioTracks")
        field.isAccessible = true
        (field.get(manager) as java.util.concurrent.ConcurrentHashMap<String, AudioTrack>)[streamId] = track
    }

    private fun setPublishIceConnected(value: Boolean) {
        val field = PeerConnectionManager::class.java.getDeclaredField("publishIceConnected")
        field.isAccessible = true
        field.set(manager, value)
    }
}
