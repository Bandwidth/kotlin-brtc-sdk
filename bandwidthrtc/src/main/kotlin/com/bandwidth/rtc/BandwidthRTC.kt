package com.bandwidth.rtc

import android.content.Context
import com.bandwidth.rtc.media.MixingAudioDevice
import com.bandwidth.rtc.media.RemoteStreamRegistry
import com.bandwidth.rtc.net.AndroidNetworkChangeMonitor
import com.bandwidth.rtc.net.NetworkChangeMonitor
import com.bandwidth.rtc.signaling.DiagnosticsBatcher
import com.bandwidth.rtc.signaling.SignalingClient
import com.bandwidth.rtc.signaling.SignalingClientInterface
import com.bandwidth.rtc.signaling.rpc.RecoverSessionParams
import com.bandwidth.rtc.signaling.rpc.SDPOfferNotification
import com.bandwidth.rtc.signaling.rpc.SubscribeStreamRef
import com.bandwidth.rtc.types.*
import com.bandwidth.rtc.util.LogLevel
import com.bandwidth.rtc.util.Logger
import com.bandwidth.rtc.webrtc.PeerConnectionManager
import com.bandwidth.rtc.webrtc.PeerConnectionManagerInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume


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

// Reserved by the gateway protocol for an auth failure (4401) and for displacement by another
// device (4409). Nothing sends either today; one that is ever seen ends the session, because a
// recovery would only be refused the same way. Every other close is recovered.
private val TERMINAL_CLOSE_CODES = setOf(4401, 4409)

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

    /**
     * No longer called. A transient ICE disconnect is left for ICE to resolve, and a failed peer
     * connection is recovered like any other lost connection. Whether a call stream ended is
     * reported by [onStreamUnavailable]; a session that is over, by [onError].
     */
    @Deprecated("No longer called: ICE loss is recovered. Use onStreamUnavailable and onError.")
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
     * Called once per remote stream that survived a session recovery, after its new remote tracks
     * were moved into the stream object the application already holds. No second
     * [onStreamAvailable] is sent for such a stream.
     */
    var onStreamRecovered: ((StreamRecoveredEvent) -> Unit)? = null

    /**
     * Identifies this SDK instance to the gateway. Generated once and sent on every connect(),
     * including reconnects (which build a fresh SignalingClient), matching the JS SDK.
     */
    private val uniqueId: String = UUID.randomUUID().toString()

    internal var signaling: SignalingClientInterface? = null
    internal var peerConnectionManager: PeerConnectionManagerInterface? = null
    private var injectedSignaling: SignalingClientInterface? = null
    private var injectedPeerConnectionManager: PeerConnectionManagerInterface? = null
    private var options: RtcOptions? = null
    private var authParams: RtcAuthParams? = null

    /** Streams published through this instance, retained so they can be re-published after a reconnect. */
    private val publishRecords = CopyOnWriteArrayList<PublishRecord>()

    // Serializes publish()'s attach+negotiate, unpublish()'s track removal+renegotiation,
    // republishStreams()'s renegotiation, and a gateway-initiated publish SDP offer (ICE restart)
    // so none of them can interleave and negotiate over a half-mutated set of transceivers.
    private val publishMutex = Mutex()

    /**
     * Where this instance's connection to the gateway is. Every transition goes through
     * [lifecycleLock]; [isConnected] is read from here.
     */
    internal enum class SessionState { IDLE, CONNECTING, CONNECTED, RECOVERING, CLOSED }

    private val sessionState = MutableStateFlow(SessionState.IDLE)
    private val lifecycleLock = Any()

    /** The recovery in progress, set exactly while [sessionState] is RECOVERING. */
    @Volatile
    private var recovery: Recovery? = null

    /**
     * Everything one recovery needs, captured when the connection was lost: the stream ids the
     * gateway rebuilds the peer connections from, and the remote streams the application holds.
     */
    private class Recovery(
        val subscribeStreams: List<SubscribeStreamRef>,
        val streamsAtLoss: Set<String>,
        /**
         * The remote track ids each stream's object held when the connection was lost: the tracks
         * the application last saw, which a recovered event maps from whichever attempt succeeds.
         */
        val trackIdsAtLoss: Map<String, List<String>>
    ) {
        lateinit var job: Job

        /** Completed when the window for starting new attempts has ended. */
        val windowEnded = CompletableDeferred<Unit>()

        val windowExpired: Boolean
            get() = windowEnded.isCompleted

        /** True once the session is usable again, false if it will not be. */
        val outcome = CompletableDeferred<Boolean>()

        /** Completed when the application calls disconnect() while this recovery runs. */
        val leaveRequested = CompletableDeferred<Unit>()

        /** Remote streams the current attempt's subscribing peer connection brought back. */
        val returnedStreams: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /**
         * Whether the current attempt's subscribing peer connection has taken over the stream
         * objects from the old one, which is then closed. Until it has, the old connection keeps
         * playing through them and a failed attempt leaves them alone.
         */
        @Volatile
        var subscribingTakenOver = false

        /**
         * Recovered-stream events of the current attempt, in arrival order, sent only once the
         * recovery succeeds. Guarded by itself.
         */
        val recoveredEvents = LinkedHashMap<String, StreamRecoveredEvent>()

        /** A reserved close code (4401, 4409) seen on an attempt's socket: the session is over. */
        @Volatile
        var terminalCloseCode: Int? = null

        /** DTMF the application sent during the recovery, delivered once the session is back. */
        val pendingDtmf = CopyOnWriteArrayList<() -> Unit>()

        /** Signalled by a network change, so the next attempt starts without waiting out the pause. */
        val networkChanged = Channel<Unit>(Channel.CONFLATED)
    }

    /**
     * A recovery attempt that ends the recovery at once: the gateway cannot recover the session, or
     * the window ended before the attempt's socket opened.
     */
    private class CannotRecoverException(reason: String) : Exception(reason)

    /** The stream objects handed to the application, by gateway stream id. See [RemoteStreamRegistry]. */
    private val remoteStreams = RemoteStreamRegistry()

    // Restarted by every gateway heartbeat; see onGatewayHeartbeat()
    private var heartbeatWatchdog: Job? = null
    private val heartbeatLock = Any()

    // Overridable so tests can drive network changes without Android's ConnectivityManager
    internal var networkMonitor: NetworkChangeMonitor? = null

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

    val isConnected: Boolean
        get() = sessionState.value == SessionState.CONNECTED

    /** True while an outbound or inbound call is active. Guards against processing stale SDP offers after hangup. */
    var hasActiveCall: Boolean = false
        internal set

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

        // A recovery of the previous session may still be running in the background - stop and
        // wait for it before starting a new session, or its attempt could finish after this one
        // and stomp the signaling/peerConnectionManager fields with a session this call never
        // asked for. Its retained streams belong to that session too.
        recovery?.let { previous ->
            previous.job.cancelAndJoin()
            // Actions still waiting on that recovery are turned away rather than left hanging
            previous.outcome.complete(false)
        }
        recovery = null
        publishRecords.clear()
        remoteStreams.clear()

        // cancelAndJoin() cannot preempt an attempt's non-cancellable RPCs, so it may have run to
        // completion - using the old authParams - while this call was waiting for it, or been
        // cancelled part way with its media still held. Neither is the session being requested,
        // so tear it down rather than walking into it.
        if (sessionState.value != SessionState.IDLE) {
            Logger.info("connect() found the previous session still holding resources - tearing it down")
            cleanupSession()
        }

        this.authParams = authParams
        this.options = options
        synchronized(lifecycleLock) {
            sessionState.value = SessionState.CONNECTING
        }

        diagnosticsBatcher.start()
        try {
            establishSession()
        } catch (e: Exception) {
            // A partial failure here would otherwise leave `signaling` (and its open
            // WebSocket/ping loop) behind: isConnected stays false, so every retry
            // reuses that dead client, which immediately throws AlreadyConnected.
            Logger.error("connect() failed, tearing down partial session: ${e.message}")
            cleanupSession()
            throw e
        }
        startNetworkMonitor()
    }

    /**
     * Builds a full session (signaling, peer connections, initial SDP) from the stored auth
     * params. Used by [connect] and by the one fresh connection a recovery makes when the session
     * could not be recovered, which is why failure here does not itself tear down the session -
     * each caller does that in its own way.
     */
    private suspend fun establishSession(isReconnectAttempt: Boolean = false) {
        val authParams = this.authParams ?: throw BandwidthRTCError.NotConnected()
        val options = this.options

        val sig: SignalingClientInterface = signaling
            ?: injectedSignaling?.also { signaling = it }
            ?: SignalingClient(diagnostics = diagnosticsBatcher, uniqueId = uniqueId).also { signaling = it }

        registerEventHandlers(sig)

        Logger.info("Connecting signaling...")
        sig.connect(authParams = authParams, options = options)

        if (isReconnectAttempt) {
            // The peer connections are rebuilt below and the old call streams never fire
            // onStreamUnavailable, so end their trace while the old connections can still be read
            endInCallStatsTrace("reconnect")
        }

        val existingPCMgr = peerConnectionManager ?: injectedPeerConnectionManager?.also { peerConnectionManager = it }
        val pcMgr: PeerConnectionManagerInterface
        if (existingPCMgr != null) {
            pcMgr = existingPCMgr
        } else {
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
            pcMgr = newPCMgr
        }

        pcMgr.onStreamAvailable = { stream, mediaTypes, metadata ->
            onRemoteStream(stream, mediaTypes, metadata)
        }
        pcMgr.onStreamUnavailable = { streamId ->
            Logger.info("onStreamUnavailable: $streamId")
            remoteStreams.remove(streamId)
            onCallStreamUnavailable(streamId)
            safeCallback("onStreamUnavailable") { onStreamUnavailable?.invoke(streamId) }
        }
        pcMgr.onDtmfSent = { event -> safeCallback("onDtmfSent") { onDtmfSent?.invoke(event) } }
        pcMgr.onSubscribingIceConnectionStateChange = { state ->
            onIceStateChange(PeerConnectionType.SUBSCRIBE, state)
        }
        pcMgr.onPublishingIceConnectionStateChange = { state ->
            onIceStateChange(PeerConnectionType.PUBLISH, state)
        }
        pcMgr.onHeartbeat = { onGatewayHeartbeat() }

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

        val leaving = synchronized(lifecycleLock) {
            when (sessionState.value) {
                SessionState.CONNECTING -> {
                    sessionState.value = SessionState.CONNECTED
                    false
                }
                // The recovery's fresh connection: the recovery marks the session connected once
                // its streams are published again. It may also have been asked to leave meanwhile.
                SessionState.RECOVERING -> recovery?.leaveRequested?.isCompleted == true
                // disconnect() came in while this connect was under way
                else -> true
            }
        }
        hasActiveCall = true
        Logger.info("Connected to BRTC (endpoint=${mediaResult.endpointId ?: "unknown"})")

        if (leaving) {
            // There is no reason to tell the application it is "ready" for a session that is
            // already on its way out.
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
            // running inside the recovery job's own coroutine, so invoking onReady inline runs the
            // application's handler there too. An application that reacts to onReady by
            // (synchronously, via a blocking bridge) calling disconnect() or connect() would
            // then have that call join the very job it's running inside of - a self-join
            // deadlock. Launching it as its own coroutine means the recovery job can still
            // complete independently of whatever the callback does.
            scope.launch { safeCallback("onReady") { onReady?.invoke(readyMetadata) } }
        } else {
            // The direct connect() path has no such risk - the recovery job is a separate job from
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
        val r = recovery
        if (r != null) {
            // The session is recovering. Local media stops now, actions still waiting for the
            // session are turned away, and this returns at once. The recovery goes on so the leave
            // can be delivered as a proper leave once the session is back; a recovery that fails
            // ends without its fresh connection, which would only be made to be left.
            mixingDevice?.setMicrophoneMute(true)
            for (record in publishRecords) {
                peerConnectionManager?.removeLocalTracks(record.id)
            }
            publishRecords.clear()
            r.pendingDtmf.clear()
            r.leaveRequested.complete(Unit)
            Logger.info("Disconnect requested during recovery - leaving once the session is back")
            return
        }
        publishRecords.clear()
        cleanupSession()
        Logger.info("Disconnected from BRTC")
    }

    /** Ends the session the application asked to end: sends the leave and releases everything. */
    private suspend fun cleanupSession() {
        Logger.info("Cleaning up session...")
        // First, so a close event raised by the teardown below is not taken for a lost connection
        synchronized(lifecycleLock) {
            sessionState.value = SessionState.IDLE
        }
        stopNetworkMonitor()
        stopHeartbeatWatchdog()
        remoteStreams.clear()
        endCallStatsTraces("session cleanup")

        // 1. Disconnect signaling first to stop incoming SDP offers during teardown. It sends the
        // final diagnostics batch before closing the socket.
        signaling?.disconnect()
        signaling = null
        diagnosticsBatcher.stop()

        // 2. Clean up peer connections and the audio device they use
        releaseMedia()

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
        awaitUsableSession()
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

            val localOffer = pcManager.createPublishOffer()
            Logger.debug("Created publish offer with local tracks")

            val result = signalingClient.offerSdp(sdpOffer = localOffer, peerType = "publish")
            Logger.debug("Server answered publish offer")

            pcManager.applyPublishAnswer(remoteAnswer = result.sdpAnswer)
            Logger.debug("Publish SDP exchange complete")

            val mediaTypes = mutableListOf<MediaType>()
            if (audio) mediaTypes.add(MediaType.AUDIO)

            RtcStream(mediaStream = mediaStream, mediaTypes = mediaTypes, alias = alias)
        }

        publishRecords.add(PublishRecord(id = stream.streamId, audio = audio, alias = alias, stream = stream))
        Logger.info("Published stream ${stream.streamId}")
        return stream
    }

    /** Unpublish a previously published stream. */
    suspend fun unpublish(stream: RtcStream) {
        Logger.info("BandwidthRTC unpublish() called: ${stream.streamId}")
        if (recovery != null) {
            // Released at once rather than queued: the next recovery attempt then no longer
            // presents the stream, and there is nothing to renegotiate away afterwards
            publishRecords.removeIf { it.id == stream.streamId }
            peerConnectionManager?.removeLocalTracks(streamId = stream.streamId)
            Logger.info("unpublish() during recovery: released ${stream.streamId} locally")
            return
        }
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
                pcManager.applyPublishAnswer(remoteAnswer = result.sdpAnswer)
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
        val r = recovery
        if (r != null) {
            Logger.info("Session is recovering - DTMF $tone queued until it is back")
            r.pendingDtmf.add { peerConnectionManager?.sendDtmf(tone, duration, interToneGap) }
            return
        }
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
        awaitUsableSession()
        val sig = signaling
        if (sig == null || !isConnected) throw BandwidthRTCError.NotConnected()
        hasActiveCall = true
        return sig.requestOutboundConnection(id = id, type = type)
    }

    /** Hang up a connection. */
    suspend fun hangupConnection(endpoint: String, type: EndpointType): HangupResult {
        Logger.info("hangupConnection called (endpoint=$endpoint, type=$type)")
        awaitUsableSession()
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
        awaitUsableSession()
        val sig = signaling
        if (sig == null || !isConnected) throw BandwidthRTCError.NotConnected()
        sig.acceptStream()
    }

    /** Decline an inbound call that was parked (not auto-accepted). */
    suspend fun declineStream() {
        Logger.info("BandwidthRTC declineStream() called")
        awaitUsableSession()
        val sig = signaling
        if (sig == null || !isConnected) throw BandwidthRTCError.NotConnected()
        sig.declineStream()
    }

    /** Set the SDK log level. */
    fun setLogLevel(level: LogLevel) {
        Logger.level = level
    }

    private fun registerEventHandlers(signaling: SignalingClientInterface) {
        signaling.onEvent("sdpOffer") { data ->
            Logger.info("Signaling event: sdpOffer")
            scope.launch {
                handleSdpOffer(data)
            }
        }

        signaling.onEvent("ready") { data ->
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

        val thisSignaling = signaling
        signaling.onEvent("close") { data ->
            // A late close from a client we have already replaced must not end the new session.
            if (this.signaling !== thisSignaling) {
                Logger.info("Ignoring close from a replaced signaling client")
                return@onEvent
            }
            val closeCode = data.toIntOrNull()
            Logger.info("Signaling event: close (code=$closeCode)")
            val r = recovery
            if (r != null && closeCode != null && closeCode in TERMINAL_CLOSE_CODES) {
                // An attempt's socket; the attempt fails on the close and the recovery then ends
                r.terminalCloseCode = closeCode
            }
            onConnectionLost("socket closed (code=$closeCode)", closeCode)
        }
    }

    // -------------------------------------------------------------------------
    // Session recovery
    // -------------------------------------------------------------------------

    /**
     * The one entry point for a connection to the gateway that ended without the application asking
     * for it: a socket close with any code, a socket that died with no close frame, or a change of
     * the device's network. Only a connected session reacts: a connect() in progress reports its
     * own failure, and a recovery in progress handles the failure of its own attempt.
     */
    private fun onConnectionLost(reason: String, closeCode: Int? = null) {
        val terminal = closeCode != null && closeCode in TERMINAL_CLOSE_CODES
        val lostSignaling: SignalingClientInterface?
        val pcMgr: PeerConnectionManagerInterface?
        val r: Recovery?
        synchronized(lifecycleLock) {
            if (sessionState.value != SessionState.CONNECTED) {
                Logger.info("Connection lost ($reason) while ${sessionState.value} - nothing to recover")
                return
            }
            lostSignaling = signaling
            signaling = null
            pcMgr = peerConnectionManager
            if (terminal) {
                sessionState.value = SessionState.CLOSED
                r = null
            } else {
                sessionState.value = SessionState.RECOVERING
                r = Recovery(
                    subscribeStreams = pcMgr?.remoteStreamRefs() ?: emptyList(),
                    streamsAtLoss = remoteStreams.streamIds(),
                    trackIdsAtLoss = remoteStreams.attachedTrackIds()
                )
                // Started below, once the old peer connections are closed
                r.job = scope.launch(start = CoroutineStart.LAZY) { runRecovery(r) }
                recovery = r
            }
        }
        Logger.warn("Connection to the gateway lost: $reason")
        stopHeartbeatWatchdog()

        // Closed without a leave: a leave would end the session the gateway is holding for us
        lostSignaling?.closeWithoutLeave()
        // Logged now, while the old peer connections can still be read
        endCallStatsTraces("connection lost")

        if (r == null) {
            Logger.error("Close code $closeCode is reserved for a session that cannot continue - not recovering")
            endSession(BandwidthRTCError.ConnectionFailed("WebSocket closed with code $closeCode"))
            return
        }

        // The subscribing peer connection is retired, not closed: its tracks keep playing from the
        // application's stream objects until a new one has delivered their replacements (facade
        // contract point 7). The factory, the audio device and the captured local tracks stay for
        // the new peer connections, so those stream objects are never freed during a recovery.
        pcMgr?.closePeerConnections(retainSubscribing = true)
        r.job.start()
    }

    /**
     * Recovers the session: one attempt at a time, a pause between a failed attempt and the next,
     * and new attempts only while the window lasts. An attempt in flight when the window ends is
     * allowed to finish. A session that is not recovered gets one fresh connection.
     */
    private suspend fun runRecovery(r: Recovery) {
        val windowMs = options?.recoveryWindowMs ?: RtcOptions().recoveryWindowMs
        val intervalMs = options?.recoveryAttemptIntervalMs ?: RtcOptions().recoveryAttemptIntervalMs
        val window = scope.launch {
            delay(windowMs)
            r.windowEnded.complete(Unit)
        }
        try {
            var attempt = 0
            var giveUp = false
            while (true) {
                attempt++
                Logger.info("Recovery attempt $attempt")
                try {
                    recoverOnce(r, attempt)
                    window.cancel()
                    onRecovered(r)
                    return
                } catch (e: CancellationException) {
                    discardAttempt()
                    throw e
                } catch (e: CannotRecoverException) {
                    Logger.warn("Recovery attempt $attempt ends the recovery: ${e.message}")
                    discardAttempt()
                    giveUp = true
                } catch (e: Exception) {
                    // A refusal before the upgrade (a bad token, a device conflict, a draining pod)
                    // is a failed attempt like any other: the window, not the status, stops retries.
                    Logger.warn("Recovery attempt $attempt failed: ${e.message}")
                    discardAttempt()
                }
                val terminalCode = r.terminalCloseCode
                if (terminalCode != null) {
                    Logger.error("Close code $terminalCode during recovery is reserved for a session that cannot continue")
                    finishRecovery(r, usable = false)
                    endSession(BandwidthRTCError.ConnectionFailed("WebSocket closed with code $terminalCode"))
                    return
                }
                if (giveUp) {
                    break
                }
                // The pause also follows an attempt that failed after the window ended. A network
                // change during it starts the next attempt straight away.
                withTimeoutOrNull(intervalMs) { r.networkChanged.receive() }
                if (r.windowExpired) {
                    Logger.warn("Recovery window of ${windowMs}ms has ended")
                    break
                }
            }
        } finally {
            window.cancel()
        }
        onNotRecovered(r)
    }

    /** One recovery connect: same uniqueId, recover=N, recoverSession first, then new peers. */
    private suspend fun recoverOnce(r: Recovery, attempt: Int) {
        val authParams = this.authParams ?: throw BandwidthRTCError.NotConnected()
        val pcMgr = peerConnectionManager ?: throw BandwidthRTCError.NotConnected()

        val sig: SignalingClientInterface = injectedSignaling
            ?: SignalingClient(diagnostics = diagnosticsBatcher, uniqueId = uniqueId)
        signaling = sig
        registerEventHandlers(sig)
        // An attempt whose socket has not opened when the window ends is abandoned, and the fresh
        // connection starts at once. Once the socket is open the attempt is never abandoned: it
        // runs to the recoverSession reply however long the media server takes.
        val opened = coroutineScope {
            val connecting = async { sig.connect(authParams = authParams, options = options, recoverAttempt = attempt) }
            val opened = select {
                connecting.onAwait { true }
                r.windowEnded.onAwait { false }
            }
            if (!opened) {
                connecting.cancel()
            }
            opened
        }
        if (!opened) {
            throw CannotRecoverException("the recovery window ended before attempt $attempt's socket opened")
        }

        val result = try {
            sig.recoverSession(
                RecoverSessionParams(
                    attempt = attempt,
                    // Read per attempt, so a stream unpublished during the recovery is not presented
                    publishStreamIds = publishRecords.map { it.id },
                    subscribeStreams = r.subscribeStreams
                )
            )
        } catch (e: BandwidthRTCError.RpcError) {
            // Any error reply ends the recovery. A gateway that does not know recoverSession rejects
            // it, and the fresh connection that follows is what this SDK got from such a gateway
            // before recovery existed.
            throw CannotRecoverException("recoverSession rejected: ${e.message}")
        } catch (e: BandwidthRTCError.InvalidToken) {
            throw CannotRecoverException("recoverSession rejected: ${e.message}")
        }
        if (!result.recovered) {
            throw CannotRecoverException(result.reason ?: "not recovered")
        }

        // New peer connections, never an ICE restart: the old DTLS keys live on the pod that
        // negotiated them. The gateway stays the offerer.
        pcMgr.setupPublishingPeerConnection()
        pcMgr.setupSubscribingPeerConnection()
        result.publishSdpOffer?.sdpOffer?.let { offer ->
            val answer = pcMgr.answerInitialOffer(sdpOffer = offer, pcType = PeerConnectionType.PUBLISH)
            sig.answerSdp(sdpAnswer = answer, peerType = "publish")
        }
        try {
            result.subscribeSdpOffer?.sdpOffer?.let { offer ->
                val answer = pcMgr.answerInitialOffer(sdpOffer = offer, pcType = PeerConnectionType.SUBSCRIBE)
                sig.answerSdp(sdpAnswer = answer, peerType = "subscribe")
            }
        } finally {
            // Applying the new subscribe offer delivered its tracks, and each was added to its
            // stream object before the old one came out. Whatever still holds a track of the old
            // connection was not brought back; it is emptied, then the old connection is closed.
            remoteStreams.detachAllExcept(r.returnedStreams)
            pcMgr.closeRetiredSubscribing()
            r.subscribingTakenOver = true
        }
        // The recovery is complete when both new peer connections are connected
        pcMgr.waitForIceConnected()

        // The gateway's publish offer carries no media, so the local streams are offered again on
        // the new publishing peer connection under their old ids, reusing the captured tracks.
        republishStreams()
    }

    /** Drops an attempt that did not complete, keeping the media for the next one. */
    private fun discardAttempt() {
        // Streams that attempt brought back must come back again on the next one
        recovery?.let { r ->
            r.returnedStreams.clear()
            synchronized(r.recoveredEvents) {
                r.recoveredEvents.clear()
            }
        }
        // A call stream that appeared during the attempt dies with its peer connections
        endInCallStatsTrace("reconnect")
        signaling?.closeWithoutLeave()
        signaling = null
        val r = recovery
        if (r == null || r.subscribingTakenOver) {
            // The stream objects hold this attempt's tracks: out before its connections close
            remoteStreams.detachAll()
        }
        r?.subscribingTakenOver = false
        // A subscribing connection still retired from the loss is kept for the next attempt
        peerConnectionManager?.closePeerConnections()
    }

    /**
     * Every remote stream a peer connection reports, on a first connect, after a recovery's new peer
     * connections, or when a known stream's media is renegotiated. [RemoteStreamRegistry] decides
     * whether it is new to the application or new tracks behind a stream the application holds.
     */
    private fun onRemoteStream(native: MediaStream, mediaTypes: List<MediaType>, metadata: TrackMetadata?) {
        val result = remoteStreams.onRemoteStream(native, mediaTypes, metadata) { streamId ->
            peerConnectionManager?.createStreamContainer(streamId)
        }
        when (result) {
            null -> Logger.warn("Remote stream ${native.id} arrived after the media was released - ignored")
            is RemoteStreamRegistry.Result.New -> {
                val stream = result.stream
                Logger.info("onStreamAvailable: ${stream.streamId}")
                onCallStreamAvailable(stream.streamId)
                safeCallback("onStreamAvailable") { onStreamAvailable?.invoke(stream) }
            }
            is RemoteStreamRegistry.Result.Rewired -> {
                val stream = result.stream
                val r = recovery
                Logger.info("Remote stream rewired onto new tracks: ${stream.streamId}")
                if (r != null) {
                    // Reported once the recovery has succeeded, not by an attempt that may yet fail.
                    // Mapped from the tracks the application last saw: an earlier failed attempt
                    // may have swapped them already.
                    val newTrackIds = native.audioTracks.map { it.id() }
                    val trackIds = (r.trackIdsAtLoss[stream.streamId] ?: emptyList()).zip(newTrackIds).toMap()
                    r.returnedStreams.add(stream.streamId)
                    synchronized(r.recoveredEvents) {
                        r.recoveredEvents[stream.streamId] = StreamRecoveredEvent(stream.streamId, stream, trackIds)
                    }
                } else {
                    // A known stream renegotiated onto new tracks on the live session: the
                    // application's object already carries them, and nothing else changed for it
                    onCallStreamAvailable(stream.streamId)
                }
            }
            is RemoteStreamRegistry.Result.Duplicate -> {
                recovery?.returnedStreams?.add(result.stream.streamId)
                Logger.debug("Remote stream reported again, nothing changed: ${result.stream.streamId}")
            }
        }
    }

    /**
     * ICE on either peer connection. A transient DISCONNECTED is left for ICE to resolve: the call and
     * its streams are still there, so it clears nothing and tells the application nothing. FAILED
     * means the peer connection will not carry media again and is handled as a lost connection.
     * During a recovery the old peer connections are closing and the new ones are still connecting,
     * so none of this applies.
     */
    private fun onIceStateChange(pcType: PeerConnectionType, state: PeerConnection.IceConnectionState) {
        Logger.info("$pcType ICE state changed: $state")
        if (state == PeerConnection.IceConnectionState.FAILED && sessionState.value == SessionState.CONNECTED) {
            onConnectionLost("$pcType ICE failed")
        }
    }

    /**
     * The gateway pings on the heartbeat data channel every few seconds. Once the first ping has
     * arrived, a gap longer than [RtcOptions.heartbeatTimeoutMs] means the connection is gone even
     * if the socket has not noticed yet.
     */
    private fun onGatewayHeartbeat() {
        val timeoutMs = options?.heartbeatTimeoutMs ?: RtcOptions().heartbeatTimeoutMs
        if (timeoutMs <= 0 || sessionState.value != SessionState.CONNECTED) {
            return
        }
        synchronized(heartbeatLock) {
            heartbeatWatchdog?.cancel()
            heartbeatWatchdog = scope.launch {
                delay(timeoutMs)
                onConnectionLost("no gateway heartbeat for ${timeoutMs}ms")
            }
        }
    }

    /** Disarms the watchdog until the next session's first heartbeat. */
    private fun stopHeartbeatWatchdog() {
        synchronized(heartbeatLock) {
            heartbeatWatchdog?.cancel()
            heartbeatWatchdog = null
        }
    }

    private suspend fun onRecovered(r: Recovery) {
        // A stream whose call ended during the outage did not come back
        reportStreamsEnded(r.streamsAtLoss - r.returnedStreams)

        if (r.leaveRequested.isCompleted) {
            Logger.info("Session recovered after disconnect() was called - leaving")
            finishRecovery(r, usable = false)
            cleanupSession()
            return
        }

        synchronized(lifecycleLock) {
            sessionState.value = SessionState.CONNECTED
        }
        // As on a connect: the session is up and offers from the gateway are processed again
        hasActiveCall = true
        Logger.info("Session recovered")
        startCallStatsTrace()
        for (streamId in r.returnedStreams) {
            onCallStreamAvailable(streamId)
        }
        val events = synchronized(r.recoveredEvents) { r.recoveredEvents.values.toList() }
        for (event in events) {
            safeCallback("onStreamRecovered") { onStreamRecovered?.invoke(event) }
        }
        finishRecovery(r, usable = true)
        r.pendingDtmf.forEach { it() }
        r.pendingDtmf.clear()
    }

    /**
     * The session could not be recovered: the application is told its call streams ended, then one
     * fresh connection is made, as on a first connect. If that fails too, one terminal error.
     */
    private suspend fun onNotRecovered(r: Recovery) {
        reportStreamsEnded(remoteStreams.streamIds())
        // Released in full: the fresh connection starts from nothing, like a first connect
        releaseMedia()

        if (r.leaveRequested.isCompleted) {
            Logger.info("Session not recovered and disconnect() was called - no fresh connection")
            finishRecovery(r, usable = false)
            cleanupSession()
            return
        }

        Logger.info("Session not recovered - making one fresh connection")
        try {
            establishSession(isReconnectAttempt = true)
            republishStreams()
        } catch (e: CancellationException) {
            discardAttempt()
            throw e
        } catch (e: Exception) {
            Logger.error("Fresh connection failed - session is over: ${e.message}")
            discardAttempt()
            finishRecovery(r, usable = false)
            if (r.leaveRequested.isCompleted) {
                cleanupSession()
            } else {
                endSession(e)
            }
            return
        }

        if (r.leaveRequested.isCompleted) {
            finishRecovery(r, usable = false)
            cleanupSession()
            return
        }
        synchronized(lifecycleLock) {
            sessionState.value = SessionState.CONNECTED
        }
        finishRecovery(r, usable = true)
        r.pendingDtmf.forEach { it() }
        r.pendingDtmf.clear()
        Logger.info("Fresh connection established")
    }

    private fun finishRecovery(r: Recovery, usable: Boolean) {
        synchronized(lifecycleLock) {
            if (recovery === r) {
                recovery = null
            }
        }
        r.outcome.complete(usable)
    }

    /** Tells the application, off the recovery's own coroutine, that these streams ended. */
    private fun reportStreamsEnded(streamIds: Set<String>) {
        for (streamId in streamIds) {
            if (remoteStreams.remove(streamId) == null) {
                continue
            }
            Logger.info("Remote stream ended during the outage: $streamId")
            onCallStreamUnavailable(streamId)
            // Launched for the same reason as onReady on this path: an application reacting by
            // calling disconnect() would otherwise join the very job it is running in.
            scope.launch { safeCallback("onStreamUnavailable") { onStreamUnavailable?.invoke(streamId) } }
        }
    }

    /** Ends the session for good after a failure, and tells the application once. */
    private fun endSession(error: Throwable) {
        synchronized(lifecycleLock) {
            sessionState.value = SessionState.CLOSED
        }
        stopNetworkMonitor()
        stopHeartbeatWatchdog()
        diagnosticsBatcher.stop()
        // Each call stream the application still holds is reported ended before the error
        reportStreamsEnded(remoteStreams.streamIds())
        remoteStreams.clear()
        endCallStatsTraces("session ended")
        releaseMedia()
        hasActiveCall = false
        // Launched rather than invoked inline: this can run inside the recovery job, and "the
        // session is over" is exactly what an application is likely to answer with disconnect().
        scope.launch { safeCallback("onError") { onError?.invoke(error) } }
    }

    /**
     * Holds an application action issued during a recovery until the session is back. Throws
     * [BandwidthRTCError.NotConnected] if it does not come back, or if the application
     * disconnects first.
     */
    private suspend fun awaitUsableSession() {
        val r = recovery ?: return
        Logger.info("Session is recovering - holding the action until it is back")
        val usable = select {
            r.outcome.onAwait { it }
            r.leaveRequested.onAwait { false }
        }
        if (!usable) {
            throw BandwidthRTCError.NotConnected()
        }
    }

    private fun startNetworkMonitor() {
        val monitor = networkMonitor ?: AndroidNetworkChangeMonitor(context).also { networkMonitor = it }
        try {
            monitor.start { reason ->
                val r = recovery
                if (r != null) {
                    r.networkChanged.trySend(Unit)
                } else {
                    onConnectionLost(reason)
                }
            }
        } catch (e: Exception) {
            Logger.warn("Network change monitoring unavailable: ${e.message}")
        }
    }

    private fun stopNetworkMonitor() {
        try {
            networkMonitor?.stop()
        } catch (e: Exception) {
            Logger.warn("Failed to stop network change monitoring: ${e.message}")
        }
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
            pcManager.applyPublishAnswer(remoteAnswer = result.sdpAnswer)
        }
        Logger.info("Republish complete")
    }

    /**
     * Routes a gateway "sdpOffer" notification by peerType: "publish" is a gateway-initiated ICE
     * restart on the publishing connection; anything else (including a missing peerType, for
     * older gateways) is the existing subscribe renegotiation.
     */
    private suspend fun handleSdpOffer(data: String) {
        Logger.debug("SDP offer received (${data.length} chars)")

        if (!hasActiveCall) {
            Logger.info("Ignoring SDP offer — no active call (post-hangup)")
            return
        }

        val notification = try {
            json.decodeFromString(SDPOfferNotification.serializer(), data)
        } catch (e: Exception) {
            Logger.error("Failed to decode SDPOfferNotification: ${e.message}")
            Logger.error("Raw data preview: ${data.take(500)}")
            return
        }

        if (notification.peerType == "publish") {
            handlePublishSdpOffer(notification)
        } else {
            handleSubscribeSdpOffer(notification)
        }
    }

    private suspend fun handleSubscribeSdpOffer(notification: SDPOfferNotification) {
        val pcManager = peerConnectionManager
        val sig = signaling
        if (pcManager == null || sig == null) {
            Logger.error("Subscribe SDP offer received but pcManager or signaling is null")
            return
        }

        try {
            Logger.debug("Subscribe SDP offer: revision=${notification.sdpRevision}, peerType=${notification.peerType}, endpointId=${notification.endpointId}")

            stashInCallStatsBeforeOffer(pcManager)

            val answerSdp = pcManager.handleSubscribeSdpOffer(
                sdpOffer = notification.sdpOffer,
                sdpRevision = notification.sdpRevision,
                metadata = notification.trackMetadata
            )

            sig.answerSdp(sdpAnswer = answerSdp, peerType = "subscribe")

            Logger.debug("Subscribe SDP answer sent (revision=${notification.sdpRevision})")
        } catch (e: Exception) {
            Logger.error("Failed to handle subscribe SDP offer: ${e.message}")
        }
    }

    /**
     * A gateway-initiated ICE restart on the publishing connection. The gateway owns ICE restart
     * for the publish side - this only answers what it sends, it never initiates one itself. Runs
     * under [publishMutex] so it can't interleave with publish()/unpublish()/republishStreams().
     */
    private suspend fun handlePublishSdpOffer(notification: SDPOfferNotification) {
        val pcManager = peerConnectionManager
        val sig = signaling
        if (pcManager == null || sig == null) {
            Logger.error("Publish SDP offer received but pcManager or signaling is null")
            return
        }

        try {
            publishMutex.withLock {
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
