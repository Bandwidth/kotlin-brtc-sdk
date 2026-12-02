package com.bandwidth.rtc.types

/**
 * Opt-in connection resilience options.
 *
 * Defaults keep upstream SDK behavior unchanged ([enabled] = false). When [enabled] is true:
 * - WebRTC applies [continualGathering] and [backupPingIntervalMs] so media migrates across IP
 *   changes, NAT rebinds, and brief fades without requiring signaling.
 * - Active call state and media survive transient ICE `DISCONNECTED`/`FAILED` transitions and
 *   abnormal WebSocket loss (close code `1006`).
 * - Per-peer-connection ICE recovery is bounded by [mediaRecoveryBudgetMs]; if either peer
 *   connection fails to recover within the budget, the SDK runs single-entry terminal teardown
 *   and invokes [com.bandwidth.rtc.BandwidthRTC.onError] once.
 * - OkHttp WebSocket keepalive uses [wsPingIntervalSeconds] (default 15s) to detect half-open
 *   sockets sooner.
 * - [com.bandwidth.rtc.BandwidthRTC.disconnect] releases local media immediately before awaiting
 *   the server's close-frame acknowledgement (up to 2s), reporting delivery via
 *   [com.bandwidth.rtc.BandwidthRTC.lastDisconnectDeliveredLeave].
 */
data class ResilienceOptions(
    /** Master switch enabling opt-in ICE resilience and bounded media recovery. */
    val enabled: Boolean = false,
    /**
     * Configure WebRTC with `ContinualGatheringPolicy.GATHER_CONTINUALLY` when [enabled] is true.
     */
    val continualGathering: Boolean = true,
    /**
     * Configure WebRTC `iceBackupCandidatePairPingInterval` in milliseconds when [enabled] is
     * true (`null` leaves WebRTC's default). Recommended range: 5_000..10_000 ms.
     */
    val backupPingIntervalMs: Int? = DEFAULT_BACKUP_PING_INTERVAL_MS,
    /**
     * Maximum time in milliseconds a peer connection may stay in ICE `DISCONNECTED`/`FAILED`
     * before terminal teardown runs (when [enabled] is true).
     */
    val mediaRecoveryBudgetMs: Long = DEFAULT_MEDIA_RECOVERY_BUDGET_MS,
    /**
     * OkHttp WebSocket ping interval in seconds when [enabled] is true.
     */
    val wsPingIntervalSeconds: Long = DEFAULT_WS_PING_INTERVAL_SECONDS,
) {
    init {
        backupPingIntervalMs?.also {
            require(it > 0) { "backupPingIntervalMs must be positive" }
        }
        require(mediaRecoveryBudgetMs > 0L) { "mediaRecoveryBudgetMs must be positive" }
        require(wsPingIntervalSeconds > 0L) { "wsPingIntervalSeconds must be positive" }
    }

    companion object {
        const val DEFAULT_BACKUP_PING_INTERVAL_MS: Int = 5_000
        const val DEFAULT_MEDIA_RECOVERY_BUDGET_MS: Long = 15_000L
        const val DEFAULT_WS_PING_INTERVAL_SECONDS: Long = 15L
    }
}
