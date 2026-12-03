package com.bandwidth.rtc.webrtc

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
    var onPublishingIceConnectionStateChange: ((PeerConnection.IceConnectionState) -> Unit)?
    var onSubscribingIceConnectionStateChange: ((PeerConnection.IceConnectionState) -> Unit)?
    var onDtmfSent: ((DtmfSentEvent) -> Unit)?

    fun setupPublishingPeerConnection(): PeerConnection
    fun setupSubscribingPeerConnection(): PeerConnection

    /**
     * Tears down and recreates only the publishing and subscribing peer connections while keeping
     * the underlying `PeerConnectionFactory` and `AudioDeviceModule` alive (avoiding mid-call
     * audio mode / Telecom routing disruption during signaling reconnect).
     */
    fun resetPeerConnections()

    suspend fun waitForPublishIceConnected()
    suspend fun answerInitialOffer(sdpOffer: String, pcType: PeerConnectionType): String
    fun addLocalTracks(audio: Boolean): MediaStream
    fun republishLocalStream(streamId: String, audio: Boolean): MediaStream
    fun removeLocalTracks(streamId: String)
    suspend fun createPublishOffer(): String
    suspend fun applyPublishAnswer(localOffer: String, remoteAnswer: String)
    suspend fun handleSubscribeSdpOffer(
        sdpOffer: String,
        sdpRevision: Long?,
        metadata: Map<String, TrackMetadata>?
    ): String
    suspend fun handlePublishSdpOffer(sdpOffer: String, sdpRevision: Long?): String

    fun remoteDescription(pcType: PeerConnectionType): String?
    fun lastIceDisconnectedAtMs(pcType: PeerConnectionType): Long?

    fun sendDtmf(tone: String, duration: Int = 100, interToneGap: Int = 50)
    fun cleanup()
    fun getCallStats(
        previousInboundBytes: Int,
        previousOutboundBytes: Int,
        previousTimestamp: Double,
        completion: (CallStatsSnapshot) -> Unit
    )
}
