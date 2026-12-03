package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.SetMediaPreferencesResult
import com.bandwidth.rtc.types.*
import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import io.mockk.*
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.webrtc.MediaStream

/**
 * VAPI-4678. handleSdpOffer ignores every gateway offer while hasActiveCall is false, and
 * hangupConnection() clears that one session-wide flag; only connect() and an outbound request set
 * it again. So after the app hangs up a call, the gateway's offer for the next inbound call is
 * dropped and the call is never presented. The flag (VAPI-2966, d8cce80) was meant to drop the late
 * re-offer for the call the app just ended, not every later offer. Red on main until fixed.
 */
class BandwidthRTCInboundAfterHangupTest {
    @Test
    fun `an inbound call offered after hangupConnection is presented`() = runTest {
        val context = mockk<Context>(relaxed = true)
        val sig = mockk<SignalingClientInterface>(relaxed = true)
        val pcm = mockk<PeerConnectionManagerInterface>(relaxed = true)
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val streamAvailable = slot<(MediaStream, List<MediaType>, TrackMetadata?) -> Unit>()
        every { sig.onEvent(any(), any()) } answers { handlers[firstArg()] = secondArg() }
        coEvery { sig.setMediaPreferences(any()) } returns SetMediaPreferencesResult()
        coEvery { sig.hangupConnection(any(), any()) } returns HangupResult(result = "ok")
        every { pcm.onStreamAvailable = capture(streamAvailable) } just Runs
        val brtc = BandwidthRTC(context = context, signaling = sig, peerConnectionManager = pcm, scope = this)
        brtc.callStatsTraceIntervalMs = 0
        val available = mutableListOf<String>()
        brtc.onStreamAvailable = { available.add(it.streamId) }
        val stream2 = mockk<MediaStream>(relaxed = true)
        every { stream2.id } returns "call-2"
        coEvery { pcm.handleSubscribeSdpOffer(any(), any(), any()) } answers {
            streamAvailable.captured(stream2, listOf(MediaType.AUDIO), TrackMetadata(from = "+15550002222"))
            "answer-2"
        }

        brtc.connect(RtcAuthParams(endpointToken = "t"))
        brtc.hangupConnection("call-1", EndpointType.CALL_ID)
        handlers["sdpOffer"]?.invoke("""{"peerType":"subscribe","sdpOffer":"v=0 call 2","sdpRevision":5,"trackMetadata":{"c2":{"from":"+15550002222"}}}""")
        advanceUntilIdle()

        val offered = runCatching { coVerify(exactly = 1) { pcm.handleSubscribeSdpOffer(any(), any(), any()) } }.isSuccess
        println("VAPI-4678 hasActiveCall=${brtc.hasActiveCall} offerAppliedToPeer=$offered available=$available")
        assertEquals(listOf("call-2"), available)
    }
}
