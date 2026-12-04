package com.bandwidth.rtc

import android.Manifest
import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.AnswerSdpParams
import com.bandwidth.rtc.signaling.rpc.JsonRpcIncoming
import com.bandwidth.rtc.signaling.rpc.OfferSdpParams
import com.bandwidth.rtc.signaling.rpc.OfferSdpResult
import com.bandwidth.rtc.signaling.rpc.RecoverSessionParams
import com.bandwidth.rtc.signaling.rpc.RecoverSessionResult
import com.bandwidth.rtc.signaling.rpc.SdpOffer
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.BandwidthRTCError
import com.bandwidth.rtc.types.CallStatsSnapshot
import com.bandwidth.rtc.types.EndpointType
import com.bandwidth.rtc.types.HangupResult
import com.bandwidth.rtc.types.OutboundConnectionResult
import com.bandwidth.rtc.types.RtcAuthParams
import com.bandwidth.rtc.types.RtcOptions
import com.bandwidth.rtc.types.RtcStream
import com.bandwidth.rtc.types.StreamRecoveredEvent
import com.bandwidth.rtc.util.LogLevel
import com.bandwidth.rtc.webrtc.PeerConnectionManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.AudioTrackSink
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
import java.nio.ByteOrder
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level

private const val TAG = "BRTC-PROOF"
private const val CALL_STREAM_ID = "call-1"

/** What the gateway's ready carries for the test session. */
private const val READY_PARAMS = """{"endpointId":"endpoint-1","deviceId":"device-1"}"""

/**
 * End-to-end device proof of session recovery (checks P-a..P-d).
 *
 * The real BandwidthRTC builds its own MixingAudioDevice and PeerConnectionManager (the internal
 * constructor with peerConnectionManager = null). Only the signaling is faked: [FakeGateway] plays
 * the gateway in-process with its own PeerConnectionFactory and real peer connections, so the SDK's
 * peers negotiate and carry RTP over loopback exactly as they would against a real server. A socket
 * close with 1006 stands in for the lost connection; the fake then answers the recovery connect
 * with brand new peers that send a new track under the same stream id.
 *
 * Every checked value is logged under [TAG] so `adb logcat -s BRTC-PROOF` is the evidence.
 */
@RunWith(AndroidJUnit4::class)
class RecoveryDeviceProofInstrumentedTest {

