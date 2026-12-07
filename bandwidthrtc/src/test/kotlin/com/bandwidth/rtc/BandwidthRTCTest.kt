package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.OfferSdpResult
import com.bandwidth.rtc.signaling.rpc.RecoverSessionResult
import com.bandwidth.rtc.signaling.rpc.SdpOffer
import com.bandwidth.rtc.media.MixingAudioDevice
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.*
import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import io.mockk.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.webrtc.MediaStream
import org.webrtc.PeerConnection

class BandwidthRTCTest {

    private lateinit var context: Context
    private lateinit var mockSignaling: SignalingClientInterface
    private lateinit var mockPCManager: PeerConnectionManagerInterface
    private lateinit var brtc: BandwidthRTC

    private val authParams = RtcAuthParams(endpointToken = "test-token")

    @Before
    fun setUp() {
        context = mockk(relaxed = true)
        mockSignaling = mockk(relaxed = true)
        mockPCManager = mockk(relaxed = true)
        mockPCManager.stubStreamContainers()
        // connect() completes at the gateway's first ready (R-136): the mocked gateway sends it
        mockSignaling.sendsReadyOnConnect()
        // A gateway that recovers the session with no call to bring back (R-105): this suite is
        // not about recovery outcomes, and without this the relaxed mock refuses every attempt
        coEvery { mockSignaling.recoverSession(any()) } returns RecoverSessionResult(endpointId = "ep-1", recovered = true)
        brtc = BandwidthRTC(
            context = context,
            signaling = mockSignaling,
            peerConnectionManager = mockPCManager,
            // onReady/onError are dispatched via scope.launch (see BandwidthRTC.kt) rather than
            // invoked inline, so they need a scope the test can actually drive. Unconfined runs
            // launched coroutines eagerly on the calling thread instead of needing an explicit
            // advanceUntilIdle() after every assertion on those callbacks.
            scope = CoroutineScope(UnconfinedTestDispatcher())
        )
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    // -------------------------------------------------------------------------
    // connect()
    // -------------------------------------------------------------------------

    @Test
    fun `isConnected is false before connect`() {
        assertFalse(brtc.isConnected)
    }

    @Test
    fun `connect sets isConnected to true`() = runTest {
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult(
            endpointId = "ep-1",
            deviceId = "dev-1"
        )

        brtc.connect(authParams)

        assertTrue(brtc.isConnected)
    }

    @Test
    fun `connect calls signaling connect and setMediaPreferences`() = runTest {
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()

        brtc.connect(authParams)

        coVerify { mockSignaling.connect(authParams, null) }
        coVerify { mockSignaling.setMediaPreferences() }
    }

    /**
     * R-113: onReady comes once per session, when the gateway's ready arrives,
     * with what that ready carries; not when setMediaPreferences is answered, not when connect()
     * returns.
     */
    @Test
    fun `R-113 onReady comes with the gateway's ready, not with the setMediaPreferences answer`() = runTest {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        mockSignaling.sendsReadyOnConnect(handlers) { false }
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult(
            endpointId = "ep-123",
            deviceId = "dev-456"
        )
        val received = mutableListOf<ReadyMetadata>()
        brtc.onReady = { received.add(it) }

        // connect() waits for the gateway's ready (R-136)
        val connecting = async { brtc.connect(authParams) }
        runCurrent()
        assertEquals("nothing when the setup is answered", 0, received.size)

        handlers["ready"]?.invoke("""{"endpointId":"ep-gw","deviceId":"dev-gw"}""")
        connecting.await()

        assertEquals(1, received.size)
        assertEquals("ep-gw", received.single().endpointId)
        assertEquals("dev-gw", received.single().deviceId)
    }

    /** R-108: a second gateway ready on the same session does not call onReady again. */
    @Test
    fun `R-108 a repeated gateway ready on the same session does not call onReady again`() = runTest {
        var ready = 0
        brtc.onReady = { ready++ }
        val (handlers, connecting) = connectAwaitingReady()

        handlers["ready"]?.invoke("""{"endpointId":"ep-1","deviceId":"dev-1"}""")
        connecting.await()
        handlers["ready"]?.invoke("""{"endpointId":"ep-1","deviceId":"dev-1"}""")

        assertEquals(1, ready)
        assertTrue(brtc.isConnected)
    }

    /**
     * R-109: the gateway's hangup notification, once or twice, changes nothing. A call's end
     * reaches the app through the offer that removes its stream, never through hangup.
     */
    @Test
    fun `R-109 the gateway's hangup notification, once or twice, changes nothing`() = runTest {
        val handlers = captureEventHandlers()
        val events = mutableListOf<String>()
        brtc.onStreamAvailable = { events.add("available") }
        brtc.onStreamUnavailable = { events.add("unavailable") }
        brtc.onError = { events.add("error") }
        brtc.onReady = { events.add("ready") }

        handlers["hangup"]?.invoke("""{"endpointId":"ep-1"}""")
        handlers["hangup"]?.invoke("""{"endpointId":"ep-1"}""")

        assertEquals(emptyList<String>(), events)
        assertTrue(brtc.isConnected)
        coVerify(exactly = 0) { mockSignaling.hangupConnection(any(), any()) }
    }

    @Test(expected = BandwidthRTCError.AlreadyConnected::class)
    fun `connect throws AlreadyConnected when already connected`() = runTest {
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()

        brtc.connect(authParams)
        brtc.connect(authParams)
    }

    @Test
    fun `connect answers publish SDP offer when provided`() = runTest {
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult(
            publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer-sdp")
        )
        coEvery { mockPCManager.answerInitialOffer(any(), any()) } returns "pub-answer-sdp"

        brtc.connect(authParams)

        coVerify { mockPCManager.answerInitialOffer("pub-offer-sdp", PeerConnectionType.PUBLISH) }
        coVerify { mockSignaling.answerSdp("pub-answer-sdp", "publish") }
    }

    @Test
    fun `connect answers subscribe SDP offer when provided`() = runTest {
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult(
            subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer-sdp")
        )
        coEvery { mockPCManager.answerInitialOffer(any(), any()) } returns "sub-answer-sdp"

        brtc.connect(authParams)

        coVerify { mockPCManager.answerInitialOffer("sub-offer-sdp", PeerConnectionType.SUBSCRIBE) }
        coVerify { mockSignaling.answerSdp("sub-answer-sdp", "subscribe") }
    }

    @Test
    fun `connect answers both publish and subscribe SDP offers`() = runTest {
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult(
            publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer"),
            subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer")
        )
        coEvery { mockPCManager.answerInitialOffer("pub-offer", PeerConnectionType.PUBLISH) } returns "pub-answer"
        coEvery { mockPCManager.answerInitialOffer("sub-offer", PeerConnectionType.SUBSCRIBE) } returns "sub-answer"

        brtc.connect(authParams)

        coVerify { mockSignaling.answerSdp("pub-answer", "publish") }
        coVerify { mockSignaling.answerSdp("sub-answer", "subscribe") }
    }

    @Test
    fun `connect passes RtcOptions to signaling connect`() = runTest {
        val options = RtcOptions(websocketUrl = "wss://custom.example.com")
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()

        brtc.connect(authParams, options)

        coVerify { mockSignaling.connect(authParams, options) }
    }

    // -------------------------------------------------------------------------
    // disconnect()
    // -------------------------------------------------------------------------

    @Test
    fun `disconnect sets isConnected to false`() = runTest {
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        brtc.connect(authParams)
        assertTrue(brtc.isConnected)

        brtc.disconnect()

        assertFalse(brtc.isConnected)
    }

    @Test
    fun `disconnect calls cleanup on peerConnectionManager`() = runTest {
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        brtc.connect(authParams)

        brtc.disconnect()

        verify { mockPCManager.cleanup() }
    }

    @Test
    fun `disconnect calls disconnect on signaling`() = runTest {
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        brtc.connect(authParams)

        brtc.disconnect()

        coVerify { mockSignaling.disconnect() }
    }

    // -------------------------------------------------------------------------
    // publish()
    // -------------------------------------------------------------------------

    @Test(expected = BandwidthRTCError.NotConnected::class)
    fun `publish throws NotConnected when not connected`() = runTest {
        brtc.publish()
    }

    @Test
    fun `publish returns RtcStream with audio media type`() = runTest {
        connectBrtc()

        val mockStream = buildMockMediaStream("stream-abc")
        coEvery { mockPCManager.waitForPublishIceConnected() } just Runs
        every { mockPCManager.addLocalTracks(audio = true) } returns mockStream
        coEvery { mockPCManager.createPublishOffer() } returns "offer"
        coEvery { mockSignaling.offerSdp(any(), any()) } returns OfferSdpResult("answer")
        coEvery { mockPCManager.applyPublishAnswer(any()) } just Runs

        val stream = brtc.publish(audio = true)

        assertEquals("stream-abc", stream.streamId)
        assertTrue(stream.mediaTypes.contains(MediaType.AUDIO))
    }

    @Test
    fun `publish preserves alias on returned RtcStream`() = runTest {
        connectBrtc()

        val mockStream = buildMockMediaStream("stream-xyz")
        coEvery { mockPCManager.waitForPublishIceConnected() } just Runs
        every { mockPCManager.addLocalTracks(any()) } returns mockStream
        coEvery { mockPCManager.createPublishOffer() } returns "offer"
        coEvery { mockSignaling.offerSdp(any(), any()) } returns OfferSdpResult("answer")
        coEvery { mockPCManager.applyPublishAnswer(any()) } just Runs

        val stream = brtc.publish(audio = true, alias = "my-alias")

        assertEquals("my-alias", stream.alias)
    }

    @Test
    fun `publish waits for ICE then sends offer to signaling`() = runTest {
        connectBrtc()

        val mockStream = buildMockMediaStream("s1")
        coEvery { mockPCManager.waitForPublishIceConnected() } just Runs
        every { mockPCManager.addLocalTracks(any()) } returns mockStream
        coEvery { mockPCManager.createPublishOffer() } returns "local-offer"
        coEvery { mockSignaling.offerSdp("local-offer", "publish") } returns OfferSdpResult("remote-answer")
        coEvery { mockPCManager.applyPublishAnswer("remote-answer") } just Runs

        brtc.publish(audio = true)

        coVerify { mockPCManager.waitForPublishIceConnected() }
        coVerify { mockSignaling.offerSdp("local-offer", "publish") }
        coVerify { mockPCManager.applyPublishAnswer("remote-answer") }
    }

    @Test
    fun `publish with audio false does not add AUDIO to mediaTypes`() = runTest {
        connectBrtc()

        val mockStream = buildMockMediaStream("s2")
        coEvery { mockPCManager.waitForPublishIceConnected() } just Runs
        every { mockPCManager.addLocalTracks(audio = false) } returns mockStream
        coEvery { mockPCManager.createPublishOffer() } returns "offer"
        coEvery { mockSignaling.offerSdp(any(), any()) } returns OfferSdpResult("answer")
        coEvery { mockPCManager.applyPublishAnswer(any()) } just Runs

        val stream = brtc.publish(audio = false)

        assertFalse(stream.mediaTypes.contains(MediaType.AUDIO))
    }

    // -------------------------------------------------------------------------
    // unpublish()
    // -------------------------------------------------------------------------

    @Test
    fun `unpublish after disconnect is a no-op instead of throwing`() = runTest {
        // The session already tore down; every native track is already gone, so this should
        // just drop the local bookkeeping instead of forcing every caller to catch NotConnected.
        val mockStream = buildMockMediaStream("s1")
        val rtcStream = RtcStream(mediaStream = mockStream, mediaTypes = listOf(MediaType.AUDIO))
        brtc.unpublish(rtcStream) // should not throw
    }

    @Test
    fun `unpublish an unknown stream is a no-op`() = runTest {
        connectBrtc()

        // Never published through this instance - unlike removing every published stream, this
        // should be a no-op rather than renegotiating away media the caller never asked about.
        val mockStream = buildMockMediaStream("never-published")
        val rtcStream = RtcStream(mediaStream = mockStream, mediaTypes = listOf(MediaType.AUDIO))

        brtc.unpublish(rtcStream)

        verify(exactly = 0) { mockPCManager.removeLocalTracks(any()) }
        coVerify(exactly = 0) { mockSignaling.offerSdp(any(), any()) }
    }

    @Test
    fun `unpublish removes local tracks and renegotiates`() = runTest {
        connectBrtc()

        val mockStream = buildMockMediaStream("stream-to-unpub")
        coEvery { mockPCManager.waitForPublishIceConnected() } just Runs
        every { mockPCManager.addLocalTracks(any()) } returns mockStream
        coEvery { mockPCManager.createPublishOffer() } returns "unpub-offer"
        coEvery { mockSignaling.offerSdp("unpub-offer", "publish") } returns OfferSdpResult("unpub-answer")
        coEvery { mockPCManager.applyPublishAnswer("unpub-answer") } just Runs

        val rtcStream = brtc.publish(audio = true)
        brtc.unpublish(rtcStream)

        verify { mockPCManager.removeLocalTracks("stream-to-unpub") }
        coVerify { mockPCManager.createPublishOffer() }
        coVerify { mockSignaling.offerSdp("unpub-offer", "publish") }
        coVerify { mockPCManager.applyPublishAnswer("unpub-answer") }
    }

    @Test
    fun `unpublish with a handle whose native stream was disposed uses the captured id`() = runTest {
        connectBrtc()

        // An RtcStream the app still holds from before a reconnect wraps a MediaStream whose
        // owning factory has since been disposed; touching it again would be a use-after-free.
        val mockStream = buildMockMediaStream("stale-stream")
        coEvery { mockPCManager.waitForPublishIceConnected() } just Runs
        every { mockPCManager.addLocalTracks(any()) } returns mockStream
        coEvery { mockPCManager.createPublishOffer() } returns "unpub-offer"
        coEvery { mockSignaling.offerSdp("unpub-offer", "publish") } returns OfferSdpResult("unpub-answer")
        coEvery { mockPCManager.applyPublishAnswer("unpub-answer") } just Runs

        val rtcStream = brtc.publish(audio = true)
        every { mockStream.id } throws IllegalStateException("MediaStream has been disposed")

        brtc.unpublish(rtcStream)

        verify { mockPCManager.removeLocalTracks("stale-stream") }
    }

    // -------------------------------------------------------------------------
    // setMicEnabled()
    // -------------------------------------------------------------------------

    @Test
    fun `setMicEnabled mutes at the audio device, not on the track`() {
        // Muting by disabling the track would make the audio device module stop capture, so the
        // sender would emit no RTP and the platform would never see the endpoint as callable.
        val mockDevice = mockk<MixingAudioDevice>(relaxed = true)
        brtc.mixingDevice = mockDevice

        brtc.setMicEnabled(false)
        verify { mockDevice.setMicrophoneMute(true) }

        brtc.setMicEnabled(true)
        verify { mockDevice.setMicrophoneMute(false) }
    }

    @Test
    fun `setMicEnabled is a no-op when there is no audio device`() {
        val noDevice = BandwidthRTC(context = context, signaling = null, peerConnectionManager = null)
        noDevice.setMicEnabled(true) // should not throw
    }

    // -------------------------------------------------------------------------
    // sendDtmf()
    // -------------------------------------------------------------------------

    @Test
    fun `sendDtmf delegates to peerConnectionManager`() {
        brtc.sendDtmf("5")
        verify { mockPCManager.sendDtmf("5", 100, 50) }
    }

    @Test
    fun `sendDtmf forwards custom duration and interToneGap`() {
        brtc.sendDtmf("1", duration = 300, interToneGap = 80)
        verify { mockPCManager.sendDtmf("1", 300, 80) }
    }

    // -------------------------------------------------------------------------
    // getCallStats()
    // -------------------------------------------------------------------------

    @Test
    fun `getCallStats returns empty snapshot when peerConnectionManager is null`() {
        val noPCMgr = BandwidthRTC(context = context, signaling = null, peerConnectionManager = null)

        var result: CallStatsSnapshot? = null
        noPCMgr.getCallStats(null) { result = it }

        assertNotNull(result)
        assertEquals(0, result!!.packetsReceived)
    }

    @Test
    fun `getCallStats delegates to peerConnectionManager`() {
        val snapshot = CallStatsSnapshot(packetsReceived = 100, bytesSent = 5000)
        every { mockPCManager.getCallStats(any(), any(), any(), any()) } answers {
            lastArg<(CallStatsSnapshot) -> Unit>().invoke(snapshot)
        }

        var result: CallStatsSnapshot? = null
        brtc.getCallStats(null) { result = it }

        assertEquals(100, result!!.packetsReceived)
        assertEquals(5000, result!!.bytesSent)
    }

    /**
     * The app's completion runs on the thread that delivers the stats (WebRTC's stats callback on a
     * device). One that throws is caught and logged like every other app callback: nothing escapes
     * to the thread that delivered the snapshot.
     */
    @Test
    fun `a getCallStats completion that throws is caught and logged, not thrown into the stats thread`() {
        val delivered = slot<(CallStatsSnapshot) -> Unit>()
        every { mockPCManager.getCallStats(any(), any(), any(), capture(delivered)) } just Runs
        var ran = false
        brtc.getCallStats(null) {
            ran = true
            throw IllegalStateException("app bug in its completion")
        }

        // As the stats thread delivers the snapshot
        val escaped = runCatching { delivered.captured.invoke(CallStatsSnapshot()) }.exceptionOrNull()

        assertTrue("the completion ran", ran)
        assertNull("nothing escapes to the stats thread", escaped)
    }

    @Test
    fun `getCallStats fires onRemoteAudioLevel with samples derived from audioLevel`() {
        val snapshot = CallStatsSnapshot(audioLevel = 0.75)
        every { mockPCManager.getCallStats(any(), any(), any(), any()) } answers {
            lastArg<(CallStatsSnapshot) -> Unit>().invoke(snapshot)
        }

        var capturedSamples: FloatArray? = null
        brtc.onRemoteAudioLevel = { capturedSamples = it }

        brtc.getCallStats(null) {}

        assertNotNull(capturedSamples)
        assertEquals(9600, capturedSamples!!.size)
        assertEquals(0.75f, capturedSamples!![0], 0.001f)
    }

    @Test
    fun `getCallStats passes previous snapshot bytes to peerConnectionManager`() {
        val previous = CallStatsSnapshot(bytesReceived = 1000, bytesSent = 2000, timestamp = 1.0)
        every { mockPCManager.getCallStats(any(), any(), any(), any()) } answers {
            lastArg<(CallStatsSnapshot) -> Unit>().invoke(CallStatsSnapshot())
        }

        brtc.getCallStats(previous) {}

        verify {
            mockPCManager.getCallStats(
                previousInboundBytes = 1000,
                previousOutboundBytes = 2000,
                previousTimestamp = 1.0,
                completion = any()
            )
        }
    }

    // -------------------------------------------------------------------------
    // requestOutboundConnection()
    // -------------------------------------------------------------------------

    @Test(expected = BandwidthRTCError.NotConnected::class)
    fun `requestOutboundConnection throws NotConnected when not connected`() = runTest {
        brtc.requestOutboundConnection("123", EndpointType.PHONE_NUMBER)
    }

    @Test
    fun `requestOutboundConnection delegates to signaling`() = runTest {
        connectBrtc()
        coEvery { mockSignaling.requestOutboundConnection("123", EndpointType.PHONE_NUMBER) } returns
            OutboundConnectionResult(accepted = true)

        val result = brtc.requestOutboundConnection("123", EndpointType.PHONE_NUMBER)

        assertTrue(result.accepted)
        coVerify { mockSignaling.requestOutboundConnection("123", EndpointType.PHONE_NUMBER) }
    }

    // -------------------------------------------------------------------------
    // hangupConnection()
    // -------------------------------------------------------------------------

    @Test(expected = BandwidthRTCError.NotConnected::class)
    fun `hangupConnection throws NotConnected when not connected`() = runTest {
        brtc.hangupConnection("ep-1", EndpointType.ENDPOINT)
    }

    @Test
    fun `hangupConnection delegates to signaling`() = runTest {
        connectBrtc()
        coEvery { mockSignaling.hangupConnection("ep-1", EndpointType.ENDPOINT) } returns
            HangupResult(result = "ok")

        val result = brtc.hangupConnection("ep-1", EndpointType.ENDPOINT)

        assertEquals("ok", result.result)
        coVerify { mockSignaling.hangupConnection("ep-1", EndpointType.ENDPOINT) }
    }

    @Test
    fun `connect sets hasActiveCall to true`() = runTest {
        connectBrtc()
        assertTrue(brtc.hasActiveCall)
    }

    @Test
    fun `hangupConnection clears hasActiveCall`() = runTest {
        connectBrtc()
        coEvery { mockSignaling.hangupConnection(any(), any()) } returns HangupResult(result = "bye")

        assertTrue(brtc.hasActiveCall)
        brtc.hangupConnection("+15551234567", EndpointType.PHONE_NUMBER)
        assertFalse(brtc.hasActiveCall)
    }

    @Test
    fun `requestOutboundConnection sets hasActiveCall`() = runTest {
        connectBrtc()
        // hangup first to clear hasActiveCall
        coEvery { mockSignaling.hangupConnection(any(), any()) } returns HangupResult(result = "bye")
        brtc.hangupConnection("ep", EndpointType.ENDPOINT)
        assertFalse(brtc.hasActiveCall)

        coEvery { mockSignaling.requestOutboundConnection(any(), any()) } returns OutboundConnectionResult(accepted = true)
        brtc.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER)
        assertTrue(brtc.hasActiveCall)
    }

