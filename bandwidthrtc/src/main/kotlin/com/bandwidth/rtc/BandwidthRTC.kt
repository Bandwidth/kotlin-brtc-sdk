package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.media.MixingAudioDevice
import com.bandwidth.rtc.network.AndroidNetworkMonitor
import com.bandwidth.rtc.network.NetworkMonitorInterface
import com.bandwidth.rtc.signaling.DiagnosticsBatcher
import com.bandwidth.rtc.signaling.SignalingClient
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.SDPOfferNotification
import com.bandwidth.rtc.types.*
import com.bandwidth.rtc.util.LogLevel
import com.bandwidth.rtc.util.Logger
import com.bandwidth.rtc.util.extractIceUfrag
import com.bandwidth.rtc.util.parseEndpointTokenTiming
import com.bandwidth.rtc.webrtc.PeerConnectionManager
import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.webrtc.PeerConnection
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume
import kotlin.random.Random

private const val RECONNECT_INITIAL_DELAY_MS = 1_000L
private const val RECONNECT_MAX_DELAY_MS = 30_000L
private const val RECONNECT_JITTER_MS = 500L
private const val RECONNECT_MAX_ATTEMPTS = 8

// How often the call stats snapshot is written to the debug log while connected.
private const val CALL_STATS_TRACE_INTERVAL_MS = 5 * 60 * 1_000L

/**
 * How often the call stats snapshot is written to the debug log while a call stream is active. It
 * runs independently of the 5-minute trace, so both may log at the same moment.
 */
private const val IN_CALL_STATS_TRACE_INTERVAL_MS = 10_000L

// A stats read that has not completed by now is reported and dropped. The peer connection can be
// disposed with a read in flight, in which case its callback never fires.
private const val CALL_STATS_READ_TIMEOUT_MS = 2_000L

// The only close code the gateway sends to mean "come back on this session". Every other code -
// including ones this SDK doesn't recognize yet - means retrying cannot succeed.
private const val RETRYABLE_CLOSE_CODE = 1001
private const val CLOSE_CODE_ABNORMAL = 1006

// How long disconnect() waits for the server's close-1000 acknowledgement under resilience after
// local media has already been released.
private const val LEAVE_ACK_TIMEOUT_MS = 2_000L

// Fast exponential backoff for resilient WebSocket reconnect within ResilienceOptions.wsReconnectBudgetMs.
private const val RESILIENT_RECONNECT_INITIAL_DELAY_MS = 500L
private const val RESILIENT_RECONNECT_MAX_DELAY_MS = 4_000L
private const val RESILIENT_RECONNECT_JITTER_MS = 250L
private const val NETWORK_PROBE_TIMEOUT_MS = 2_000L

