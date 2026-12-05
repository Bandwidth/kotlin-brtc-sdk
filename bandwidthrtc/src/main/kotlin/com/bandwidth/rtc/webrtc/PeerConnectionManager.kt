package com.bandwidth.rtc.webrtc

import android.content.Context
import com.bandwidth.rtc.signaling.rpc.SubscribeStreamRef
import com.bandwidth.rtc.types.*
import com.bandwidth.rtc.util.Logger
import kotlinx.coroutines.delay
import org.webrtc.*
import org.webrtc.audio.AudioDeviceModule
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import org.webrtc.MediaStreamTrack

private const val PUBLISH_ICE_CONNECT_TIMEOUT_MS = 10_000L

/** How long [PeerConnectionManager.cleanup] waits for in-flight native calls before disposing anyway. */
private const val NATIVE_DRAIN_TIMEOUT_MS = 2_000L

/**
 * Lifetimes of the media layer's objects (streams, tracks, peer connections, data channels, the
 * factory): calling into one after it is disposed, or touching one from an observer callback after
 * it is gone, is a native crash (SIGSEGV, SIGBUS) that no try/catch stops. Five rules, here and in
 * [com.bandwidth.rtc.media.RemoteStreamRegistry]:
 *  1. Ownership: one owner disposes each object, after taking it out of its field under [nativeLock].
 *  2. Every user registers under that same lock ([useNative]) before it reads a field, and finds it
 *     null once the object has been taken: it then fails cleanly and calls nothing.
 *  3. Dispose comes only once no registered user can still hold the object, and never by blocking
 *     a thread that may be WebRTC's own: a peer connection or data channel closed at a lost
 *     connection, and an unpublished stream's local track and source, are closed or disabled at
 *     once and kept, then disposed in [cleanup], which waits for every user and refuses later
 *     ones. A user already inside meets a closed object, which throws, or a disabled track.
 *  4. Observers are unregistered before their object is closed and disposed.
 *  5. Objects the factory made are disposed before the factory.
 */