    /**
     * VAPI-4678, replacing "sdpOffer ignored after hangup": an offer after the app's
     * hang-up is applied and answered although hasActiveCall reads false, as it always has there.
     */
    @Test
    fun `sdpOffer after hangup is applied and answered while hasActiveCall reads false`() = runTest {
        val eventHandlers = captureEventHandlers()
        coEvery { mockSignaling.hangupConnection(any(), any()) } returns HangupResult(result = "bye")
        coEvery { mockPCManager.handleSubscribeSdpOffer(any(), any(), any()) } returns "answer-after-hangup"

        brtc.hangupConnection("+15551234567", EndpointType.PHONE_NUMBER)
        assertFalse(brtc.hasActiveCall)

        eventHandlers["sdpOffer"]?.invoke("""{"sdpOffer":"v=0...","peerType":"subscribe","sdpRevision":1}""")

        // The handler runs on the SDK's own dispatcher: wait for it, up to a bound
        coVerify(timeout = 2_000, exactly = 1) { mockSignaling.answerSdp("answer-after-hangup", "subscribe") }
        coVerify(exactly = 1) { mockPCManager.handleSubscribeSdpOffer(any(), any(), any()) }
    }

    @Test
    fun `disconnect clears hasActiveCall`() = runTest {
        connectBrtc()
        assertTrue(brtc.hasActiveCall)
        brtc.disconnect()
        assertFalse(brtc.hasActiveCall)
    }

