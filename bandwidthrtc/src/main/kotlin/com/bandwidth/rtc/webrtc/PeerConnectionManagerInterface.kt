package com.bandwidth.rtc.webrtc

import com.bandwidth.rtc.signaling.rpc.SubscribeStreamRef
import com.bandwidth.rtc.types.CallStatsSnapshot
import com.bandwidth.rtc.types.DtmfSentEvent
import com.bandwidth.rtc.types.MediaType
import com.bandwidth.rtc.types.PeerConnectionType
import com.bandwidth.rtc.types.TrackMetadata
import org.webrtc.MediaStream
import org.webrtc.PeerConnection

interface PeerConnectionManagerInterface {
    var onStreamAvailable: ((MediaStream, List<MediaType>, TrackMetadata?) -> Unit)?
    var onStreamUnavailable: ((String) -> Unit)?
    var onSubscribingIceConnectionStateChange: ((PeerConnection.IceConnectionState) -> Unit)?
    var onPublishingIceConnectionStateChange: ((PeerConnection.IceConnectionState) -> Unit)?

    /** Called for each heartbeat PING the gateway sends on a `__heartbeat__` data channel. */
    var onHeartbeat: (() -> Unit)?
    var onDtmfSent: ((DtmfSentEvent) -> Unit)?

    fun setupPublishingPeerConnection(): PeerConnection
    fun setupSubscribingPeerConnection(): PeerConnection

    suspend fun waitForPublishIceConnected()

    /** Waits until both peer connections are connected, the point at which a recovery is complete. */
    suspend fun waitForIceConnected()

    /**
     * The remote streams the subscribing peer connection currently receives, with the mid of the
     * m-section each arrives on. Read before a recovery so the gateway can rebuild the same streams.
     */
    fun remoteStreamRefs(): List<SubscribeStreamRef>

    /**
     * Closes both peer connections but keeps the factory, the audio device and the captured local
     * tracks, so a recovery can build new peer connections around the same media. [cleanup] is
     * still what ends the session for good.
     *
     * With [retainSubscribing], the subscribing peer connection is retired instead of closed: it
     * stays alive, so its remote tracks keep playing from the application's stream objects until
     * a new subscribing peer connection has delivered their replacements, and every event it raises
     * from then on is ignored. A retired peer connection is closed by [closeRetiredSubscribing] or
     * by [cleanup]. One that is already retired is kept as it is.
     */
    fun closePeerConnections(retainSubscribing: Boolean = false)

    /** Closes and disposes the retired subscribing peer connection, if there is one. */
    fun closeRetiredSubscribing()

    /**
     * An empty, SDK-owned stream under [streamId], made by this manager's media factory: the
     * container the application's remote stream object wraps. Null once the manager is cleaned up.
     */
    fun createStreamContainer(streamId: String): MediaStream?
    suspend fun answerInitialOffer(
        sdpOffer: String,
        pcType: PeerConnectionType,
        metadata: Map<String, TrackMetadata>? = null,
        streamMetadata: Map<String, TrackMetadata>? = null
    ): String
    fun addLocalTracks(audio: Boolean): MediaStream
    fun republishLocalStream(streamId: String, audio: Boolean): MediaStream
    fun removeLocalTracks(streamId: String)
    suspend fun createPublishOffer(): String
    suspend fun applyPublishAnswer(remoteAnswer: String)
    suspend fun handleSubscribeSdpOffer(
        sdpOffer: String,
        sdpRevision: Long?,
        metadata: Map<String, TrackMetadata>?,
        streamMetadata: Map<String, TrackMetadata>? = null
    ): String
    suspend fun handlePublishSdpOffer(sdpOffer: String, sdpRevision: Long?): String

    fun sendDtmf(tone: String, duration: Int = 100, interToneGap: Int = 50)
    fun cleanup()
    fun getCallStats(
        previousInboundBytes: Int,
        previousOutboundBytes: Int,
        previousTimestamp: Double,
        completion: (CallStatsSnapshot) -> Unit
    )
}