    @get:Rule
    val microphone: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    private lateinit var gateway: FakeGateway
    private var brtc: BandwidthRTC? = null
    private var webSocketGateway: WebSocketGateway? = null

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions()
        )
        gateway = FakeGateway(PeerConnectionFactory.builder().createPeerConnectionFactory())
    }

    /** Set by a test that left WebRTC's thread and an SDK thread waiting for each other: nothing can be torn down. */
    @Volatile
    private var wedged = false

    @After
    fun tearDown() {
        if (wedged) {
            Log.i(TAG, "teardown skipped: the SDK is wedged and would block it")
            return
        }
        PeerConnectionManager.beforePublishAddTrack = null
        PeerConnectionManager.onDataChannelStateChange = null
        runCatching { runBlocking { brtc?.disconnect() } }
        webSocketGateway?.shutdown()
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
        assertTrue("bytesReceived rises before the loss: $beforeRise", beforeRise.received1 > beforeRise.received0)
        // Logged only, as the baseline for the post-recovery check in P-d
        sampleTrack(callMediaStream.audioTracks.single(), "before loss")

        // The audio route the app chose stays through a recovery (the customer's requirement Q-5
        // in PR #25: "Android Telecom audio routing stay intact across the reconnect"). The
        // speaker stands in for a route an app or Telecom picked: on API 31+ it is the
        // communication device, below that the speakerphone flag.
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        sdk.setSpeakerphoneOn(true)
        val routingBefore = audioRouting(audio)
        Log.i(TAG, "routing before the loss: $routingBefore")
        assertEquals("MODE_IN_COMMUNICATION before the loss", AudioManager.MODE_IN_COMMUNICATION, audio.mode)

        // ---- The loss: the socket closes with 1006 and the old peers are gone ----
        val oldPeers = gateway.currentPeers()
        val oldGatewayTrackId = gateway.currentSubscribeTrackId
        gateway.markLoss()
        gateway.fire("close", "1006")
        gateway.disposePeers(oldPeers)
        Log.i(TAG, "loss: fired close 1006, disposed ${oldPeers.size} old gateway peers (old gwTrack=$oldGatewayTrackId)")

        assertTrue("onStreamRecovered within 30s", streamRecovered.await(30, TimeUnit.SECONDS))
        // Lets any late onStreamAvailable/onStreamUnavailable land before they are counted
        Thread.sleep(500)
        val newGatewayTrackId = gateway.currentSubscribeTrackId

        // ---- P-a: the recovery connect and its RPCs ----
        awaitRepublishOffer("P-a")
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
        // Audio mode, communication device and speakerphone exactly as before the loss: a
        // recovery closes only the peer connections, never the audio device
        val routingAfter = audioRouting(audio)
        Log.i(TAG, "routing after the recovery: $routingAfter")
        assertEquals("audio mode and route unchanged across the recovery", routingBefore, routingAfter)
        Log.i(TAG, "routing PASS")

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

        // ---- P-d: media flows again and decoded audio reaches the track the facade holds ----
        val afterRise = bytesReceivedRise(sdk, "after recovery")
        Log.i(TAG, "P-d bytesReceived ${afterRise.received0} -> ${afterRise.received1}, bytesSent ${afterRise.sent0} -> ${afterRise.sent1}")
        assertTrue("bytesReceived rises after recovery: $afterRise", afterRise.received1 > afterRise.received0)
        // The republished local track reaches the new peers: the SDK sends again after the recovery
        assertTrue("bytesSent rises after recovery: $afterRise", afterRise.sent1 > afterRise.sent0)
        Log.i(TAG, "P-d bytes PASS")
        // onRemoteAudioLevel has no playout tap (MixingAudioDevice never invokes it), so a test-only
        // sink on the facade's new track is the evidence that decoded audio reaches it. The emulator's
        // mic is silent, so the samples may be zero: only the delivery is asserted.
        val sinkAfter = sampleTrack(event.stream.mediaStream.audioTracks.single(), "P-d after recovery")
        assertTrue("decoded audio reaches the facade's new track after recovery: $sinkAfter", sinkAfter.calls > 0)
        Log.i(TAG, "P-d sink PASS")
    }

    /**
     * The attempt count belongs to the session, not to one recovery (R-50/R-92): a second
     * loss after a successful recovery connects with recover=2 and presents attempt=2.
     */
    @Test
    fun aSecondLossInTheSameSessionKeepsCountingRecoverN() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sdk = BandwidthRTC(context, LogLevel.DEBUG, signaling = gateway, peerConnectionManager = null)
        brtc = sdk

        val available = Collections.synchronizedList(mutableListOf<RtcStream>())
        val unavailable = Collections.synchronizedList(mutableListOf<String>())
        val recovered = Collections.synchronizedList(mutableListOf<StreamRecoveredEvent>())
        sdk.onStreamAvailable = { stream ->
            available.add(stream)
        }
        sdk.onStreamUnavailable = { id ->
            unavailable.add(id)
        }
        sdk.onStreamRecovered = { event ->
            recovered.add(event)
        }

        // ---- The call ----
        val published = runBlocking {
            sdk.connect(RtcAuthParams(endpointToken = "device-proof-token"), RtcOptions())
            sdk.publish(audio = true)
        }
        assertTrue("onStreamAvailable for $CALL_STREAM_ID", awaitSize(available, 1, 20))
        val callStream = available.single()
        Log.i(TAG, "2L call: published=${published.streamId} stream=${callStream.streamId} track=${callStream.mediaStream.audioTracks.single().id()}")
        val beforeRise = bytesReceivedRise(sdk, "2L before loss 1")
        assertTrue("bytesReceived rises before the first loss: $beforeRise", beforeRise.received1 > beforeRise.received0)

        // ---- Loss 1 and its recovery ----
        loseConnection("2L loss 1")
        assertTrue("first onStreamRecovered within 30s", awaitSize(recovered, 1, 30))
        awaitRepublishOffer("2L loss 1")
        val calls1 = gateway.callsSinceLoss()
        val params1 = gateway.recoverParams.getOrNull(0)
        Log.i(TAG, "2L loss 1 rpc log: $calls1")
        Log.i(TAG, "2L loss 1 recoverSession: $params1 track=${callStream.mediaStream.audioTracks.map { it.id() }}")
        val rise1 = bytesReceivedRise(sdk, "2L after recovery 1")

        // ---- Loss 2, in the same session, and its recovery ----
        loseConnection("2L loss 2")
        assertTrue("second onStreamRecovered within 30s", awaitSize(recovered, 2, 30))
        // Lets any late onStreamAvailable/onStreamUnavailable land before they are counted
        Thread.sleep(500)
        awaitRepublishOffer("2L loss 2")
        val calls2 = gateway.callsSinceLoss()
        val params2 = gateway.recoverParams.getOrNull(1)
        val rise2 = bytesReceivedRise(sdk, "2L after recovery 2")
        val connect2 = calls2.firstOrNull { it.startsWith("connect") }
        Log.i(TAG, "2L loss 2 rpc log: $calls2")
        Log.i(TAG, "2L loss 2 connect=$connect2 recoverSession=$params2")
        Log.i(
            TAG,
            "2L events: onStreamAvailable=${available.size} onStreamUnavailable=${unavailable.size} " +
                "onStreamRecovered=${recovered.size} sameFacade=${recovered.map { it.stream === callStream }} " +
                "trackIds=${recovered.map { it.trackIds }} tracksNow=${callStream.mediaStream.audioTracks.map { "${it.id()}:${it.state()}" }}"
        )

        // Everything is logged above, so a failure here still leaves the full evidence
        assertEquals("loss 1 connects with recover=1", "connect(recover=1)", calls1.firstOrNull { it.startsWith("connect") })
        assertEquals("loss 1 recoverSession attempt", 1, params1?.attempt)
        assertEquals("loss 2 connects with recover=2", "connect(recover=2)", connect2)
        assertEquals("loss 2 recoverSession attempt", 2, params2?.attempt)
        Log.i(TAG, "2L recover=N PASS")
        assertEquals("onStreamRecovered fires twice", 2, recovered.size)
        assertTrue("the same facade both times", recovered.all { it.stream === callStream })
        assertEquals("onStreamAvailable stays at 1", 1, available.size)
        assertEquals("no onStreamUnavailable", 0, unavailable.size)
        Log.i(TAG, "2L events PASS")
        assertTrue("bytesReceived rises after recovery 1: $rise1", rise1.received1 > rise1.received0)
        assertTrue("bytesReceived rises after recovery 2: $rise2", rise2.received1 > rise2.received0)
        Log.i(TAG, "2L bytes PASS")
    }

    /**
     * Two call streams, each on its own track of the gateway's subscribe peer. One recovery must bring
     * both back onto the application's existing objects and tell the application once per stream.
     */
    @Test
    fun twoCallStreamsBothComeBackOnTheirFacadesAfterOneRecovery() {
        gateway.streamIds = listOf("call-1", "call-2")
        val call = startCall("2S", gateway, streams = 2)
        val byId = call.available.associateBy { it.streamId }
        val mediaById = byId.mapValues { it.value.mediaStream }
        val tracksBefore = byId.mapValues { it.value.mediaStream.audioTracks.single().id() }
        Log.i(TAG, "2S before loss: streams=${byId.keys} tracks=$tracksBefore gwTracks=${gateway.currentSubscribeTrackIds()}")
        val before = bytesReceivedRise(call.sdk, "2S before loss")
        assertTrue("bytesReceived rises before the loss: $before", before.received1 > before.received0)

        loseConnection("2S loss")
        awaitSize(call.recovered, 2, 30)
        awaitRecovery("2S")
        val gwTracks = gateway.currentSubscribeTrackIds()
        val params = gateway.recoverParams.singleOrNull()
        val after = bytesReceivedRise(call.sdk, "2S after recovery")
        val perStream = call.recovered.groupingBy { it.streamId }.eachCount()
        val sameFacade = call.recovered.associate { it.streamId to (it.stream === byId[it.streamId]) }
        val sameMedia = call.recovered.associate { it.streamId to (it.stream.mediaStream === mediaById[it.streamId]) }
        val tracksNow = byId.mapValues { (_, stream) -> stream.mediaStream.audioTracks.map { "${it.id()}:${it.state()}" } }
        Log.i(TAG, "2S recoverSession subscribeStreams=${params?.subscribeStreams}")
        Log.i(
            TAG,
            "2S events: onStreamAvailable=${call.available.size} onStreamUnavailable=${call.unavailable.size} " +
                "onStreamRecovered=${call.recovered.size} perStream=$perStream sameFacade=$sameFacade sameMediaStream=$sameMedia " +
                "trackIds=${call.recovered.associate { it.streamId to it.trackIds }} tracksNow=$tracksNow gwTracks=$gwTracks"
        )

        assertEquals("no second onStreamAvailable", 2, call.available.size)
        assertEquals("no onStreamUnavailable", 0, call.unavailable.size)
        assertEquals("onStreamRecovered once per stream", mapOf("call-1" to 1, "call-2" to 1), perStream)
        assertEquals(
            "recoverSession presents both streams",
            setOf("call-1", "call-2"),
            params?.subscribeStreams?.map { it.streamId }?.toSet()
        )
        for (streamId in listOf("call-1", "call-2")) {
            val event = call.recovered.single { it.streamId == streamId }
            val facade = byId.getValue(streamId)
            assertSame("$streamId: the same RtcStream", facade, event.stream)
            assertSame("$streamId: the same MediaStream", mediaById.getValue(streamId), event.stream.mediaStream)
            val track = facade.mediaStream.audioTracks.single()
            assertEquals("$streamId: the gateway's new track", gwTracks.getValue(streamId), track.id())
            assertEquals("$streamId: LIVE", MediaStreamTrack.State.LIVE, track.state())
            assertEquals("$streamId: trackIds old to new", mapOf(tracksBefore.getValue(streamId) to track.id()), event.trackIds)
        }
        Log.i(TAG, "2S events PASS")
        assertTrue("bytesReceived rises after recovery: $after", after.received1 > after.received0)
        Log.i(TAG, "2S bytes PASS")
    }

    /**
     * The first recovery connect is refused (HTTP 503 before the upgrade); the next one, about the
     * attempt interval later, succeeds and the call comes back on the same facade.
     */
    @Test
    fun recoverySucceedsOnALaterAttemptAfterAFailedConnect() {
        gateway.failConnectForRecover = setOf(1)
        val call = startCall("LA", gateway)
        val facade = call.available.single()
        val media = facade.mediaStream
        val before = bytesReceivedRise(call.sdk, "LA before loss")
        assertTrue("bytesReceived rises before the loss: $before", before.received1 > before.received0)

        loseConnection("LA loss")
        awaitSize(call.recovered, 1, 30)
        awaitRecovery("LA")
        val calls = gateway.callsSinceLoss()
        val recoveryConnects = gateway.connects.filter { it.first.startsWith("connect(recover=") }
        val gapMs = if (recoveryConnects.size >= 2) {
            recoveryConnects[1].second - recoveryConnects[0].second
        } else {
            -1L
        }
        val after = bytesReceivedRise(call.sdk, "LA after recovery")
        Log.i(TAG, "LA rpc log after loss: $calls")
        Log.i(
            TAG,
            "LA recovery connects=${recoveryConnects.map { it.first }} gapMs=$gapMs " +
                "recoverSession=${gateway.recoverParams.map { it.attempt }}"
        )
        Log.i(
            TAG,
            "LA events: onStreamAvailable=${call.available.size} onStreamUnavailable=${call.unavailable.size} " +
                "onStreamRecovered=${call.recovered.size} sameFacade=${call.recovered.map { it.stream === facade }} " +
                "sameMediaStream=${call.recovered.map { it.stream.mediaStream === media }} " +
                "tracksNow=${media.audioTracks.map { "${it.id()}:${it.state()}" }} gwTrack=${gateway.currentSubscribeTrackId}"
        )

        assertEquals(
            "recover=1 is refused, then recover=2",
            listOf("connect(recover=1)", "connect(recover=2)"),
            recoveryConnects.map { it.first }
        )
        // RtcOptions.recoveryAttemptIntervalMs is 1 s by default
        assertTrue("about 1 s between the attempts: ${gapMs}ms", gapMs in 900L..3_000L)
        assertEquals("recoverSession only on the attempt that connected", listOf(2), gateway.recoverParams.map { it.attempt })
        Log.i(TAG, "LA attempts PASS")
        assertEquals("onStreamRecovered once", 1, call.recovered.size)
        assertSame("the same RtcStream", facade, call.recovered.single().stream)
        assertSame("the same MediaStream", media, call.recovered.single().stream.mediaStream)
        assertEquals("no second onStreamAvailable", 1, call.available.size)
        assertEquals("no onStreamUnavailable", 0, call.unavailable.size)
        assertEquals("the gateway's new track, LIVE", listOf("${gateway.currentSubscribeTrackId}:LIVE"), media.audioTracks.map { "${it.id()}:${it.state()}" })
        Log.i(TAG, "LA events PASS")
        assertTrue("bytesReceived rises after recovery: $after", after.received1 > after.received0)
        Log.i(TAG, "LA bytes PASS")
    }

    /**
     * The recovery's subscribe peer sends the stream on the same msid track id as before
     * ("gw-track-1"). It is still a new track on a new peer connection, so the facade must swap to it.
     */
    @Test
    fun aRecoveryThatRepeatsTheMsidTrackIdStillSwapsTheTrack() {
        gateway.reuseTrackIdsOnRecovery = true
        val call = startCall("RT", gateway)
        val facade = call.available.single()
        val media = facade.mediaStream
        val oldTrack = media.audioTracks.single()
        val before = bytesReceivedRise(call.sdk, "RT before loss")
        assertTrue("bytesReceived rises before the loss: $before", before.received1 > before.received0)

        loseConnection("RT loss")
        // Not asserted here: whether it fires at all is part of what this test checks
        awaitSize(call.recovered, 1, 15)
        awaitRecovery("RT")
        val tracks = media.audioTracks.toList()
        // A track the facade still holds may already be disposed, so every read here is guarded
        val trackStates = tracks.map { describeTrack(it) }
        Log.i(
            TAG,
            "RT after recovery: gwTrack=${gateway.currentSubscribeTrackId} facade tracks=$trackStates " +
                "sameJavaTrackObjectAsBefore=${tracks.map { it === oldTrack }}"
        )
        val usable = tracks.size == 1 && runCatching { tracks.single().id() }.isSuccess
        val sink = if (usable) {
            sampleTrack(tracks.single(), "RT after recovery")
        } else {
            null
        }
        val after = bytesReceivedRise(call.sdk, "RT after recovery")
        Log.i(
            TAG,
            "RT events: onStreamAvailable=${call.available.size} onStreamUnavailable=${call.unavailable.size} " +
                "onStreamRecovered=${call.recovered.size} trackIds=${call.recovered.map { it.trackIds }} " +
                "sameFacade=${call.recovered.map { it.stream === facade }} rpc=${gateway.callsSinceLoss()}"
        )

        assertEquals("onStreamRecovered once", 1, call.recovered.size)
        assertSame("the same RtcStream", facade, call.recovered.single().stream)
        assertEquals("trackIds maps the repeated id onto itself", mapOf("gw-track-1" to "gw-track-1"), call.recovered.single().trackIds)
        assertEquals("one track on the facade", 1, tracks.size)
        assertEquals("the facade's track is LIVE", "gw-track-1:LIVE", trackStates.single())
        Log.i(TAG, "RT events PASS")
        assertTrue("decoded audio reaches the facade's track: $sink", (sink?.calls ?: 0) > 0)
        assertTrue("bytesReceived rises after recovery: $after", after.received1 > after.received0)
        Log.i(TAG, "RT audio PASS")
    }

    /**
     * The same call and recovery through the SDK's own SignalingClient and OkHttp WebSocket, against
     * a MockWebServer WebSocket gateway backed by the in-process gateway peers. Checks what the
     * gateway sees on the wire (R-94: the token never reaches the log).
     */
    @Test
    fun aRecoveryThroughTheRealSignalingClientOverAWebSocket() {
        val token = "proof-token-${UUID.randomUUID()}"
        val ws = WebSocketGateway(gateway)
        webSocketGateway = ws
        val url = ws.start()
        Log.i(TAG, "WS gateway at $url")
        val call = startCall("WS", signaling = null, options = RtcOptions(websocketUrl = url), token = token)
        val facade = call.available.single()
        val media = facade.mediaStream
        val trackBefore = media.audioTracks.single().id()
        val before = bytesReceivedRise(call.sdk, "WS before loss")
        assertTrue("bytesReceived rises before the loss: $before", before.received1 > before.received0)

        // The loss: the server closes the socket with 1001 (going away) and the old peers
        // are gone
        val oldPeers = gateway.currentPeers()
        gateway.markLoss()
        ws.dropCurrentSocket()
        gateway.disposePeers(oldPeers)
        Log.i(TAG, "WS loss: server closed the socket with 1001, disposed ${oldPeers.size} gateway peers")
        awaitSize(call.recovered, 1, 30)
        awaitRecovery("WS")

        val sockets = ws.sockets()
        val first = sockets.getOrNull(0)
        val second = sockets.getOrNull(1)
        val firstQuery = first?.let { Uri.parse("http://gateway${it.path}") }
        val secondQuery = second?.let { Uri.parse("http://gateway${it.path}") }
        for (socket in sockets) {
            Log.i(TAG, "WS socket ${socket.index}: ${socket.path.replace(token, "<token>")} messages=${socket.methods()}")
        }
        val tokenLines = logLinesContaining(token)
        // Positive control: the same read must see the SDK's own lines, or "no token" proves nothing.
        // SignalingClient logs the uniqueId (not the token) on every connect.
        val uniqueId = firstQuery?.getQueryParameter("uniqueId").orEmpty()
        val uniqueIdLines = if (uniqueId.isEmpty()) {
            emptyList()
        } else {
            logLinesContaining(uniqueId)
        }
        Log.i(
            TAG,
            "WS token in logcat: ${tokenLines.size} line(s)${tokenLines.take(3).map { it.replace(token, "<token>") }}; " +
                "control: uniqueId in ${uniqueIdLines.size} line(s)"
        )

        // P-a over the wire
        assertEquals("two sockets: the call and one recovery", 2, sockets.size)
        assertEquals("the first connect has no recover param", null, firstQuery!!.getQueryParameter("recover"))
        assertEquals("the recovery connect has recover=1", "1", secondQuery!!.getQueryParameter("recover"))
        assertEquals(
            "the same uniqueId on both connects",
            firstQuery.getQueryParameter("uniqueId"),
            secondQuery.getQueryParameter("uniqueId")
        )
        assertTrue("uniqueId present", !firstQuery.getQueryParameter("uniqueId").isNullOrEmpty())
        assertEquals("recoverSession is the first message on the recovery socket", "recoverSession", second.methods().firstOrNull())
        assertEquals("recoverSession attempt", listOf(1), gateway.recoverParams.map { it.attempt })
        assertTrue("the logcat read sees the SDK's lines (uniqueId)", uniqueIdLines.isNotEmpty())
        assertEquals("R-94: the endpoint token is never logged", emptyList<String>(), tokenLines)
        Log.i(TAG, "WS wire PASS")

        // P-b and P-c, as in the fake-signaling proof
        val tracksNow = media.audioTracks.map { describeTrack(it) }
        Log.i(
            TAG,
            "WS events: onStreamAvailable=${call.available.size} onStreamUnavailable=${call.unavailable.size} " +
                "onStreamRecovered=${call.recovered.size} sameFacade=${call.recovered.map { it.stream === facade }} " +
                "sameMediaStream=${call.recovered.map { it.stream.mediaStream === media }} tracks=$tracksNow " +
                "gwTrack=${gateway.currentSubscribeTrackId} trackIds=${call.recovered.map { it.trackIds }}"
        )
        assertEquals("onStreamAvailable still once", 1, call.available.size)
        assertEquals("no onStreamUnavailable", 0, call.unavailable.size)
        assertEquals("onStreamRecovered exactly once", 1, call.recovered.size)
        val event = call.recovered.single()
        assertSame("the same RtcStream", facade, event.stream)
        assertSame("the same MediaStream", media, event.stream.mediaStream)
        assertEquals("the gateway's new track, LIVE", listOf("${gateway.currentSubscribeTrackId}:LIVE"), tracksNow)
        assertEquals("trackIds maps old to new", mapOf(trackBefore to gateway.currentSubscribeTrackId), event.trackIds)
        Log.i(TAG, "WS events PASS")
        val after = bytesReceivedRise(call.sdk, "WS after recovery")
        assertTrue("bytesReceived rises after recovery: $after", after.received1 > after.received0)
        Log.i(TAG, "WS bytes PASS")
    }

    /**
     * Over a real WebSocket (R-42, R-90, R-92): the gateway refuses the first recoverSession, and
     * the SDK tries again after the pause with the same uniqueId and the next recover count, never
     * with a connect of its own; the second attempt is admitted and the call recovered. The
     * application hears nothing but the call coming back: no error, no ready, no stream ended.
     */
    @Test
    fun aRefusedRecoveryIsTriedAgainWithTheSameDeviceId() {
        val token = "proof-token-${UUID.randomUUID()}"
        val ws = WebSocketGateway(gateway)
        webSocketGateway = ws
        val url = ws.start()
        val call = startCall("RR", signaling = null, options = RtcOptions(websocketUrl = url), token = token)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        call.sdk.onError = { errors.add(it) }
        val readyCount = AtomicInteger(0)
        call.sdk.onReady = { readyCount.incrementAndGet() }

        gateway.refuseRecoveries = 1
        val oldPeers = gateway.currentPeers()
        gateway.markLoss()
        ws.dropCurrentSocket()
        gateway.disposePeers(oldPeers)
        Log.i(TAG, "RR loss: server closed the socket with 1001; the first recoverSession will be refused")

        val deadline = System.currentTimeMillis() + 20_000
        while (gateway.recoverParams.size < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
        }
        val connectedBy = System.currentTimeMillis() + 10_000
        while (!call.sdk.isConnected && System.currentTimeMillis() < connectedBy) {
            Thread.sleep(100)
        }

        val sockets = ws.sockets()
        for (socket in sockets) {
            Log.i(TAG, "RR socket ${socket.index}: ${socket.path.replace(token, "<token>")} messages=${socket.methods()}")
        }
        val queries = sockets.map { Uri.parse("http://gateway${it.path}") }
        val recovers = queries.map { it.getQueryParameter("recover") }
        val ids = queries.map { it.getQueryParameter("uniqueId").orEmpty() }
        Log.i(TAG, "RR recover=$recovers ids=${ids.map { it.take(8) }} errors=${errors.map { it.message }} ready=${readyCount.get()} connected=${call.sdk.isConnected}")

        assertEquals("first connect, the refused REC(1), the admitted REC(2)", listOf(null, "1", "2"), recovers)
        assertEquals("one device id throughout", 1, ids.toSet().size)
        assertTrue("no setMediaPreferences on a recovery socket", sockets.drop(1).none { "setMediaPreferences" in it.methods() })
        assertEquals("no error: the refusal was tried again", emptyList<String>(), errors.map { it.message })
        assertEquals("no ready: a recovered session is the same session", 0, readyCount.get())
        assertEquals("the call was not ended", 0, call.unavailable.size)
        assertTrue("the session is back", call.sdk.isConnected)
        assertEquals("R-94: the endpoint token is never logged", emptyList<String>(), logLinesContaining(token))
        Log.i(TAG, "RR PASS")
    }

    /** This process's logcat lines that contain [needle]. */
    private fun logLinesContaining(needle: String): List<String> {
        val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "brief"))
        val lines = process.inputStream.bufferedReader().use { reader ->
            reader.readLines().filter { it.contains(needle) }
        }
        process.waitFor()
        return lines
    }

    /**
     * A terminal close (4401) ends the session, and the application answers onError by starting a
     * new session at once, from inside the callback. The old session's audio device must not undo
     * the new session's audio routing: AudioManager stays in MODE_IN_COMMUNICATION and the new
     * session can publish.
     */
    @Test
    fun aNewSessionStartedFromTheTerminalErrorKeepsItsAudioRouting() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val auth = RtcAuthParams(endpointToken = "device-proof-token")
        val call = startCall("TE", gateway)
        val sdk = call.sdk
        Log.i(TAG, "TE after connect+publish: ${audioRouting(audio)}")
        assertEquals("MODE_IN_COMMUNICATION during the call", AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        // A route the app chose (the speaker, as the communication device on API 31+); the new
        // session's audio device reapplies it, and the old one's release must not undo that
        sdk.setSpeakerphoneOn(true)
        val routingBefore = audioRouting(audio)

        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val reconnect = Collections.synchronizedList(mutableListOf<String>())
        sdk.onError = { error ->
            errors.add(error)
            Log.i(TAG, "TE onError: ${error.javaClass.simpleName} terminal=${(error as? BandwidthRTCError)?.terminal} ${audioRouting(audio)}")
            // The application starts a new session at once, from inside the callback
            val result = runCatching {
                runBlocking {
                    sdk.connect(auth)
                }
            }
            reconnect.add(result.exceptionOrNull()?.let { "failed: $it" } ?: "ok")
            Log.i(TAG, "TE connect from onError: ${reconnect.last()} isConnected=${sdk.isConnected} ${audioRouting(audio)}")
        }

        // The terminal close; the old session's gateway peers go with it
        val oldPeers = gateway.currentPeers()
        gateway.markLoss()
        gateway.fire("close", "4401")
        Log.i(TAG, "TE after close 4401 returned: isConnected=${sdk.isConnected} ${audioRouting(audio)}")
        Thread.sleep(2_000)
        gateway.disposePeers(oldPeers)
        val modeAfter = audio.mode
        val routingAfter = audioRouting(audio)
        Log.i(
            TAG,
            "TE settled: errors=${errors.size} reconnect=$reconnect isConnected=${sdk.isConnected} " +
                "rpc=${gateway.callsSinceLoss()} ${audioRouting(audio)}"
        )

        val republished = runCatching {
            runBlocking {
                sdk.publish(audio = true)
            }
        }
        Log.i(
            TAG,
            "TE publish on the new session: ${republished.map { it.streamId }.getOrElse { "failed: $it" }} " +
                "rpc=${gateway.callsSinceLoss()} ${audioRouting(audio)}"
        )

        assertEquals("one terminal onError", 1, errors.size)
        assertEquals("connect from onError succeeded", listOf("ok"), reconnect)
        assertTrue("the new session is connected", sdk.isConnected)
        assertEquals(
            "AudioManager.mode is still MODE_IN_COMMUNICATION under the new session (was $modeAfter)",
            AudioManager.MODE_IN_COMMUNICATION,
            modeAfter
        )
        assertEquals("the route under the new session is the one the app chose", routingBefore, routingAfter)
        Log.i(TAG, "TE routing PASS")
        assertTrue("publish on the new session: ${republished.exceptionOrNull()}", republished.isSuccess)
        assertEquals("one offerSdp for that publish", 1, gateway.callsSinceLoss().count { it == "offerSdp(publish)" })
        Log.i(TAG, "TE publish PASS")
    }

    /** The audio routing as the platform reports it: mode, communication device, speakerphone. */
    @Suppress("DEPRECATION")
    private fun audioRouting(audio: AudioManager): String {
        val mode = when (audio.mode) {
            AudioManager.MODE_NORMAL -> "NORMAL"
            AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
            AudioManager.MODE_IN_CALL -> "IN_CALL"
            AudioManager.MODE_RINGTONE -> "RINGTONE"
            else -> audio.mode.toString()
        }
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.communicationDevice?.let { "type=${it.type}" } ?: "none"
        } else {
            "n/a (API ${Build.VERSION.SDK_INT})"
        }
        return "mode=$mode communicationDevice=$device speakerphoneOn=${audio.isSpeakerphoneOn}"
    }

    /**
     * R-102 R-124, a call offered while a recovery rebuilds the media, at the worst instant: the SDK
     * is emptying the stream object of a call that did not come back, under its stream registry's
     * lock, and WebRTC's own thread, reporting the new call's track, is waiting for that lock. A call
     * made under the lock that waits for WebRTC's thread never returns, and neither thread moves
     * again. The registry's test hook holds the lock at that point until WebRTC's thread is seen
     * BLOCKED on it, so the instant is reached every time.
     */
    @Test
    fun r124_aCallOfferedWhileTheRebuildEmptiesAStreamObjectIsAnnouncedAndTheRecoveryCompletes() {
        // Two calls before the loss; the recovery brings back only call-1, so call-0's stream
        // object is the one emptied under the lock
        gateway.streamIds = listOf("call-0", "call-1")
        val call = startCall("LOCK", gateway, streams = 2)
        gateway.streamIds = listOf("call-1")
        val registry = call.sdk.remoteStreams
        val sawBlocked = java.util.concurrent.atomic.AtomicBoolean(false)
        registry.whileDetachingLocked = {
            registry.whileDetachingLocked = null
            val offer = gateway.addStream("call-2")
            gateway.fire("sdpOffer", buildJsonObject {
                put("sdpOffer", offer)
                put("peerType", "subscribe")
            }.toString())
            sawBlocked.set(awaitSignalingThreadBlocked(10_000))
            Log.i(TAG, "LOCK: offered call-2 inside the rebuild's detach; WebRTC's thread blocked on the lock=${sawBlocked.get()}")
        }

        loseConnection("LOCK loss")
        val recovered = awaitSize(call.recovered, 1, 30)
        val announced = recovered && awaitSize(call.available, 3, 10)
        if (!recovered) {
            wedged = true
        }
        Log.i(
            TAG,
            "LOCK recovered=$recovered announced=${call.available.map { it.streamId }} " +
                "unavailable=${call.unavailable} recoveredIds=${call.recovered.map { it.streamId }} sawBlocked=${sawBlocked.get()}"
        )
        assertTrue("WebRTC's thread reached the SDK's lock while it was held", sawBlocked.get())
        assertTrue("the recovery completes", recovered)
        assertTrue("the call offered during the rebuild is announced", announced)
        assertEquals("call-1 recovered", listOf("call-1"), call.recovered.map { it.streamId })
        assertEquals("call-0 did not come back", listOf("call-0"), call.unavailable)
        Log.i(TAG, "LOCK PASS")
    }

    /**
     * Scenario 18 leave-connect: disconnect() during a recovery, the recovery then answered and
     * the leave sent, and connect() at once. disconnect() releases the media, the media factory
     * included; the leave after the recovery used to dispose the application's stream objects
     * through that released factory, and the app crashed (SIGSEGV in MediaStream.dispose) or a
     * connect() waiting for that leave never returned. (A connect() made before the recovery is
     * answered stops it instead, with no leave: R-114, a unit test.)
     */
    @Test
    fun r129_aConnectRightAfterADisconnectDuringARecoveryStartsANewSessionAndTheAppKeepsRunning() {
        val call = startCall("LEAVE", gateway)
        val hold = CountDownLatch(1)
        gateway.holdRecover = hold
        loseConnection("LEAVE loss")
        assertTrue("recoverSession reached", awaitTrue(10) { gateway.callsSinceLoss().contains("recoverSession") })
        runBlocking { call.sdk.disconnect() }
        Log.i(TAG, "LEAVE: disconnect() returned during the recovery; the recovery is answered now")
        gateway.holdRecover = null
        hold.countDown()
        val left = awaitTrue(10) { gateway.callsSinceLoss().contains("disconnect") }
        // The peers the gateway built for the recovery's answer: never used, disposed below
        val recoveryPeers = gateway.currentPeers()
        Log.i(TAG, "LEAVE: the leave went out on the recovered connection=$left")
        val connected = runBlocking {
            withTimeoutOrNull(20_000) {
                call.sdk.connect(RtcAuthParams(endpointToken = "device-proof-token"), RtcOptions())
                true
            }
        } ?: false
        if (!connected) {
            wedged = true
        }
        gateway.disposePeers(recoveryPeers)
        Log.i(TAG, "LEAVE connected=$connected isConnected=${call.sdk.isConnected} calls=${gateway.callsSinceLoss()}")
        assertTrue("the leave went out on the recovered connection", left)
        assertTrue("connect() right after the leave returns", connected)
        assertTrue("the new session is up", call.sdk.isConnected)
        Log.i(TAG, "LEAVE PASS")
    }

    /**
     * A publish() past its check when the connection is lost: it has read the publishing peer
     * connection, and the loss closes that connection before publish() adds its track. It used to
     * be disposed too, and the app crashed (SIGBUS in PeerConnection.addTrack). Now it is closed
     * and kept until the session ends: publish() fails with an SDK error and the recovery completes.
     */
    @Test
    fun r117_aPublishStartedJustBeforeALossFailsCleanlyAndTheRecoveryCompletes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sdk = BandwidthRTC(context, LogLevel.DEBUG, signaling = gateway, peerConnectionManager = null)
        brtc = sdk
        runBlocking { sdk.connect(RtcAuthParams(endpointToken = "device-proof-token"), RtcOptions()) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        PeerConnectionManager.beforePublishAddTrack = {
            PeerConnectionManager.beforePublishAddTrack = null
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        var outcome: Result<RtcStream>? = null
        val publisher = Thread {
            outcome = runCatching { runBlocking { sdk.publish(audio = true) } }
        }.apply { start() }
        try {
            assertTrue("publish() reached its addTrack", entered.await(20, TimeUnit.SECONDS))
            // Handled on this thread: the SDK closes its peer connections before this returns
            loseConnection("PUB loss")
        } finally {
            release.countDown()
        }
        publisher.join(15_000)
        val error = outcome?.exceptionOrNull()
        Log.i(TAG, "PUB publish() ended with ${error ?: outcome?.getOrNull()?.streamId}")
        assertFalse("publish() returned", publisher.isAlive)
        assertTrue("publish() failed with an SDK error: $error", error is BandwidthRTCError)
        assertTrue("the session is back", awaitTrue(20) { sdk.isConnected })
        Log.i(TAG, "PUB PASS")
    }

    /**
     * A data channel closed while the session ends: the SDK used to close and dispose the gateway's
     * heartbeat channel with its observer still registered, and a state change WebRTC reported for
     * it afterwards read the disposed channel (SIGSEGV in DataChannel.label). Now the observer is
     * unregistered first: no state change reaches it once the channel is being torn down.
     */
    @Test
    fun aDataChannelClosedAsTheSessionEndsReachesNoObserverAndTheAppKeepsRunning() {
        val seen = AtomicInteger(0)
        val afterDisconnect = AtomicInteger(0)
        val afterDispose = AtomicInteger(0)
        val armed = java.util.concurrent.atomic.AtomicBoolean(false)
        PeerConnectionManager.onDataChannelStateChange = { channel ->
            seen.incrementAndGet()
            if (armed.get()) {
                afterDisconnect.incrementAndGet()
                if (isDisposed(channel)) {
                    afterDispose.incrementAndGet()
                }
            }
        }
        gateway.withDataChannel = true
        val call = startCall("DC", gateway)
        assertTrue("the SDK's observer saw the heartbeat channel open", awaitTrue(15) { seen.get() >= 1 })
        armed.set(true)
        runBlocking { call.sdk.disconnect() }
        // A state change still on its way runs now; reading a disposed channel would end the process here
        Thread.sleep(2_000)
        Log.i(TAG, "DC state changes seen=${seen.get()} afterDisconnect=${afterDisconnect.get()} afterDispose=${afterDispose.get()}")
        assertEquals("no state change reaches the observer of a channel being torn down", 0, afterDisconnect.get())
        Log.i(TAG, "DC PASS")
    }

    /** Whether WebRTC's Java object for [channel] has been disposed (its native pointer is zero). */
    private fun isDisposed(channel: DataChannel): Boolean = runCatching {
        val field = DataChannel::class.java.getDeclaredField("nativeDataChannel")
        field.isAccessible = true
        field.getLong(channel) == 0L
    }.getOrDefault(false)

    private fun awaitTrue(seconds: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + seconds * 1000
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) {
                return false
            }
            Thread.sleep(50)
        }
        return true
    }

    /** A subscribe sdpOffer event carrying caller details by track id. */
    private fun subscribeOffer(sdp: String, fromByTrackId: Map<String, String>): String = buildJsonObject {
        put("sdpOffer", sdp)
        put("peerType", "subscribe")
        put("trackMetadata", buildJsonObject {
            for ((trackId, from) in fromByTrackId) {
                put(trackId, buildJsonObject {
                    put("from", from)
                    put("autoAccepted", true)
                })
            }
        })
    }.toString()

    /**
     * R-110 R-118: the gateway replaces call-1 with call-2 on the same media section in one offer
     * (the same track, a new stream id), as it does for a call offered while another ends. WebRTC
     * reports that only as call-1's stream removed and call-2's added, never as a track added. The
     * application must hear of call-2 once, with its caller details, and of call-1's end once.
     */
    @Test
    fun r110_aCallMovedOntoAnotherCallsMediaSectionIsAnnouncedOnceWithItsCallerDetails() {
        val call = startCall("MOVE", gateway)
        val trackId = gateway.currentSubscribeTrackIds().getValue(CALL_STREAM_ID)

        val offer = gateway.moveStream(CALL_STREAM_ID, "call-2")
        gateway.fire("sdpOffer", subscribeOffer(offer, mapOf(trackId to "+15550002222")))
        val announced = awaitSize(call.available, 2, 10)
        // Lets a second (wrong) announcement or removal land before they are counted
        Thread.sleep(1_500)
        Log.i(
            TAG,
            "MOVE available=${call.available.map { "${it.streamId} from=${it.from}" }} unavailable=${call.unavailable} " +
                "recovered=${call.recovered.size} connected=${call.sdk.isConnected}"
        )

        assertTrue("call-2 is announced", announced)
        assertEquals(listOf(CALL_STREAM_ID, "call-2"), call.available.map { it.streamId })
        assertEquals("with its caller details", "+15550002222", call.available[1].from)
        assertEquals("call-1's end is reported once", listOf(CALL_STREAM_ID), call.unavailable)
        Log.i(TAG, "MOVE PASS")
    }

    /**
     * R-110, the ordinary case: a new call on a new media section is reported by WebRTC through both
     * onAddStream and onAddTrack. The application hears of it exactly once, with its caller details.
     */
    @Test
    fun r110_anOrdinaryNewCallIsAnnouncedOnceWithItsCallerDetails() {
        val call = startCall("NEWCALL", gateway)

        val offer = gateway.addStream("call-2")
        val trackId = gateway.currentSubscribeTrackIds().getValue("call-2")
        gateway.fire("sdpOffer", subscribeOffer(offer, mapOf(trackId to "+15550003333")))
        val announced = awaitSize(call.available, 2, 10)
        Thread.sleep(1_500)
        Log.i(TAG, "NEWCALL available=${call.available.map { "${it.streamId} from=${it.from}" }} unavailable=${call.unavailable}")

        assertTrue("call-2 is announced", announced)
        assertEquals("exactly once", listOf(CALL_STREAM_ID, "call-2"), call.available.map { it.streamId })
        assertEquals("with its caller details", "+15550003333", call.available[1].from)
        assertEquals(emptyList<String>(), call.unavailable)
        Log.i(TAG, "NEWCALL PASS")
    }

    /** Waits until a WebRTC signaling thread is BLOCKED on a Java monitor (the SDK's lock); false after [ms]. */
    private fun awaitSignalingThreadBlocked(ms: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < deadline) {
            val blocked = Thread.getAllStackTraces().keys.any {
                // The thread's Java name is cut to 15 characters: "signaling_threa - <id>"
                it.name.startsWith("signaling_threa") && it.state == Thread.State.BLOCKED
            }
            if (blocked) {
                return true
            }
            Thread.sleep(20)
        }
        return false
    }

    /**
     * R-128: an ordinary call end, with no recovery anywhere. The far end hangs up, so the gateway
     * sends a subscribe offer without the call's track. WebRTC disposes the remote track's Java
     * object while it applies that offer, before it reports the stream removed; the SDK must still
     * tell the application exactly once, with the stream it announced still usable inside the
     * callback, and nothing may escape back into WebRTC's observer (that aborts the whole app,
     * which is how this test fails: the instrumentation reports the process crashed).
     */
    @Test
    fun r128_aPlainCallEndReachesOnStreamUnavailableOnceAndTheAppKeepsRunning() {
        val call = startCall("R-128", gateway)
        val callStream = call.available.single()
        assertEquals(CALL_STREAM_ID, callStream.streamId)

        // Replaces startCall's handler: also records what the announced stream looks like while
        // the application is being told it ended
        val ended = Collections.synchronizedList(mutableListOf<String>())
        val seenInside = Collections.synchronizedList(mutableListOf<String>())
        call.sdk.onStreamUnavailable = { id ->
            ended.add(id)
            val media = callStream.mediaStream
            seenInside.add(
                runCatching { "id=${media.id} tracks=${media.audioTracks.size}" }
                    .getOrElse { e -> "<${e.javaClass.simpleName}: ${e.message}>" }
            )
        }

        // ---- The far end hangs up: a subscribe offer without the call's track ----
        gateway.markLoss()
        val offer = gateway.endStream(CALL_STREAM_ID)
        val notification = buildJsonObject {
            put("sdpOffer", offer)
            put("peerType", "subscribe")
        }
        gateway.fire("sdpOffer", notification.toString())
        Log.i(TAG, "R-128: fired a subscribe offer without $CALL_STREAM_ID")

        assertTrue("onStreamUnavailable within 10 s", awaitSize(ended, 1, 10))
        // Lets a second (wrong) onStreamUnavailable and the subscribe answer land before they are counted
        val deadline = System.currentTimeMillis() + 5_000
        while (gateway.callsSinceLoss().none { it == "answerSdp(subscribe)" } && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
        }
        Thread.sleep(500)
        val calls = gateway.callsSinceLoss()
        Log.i(
            TAG,
            "R-128 onStreamUnavailable=$ended insideCallback=$seenInside rpc=$calls " +
                "connected=${call.sdk.isConnected} onStreamAvailable=${call.available.size} onStreamRecovered=${call.recovered.size}"
        )

        assertEquals("onStreamUnavailable exactly once, for the call", listOf(CALL_STREAM_ID), ended)
        assertTrue(
            "the announced stream is still usable inside onStreamUnavailable: $seenInside",
            seenInside.single().startsWith("id=")
        )
        assertTrue("the subscribe offer was answered", calls.contains("answerSdp(subscribe)"))
        assertTrue("the session is still connected after a call end", call.sdk.isConnected)
        assertEquals("no recovery for a call end", 0, call.recovered.size)
        Log.i(TAG, "R-128 PASS")
    }

    // -------------------------------------------------------------------------
    // Shared steps
    // -------------------------------------------------------------------------

    /** What the application sees of one session. */
    private class Call(
        val sdk: BandwidthRTC,
        val published: RtcStream,
        val available: MutableList<RtcStream>,
        val unavailable: MutableList<String>,
        val recovered: MutableList<StreamRecoveredEvent>
    )

    /**
     * Connects a real BandwidthRTC (own audio device and peer connection manager) through
     * [signaling] (null: the SDK's own SignalingClient), publishes the mic and waits for [streams]
     * call streams.
     */
    private fun startCall(
        label: String,
        signaling: SignalingClientInterface?,
        options: RtcOptions = RtcOptions(),
        token: String = "device-proof-token",
        streams: Int = 1
    ): Call {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sdk = BandwidthRTC(context, LogLevel.DEBUG, signaling = signaling, peerConnectionManager = null)
        brtc = sdk
        val available = Collections.synchronizedList(mutableListOf<RtcStream>())
        val unavailable = Collections.synchronizedList(mutableListOf<String>())
        val recovered = Collections.synchronizedList(mutableListOf<StreamRecoveredEvent>())
        sdk.onStreamAvailable = { stream ->
            available.add(stream)
        }
        sdk.onStreamUnavailable = { id ->
            unavailable.add(id)
        }
        sdk.onStreamRecovered = { event ->
            recovered.add(event)
        }
        val published = runBlocking {
            sdk.connect(RtcAuthParams(endpointToken = token), options)
            sdk.publish(audio = true)
        }
        assertTrue("$streams onStreamAvailable within 20s (got ${available.size})", awaitSize(available, streams, 20))
        Log.i(
            TAG,
            "$label call: published=${published.streamId} streams=" +
                available.map { "${it.streamId}:${it.mediaStream.audioTracks.map { t -> t.id() }}" }
        )
        return Call(sdk, published, available, unavailable, recovered)
    }

    /** "id:state", or what reading it threw (a disposed native track throws IllegalStateException). */
    private fun describeTrack(track: MediaStreamTrack): String =
        runCatching { "${track.id()}:${track.state()}" }.getOrElse { e -> "<${e.javaClass.simpleName}: ${e.message}>" }

    /** Waits for the republish offer that ends a recovery, then lets late callbacks land. */
    private fun awaitRecovery(label: String) {
        awaitRepublishOffer(label)
        Thread.sleep(500)
    }

    /** Closes the socket with 1006 and disposes the gateway's current peer pair (that connection is gone). */
    private fun loseConnection(label: String) {
        val oldPeers = gateway.currentPeers()
        val oldTrack = gateway.currentSubscribeTrackId
        gateway.markLoss()
        gateway.fire("close", "1006")
        gateway.disposePeers(oldPeers)
        Log.i(TAG, "$label: fired close 1006, disposed ${oldPeers.size} gateway peers (gwTrack=$oldTrack)")
    }

    /**
     * onStreamRecovered fires once the new tracks are attached; the republish offer follows it, and
     * nothing orders one ahead of the other. Waits up to 10 s for that offerSdp(publish)
     * since the last loss, so the RPC log read after it is complete. Does not assert: the caller
     * counts the offers.
     */
    private fun awaitRepublishOffer(label: String) {
        val started = System.currentTimeMillis()
        val deadline = started + 10_000
        while (gateway.callsSinceLoss().none { it == "offerSdp(publish)" }) {
            if (System.currentTimeMillis() >= deadline) {
                Log.i(TAG, "$label: no offerSdp(publish) within 10 s of the recovery")
                return
            }
            Thread.sleep(50)
        }
        Log.i(TAG, "$label: republish offerSdp(publish) seen ${System.currentTimeMillis() - started} ms after the check began")
    }

    private fun <T> awaitSize(list: List<T>, size: Int, seconds: Long): Boolean {
        val deadline = System.currentTimeMillis() + seconds * 1_000
        while (list.size < size) {
            if (System.currentTimeMillis() >= deadline) {
                return false
            }
            Thread.sleep(50)
        }
        return true
    }

    /** Byte counters from two getCallStats reads ~2 s apart. */
    private data class Rise(val received0: Int, val received1: Int, val sent0: Int, val sent1: Int)

    /** Two getCallStats reads ~2 s apart; returns their byte counters. */
    private fun bytesReceivedRise(sdk: BandwidthRTC, label: String): Rise {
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
        return Rise(first.bytesReceived, second.bytesReceived, first.bytesSent, second.bytesSent)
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
    // A test-only sink on a remote track: decoded audio delivered to it
    // -------------------------------------------------------------------------

    private data class SinkSample(
        val calls: Int,
        val bitsPerSample: Int,
        val sampleRate: Int,
        val channels: Int,
        val frames: Int,
        val maxAbs: Int
    )

    /** Attaches a sink to [track] for about 2 s, then removes it; logs and returns what arrived. */
    private fun sampleTrack(track: AudioTrack, label: String): SinkSample {
        val lock = Any()
        var calls = 0
        var bits = 0
        var rate = 0
        var channels = 0
        var frames = 0
        var maxAbs = 0
        val sink = AudioTrackSink { data, bitsPerSample, sampleRate, numberOfChannels, numberOfFrames, _ ->
            var chunkMax = 0
            if (bitsPerSample == 16) {
                // A view, so the buffer handed to other sinks is not consumed
                val pcm = data.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
                while (pcm.hasRemaining()) {
                    val abs = Math.abs(pcm.get().toInt())
                    if (abs > chunkMax) {
                        chunkMax = abs
                    }
                }
            }
            synchronized(lock) {
                calls++
                bits = bitsPerSample
                rate = sampleRate
                channels = numberOfChannels
                frames = numberOfFrames
                maxAbs = maxOf(maxAbs, chunkMax)
            }
        }
        track.addSink(sink)
        Thread.sleep(2_000)
        track.removeSink(sink)
        val result = synchronized(lock) { SinkSample(calls, bits, rate, channels, frames, maxAbs) }
        Log.i(
            TAG,
            "$label sink on track ${track.id()}: onData calls=${result.calls} bitsPerSample=${result.bitsPerSample} " +
                "sampleRate=${result.sampleRate} channels=${result.channels} frames=${result.frames} " +
                "max|sample|=${result.maxAbs}"
        )
        return result
    }

    // -------------------------------------------------------------------------
    // A WebSocket gateway: JSON-RPC over a MockWebServer upgrade, answered by [FakeGateway]'s peers
    // -------------------------------------------------------------------------

    private class WebSocketGateway(private val gateway: FakeGateway) {
        /**
         * One WebSocket request: the request path (with its query) and every message method on it.
         * [refusedWith] is the HTTP status it was refused with before the upgrade, if it was.
         */
        class Socket(val index: Int, val path: String, val refusedWith: Int? = null) {
            private val received = Collections.synchronizedList(mutableListOf<String>())

            @Volatile
            var webSocket: WebSocket? = null

            /** Counted down once the server side of this socket has closed or failed. */
            val closed = CountDownLatch(1)

            /** Whether the gateway's ready went out on this socket: once, after its first setup. */
            @Volatile
            var readySent = false

            fun record(method: String) {
                received.add(method)
            }

            fun methods(): List<String> = synchronized(received) {
                received.toList()
            }
        }

        private val server = MockWebServer()
        private val accepted = Collections.synchronizedList(mutableListOf<Socket>())

        // One thread, so requests are answered in the order they arrive, as the gateway does
        private val worker = Executors.newSingleThreadExecutor()
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun sockets(): List<Socket> = synchronized(accepted) {
            accepted.toList()
        }

        /** Starts the server; returns the websocketUrl to give the SDK. */
        fun start(): String {
            // MockWebServer logs every request line, query included, which would put the endpoint
            // token in logcat and hide whether the SDK itself ever logs it
            java.util.logging.Logger.getLogger(MockWebServer::class.java.name).level = Level.OFF
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path ?: ""
                    val socket = synchronized(accepted) {
                        Socket(accepted.size, path).also { accepted.add(it) }
                    }
                    return MockResponse().withWebSocketUpgrade(listener(socket))
                }
            }
            server.start()
            return "ws://${server.hostName}:${server.port}/gateway"
        }

        /**
         * The loss: the server closes the newest socket with 1001 (going away), as a server that is
         * shutting down does. Not cancel(): on a MockWebServer socket that dereferences a null Call (okhttp 4.12
         * RealWebSocket.cancel is `call!!.cancel()`), and 1006 may not be sent in a close frame.
         */
        fun dropCurrentSocket() {
            sockets().lastOrNull()?.webSocket?.close(1001, "going away")
        }

        /**
         * Waits for every socket's close handshake before stopping the server. Stopping it with a
         * socket the SDK has already closed still open makes that socket fail afterwards, and the
         * SDK's SignalingClient crashes on such a late failure (see the report on this test).
         */
        fun shutdown() {
            for (socket in sockets().filter { it.refusedWith == null }) {
                socket.closed.await(3, TimeUnit.SECONDS)
            }
            worker.shutdownNow()
            runCatching { server.shutdown() }
        }

        private fun listener(socket: Socket) = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socket.webSocket = webSocket
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                worker.execute {
                    answer(socket, webSocket, text)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // Completes the close handshake the SDK started, as a real gateway does
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                socket.closed.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                socket.closed.countDown()
            }
        }

        private fun answer(socket: Socket, webSocket: WebSocket, text: String) {
            val message = json.decodeFromString(JsonRpcIncoming.serializer(), text)
            val method = message.method ?: return
            socket.record(method)
            // A notification (leave, deviceDiagnostics) gets no reply
            val id = message.id ?: return
            val params = message.params ?: JsonObject(emptyMap())
            // The gateway's ready, sent once a first setup is answered: connect() returns at it (R-136)
            var sendReady = false
            val reply = try {
                val result: JsonElement = runBlocking {
                    when (method) {
                        "setMediaPreferences" -> json.encodeToJsonElement(
                            SetMediaPreferencesResult.serializer(),
                            gateway.setMediaPreferences(autoAccept = true)
                        )
                        "recoverSession" -> json.encodeToJsonElement(
                            RecoverSessionResult.serializer(),
                            gateway.recoverSession(json.decodeFromJsonElement(RecoverSessionParams.serializer(), params))
                        )
                        "answerSdp" -> {
                            val answer = json.decodeFromJsonElement(AnswerSdpParams.serializer(), params)
                            gateway.answerSdp(answer.sdpAnswer, answer.peerType)
                            sendReady = answer.peerType == "subscribe" && !socket.readySent &&
                                "setMediaPreferences" in socket.methods()
                            JsonObject(emptyMap())
                        }
                        "offerSdp" -> {
                            val offer = json.decodeFromJsonElement(OfferSdpParams.serializer(), params)
                            json.encodeToJsonElement(OfferSdpResult.serializer(), gateway.offerSdp(offer.sdpOffer, offer.peerType))
                        }
                        "ping" -> JsonObject(emptyMap())
                        else -> error("method not handled by the test gateway: $method")
                    }
                }
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", result)
                }
            } catch (e: Exception) {
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("error", buildJsonObject {
                        put("code", -32000)
                        put("message", JsonPrimitive(e.message ?: e.javaClass.simpleName))
                    })
                }
            }
            webSocket.send(reply.toString())
            if (sendReady) {
                socket.readySent = true
                webSocket.send("""{"jsonrpc":"2.0","method":"ready","params":$READY_PARAMS}""")
            }
        }
    }

    // -------------------------------------------------------------------------
    // The gateway, in-process, with real peer connections
    // -------------------------------------------------------------------------

    private class FakeGateway(private val factory: PeerConnectionFactory) : SignalingClientInterface {
        private val handlers = ConcurrentHashMap<String, (String) -> Unit>()

        /**
         * The gateway sends ready once a first setup is answered, and connect() returns at it
         * (R-136). Set by setMediaPreferences, sent after the subscribe answer; a recovery's
         * setup gets none here.
         */
        private val readyOwed = AtomicBoolean(false)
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

        /** The call streams the gateway's subscribe peer sends, one audio track each. */
        @Volatile
        var streamIds: List<String> = listOf(CALL_STREAM_ID)

        // Stream id -> the track id the current subscribe peer sends it on
        private val currentTracks = LinkedHashMap<String, String>()

        /** Recovery attempts whose connect fails before the upgrade, as a server answering 503 would. */
        @Volatile
        var failConnectForRecover: Set<Int> = emptySet()

        /**
         * A recovery's subscribe peer sends each stream on the same msid track id as the first
         * session's peer did, as a gateway that derives track ids from the call may.
         */
        @Volatile
        var reuseTrackIdsOnRecovery = false

        /** How many recoverSession requests to refuse with `recovered: false` before admitting one. */
        @Volatile
        var refuseRecoveries = 0

        /** When set, recoverSession is answered only once it is counted down (up to 30 s). */
        @Volatile
        var holdRecover: CountDownLatch? = null

        /** When set, every publish peer also offers a `__heartbeat__` data channel, as the gateway does. */
        @Volatile
        var withDataChannel = false

        // Stream id -> the track id the first (setMediaPreferences) peer sent it on
        private val firstTrackIds = LinkedHashMap<String, String>()

        /** Every connect: its label and when it was made, on SystemClock.elapsedRealtime(). */
        val connects: MutableList<kotlin.Pair<String, Long>> = Collections.synchronizedList(mutableListOf())

        fun currentSubscribeTrackIds(): Map<String, String> = synchronized(lock) {
            LinkedHashMap(currentTracks)
        }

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

        /**
         * The old connection is gone: disposes [peers] and forgets them if they are still the current pair,
         * so dispose() below never disposes them a second time. A native double dispose crashes the
         * process (SIGSEGV in PeerConnection.close), which happens when no new pair is built after
         * the loss, as when a recovery is refused.
         */
        fun disposePeers(peers: List<PeerConnection>) {
            synchronized(lock) {
                if (gwPublish in peers) {
                    gwPublish = null
                }
                if (gwSubscribe in peers) {
                    gwSubscribe = null
                }
            }
            peers.forEach { runCatching { it.dispose() } }
        }

        /**
         * The far end of [streamId] hangs up: the current subscribe peer stops sending its track,
         * and the gateway's next subscribe offer, returned here, no longer carries it (as the
         * server's offer after a call ends). The caller sends it to the SDK as an sdpOffer event.
         */
        /**
         * A new call [streamId] comes in: the current subscribe peer sends a new track for it, and
         * the gateway's next subscribe offer, returned here, carries it. The caller sends it to the
         * SDK as an sdpOffer event.
         */
        fun addStream(streamId: String): String {
            val pc = synchronized(lock) { gwSubscribe } ?: error("no gateway subscribe peer")
            val source = factory.createAudioSource(MediaConstraints())
            val track = synchronized(lock) {
                sources.add(source)
                factory.createAudioTrack("gw-track-${++trackCounter}", source).also { tracks.add(it) }
            }
            pc.addTrack(track, listOf(streamId))
            setDescription(pc, create(pc, offer = true), local = true)
            synchronized(lock) {
                currentTracks[streamId] = track.id()
            }
            return pc.localDescription.description
        }

        /**
         * The gateway puts call [toId] on the media section that carried [fromId]: the same sender
         * and track, a new stream id (msid). Returns the subscribe offer that carries the change.
         */
        fun moveStream(fromId: String, toId: String): String {
            val pc = synchronized(lock) { gwSubscribe } ?: error("no gateway subscribe peer")
            val trackId = synchronized(lock) { currentTracks[fromId] } ?: error("no track for $fromId")
            val sender = pc.senders.firstOrNull { it.track()?.id() == trackId } ?: error("no sender for $trackId")
            sender.setStreams(listOf(toId))
            setDescription(pc, create(pc, offer = true), local = true)
            synchronized(lock) {
                currentTracks.remove(fromId)
                currentTracks[toId] = trackId
            }
            return pc.localDescription.description
        }

        fun endStream(streamId: String): String {
            val pc = synchronized(lock) { gwSubscribe } ?: error("no gateway subscribe peer")
            val trackId = synchronized(lock) { currentTracks[streamId] } ?: error("no track for $streamId")
            val sender = pc.senders.firstOrNull { it.track()?.id() == trackId } ?: error("no sender for $trackId")
            check(pc.removeTrack(sender)) { "removeTrack($trackId) failed" }
            setDescription(pc, create(pc, offer = true), local = true)
            synchronized(lock) {
                currentTracks.remove(streamId)
            }
            return pc.localDescription.description
        }

        fun dispose() {
            synchronized(lock) {
                // Old peers were disposed by the test at the loss (disposePeers); only the current pair is live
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
            val label = if (recoverAttempt == null) "connect" else "connect(recover=$recoverAttempt)"
            calls.add(label)
            connects.add(label to SystemClock.elapsedRealtime())
            if (recoverAttempt != null && recoverAttempt in failConnectForRecover) {
                calls.add("connectFailed(recover=$recoverAttempt)")
                throw BandwidthRTCError.ConnectionFailed("HTTP 503")
            }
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
            holdRecover?.await(30, TimeUnit.SECONDS)
            if (refuseRecoveries > 0) {
                refuseRecoveries--
                return RecoverSessionResult(recovered = false, reason = "cannotRecover")
            }
            // A new connection: new peers; the old ones are disposed by the test, not here
            val (publishOffer, subscribeOffer) = buildPeers(recovery = true)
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
            readyOwed.set(true)
            val (publishOffer, subscribeOffer) = buildPeers(recovery = false)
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
            // Over the in-process interface the ready goes to the SDK's handler here; over
            // WebSocketGateway there is none here, and that gateway sends it on the socket
            if (peerType == "subscribe" && readyOwed.getAndSet(false)) {
                handlers["ready"]?.invoke(READY_PARAMS)
            }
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
         * per stream in [streamIds]); returns their offers once ICE gathering is complete (no trickle).
         * A [recovery] peer reuses the first session's track ids when [reuseTrackIdsOnRecovery] is set.
         */
        private fun buildPeers(recovery: Boolean): kotlin.Pair<String, String> {
            val publishGathered = CountDownLatch(1)
            val subscribeGathered = CountDownLatch(1)
            val publish = factory.createPeerConnection(config(), GatheringObserver(publishGathered))!!
            val subscribe = factory.createPeerConnection(config(), GatheringObserver(subscribeGathered))!!
            publish.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
            )
            val sent = LinkedHashMap<String, String>()
            for (streamId in streamIds) {
                val source = factory.createAudioSource(MediaConstraints())
                val track = synchronized(lock) {
                    sources.add(source)
                    val reused = if (recovery && reuseTrackIdsOnRecovery) {
                        firstTrackIds[streamId]
                    } else {
                        null
                    }
                    val trackId = reused ?: "gw-track-${++trackCounter}"
                    if (!recovery) {
                        firstTrackIds.putIfAbsent(streamId, trackId)
                    }
                    factory.createAudioTrack(trackId, source).also { tracks.add(it) }
                }
                subscribe.addTrack(track, listOf(streamId))
                sent[streamId] = track.id()
            }

            if (withDataChannel) {
                // Disposed with its peer connection
                publish.createDataChannel("__heartbeat__", DataChannel.Init())
            }
            setDescription(publish, create(publish, offer = true), local = true)
            setDescription(subscribe, create(subscribe, offer = true), local = true)
            assertTrue("gateway publish ICE gathering", publishGathered.await(10, TimeUnit.SECONDS))
            assertTrue("gateway subscribe ICE gathering", subscribeGathered.await(10, TimeUnit.SECONDS))

            synchronized(lock) {
                gwPublish = publish
                gwSubscribe = subscribe
                allPeers.add(publish)
                allPeers.add(subscribe)
                currentTracks.clear()
                currentTracks.putAll(sent)
                currentSubscribeTrackId = sent.values.first()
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
