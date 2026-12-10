package com.bandwidth.rtc.media

import android.Manifest
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.bandwidth.rtc.types.MediaType
import com.bandwidth.rtc.types.TrackMetadata
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val TAG = "BRTC-PROOF"

/**
 * The stream facade on real WebRTC natives: a loopback pair of peer connections in one process,
 * standing in for the gateway and the SDK's subscribing peer. Unit tests mock MediaStream, so only
 * this shows what the native objects do when a peer connection is disposed and rebuilt.
 */
@RunWith(AndroidJUnit4::class)
class RemoteStreamFacadeInstrumentedTest {

    @get:Rule
    val microphone: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    private lateinit var factory: PeerConnectionFactory
    private var trackCounter = 0
    private val localSources = mutableListOf<AudioSource>()
    private val localTracks = mutableListOf<AudioTrack>()

    /** Run on WebRTC's thread at the start of every onAddTrack of a receiving peer, when set. */
    @Volatile
    private var inTrackCallback: (() -> Unit)? = null

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions()
        )
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    @After
    fun tearDown() {
        localTracks.forEach { it.dispose() }
        localSources.forEach { it.dispose() }
        factory.dispose()
    }

    /** The approach #24 first took: keep the stream the receiving peer delivered. */
    @Test
    fun theLibraryStreamIsUnusableOnceItsPeerConnectionIsDisposed() {
        val pair = connectPair("call-1")
        val libraryStream = pair.remoteStream
        Log.i(TAG, "library stream before dispose: id=${libraryStream.id} tracks=${libraryStream.audioTracks.size}")

        pair.receiver.dispose()
        pair.sender.dispose()

        val readId = runCatching { libraryStream.id }
        val addTrack = runCatching { libraryStream.addTrack(newLocalTrack()) }
        Log.i(TAG, "after the peer is disposed: id -> $readId; addTrack -> $addTrack")

        assertTrue("reading the id should throw: $readId", readId.exceptionOrNull() is IllegalStateException)
        assertTrue("addTrack should throw: $addTrack", addTrack.exceptionOrNull() is IllegalStateException)
    }

    /**
     * The facade as a recovery drives it (facade contract point 7). The old receiving peer stays
     * alive and playing while a second pair connects; the new track goes into the SDK-owned
     * container before the old one comes out, and only then is the old peer disposed. Then an
     * attempt that swapped its track and failed is undone, and a third pair takes over the empty
     * container. Two live pairs share one factory and its audio device module throughout.
     */
    @Test
    fun theContainerFacadeKeepsItsObjectsWhileTheOldPeerPlaysOnUntilTheNewOneHasDeliveredItsTrack() {
        val registry = RemoteStreamRegistry()
        val createContainer: (String) -> MediaStream? = { id -> factory.createLocalMediaStream(id) }
        val first = connectPair("call-1")
        val firstTrackId = first.remoteTrack.id()

        val created = registry.onRemoteStream(
            first.remoteStream, listOf(MediaType.AUDIO), TrackMetadata(from = "+15550000001"), createContainer = createContainer
        ) as RemoteStreamRegistry.Result.New
        val facade = created.stream
        val container = facade.mediaStream
        assertEquals("call-1", container.id)
        assertEquals(listOf(firstTrackId), container.audioTracks.map { it.id() })

        // The loss: the first pair stays up. A second pair connects alongside it
        val second = connectPair("call-1")
        val secondTrackId = second.remoteTrack.id()
        Log.i(
            TAG,
            "two live pairs: first=${first.receiver.iceConnectionState()} second=${second.receiver.iceConnectionState()} " +
                "old track=${first.remoteTrack.state()}"
        )
        assertEquals("the old track still plays while the new pair connects", MediaStreamTrack.State.LIVE, first.remoteTrack.state())

        val rewired = registry.onRemoteStream(second.remoteStream, listOf(MediaType.AUDIO), null, createContainer = createContainer)
            as RemoteStreamRegistry.Result.Rewired
        assertSame(facade, rewired.stream)
        assertSame(container, rewired.stream.mediaStream)
        assertEquals(listOf(secondTrackId), container.audioTracks.map { it.id() })
        assertEquals(mapOf(firstTrackId to secondTrackId), rewired.trackIds)

        // Only now is the old pair closed: the container keeps the new, live track
        registry.detachAllExcept(setOf("call-1"))
        first.receiver.dispose()
        first.sender.dispose()
        Log.i(
            TAG,
            "after the old pair is disposed: facade same=${rewired.stream === facade} container same=${rewired.stream.mediaStream === container} " +
                "id=${container.id} tracks=${container.audioTracks.map { "${it.id()}:${it.state()}" }} map=${rewired.trackIds}"
        )
        assertEquals("call-1", container.id)
        assertEquals(listOf(secondTrackId), container.audioTracks.map { it.id() })
        assertEquals(MediaStreamTrack.State.LIVE, container.audioTracks.single().state())

        // An attempt that swapped its track and then failed: its track comes out before its pair is disposed
        registry.detachAll()
        second.receiver.dispose()
        second.sender.dispose()
        assertEquals("the container survives its peers", "call-1", container.id)
        assertTrue(container.audioTracks.isEmpty())

        // The next attempt takes over the empty container
        val third = connectPair("call-1")
        val thirdTrackId = third.remoteTrack.id()
        val again = registry.onRemoteStream(third.remoteStream, listOf(MediaType.AUDIO), null, createContainer = createContainer)
            as RemoteStreamRegistry.Result.Rewired
        Log.i(
            TAG,
            "after a failed attempt and a third pair: facade same=${again.stream === facade} container same=${again.stream.mediaStream === container} " +
                "tracks=${container.audioTracks.map { "${it.id()}:${it.state()}" }}"
        )
        assertSame(facade, again.stream)
        assertSame(container, again.stream.mediaStream)
        assertEquals("+15550000001", again.stream.from)
        assertEquals(listOf(thirdTrackId), container.audioTracks.map { it.id() })
        assertEquals(MediaStreamTrack.State.LIVE, container.audioTracks.single().state())

        // The call ends: the container is disposed without touching the receiver's track
        registry.clear()
        third.receiver.dispose()
        third.sender.dispose()
        Log.i(TAG, "container facade swap passed")
    }

    /**
     * The gateway may give the rebuilt subscribe track the same msid track id as before. The
     * container must end up with the new peer's track, and only that one, which stays live once
     * the old pair is disposed.
     */
    @Test
    fun theContainerTakesANewTrackThatRepeatsTheOldTrackId() {
        val registry = RemoteStreamRegistry()
        val createContainer: (String) -> MediaStream? = { id -> factory.createLocalMediaStream(id) }
        val first = connectPair("call-1", trackId = "gw-track")
        val facade = (registry.onRemoteStream(first.remoteStream, listOf(MediaType.AUDIO), null, createContainer = createContainer)
            as RemoteStreamRegistry.Result.New).stream
        val container = facade.mediaStream

        val second = connectPair("call-1", trackId = "gw-track")
        Log.i(TAG, "repeated id: first=${first.remoteTrack.id()} second=${second.remoteTrack.id()}")

        val rewired = registry.onRemoteStream(second.remoteStream, listOf(MediaType.AUDIO), null, rewireEvenIfSameIds = true, createContainer = createContainer)
            as RemoteStreamRegistry.Result.Rewired
        registry.detachAllExcept(setOf("call-1"))
        first.receiver.dispose()
        first.sender.dispose()

        Log.i(
            TAG,
            "repeated id after the old pair is disposed: facade same=${rewired.stream === facade} " +
                "tracks=${container.audioTracks.map { "${it.id()}:${it.state()}" }} map=${rewired.trackIds}"
        )
        assertSame(facade, rewired.stream)
        assertEquals(mapOf("gw-track" to "gw-track"), rewired.trackIds)
        assertEquals(1, container.audioTracks.size)
        assertEquals(MediaStreamTrack.State.LIVE, container.audioTracks.single().state())

        registry.clear()
        second.receiver.dispose()
        second.sender.dispose()
    }

    /**
     * A probe of the library, not of the SDK: which calls on a remote track, a stream object and a
     * peer connection run on WebRTC's own signaling thread? For each call, WebRTC's thread is held inside a peer
     * connection callback (onAddTrack of a renegotiation, one round per call) while a second thread
     * makes the call, given [HOLD_MS]. A call that completes only once the callback returns runs on
     * that thread: a thread that holds a lock across such a call, while a callback waits for the
     * same lock, never gets out (a deadlock). Logs one PROBE line under BRTC-PROOF; it asserts only
     * that every round ran.
     */
    @Test
    fun probeWhichThreadRunsStreamAndTrackCallsWhileAPeerConnectionCallbackIsRunning() {
        val pair = connectPair("call-1")
        val holding = factory.createLocalMediaStream("probe-holding")
        assertTrue("the container takes the remote track", holding.addTrack(pair.remoteTrack))
        val empty = factory.createLocalMediaStream("probe-empty")
        val disposable = factory.createLocalMediaStream("probe-disposable")
        // A data channel with an observer: what the SDK unregisters before it closes a channel
        val channel = pair.sender.createDataChannel("probe-channel", DataChannel.Init())
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer?) {}
        })
        val calls = listOf<kotlin.Pair<String, () -> Unit>>(
            "track.id()" to { pair.remoteTrack.id() },
            "stream.id" to { holding.id },
            // What the SDK's stream registry does under its lock: the Java list only
            "stream.audioTracks add+remove (Java list)" to {
                empty.audioTracks.add(pair.remoteTrack)
                empty.audioTracks.remove(pair.remoteTrack)
            },
            // What a lost connection reads for the recovery: the subscribing connection's streams
            "peerConnection.remoteDescription" to { pair.receiver.remoteDescription },
            "peerConnection.getStats" to { pair.receiver.getStats { } },
            "stream.removeTrack" to { holding.removeTrack(pair.remoteTrack) },
            "stream.addTrack" to { empty.addTrack(pair.remoteTrack) },
            "stream.dispose()" to { disposable.dispose() },
            "dataChannel.unregisterObserver()" to { channel.unregisterObserver() }
        )
        val results = Collections.synchronizedList(mutableListOf<String>())
        var callbackThread = ""
        for ((round, call) in calls.withIndex()) {
            val (name, block) = call
            val probed = CountDownLatch(1)
            val done = CountDownLatch(1)
            inTrackCallback = {
                inTrackCallback = null
                callbackThread = Thread.currentThread().name
                val started = SystemClock.elapsedRealtime()
                Thread({
                    block()
                    done.countDown()
                }, "probe-$name").start()
                if (done.await(HOLD_MS, TimeUnit.MILLISECONDS)) {
                    results.add("$name completed in ${SystemClock.elapsedRealtime() - started} ms while the callback was held")
                } else {
                    results.add("$name did NOT complete within $HOLD_MS ms while the callback was held")
                }
                probed.countDown()
            }

            // A renegotiation that adds a track: the receiver's onAddTrack runs on WebRTC's thread
            pair.sender.addTrack(newLocalTrack(), listOf("probe-${round + 2}"))
            setLocal(pair.sender, create(pair.sender, offer = true))
            setRemote(pair.receiver, pair.sender.localDescription)
            assertTrue("round $round ($name) ran inside onAddTrack", probed.await(20, TimeUnit.SECONDS))
            // A call held up by the callback completes once it has returned
            assertTrue("$name completed after the callback returned", done.await(10, TimeUnit.SECONDS))
            setLocal(pair.receiver, create(pair.receiver, offer = false))
            setRemote(pair.sender, pair.receiver.localDescription)
        }
        Log.i(TAG, "PROBE callback thread=$callbackThread; ${results.joinToString("; ")}")

        channel.close()
        channel.dispose()
        holding.audioTracks.clear()
        holding.dispose()
        empty.audioTracks.clear()
        empty.dispose()
        pair.receiver.dispose()
        pair.sender.dispose()
    }

    // -------------------------------------------------------------------------
    // A loopback pair: [sender] plays the gateway, [receiver] the SDK's subscribing peer
    // -------------------------------------------------------------------------

    private class Pair(
        val sender: PeerConnection,
        val receiver: PeerConnection,
        val remoteStream: MediaStream,
        val remoteTrack: AudioTrack
    )

    private fun newLocalTrack(id: String = "local-${++trackCounter}"): AudioTrack {
        val source = factory.createAudioSource(MediaConstraints())
        localSources.add(source)
        val track = factory.createAudioTrack(id, source)
        localTracks.add(track)
        return track
    }

    private fun connectPair(streamId: String, trackId: String? = null): Pair {
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        }
        val senderGathered = CountDownLatch(1)
        val receiverGathered = CountDownLatch(1)
        val trackAdded = CountDownLatch(1)
        val receiverConnected = CountDownLatch(1)
        var remoteStream: MediaStream? = null
        var remoteTrack: AudioTrack? = null

        val sender = factory.createPeerConnection(config, object : Observer() {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    senderGathered.countDown()
                }
            }
        })!!
        val receiver = factory.createPeerConnection(config, object : Observer() {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    receiverGathered.countDown()
                }
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (state == PeerConnection.IceConnectionState.CONNECTED ||
                    state == PeerConnection.IceConnectionState.COMPLETED
                ) {
                    receiverConnected.countDown()
                }
            }

            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                val probe = inTrackCallback
                if (probe != null) {
                    probe()
                    return
                }
                remoteStream = streams?.firstOrNull()
                remoteTrack = receiver?.track() as? AudioTrack
                trackAdded.countDown()
            }
        })!!

        sender.addTrack(if (trackId != null) newLocalTrack(trackId) else newLocalTrack(), listOf(streamId))

        // No trickle, as in the SDK: each description carries all its candidates
        setLocal(sender, create(sender, offer = true))
        assertTrue("sender ICE gathering", senderGathered.await(10, TimeUnit.SECONDS))
        setRemote(receiver, sender.localDescription)
        setLocal(receiver, create(receiver, offer = false))
        assertTrue("receiver ICE gathering", receiverGathered.await(10, TimeUnit.SECONDS))
        setRemote(sender, receiver.localDescription)

        assertTrue("remote track added", trackAdded.await(10, TimeUnit.SECONDS))
        assertTrue("receiver ICE connected", receiverConnected.await(20, TimeUnit.SECONDS))
        Log.i(TAG, "pair connected: stream=${remoteStream!!.id} track=${remoteTrack!!.id()}")
        return Pair(sender, receiver, remoteStream!!, remoteTrack!!)
    }

    private fun create(pc: PeerConnection, offer: Boolean): SessionDescription {
        val latch = CountDownLatch(1)
        var result: SessionDescription? = null
        val observer = object : SdpObserverAdapter() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                result = sdp
                latch.countDown()
            }

            override fun onCreateFailure(error: String?) {
                latch.countDown()
            }
        }
        if (offer) {
            pc.createOffer(observer, MediaConstraints())
        } else {
            pc.createAnswer(observer, MediaConstraints())
        }
        assertTrue("create description", latch.await(10, TimeUnit.SECONDS))
        return result ?: error("description not created")
    }

    private fun setLocal(pc: PeerConnection, sdp: SessionDescription) = set(pc, sdp, local = true)

    private fun setRemote(pc: PeerConnection, sdp: SessionDescription) = set(pc, sdp, local = false)

    private fun set(pc: PeerConnection, sdp: SessionDescription, local: Boolean) {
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
            error("set description failed: $failure")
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
    }

    private companion object {
        const val HOLD_MS = 3_000L
    }
}