/**
 * Main entry point for the Bandwidth BRTC SDK.
 *
 * Usage:
 * ```kotlin
 * val brtc = BandwidthRTC(context)
 * brtc.onStreamAvailable = { stream -> /* Handle remote audio streams */ }
 * brtc.connect(RtcAuthParams(endpointToken = jwt))
 * val localStream = brtc.publish(audio = true)
 * ```
 */
class BandwidthRTC(
    private val context: Context,
    logLevel: LogLevel = LogLevel.WARN
) {

    /** Called when a new remote stream becomes available. */
    var onStreamAvailable: ((RtcStream) -> Unit)? = null

    /** Called when a remote stream is removed. */
    var onStreamUnavailable: ((String) -> Unit)? = null

    /** Called when the BRTC platform signals readiness. */
    var onReady: ((ReadyMetadata) -> Unit)? = null

    /** Called when the remote side disconnects (subscribe ICE disconnected/failed). */
    var onRemoteDisconnected: (() -> Unit)? = null

    /** Called with Float32 audio samples for visualization after each mic capture chunk. */
    var onLocalAudioLevel: ((FloatArray) -> Unit)? = null

    /** Called with Float32 audio samples for visualization after each remote audio playout chunk. */
    var onRemoteAudioLevel: ((FloatArray) -> Unit)? = null

    /** Called once per DTMF tone queued for local playback on a published stream (see `sendDtmf`). */
    var onDtmfSent: ((DtmfSentEvent) -> Unit)? = null

    /**
     * Called when the session fails in a way the SDK cannot recover from on its own - reconnect
     * attempts exhausted, a handshake rejection that will not resolve on retry, or a failure to
     * republish local media after reconnecting. The session is not usable until [connect] succeeds
     * again, so applications should surface this rather than keep showing a connected state.
     */
    var onError: ((Throwable) -> Unit)? = null

    /**
     * Called when the SDK begins reconnecting the signaling WebSocket under
     * `RtcOptions.resilience.enabled == true` and `reconnectOnSignalingLoss == true`.
     */
    var onReconnecting: (() -> Unit)? = null

    /**
     * Called after a resilient signaling WebSocket reconnect completes (fresh SDP offers answered
     * and any previously published streams re-attached and renegotiated).
     */
    var onReconnected: (() -> Unit)? = null

    /**
     * Identifies this SDK instance to the gateway. Generated once and sent on every connect(),
     * including reconnects (which build a fresh SignalingClient), matching the JS SDK.
     */
    private val uniqueId: String = UUID.randomUUID().toString()

    internal var signaling: SignalingClientInterface? = null
    internal var peerConnectionManager: PeerConnectionManagerInterface? = null
    private var injectedSignaling: SignalingClientInterface? = null
    private var injectedPeerConnectionManager: PeerConnectionManagerInterface? = null
    internal var signalingFactory: (() -> SignalingClientInterface)? = null
    internal var mediaFactory: ((RtcOptions?) -> PeerConnectionManagerInterface)? = null
    internal var networkMonitorFactory: (() -> NetworkMonitorInterface)? = null
    internal var resilientReconnectInitialDelayMs: Long = RESILIENT_RECONNECT_INITIAL_DELAY_MS
    internal var resilientReconnectMaxDelayMs: Long = RESILIENT_RECONNECT_MAX_DELAY_MS
    internal var resilientReconnectJitterMs: Long = RESILIENT_RECONNECT_JITTER_MS
    internal var networkProbeTimeoutMs: Long = NETWORK_PROBE_TIMEOUT_MS
    private var options: RtcOptions? = null
    private var authParams: RtcAuthParams? = null

    /** Streams published through this instance, retained so they can be re-published after a reconnect. */
    private val publishRecords = CopyOnWriteArrayList<PublishRecord>()

    // Serializes publish()'s attach+negotiate, unpublish()'s track removal+renegotiation,
    // republishStreams()'s renegotiation, and a gateway-initiated publish SDP offer (ICE restart)
    // so none of them can interleave and negotiate over a half-mutated set of transceivers.
    private val publishMutex = Mutex()

    // Serializes gateway subscribe SDP offers (and probe rebuilds), matching Bandwidth's JS SDK.
    private val subscribeMutex = Mutex()

    @Volatile
    private var userInitiatedDisconnect = false
    private var reconnectJob: Job? = null
    private var callStatsTraceJob: Job? = null

    // Overridable so tests need not wait five minutes. Zero or less turns the trace off: under a
    // virtual-time test scheduler a periodic job never lets advanceUntilIdle() finish.
    internal var callStatsTraceIntervalMs: Long = CALL_STATS_TRACE_INTERVAL_MS

    // Previous traced snapshot; lets each trace carry bitrates computed over the trace interval.
    @Volatile
    private var lastTracedCallStats: CallStatsSnapshot? = null

    // Guards the in-call trace state below: stream callbacks arrive on WebRTC threads while
    // teardown runs on the app's thread or the websocket's.
    private val inCallTraceLock = Any()

    // Stream ids of the active calls; the in-call trace runs while this is non-empty.
    private val activeCallStreamIds = HashSet<String>()
    private var inCallStatsTraceJob: Job? = null

    // Overridable so tests need not wait ten seconds. Zero or less turns the trace off.
    internal var inCallStatsTraceIntervalMs: Long = IN_CALL_STATS_TRACE_INTERVAL_MS

    // Own baseline, separate from lastTracedCallStats, so each trace's bitrates span its own interval.
    private var lastInCallTracedStats: CallStatsSnapshot? = null

    // Snapshot read just before the latest subscribe re-offer was applied. The gateway ends a call
    // with a re-offer that removes its track, so by the time the call's stream is reported gone the
    // inbound stats are too. Logged as the final snapshot when the call ends.
    private var preOfferInCallStats: CallStatsSnapshot? = null

    // Collects SDK logs for the gateway. Shared by every signaling client this instance creates, so
    // logs written while a reconnect is pending are not lost with the dead client.
    private val diagnosticsBatcher = DiagnosticsBatcher()

    @Volatile
    private var micEnabled = true
    @Volatile
    private var speakerphoneEnabled = false

    // Guards releaseMedia()'s read-then-null of peerConnectionManager/mixingDevice: it can be
    // called from the app's own calling thread (disconnect(), a failed connect()/reconnect
    // attempt) and, independently, from whatever thread delivers the "close" websocket event -
    // without this, both could observe the same non-null instance and dispose it twice, which is
    // a JNI use-after-free rather than a merely-redundant no-op.
    private val mediaLock = Any()

    // The RtcStream a stream is republished as after a reconnect wraps a brand new MediaStream,
    // so its .streamId (a live call through to the native object) is only valid on the session
    // that created it. Capturing the id up front means republishStreams() and unpublish() never
    // have to make that call against a stream whose owning PeerConnectionManager (and therefore
    // whose native factory) may have already been disposed by an earlier reconnect's cleanup.
    private class PublishRecord(val id: String, val audio: Boolean, val alias: String?, @Volatile var stream: RtcStream)

    /** Custom audio device - owns mic capture and remote audio playout. */
    var mixingDevice: MixingAudioDevice? = null
        internal set

    @Volatile
    var isConnected: Boolean = false
        private set

    /** True while an outbound or inbound call is active. Guards against processing stale SDP offers after hangup. */
    @Volatile
    var hasActiveCall: Boolean = false
        internal set

    /**
     * True if the most recent [disconnect] under `RtcOptions.resilience.enabled == true` sent
     * `"leave"` and received the server's WebSocket close-1000 acknowledgement within the timeout.
     * Always false when resilience is disabled, when `"leave"` could not be sent (for example
     * after a suppressed abnormal close `1006`), or when the close handshake failed or timed out.
     */
    @Volatile
    var lastDisconnectDeliveredLeave: Boolean = false
        private set

    // Set once media is wired for an established session and cleared in releaseMedia(). Checked by
    // connect() instead of peerConnectionManager != null so the internal test constructor's
    // pre-injected mock is not torn down on the first connect().
    @Volatile
    private var hasLiveMedia: Boolean = false

    // Guards session epoch, single-entry terminal teardown, and bounded per-PC media recovery.
    private val sessionStateLock = Any()
    private var sessionEpoch: Long = 0L
    private var terminalTeardownClaimedEpoch: Long = -1L
    private var publishIceDeadlineMs: Long? = null
    private var subscribeIceDeadlineMs: Long? = null
    private var scheduledMediaDeadlineMs: Long? = null
    private var mediaRecoveryJob: Job? = null
    private var networkMonitor: NetworkMonitorInterface? = null
    private var networkProbeJob: Job? = null
    private var reconnectWakeSignal: CompletableDeferred<Unit>? = null

    /** Overridable monotonic clock seam for deterministic virtual-time unit tests. */
    internal var monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L }

    private val isResilienceEnabled: Boolean
        get() = options?.resilience?.enabled == true

    private val isSignalingReconnectEnabled: Boolean
        get() = isResilienceEnabled && options?.resilience?.reconnectOnSignalingLoss == true

    private val json = Json { ignoreUnknownKeys = true }
    // SupervisorJob so one child coroutine throwing (an application callback, a reconnect
    // attempt) cannot cancel every other coroutine running on this scope - without it, an
    // app-supplied onError/onReady/onStreamAvailable that throws would silently kill event
    // handling for the rest of the instance's lifetime. The handler is a last-resort net for
    // whatever isn't already caught closer to its source.
    private var scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
            Logger.error("Uncaught exception on BandwidthRTC scope: ${e.message}")
        }
    )

    init {
        Logger.level = logLevel
    }

    @Suppress("unused")
    internal constructor(
        context: Context,
        logLevel: LogLevel = LogLevel.WARN,
        signaling: SignalingClientInterface?,
        peerConnectionManager: PeerConnectionManagerInterface?,
        scope: CoroutineScope? = null
    ) : this(context, logLevel) {
        this.signaling = signaling
        this.peerConnectionManager = peerConnectionManager
        this.injectedSignaling = signaling
        this.injectedPeerConnectionManager = peerConnectionManager
        scope?.let { this.scope = it }
    }

    /** Connect to the BRTC platform using a JWT endpoint token. */
    suspend fun connect(authParams: RtcAuthParams, options: RtcOptions? = null) {
        Logger.info("BandwidthRTC connect() called")
        if (isConnected) throw BandwidthRTCError.AlreadyConnected()

        // A prior session's reconnect loop may still be retrying in the background - stop and
        // wait for it before starting a fresh session, or its establishSession() could finish
        // after this one and stomp the signaling/peerConnectionManager fields with a session
        // this call never asked for. Its retained streams belong to that dead session too.
        reconnectJob?.cancelAndJoin()
        reconnectJob = null
        publishRecords.clear()

        // cancelAndJoin() cannot preempt establishSession()'s non-cancellable RPCs, so the
        // reconnect attempt may have run to completion - using the old authParams - while this
        // call was waiting for it. That session was never asked for by this call and may not
        // even use the credentials the caller just passed in, so tear it down rather than
        // walking into a live session that isn't the one being requested.
        // Also tear down media kept alive after a suppressed 1006 in resilience mode so a fresh
        // connect() never reuses the old peer connections or MixingAudioDevice.
        if (isConnected || hasLiveMedia) {
            Logger.info("connect() found a prior live session or media - tearing it down")
            cleanupSession(waitForLeaveAck = false)
        } else {
            stopNetworkMonitor()
        }

        val epoch = synchronized(sessionStateLock) {
            sessionEpoch++
            clearMediaRecoveryLocked()
            sessionEpoch
        }

        this.authParams = authParams
        this.options = options
        userInitiatedDisconnect = false

        val tokenTiming = parseEndpointTokenTiming(authParams.endpointToken)
        if (tokenTiming != null) {
            Logger.info(
                "Endpoint token timing: iat=${tokenTiming.iatSeconds}, exp=${tokenTiming.expSeconds}, " +
                    "ttl=${tokenTiming.ttlSeconds}s, remaining=${tokenTiming.remainingSeconds}s"
            )
        } else {
            Logger.debug("Endpoint token is not a JWT with iat/exp claims")
        }

        diagnosticsBatcher.start()
        try {
            establishSession()
            if (isSignalingReconnectEnabled) {
                startNetworkMonitor(epoch)
            }
        } catch (e: Exception) {
            // A partial failure here would otherwise leave `signaling` (and its open
            // WebSocket/ping loop) behind: isConnected stays false, so every retry
            // reuses that dead client, which immediately throws AlreadyConnected.
            Logger.error("connect() failed, tearing down partial session: ${e.message}")
            cleanupSession()
            throw e
        }
    }

    /**
     * Builds a full session (signaling, peer connections, initial SDP) from the stored auth
     * params. Used by both [connect] and the reconnect loop, which is why failure here does not
     * itself tear down the session - [connect] does that around its own call, but a reconnect
     * attempt failing is expected and handled by retrying with backoff instead.
     */
    private suspend fun establishSession(isReconnectAttempt: Boolean = false) {
        val authParams = this.authParams ?: throw BandwidthRTCError.NotConnected()
        val options = this.options
        val epoch = synchronized(sessionStateLock) { sessionEpoch }

        val sig: SignalingClientInterface = signaling
            ?: injectedSignaling?.also { signaling = it }
            ?: createSignalingClient().also { signaling = it }

        registerEventHandlers(sig, epoch)

        Logger.info("Connecting signaling...")
        sig.connect(authParams = authParams, options = options)

        if (isReconnectAttempt) {
            // The peer connections are rebuilt below and the old call streams never fire
            // onStreamUnavailable, so end their trace while the old connections can still be read
            endInCallStatsTrace("reconnect")
        }

        val existingPCMgr = peerConnectionManager ?: injectedPeerConnectionManager?.also { peerConnectionManager = it }
        val pcMgr: PeerConnectionManagerInterface = existingPCMgr ?: createMedia(options)

        wireMediaCallbacks(pcMgr, epoch)
        hasLiveMedia = true

        Logger.info("Sending setMediaPreferences...")
        val autoAccept = options?.autoAccept ?: true
        val mediaResult = sig.setMediaPreferences(autoAccept = autoAccept)
        Logger.debug("setMediaPreferences result: endpoint=${mediaResult.endpointId}, hasPublishOffer=${mediaResult.publishSdpOffer != null}, hasSubscribeOffer=${mediaResult.subscribeSdpOffer != null}")

        mediaResult.publishSdpOffer?.sdpOffer?.let { publishOffer ->
            Logger.debug("Answering initial publish SDP offer...")
            val publishAnswer = pcMgr.answerInitialOffer(sdpOffer = publishOffer, pcType = PeerConnectionType.PUBLISH)
            sig.answerSdp(sdpAnswer = publishAnswer, peerType = "publish")
            Logger.debug("Initial publish SDP answer sent")
        }

        mediaResult.subscribeSdpOffer?.sdpOffer?.let { subscribeOffer ->
            Logger.debug("Answering initial subscribe SDP offer...")
            val subscribeAnswer = pcMgr.answerInitialOffer(sdpOffer = subscribeOffer, pcType = PeerConnectionType.SUBSCRIBE)
            sig.answerSdp(sdpAnswer = subscribeAnswer, peerType = "subscribe")
            Logger.debug("Initial subscribe SDP answer sent")
        }

        isConnected = true
        hasActiveCall = true
        Logger.info("Connected to BRTC (endpoint=${mediaResult.endpointId ?: "unknown"})")

        if (userInitiatedDisconnect) {
            // disconnect() was called while this attempt (running inside the reconnect job it
            // is joining) was already underway. isConnected/hasActiveCall are already true above
            // and cleanupSession() is about to flip them back once the join returns - but there
            // is no reason to tell the application it is "ready" for a session that is already
            // on its way out.
            Logger.info("Suppressing onReady - disconnect() was called while this session was being established")
            return
        }

        startCallStatsTrace()

        val readyMetadata = ReadyMetadata(
            endpointId = mediaResult.endpointId,
            deviceId = mediaResult.deviceId
        )
        if (isReconnectAttempt) {
            // Dispatched onto scope rather than invoked inline: this establishSession() call is
            // running inside reconnectJob's own coroutine, so invoking onReady inline runs the
            // application's handler there too. An application that reacts to onReady by
            // (synchronously, via a blocking bridge) calling disconnect() or connect() would
            // then have that call's cancelAndJoin() try to join the very job it's running
            // inside of - a self-join deadlock. Launching it as its own coroutine means
            // reconnectJob can still complete independently of whatever the callback does.
            scope.launch { safeCallback("onReady") { onReady?.invoke(readyMetadata) } }
        } else {
            // The direct connect() path has no such risk - reconnectJob is a separate job from
            // whatever coroutine is calling connect(), so joining it from within onReady here
            // can't be a self-join. Keep this path synchronous: an application awaiting
            // connect() may reasonably expect onReady to have already fired by the time it
            // returns, and that guarantee should only be given up where it's actually needed.
            safeCallback("onReady") { onReady?.invoke(readyMetadata) }
        }
    }

    /** Disconnect from the BRTC platform. */
    suspend fun disconnect() {
        Logger.info("BandwidthRTC disconnect() called")
        lastDisconnectDeliveredLeave = false
        userInitiatedDisconnect = true
        val waitForAck = isResilienceEnabled
        synchronized(sessionStateLock) {
            sessionEpoch++
            clearMediaRecoveryLocked()
        }
        // cancel() alone only marks the job cancelled - establishSession()'s RPCs suspend on
        // plain suspendCoroutine, which isn't cancellable, so a reconnect already in flight
        // would otherwise keep running and could finish (setting isConnected = true again)
        // after this function returns. Joining waits for it to actually finish - whether that
        // means it unwinds via the cancellation or completes and hands back a live session -
        // so cleanupSession() below is always the last word.
        reconnectJob?.cancelAndJoin()
        reconnectJob = null
        publishRecords.clear()
        cleanupSession(waitForLeaveAck = waitForAck)
        Logger.info("Disconnected from BRTC")
    }

    private suspend fun cleanupSession(waitForLeaveAck: Boolean = false) {
        Logger.info("Cleaning up session...")
        synchronized(sessionStateLock) {
            clearMediaRecoveryLocked()
        }
        stopNetworkMonitor()

        if (waitForLeaveAck) {
            hasActiveCall = false
            isConnected = false
            endCallStatsTraces("session cleanup")

            val sig = signaling
            signaling = null
            val leaveAck = sig?.beginDisconnect()
            diagnosticsBatcher.stop()

            // Release mic and audio mode immediately before awaiting the server close-frame ack.
            releaseMedia()

            if (sig != null && leaveAck != null) {
                val acked = withTimeoutOrNull(LEAVE_ACK_TIMEOUT_MS) { leaveAck.await() }
                if (acked == null) {
                    Logger.warn("Timed out waiting ${LEAVE_ACK_TIMEOUT_MS}ms for close-frame ack; cancelling socket")
                    runCatching { sig.abort(emitCloseCode = null) }
                    lastDisconnectDeliveredLeave = false
                } else {
                    lastDisconnectDeliveredLeave = acked
                }
            }
            return
        }

        endCallStatsTraces("session cleanup")

        // 1. Disconnect signaling first to stop incoming SDP offers during teardown. It sends the
        // final diagnostics batch before closing the socket.
        signaling?.disconnect()
        signaling = null
        diagnosticsBatcher.stop()

        // 2. Clean up peer connections and the audio device they use
        releaseMedia()

        isConnected = false
        hasActiveCall = false
    }

    private fun startCallStatsTrace() {
        // Each session starts a fresh trace: no job or baseline carries over from an earlier one
        stopCallStatsTrace()
        val intervalMs = callStatsTraceIntervalMs
        if (intervalMs <= 0) return
        callStatsTraceJob = scope.launch {
            while (isActive) {
                delay(intervalMs)
                val snapshot = traceCallStats("Call stats", peerConnectionManager, lastTracedCallStats)
                // The trace ended while the read was in flight: the result belongs to an earlier session
                if (snapshot != null && isActive) {
                    lastTracedCallStats = snapshot
                }
            }
        }
    }

    private fun stopCallStatsTrace() {
        callStatsTraceJob?.cancel()
        callStatsTraceJob = null
        lastTracedCallStats = null
    }

    /** Ends both traces. Call it before the media is released, see [endCallStatsTrace]. */
    private fun endCallStatsTraces(reason: String) {
        endCallStatsTrace(reason)
        endInCallStatsTrace(reason)
    }

    private fun onCallStreamAvailable(streamId: String) {
        synchronized(inCallTraceLock) {
            val wasIdle = activeCallStreamIds.isEmpty()
            activeCallStreamIds.add(streamId)
            if (wasIdle) {
                startInCallStatsTrace()
            }
        }
    }

    private fun onCallStreamUnavailable(streamId: String) {
        synchronized(inCallTraceLock) {
            if (activeCallStreamIds.remove(streamId) && activeCallStreamIds.isEmpty()) {
                endInCallStatsTrace("call ended", useStashedStats = true)
            }
        }
    }

    // Only called on the idle to in-call transition, so no job or baseline is left to reset
    private fun startInCallStatsTrace() {
        val intervalMs = inCallStatsTraceIntervalMs
        if (intervalMs <= 0) {
            return
        }
        synchronized(inCallTraceLock) {
            inCallStatsTraceJob = scope.launch {
                while (isActive) {
                    delay(intervalMs)
                    val snapshot = traceCallStats("In-call stats", peerConnectionManager, lastInCallTracedStats)
                    // Checked under the lock so a trace that ended while the read was in flight
                    // cannot leave its result behind as the next call's baseline
                    synchronized(inCallTraceLock) {
                        if (snapshot != null && isActive) {
                            lastInCallTracedStats = snapshot
                        }
                    }
                }
            }
        }
    }

    /**
     * Same contract as [endCallStatsTrace], for the in-call trace. Also forgets the active call
     * streams, so it must run before the peer connections that carried them are replaced. With
     * [useStashedStats], logs the snapshot taken before the last subscribe re-offer instead of a
     * fresh read, falling back to the read when there is none.
     */
    private fun endInCallStatsTrace(reason: String, useStashedStats: Boolean = false) {
        synchronized(inCallTraceLock) {
            activeCallStreamIds.clear()
            val stashed = if (useStashedStats) preOfferInCallStats else null
            preOfferInCallStats = null
            val job = inCallStatsTraceJob ?: return
            val baseline = lastInCallTracedStats
            val pcManager = peerConnectionManager
            job.cancel()
            inCallStatsTraceJob = null
            lastInCallTracedStats = null
            if (stashed != null) {
                Logger.debug("Final in-call stats ($reason): $stashed")
                return
            }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                traceCallStats("Final in-call stats ($reason)", pcManager, baseline)
            }
        }
    }

    /**
     * Called before a subscribe re-offer is applied. While the in-call trace runs, reads a snapshot
     * and keeps it only if it completed, so a failed read never replaces an earlier good one.
     */
    private suspend fun stashInCallStatsBeforeOffer(pcManager: PeerConnectionManagerInterface) {
        val job: Job
        val baseline: CallStatsSnapshot?
        synchronized(inCallTraceLock) {
            job = inCallStatsTraceJob ?: return
            baseline = lastInCallTracedStats
        }
        val snapshot = traceCallStats("Pre-offer in-call stats", pcManager, baseline) ?: return
        // Dropped if the trace ended or restarted while the read was in flight
        synchronized(inCallTraceLock) {
            if (inCallStatsTraceJob === job) {
                preOfferInCallStats = snapshot
            }
        }
    }

    /**
     * Logs one last snapshot and stops the trace. No-op when no trace is running, so every path that
     * ends a session can call it. Call it before the media is released: the read is registered
     * here, and its result is logged when it arrives.
     */
    private fun endCallStatsTrace(reason: String) {
        if (callStatsTraceJob == null) return
        val baseline = lastTracedCallStats
        val pcManager = peerConnectionManager
        stopCallStatsTrace()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            traceCallStats("Final call stats ($reason)", pcManager, baseline)
        }
    }

    /**
     * Reads and logs one snapshot. Returns it only when the read completed, so a failed or timed-out
     * read is reported rather than logged as zeros and never becomes a bitrate baseline.
     */
    private suspend fun traceCallStats(
        label: String,
        pcManager: PeerConnectionManagerInterface?,
        baseline: CallStatsSnapshot?,
    ): CallStatsSnapshot? {
        // Reads the manager directly: the public getCallStats() also fires onRemoteAudioLevel.
        if (pcManager == null) {
            Logger.debug("$label skipped: no peer connection manager")
            return null
        }
        val snapshot = try {
            withTimeoutOrNull(CALL_STATS_READ_TIMEOUT_MS) {
                suspendCancellableCoroutine<CallStatsSnapshot> { continuation ->
                    pcManager.getCallStats(
                        previousInboundBytes = baseline?.bytesReceived ?: 0,
                        previousOutboundBytes = baseline?.bytesSent ?: 0,
                        previousTimestamp = baseline?.timestamp ?: 0.0,
                    ) { if (continuation.isActive) continuation.resume(it) }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.warn("$label failed: ${e.message}")
            return null
        }
        if (snapshot == null) {
            Logger.warn("$label timed out after ${CALL_STATS_READ_TIMEOUT_MS}ms")
            return null
        }
        Logger.debug("$label: $snapshot")
        return snapshot
    }

    /**
     * Invokes an application-supplied callback without letting it take the SDK down with it.
     * Several of these run directly on a native audio callback thread rather than one of
     * [scope]'s coroutines, so a throwing handler is not just a cancelled coroutine away from
     * being caught elsewhere - it would otherwise propagate into WebRTC/OS code that isn't
     * expecting it.
     */
    private inline fun safeCallback(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Logger.error("$name threw: ${e.message}")
        }
    }

    /**
     * Releases the media resources of a session that is over. Peer connections go first because they
     * may still reference the audio device while closing.
     */
    private fun releaseMedia() {
        // Capture-and-null happens under the lock so two concurrent callers (the "close" event
        // firing on a websocket callback thread while the app calls disconnect() on its own)
        // can never both observe the same non-null instance - only one of them gets it, so
        // cleanup()/release() below run at most once per instance.
        val pcMgrToRelease: PeerConnectionManagerInterface?
        val mixingToRelease: MixingAudioDevice?
        synchronized(mediaLock) {
            hasLiveMedia = false
            pcMgrToRelease = peerConnectionManager
            peerConnectionManager = null
            mixingToRelease = mixingDevice
            mixingDevice = null
        }
        pcMgrToRelease?.cleanup()
        mixingToRelease?.release()
    }

    /** Publish local audio. Adds local tracks, then creates a client-initiated offer sent via offerSdp. */
    suspend fun publish(audio: Boolean = true, alias: String? = null): RtcStream {
        Logger.info("BandwidthRTC publish() called audio=$audio alias=$alias")
        val pcManager = peerConnectionManager
        val signalingClient = signaling
        if (!isConnected || pcManager == null || signalingClient == null) {
            throw BandwidthRTCError.NotConnected()
        }

        Logger.debug("Waiting for publish PC ICE to connect...")
        pcManager.waitForPublishIceConnected()
        Logger.debug("Publish PC ICE connected — proceeding with publish")

        // Attach the new track and renegotiate atomically: an unpublish() or a gateway-initiated
        // ICE restart racing in between would otherwise mutate transceivers mid-offer or
        // renegotiate before this stream's track is even attached.
        val stream = publishMutex.withLock {
            val mediaStream = pcManager.addLocalTracks(audio = audio)
            val streamId = mediaStream.id
            try {
                val localOffer = pcManager.createPublishOffer()
                Logger.debug("Created publish offer with local tracks")

                val result = signalingClient.offerSdp(sdpOffer = localOffer, peerType = "publish")
                Logger.debug("Server answered publish offer")

                pcManager.applyPublishAnswer(localOffer = localOffer, remoteAnswer = result.sdpAnswer)
                Logger.debug("Publish SDP exchange complete")

                val mediaTypes = mutableListOf<MediaType>()
                if (audio) mediaTypes.add(MediaType.AUDIO)

                RtcStream(mediaStream = mediaStream, mediaTypes = mediaTypes, alias = alias)
            } catch (e: Throwable) {
                runCatching { pcManager.removeLocalTracks(streamId) }
                throw e
            }
        }

        publishRecords.add(PublishRecord(id = stream.streamId, audio = audio, alias = alias, stream = stream))
        Logger.info("Published stream ${stream.streamId}")
        return stream
    }

    /** Unpublish a previously published stream. */
    suspend fun unpublish(stream: RtcStream) {
        Logger.info("BandwidthRTC unpublish() called: ${stream.streamId}")
        val pcManager = peerConnectionManager
        val signalingClient = signaling
        if (!isConnected || pcManager == null || signalingClient == null) {
            // Session already torn down (disconnect(), or a fatal close beat this call here) -
            // every native track is already disposed, so just drop the bookkeeping rather than
            // throwing for a call whose intent is already satisfied.
            publishRecords.removeIf { it.id == stream.streamId }
            Logger.info("unpublish() called after disconnect; dropped local record for ${stream.streamId}")
            return
        }

        if (!publishRecords.removeIf { it.id == stream.streamId }) {
            // Unknown id: nothing to remove, so renegotiating would be a no-op.
            Logger.warn("unpublish: stream ${stream.streamId} is not currently published")
            return
        }

        // Stop local tracks first, under the mutex, so unpublish takes effect locally even if
        // renegotiation below fails, and so a concurrent publish()/republishStreams() can't
        // negotiate over a half-mutated set of transceivers.
        publishMutex.withLock {
            pcManager.removeLocalTracks(streamId = stream.streamId)
        }

        try {
            // Waited on outside the mutex: the gateway rejects offers until the publish peer is
            // connected, and this wait can take up to 10s - holding the mutex here would block
            // publish() and a gateway-initiated ICE restart offer (handlePublishSdpOffer) for
            // that long.
            pcManager.waitForPublishIceConnected()
            publishMutex.withLock {
                val localOffer = pcManager.createPublishOffer()
                val result = signalingClient.offerSdp(sdpOffer = localOffer, peerType = "publish")
                pcManager.applyPublishAnswer(localOffer = localOffer, remoteAnswer = result.sdpAnswer)
            }
        } catch (e: Exception) {
            throw BandwidthRTCError.PublishFailed(
                "Stream ${stream.streamId} was unpublished locally, but renegotiation with the gateway failed: ${e.message}"
            )
        }

        Logger.info("Unpublished stream ${stream.streamId}")
    }

    /** Enable or disable the microphone for all published streams. */
    fun setMicEnabled(enabled: Boolean) {
        Logger.info("BandwidthRTC setMicEnabled($enabled)")
        // Retained so a reconnect, which builds a brand new audio device, can be put back the
        // way the caller left it - see establishSession().
        micEnabled = enabled
        // Muting at the audio device rather than on the track is load-bearing, not stylistic:
        // see MixingAudioDevice.setMicrophoneMute.
        mixingDevice?.setMicrophoneMute(!enabled)
    }

    /** Route audio to the speakerphone or earpiece. */
    fun setSpeakerphoneOn(enabled: Boolean) {
        Logger.info("BandwidthRTC setSpeakerphoneOn($enabled)")
        // Retained so a reconnect's brand new MixingAudioDevice (which always starts on the
        // earpiece) can be put back where the caller left it.
        speakerphoneEnabled = enabled
        mixingDevice?.setSpeakerphoneOn(enabled)
    }

    /** Send DTMF tones. */
    fun sendDtmf(tone: String, duration: Int = 100, interToneGap: Int = 50) {
        Logger.info("BandwidthRTC sendDtmf($tone, duration=$duration, interToneGap=$interToneGap)")
        peerConnectionManager?.sendDtmf(tone, duration, interToneGap)
    }

    /** Get a snapshot of current call statistics. */
    fun getCallStats(
        previousSnapshot: CallStatsSnapshot?,
        completion: (CallStatsSnapshot) -> Unit
    ) {
        val pcManager = peerConnectionManager
        if (pcManager == null) {
            completion(CallStatsSnapshot())
            return
        }

        pcManager.getCallStats(
            previousInboundBytes = previousSnapshot?.bytesReceived ?: 0,
            previousOutboundBytes = previousSnapshot?.bytesSent ?: 0,
            previousTimestamp = previousSnapshot?.timestamp ?: 0.0,
        ) { snapshot ->
            val level = snapshot.audioLevel.toFloat()
            val samples = FloatArray(9600) { level }
            safeCallback("onRemoteAudioLevel") { onRemoteAudioLevel?.invoke(samples) }
            completion(snapshot)
        }
    }

    /** Request an outbound connection to a phone number, endpoint, or call ID. */
    suspend fun requestOutboundConnection(id: String, type: EndpointType): OutboundConnectionResult {
        Logger.info("BandwidthRTC requestOutboundConnection($id, $type)")
        val sig = signaling
        if (sig == null || !isConnected) throw BandwidthRTCError.NotConnected()
        hasActiveCall = true
        return sig.requestOutboundConnection(id = id, type = type)
    }

    /** Hang up a connection. */
    suspend fun hangupConnection(endpoint: String, type: EndpointType): HangupResult {
        Logger.info("hangupConnection called (endpoint=$endpoint, type=$type)")
        val sig = signaling
        if (sig == null || !isConnected) throw BandwidthRTCError.NotConnected()
        val result = sig.hangupConnection(endpoint = endpoint, type = type)
        Logger.info("hangupConnection succeeded (result=${result.result}) — clearing active call")
        hasActiveCall = false
        return result
    }

    /** Accept an inbound call that was parked (not auto-accepted). */
    suspend fun acceptStream() {
        Logger.info("BandwidthRTC acceptStream() called")
        val sig = signaling
        if (sig == null || !isConnected) throw BandwidthRTCError.NotConnected()
        sig.acceptStream()
    }

    /** Decline an inbound call that was parked (not auto-accepted). */
    suspend fun declineStream() {
        Logger.info("BandwidthRTC declineStream() called")
        val sig = signaling
        if (sig == null || !isConnected) throw BandwidthRTCError.NotConnected()
        sig.declineStream()
    }

    private fun createSignalingClient(): SignalingClientInterface =
        signalingFactory?.invoke()
            ?: SignalingClient(diagnostics = diagnosticsBatcher, uniqueId = uniqueId)

    private fun createMedia(options: RtcOptions?): PeerConnectionManagerInterface {
        mediaFactory?.also { factory ->
            val created = factory(options)
            this.peerConnectionManager = created
            return created
        }

        Logger.info("Initializing mixing device...")
        val mixing = MixingAudioDevice(context, options?.audioProcessing ?: AudioProcessingOptions())
        mixing.onLocalAudioLevel = { samples -> safeCallback("onLocalAudioLevel") { onLocalAudioLevel?.invoke(samples) } }
        mixing.onRemoteAudioLevel = { samples -> safeCallback("onRemoteAudioLevel") { onRemoteAudioLevel?.invoke(samples) } }
        // A fresh MixingAudioDevice starts on the earpiece and unmuted, so reapply whatever
        // the caller last chose rather than silently reverting both. Mute especially: a
        // reconnect that came back hot would be a privacy problem, and one that came back
        // muted the wrong way (by disabling the track) would stop the RTP the platform
        // needs to see before it considers the endpoint callable again.
        mixing.setSpeakerphoneOn(speakerphoneEnabled)
        mixing.setMicrophoneMute(!micEnabled)
        this.mixingDevice = mixing

        Logger.info("Initializing peer connection manager...")
        val newPCMgr = PeerConnectionManager(context, options, mixing.audioDeviceModule)
        this.peerConnectionManager = newPCMgr
        newPCMgr.setupPublishingPeerConnection()
        newPCMgr.setupSubscribingPeerConnection()
        return newPCMgr
    }

    private fun wireMediaCallbacks(pcMgr: PeerConnectionManagerInterface, epoch: Long) {
        pcMgr.onStreamAvailable = { stream, mediaTypes, metadata ->
            val rtcStream = RtcStream(
                mediaStream = stream,
                mediaTypes = mediaTypes,
                from = metadata?.from,
                fromType = metadata?.fromType,
                autoAccepted = metadata?.autoAccepted,
                tags = metadata?.tags
            )
            Logger.info("onStreamAvailable: ${rtcStream.streamId}")
            onCallStreamAvailable(rtcStream.streamId)
            safeCallback("onStreamAvailable") { onStreamAvailable?.invoke(rtcStream) }
        }
        pcMgr.onStreamUnavailable = { streamId ->
            Logger.info("onStreamUnavailable: $streamId")
            onCallStreamUnavailable(streamId)
            safeCallback("onStreamUnavailable") { onStreamUnavailable?.invoke(streamId) }
        }
        pcMgr.onDtmfSent = { event -> safeCallback("onDtmfSent") { onDtmfSent?.invoke(event) } }
        pcMgr.onPublishingIceConnectionStateChange = { state ->
            Logger.info("Publish ICE state changed: $state")
            if (isResilienceEnabled) {
                handleResilientIceStateChange(PeerConnectionType.PUBLISH, state, epoch)
            }
        }
        pcMgr.onSubscribingIceConnectionStateChange = { state ->
            Logger.info("Subscribe ICE state changed: $state")
            if (isResilienceEnabled) {
                handleResilientIceStateChange(PeerConnectionType.SUBSCRIBE, state, epoch)
            } else if (state == PeerConnection.IceConnectionState.DISCONNECTED ||
                state == PeerConnection.IceConnectionState.FAILED
            ) {
                Logger.info("Subscribe ICE disconnected/failed — remote side likely hung up, clearing active call")
                hasActiveCall = false
                safeCallback("onRemoteDisconnected") { onRemoteDisconnected?.invoke() }
            }
        }
    }

    /**
     * Bounded per-PC ICE recovery when [ResilienceOptions.enabled] is true:
     * - Ignores `CLOSED` (produced synchronously by our own `PeerConnection.close()`).
     * - Preserves `hasActiveCall` and suppresses immediate `onRemoteDisconnected` on
     *   `DISCONNECTED`/`FAILED`, arming a per-PC deadline once (not restarted across
     *   `DISCONNECTED`/`FAILED`/`CHECKING` transitions).
     * - Clears only that PC's deadline on `CONNECTED`/`COMPLETED`, so one recovered PC cannot mask
     *   one-way audio on the other.
     * - Runs single-entry terminal teardown when either PC's deadline expires.
     */
    private fun handleResilientIceStateChange(
        pcType: PeerConnectionType,
        state: PeerConnection.IceConnectionState,
        epoch: Long,
    ) {
        if (state == PeerConnection.IceConnectionState.CLOSED) {
            Logger.debug("Ignoring ICE CLOSED on $pcType PC in resilience mode")
            return
        }

        val budgetMs = options?.resilience?.mediaRecoveryBudgetMs
            ?: ResilienceOptions.DEFAULT_MEDIA_RECOVERY_BUDGET_MS

        synchronized(sessionStateLock) {
            if (epoch != sessionEpoch || userInitiatedDisconnect || terminalTeardownClaimedEpoch == epoch) {
                return
            }

            when (state) {
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED -> {
                    val hadDeadline = if (pcType == PeerConnectionType.PUBLISH) {
                        (publishIceDeadlineMs != null).also { publishIceDeadlineMs = null }
                    } else {
                        (subscribeIceDeadlineMs != null).also { subscribeIceDeadlineMs = null }
                    }
                    if (hadDeadline) {
                        Logger.info("ICE recovered on $pcType PC ($state)")
                        rescheduleMediaRecoveryLocked(epoch)
                    }
                }

                PeerConnection.IceConnectionState.DISCONNECTED,
                PeerConnection.IceConnectionState.FAILED -> {
                    val existing = if (pcType == PeerConnectionType.PUBLISH) {
                        publishIceDeadlineMs
                    } else {
                        subscribeIceDeadlineMs
                    }
                    if (existing == null) {
                        val deadline = monotonicClockMs() + budgetMs
                        if (pcType == PeerConnectionType.PUBLISH) {
                            publishIceDeadlineMs = deadline
                        } else {
                            subscribeIceDeadlineMs = deadline
                        }
                        Logger.warn("ICE $state on $pcType PC — armed ${budgetMs}ms recovery deadline")
                        rescheduleMediaRecoveryLocked(epoch)
                    } else {
                        Logger.info("ICE $state on $pcType PC — keeping existing recovery deadline")
                    }
                }

                else -> Unit
            }
        }
    }

    /** Must be called holding [sessionStateLock]. */
    private fun clearMediaRecoveryLocked() {
        publishIceDeadlineMs = null
        subscribeIceDeadlineMs = null
        scheduledMediaDeadlineMs = null
        mediaRecoveryJob?.cancel()
        mediaRecoveryJob = null
    }

    /** Must be called holding [sessionStateLock]. */
    private fun rescheduleMediaRecoveryLocked(epoch: Long) {
        val nextDeadline = listOfNotNull(publishIceDeadlineMs, subscribeIceDeadlineMs).minOrNull()
        if (nextDeadline == null || epoch != sessionEpoch || userInitiatedDisconnect || terminalTeardownClaimedEpoch == epoch) {
            scheduledMediaDeadlineMs = null
            mediaRecoveryJob?.cancel()
            mediaRecoveryJob = null
            return
        }
        if (nextDeadline == scheduledMediaDeadlineMs && mediaRecoveryJob?.isActive == true) {
            return
        }
        mediaRecoveryJob?.cancel()
        scheduledMediaDeadlineMs = nextDeadline
        val delayMs = (nextDeadline - monotonicClockMs()).coerceAtLeast(0L)
        mediaRecoveryJob = scope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            val budgetMs = options?.resilience?.mediaRecoveryBudgetMs
                ?: ResilienceOptions.DEFAULT_MEDIA_RECOVERY_BUDGET_MS
            val expiredPc: PeerConnectionType?
            synchronized(sessionStateLock) {
                if (epoch != sessionEpoch || userInitiatedDisconnect || terminalTeardownClaimedEpoch == epoch) {
                    return@launch
                }
                val now = monotonicClockMs()
                expiredPc = when {
                    publishIceDeadlineMs != null && now >= publishIceDeadlineMs!! -> PeerConnectionType.PUBLISH
                    subscribeIceDeadlineMs != null && now >= subscribeIceDeadlineMs!! -> PeerConnectionType.SUBSCRIBE
                    else -> null
                }
                if (expiredPc == null) {
                    // Timer woke up slightly early or the earliest deadline was cleared; reschedule if needed.
                    scheduledMediaDeadlineMs = null
                    rescheduleMediaRecoveryLocked(epoch)
                    return@launch
                }
            }
            Logger.error("Media recovery budget (${budgetMs}ms) expired on $expiredPc PC — running terminal teardown")
            triggerTerminalTeardown(
                epoch = epoch,
                reason = "media recovery expired ($expiredPc)",
                error = BandwidthRTCError.ConnectionFailed(
                    "ICE media recovery timed out on $expiredPc after ${budgetMs}ms"
                ),
                deadSignaling = null,
            )
        }
    }

    /**
     * Single-entry terminal teardown for an unrecoverable failure in resilience mode.
     * Atomically claims teardown for [epoch] so racing close events and media deadlines cannot
     * release resources or fire [onError] more than once, and is a no-op after [disconnect].
     */
    private fun triggerTerminalTeardown(
        epoch: Long,
        reason: String,
        error: Throwable,
        deadSignaling: SignalingClientInterface? = null,
    ) {
        val jobToCancel: Job?
        val reconnectToCancel: Job?
        val claimed = synchronized(sessionStateLock) {
            if (epoch != sessionEpoch || userInitiatedDisconnect || terminalTeardownClaimedEpoch == epoch) {
                jobToCancel = null
                reconnectToCancel = null
                false
            } else {
                terminalTeardownClaimedEpoch = epoch
                publishIceDeadlineMs = null
                subscribeIceDeadlineMs = null
                scheduledMediaDeadlineMs = null
                jobToCancel = mediaRecoveryJob
                mediaRecoveryJob = null
                reconnectToCancel = reconnectJob
                reconnectJob = null
                reconnectWakeSignal = null
                true
            }
        }
        if (!claimed) {
            Logger.debug("Ignoring duplicate or stale terminal teardown ($reason, epoch=$epoch)")
            return
        }

        stopNetworkMonitor()
        val wasConnected = isConnected
        isConnected = false
        hasActiveCall = false

        // Register stats reads before signaling closes (disconnect flushes diagnostics) and before
        // releaseMedia() disposes the peer connections.
        endCallStatsTraces(reason)

        val sig = signaling ?: deadSignaling
        signaling = null

        // Launched on scope rather than running inside jobToCancel/reconnectToCancel so cancelling
        // them cannot interrupt teardown.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (sig != null) {
                if (deadSignaling == null && wasConnected) {
                    runCatching { sig.disconnect() }
                } else {
                    runCatching { sig.abort(emitCloseCode = null) }
                }
            }
            releaseMedia()
            diagnosticsBatcher.stop()
            if (!userInitiatedDisconnect) {
                scope.launch {
                    safeCallback("onError") { onError?.invoke(error) }
                }
            }
        }

        jobToCancel?.cancel()
        reconnectToCancel?.cancel()
    }

    private enum class ReconnectAttemptResult { SUCCEEDED, SESSION_STALE }

    private fun startNetworkMonitor(epoch: Long) {
        stopNetworkMonitor()
        if (!isSignalingReconnectEnabled) return
        val monitor = networkMonitorFactory?.invoke() ?: AndroidNetworkMonitor(context)
        val registered = synchronized(sessionStateLock) {
            if (epoch != sessionEpoch || userInitiatedDisconnect || terminalTeardownClaimedEpoch == epoch) {
                false
            } else {
                networkMonitor = monitor
                true
            }
        }
        if (!registered) return
        monitor.start(
            onNetworkAvailable = { wakeResilientReconnect() },
            onNetworkChanged = {
                wakeResilientReconnect()
                probeSignalingOnNetworkChange(epoch)
            },
        )
    }

    private fun stopNetworkMonitor() {
        val monitor: NetworkMonitorInterface?
        val probe: Job?
        val wake: CompletableDeferred<Unit>?
        synchronized(sessionStateLock) {
            monitor = networkMonitor
            networkMonitor = null
            probe = networkProbeJob
            networkProbeJob = null
            wake = reconnectWakeSignal
            reconnectWakeSignal = null
        }
        probe?.cancel()
        wake?.cancel()
        monitor?.stop()
    }

    private fun wakeResilientReconnect() {
        val wake = synchronized(sessionStateLock) { reconnectWakeSignal }
        wake?.complete(Unit)
    }

    private fun probeSignalingOnNetworkChange(epoch: Long) {
        val sig = signaling ?: return
        if (!isConnected) return
        synchronized(sessionStateLock) {
            if (epoch != sessionEpoch || userInitiatedDisconnect || terminalTeardownClaimedEpoch == epoch) {
                return
            }
            if (networkProbeJob?.isActive == true) {
                return
            }
            networkProbeJob = scope.launch {
                try {
                    Logger.info("Default network changed — probing signaling liveness with ping RPC")
                    sig.pingRpc(timeoutMs = networkProbeTimeoutMs)
                    Logger.debug("Signaling ping probe succeeded after network change")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val shouldAbort = synchronized(sessionStateLock) {
                        epoch == sessionEpoch && !userInitiatedDisconnect && terminalTeardownClaimedEpoch != epoch
                    } && signaling === sig && isConnected
                    if (shouldAbort) {
                        Logger.warn("Signaling ping probe failed after network change (${e.message}) — aborting stale WebSocket")
                        sig.abort(emitCloseCode = CLOSE_CODE_ABNORMAL)
                    }
                }
            }
        }
    }

    private fun startResilientReconnect(epoch: Long) {
        val shouldStart = synchronized(sessionStateLock) {
            if (epoch != sessionEpoch || userInitiatedDisconnect || terminalTeardownClaimedEpoch == epoch) {
                false
            } else if (reconnectJob?.isActive == true) {
                false
            } else {
                reconnectJob = scope.launch {
                    runResilientReconnectLoop(epoch)
                }
                true
            }
        }
        if (shouldStart) {
            scope.launch { safeCallback("onReconnecting") { onReconnecting?.invoke() } }
        }
    }

    private fun isEpochActive(epoch: Long): Boolean = synchronized(sessionStateLock) {
        epoch == sessionEpoch && !userInitiatedDisconnect && terminalTeardownClaimedEpoch != epoch
    }

    private suspend fun waitForReconnectDelayOrNetwork(waitMs: Long) {
        if (waitMs <= 0L) return
        val wake = CompletableDeferred<Unit>()
        synchronized(sessionStateLock) {
            reconnectWakeSignal = wake
        }
        try {
            withTimeoutOrNull(waitMs) { wake.await() }
        } finally {
            synchronized(sessionStateLock) {
                if (reconnectWakeSignal === wake) reconnectWakeSignal = null
            }
        }
    }

    private suspend fun runResilientReconnectLoop(epoch: Long) {
        val auth = authParams ?: return
        val opts = options
        val budgetMs = opts?.resilience?.wsReconnectBudgetMs ?: ResilienceOptions.DEFAULT_WS_RECONNECT_BUDGET_MS
        val deadlineMs = monotonicClockMs() + budgetMs
        var delayMs = resilientReconnectInitialDelayMs
        var attempt = 0
        var lastError: Throwable? = null

        while (true) {
            if (!isEpochActive(epoch)) return

            if (attempt > 0) {
                val remainingMs = deadlineMs - monotonicClockMs()
                if (remainingMs <= 0L) break
                val jitter = if (resilientReconnectJitterMs > 0L) {
                    Random.nextLong(resilientReconnectJitterMs)
                } else {
                    0L
                }
                val waitMs = minOf(delayMs + jitter, remainingMs)
                waitForReconnectDelayOrNetwork(waitMs)
                delayMs = minOf(delayMs * 2, resilientReconnectMaxDelayMs)

                if (!isEpochActive(epoch)) return
                if (monotonicClockMs() >= deadlineMs) break
            }

            attempt++
            val attemptRemainingMs = (deadlineMs - monotonicClockMs()).coerceAtLeast(1L)
            Logger.info("Resilient reconnect attempt #$attempt (remainingBudgetMs=$attemptRemainingMs)")

            val candidateSig = createSignalingClient()
            var committed = false
            var succeeded = false
            try {
                val outcome = withTimeoutOrNull(attemptRemainingMs) {
                    attemptResilientReconnect(
                        epoch = epoch,
                        candidateSig = candidateSig,
                        auth = auth,
                        opts = opts,
                        attempt = attempt,
                        onCommitted = { committed = true },
                    )
                }
                when (outcome) {
                    ReconnectAttemptResult.SUCCEEDED -> {
                        succeeded = true
                        return
                    }
                    ReconnectAttemptResult.SESSION_STALE -> {
                        return
                    }
                    null -> {
                        lastError = BandwidthRTCError.ConnectionFailed(
                            "WebSocket reconnect timed out after ${budgetMs}ms"
                        )
                        Logger.error("Resilient reconnect attempt #$attempt timed out at budget limit")
                        break
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Logger.error("Resilient reconnect attempt #$attempt failed: ${e.message}")
                if (isFatalResilientHandshakeError(e)) {
                    Logger.error("Aborting resilient reconnect - fatal handshake error will not resolve on retry")
                    break
                }
            } finally {
                if (!succeeded) {
                    if (committed && signaling === candidateSig) {
                        signaling = null
                        isConnected = false
                    }
                    runCatching { candidateSig.abort(emitCloseCode = null) }
                }
            }
        }

        if (!isEpochActive(epoch)) return

        val error = lastError ?: BandwidthRTCError.ConnectionFailed(
            "WebSocket reconnect timed out after ${budgetMs}ms"
        )
        Logger.error("Resilient reconnect exhausted (${error.message}) — running terminal teardown")
        triggerTerminalTeardown(
            epoch = epoch,
            reason = "reconnect exhausted",
            error = error,
            deadSignaling = null,
        )
    }

    private suspend fun attemptResilientReconnect(
        epoch: Long,
        candidateSig: SignalingClientInterface,
        auth: RtcAuthParams,
        opts: RtcOptions?,
        attempt: Int,
        onCommitted: () -> Unit,
    ): ReconnectAttemptResult {
        // Keep existing media (PC1 + MixingAudioDevice) untouched until WS2 connects and returns offers.
        candidateSig.connect(authParams = auth, options = opts)
        val autoAccept = opts?.autoAccept ?: true
        val mediaResult = candidateSig.setMediaPreferences(autoAccept = autoAccept)

        if (!isEpochActive(epoch)) {
            return ReconnectAttemptResult.SESSION_STALE
        }

        registerEventHandlers(candidateSig, epoch)
        signaling = candidateSig
        onCommitted()

        endInCallStatsTrace("reconnect")

        // Reset only the peer connections on the existing manager so MixingAudioDevice and
        // Android Telecom audio routing stay intact across the reconnect.
        val existingPcMgr = peerConnectionManager
            ?: injectedPeerConnectionManager?.also { peerConnectionManager = it }
        val pcMgr = if (existingPcMgr != null) {
            existingPcMgr.resetPeerConnections()
            // Discard any recovery deadlines armed by the now-disposed peer connections so a
            // stale PC1 timer cannot tear down the freshly negotiated PC2 pair.
            synchronized(sessionStateLock) { clearMediaRecoveryLocked() }
            existingPcMgr
        } else {
            createMedia(opts)
        }

        wireMediaCallbacks(pcMgr, epoch)
        hasLiveMedia = true

        mediaResult.publishSdpOffer?.sdpOffer?.also { publishOffer ->
            val publishAnswer = pcMgr.answerInitialOffer(sdpOffer = publishOffer, pcType = PeerConnectionType.PUBLISH)
            candidateSig.answerSdp(sdpAnswer = publishAnswer, peerType = "publish")
        }

        mediaResult.subscribeSdpOffer?.sdpOffer?.also { subscribeOffer ->
            val subscribeAnswer = pcMgr.answerInitialOffer(sdpOffer = subscribeOffer, pcType = PeerConnectionType.SUBSCRIBE)
            candidateSig.answerSdp(sdpAnswer = subscribeAnswer, peerType = "subscribe")
        }

        isConnected = true
        hasActiveCall = true

        republishStreams()

        if (!isEpochActive(epoch)) {
            Logger.info("Suppressing onReconnected/onReady - session ended during reconnect")
            return ReconnectAttemptResult.SESSION_STALE
        }

        startCallStatsTrace()
        Logger.info("Resilient reconnect succeeded on attempt #$attempt (endpoint=${mediaResult.endpointId ?: "unknown"})")
        val readyMetadata = ReadyMetadata(
            endpointId = mediaResult.endpointId,
            deviceId = mediaResult.deviceId,
        )
        scope.launch { safeCallback("onReconnected") { onReconnected?.invoke() } }
        scope.launch { safeCallback("onReady") { onReady?.invoke(readyMetadata) } }
        return ReconnectAttemptResult.SUCCEEDED
    }

    /**
     * Fatal handshake errors under resilient reconnect: 403 (invalid/deleted endpoint) cannot
     * recover on retry. Transient 409 conflicts are retried within the reconnect time budget.
     */
    private fun isFatalResilientHandshakeError(e: Throwable): Boolean = when (e) {
        is BandwidthRTCError.InvalidToken -> true
        is BandwidthRTCError.RpcError -> e.code == 403
        else -> false
    }

    /** Set the SDK log level. */
    fun setLogLevel(level: LogLevel) {
        Logger.level = level
    }

    private fun registerEventHandlers(signaling: SignalingClientInterface, epoch: Long) {
        val ownerSig = signaling
        signaling.onEvent("sdpOffer") { data ->
            if (this.signaling !== ownerSig) {
                Logger.info("Ignoring sdpOffer from a replaced signaling client")
                return@onEvent
            }
            Logger.info("Signaling event: sdpOffer")
            scope.launch {
                handleSdpOffer(data, ownerSig)
            }
        }

        signaling.onEvent("ready") { data ->
            if (this.signaling !== ownerSig) {
                Logger.info("Ignoring ready from a replaced signaling client")
                return@onEvent
            }
            Logger.info("Signaling event: ready")
            val metadata: ReadyMetadata = if (data.isEmpty()) {
                ReadyMetadata()
            } else {
                try {
                    json.decodeFromString(ReadyMetadata.serializer(), data)
                } catch (e: Exception) {
                    ReadyMetadata()
                }
            }
            Logger.debug("Ready event: endpoint=${metadata.endpointId}")
            safeCallback("onReady") { onReady?.invoke(metadata) }
        }

        signaling.onEvent("established") {
            Logger.info("Signaling event: established")
        }

        val deadSignaling = signaling
        signaling.onEvent("close") { data ->
            // A late close from a client we have already replaced must not tear down the new session.
            if (this.signaling !== deadSignaling) {
                Logger.info("Ignoring close from a replaced signaling client")
                return@onEvent
            }

            val closeCode = data.toIntOrNull()
            Logger.info("Signaling event: close (code=$closeCode, at=${System.currentTimeMillis()}ms)")
            if (isResilienceEnabled) {
                if (isSignalingReconnectEnabled && (closeCode == CLOSE_CODE_ABNORMAL || closeCode == RETRYABLE_CLOSE_CODE)) {
                    Logger.warn("WebSocket closed with $closeCode - starting resilient reconnect while keeping media alive")
                    isConnected = false
                    this.signaling = null
                    runCatching { deadSignaling.abort(emitCloseCode = null) }
                    startResilientReconnect(epoch)
                    return@onEvent
                }
                if (closeCode == CLOSE_CODE_ABNORMAL) {
                    Logger.warn("WebSocket closed with 1006 - keeping media alive (resilience mode)")
                    isConnected = false
                    this.signaling = null
                    return@onEvent
                }
                // Non-retryable close code (or 1001 when reconnectOnSignalingLoss is disabled):
                // run single-entry terminal teardown rather than upstream's silent media-dropping loop.
                Logger.error("WebSocket closed with code $closeCode in resilience mode - running terminal teardown")
                triggerTerminalTeardown(
                    epoch = epoch,
                    reason = "socket closed ($closeCode)",
                    error = BandwidthRTCError.ConnectionFailed("WebSocket closed with code $closeCode"),
                    deadSignaling = deadSignaling,
                )
                return@onEvent
            }

            Logger.warn("WebSocket closed")
            isConnected = false
            hasActiveCall = false

            // The peer connections belong to the session that just died. Release them here or they
            // dangle for the lifetime of the instance and pile up across reconnects.
            endCallStatsTraces("socket closed")
            releaseMedia()
            this.signaling = null

            if (closeCode == RETRYABLE_CLOSE_CODE) {
                if (reconnectJob?.isActive != true) reconnectJob = scope.launch {
                    runCatching { deadSignaling.disconnect() }
                    scheduleReconnect()
                }
            } else {
                // Every other code - 1000 (endpoint gone), 4409 (superseded by a newer connection
                // from this same device), 1011 (internal gateway error), an abnormal closure with
                // no close frame at all, or any other/unknown code - means retrying this session
                // cannot succeed. Tear down for good instead of quietly retrying forever.
                Logger.error("Non-retryable close code $closeCode - not reconnecting")
                diagnosticsBatcher.stop()
                reconnectJob?.cancel()
                reconnectJob = null
                scope.launch { runCatching { deadSignaling.disconnect() } }
                if (!userInitiatedDisconnect) {
                    scope.launch {
                        safeCallback("onError") {
                            onError?.invoke(BandwidthRTCError.ConnectionFailed("WebSocket closed with non-retryable code $closeCode"))
                        }
                    }
                }
            }
        }
    }

    /**
     * Reconnects with bounded exponential backoff after a server-initiated close.
     *
     * Nothing is attempted after an application-initiated [disconnect], and retrying stops early on
     * a handshake rejection that would just recur.
     */
    private suspend fun scheduleReconnect() {
        if (userInitiatedDisconnect) {
            Logger.info("Not reconnecting - disconnect was application initiated")
            return
        }
        if (authParams == null) return
        if (isConnected) return

        var delayMs = RECONNECT_INITIAL_DELAY_MS
        var lastError: Throwable? = null

        for (attempt in 1..RECONNECT_MAX_ATTEMPTS) {
            delay(delayMs + Random.nextLong(RECONNECT_JITTER_MS))
            if (userInitiatedDisconnect || isConnected) return

            Logger.info("Reconnect attempt $attempt/$RECONNECT_MAX_ATTEMPTS")
            try {
                establishSession(isReconnectAttempt = true)
                republishStreams()
                Logger.info("Reconnected successfully")
                return
            } catch (e: kotlinx.coroutines.CancellationException) {
                // A cancellable suspension point inside this attempt (e.g. the ICE-connect wait)
                // observed disconnect()'s cancelAndJoin(). Unwind immediately instead of logging
                // this as a failed attempt and looping back to a delay() that would just throw
                // the same way - discardSession() still needs to run so the half-built attempt
                // doesn't leak.
                discardSession()
                throw e
            } catch (e: Exception) {
                lastError = e
                Logger.error("Reconnect attempt $attempt failed: ${e.message}")
                discardSession()
                if (isFatalHandshakeError(e)) {
                    Logger.error("Aborting reconnect - handshake error will not resolve on retry")
                    break
                }
            }
            delayMs = minOf(delayMs * 2, RECONNECT_MAX_DELAY_MS)
        }

        Logger.error("Reconnect gave up - session is dead")
        diagnosticsBatcher.stop()

        if (userInitiatedDisconnect) {
            // Cancellation can only be observed at a cancellable suspension point, and there
            // isn't one between the last attempt's catch block and here on the final iteration
            // of the loop - so disconnect() can have been called and be waiting on
            // cancelAndJoin() for this exact coroutine to finish, and still see the loop run to
            // a normal, uncancelled exhaustion. The application already knows it's disconnected;
            // it doesn't need to also be told the session it just tore down gave up retrying.
            Logger.info("Suppressing onError - disconnect() was called while reconnect was finishing up")
            return
        }

        // Launched rather than invoked inline for the same reason as onReady above: this runs
        // inside reconnectJob's own coroutine, and "give up, session is dead" is exactly the
        // notification an application is most likely to react to by calling disconnect().
        scope.launch { safeCallback("onError") { onError?.invoke(lastError ?: BandwidthRTCError.WebSocketDisconnected()) } }
    }

    /** Handshake failures that recur on every attempt, so retrying only delays the error. */
    private fun isFatalHandshakeError(e: Throwable): Boolean = when (e) {
        is BandwidthRTCError.InvalidToken -> true
        is BandwidthRTCError.RpcError -> e.code == 403 || e.code == 409
        else -> false
    }

    /** Tears down a half-built session so the next reconnect attempt starts from nothing. */
    private suspend fun discardSession() {
        // The old call streams die with the peer connections released below
        endInCallStatsTrace("reconnect")
        runCatching { signaling?.disconnect() }
        signaling = null
        releaseMedia()
        isConnected = false
        hasActiveCall = false
    }

    /**
     * Re-attaches every retained published stream to the new publishing peer connection, then
     * renegotiates once for all of them. Without this the platform never sees RTP from us again and
     * the endpoint stays ineligible for calls. A first connect retains nothing, so this is a no-op.
     */
    private suspend fun republishStreams() {
        if (publishRecords.isEmpty()) return

        val pcManager = peerConnectionManager ?: throw BandwidthRTCError.PublishFailed("No peer connection manager")
        val signalingClient = signaling ?: throw BandwidthRTCError.NotConnected()

        Logger.info("Republishing ${publishRecords.size} stream(s)")
        pcManager.waitForPublishIceConnected()

        for (record in publishRecords) {
            // unpublish() can race a reconnect and remove a record while this loop is running -
            // skip it instead of re-attaching a stream the caller already asked to stop.
            if (!publishRecords.contains(record)) {
                continue
            }
            val mediaStream = pcManager.republishLocalStream(streamId = record.id, audio = record.audio)
            record.stream = RtcStream(
                mediaStream = mediaStream,
                mediaTypes = record.stream.mediaTypes,
                alias = record.alias
            )
        }

        // Mute is not reapplied here: it lives on the audio device, which establishSession()
        // already restored before this runs.

        // A single renegotiation covers every republished stream, under the same mutex as
        // publish()/unpublish() so it can't interleave with either.
        publishMutex.withLock {
            val localOffer = pcManager.createPublishOffer()
            val result = signalingClient.offerSdp(sdpOffer = localOffer, peerType = "publish")
            pcManager.applyPublishAnswer(localOffer = localOffer, remoteAnswer = result.sdpAnswer)
        }
        Logger.info("Republish complete")
    }

    /**
     * Routes a gateway "sdpOffer" notification by peerType: "publish" is a gateway-initiated ICE
     * restart on the publishing connection; anything else (including a missing peerType, for
     * older gateways) is the existing subscribe renegotiation.
     */
    private suspend fun handleSdpOffer(data: String, sourceSig: SignalingClientInterface) {
        Logger.debug("SDP offer received (${data.length} chars)")

        val notification = try {
            json.decodeFromString(SDPOfferNotification.serializer(), data)
        } catch (e: Exception) {
            // Do not log e.message: kotlinx.serialization embeds raw JSON input in decode errors.
            Logger.error("Failed to decode SDPOfferNotification (length=${data.length}, error=${e.javaClass.simpleName})")
            return
        }

        val pcType = if (notification.peerType == "publish") {
            PeerConnectionType.PUBLISH
        } else {
            PeerConnectionType.SUBSCRIBE
        }
        val currentUfrag = extractIceUfrag(peerConnectionManager?.remoteDescription(pcType))
        val incomingUfrag = extractIceUfrag(notification.sdpOffer)
        val ufragChanged = if (currentUfrag != null && incomingUfrag != null) {
            (currentUfrag != incomingUfrag).toString()
        } else {
            "unknown"
        }
        val msSinceIceDisconnected = peerConnectionManager?.lastIceDisconnectedAtMs(pcType)
            ?.let { System.currentTimeMillis() - it }
        val willDrop = !hasActiveCall
        Logger.info(
            "Gateway sdpOffer: peerType=$pcType, revision=${notification.sdpRevision}, " +
                "ufragChanged=$ufragChanged, msSinceIceDisconnected=$msSinceIceDisconnected, dropped=$willDrop"
        )

        if (willDrop) {
            Logger.info("Ignoring SDP offer — no active call (post-hangup)")
            return
        }

        if (notification.peerType == "publish") {
            handlePublishSdpOffer(notification, sourceSig)
        } else {
            handleSubscribeSdpOffer(notification, sourceSig)
        }
    }

    private suspend fun handleSubscribeSdpOffer(
        notification: SDPOfferNotification,
        sourceSig: SignalingClientInterface,
    ) {
        try {
            subscribeMutex.withLock {
                if (this.signaling !== sourceSig) {
                    Logger.info("Ignoring subscribe SDP offer from replaced signaling client")
                    return
                }
                val pcManager = peerConnectionManager
                val sig = signaling
                if (pcManager == null || sig == null) {
                    Logger.error("Subscribe SDP offer received but pcManager or signaling is null")
                    return
                }

                Logger.debug("Subscribe SDP offer: revision=${notification.sdpRevision}, peerType=${notification.peerType}, endpointId=${notification.endpointId}")

                stashInCallStatsBeforeOffer(pcManager)

                val answerSdp = pcManager.handleSubscribeSdpOffer(
                    sdpOffer = notification.sdpOffer,
                    sdpRevision = notification.sdpRevision,
                    metadata = notification.trackMetadata
                )

                sig.answerSdp(sdpAnswer = answerSdp, peerType = "subscribe")

                Logger.debug("Subscribe SDP answer sent (revision=${notification.sdpRevision})")
            }
        } catch (e: Exception) {
            Logger.error("Failed to handle subscribe SDP offer: ${e.message}")
        }
    }

    /**
     * A gateway-initiated ICE restart on the publishing connection. The gateway owns ICE restart
     * for the publish side - this only answers what it sends, it never initiates one itself. Runs
     * under [publishMutex] so it can't interleave with publish()/unpublish()/republishStreams().
     */
    private suspend fun handlePublishSdpOffer(
        notification: SDPOfferNotification,
        sourceSig: SignalingClientInterface,
    ) {
        try {
            publishMutex.withLock {
                if (this.signaling !== sourceSig) {
                    Logger.info("Ignoring publish SDP offer from replaced signaling client")
                    return
                }
                val pcManager = peerConnectionManager
                val sig = signaling
                if (pcManager == null || sig == null) {
                    Logger.error("Publish SDP offer received but pcManager or signaling is null")
                    return
                }

                Logger.debug("Publish SDP offer: revision=${notification.sdpRevision}, endpointId=${notification.endpointId}")

                val answerSdp = pcManager.handlePublishSdpOffer(
                    sdpOffer = notification.sdpOffer,
                    sdpRevision = notification.sdpRevision
                )

                sig.answerSdp(sdpAnswer = answerSdp, peerType = "publish")

                Logger.debug("Publish SDP answer sent (revision=${notification.sdpRevision})")
            }
        } catch (e: Exception) {
            // A failed ICE-restart answer leaves publish media down, unlike a dropped subscribe
            // renegotiation, so this warrants more than debug-level logging.
            Logger.warn("Failed to handle publish SDP offer: ${e.message}")
        }
    }
}
