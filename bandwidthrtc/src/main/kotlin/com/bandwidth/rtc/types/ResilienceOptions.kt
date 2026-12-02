package com.bandwidth.rtc.types

/**
 * Opt-in connection resilience and Stage 1 probe options.
 *
 * Every option defaults to off/null so default [RtcOptions] keeps upstream behavior unchanged.
 */
data class ResilienceOptions(
    /** Probe-only: write full SDP and candidate lines directly to logcat (never DiagnosticsBatcher). */
    val logFullSdp: Boolean = false,
    /** Keep media and active call state alive on abnormal signaling loss (close code 1006). */
    val keepMediaOnSignalingLoss: Boolean = false,
    /** Configure WebRTC with ContinualGatheringPolicy.GATHER_CONTINUALLY. */
    val continualGathering: Boolean = false,
    /** Configure WebRTC iceBackupCandidatePairPingInterval in ms (null = WebRTC default). */
    val backupPingIntervalMs: Int? = null,
    /** Preserve hasActiveCall across subscribe ICE DISCONNECTED and FAILED so restart offers are answered. */
    val keepActiveCallOnIceDisconnect: Boolean = false,
)
