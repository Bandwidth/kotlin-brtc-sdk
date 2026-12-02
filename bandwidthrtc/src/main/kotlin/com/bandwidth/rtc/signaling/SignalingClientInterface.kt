package com.bandwidth.rtc.signaling

import com.bandwidth.rtc.signaling.rpc.OfferSdpResult
import com.bandwidth.rtc.signaling.rpc.RecoverSessionParams
import com.bandwidth.rtc.signaling.rpc.RecoverSessionResult
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.EndpointType
import com.bandwidth.rtc.types.HangupResult
import com.bandwidth.rtc.types.OutboundConnectionResult
import com.bandwidth.rtc.types.RtcAuthParams
import com.bandwidth.rtc.types.RtcOptions

interface SignalingClientInterface {
    /**
     * Opens the socket. [recoverAttempt] is non-null on a session recovery connect: it is sent as the
     * `recover` query param, and the first request on that socket must then be [recoverSession].
     */
    suspend fun connect(authParams: RtcAuthParams, options: RtcOptions?, recoverAttempt: Int? = null)

    /** Sends a leave, then closes the socket. Ends the session on the gateway. */
    suspend fun disconnect()

    /**
     * Closes the socket without sending a leave, so the gateway keeps holding the session for a
     * recovery connect. Used for a connection that is lost or a recovery attempt that failed.
     */
    fun closeWithoutLeave()

    suspend fun recoverSession(params: RecoverSessionParams): RecoverSessionResult
    fun onEvent(method: String, handler: (String) -> Unit)
    fun removeEventHandler(method: String)
    suspend fun setMediaPreferences(autoAccept: Boolean = true): SetMediaPreferencesResult
    suspend fun offerSdp(sdpOffer: String, peerType: String): OfferSdpResult
    suspend fun answerSdp(sdpAnswer: String, peerType: String)
    suspend fun requestOutboundConnection(id: String, type: EndpointType): OutboundConnectionResult
    suspend fun hangupConnection(endpoint: String, type: EndpointType): HangupResult
    suspend fun acceptStream()
    suspend fun declineStream()
}
