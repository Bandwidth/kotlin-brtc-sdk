package com.bandwidth.rtc

import android.Manifest
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.OfferSdpResult
import com.bandwidth.rtc.signaling.rpc.RecoverSessionParams
import com.bandwidth.rtc.signaling.rpc.RecoverSessionResult
import com.bandwidth.rtc.signaling.rpc.SdpOffer
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.CallStatsSnapshot
import com.bandwidth.rtc.types.EndpointType
import com.bandwidth.rtc.types.HangupResult
import com.bandwidth.rtc.types.OutboundConnectionResult
import com.bandwidth.rtc.types.RtcAuthParams
import com.bandwidth.rtc.types.RtcOptions
import com.bandwidth.rtc.types.RtcStream
import com.bandwidth.rtc.types.StreamRecoveredEvent
import com.bandwidth.rtc.util.LogLevel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "BRTC-PROOF"
private const val CALL_STREAM_ID = "call-1"

/**
 * End-to-end device proof of session recovery (parity matrix section 3, P-a..P-d).
 *
 * The real BandwidthRTC builds its own MixingAudioDevice and PeerConnectionManager (the internal
 * constructor with peerConnectionManager = null). Only the signaling is faked: [FakeGateway] plays
 * the gateway in-process with its own PeerConnectionFactory and real peer connections, so the SDK's
 * peers negotiate and carry RTP over loopback exactly as they would against a pod. A socket close
 * with 1006 stands in for the lost pod; the fake then answers the recovery connect from "another
 * pod" with brand new peers that send a new track under the same stream id.
 *
 * Every checked value is logged under [TAG] so `adb logcat -s BRTC-PROOF` is the evidence.
 */
@RunWith(AndroidJUnit4::class)
class RecoveryDeviceProofInstrumentedTest {