    @Test
    fun `hasActiveCall is false before connect`() {
        assertFalse(brtc.hasActiveCall)
    }

    @Test
    fun `hangupConnection failure does not clear hasActiveCall`() = runTest {
        connectBrtc()
        coEvery { mockSignaling.hangupConnection(any(), any()) } throws
            BandwidthRTCError.RpcError(500, "server error")

        assertTrue(brtc.hasActiveCall)
        try {
            brtc.hangupConnection("ep-1", EndpointType.ENDPOINT)
        } catch (_: Exception) {}
        assertTrue(brtc.hasActiveCall)
    }

    @Test
    fun `a transient ICE DISCONNECTED does not clear hasActiveCall`() = runTest {
        val iceHandler = captureIceHandler()
        assertTrue(brtc.hasActiveCall)

        // ICE often recovers from DISCONNECTED on its own; the call is still there
        iceHandler?.invoke(PeerConnection.IceConnectionState.DISCONNECTED)

        assertTrue(brtc.hasActiveCall)
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `subscribe ICE FAILED is handled as a lost connection and recovered`() = runTest {
        val iceHandler = captureIceHandler()
        assertTrue(brtc.hasActiveCall)

        iceHandler?.invoke(PeerConnection.IceConnectionState.FAILED)

        // The recovery starts at once on this test's eager scope
        coVerify(exactly = 1) { mockSignaling.connect(authParams, null, 1) }
        verify(atLeast = 1) { mockSignaling.closeWithoutLeave() }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `publish ICE FAILED is handled as a lost connection and recovered`() = runTest {
        var publishIce: ((PeerConnection.IceConnectionState) -> Unit)? = null
        every { mockPCManager.onPublishingIceConnectionStateChange = any() } answers { publishIce = firstArg() }
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        brtc.connect(authParams)

        publishIce?.invoke(PeerConnection.IceConnectionState.FAILED)

        coVerify(exactly = 1) { mockSignaling.connect(authParams, null, 1) }
        assertTrue(brtc.isConnected)
    }

    @Test
    fun `ICE CONNECTED does not clear hasActiveCall`() = runTest {
        val iceHandler = captureIceHandler()
        assertTrue(brtc.hasActiveCall)

        iceHandler?.invoke(PeerConnection.IceConnectionState.CONNECTED)

        assertTrue(brtc.hasActiveCall)
    }

    @Test
    fun `a close that ends the session clears hasActiveCall`() = runTest {
        val eventHandlers = captureEventHandlers()
        assertTrue(brtc.hasActiveCall)

        // 4409 is reserved for a session that cannot continue; every other close is recovered
        eventHandlers["close"]?.invoke("4409")

        assertFalse(brtc.hasActiveCall)
    }

    @Test
    fun `sdpOffer processed during active call`() = runTest {
        val eventHandlers = captureEventHandlers()
        assertTrue(brtc.hasActiveCall)

        coEvery { mockPCManager.handleSubscribeSdpOffer(any(), any(), any()) } returns "answer-sdp"

        eventHandlers["sdpOffer"]?.invoke("""{"sdpOffer":"v=0...","peerType":"subscribe","sdpRevision":1}""")
        // Handler runs on Dispatchers.IO — give real time for the coroutine to execute
        Thread.sleep(200)

        coVerify(atLeast = 1) { mockPCManager.handleSubscribeSdpOffer(any(), any(), any()) }
    }

    @Test
    fun `sdpOffer with peerType publish routes to the publishing PC and answers as publish`() = runTest {
        val eventHandlers = captureEventHandlers()

        coEvery { mockPCManager.handlePublishSdpOffer(any(), any()) } returns "publish-answer-sdp"

        eventHandlers["sdpOffer"]?.invoke("""{"sdpOffer":"v=0...","peerType":"publish","sdpRevision":42}""")
        // Handler runs on Dispatchers.IO — give real time for the coroutine to execute.
        Thread.sleep(200)

        coVerify(atLeast = 1) { mockPCManager.handlePublishSdpOffer("v=0...", 42L) }
        coVerify(atLeast = 1) { mockSignaling.answerSdp("publish-answer-sdp", "publish") }
        coVerify(exactly = 0) { mockPCManager.handleSubscribeSdpOffer(any(), any(), any()) }
    }

    /** R-112: the offer's streamMetadata reaches the peer manager beside trackMetadata. */
    @Test
    fun `R-112 sdpOffer streamMetadata is passed to the subscribing peer with trackMetadata`() = runTest {
        val eventHandlers = captureEventHandlers()
        coEvery { mockPCManager.handleSubscribeSdpOffer(any(), any(), any(), any()) } returns "subscribe-answer-sdp"

        eventHandlers["sdpOffer"]?.invoke(
            """{"sdpOffer":"v=0...","peerType":"subscribe","sdpRevision":3,""" +
                """"trackMetadata":{"ep-1-c-t3-audio":{"from":"+15550003333"}},""" +
                """"streamMetadata":{"ep-1-c-t3-stream":{"from":"+15550003333","fromType":"PHONE_NUMBER"}}}"""
        )
        Thread.sleep(200)

        coVerify(exactly = 1) {
            mockPCManager.handleSubscribeSdpOffer(
                "v=0...",
                3L,
                mapOf("ep-1-c-t3-audio" to TrackMetadata(from = "+15550003333")),
                mapOf("ep-1-c-t3-stream" to TrackMetadata(from = "+15550003333", fromType = "PHONE_NUMBER"))
            )
        }
    }

    @Test
    fun `sdpOffer with missing peerType still routes to subscribe`() = runTest {
        val eventHandlers = captureEventHandlers()

        coEvery { mockPCManager.handleSubscribeSdpOffer(any(), any(), any()) } returns "subscribe-answer-sdp"

        eventHandlers["sdpOffer"]?.invoke("""{"sdpOffer":"v=0...","sdpRevision":1}""")
        Thread.sleep(200)

        coVerify(atLeast = 1) { mockPCManager.handleSubscribeSdpOffer(any(), any(), any()) }
        coVerify(exactly = 0) { mockPCManager.handlePublishSdpOffer(any(), any()) }
    }

    /** VAPI-4678, replacing "publish sdpOffer ignored after hangup". */
    @Test
    fun `publish sdpOffer after hangup is applied and answered`() = runTest {
        val eventHandlers = captureEventHandlers()
        coEvery { mockSignaling.hangupConnection(any(), any()) } returns HangupResult(result = "bye")
        coEvery { mockPCManager.handlePublishSdpOffer(any(), any()) } returns "publish-answer-after-hangup"

        brtc.hangupConnection("+15551234567", EndpointType.PHONE_NUMBER)

        eventHandlers["sdpOffer"]?.invoke("""{"sdpOffer":"v=0...","peerType":"publish","sdpRevision":1}""")

        coVerify(timeout = 2_000, exactly = 1) { mockSignaling.answerSdp("publish-answer-after-hangup", "publish") }
        coVerify(exactly = 1) { mockPCManager.handlePublishSdpOffer(any(), any()) }
    }

    @Test
    fun `requestOutboundConnection after hangup re-enables hasActiveCall`() = runTest {
        connectBrtc()
        coEvery { mockSignaling.hangupConnection(any(), any()) } returns HangupResult(result = "bye")
        coEvery { mockSignaling.requestOutboundConnection(any(), any()) } returns OutboundConnectionResult(accepted = true)

        brtc.hangupConnection("ep", EndpointType.ENDPOINT)
        assertFalse(brtc.hasActiveCall)

        brtc.requestOutboundConnection("+15551234567", EndpointType.PHONE_NUMBER)
        assertTrue(brtc.hasActiveCall)
    }

    @Test
    fun `hangupConnection returns result from signaling`() = runTest {
        connectBrtc()
        coEvery { mockSignaling.hangupConnection("ep-1", EndpointType.PHONE_NUMBER) } returns
            HangupResult(result = "bye")

        val result = brtc.hangupConnection("ep-1", EndpointType.PHONE_NUMBER)

        assertEquals("bye", result.result)
    }

    @Test
    fun `hangupConnection with null result from signaling`() = runTest {
        connectBrtc()
        coEvery { mockSignaling.hangupConnection(any(), any()) } returns HangupResult(result = null)

        val result = brtc.hangupConnection("ep-1", EndpointType.ENDPOINT)

        assertNull(result.result)
        assertFalse(brtc.hasActiveCall)
    }

    // -------------------------------------------------------------------------
    // Event handlers
    // -------------------------------------------------------------------------

    @Test
    fun `ready event fires onReady callback with parsed metadata`() = runTest {
        var received: ReadyMetadata? = null
        brtc.onReady = { received = it }
        val (eventHandlers, connecting) = connectAwaitingReady()

        eventHandlers["ready"]?.invoke("""{"endpointId":"ep-evt","deviceId":"dev-evt"}""")
        connecting.await()

        assertNotNull(received)
        assertEquals("ep-evt", received?.endpointId)
        assertEquals("dev-evt", received?.deviceId)
    }

    @Test
    fun `ready event with empty data fires onReady with default metadata`() = runTest {
        var called = false
        brtc.onReady = { called = true }
        val (eventHandlers, connecting) = connectAwaitingReady()

        eventHandlers["ready"]?.invoke("")
        connecting.await()

        assertTrue(called)
    }

    @Test
    fun `ready event with malformed JSON fires onReady with default metadata`() = runTest {
        var called = false
        brtc.onReady = { called = true }
        val (eventHandlers, connecting) = connectAwaitingReady()

        eventHandlers["ready"]?.invoke("not-json")
        connecting.await()

        assertTrue(called)
    }

    @Test
    fun `a close that ends the session sets isConnected to false`() = runTest {
        val eventHandlers = captureEventHandlers()

        assertTrue(brtc.isConnected)

        // 4409 is reserved for a session that cannot continue; every other close is recovered
        eventHandlers["close"]?.invoke("4409")

        assertFalse(brtc.isConnected)
    }

    @Test
    fun `subscribe ICE DISCONNECTED does not fire onRemoteDisconnected`() = runTest {
        val iceHandler = captureIceHandler()

        var disconnected = false
        brtc.onRemoteDisconnected = { disconnected = true }

        iceHandler?.invoke(PeerConnection.IceConnectionState.DISCONNECTED)

        assertFalse(disconnected)
    }

    @Test
    fun `subscribe ICE FAILED does not fire onRemoteDisconnected`() = runTest {
        val iceHandler = captureIceHandler()

        var disconnected = false
        brtc.onRemoteDisconnected = { disconnected = true }

        // A failed peer is recovered, not reported as the far end hanging up
        iceHandler?.invoke(PeerConnection.IceConnectionState.FAILED)

        assertFalse(disconnected)
    }

    @Test
    fun `subscribe ICE CONNECTED state does not fire onRemoteDisconnected`() = runTest {
        val iceHandler = captureIceHandler()

        var disconnected = false
        brtc.onRemoteDisconnected = { disconnected = true }

        iceHandler?.invoke(PeerConnection.IceConnectionState.CONNECTED)

        assertFalse(disconnected)
    }

    @Test
    fun `stream available callback wraps MediaStream in RtcStream`() = runTest {
        val streamHandler = captureStreamAvailableHandler()
        val mockStream = buildMockMediaStream("remote-stream")

        var receivedStream: RtcStream? = null
        brtc.onStreamAvailable = { receivedStream = it }

        streamHandler?.invoke(mockStream, listOf(MediaType.AUDIO), null)

        assertNotNull(receivedStream)
        assertEquals("remote-stream", receivedStream?.streamId)
        assertTrue(receivedStream?.mediaTypes?.contains(MediaType.AUDIO) == true)
    }

    @Test
    fun `stream unavailable callback forwards stream ID`() = runTest {
        val unavailableHandler = captureStreamUnavailableHandler()

        var removedId: String? = null
        brtc.onStreamUnavailable = { removedId = it }

        unavailableHandler?.invoke("stream-gone")

        assertEquals("stream-gone", removedId)
    }

    @Test
    fun `dtmf sent callback forwards PeerConnectionManager event`() = runTest {
        val dtmfHandler = captureDtmfSentHandler()

        var receivedEvent: DtmfSentEvent? = null
        brtc.onDtmfSent = { receivedEvent = it }

        dtmfHandler?.invoke(DtmfSentEvent(tone = "1", streamId = "stream-1"))

        assertEquals("1", receivedEvent?.tone)
        assertEquals("stream-1", receivedEvent?.streamId)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private suspend fun connectBrtc() {
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        brtc.connect(authParams)
    }

    private fun buildMockMediaStream(id: String): MediaStream = mockMediaStream(id)

    /** Connects brtc and captures all event handlers registered with the signaling mock. */
    private suspend fun captureEventHandlers(): MutableMap<String, (String) -> Unit> {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        mockSignaling.sendsReadyOnConnect(handlers)
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        brtc.connect(authParams)
        return handlers
    }

    /**
     * Starts connect() on a gateway that has not sent its ready yet, and captures the handlers the
     * SDK registered. connect() returns at the ready (R-136), which the test sends.
     */
    private fun TestScope.connectAwaitingReady(): Pair<MutableMap<String, (String) -> Unit>, Deferred<Unit>> {
        val handlers = mutableMapOf<String, (String) -> Unit>()
        mockSignaling.sendsReadyOnConnect(handlers) { false }
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        val connecting = async { brtc.connect(authParams) }
        runCurrent()
        return handlers to connecting
    }

    private suspend fun captureIceHandler(): ((PeerConnection.IceConnectionState) -> Unit)? {
        var iceHandler: ((PeerConnection.IceConnectionState) -> Unit)? = null
        every { mockPCManager.onSubscribingIceConnectionStateChange = any() } answers {
            iceHandler = firstArg()
        }
        every { mockPCManager.onSubscribingIceConnectionStateChange } returns null
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        brtc.connect(authParams)
        return iceHandler
    }

    private suspend fun captureStreamAvailableHandler(): ((MediaStream, List<MediaType>, TrackMetadata?) -> Unit)? {
        var handler: ((MediaStream, List<MediaType>, TrackMetadata?) -> Unit)? = null
        every { mockPCManager.onStreamAvailable = any() } answers { handler = firstArg() }
        every { mockPCManager.onStreamAvailable } returns null
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        brtc.connect(authParams)
        return handler
    }

    private suspend fun captureStreamUnavailableHandler(): ((String) -> Unit)? {
        var handler: ((String) -> Unit)? = null
        every { mockPCManager.onStreamUnavailable = any() } answers { handler = firstArg() }
        every { mockPCManager.onStreamUnavailable } returns null
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        brtc.connect(authParams)
        return handler
    }

    private suspend fun captureDtmfSentHandler(): ((DtmfSentEvent) -> Unit)? {
        var handler: ((DtmfSentEvent) -> Unit)? = null
        every { mockPCManager.onDtmfSent = any() } answers { handler = firstArg() }
        every { mockPCManager.onDtmfSent } returns null
        coEvery { mockSignaling.setMediaPreferences() } returns SetMediaPreferencesResult()
        brtc.connect(authParams)
        return handler
    }
}
