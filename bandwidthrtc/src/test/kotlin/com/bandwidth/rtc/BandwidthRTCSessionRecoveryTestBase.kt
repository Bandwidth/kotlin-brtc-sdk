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
 * Shared set-up and helpers of the session recovery tests: mocked signaling and peer connection manager, buildBrtc, the fake network monitor and the recording helpers.
 */
abstract class BandwidthRTCSessionRecoveryTestBase {

    /**
     * A test that blocks the test thread (a runBlocking waiting on the test scheduler, say) fails
     * after this long instead of holding the whole run: each test runs on its own thread under it.
     */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    protected lateinit var context: Context

    protected lateinit var sig: SignalingClientInterface

    protected lateinit var pcm: PeerConnectionManagerInterface

    protected val authParams = RtcAuthParams(endpointToken = "test-token")

    protected val handlers = mutableMapOf<String, (String) -> Unit>()

    protected val streamAvailable = slot<(MediaStream, List<MediaType>, TrackMetadata?) -> Unit>()

    protected val subscribeIce = slot<(PeerConnection.IceConnectionState) -> Unit>()

    protected val heartbeat = slot<() -> Unit>()

    protected val streamUnavailableSlot = slot<(String) -> Unit>()

    protected val network = FakeNetworkMonitor()

    /**
     * connect() completes at the gateway's first ready (R-136). The mocked clients send it as the
     * gateway does, when connect() opens the session's first socket (not a recovery socket). Tests
     * about ready itself turn this off and send it themselves.
     */
    protected var autoReady = true

