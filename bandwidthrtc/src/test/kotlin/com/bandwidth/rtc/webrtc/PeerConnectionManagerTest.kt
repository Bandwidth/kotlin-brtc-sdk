package com.bandwidth.rtc.webrtc

import android.content.Context
import com.bandwidth.rtc.types.*
import io.mockk.*
import kotlinx.coroutines.launch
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
        val configSlot = slot<PeerConnection.RTCConfiguration>()
        every {
            mockFactory.createPeerConnection(capture(configSlot), any<PeerConnection.Observer>())
        } returns mockPublishPc

        val pc = manager.setupPublishingPeerConnection()

        assertEquals(mockPublishPc, pc)
        assertTrue("enableImplicitRollback should be enabled unconditionally", configSlot.captured.enableImplicitRollback)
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

    @Test
    fun `publish ICE state resets publishIceConnected on DISCONNECTED, fails fast on FAILED and CLOSED, and notifies callback`() = runTest {
        val observerSlot = slot<PeerConnection.Observer>()
        every {
            mockFactory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), capture(observerSlot))
        } returns mockPublishPc

        val observedStates = mutableListOf<PeerConnection.IceConnectionState>()
        manager.onPublishingIceConnectionStateChange = { observedStates.add(it) }
        manager.setupPublishingPeerConnection()

        observerSlot.captured.onIceConnectionChange(PeerConnection.IceConnectionState.CONNECTED)
        manager.waitForPublishIceConnected() // returns immediately

        observerSlot.captured.onIceConnectionChange(PeerConnection.IceConnectionState.DISCONNECTED)
        observerSlot.captured.onIceConnectionChange(PeerConnection.IceConnectionState.FAILED)

        val failedErr = runCatching { manager.waitForPublishIceConnected() }.exceptionOrNull()
        assertTrue("Expected PublishFailed on FAILED, got $failedErr", failedErr is BandwidthRTCError.PublishFailed)

        // Recovering clears failed flag
        observerSlot.captured.onIceConnectionChange(PeerConnection.IceConnectionState.COMPLETED)
        manager.waitForPublishIceConnected()

        observerSlot.captured.onIceConnectionChange(PeerConnection.IceConnectionState.CLOSED)
        val closedErr = runCatching { manager.waitForPublishIceConnected() }.exceptionOrNull()
        assertTrue("Expected PublishFailed on CLOSED, got $closedErr", closedErr is BandwidthRTCError.PublishFailed)

        assertEquals(
            listOf(
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.DISCONNECTED,
                PeerConnection.IceConnectionState.FAILED,
                PeerConnection.IceConnectionState.COMPLETED,
                PeerConnection.IceConnectionState.CLOSED,
            ),
            observedStates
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
    fun `createPublishOffer returns offer SDP without calling setLocalDescription`() = runTest {
        manager.setupPublishingPeerConnection()

        val mockOffer = buildRealSdp("offer-sdp-content")
        every { mockPublishPc.createOffer(any(), any()) } answers {
            firstArg<SdpObserver>().onCreateSuccess(mockOffer)
        }

        val result = manager.createPublishOffer()

        assertEquals("offer-sdp-content", result)
        verify(exactly = 0) { mockPublishPc.setLocalDescription(any(), any()) }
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
        manager.applyPublishAnswer("local-offer", "answer")
    }

    @Test
    fun `applyPublishAnswer sets local offer then remote answer on publishing PC`() = runTest {
        manager.setupPublishingPeerConnection()

        val order = mutableListOf<String>()
        every { mockPublishPc.setLocalDescription(any(), any()) } answers {
            val sdp = secondArg<SessionDescription>()
            order.add("local:${sdp.type}:${sdp.description}")
            firstArg<SdpObserver>().onSetSuccess()
        }
        every { mockPublishPc.setRemoteDescription(any(), any()) } answers {
            val sdp = secondArg<SessionDescription>()
            order.add("remote:${sdp.type}:${sdp.description}")
            firstArg<SdpObserver>().onSetSuccess()
        }

        manager.applyPublishAnswer("local-offer", "remote-answer")

        assertEquals(
            listOf("local:OFFER:local-offer", "remote:ANSWER:remote-answer"),
            order
        )
    }

    @Test
    fun `applyPublishAnswer rolls back local offer when setRemoteDescription fails`() = runTest {
        manager.setupPublishingPeerConnection()

        val localTypes = mutableListOf<SessionDescription.Type>()
        every { mockPublishPc.setLocalDescription(any(), any()) } answers {
            localTypes.add(secondArg<SessionDescription>().type)
            firstArg<SdpObserver>().onSetSuccess()
        }
        every { mockPublishPc.setRemoteDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetFailure("apply answer error")
        }

        try {
            manager.applyPublishAnswer("local-offer", "remote-answer")
            fail("Expected SdpNegotiationFailed")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            assertTrue(e.message!!.contains("apply answer error"))
        }

        assertEquals(listOf(SessionDescription.Type.OFFER, SessionDescription.Type.ROLLBACK), localTypes)
    }

    @Test
    fun `applyPublishAnswer does not call setRemoteDescription when setLocalDescription fails`() = runTest {
        manager.setupPublishingPeerConnection()

        every { mockPublishPc.setLocalDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetFailure("local offer error")
        }

        try {
            manager.applyPublishAnswer("local-offer", "remote-answer")
            fail("Expected SdpNegotiationFailed")
        } catch (e: BandwidthRTCError.SdpNegotiationFailed) {
            assertTrue(e.message!!.contains("local offer error"))
        }

        verify(exactly = 0) { mockPublishPc.setRemoteDescription(any(), any()) }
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

    @Test
    fun `removeLocalTracks removes senders and disposes tracks`() {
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
        verify { mockAudioTrack.dispose() }
        verify { mockAudioSource.dispose() }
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
        verify { endedTrack.dispose() }
        verify { mockPublishPc.addTrack(freshTrack, any()) }
        verify(exactly = 0) { mockPublishPc.addTrack(endedTrack, any()) }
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

    @Test
    fun `resetPeerConnections replaces PCs on same factory without disposing factory and ignores stale callbacks`() = runTest {
        val pubObservers = mutableListOf<PeerConnection.Observer>()
        val subObservers = mutableListOf<PeerConnection.Observer>()
        val freshPubPc = mockk<PeerConnection>(relaxed = true)
        val freshSubPc = mockk<PeerConnection>(relaxed = true)
        var createCount = 0

        every {
            mockFactory.createPeerConnection(
                any<PeerConnection.RTCConfiguration>(),
                any<PeerConnection.Observer>()
            )
        } answers {
            val observer = secondArg<PeerConnection.Observer>()
            when (createCount++) {
                0 -> { pubObservers.add(observer); mockPublishPc }
                1 -> { subObservers.add(observer); mockSubscribePc }
                2 -> { pubObservers.add(observer); freshPubPc }
                else -> { subObservers.add(observer); freshSubPc }
            }
        }

        manager.setupPublishingPeerConnection()
        manager.setupSubscribingPeerConnection()

        // Advance subscribe revision and connect publish ICE on the original PCs.
        val answerSdp = buildRealSdp("v=0\r\n")
        stubSdpAnswerFlow(mockSubscribePc, answerSdp)
        manager.handleSubscribeSdpOffer("offer", sdpRevision = 5, metadata = null)
        pubObservers[0].onIceConnectionChange(PeerConnection.IceConnectionState.CONNECTED)

        val pubStates = mutableListOf<PeerConnection.IceConnectionState>()
        val subStates = mutableListOf<PeerConnection.IceConnectionState>()
        val removedStreams = mutableListOf<String>()
        manager.onPublishingIceConnectionStateChange = { pubStates.add(it) }
        manager.onSubscribingIceConnectionStateChange = { subStates.add(it) }
        manager.onStreamUnavailable = { removedStreams.add(it) }

        // Simulate old PC firing CLOSED synchronously during close().
        every { mockPublishPc.close() } answers {
            pubObservers[0].onIceConnectionChange(PeerConnection.IceConnectionState.CLOSED)
        }
        every { mockSubscribePc.close() } answers {
            subObservers[0].onIceConnectionChange(PeerConnection.IceConnectionState.CLOSED)
            subObservers[0].onRemoveStream(mockk(relaxed = true))
        }

        manager.resetPeerConnections()

        // Old PCs closed/disposed, factory NOT disposed, revisions reset, stale callbacks dropped.
        verify(exactly = 1) { mockPublishPc.close() }
        verify(exactly = 1) { mockPublishPc.dispose() }
        verify(exactly = 1) { mockSubscribePc.close() }
        verify(exactly = 1) { mockSubscribePc.dispose() }
        verify(exactly = 0) { mockFactory.dispose() }
        assertEquals(0L, manager.subscribeSdpRevision)
        assertEquals(0L, manager.publishSdpRevision)
        assertTrue("stale CLOSED from old publish PC must be ignored", pubStates.isEmpty())
        assertTrue("stale CLOSED from old subscribe PC must be ignored", subStates.isEmpty())
        assertTrue("stale onRemoveStream from old subscribe PC must be ignored", removedStreams.isEmpty())

        // Late callback on old observer is still dropped, while new observer delivers normally.
        pubObservers[0].onIceConnectionChange(PeerConnection.IceConnectionState.FAILED)
        pubObservers[1].onIceConnectionChange(PeerConnection.IceConnectionState.CONNECTED)
        subObservers[1].onIceConnectionChange(PeerConnection.IceConnectionState.CONNECTED)

        assertEquals(listOf(PeerConnection.IceConnectionState.CONNECTED), pubStates)
        assertEquals(listOf(PeerConnection.IceConnectionState.CONNECTED), subStates)
    }

    private fun buildRealSdp(description: String): SessionDescription =
        SessionDescription(SessionDescription.Type.ANSWER, description)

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
