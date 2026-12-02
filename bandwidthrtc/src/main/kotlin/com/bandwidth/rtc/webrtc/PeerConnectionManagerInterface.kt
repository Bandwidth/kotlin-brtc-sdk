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
     */
    fun closePeerConnections()
    suspend fun answerInitialOffer(sdpOffer: String, pcType: PeerConnectionType): String
    fun addLocalTracks(audio: Boolean): MediaStream
    fun republishLocalStream(streamId: String, audio: Boolean): MediaStream
    fun removeLocalTracks(streamId: String)
    suspend fun createPublishOffer(): String
    suspend fun applyPublishAnswer(remoteAnswer: String)
    suspend fun handleSubscribeSdpOffer(
        sdpOffer: String,
        sdpRevision: Long?,
        metadata: Map<String, TrackMetadata>?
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