class PeerConnectionManager(
    private val context: Context,
    private val options: RtcOptions?,
    private val audioDeviceModule: AudioDeviceModule? = null
) : PeerConnectionManagerInterface {

    private val log = Logger

    companion object {
        private var factoryInitialized = false
        private val VALID_DTMF_TONES = "0123456789ABCDabcd#*".toSet()

        /**
         * Test hook: runs in a local stream's creation after the publishing connection was read and
         * before the track is added to it, so a device test can lose the connection at exactly that
         * point. Never set outside tests.
         */
        @Volatile
        internal var beforePublishAddTrack: (() -> Unit)? = null

        /**
         * Test hook: runs at the start of every data channel state change the SDK's observer
         * receives, on WebRTC's thread, so a device test can hold one while a channel is torn down.
         * Never set outside tests.
         */
        @Volatile
        internal var onDataChannelStateChange: ((DataChannel) -> Unit)? = null
    }

    private val factory: PeerConnectionFactory

    // Written under [nativeLock] when taken for closing; read by registered users (see the rules above)
    @Volatile
    private var publishingPC: PeerConnection? = null
    @Volatile
    private var subscribingPC: PeerConnection? = null

    // The subscribing connection of a session that was lost, kept alive while a recovery builds its
    // replacement so the application's streams never go silent early. See closePeerConnections().
    @Volatile
    private var retiredSubscribingPC: PeerConnection? = null

    /**
     * Peer connections and data channels closed at a lost connection, or when a recovery's new
     * subscribing connection took over, and the local tracks and sources of an unpublished stream:
     * closed or disabled but not disposed, because a call that took one before it was closed may
     * still be inside it, or suspended in a negotiation that resumes on it. Disposed in [cleanup],
     * once every registered user has left. Guarded by [nativeLock].
     */
    private val closedAwaitingDispose = mutableListOf<() -> Unit>()

    private var publishHeartbeatDC: DataChannel? = null
    private var publishDiagnosticsDC: DataChannel? = null
    private var subscribeHeartbeatDC: DataChannel? = null
    private var subscribeDiagnosticsDC: DataChannel? = null

    private val publishedStreams = ConcurrentHashMap<String, MediaStream>()
    private val publishedAudioSources = ConcurrentHashMap<String, AudioSource>()
    private val publishedAudioTracks = ConcurrentHashMap<String, AudioTrack>()
    private val subscribedTrackMetadata = ConcurrentHashMap<String, TrackMetadata>()

    /**
     * Stream id to the gateway's track id, from the `a=msid` lines of the subscribe offer being
     * applied (VAPI-4677). onAddTrack can report a reused receiver's old track id; this finds the
     * track id the gateway keyed the call's details by.
     */
    private val offeredTrackIdByStream = ConcurrentHashMap<String, String>()

    /** Caller details the gateway lists by stream id, the offer's `streamMetadata`. */
    private val subscribedStreamMetadata = ConcurrentHashMap<String, TrackMetadata>()
    var subscribeSdpRevision: Long = 0
        private set
    // Tracks gateway-initiated ICE restarts on the publishing connection; separate from
    // subscribeSdpRevision because the two peer connections renegotiate independently.
    var publishSdpRevision: Long = 0
        private set

    override var onStreamAvailable: ((MediaStream, List<MediaType>, TrackMetadata?) -> Unit)? = null
    override var onStreamUnavailable: ((String) -> Unit)? = null
    override var onSubscribingIceConnectionStateChange: ((PeerConnection.IceConnectionState) -> Unit)? = null
    override var onPublishingIceConnectionStateChange: ((PeerConnection.IceConnectionState) -> Unit)? = null
    override var onHeartbeat: (() -> Unit)? = null
    override var onDtmfSent: ((DtmfSentEvent) -> Unit)? = null

    @Volatile
    private var publishIceConnected = false

    @Volatile
    private var subscribeIceConnected = false

    // Disposal is no longer something only the application asks for: a gateway-initiated websocket
    // close tears the session down mid-call, on whatever thread delivered that event, so an
    // application call like getCallStats() or sendDtmf() can land inside the disposal window.
    // Using a handle after dispose() is a JNI crash the application cannot catch, so every entry
    // point that dereferences one goes through [useNative].
    private val nativeLock = Object()

    @Volatile
    private var disposed = false

    /** Number of calls currently inside [useNative], i.e. holding a live reference to a handle. */
    private var activeNativeCalls = 0

    /**
     * Makes one SDP call with its peer connection guaranteed alive, failing the negotiation if the
     * manager has already been cleaned up.
     *
     * Only the calls issued from our own coroutine's thread need this. The nested
     * setLocalDescription() calls do not: they run inside a WebRTC observer callback on the
     * signaling thread, and dispose() blocks on that same thread, so WebRTC itself serializes them
     * against teardown.
     */
    private fun <T> Continuation<T>.withLiveNative(block: () -> Unit) {
        useNative(block) ?: resumeWithException(
            BandwidthRTCError.SdpNegotiationFailed("Peer connection manager has been cleaned up")
        )
    }

    /**
     * Runs [block] with the native handles guaranteed alive, or returns null if the manager has
     * already been cleaned up.
     *
     * The registration count, not the lock, is what holds disposal off: [nativeLock] is held only
     * long enough to register and deregister, never across [block]. That matters because WebRTC's
     * proxy calls (dispose, insertDtmf, createPeerConnection) block on its signaling thread, and
     * that same thread delivers the observer callbacks that reach application code - an
     * application handler calling back into the SDK while a lock was held across one of those
     * would deadlock.
     */
    private inline fun <T> useNative(block: () -> T): T? {
        synchronized(nativeLock) {
            if (disposed) return null
            activeNativeCalls++
        }
        try {
            return block()
        } finally {
            synchronized(nativeLock) {
                activeNativeCalls--
                nativeLock.notifyAll()
            }
        }
    }

    init {
        if (!factoryInitialized) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            factoryInitialized = true
        }

        val builder = PeerConnectionFactory.builder()
        if (audioDeviceModule != null) {
            builder.setAudioDeviceModule(audioDeviceModule)
        }
        factory = builder.createPeerConnectionFactory()
    }

    private fun createRtcConfiguration(): PeerConnection.RTCConfiguration {
        val iceServers = options?.iceServers ?: emptyList()
        val config = PeerConnection.RTCConfiguration(iceServers)
        config.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        config.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        config.iceTransportsType = options?.iceTransportPolicy ?: PeerConnection.IceTransportsType.ALL
        return config
    }

    override fun setupPublishingPeerConnection(): PeerConnection = useNative {
        val config = createRtcConfiguration()

        val observer = PeerConnectionObserver(PeerConnectionType.PUBLISH)
        val pc = factory.createPeerConnection(
            config,
            observer
        ) ?: throw BandwidthRTCError.ConnectionFailed("Failed to create publishing peer connection")
        observer.pc = pc

        synchronized(nativeLock) {
            this.publishingPC = pc
        }
        log.debug("Publishing peer connection created")
        pc
    } ?: throw BandwidthRTCError.ConnectionFailed("Peer connection manager has been cleaned up")

    override fun setupSubscribingPeerConnection(): PeerConnection = useNative {
        val config = createRtcConfiguration()

        val observer = PeerConnectionObserver(PeerConnectionType.SUBSCRIBE)
        val pc = factory.createPeerConnection(
            config,
            observer
        ) ?: throw BandwidthRTCError.ConnectionFailed("Failed to create subscribing peer connection")
        observer.pc = pc

        synchronized(nativeLock) {
            this.subscribingPC = pc
        }
        log.debug("Subscribing peer connection created")
        pc
    } ?: throw BandwidthRTCError.ConnectionFailed("Peer connection manager has been cleaned up")

    override suspend fun waitForPublishIceConnected() {
        if (publishIceConnected) {
            log.debug("Publish ICE already connected, skipping wait")
            return
        }
        val deadline = System.currentTimeMillis() + PUBLISH_ICE_CONNECT_TIMEOUT_MS
        while (!publishIceConnected) {
            if (disposed) {
                throw BandwidthRTCError.PublishFailed("Peer connection manager was cleaned up while waiting for publish ICE")
            }
            if (System.currentTimeMillis() >= deadline) {
                throw BandwidthRTCError.PublishFailed(
                    "Publish peer connection did not reach connected within ${PUBLISH_ICE_CONNECT_TIMEOUT_MS}ms"
                )
            }
            delay(50)
        }
    }

    override suspend fun waitForIceConnected() {
        val deadline = System.currentTimeMillis() + PUBLISH_ICE_CONNECT_TIMEOUT_MS
        while (!publishIceConnected || !subscribeIceConnected) {
            if (disposed) {
                throw BandwidthRTCError.ConnectionFailed("Peer connection manager was cleaned up while waiting for ICE")
            }
            if (System.currentTimeMillis() >= deadline) {
                throw BandwidthRTCError.ConnectionFailed(
                    "Peer connections did not reach connected within ${PUBLISH_ICE_CONNECT_TIMEOUT_MS}ms " +
                        "(publish=$publishIceConnected, subscribe=$subscribeIceConnected)"
                )
            }
            delay(50)
        }
    }

    override fun remoteStreamRefs(): List<SubscribeStreamRef> = useNative {
        val sdp = subscribingPC?.remoteDescription?.description ?: return@useNative emptyList()
        parseRemoteStreamRefs(sdp)
    } ?: emptyList()

    override fun closePeerConnections(retainSubscribing: Boolean) {
        useNative {
            // Senders go first, as in cleanup(), so closing the peer connection never disposes a
            // local track this manager still owns and will attach to the next peer connection.
            publishingPC?.let { pc ->
                for (sender in pc.senders) {
                    try { pc.removeTrack(sender) } catch (_: Exception) {}
                }
            }
            synchronized(nativeLock) {
                if (retainSubscribing && retiredSubscribingPC == null) {
                    // Taken out of subscribingPC first, so its observer stops counting as current and
                    // closeDataChannelsAndPeerConnections() below leaves the connection itself alone
                    retiredSubscribingPC = subscribingPC
                    subscribingPC = null
                }
            }
            closeDataChannelsAndPeerConnections(dispose = false)
            // Metadata belongs to the offers of the connection being closed
            subscribedTrackMetadata.clear()
            subscribedStreamMetadata.clear()
            // So do the offered track ids per stream, read from the same offers
            offeredTrackIdByStream.clear()
            if (retiredSubscribingPC != null) {
                log.info("Peer connections closed; the old subscribing connection plays on until it is replaced")
            } else {
                log.info("Peer connections closed; factory, audio device and local tracks kept")
            }
        }
    }

    override fun closeRetiredSubscribing() {
        useNative {
            val pc = synchronized(nativeLock) {
                retiredSubscribingPC.also { retiredSubscribingPC = null }
            } ?: return@useNative
            // Closed now, disposed in cleanup(): see the rules at the top of this class
            pc.close()
            synchronized(nativeLock) {
                closedAwaitingDispose.add { pc.dispose() }
            }
            log.info("Retired subscribing peer connection closed")
        }
    }

    override fun createStreamContainer(streamId: String): MediaStream? =
        useNative { factory.createLocalMediaStream(streamId) }

    /**
     * Takes the data channels and the current peer connections out of their fields, under
     * [nativeLock], so a user that registers later finds none; then unregisters the channels'
     * observers and closes everything. With [dispose] (only from [cleanup], once every user has left)
     * they are disposed too; otherwise they are kept for [cleanup] (rule 3 at the top of the class).
     */
    private fun closeDataChannelsAndPeerConnections(dispose: Boolean) {
        val channels: List<DataChannel>
        val connections: List<PeerConnection>
        synchronized(nativeLock) {
            channels = listOfNotNull(publishHeartbeatDC, publishDiagnosticsDC, subscribeHeartbeatDC, subscribeDiagnosticsDC)
            publishHeartbeatDC = null
            publishDiagnosticsDC = null
            subscribeHeartbeatDC = null
            subscribeDiagnosticsDC = null
            connections = listOfNotNull(publishingPC, subscribingPC)
            publishingPC = null
            subscribingPC = null
        }
        for (dc in channels) {
            // Observer first: closing makes WebRTC report a state change on its own thread, and a
            // callback that reads a channel being disposed on another thread crashes the app
            dc.unregisterObserver()
            dc.close()
        }
        for (pc in connections) {
            pc.close()
        }
        val disposals = channels.map { dc -> { dc.dispose() } } + connections.map { pc -> { pc.dispose() } }
        if (dispose) {
            for (d in disposals) {
                d()
            }
        } else {
            synchronized(nativeLock) {
                closedAwaitingDispose.addAll(disposals)
            }
        }

        subscribeSdpRevision = 0
        publishSdpRevision = 0
        publishIceConnected = false
        subscribeIceConnected = false
    }

    /**
     * The SDP negotiation methods below suspend on WebRTC's own observer callbacks, so they cannot
     * register with [useNative] for the whole call the way the synchronous entry points do - that
     * would hold disposal off across a suspension of unbounded length. Each individual native call
     * is registered instead, via [withLiveNative]: the calls themselves are synchronous, so a
     * teardown landing during a suspension is caught by the next one rather than crashing in it.
     *
     * The entry checks on [disposed] are only a fast path. They are not the guarantee, because the
     * session coroutine driving a negotiation is not always cancelled by a teardown - the
     * "sdpOffer" signaling event handler launches an untracked coroutine, so a renegotiation
     * arriving as the socket closes can be mid-suspension when cleanup() runs.
     */
    override suspend fun answerInitialOffer(
        sdpOffer: String,
        pcType: PeerConnectionType,
        metadata: Map<String, TrackMetadata>?,
        streamMetadata: Map<String, TrackMetadata>?
    ): String {
        if (disposed) throw BandwidthRTCError.SdpNegotiationFailed("Peer connection manager has been cleaned up")
        val pc = when (pcType) {
            PeerConnectionType.PUBLISH -> publishingPC
            PeerConnectionType.SUBSCRIBE -> subscribingPC
        } ?: throw BandwidthRTCError.SdpNegotiationFailed("$pcType peer connection not available")
        if (pcType == PeerConnectionType.SUBSCRIBE) {
            // A recoverSession answer's offer carries the details of the calls it presents; they are
            // looked up as its tracks arrive, during setRemoteDescription below
            metadata?.let { subscribedTrackMetadata.putAll(it) }
            streamMetadata?.let { subscribedStreamMetadata.putAll(it) }
            recordOfferedTracks(sdpOffer)
        }

        val offer = SessionDescription(SessionDescription.Type.OFFER, sdpOffer)

        suspendCoroutine { continuation ->
            continuation.withLiveNative {
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() = continuation.resume(Unit)
                    override fun onSetFailure(error: String?) =
                        continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "setRemoteDescription failed"))
                    override fun onCreateSuccess(sdp: SessionDescription?) {}
                    override fun onCreateFailure(error: String?) {}
                }, offer)
            }
        }

        val answerConstraints = MediaConstraints()
        val answerSdp = suspendCoroutine { continuation ->
            continuation.withLiveNative {
                pc.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription?) {
                        if (sdp == null) {
                            continuation.resumeWithException(
                                BandwidthRTCError.SdpNegotiationFailed("No SDP answer generated")
                            )
                            return
                        }
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onSetSuccess() = continuation.resume(sdp.description)
                            override fun onSetFailure(error: String?) =
                                continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "setLocalDescription failed"))
                            override fun onCreateSuccess(sdp: SessionDescription?) {}
                            override fun onCreateFailure(error: String?) {}
                        }, sdp)
                    }
                    override fun onCreateFailure(error: String?) =
                        continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "createAnswer failed"))
                    override fun onSetSuccess() {}
                    override fun onSetFailure(error: String?) {}
                }, answerConstraints)
            }
        }

        return answerSdp
    }

    override fun addLocalTracks(audio: Boolean): MediaStream =
        useNative { createLocalStream(audio = audio, streamId = UUID.randomUUID().toString()) }
            ?: throw BandwidthRTCError.PublishFailed("Peer connection manager has been cleaned up")

    /**
     * Build a local stream under a caller-chosen id.
     *
     * Re-acquiring after a reconnect reuses the previous stream id so the RtcStream handle the
     * application is already holding keeps working: unpublish() matches on stream id, as does any
     * application state keyed by it. A session recovery does not get here at all: the captured
     * tracks survive it (see [closePeerConnections]) and are re-attached as they are.
     */
    private fun createLocalStream(audio: Boolean, streamId: String): MediaStream {
        val pc = publishingPC ?: throw BandwidthRTCError.PublishFailed("Publishing peer connection not set up")

        val stream = factory.createLocalMediaStream(streamId)

        if (audio) {
            val ap = options?.audioProcessing ?: AudioProcessingOptions()
            val audioConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", ap.enableSoftwareEchoCancellation.toString()))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", ap.enableSoftwareNoiseSuppression.toString()))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", ap.enableAutoGainControl.toString()))
                mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", ap.enableHighpassFilter.toString()))
            }
            val audioSource = factory.createAudioSource(audioConstraints)
            publishedAudioSources[streamId] = audioSource
            val audioTrack = factory.createAudioTrack("audio-$streamId", audioSource)
            publishedAudioTracks[streamId] = audioTrack
            stream.addTrack(audioTrack)
            beforePublishAddTrack?.invoke()
            try {
                pc.addTrack(audioTrack, listOf(streamId))
            } catch (e: IllegalStateException) {
                // The connection was closed at a lost connection after it was read above: it is
                // kept, not disposed, until cleanup(), so this throws rather than crashes. Nothing
                // of this stream is kept.
                publishedAudioTracks.remove(streamId)
                publishedAudioSources.remove(streamId)?.dispose()
                stream.dispose()
                throw BandwidthRTCError.PublishFailed("The publishing peer connection was closed: ${e.message}")
            }
            log.debug("Added audio track to publishing PC")
        } else {
            log.debug("addLocalTracks called with audio=false")
        }

        publishedStreams[streamId] = stream
        return stream
    }

    /**
     * Re-attach a previously published stream to the current publishing peer connection.
     *
     * A track that ended while the session was down produces a sender that never sends RTP, which
     * leaves the endpoint ineligible on the platform even though the SDP looks correct, so anything
     * that is not still live is re-acquired from scratch instead of being re-attached dead.
     *
     * The caller is responsible for renegotiating once all streams have been re-attached.
     */
    override fun republishLocalStream(streamId: String, audio: Boolean): MediaStream = useNative {
        val pc = publishingPC ?: throw BandwidthRTCError.PublishFailed("Publishing peer connection not set up")

        val stream = publishedStreams[streamId]
        val track = publishedAudioTracks[streamId]
        val live = stream != null && (!audio || track?.state() == MediaStreamTrack.State.LIVE)

        if (!live) {
            log.info("Re-acquiring local tracks for stream $streamId (previous tracks are gone)")
            removeLocalTracks(streamId)
            return@useNative createLocalStream(audio = audio, streamId = streamId)
        }

        track?.let { pc.addTrack(it, listOf(streamId)) }
        log.debug("Re-attached live local tracks for stream $streamId")
        stream!!
    } ?: throw BandwidthRTCError.PublishFailed("Peer connection manager has been cleaned up")

    override suspend fun createPublishOffer(): String {
        if (disposed) throw BandwidthRTCError.PublishFailed("Peer connection manager has been cleaned up")
        val pc = publishingPC
            ?: throw BandwidthRTCError.PublishFailed("Publishing peer connection not available")

        val offerConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }

        val offerSdp = suspendCoroutine { continuation ->
            continuation.withLiveNative {
                pc.createOffer(object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription?) {
                        if (sdp == null) {
                            continuation.resumeWithException(
                                BandwidthRTCError.SdpNegotiationFailed("No SDP offer generated")
                            )
                            return
                        }
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onSetSuccess() = continuation.resume(sdp.description)
                            override fun onSetFailure(error: String?) =
                                continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "setLocalDescription failed"))
                            override fun onCreateSuccess(sdp: SessionDescription?) {}
                            override fun onCreateFailure(error: String?) {}
                        }, sdp)
                    }
                    override fun onCreateFailure(error: String?) =
                        continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "createOffer failed"))
                    override fun onSetSuccess() {}
                    override fun onSetFailure(error: String?) {}
                }, offerConstraints)
            }
        }

        log.debug("Publish SDP offer created")
        return offerSdp
    }

    override suspend fun applyPublishAnswer(remoteAnswer: String) {
        if (disposed) throw BandwidthRTCError.PublishFailed("Peer connection manager has been cleaned up")
        val pc = publishingPC
            ?: throw BandwidthRTCError.PublishFailed("Publishing peer connection not available")

        val answer = SessionDescription(SessionDescription.Type.ANSWER, remoteAnswer)

        suspendCoroutine { continuation ->
            continuation.withLiveNative {
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() = continuation.resume(Unit)
                    override fun onSetFailure(error: String?) =
                        continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "setRemoteDescription failed"))
                    override fun onCreateSuccess(sdp: SessionDescription?) {}
                    override fun onCreateFailure(error: String?) {}
                }, answer)
            }
        }

        log.debug("Publish SDP answer applied")
    }

    override suspend fun handleSubscribeSdpOffer(
        sdpOffer: String,
        sdpRevision: Long?,
        metadata: Map<String, TrackMetadata>?,
        streamMetadata: Map<String, TrackMetadata>?
    ): String {
        if (disposed) throw BandwidthRTCError.SdpNegotiationFailed("Peer connection manager has been cleaned up")
        val effectiveRevision = sdpRevision ?: (subscribeSdpRevision + 1)

        if (effectiveRevision <= subscribeSdpRevision && subscribeSdpRevision != 0L) {
            log.warn("Rejecting stale SDP offer (revision $effectiveRevision <= $subscribeSdpRevision)")
            throw BandwidthRTCError.SdpNegotiationFailed("Stale SDP offer")
        }

        if (subscribeSdpRevision == 0L) {
            log.debug("Accepting first subscribe SDP offer (revision 0→$effectiveRevision)")
        }

        val pc = subscribingPC
            ?: throw BandwidthRTCError.SdpNegotiationFailed("Subscribing peer connection not available")

        log.debug("[subscribe] Handling offer (revision=$effectiveRevision)")

        metadata?.let { subscribedTrackMetadata.putAll(it) }
        streamMetadata?.let { subscribedStreamMetadata.putAll(it) }
        recordOfferedTracks(sdpOffer)

        val offer = SessionDescription(SessionDescription.Type.OFFER, sdpOffer)

        log.debug("[subscribe] setRemoteDescription...")
        suspendCoroutine { continuation ->
            continuation.withLiveNative {
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        log.debug("[subscribe] setRemoteDescription SUCCESS")
                        continuation.resume(Unit)
                    }
                    override fun onSetFailure(error: String?) {
                        log.error("[subscribe] setRemoteDescription FAILED: $error")
                        continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "setRemoteDescription failed"))
                    }
                    override fun onCreateSuccess(sdp: SessionDescription?) {}
                    override fun onCreateFailure(error: String?) {}
                }, offer)
            }
        }

        log.debug("[subscribe] createAnswer...")
        val answerConstraints = MediaConstraints()

        val answerSdp = suspendCoroutine { continuation ->
            continuation.withLiveNative {
                pc.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription?) {
                        if (sdp == null) {
                            log.error("[subscribe] createAnswer returned null")
                            continuation.resumeWithException(
                                BandwidthRTCError.SdpNegotiationFailed("No SDP answer generated")
                            )
                            return
                        }

                        log.debug("[subscribe] setLocalDescription...")
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onSetSuccess() {
                                log.debug("[subscribe] setLocalDescription SUCCESS")
                                continuation.resume(sdp.description)
                            }
                            override fun onSetFailure(error: String?) {
                                log.error("[subscribe] setLocalDescription FAILED: $error")
                                continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "setLocalDescription failed"))
                            }
                            override fun onCreateSuccess(sdp: SessionDescription?) {}
                            override fun onCreateFailure(error: String?) {}
                        }, sdp)
                    }
                    override fun onCreateFailure(error: String?) {
                        log.error("[subscribe] createAnswer FAILED: $error")
                        continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "createAnswer failed"))
                    }
                    override fun onSetSuccess() {}
                    override fun onSetFailure(error: String?) {}
                }, answerConstraints)
            }
        }

        subscribeSdpRevision = effectiveRevision
        log.debug("[subscribe] Complete (revision=$effectiveRevision)")
        return answerSdp
    }

    /**
     * Applies a gateway-initiated ICE restart offer on the publishing connection and answers it.
     * The gateway owns ICE restart for this side - the SDK never creates this offer itself, only
     * answers it - so unlike [createPublishOffer] there is no local createOffer step here.
     */
    override suspend fun handlePublishSdpOffer(sdpOffer: String, sdpRevision: Long?): String {
        if (disposed) {
            throw BandwidthRTCError.SdpNegotiationFailed("Peer connection manager has been cleaned up")
        }
        val effectiveRevision = sdpRevision ?: (publishSdpRevision + 1)

        if (effectiveRevision <= publishSdpRevision && publishSdpRevision != 0L) {
            log.warn("Rejecting stale publish SDP offer (revision $effectiveRevision <= $publishSdpRevision)")
            throw BandwidthRTCError.SdpNegotiationFailed("Stale SDP offer")
        }

        val pc = publishingPC
            ?: throw BandwidthRTCError.SdpNegotiationFailed("Publishing peer connection not available")

        log.debug("[publish] Handling gateway-initiated offer (revision=$effectiveRevision)")

        val offer = SessionDescription(SessionDescription.Type.OFFER, sdpOffer)

        suspendCoroutine { continuation ->
            continuation.withLiveNative {
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() = continuation.resume(Unit)
                    override fun onSetFailure(error: String?) =
                        continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "setRemoteDescription failed"))
                    override fun onCreateSuccess(sdp: SessionDescription?) {}
                    override fun onCreateFailure(error: String?) {}
                }, offer)
            }
        }

        val answerConstraints = MediaConstraints()
        val answerSdp = suspendCoroutine { continuation ->
            continuation.withLiveNative {
                pc.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription?) {
                        if (sdp == null) {
                            continuation.resumeWithException(
                                BandwidthRTCError.SdpNegotiationFailed("No SDP answer generated")
                            )
                            return
                        }
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onSetSuccess() = continuation.resume(sdp.description)
                            override fun onSetFailure(error: String?) =
                                continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "setLocalDescription failed"))
                            override fun onCreateSuccess(sdp: SessionDescription?) {}
                            override fun onCreateFailure(error: String?) {}
                        }, sdp)
                    }
                    override fun onCreateFailure(error: String?) =
                        continuation.resumeWithException(BandwidthRTCError.SdpNegotiationFailed(error ?: "createAnswer failed"))
                    override fun onSetSuccess() {}
                    override fun onSetFailure(error: String?) {}
                }, answerConstraints)
            }
        }

        publishSdpRevision = effectiveRevision
        log.debug("[publish] Complete (revision=$effectiveRevision)")
        return answerSdp
    }

    override fun removeLocalTracks(streamId: String) {
        useNative {
            // No publishing peer connection during a recovery; the capture still stops at once,
            // so an unpublish then takes effect at once.
            val pc = publishingPC
            // Taken out under the lock, so a user that registers later finds none (rule 1)
            val (stream, source) = synchronized(nativeLock) {
                val taken = publishedStreams.remove(streamId)
                publishedAudioTracks.remove(streamId)
                taken to publishedAudioSources.remove(streamId)
            }
            if (stream == null) {
                log.warn("removeLocalTracks: stream $streamId not found")
                return@useNative
            }

            val tracks = stream.audioTracks.toList()
            for (track in tracks) {
                val matchingSenders = pc?.senders?.filter { it.track()?.id() == track.id() } ?: emptyList()
                for (sender in matchingSenders) {
                    pc?.removeTrack(sender)
                    log.debug("Removed sender for track ${track.id()}")
                }
                // The capture stops now: no enabled track is left to record for
                track.setEnabled(false)
            }
            // Disposed in cleanup(), not here: a recovery's republish may have read this stream's
            // track just before it was taken out, and calls into it next (rule 3)
            synchronized(nativeLock) {
                for (track in tracks) {
                    closedAwaitingDispose.add { track.dispose() }
                }
                source?.let { closedAwaitingDispose.add { it.dispose() } }
            }
            log.debug("Removed local tracks for stream $streamId")
        }
    }

    override fun sendDtmf(tone: String, duration: Int, interToneGap: Int) {
        useNative {
            val pc = publishingPC ?: return@useNative

            for (sender in pc.senders) {
                val track = sender.track()
                if (track?.kind() == "audio") {
                    val dtmfSender = sender.dtmf() ?: continue
                    if (!dtmfSender.canInsertDtmf()) {
                        log.warn("DTMF sender not ready — tone dropped: $tone")
                        continue
                    }
                    if (dtmfSender.insertDtmf(tone, duration, interToneGap)) {
                        log.debug("Sent DTMF: $tone")
                        val streamId = publishedStreams.entries.find { (_, stream) ->
                            stream.audioTracks.any { it.id() == track.id() }
                        }?.key
                        // insertDtmf is fire-and-forget with no completion signal from WebRTC, so this
                        // reports tones as queued rather than as actually played.
                        if (streamId != null) {
                            for (character in tone) {
                                if (VALID_DTMF_TONES.contains(character)) {
                                    onDtmfSent?.invoke(DtmfSentEvent(tone = character.toString(), streamId = streamId))
                                }
                            }
                        }
                    } else {
                        log.warn("insertDtmf failed for tone: $tone")
                    }
                    return@useNative
                }
            }
            log.warn("No audio sender found for DTMF")
        }
    }

    override fun getCallStats(
        previousInboundBytes: Int,
        previousOutboundBytes: Int,
        previousTimestamp: Double,
        completion: (CallStatsSnapshot) -> Unit
    ) {
        val snapshot = CallStatsSnapshot()
        var pendingCount = 0
        val lock = Object()

        fun checkDone() {
            synchronized(lock) {
                pendingCount--
                if (pendingCount == 0) {
                    snapshot.timestamp = System.currentTimeMillis() / 1000.0
                    val timeDelta = snapshot.timestamp - previousTimestamp
                    if (timeDelta > 0 && previousTimestamp > 0) {
                        val inDelta = maxOf(0, snapshot.bytesReceived - previousInboundBytes)
                        val outDelta = maxOf(0, snapshot.bytesSent - previousOutboundBytes)
                        snapshot.inboundBitrate = (inDelta * 8.0) / timeDelta
                        snapshot.outboundBitrate = (outDelta * 8.0) / timeDelta
                    }
                    completion(snapshot)
                }
            }
        }

        // Only the two getStats() calls dereference a peer connection; the collector callbacks
        // below read the report they are handed, which is plain Java data, so they stay safe even
        // if a teardown lands while they are in flight. Registering the launches is enough.
        useNative {
            val subPC = subscribingPC
            if (subPC != null) {
                synchronized(lock) { pendingCount++ }
                subPC.getStats(RTCStatsCollectorCallback { report ->
                    var peerPacketsReceived = 0
                    var peerBytesReceived = 0
                    var peerPacketsSent = 0
                    var peerBytesSent = 0
                    var codecId: String? = null
                    var selectedPairId: String? = null
                    var fallbackPair: RTCStats? = null
                    for ((_, stat) in report.statsMap) {
                        if (stat.type == "inbound-rtp") {
                            val kind = stat.members["kind"] as? String
                            if (kind == "audio") {
                                // With several audio streams (e.g. a conference), counters are summed
                                // and quality fields keep the highest value.
                                val packets = (stat.members["packetsReceived"] as? Number)?.toInt() ?: 0
                                val bytes = (stat.members["bytesReceived"] as? Number)?.toInt() ?: 0
                                snapshot.packetsReceived += packets
                                snapshot.packetsLost += (stat.members["packetsLost"] as? Number)?.toInt() ?: 0
                                snapshot.bytesReceived += bytes
                                peerPacketsReceived += packets
                                peerBytesReceived += bytes
                                snapshot.jitter = maxOf(snapshot.jitter, (stat.members["jitter"] as? Number)?.toDouble() ?: 0.0)
                                snapshot.audioLevel = maxOf(snapshot.audioLevel, (stat.members["audioLevel"] as? Number)?.toDouble() ?: 0.0)
                                if (codecId == null) {
                                    codecId = stat.members["codecId"] as? String
                                }
                            }
                        }
                        if (stat.type == "outbound-rtp" && stat.members["kind"] == "audio") {
                            peerPacketsSent += (stat.members["packetsSent"] as? Number)?.toInt() ?: 0
                            peerBytesSent += (stat.members["bytesSent"] as? Number)?.toInt() ?: 0
                        }
                        if (stat.type == "transport") {
                            selectedPairId = stat.members["selectedCandidatePairId"] as? String
                        }
                        if (stat.type == "candidate-pair") {
                            val state = stat.members["state"] as? String
                            if (stat.members["nominated"] == true && state == "succeeded") {
                                fallbackPair = stat
                            }
                        }
                    }
                    // Prefer the transport's selected pair; fall back to a nominated, succeeded one.
                    val activePair = selectedPairId?.let { report.statsMap[it] } ?: fallbackPair
                    snapshot.roundTripTime = (activePair?.members?.get("currentRoundTripTime") as? Number)?.toDouble() ?: 0.0
                    if (codecId != null) {
                        val codecStat = report.statsMap[codecId]
                        if (codecStat != null) {
                            val mimeType = codecStat.members["mimeType"] as? String
                            if (mimeType != null) {
                                snapshot.codec = mimeType.removePrefix("audio/")
                            }
                        }
                    }
                    snapshot.subscribePeer = PeerCallStats(
                        packetsSent = peerPacketsSent,
                        bytesSent = peerBytesSent,
                        packetsReceived = peerPacketsReceived,
                        bytesReceived = peerBytesReceived
                    )
                    checkDone()
                })
            }

            val pubPC = publishingPC
            if (pubPC != null) {
                synchronized(lock) { pendingCount++ }
                pubPC.getStats(RTCStatsCollectorCallback { report ->
                    var peerPacketsSent = 0
                    var peerBytesSent = 0
                    var peerPacketsReceived = 0
                    var peerBytesReceived = 0
                    for ((_, stat) in report.statsMap) {
                        if (stat.type == "outbound-rtp") {
                            val kind = stat.members["kind"] as? String
                            if (kind == "audio") {
                                val packets = (stat.members["packetsSent"] as? Number)?.toInt() ?: 0
                                val bytes = (stat.members["bytesSent"] as? Number)?.toInt() ?: 0
                                snapshot.packetsSent += packets
                                snapshot.bytesSent += bytes
                                peerPacketsSent += packets
                                peerBytesSent += bytes
                            }
                        }
                        if (stat.type == "inbound-rtp" && stat.members["kind"] == "audio") {
                            peerPacketsReceived += (stat.members["packetsReceived"] as? Number)?.toInt() ?: 0
                            peerBytesReceived += (stat.members["bytesReceived"] as? Number)?.toInt() ?: 0
                        }
                        // Remote receiver's RTCP report on our outbound stream.
                        if (stat.type == "remote-inbound-rtp") {
                            val kind = stat.members["kind"] as? String
                            if (kind == "audio") {
                                snapshot.remoteFractionLost = maxOf(snapshot.remoteFractionLost, (stat.members["fractionLost"] as? Number)?.toDouble() ?: 0.0)
                                snapshot.remoteJitter = maxOf(snapshot.remoteJitter, (stat.members["jitter"] as? Number)?.toDouble() ?: 0.0)
                                snapshot.rtcpRoundTripTime = maxOf(snapshot.rtcpRoundTripTime, (stat.members["roundTripTime"] as? Number)?.toDouble() ?: 0.0)
                            }
                        }
                    }
                    snapshot.publishPeer = PeerCallStats(
                        packetsSent = peerPacketsSent,
                        bytesSent = peerBytesSent,
                        packetsReceived = peerPacketsReceived,
                        bytesReceived = peerBytesReceived
                    )
                    checkDone()
                })
            }
        }

        // Outside useNative: nothing left to dereference, and completion() is application code -
        // running it while registered would hold disposal off for as long as the application takes.
        synchronized(lock) {
            if (pendingCount == 0) {
                completion(snapshot)
            }
        }
    }

    override fun cleanup() {
        synchronized(nativeLock) {
            if (disposed) {
                log.debug("cleanup() ignored - peer connection manager is already cleaned up")
                return
            }
            // Flipping this first is what makes the rest safe: every later caller bails out of
            // useNative() instead of reaching for a handle this call is about to free.
            disposed = true

            // Wait for calls that registered before the flag flipped. wait() releases the lock,
            // so they can deregister. Disposing anyway after the timeout is the deliberate
            // ceiling - a native call wedged for two seconds is already broken, and blocking
            // teardown on it forever is worse than the crash risk of proceeding.
            val deadline = System.currentTimeMillis() + NATIVE_DRAIN_TIMEOUT_MS
            while (activeNativeCalls > 0) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    log.warn("Disposing with $activeNativeCalls native call(s) still in flight")
                    break
                }
                nativeLock.wait(remaining)
            }
        }

        // Everything below runs with no lock held - see [useNative].

        // 1. Remove senders from PCs before disposing tracks
        publishingPC?.let { pc ->
            for (sender in pc.senders) {
                try { pc.removeTrack(sender) } catch (_: Exception) {}
            }
        }

        // 2. Dispose audio tracks and sources
        for ((streamId, stream) in publishedStreams) {
            for (track in stream.audioTracks) {
                track.setEnabled(false)
                track.dispose()
            }
            publishedAudioSources[streamId]?.dispose()
        }
        publishedStreams.clear()
        publishedAudioSources.clear()
        publishedAudioTracks.clear()

        // 3. Close data channels, then close and dispose peer connections, the retired one included,
        //    and dispose those closed earlier in the session (every user has left by now)
        closeDataChannelsAndPeerConnections(dispose = true)
        retiredSubscribingPC?.close()
        retiredSubscribingPC?.dispose()
        retiredSubscribingPC = null
        val earlier = synchronized(nativeLock) {
            closedAwaitingDispose.toList().also { closedAwaitingDispose.clear() }
        }
        for (d in earlier) {
            d()
        }

        // 4. Dispose factory and reset initialization flag so the next
        //    PeerConnectionManager can re-initialize the native WebRTC library
        factory.dispose()
        factoryInitialized = false

        log.info("Peer connections cleaned up")
    }

    private inner class PeerConnectionObserver(
        private val pcType: PeerConnectionType
    ) : PeerConnection.Observer {

        /** The connection this observes; set right after it is created. */
        @Volatile
        var pc: PeerConnection? = null

        /**
         * Whether this connection is still the manager's current one of its type. A connection that
         * was closed for a recovery, or retired while its replacement is built, must not move the
         * ICE flags, register data channels or report streams for the new one.
         */
        private fun isCurrent(): Boolean {
            val own = pc ?: return false
            val current = if (pcType == PeerConnectionType.PUBLISH) publishingPC else subscribingPC
            return own === current
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState?) {
            log.debug("Signaling state [$pcType]: $state")
        }

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            log.debug("ICE connection state [$pcType]: $state")
            if (!isCurrent()) {
                log.debug("Ignoring ICE state of a replaced $pcType connection")
                return
            }

            if (pcType == PeerConnectionType.PUBLISH) {
                if (state == PeerConnection.IceConnectionState.CONNECTED ||
                    state == PeerConnection.IceConnectionState.COMPLETED
                ) {
                    publishIceConnected = true
                }
                state?.let { onPublishingIceConnectionStateChange?.invoke(it) }
            } else if (pcType == PeerConnectionType.SUBSCRIBE) {
                subscribeIceConnected = state == PeerConnection.IceConnectionState.CONNECTED ||
                    state == PeerConnection.IceConnectionState.COMPLETED
                state?.let { onSubscribingIceConnectionStateChange?.invoke(it) }
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) {
            log.debug("ICE receiving change [$pcType]: $receiving")
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            log.debug("ICE gathering state [$pcType]: $state")
        }

        override fun onIceCandidate(candidate: IceCandidate?) {
            log.debug("ICE candidate generated (bundled in SDP)")
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {
            log.debug("ICE candidates removed")
        }

        override fun onAddStream(stream: MediaStream?) {
            if (stream == null || !isCurrent()) {
                return
            }
            log.info("Stream added on $pcType PC: ${stream.id} (audio=${stream.audioTracks.size}, video=${stream.videoTracks.size})")

            for (track in stream.audioTracks) {
                log.debug("  Audio track: ${track.id()}, enabled=${track.enabled()}, state=${track.state()}")
            }

            if (pcType == PeerConnectionType.SUBSCRIBE) {
                // WebRTC reports a stream through onAddTrack only when a media section starts
                // receiving. A call the gateway moves onto a media section that is already receiving
                // (one call's stream replaced by another's in one offer) is reported only here, as
                // this onAddStream after an onRemoveStream of the call it replaces. An ordinary new
                // call is reported by both: the SDK's stream registry turns the second report into a
                // duplicate, so the application hears of the stream once, with the caller details
                // whichever report comes first (both run while the offer is applied, after its
                // details were stored).
                if (stream.audioTracks.isEmpty()) {
                    return
                }
                val metadata = takeSubscribeMetadata(stream.id, stream.audioTracks.first().id())
                deliver("onAddStream") { onStreamAvailable?.invoke(stream, listOf(MediaType.AUDIO), metadata) }
                return
            }

            val mediaTypes = mutableListOf<MediaType>()
            if (stream.audioTracks.isNotEmpty()) mediaTypes.add(MediaType.AUDIO)

            deliver("onAddStream") { onStreamAvailable?.invoke(stream, mediaTypes, null) }
        }

        override fun onRemoveStream(stream: MediaStream?) {
            if (stream == null || !isCurrent()) {
                return
            }
            log.info("Stream removed: ${stream.id}")
            deliver("onRemoveStream") { onStreamUnavailable?.invoke(stream.id) }
        }

        override fun onDataChannel(dataChannel: DataChannel?) {
            if (dataChannel == null) {
                return
            }
            if (!isCurrent()) {
                // A late channel from a replaced connection is closed, not adopted
                dataChannel.close()
                dataChannel.dispose()
                return
            }
            val label = dataChannel.label()
            log.debug("Data channel opened on $pcType PC: $label (id=${dataChannel.id()})")

            // Registered before it is kept, so whoever takes it from its field to close it finds an
            // observer to unregister (rule 4 at the top of the class)
            dataChannel.registerObserver(DataChannelObserver(dataChannel))

            // Kept under the lock that closing takes it under, and only while this connection is
            // still current: one closed meanwhile takes no new channel
            val kept = synchronized(nativeLock) {
                if (!isCurrent()) {
                    false
                } else {
                    when (label) {
                        "__heartbeat__" -> {
                            if (pcType == PeerConnectionType.PUBLISH) {
                                publishHeartbeatDC = dataChannel
                            } else {
                                subscribeHeartbeatDC = dataChannel
                            }
                        }
                        "__diagnostics__" -> {
                            if (pcType == PeerConnectionType.PUBLISH) {
                                publishDiagnosticsDC = dataChannel
                            } else {
                                subscribeDiagnosticsDC = dataChannel
                            }
                        }
                    }
                    true
                }
            }
            if (!kept) {
                dataChannel.unregisterObserver()
                dataChannel.close()
                dataChannel.dispose()
            }
        }

        override fun onRenegotiationNeeded() {
            log.debug("Negotiation needed [$pcType]")
        }

        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
            if (pcType != PeerConnectionType.SUBSCRIBE || !isCurrent()) {
                return
            }
            val track = receiver?.track() ?: return
            if (track.kind() != MediaStreamTrack.AUDIO_TRACK_KIND) return

            val stream = streams?.firstOrNull() ?: return
            log.info("Track added on SUBSCRIBE PC: trackId=${track.id()}, streamId=${stream.id}, enabled=${track.enabled()}")

            val metadata = takeSubscribeMetadata(stream.id, track.id())
            deliver("onAddTrack") { onStreamAvailable?.invoke(stream, listOf(MediaType.AUDIO), metadata) }
        }

        /**
         * The caller details the offer being applied carries for a subscribe stream, through
         * [callerDetailsFor] (by stream id, then the offer's own track id for it, then the
         * receiver's). Every key goes, so a second report of the same stream (onAddStream and
         * onAddTrack both fire for a new call) finds none. Both callbacks use this, so a call the
         * gateway moves onto another call's media section (reported only by onAddStream, on a
         * receiver that keeps the old call's track id) still gets its details.
         */
        private fun takeSubscribeMetadata(streamId: String, trackId: String): TrackMetadata? {
            val metadata = callerDetailsFor(streamId, trackId)
            if (metadata != null) {
                log.debug("Passing metadata for stream $streamId")
            }
            return metadata
        }

        /**
         * Runs the SDK's handler for a WebRTC observer callback. Nothing may escape it: an exception
         * that crosses back into WebRTC's native layer aborts the whole app.
         */
        private inline fun deliver(callback: String, block: () -> Unit) {
            try {
                block()
            } catch (e: Throwable) {
                log.error("$callback handler threw: ${e.message}")
            }
        }
    }

    /**
     * Records the track id each stream of subscribe offer [sdpOffer] is sent on, for
     * [callerDetailsFor]. Called for every subscribe offer, the first one included, before
     * setRemoteDescription, because onAddTrack runs while the offer is applied. Each subscribe offer
     * lists every stream the gateway is sending, so it replaces the previous offer's entries: a
     * stream it no longer lists has ended, and the map stays as small as the call.
     */
    private fun recordOfferedTracks(sdpOffer: String) {
        val offered = OfferedStreams.trackIdsByStreamId(sdpOffer)
        offeredTrackIdByStream.keys.retainAll(offered.keys)
        offeredTrackIdByStream.putAll(offered)
    }

    /**
     * A call's caller details (VAPI-4677), found in this order:
     * 1. the offer's `streamMetadata` entry for [streamId] (newer gateways);
     * 2. its `trackMetadata` entry under the track id the offer's own SDP gives for [streamId] (how
     *    every gateway keys them);
     * 3. its `trackMetadata` entry under the receiver's [receiverTrackId], which is the offered one
     *    unless the receiver was reused for a later call.
     * Every key that named this call is removed, so nothing is left behind for a later one.
     */
    private fun callerDetailsFor(streamId: String, receiverTrackId: String): TrackMetadata? {
        val byStream = subscribedStreamMetadata.remove(streamId)
        val offeredTrackId = offeredTrackIdByStream.remove(streamId)
        val byOffer = offeredTrackId?.let { subscribedTrackMetadata.remove(it) }
        val byReceiver = subscribedTrackMetadata.remove(receiverTrackId)
        return byStream ?: byOffer ?: byReceiver
    }

    /**
     * Callbacks run on WebRTC's own thread. The channel's label is read once, here, while the channel
     * is live: a state change WebRTC reports as the channel closes must not call into it (rules 3
     * and 4 at the top of the class).
     */
    private inner class DataChannelObserver(
        private val dataChannel: DataChannel
    ) : DataChannel.Observer {

        private val label: String = dataChannel.label()

        override fun onBufferedAmountChange(previousAmount: Long) {}

        override fun onStateChange() {
            onDataChannelStateChange?.invoke(dataChannel)
            log.debug("Data channel '$label' state changed")
        }

        override fun onMessage(buffer: DataChannel.Buffer?) {
            if (buffer == null) return
            val data = ByteArray(buffer.data.remaining())
            buffer.data.get(data)
            val message = String(data, Charsets.UTF_8)

            if (label == "__heartbeat__" && message == "PING") {
                val pong = DataChannel.Buffer(ByteBuffer.wrap("PONG".toByteArray(Charsets.UTF_8)), false)
                dataChannel.send(pong)
                log.debug("Heartbeat PONG sent")
                onHeartbeat?.invoke()
            }
        }
    }
}

/**
 * Pulls (stream id, mid) for every m-section of a remote description that still carries media to
 * this side. A rejected section (port 0) or one the far end no longer sends on has no stream left.
 */
internal fun parseRemoteStreamRefs(sdp: String): List<SubscribeStreamRef> {
    val refs = mutableListOf<SubscribeStreamRef>()
    val sections = sdp.split(Regex("\r?\n(?=m=)")).drop(1)
    for (section in sections) {
        val lines = section.lines().map { it.trim() }
        val mLine = lines.first()
        if (mLine.split(" ").getOrNull(1) == "0") {
            continue
        }
        if (lines.any { it == "a=inactive" || it == "a=recvonly" }) {
            continue
        }
        val mid = lines.firstOrNull { it.startsWith("a=mid:") }?.removePrefix("a=mid:") ?: continue
        val streamId = lines.firstOrNull { it.startsWith("a=msid:") }
            ?.removePrefix("a=msid:")?.split(" ")?.firstOrNull()
            ?: continue
        if (streamId == "-") {
            continue
        }
        refs.add(SubscribeStreamRef(streamId = streamId, mid = mid))
    }
    return refs
}
