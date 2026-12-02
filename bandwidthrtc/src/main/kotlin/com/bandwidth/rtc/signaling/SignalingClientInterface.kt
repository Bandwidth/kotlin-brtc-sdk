package com.bandwidth.rtc.signaling

import com.bandwidth.rtc.signaling.rpc.OfferSdpResult
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.EndpointType
import com.bandwidth.rtc.types.HangupResult
import com.bandwidth.rtc.types.OutboundConnectionResult
import com.bandwidth.rtc.types.RtcAuthParams
import com.bandwidth.rtc.types.RtcOptions
import kotlinx.coroutines.Deferred

interface SignalingClientInterface {
    suspend fun connect(authParams: RtcAuthParams, options: RtcOptions?)
    suspend fun disconnect()

    /**
     * Sends `"leave"`, flushes buffered diagnostics, and initiates WebSocket close `1000` without
     * waiting for the server's close-frame acknowledgement. Returns a [Deferred] that completes
     * with `true` on `onClosed(1000)` and `false` on any other close code or failure, or `null` if
     * `"leave"` could not be sent.
     */
    suspend fun beginDisconnect(): Deferred<Boolean>?

    fun abort(emitCloseCode: Int? = null)
    suspend fun pingRpc(timeoutMs: Long = 5_000L)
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