    @get:Rule
    val microphone: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    private lateinit var gateway: FakeGateway
    private var brtc: BandwidthRTC? = null

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions()
        )
        gateway = FakeGateway(PeerConnectionFactory.builder().createPeerConnectionFactory())
    }

    @After
    fun tearDown() {
        runCatching { runBlocking { brtc?.disconnect() } }
        gateway.dispose()
    }

    @Test
    fun aCallSurvivesALostConnectionThroughSessionRecovery() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sdk = BandwidthRTC(context, LogLevel.DEBUG, signaling = gateway, peerConnectionManager = null)
        brtc = sdk

        val available = Collections.synchronizedList(mutableListOf<RtcStream>())
        val unavailable = Collections.synchronizedList(mutableListOf<String>())
        val recovered = Collections.synchronizedList(mutableListOf<StreamRecoveredEvent>())
        val streamAvailable = CountDownLatch(1)
        val streamRecovered = CountDownLatch(1)
        val remoteLevels = RemoteLevelRecorder()
        sdk.onStreamAvailable = { stream ->
            available.add(stream)
            streamAvailable.countDown()
        }
        sdk.onStreamUnavailable = { id ->
            unavailable.add(id)
        }
        sdk.onStreamRecovered = { event ->
            recovered.add(event)
            streamRecovered.countDown()
        }
        sdk.onRemoteAudioLevel = { samples ->
            remoteLevels.record(samples)
        }

        // ---- The call ----
        val published = runBlocking {
            sdk.connect(RtcAuthParams(endpointToken = "device-proof-token"), RtcOptions())
            sdk.publish(audio = true)
        }
        Log.i(TAG, "connected=${sdk.isConnected} published=${published.streamId}")
        assertTrue("onStreamAvailable for $CALL_STREAM_ID", streamAvailable.await(20, TimeUnit.SECONDS))
        val callStream = available.single()
        val callMediaStream = callStream.mediaStream
        val trackBefore = callMediaStream.audioTracks.single().id()
        Log.i(TAG, "before loss: stream=${callStream.streamId} track=$trackBefore gwTrack=${gateway.currentSubscribeTrackId}")
        assertEquals(CALL_STREAM_ID, callStream.streamId)

        val beforeRise = bytesReceivedRise(sdk, "before loss")
        assertTrue("bytesReceived rises before the loss: $beforeRise", beforeRise.second > beforeRise.first)

        // ---- The loss: the socket closes with 1006 and the old pod's peers are gone ----
        val oldPeers = gateway.currentPeers()
        val oldGatewayTrackId = gateway.currentSubscribeTrackId
        gateway.markLoss()
        gateway.fire("close", "1006")
        oldPeers.forEach { it.dispose() }
        Log.i(TAG, "loss: fired close 1006, disposed ${oldPeers.size} old gateway peers (old gwTrack=$oldGatewayTrackId)")

        assertTrue("onStreamRecovered within 30s", streamRecovered.await(30, TimeUnit.SECONDS))
        // Lets any late onStreamAvailable/onStreamUnavailable land before they are counted
        Thread.sleep(500)
        val newGatewayTrackId = gateway.currentSubscribeTrackId

        // ---- P-a: the recovery connect and its RPCs ----
        val calls = gateway.callsSinceLoss()
        Log.i(TAG, "P-a rpc log after loss: $calls")
        val recoverConnect = calls.indexOf("connect(recover=1)")
        val firstRpcAfter = calls.drop(recoverConnect + 1).firstOrNull { it != "onEvent" }
        val offersAfter = calls.count { it.startsWith("offerSdp") }
        val prefsAfter = calls.count { it.startsWith("setMediaPreferences") }
        val params = gateway.recoverParams.singleOrNull()
        Log.i(
            TAG,
            "P-a connect(recover=1) at=$recoverConnect firstRpcAfter=$firstRpcAfter offerSdpAfter=$offersAfter " +
                "setMediaPreferencesAfter=$prefsAfter recoverParams=$params published=${published.streamId}"
        )
        assertTrue("connect with recoverAttempt=1 after the loss", recoverConnect >= 0)
        assertEquals("recoverSession is the first RPC on the recovery connect", "recoverSession", firstRpcAfter)
        assertNotNull("exactly one recoverSession", params)
        assertEquals(1, params!!.attempt)
        assertEquals(listOf(published.streamId), params.publishStreamIds)
        val subscribeRef = params.subscribeStreams.singleOrNull { it.streamId == CALL_STREAM_ID }
        assertNotNull("subscribeStreams holds $CALL_STREAM_ID: ${params.subscribeStreams}", subscribeRef)
        assertTrue("subscribe ref has a mid: $subscribeRef", subscribeRef!!.mid.isNotEmpty())
        assertEquals("exactly one offerSdp after recovery", 1, offersAfter)
        assertEquals("no setMediaPreferences after the loss", 0, prefsAfter)
        Log.i(TAG, "P-a PASS")

        // ---- P-b: what the application was told ----
        Log.i(
            TAG,
            "P-b onStreamAvailable=${available.size} onStreamUnavailable=${unavailable.size} " +
                "onStreamRecovered=${recovered.size} recoveredIds=${recovered.map { it.streamId }}"
        )
        assertEquals("onStreamAvailable still once", 1, available.size)
        assertEquals("no onStreamUnavailable", 0, unavailable.size)
        assertEquals("onStreamRecovered exactly once", 1, recovered.size)
        assertEquals(CALL_STREAM_ID, recovered.single().streamId)
        Log.i(TAG, "P-b PASS")

        // ---- P-c: the application's objects carry the new track ----
        val event = recovered.single()
        val tracksNow = event.stream.mediaStream.audioTracks.map { it.id() to it.state() }
        Log.i(
            TAG,
            "P-c stream same=${event.stream === callStream} mediaStream same=${event.stream.mediaStream === callMediaStream} " +
                "tracks=$tracksNow newGwTrack=$newGatewayTrackId trackIds=${event.trackIds}"
        )
        assertSame("the same RtcStream object", callStream, event.stream)
        assertSame("the same MediaStream object", callMediaStream, event.stream.mediaStream)
        assertEquals("one audio track", 1, tracksNow.size)
        assertEquals("the gateway's new track", newGatewayTrackId, tracksNow.single().first)
        assertEquals(MediaStreamTrack.State.LIVE, tracksNow.single().second)
        assertEquals("trackIds maps old to new", mapOf(trackBefore to newGatewayTrackId), event.trackIds)
        assertFalse("the new track is not the old one", trackBefore == newGatewayTrackId)
        Log.i(TAG, "P-c PASS")

        // ---- P-d: media flows again, and what reaches onRemoteAudioLevel ----
        remoteLevels.reset()
        val afterRise = bytesReceivedRise(sdk, "after recovery")
        // Gives a playout tap, if there is one, time to deliver more chunks
        Thread.sleep(1_000)
        val levels = remoteLevels.summary()
        Log.i(TAG, "P-d bytesReceived ${afterRise.first} -> ${afterRise.second}")
        Log.i(
            TAG,
            "P-d onRemoteAudioLevel after recovery: total=${levels.total} fromGetCallStats=${levels.fromStats} " +
                "other=${levels.other} otherMaxAbs=${levels.otherMaxAbs} statsLevelMax=${levels.statsLevelMax} " +
                "threads=${levels.threads}"
        )
        assertTrue("bytesReceived rises after recovery: $afterRise", afterRise.second > afterRise.first)
        Log.i(TAG, "P-d bytes PASS")
        // The emulator's mic is silent, so the samples may be zero; only the invocation is asserted.
        // getCallStats() itself synthesises a 9600-sample array of the stats audioLevel
        // (BandwidthRTC.kt getCallStats), so those calls are not the playout path and are excluded.
        assertTrue(
            "onRemoteAudioLevel from the MixingAudioDevice playout path after recovery (other=${levels.other})",
            levels.other > 0
        )
        Log.i(TAG, "P-d playout PASS")
    }

    /** Two getCallStats reads ~2 s apart; returns their bytesReceived. */
    private fun bytesReceivedRise(sdk: BandwidthRTC, label: String): kotlin.Pair<Int, Int> {
        Thread.sleep(1_000)
        val first = readStats(sdk, null)
        Thread.sleep(2_000)
        val second = readStats(sdk, first)
        Log.i(
            TAG,
            "$label stats: bytesReceived ${first.bytesReceived} -> ${second.bytesReceived}, " +
                "packetsReceived ${first.packetsReceived} -> ${second.packetsReceived}, " +
                "bytesSent ${first.bytesSent} -> ${second.bytesSent}, codec=${second.codec}"
        )
        return kotlin.Pair(first.bytesReceived, second.bytesReceived)
    }

    private fun readStats(sdk: BandwidthRTC, previous: CallStatsSnapshot?): CallStatsSnapshot {
        val latch = CountDownLatch(1)
        var result: CallStatsSnapshot? = null
        sdk.getCallStats(previous) { snapshot ->
            result = snapshot
            latch.countDown()
        }
        assertTrue("getCallStats completes", latch.await(5, TimeUnit.SECONDS))
        return result!!
    }

    // -------------------------------------------------------------------------
    // onRemoteAudioLevel bookkeeping
    // -------------------------------------------------------------------------

    private class LevelSummary(
        val total: Int,
        val fromStats: Int,
        val other: Int,
        val otherMaxAbs: Float,
        val statsLevelMax: Float,
        val threads: Set<String>
    )

    /**
     * Splits onRemoteAudioLevel calls by source. getCallStats() calls it with FloatArray(9600) filled
     * with one value (the stats audioLevel); anything else would come from the audio device.
     */
    private class RemoteLevelRecorder {
        private val lock = Any()
        private var total = 0
        private var fromStats = 0
        private var other = 0
        private var otherMaxAbs = 0f
        private var statsLevelMax = 0f
        private val threads = mutableSetOf<String>()

        fun record(samples: FloatArray) {
            var maxAbs = 0f
            for (s in samples) {
                val abs = if (s < 0) -s else s
                if (abs > maxAbs) {
                    maxAbs = abs
                }
            }
            val synthesised = samples.size == 9600 && samples.all { it == samples[0] }
            synchronized(lock) {
                total++
                threads.add(Thread.currentThread().name)
                if (synthesised) {
                    fromStats++
                    statsLevelMax = maxOf(statsLevelMax, maxAbs)
                } else {
                    other++
                    otherMaxAbs = maxOf(otherMaxAbs, maxAbs)
                }
            }
        }

        fun reset() {
            synchronized(lock) {
                total = 0
                fromStats = 0
                other = 0
                otherMaxAbs = 0f
                statsLevelMax = 0f
                threads.clear()
            }
        }

        fun summary(): LevelSummary = synchronized(lock) {
            LevelSummary(total, fromStats, other, otherMaxAbs, statsLevelMax, threads.toSet())
        }
    }

    // -------------------------------------------------------------------------
    // The gateway, in-process, with real peer connections
    // -------------------------------------------------------------------------

    private class FakeGateway(private val factory: PeerConnectionFactory) : SignalingClientInterface {
        private val handlers = ConcurrentHashMap<String, (String) -> Unit>()
        private val calls = Collections.synchronizedList(mutableListOf<String>())
        private val lossIndex = AtomicInteger(-1)
        val recoverParams: MutableList<RecoverSessionParams> = Collections.synchronizedList(mutableListOf())

        private val lock = Any()
        private var gwPublish: PeerConnection? = null
        private var gwSubscribe: PeerConnection? = null
        private val allPeers = mutableListOf<PeerConnection>()
        private val sources = mutableListOf<AudioSource>()
        private val tracks = mutableListOf<AudioTrack>()
        private var trackCounter = 0

        @Volatile
        var currentSubscribeTrackId: String? = null
            private set

        fun fire(method: String, data: String) {
            val handler = handlers[method] ?: error("no handler for $method")
            handler(data)
        }

        fun markLoss() {
            synchronized(calls) {
                lossIndex.set(calls.size)
            }
        }

        fun callsSinceLoss(): List<String> = synchronized(calls) {
            calls.drop(lossIndex.get().coerceAtLeast(0)).toList()
        }

        fun currentPeers(): List<PeerConnection> = synchronized(lock) {
            listOfNotNull(gwPublish, gwSubscribe)
        }

        fun dispose() {
            synchronized(lock) {
                // Old peers were disposed by the test at the loss; only the current pair is live
                listOfNotNull(gwPublish, gwSubscribe).forEach { runCatching { it.dispose() } }
                gwPublish = null
                gwSubscribe = null
                tracks.forEach { runCatching { it.dispose() } }
                sources.forEach { runCatching { it.dispose() } }
            }
            factory.dispose()
        }

        // ---- SignalingClientInterface ----

        override suspend fun connect(authParams: RtcAuthParams, options: RtcOptions?, recoverAttempt: Int?) {
            calls.add(if (recoverAttempt == null) "connect" else "connect(recover=$recoverAttempt)")
        }

        override suspend fun disconnect() {
            calls.add("disconnect")
        }

        override fun closeWithoutLeave() {
            calls.add("closeWithoutLeave")
        }

        override suspend fun recoverSession(params: RecoverSessionParams): RecoverSessionResult {
            calls.add("recoverSession")
            recoverParams.add(params)
            // A different pod: new peers; the old ones are disposed by the test, not here
            val (publishOffer, subscribeOffer) = buildPeers()
            return RecoverSessionResult(
                endpointId = "endpoint-1",
                deviceId = "device-1",
                publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = publishOffer),
                subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = subscribeOffer),
                recovered = true
            )
        }

        override fun onEvent(method: String, handler: (String) -> Unit) {
            handlers[method] = handler
        }

        override fun removeEventHandler(method: String) {
            handlers.remove(method)
        }

        override suspend fun setMediaPreferences(autoAccept: Boolean): SetMediaPreferencesResult {
            calls.add("setMediaPreferences")
            val (publishOffer, subscribeOffer) = buildPeers()
            return SetMediaPreferencesResult(
                endpointId = "endpoint-1",
                deviceId = "device-1",
                publishSdpOffer = SdpOffer(peerType = "publish", sdpOffer = publishOffer),
                subscribeSdpOffer = SdpOffer(peerType = "subscribe", sdpOffer = subscribeOffer)
            )
        }

        override suspend fun offerSdp(sdpOffer: String, peerType: String): OfferSdpResult {
            calls.add("offerSdp($peerType)")
            check(peerType == "publish") { "unexpected offerSdp peerType $peerType" }
            val pc = synchronized(lock) { gwPublish } ?: error("no gateway publish peer")
            setDescription(pc, SessionDescription(SessionDescription.Type.OFFER, sdpOffer), local = false)
            setDescription(pc, create(pc, offer = false), local = true)
            return OfferSdpResult(sdpAnswer = pc.localDescription.description)
        }

        override suspend fun answerSdp(sdpAnswer: String, peerType: String) {
            calls.add("answerSdp($peerType)")
            val pc = synchronized(lock) {
                if (peerType == "publish") {
                    gwPublish
                } else {
                    gwSubscribe
                }
            } ?: error("no gateway $peerType peer")
            setDescription(pc, SessionDescription(SessionDescription.Type.ANSWER, sdpAnswer), local = false)
        }

        override suspend fun requestOutboundConnection(id: String, type: EndpointType): OutboundConnectionResult =
            throw UnsupportedOperationException("not part of the proof")

        override suspend fun hangupConnection(endpoint: String, type: EndpointType): HangupResult =
            throw UnsupportedOperationException("not part of the proof")

        override suspend fun acceptStream() {
            calls.add("acceptStream")
        }

        override suspend fun declineStream() {
            calls.add("declineStream")
        }

        // ---- Peers ----

        /**
         * A new publish peer (receives the SDK's audio) and subscribe peer (sends one new audio track
         * under [CALL_STREAM_ID]); returns their offers once ICE gathering is complete (no trickle).
         */
        private fun buildPeers(): kotlin.Pair<String, String> {
            val publishGathered = CountDownLatch(1)
            val subscribeGathered = CountDownLatch(1)
            val publish = factory.createPeerConnection(config(), GatheringObserver(publishGathered))!!
            val subscribe = factory.createPeerConnection(config(), GatheringObserver(subscribeGathered))!!
            publish.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
            )
            val source = factory.createAudioSource(MediaConstraints())
            val track = synchronized(lock) {
                sources.add(source)
                factory.createAudioTrack("gw-track-${++trackCounter}", source).also { tracks.add(it) }
            }
            subscribe.addTrack(track, listOf(CALL_STREAM_ID))

            setDescription(publish, create(publish, offer = true), local = true)
            setDescription(subscribe, create(subscribe, offer = true), local = true)
            assertTrue("gateway publish ICE gathering", publishGathered.await(10, TimeUnit.SECONDS))
            assertTrue("gateway subscribe ICE gathering", subscribeGathered.await(10, TimeUnit.SECONDS))

            synchronized(lock) {
                gwPublish = publish
                gwSubscribe = subscribe
                allPeers.add(publish)
                allPeers.add(subscribe)
                currentSubscribeTrackId = track.id()
            }
            return kotlin.Pair(publish.localDescription.description, subscribe.localDescription.description)
        }

        private fun config() = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        }

        private class GatheringObserver(private val gathered: CountDownLatch) : Observer() {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    gathered.countDown()
                }
            }
        }
    }

    private companion object {
        fun create(pc: PeerConnection, offer: Boolean): SessionDescription {
            val latch = CountDownLatch(1)
            var result: SessionDescription? = null
            var failure: String? = null
            val observer = object : SdpObserverAdapter() {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    result = sdp
                    latch.countDown()
                }

                override fun onCreateFailure(error: String?) {
                    failure = error
                    latch.countDown()
                }
            }
            if (offer) {
                pc.createOffer(observer, MediaConstraints())
            } else {
                pc.createAnswer(observer, MediaConstraints())
            }
            assertTrue("create description", latch.await(10, TimeUnit.SECONDS))
            return result ?: error("description not created: $failure")
        }

        fun setDescription(pc: PeerConnection, sdp: SessionDescription, local: Boolean) {
            val latch = CountDownLatch(1)
            var failure: String? = null
            val observer = object : SdpObserverAdapter() {
                override fun onSetSuccess() {
                    latch.countDown()
                }

                override fun onSetFailure(error: String?) {
                    failure = error
                    latch.countDown()
                }
            }
            if (local) {
                pc.setLocalDescription(observer, sdp)
            } else {
                pc.setRemoteDescription(observer, sdp)
            }
            assertTrue("set description", latch.await(10, TimeUnit.SECONDS))
            if (failure != null) {
                error("set ${if (local) "local" else "remote"} ${sdp.type} failed: $failure")
            }
        }
    }

    private open class SdpObserverAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }

    private open class Observer : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
        override fun onIceCandidate(candidate: IceCandidate?) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(dataChannel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
    }
}