    protected val recovered = RecoverSessionResult(
        endpointId = "ep-1",
        publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = "pub-offer"),
        subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = "sub-offer"),
        recovered = true
    )

    @Before
    fun setUp() {
        context = mockk(relaxed = true)
        sig = mockk(relaxed = true)
        pcm = mockk(relaxed = true)
        pcm.stubStreamContainers()
        sig.sendsReadyOnConnect(handlers) { autoReady }
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult()
        coEvery { sig.offerSdp(any(), any()) } returns OfferSdpResult("answer")
        coEvery { sig.recoverSession(any()) } returns recovered
        coEvery { pcm.createPublishOffer() } returns "offer"
        coEvery { pcm.answerInitialOffer(any(), any()) } returns "answer"
        every { pcm.onStreamAvailable = capture(streamAvailable) } just Runs
        every { pcm.onSubscribingIceConnectionStateChange = capture(subscribeIce) } just Runs
        every { pcm.onHeartbeat = capture(heartbeat) } just Runs
        every { pcm.onStreamUnavailable = capture(streamUnavailableSlot) } just Runs
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    /** A gateway subscribe offer; applying it delivers [streams] (stream id, track id, caller). */
    protected fun gatewayOffer(revision: Int, answer: String, vararg streams: Triple<String, String, String?>) {
        coEvery { pcm.handleSubscribeSdpOffer(any(), revision.toLong(), any()) } answers {
            for ((id, track, from) in streams) {
                streamAvailable.captured(liveStream(id, track), listOf(MediaType.AUDIO), from?.let { TrackMetadata(from = it) })
            }
            answer
        }
        handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 rev $revision","sdpRevision":$revision}""")
    }

    /** The caller each announced stream came with. */
    protected fun recordCallers(brtc: BandwidthRTC): MutableMap<String, String?> {
        val fromOf = mutableMapOf<String, String?>()
        val record = brtc.onStreamAvailable
        brtc.onStreamAvailable = {
            fromOf[it.streamId] = it.from
            record?.invoke(it)
        }
        return fromOf
    }

    /** Every app callback, in order, as one list. */
    protected fun recordEvents(brtc: BandwidthRTC): MutableList<String> {
        val events = Collections.synchronizedList(mutableListOf<String>())
        brtc.onStreamAvailable = { events.add("available ${it.streamId}") }
        brtc.onStreamUnavailable = { events.add("unavailable $it") }
        brtc.onStreamRecovered = { events.add("recovered ${it.streamId}") }
        brtc.onReconnecting = { events.add("reconnecting") }
        brtc.onReconnected = { events.add("reconnected") }
        brtc.onError = { events.add("error") }
        return events
    }

    /**
     * An instance whose every signaling client, the connect's and each recovery attempt's, is a
     * client of its own made by the factory, as in the SDK (an injected client is reused across
     * attempts instead). A client closed without a leave refuses every request with NotConnected,
     * as SignalingClient does; a reconnection's recoverSession is answered once [recoverAnswer]
     * completes.
     */
    protected inner class OwnClients(scope: TestScope) {
        val made = mutableListOf<SignalingClientInterface>()
        val handlers = mutableListOf<MutableMap<String, (String) -> Unit>>()
        val recoverAnswer = CompletableDeferred<Unit>()
        val brtc = BandwidthRTC(context = context, signaling = null, peerConnectionManager = pcm, scope = scope).also {
            it.callStatsTraceIntervalMs = 0
            it.inCallStatsTraceIntervalMs = 0
            it.networkMonitor = network
            it.clock = { scope.testScheduler.currentTime + suspendedMs }
            it.signalingClientFactory = { _ -> newClient() }
        }

        private fun newClient(): SignalingClientInterface {
            val own = mutableMapOf<String, (String) -> Unit>()
            var closed = false
            val client = mockk<SignalingClientInterface>(relaxed = true)
            client.sendsReadyOnConnect(own) { autoReady }
            every { client.closeWithoutLeave() } answers { closed = true }
            coEvery { client.setMediaPreferences(any()) } returns SetMediaPreferencesResult()
            coEvery { client.recoverSession(any()) } coAnswers {
                recoverAnswer.await()
                recovered
            }
            coEvery { client.offerSdp(any(), any()) } answers {
                if (closed) {
                    throw BandwidthRTCError.NotConnected()
                }
                OfferSdpResult("answer")
            }
            made.add(client)
            handlers.add(own)
            return client
        }
    }

    /** Builds an instance whose every signaling client is made by the factory, recording its id. */
    protected fun buildBrtcRecordingIds(scope: TestScope, ids: MutableList<String>): BandwidthRTC =
        BandwidthRTC(context = context, signaling = null, peerConnectionManager = pcm, scope = scope).also {
            it.callStatsTraceIntervalMs = 0
            it.inCallStatsTraceIntervalMs = 0
            it.networkMonitor = network
            it.clock = { scope.testScheduler.currentTime + suspendedMs }
            it.signalingClientFactory = { id ->
                ids.add(id)
                sig
            }
        }

    /** How far elapsed real time has run ahead of coroutine time, as while the process is frozen. */
    protected var suspendedMs = 0L

    protected fun buildBrtc(scope: TestScope): BandwidthRTC =
        BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = scope).also {
            it.callStatsTraceIntervalMs = 0
            it.inCallStatsTraceIntervalMs = 0
            it.networkMonitor = network
            it.clock = { scope.testScheduler.currentTime + suspendedMs }
        }

    protected fun mockStream(id: String, trackIds: List<String> = emptyList()): MediaStream = mockMediaStream(id, trackIds)

    /**
     * A stream whose removeTrack/addTrack really change its track list, holding one live track, so a
     * test can see which tracks end up behind the application's object.
     */
    protected fun liveStream(id: String, trackId: String): MediaStream {
        val stream = mockStream(id, trackIds = listOf(trackId))
        @Suppress("UNCHECKED_CAST")
        val tracks = MediaStream::class.java.getDeclaredField("audioTracks")
            .also { it.isAccessible = true }
            .get(stream) as MutableList<AudioTrack>
        tracks.forEach { every { it.state() } returns MediaStreamTrack.State.LIVE }
        every { stream.removeTrack(any<AudioTrack>()) } answers { tracks.remove(firstArg<AudioTrack>()) }
        every { stream.addTrack(any<AudioTrack>()) } answers { tracks.add(firstArg<AudioTrack>()) }
        return stream
    }

    protected class FakeNetworkMonitor : NetworkChangeMonitor {
        private var onChange: ((String) -> Unit)? = null
        override fun start(onChange: (String) -> Unit) {
            this.onChange = onChange
        }
        override fun stop() {
            onChange = null
        }
        fun change(reason: String) {
            onChange?.invoke(reason)
        }
    }
}
