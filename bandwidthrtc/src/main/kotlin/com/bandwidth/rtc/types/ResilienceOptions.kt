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
 * - When [reconnectOnSignalingLoss] is also true, abnormal closures (`1006`), server drains
 *   (`1001`), and signaling ping-RPC timeouts trigger bounded WebSocket reconnection within
 *   [wsReconnectBudgetMs], preserving [com.bandwidth.rtc.media.MixingAudioDevice] and keeping
 *   existing media alive until the replacement signaling session returns fresh SDP offers.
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
     * OkHttp WebSocket ping interval (and signaling ping-RPC interval when
     * [reconnectOnSignalingLoss] is true) in seconds when [enabled] is true.
     */
    val wsPingIntervalSeconds: Long = DEFAULT_WS_PING_INTERVAL_SECONDS,
    /**
     * When [enabled] and this flag are both true, abnormal WebSocket closures (`1006`), server
     * drains (`1001`), and ping-RPC timeouts trigger bounded WebSocket reconnection.
     *
     * Defaults to `false` because gateways that pin an active voice bridge to the original
     * WebSocket connection require server-side re-bridging when the replacement WebSocket becomes
     * eligible.
     */
    val reconnectOnSignalingLoss: Boolean = false,
    /**
     * Maximum time in milliseconds to retry WebSocket reconnection when [reconnectOnSignalingLoss]
     * is true before running terminal teardown.
     */
    val wsReconnectBudgetMs: Long = DEFAULT_WS_RECONNECT_BUDGET_MS,
) {
    init {
        backupPingIntervalMs?.also {
            require(it > 0) { "backupPingIntervalMs must be positive" }
        }
        require(mediaRecoveryBudgetMs > 0L) { "mediaRecoveryBudgetMs must be positive" }
        require(wsPingIntervalSeconds > 0L) { "wsPingIntervalSeconds must be positive" }
        require(wsReconnectBudgetMs > 0L) { "wsReconnectBudgetMs must be positive" }
    }

    companion object {
        const val DEFAULT_BACKUP_PING_INTERVAL_MS: Int = 5_000
        const val DEFAULT_MEDIA_RECOVERY_BUDGET_MS: Long = 15_000L
        const val DEFAULT_WS_PING_INTERVAL_SECONDS: Long = 15L
        const val DEFAULT_WS_RECONNECT_BUDGET_MS: Long = 15_000L
    }
}
