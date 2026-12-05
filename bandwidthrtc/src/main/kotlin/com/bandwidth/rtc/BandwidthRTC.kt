package com.bandwidth.rtc

import android.content.Context
import android.os.SystemClock
import com.bandwidth.rtc.media.MixingAudioDevice
import com.bandwidth.rtc.media.RemoteStreamRegistry
import com.bandwidth.rtc.media.mediaCall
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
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

// JSON-RPC 2.0's "method not found". A gateway from before session recovery answers recoverSession
// with it. Only the code is matched; the message text is not part of the contract.
private const val JSON_RPC_METHOD_NOT_FOUND = -32601

// How often a wait on the wall clock (the recovery window, the heartbeat watchdog) looks at it: the most a deadline that passed while the process was frozen
// can be noticed late once it resumes.
private const val WALL_CLOCK_TICK_MS = 500L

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
 *
 * Threads: callbacks are never switched to the main thread. Outside a recovery, [onStreamAvailable]
 * and [onStreamUnavailable] are called on the WebRTC thread that reports the peer connection's
 * tracks. A recovery's callbacks ([onReconnecting], the [onStreamUnavailable] and
 * [onStreamRecovered] calls of its completion, [onReconnected], the [onStreamAvailable] of a call
 * offered during it, and, when it fails, each [onStreamUnavailable] and then [onError]) are called
 * one after the other on the SDK's own coroutine scope, a background thread of `Dispatchers.IO`,
 * not on the thread that reported the lost connection (R-133). A connected session that the
 * gateway closes with 4401 or 4409 ends on the thread that delivered the close: each
 * [onStreamUnavailable] and then [onError] are called there.
 *
 * disconnect() marks the session left before anything else: no callback of the session starts
 * after that. It is a suspend function: one launched from a callback without being waited for
 * takes effect when it runs, so callbacks already under way, such as the rest of a recovery's
 * completion, may be delivered first (R-78).
 */
class BandwidthRTC(
    private val context: Context,
    logLevel: LogLevel = LogLevel.WARN
) {

    // ---------------------------------------------------------------------------------------------
    // Locks: the order, and the one rule
    //
    // The rule: no call that waits for WebRTC's own thread is made while one of the SDK's locks is
    // held, because WebRTC's thread takes those same locks in its callbacks (a failed peer
    // connection reaches onConnectionLost; a stream added or removed reaches the stream registry,
    // the in-call trace and the recovery's completion state). Such a call waits for good. Calls
    // that wait for WebRTC's thread include a peer connection's remoteDescription, getStats,
    // addTrack, removeTrack and dispose(), a stream object's addTrack/removeTrack, and a data
    // channel's unregisterObserver() (the device probe in RecoveryDeviceProofInstrumentedTest).
    // A track's id() and a stream's id do not. What the media layer is asked under a lock is
    // therefore limited to reads that do not wait; the rest is done once the lock is released.
    //
    // The order, outermost first. A lock is only ever taken while holding the ones above it:
    // 1. publishMutex (a coroutine Mutex, held across suspensions; never taken with a monitor held)
    // 2. lifecycleLock: the session's state, the recovery in progress, the setup-loss hand-over
    // 3. a recovery's completion state (Recovery.completionLock: its phase and its new streams,
    //    see RecoveryPhase below), and inside it that recovery's recoveredEvents lock
    // 4. inCallTraceLock (taken inside lifecycleLock when a recovery's returned calls start the
    //    in-call trace)
    // 5. the stream registry's own lock (RemoteStreamRegistry; taken inside lifecycleLock to read
    //    the streams held at a loss)
    // heartbeatLock and mediaLock are leaves: nothing is taken while holding them, and they are
    // not taken while holding another lock. PeerConnectionManager's nativeLock is held only to
    // register a native user, never across a native call (see useNative there).
    // ---------------------------------------------------------------------------------------------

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
     * Called with a [BandwidthRTCError] whose [BandwidthRTCError.terminal] says whether the session
     * is over and whose [BandwidthRTCError.errorCode] says why (both provisional).
     *
     * Terminal: the session could not be recovered within the recovery window, or the gateway
     * closed it with a reserved code. Each call stream is reported to [onStreamUnavailable]
     * first. The session is not usable until [connect] succeeds again, so applications should
     * surface this rather than keep showing a connected state.
     *
     * Not terminal: published streams could not be offered again after the session came back. The
     * session stays up.
     */
    var onError: ((Throwable) -> Unit)? = null

    /**
     * Called once per remote stream that survived a session recovery, after its new remote tracks
     * were moved into the stream object the application already holds. No second
     * [onStreamAvailable] is sent for such a stream.
     */
    var onStreamRecovered: ((StreamRecoveredEvent) -> Unit)? = null

    /**
     * Called once when a lost connection starts a recovery (once per loss, not per attempt). The
     * calls stay up meanwhile; an action made until [onReconnected] fails at once
     * with [BandwidthRTCError.NotConnected]. Not called after disconnect().
     */
    var onReconnecting: (() -> Unit)? = null

    /**
     * Called once when a recovery has completed, also when no call stream came back and after
     * the ordinary setup on a gateway that does not know recoverSession. It comes after the
     * [onStreamUnavailable] and [onStreamRecovered] calls of the recovery and before the
     * [onStreamAvailable] of a call offered while the connection was being rebuilt. A recovery that
     * fails ends with [onError] instead. Not called after disconnect().
     */
    var onReconnected: (() -> Unit)? = null

    /**
     * Identifies this device to the gateway. Generated with the instance and sent on every connect
     * it ever makes: the application's connect() calls, also after disconnect() or a terminal end,
     * and every recovery connect. The SDK never makes a new one; only a new instance has another
     * (R-90, R-91).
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
     * The application's own session, from its connect() to its disconnect(). Its recoveries belong
     * to it; only the application's next connect() starts a new one. Once
     * [left], nothing more is said about it: no stream callback and no terminal error, wherever
     * disconnect() was called from, a handler of that session's own callbacks included.
     */
    private class AppSession {
        @Volatile
        var left = false

        /** Set by the one onReady this session gets (R-108, R-113). */
        val readyDelivered = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * What the session's connect() waits for once the setup is answered (R-136): the gateway's
         * first ready, a connection lost before it (connect() then settles with what that loss
         * started), or disconnect(). There is no time limit, as in the JavaScript SDK.
         */
        val connectSettles = CompletableDeferred<Unit>()

        /**
         * The terminal error this session ended with, set as it ends (endSession). A publish()
         * whose offer was written and whose answer was lost with a final close fails with it
         * (R-135 (d)).
         */
        @Volatile
        var endError: BandwidthRTCError? = null
    }

    @Volatile
    private var appSession = AppSession()

    /**
     * Whether the gateway has replied to this connect()'s setMediaPreferences. From then on a
     * connection lost inside connect() is the session's, not connect()'s own failure (R-14). Stays
     * set while connect() waits for the gateway's ready, until connect() stops setting the session
     * up (R-136). Guarded by [lifecycleLock].
     */
    private var setupReplyReceived = false

    /**
     * A connection lost inside connect() after the setup reply: either the recovery it started or,
     * for a reserved close code, the terminal error the session ends with. connect() hands the
     * session over to it once it has stopped setting it up. Guarded by [lifecycleLock].
     */
    private class SetupLoss(val recovery: Recovery?, val terminalError: BandwidthRTCError?, val session: AppSession)

    private var setupLoss: SetupLoss? = null

    /**
     * Where a recovery's completion is. It moves forward only, through these values in order;
     * [discardAttempt] is the one step back, from [SUBSCRIBING_TAKEN_OVER] to [ATTEMPTING]. Read and
     * written under the recovery's [Recovery.completionLock], which also guards
     * [Recovery.newStreams]; a recovery's recoveredEvents lock is only ever taken inside it (lock
     * order at the top of the class).
     */
    private enum class RecoveryPhase {
        /** An attempt is running, or the next one is waiting to start. */
        ATTEMPTING,

        /**
         * The current attempt's subscribing peer connection has received the stream objects from
         * the old one, which is then closed. Before that, the old connection keeps playing through
         * them and a failed attempt leaves them alone.
         */
        SUBSCRIBING_TAKEN_OVER,

        /**
         * The completed recovery has taken its batch of ended and recovered streams. Until then, a
         * stream held at the loss that an offer removes is ended in that batch, never reported
         * recovered (R-100); after it, the removal is the live session's.
         */
        BATCH_TAKEN,

        /**
         * The completed recovery has taken its new streams to announce them; a stream that becomes
         * new after that is the live session's.
         */
        NEW_STREAMS_TAKEN
    }

    /**
     * Everything one recovery needs, captured when the connection was lost: the stream ids the
     * gateway rebuilds the peer connections from, and the remote streams the application holds.
     */
    private class Recovery(
        /** The application's session this recovery belongs to. */
        val session: AppSession,
        val streamsAtLoss: Set<String>,
        /**
         * The remote track ids each stream's object held when the connection was lost: the tracks
         * the application last saw, which a recovered event maps from whichever attempt succeeds.
         */
        val trackIdsAtLoss: Map<String, List<String>>,
        /** When new attempts stop starting, on [clock]: the window measured from the loss. */
        val windowDeadline: Long,
        /**
         * Set when the connection was lost inside the application's connect(), after the reply to
         * setMediaPreferences (R-14): the recovery starts only once connect() has stopped setting
         * the session up and handed it over, then connect() settles with its outcome.
         */
        val handOver: CompletableDeferred<Unit>? = null
    ) {
        lateinit var job: Job

        /**
         * The streams of the lost subscribing peer connection, by mid, that recoverSession asks the
         * gateway for. Read once the loss has been decided, with no lock held (see
         * [onConnectionLost]), and set before [job] starts, which is the only reader.
         */
        var subscribeStreams: List<SubscribeStreamRef> = emptyList()

        /** Completed when the window for starting new attempts has ended. */
        val windowEnded = CompletableDeferred<Unit>()

        /** How the recovery ended; actions the application issued meanwhile are settled by it. */
        val outcome = CompletableDeferred<RecoveryOutcome>()

        /** The error the session ended with, when [outcome] is FAILED because the session is over. */
        @Volatile
        var terminalError: BandwidthRTCError? = null

        /**
         * Completed when the current attempt's connection is lost: its socket closed or failed, or
         * one of its new peer connections failed. Replaced for each attempt.
         */
        @Volatile
        var attemptLost = CompletableDeferred<String>()

        /** Completed when the application calls disconnect() while this recovery runs. */
        val leaveRequested = CompletableDeferred<Unit>()

        /** Remote streams the current attempt's subscribing peer connection brought back. */
        val returnedStreams: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Guards [phase] and [newStreams]; see [RecoveryPhase]. */
        val completionLock = Any()

        /** Where this recovery's completion is. Guarded by [completionLock]. */
        var phase = RecoveryPhase.ATTEMPTING

        /**
         * Recovered-stream events of the current attempt, in arrival order, sent only once the
         * recovery succeeds. Guarded by itself.
         */
        val recoveredEvents = LinkedHashMap<String, StreamRecoveredEvent>()

        /** A reserved close code (4401, 4409) seen on an attempt's socket: the session is over. */
        @Volatile
        var terminalCloseCode: Int? = null

        /**
         * Streams new to the application that the current attempt's subscribing peer connection
         * delivered, in arrival order. Announced only once the recovery succeeds; an attempt that
         * fails takes them away unannounced. Guarded by [completionLock].
         */
        val newStreams = LinkedHashMap<String, RtcStream>()

        /** The completed attempt's republish error that leaves the session up (R-28), if any. */
        @Volatile
        var republishError: BandwidthRTCError? = null

        /** Signalled by a network change, so the next attempt starts without waiting out the pause. */
        val networkChanged = Channel<Unit>(Channel.CONFLATED)
    }

    /**
     * A recovery attempt that ends the recovery at once: the window ended before the attempt's
     * socket opened, or a gateway without recoverSession answered after disconnect() (R-66).
     */
    private class CannotRecoverException(reason: String) : Exception(reason)

    /** The gateway refused to recover the session on this attempt: see [recoveryRefused]. */
    private class RecoveryRefusedException(reason: String) : Exception(reason)

    /**
     * What a refused `recoverSession` does: `{recovered: false}`, or an error reply other than
     * method-not-found (which [runAttempt] answers with an ordinary setup, R-43). A failed attempt
     * like any other: the pause, then the next attempt with the same device id, while the window
     * lasts (R-42). The one place that decides it.
     */
    private fun recoveryRefused(reason: String): Exception = RecoveryRefusedException(reason)

    /** The current attempt's connection was lost: a failed attempt, like any other. */
    private class AttemptLostException(reason: String) : Exception(reason)

    /**
     * How a recovery ended. A connect() made during it waits for this: it returns after RECOVERED
     * and throws after FAILED (R-71). Nothing else waits: app actions fail at once.
     */
    private enum class RecoveryOutcome { RECOVERED, FAILED }

    /**
     * Counts recovery connects across the whole session: `recover=N` and `recoverSession.attempt`
     * rise on every attempt over every loss and never restart, also after a recovery that brought
     * no stream back (R-92, R-105). Only the application's connect() starts a new session, and
     * with it the count again at 1.
     */
    private var recoverAttemptCount = 0

    /** The stream objects handed to the application, by gateway stream id. See [RemoteStreamRegistry]. */
    // Internal only so the device test can set the registry's test hook
    internal val remoteStreams = RemoteStreamRegistry()

    // Restarted by every gateway heartbeat; see onGatewayHeartbeat()
    private var heartbeatWatchdog: Job? = null
    private val heartbeatLock = Any()

    // Overridable so tests can drive network changes without Android's ConnectivityManager
    internal var networkMonitor: NetworkChangeMonitor? = null

    // Makes the signaling client of each connect and recovery attempt, always with this instance's
    // uniqueId. Overridable so tests can see what every client was given.
    internal var signalingClientFactory: (uniqueId: String) -> SignalingClientInterface = { id ->
        SignalingClient(diagnostics = diagnosticsBatcher, uniqueId = id)
    }

    /**
     * The clock the recovery window and the heartbeat watchdog are judged by. Elapsed real time keeps counting while the device sleeps and the process is frozen,
     * unlike a coroutine delay, so a window that ended while the app was suspended is seen as ended
     * when it resumes. Overridable so tests can run it on the scheduler's virtual time.
     */
    internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

    /**
     * Test hook, called on the recovery's coroutine right before the session is marked up again
     * (after a recovery attempt completed). Lets a test lose the
     * connection at exactly that moment, which no suspension point exposes otherwise.
     */
    internal var beforeSessionUp: (() -> Unit)? = null

    /**
     * Test hook, called in disconnect() right after it has decided, under the lifecycle lock,
     * whether the leave goes out on the recovery or on the live session. Lets a test complete a
     * recovery attempt at exactly that instant (R-66), which no suspension point exposes otherwise.
     * It exists only so that test is deterministic; nothing in the SDK sets it.
     */
    internal var afterDisconnectDecided: (() -> Unit)? = null

    /**
     * Test hook, called in onConnectionLost before it takes the lifecycle lock. Lets a test hold
     * WebRTC's thread there, with a failed peer connection already taken for a loss, while another
     * thread handles a socket close, which no suspension point exposes otherwise. It exists only so
     * that test is deterministic; nothing in the SDK sets it.
     */
    @Volatile
    internal var beforeConnectionLostLocked: (() -> Unit)? = null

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
    private class PublishRecord(val id: String, val audio: Boolean, val alias: String?, @Volatile var stream: RtcStream) {
        /**
         * Completed when unpublish() removes this record. A publish() kept across a loss (R-135)
         * then fails with NotConnected, and the recovery no longer offers its stream (R-135 (i)).
         */
        val unpublished = CompletableDeferred<Unit>()
    }

    /**
     * What a publish() whose offer was written, and whose answer was lost with the connection,
     * comes to (R-135): kept for the recovery that loss started, or failed at once.
     */
    private sealed class LostOffer {
        class Kept(val record: PublishRecord, val recovery: Recovery) : LostOffer()
        class Failed(val error: BandwidthRTCError) : LostOffer()
    }

    /** Custom audio device - owns mic capture and remote audio playout. */
    var mixingDevice: MixingAudioDevice? = null
        internal set

    val isConnected: Boolean
        get() = sessionState.value == SessionState.CONNECTED

    /**
     * Set by connect() and requestOutboundConnection(); cleared by a successful hangupConnection()
     * and when the session ends. A subscribe ICE disconnect or failure does not clear it (that starts
     * a recovery instead), and a recovery leaves it as it was before the loss (R-130). It gates
     * nothing and does not say whether a call is up: every gateway offer is applied and answered,
     * and every new stream is shown (VAPI-4678).
     * onStreamAvailable can fire at any time, including just after hangupConnection(): present or
     * hang up every stream. Kept so apps that read it still compile; not deprecated, so an app that
     * treats warnings as errors still builds.
     */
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

    /**
     * Connect to the BRTC platform using a JWT endpoint token.
     *
     * Called while the session is recovering, this starts nothing new: it returns once
     * the session is back by recovery, and throws the terminal error
     * if the session ends instead. [authParams] and [options] are then not used.
     *
     * This call returns once the gateway's first ready has arrived, after [onReady], not when the
     * setup is answered. The session is up from the setup answer, so [isConnected] is true and
     * actions work while it waits. There is no time limit on that wait, as in the JavaScript SDK
     * (R-136).
     *
     * A connection lost before the gateway replies to the setup request fails this call, with no
     * recovery. One lost after that reply and before the ready starts a recovery: this call returns
     * once it has completed and throws if it fails. A close with 4401 or 4409 there ends the
     * session (one terminal [onError]) and this call throws that error (R-14, R-136).
     *
     * [disconnect] before this call has returned makes it throw [BandwidthRTCError.NotConnected].
     */
    suspend fun connect(authParams: RtcAuthParams, options: RtcOptions? = null) {
        Logger.info("BandwidthRTC connect() called")
        val ongoing = recovery
        if (ongoing != null && !ongoing.leaveRequested.isCompleted) {
            Logger.info("connect() during a recovery - waiting for its outcome instead of starting a new session")
            val outcome = select {
                ongoing.outcome.onAwait { it }
                ongoing.leaveRequested.onAwait { RecoveryOutcome.FAILED }
            }
            if (outcome == RecoveryOutcome.FAILED) {
                throw ongoing.terminalError ?: BandwidthRTCError.NotConnected()
            }
            return
        }
        if (isConnected) throw BandwidthRTCError.AlreadyConnected()
        // A new session of the application's: what is still said about an earlier one it left
        // stays unsaid, whatever this one does
        val session = AppSession()
        appSession = session

        // A recovery the application already asked to leave may still be running in the
        // background - stop and wait for it before starting a new session, or its attempt could
        // finish after this one and stomp the signaling/peerConnectionManager fields with a
        // session this call never asked for. Its retained streams belong to that session too.
        recovery?.let { previous ->
            previous.job.cancelAndJoin()
            // A connect() still waiting on that recovery is turned away rather than left hanging
            previous.outcome.complete(RecoveryOutcome.FAILED)
        }
        recovery = null
        recoverAttemptCount = 0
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
            setupReplyReceived = false
            setupLoss = null
        }

        diagnosticsBatcher.start()
        try {
            establishSession()
        } catch (e: Exception) {
            // The socket ended under the request connect() was waiting for, or refused a request
            // because it was ending. Either failure can come before the socket's "close" event is
            // delivered, on another thread, so connect() can see the loss first. It hands it to the
            // same decision the close event makes, with the close code the failure carries:
            // whichever of the two comes first decides (a recovery after the setup reply, a final
            // close for a reserved code, nothing before the reply), and the other finds the
            // decision made and does nothing (R-14)
            val closeCode = (e as? BandwidthRTCError.WebSocketDisconnected)?.closeCode
                ?: (e as? BandwidthRTCError.NotConnected)?.closeCode
            if (closeCode != null) {
                onConnectionLost("socket closed under connect()'s request (code=$closeCode)", closeCode)
            }
            val loss = takeSetupLoss()
            if (loss == null) {
                // A partial failure here would otherwise leave `signaling` (and its open
                // WebSocket/ping loop) behind: isConnected stays false, so every retry
                // reuses that dead client, which immediately throws AlreadyConnected.
                Logger.error("connect() failed, tearing down partial session: ${e.message}")
                cleanupSession()
                // Thrown to the caller only, with no `terminal`/`errorCode`, and not to onError:
                // CONNECT_FAILED is not delivered (see its KDoc).
                throw e
            }
            Logger.info("connect() stopped by a connection lost after the setup reply: ${e.message}")
            settleWithSetupLoss(loss)
            return
        }
        // The session is up from the setup answer; connect() returns at the gateway's first ready,
        // as in the JavaScript SDK. A connection lost before it is recovered here, and
        // disconnect() ends the wait (R-136)
        if (!session.connectSettles.isCompleted) {
            Logger.info("Session set up - waiting for the gateway's ready")
        }
        try {
            session.connectSettles.await()
        } catch (e: CancellationException) {
            // The caller's coroutine was cancelled while this call waited for the ready. The
            // session it set up stays, as a connected one: a loss already handed to this call goes
            // on without it (the recovery would otherwise wait for good to be handed over), and
            // the network is followed as after a connect() that returned
            val loss = takeSetupLoss()
            val terminalError = loss?.terminalError
            if (terminalError != null) {
                endSession(terminalError, BandwidthRTCErrorCode.CONNECTION_CLOSED, loss.session)
            } else if (loss != null) {
                loss.recovery?.handOver?.complete(Unit)
                hasActiveCall = true
                startNetworkMonitor()
            } else if (!session.left) {
                startNetworkMonitor()
            }
            throw e
        }
        val loss = takeSetupLoss()
        if (loss != null) {
            settleWithSetupLoss(loss)
            return
        }
        if (session.left) {
            // disconnect() came before this call returned: the session it set up is gone
            Logger.info("connect() ends: disconnect() was called before the session was ready")
            throw BandwidthRTCError.NotConnected()
        }
        startNetworkMonitor()
    }

    /**
     * connect() has stopped setting the session up: a connection lost from now on is a connected
     * session's (R-14, R-136). Returns what a loss before this started, if anything.
     */
    private fun takeSetupLoss(): SetupLoss? = synchronized(lifecycleLock) {
        setupReplyReceived = false
        setupLoss.also { setupLoss = null }
    }

    /**
     * connect() hands the session over to what a connection lost after the setup reply started
     * (R-14), and settles with its outcome: it returns once the recovery has completed and throws
     * if the recovery fails. A reserved close code (4401, 4409) ends the session at once: the
     * application gets the terminal error, as from a connected session, and connect() throws it.
     */
    private suspend fun settleWithSetupLoss(loss: SetupLoss) {
        val terminalError = loss.terminalError
        if (terminalError != null) {
            endSession(terminalError, BandwidthRTCErrorCode.CONNECTION_CLOSED, loss.session)
            throw terminalError
        }
        val r = loss.recovery ?: throw BandwidthRTCError.NotConnected()
        r.handOver?.complete(Unit)
        val outcome = select {
            r.outcome.onAwait { it }
            r.leaveRequested.onAwait { RecoveryOutcome.FAILED }
        }
        if (outcome == RecoveryOutcome.FAILED) {
            throw r.terminalError ?: BandwidthRTCError.NotConnected()
        }
        // As a connect() that completed: the session has a call flag (R-130) and follows the network
        hasActiveCall = true
        startNetworkMonitor()
    }

    /**
     * Builds a full session (signaling, peer connections, initial SDP) from the stored auth
     * params, for [connect]. A failure here does not itself tear the session down: connect() does.
     */
    private suspend fun establishSession() {
        val authParams = this.authParams ?: throw BandwidthRTCError.NotConnected()
        val options = this.options

        val sig: SignalingClientInterface = signaling
            ?: injectedSignaling?.also { signaling = it }
            ?: signalingClientFactory(uniqueId).also { signaling = it }

        registerEventHandlers(sig)

        Logger.info("Connecting signaling...")
        sig.connect(authParams = authParams, options = options)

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
            val r = recovery
            // A stream the application held at the loss that an offer removes before the
            // recovery's batch is taken (one the recovery brought back included) is ended in that
            // batch, before onReconnected, and never reported recovered (R-100). Its object stays
            // until then, so the batch can report it.
            val endedInBatch = r != null && synchronized(r.completionLock) {
                if (r.phase >= RecoveryPhase.BATCH_TAKEN || streamId !in r.streamsAtLoss) {
                    false
                } else {
                    r.returnedStreams.remove(streamId)
                    synchronized(r.recoveredEvents) {
                        r.recoveredEvents.remove(streamId)
                    }
                    true
                }
            }
            // A call offered during a recovery is announced only once the recovery completes. One
            // that ends before then was never shown: it gets neither onStreamAvailable nor
            // onStreamUnavailable (R-124)
            val unannounced = !endedInBatch && r != null &&
                synchronized(r.completionLock) { r.newStreams.remove(streamId) != null }
            if (endedInBatch) {
                Logger.info("Stream $streamId removed during the recovery - reported ended once it completes")
            } else if (unannounced) {
                Logger.info("Stream $streamId ended before the recovery completed - never announced")
                remoteStreams.remove(streamId)
            } else {
                Logger.info("onStreamUnavailable: $streamId")
                onCallStreamUnavailable(streamId)
                safeCallback("onStreamUnavailable") { onStreamUnavailable?.invoke(streamId) }
                // Disposed only now: the stream object stays valid until the callback has returned
                // (facade contract point 13), as at a recovery's end and at the session's end
                remoteStreams.remove(streamId)
            }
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
        // From here a lost connection is the session's: a recovery (R-14)
        synchronized(lifecycleLock) {
            if (sessionState.value == SessionState.CONNECTING) {
                setupReplyReceived = true
            }
        }
        Logger.debug("setMediaPreferences result: endpoint=${mediaResult.endpointId}, hasPublishOffer=${mediaResult.publishSdpOffer != null}, hasSubscribeOffer=${mediaResult.subscribeSdpOffer != null}")

        mediaResult.publishSdpOffer?.sdpOffer?.let { publishOffer ->
            Logger.debug("Answering initial publish SDP offer...")
            val publishAnswer = pcMgr.answerInitialOffer(sdpOffer = publishOffer, pcType = PeerConnectionType.PUBLISH)
            sig.answerSdp(sdpAnswer = publishAnswer, peerType = "publish")
            Logger.debug("Initial publish SDP answer sent")
        }

        mediaResult.subscribeSdpOffer?.let { subscribeOffer ->
            Logger.debug("Answering initial subscribe SDP offer...")
            // A call already waiting for this device is presented by this first offer, with its
            // caller details beside it (R-103)
            val subscribeAnswer = pcMgr.answerInitialOffer(
                sdpOffer = subscribeOffer.sdpOffer,
                pcType = PeerConnectionType.SUBSCRIBE,
                metadata = subscribeOffer.trackMetadata,
                streamMetadata = subscribeOffer.streamMetadata
            )
            sig.answerSdp(sdpAnswer = subscribeAnswer, peerType = "subscribe")
            Logger.debug("Initial subscribe SDP answer sent")
        }

        val leaving = synchronized(lifecycleLock) {
            if (sessionState.value == SessionState.CONNECTING) {
                // Up from here, while connect() waits for the gateway's ready. setupReplyReceived
                // stays set until connect() returns: a connection lost meanwhile is handed to
                // connect() (R-136)
                sessionState.value = SessionState.CONNECTED
                false
            } else if (setupLoss != null) {
                // The connection was lost after the setup reply: connect() hands the session over
                return
            } else {
                // disconnect() came in while this connect was under way
                true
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
        // onReady is not called here: it comes once, with the gateway's own ready (R-113)
    }

    /**
     * The recovery in progress while the session is down. Null once the session is back, including
     * the moment between it coming back and the recovery finishing (streams being offered again),
     * when application calls act on the live session as usual.
     */
    private fun recoveryInProgress(): Recovery? = recovery?.takeIf { sessionState.value == SessionState.RECOVERING }

    /**
     * Disconnect from the BRTC platform. The session is marked left first: no callback of it starts
     * after that. Launched from a callback without being waited for, this takes effect when it
     * runs, so callbacks already under way may be delivered first (R-78).
     */
    suspend fun disconnect() {
        Logger.info("BandwidthRTC disconnect() called")
        // First: a callback of this session still being delivered, on this thread or another, is
        // the last one
        appSession.left = true
        // A connect() still waiting for the gateway's ready fails with NotConnected (R-136 (g))
        appSession.connectSettles.complete(Unit)
        // Decided and marked under lifecycleLock, where a completed attempt marks the session up:
        // either the recovery sees the leave before it marks the session up and delivers it on its
        // socket, or the session is already up and the leave goes out below. Exactly one leave,
        // whatever the instant (R-66).
        val r = synchronized(lifecycleLock) {
            recoveryInProgress()?.also { it.leaveRequested.complete(Unit) }
        }
        afterDisconnectDecided?.invoke()
        if (r != null) {
            // The session is recovering. Local media stops now and this returns at once (nothing
            // is waiting: an action made during a recovery has already failed). The attempts go on quietly in
            // what is left of the window, so the leave can be delivered once a recoverSession is
            // answered recovered; nothing is rebuilt for it, and a recovery that fails ends
            // quietly (R-66, R-67, R-115). A connect() meanwhile stops them (R-114).
            val records = publishRecords.toList()
            publishRecords.clear()
            for (record in records) {
                mediaCall("remove a published stream's local tracks") { peerConnectionManager?.removeLocalTracks(record.id) }
            }
            // The leave needs the socket, not the media: the peer connections (the old subscribing
            // one still playing included) and the audio device are released now, with the return,
            // restoring the audio mode from before connect() and clearing the communication
            // device, as at every session end (R-129). An attempt still running reads
            // the media only to rebuild, which it no longer does.
            // The stream objects first: they were made by the media factory releaseMedia() disposes,
            // and one disposed after its factory crashes the app. The recovery, which would have
            // disposed them once answered, finds none left.
            for (container in remoteStreams.takeAll()) {
                RemoteStreamRegistry.disposeContainer(container)
            }
            releaseMedia()
            Logger.info("Disconnect requested during recovery - leaving once the session is back")
            return
        }
        publishRecords.clear()
        // A recovery that has brought the session back but not yet finished ends with it: actions
        // it still holds are turned away, and a later connect() does not wait for it
        recovery?.leaveRequested?.complete(Unit)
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
        endCallStatsTraces("session cleanup")

        // 1. Disconnect signaling first: the leave goes out before any media is touched, so nothing
        // the media layer throws can stop it, and no SDP offer arrives during the teardown. It sends
        // the final diagnostics batch before closing the socket.
        signaling?.disconnect()
        signaling = null
        diagnosticsBatcher.stop()

        // 2. The stream objects, while the media factory that made them is still alive, then the
        // peer connections and the audio device they use. A release that fails reaches the caller,
        // after both were tried (releaseMedia)
        remoteStreams.clear()
        try {
            releaseMedia()
        } finally {
            hasActiveCall = false
        }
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
        val finalRead = synchronized(inCallTraceLock) {
            if (activeCallStreamIds.remove(streamId) && activeCallStreamIds.isEmpty()) {
                stopInCallStatsTraceLocked("call ended", useStashedStats = true)
            } else {
                null
            }
        }
        // Started with no lock held: see stopInCallStatsTraceLocked
        finalRead?.invoke()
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
        val finalRead = synchronized(inCallTraceLock) { stopInCallStatsTraceLocked(reason, useStashedStats) }
        finalRead?.invoke()
    }

    /**
     * Stops the in-call trace; called with [inCallTraceLock] held. Returns the final read for the
     * caller to start once it has released every lock, or null when there is none to make. The read
     * calls into WebRTC, which waits for WebRTC's own thread, and that thread takes this lock when
     * a call starts or ends: a read started under the lock could wait for it for good (the lock
     * rule at the top of the class).
     */
    private fun stopInCallStatsTraceLocked(reason: String, useStashedStats: Boolean): (() -> Unit)? {
        activeCallStreamIds.clear()
        val stashed = if (useStashedStats) preOfferInCallStats else null
        preOfferInCallStats = null
        val job = inCallStatsTraceJob ?: return null
        val baseline = lastInCallTracedStats
        val pcManager = peerConnectionManager
        job.cancel()
        inCallStatsTraceJob = null
        lastInCallTracedStats = null
        if (stashed != null) {
            Logger.debug("Final in-call stats ($reason): $stashed")
            return null
        }
        return {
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
        // Both are released whatever the first one throws; the first failure then reaches the caller
        // (disconnect() or connect()), as at every session end the application asked for (R-129),
        // once nothing else is left to do: the leave has gone out or been asked for already
        var failure: Exception? = null
        try {
            pcMgrToRelease?.cleanup()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
        }
        try {
            mixingToRelease?.release()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = failure ?: e
        }
        if (failure != null) {
            throw failure
        }
    }

    /**
     * Publish local audio. Adds local tracks, then creates a client-initiated offer sent via offerSdp.
     *
     * Fails at once with [BandwidthRTCError.NotConnected] during a session recovery. One already in
     * flight when the connection is lost (still waiting for the publishing connection, say) fails
     * too and is never sent later, also when its wait outlasts the reconnection: it throws
     * [BandwidthRTCError.NotConnected], or [BandwidthRTCError.PublishFailed] when the connection it
     * was adding its track to was closed under it, and leaves nothing published. It never adds a
     * track to, or makes an offer on, the reconnection's new publishing connection. One still in
     * progress when [disconnect] releases the media throws [BandwidthRTCError.PublishFailed] too.
     * Both are intended: the error's message says which step met the closed or released media.
     *
     * One whose offer had already been sent when the connection was lost, and whose answer was lost
     * with it, is kept (R-135): its stream is presented and published again by the recovery, and
     * this call returns that stream once the recovery has completed. It fails once instead: with
     * the terminal error if the session ends for good, with [BandwidthRTCError.NotConnected] on
     * [disconnect] or if the stream is unpublished meanwhile, or with the republish error if the
     * session came back but the stream could not be offered again. Its media is then released.
     */
    suspend fun publish(audio: Boolean = true, alias: String? = null): RtcStream {
        Logger.info("BandwidthRTC publish() called audio=$audio alias=$alias")
        rejectWhileRecovering("publish")
        val session = appSession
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
        var kept: LostOffer.Kept? = null
        val stream = publishMutex.withLock {
            // Still on the connection this publish() started on? The wait above polls a flag that a
            // reconnection's new publishing connection sets too, so a publish() that was waiting when
            // the connection was lost can get here after the session is back, or during the
            // recovery while waiting for this lock. It fails then, before any step on a peer
            // connection: nothing is added to the new connection and no offer is made on it.
            if (signaling !== signalingClient || !isConnected) {
                Logger.info("publish() across a lost connection: not sent")
                throw BandwidthRTCError.NotConnected()
            }
            val mediaStream = pcManager.addLocalTracks(audio = audio)

            var offerAttempted = false
            val result = try {
                val localOffer = pcManager.createPublishOffer()
                Logger.debug("Created publish offer with local tracks")
                offerAttempted = true
                signalingClient.offerSdp(sdpOffer = localOffer, peerType = "publish")
            } catch (e: Exception) {
                // Written, and its answer lost with the connection: the socket's end failed the
                // request. Kept for the recovery that loss starts, or failed at once (R-135)
                if (e is BandwidthRTCError.WebSocketDisconnected) {
                    when (val lostOffer = decideLostOffer(e, session, signalingClient, mediaStream, audio, alias)) {
                        is LostOffer.Kept -> {
                            kept = lostOffer
                            return@withLock null
                        }
                        is LostOffer.Failed -> {
                            mediaCall("release a stream whose publish() ended with the session") { pcManager.removeLocalTracks(mediaStream.id) }
                            throw lostOffer.error
                        }
                        null -> Unit
                    }
                }
                // Refused because the connection was lost before the offer went out (the closed
                // client refuses a request with NotConnected and writes nothing, or the offer
                // could not even be made after the loss): nothing stays published, so a later
                // recovery neither presents nor republishes the stream (R-117 (f)).
                val lost = signaling !== signalingClient || !isConnected
                val neverSent = e is BandwidthRTCError.NotConnected || (!offerAttempted && lost)
                if (e !is CancellationException && neverSent) {
                    mediaCall("take back a stream whose offer never went out") { pcManager.removeLocalTracks(mediaStream.id) }
                }
                throw e
            }
            Logger.debug("Server answered publish offer")

            pcManager.applyPublishAnswer(remoteAnswer = result.sdpAnswer)
            Logger.debug("Publish SDP exchange complete")

            val mediaTypes = mutableListOf<MediaType>()
            if (audio) mediaTypes.add(MediaType.AUDIO)

            val published = try {
                // Reads the stream object's id from WebRTC, which throws IllegalStateException once
                // the object is disposed: disconnect() releases the media (cleanup() disposes the
                // published streams) and does not wait for a publish() finishing its renegotiation.
                // Given as the documented error, never as a raw one; nothing is published
                RtcStream(mediaStream = mediaStream, mediaTypes = mediaTypes, alias = alias)
            } catch (e: IllegalStateException) {
                throw BandwidthRTCError.PublishFailed("The media was released while publishing: ${e.message}")
            }
            // Recorded under the lock, where a recovery reads the published streams
            publishRecords.add(PublishRecord(id = published.streamId, audio = audio, alias = alias, stream = published))
            published
        }

        val keptPublish = kept
        if (stream == null && keptPublish != null) {
            return awaitKeptPublish(keptPublish)
        }
        checkNotNull(stream)
        Logger.info("Published stream ${stream.streamId}")
        return stream
    }

    /**
     * A publish() whose offer was written and whose answer was lost with the connection (R-135).
     * The socket's end failed the request, possibly before its close event was delivered: the loss
     * is decided here as that event would decide it, whichever comes first (R-14). Then, under
     * [lifecycleLock]: a recovery of this publish()'s session keeps the stream, recorded as
     * published, so the recovery presents and republishes it like any other; a session the
     * application left fails it with NotConnected, and one that ended for good with its terminal
     * error. Null for anything else (the request fails as before). Called under the publish lock.
     */
    private fun decideLostOffer(
        e: BandwidthRTCError.WebSocketDisconnected,
        session: AppSession,
        signalingClient: SignalingClientInterface,
        mediaStream: MediaStream,
        audio: Boolean,
        alias: String?
    ): LostOffer? {
        val closeCode = e.closeCode
        if (closeCode != null && signaling === signalingClient) {
            onConnectionLost("socket closed under publish()'s offer (code=$closeCode)", closeCode)
        }
        val mediaTypes = if (audio) listOf(MediaType.AUDIO) else emptyList()
        synchronized(lifecycleLock) {
            val r = recovery
            if (sessionState.value == SessionState.RECOVERING && r != null && r.session === session &&
                !r.leaveRequested.isCompleted && !session.left
            ) {
                val stream = try {
                    RtcStream(mediaStream = mediaStream, mediaTypes = mediaTypes, alias = alias)
                } catch (e: IllegalStateException) {
                    // The media was released meanwhile: nothing to keep
                    return null
                }
                val record = PublishRecord(id = stream.streamId, audio = audio, alias = alias, stream = stream)
                publishRecords.add(record)
                Logger.info("publish() of ${record.id}: offer written, answer lost with the connection - kept for the recovery")
                return LostOffer.Kept(record, r)
            }
            if (session.left) {
                return LostOffer.Failed(BandwidthRTCError.NotConnected())
            }
            val ended = session.endError ?: setupLoss?.takeIf { it.session === session }?.terminalError
            if (ended != null) {
                return LostOffer.Failed(ended)
            }
        }
        return null
    }

    /**
     * Waits, outside the publish lock, for the recovery a kept publish() belongs to (R-135). It
     * completes with the stream once that recovery has completed with the stream republished. It
     * fails once: with NotConnected on disconnect() or when the stream is unpublished meanwhile,
     * with the terminal error when the session ends for good, or with the republish error when the
     * session came back but the stream could not be offered again. On failure the stream is no
     * longer published and its media is released.
     */
    private suspend fun awaitKeptPublish(kept: LostOffer.Kept): RtcStream {
        val r = kept.recovery
        val record = kept.record
        val failure: BandwidthRTCError? = try {
            select {
                record.unpublished.onAwait { BandwidthRTCError.NotConnected() }
                r.leaveRequested.onAwait { BandwidthRTCError.NotConnected() }
                r.outcome.onAwait { outcome ->
                    if (outcome == RecoveryOutcome.FAILED) {
                        r.terminalError ?: BandwidthRTCError.NotConnected()
                    } else {
                        r.republishError
                    }
                }
            }
        } catch (e: CancellationException) {
            // The caller stopped waiting: nothing is left published without a handle
            publishRecords.remove(record)
            mediaCall("release a kept publish's stream") { peerConnectionManager?.removeLocalTracks(record.id) }
            throw e
        }
        if (failure != null) {
            Logger.info("publish() of ${record.id} kept across the loss fails: ${failure.message}")
            publishRecords.remove(record)
            mediaCall("release a kept publish's stream") { peerConnectionManager?.removeLocalTracks(record.id) }
            throw failure
        }
        Logger.info("publish() of ${record.id} kept across the loss completes: republished by the recovery")
        return record.stream
    }

    /** Removes a stream's record; a publish() kept across a loss for it then fails (R-135 (i)). */
    private fun removePublishRecord(streamId: String): Boolean {
        val removed = publishRecords.filter { it.id == streamId }
        publishRecords.removeAll(removed.toSet())
        for (record in removed) {
            record.unpublished.complete(Unit)
        }
        return removed.isNotEmpty()
    }

    /**
     * Unpublish a previously published stream. The stream's media is released at once, then the
     * change is renegotiated with the gateway.
     *
     * Always succeeds locally. During a session recovery it only releases the media, at once, and
     * returns. One already in flight when the connection is lost releases the media too and returns
     * normally; its renegotiation is never sent, also when its wait outlasts the reconnection. On a
     * live session, a renegotiation the gateway does not answer throws
     * [BandwidthRTCError.PublishFailed]; the media is released all the same.
     */
    suspend fun unpublish(stream: RtcStream) {
        Logger.info("BandwidthRTC unpublish() called: ${stream.streamId}")
        if (recoveryInProgress() != null) {
            // Released at once rather than queued: the next recovery attempt then no longer
            // presents the stream, and there is nothing to renegotiate away afterwards
            removePublishRecord(stream.streamId)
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
            removePublishRecord(stream.streamId)
            Logger.info("unpublish() called after disconnect; dropped local record for ${stream.streamId}")
            return
        }

        if (!removePublishRecord(stream.streamId)) {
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
                // As in publish(): the wait may end on a reconnection's new publishing connection.
                // The stream is already released; no offer is made on the new connection
                if (signaling !== signalingClient || !isConnected) {
                    Logger.info("unpublish() across a lost connection: released ${stream.streamId} locally, nothing sent")
                    return
                }
                val localOffer = pcManager.createPublishOffer()
                val result = signalingClient.offerSdp(sdpOffer = localOffer, peerType = "publish")
                pcManager.applyPublishAnswer(remoteAnswer = result.sdpAnswer)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (signaling !== signalingClient || !isConnected) {
                // In flight when the connection was lost: the stream is released and nothing is
                // sent, as for an unpublish() made during the recovery. unpublish() always
                // succeeds locally; the recovery presents the streams still published
                Logger.info("unpublish() across a lost connection: released ${stream.streamId} locally (${e.message})")
                return
            }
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
        if (recoveryInProgress() != null) {
            // Nothing is kept during a recovery (R-63): the tone is not played now or later.
            // No throw, as with no session at all.
            Logger.warn("Not connected: recovering - DTMF $tone dropped")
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
        rejectWhileRecovering("requestOutboundConnection")
        val sig = signaling
        if (sig == null || !isConnected) throw BandwidthRTCError.NotConnected()
        hasActiveCall = true
        return sig.requestOutboundConnection(id = id, type = type)
    }

    /** Hang up a connection. */
    suspend fun hangupConnection(endpoint: String, type: EndpointType): HangupResult {
        Logger.info("hangupConnection called (endpoint=$endpoint, type=$type)")
        rejectWhileRecovering("hangupConnection")
        val sig = signaling
        if (sig == null || !isConnected) throw BandwidthRTCError.NotConnected()
        val result = sig.hangupConnection(endpoint = endpoint, type = type)
        Logger.info("hangupConnection succeeded (result=${result.result}) — clearing active call")
        hasActiveCall = false
        return result
    }

    /** Accept an inbound call that is waiting (not auto-accepted). */
    suspend fun acceptStream() {
        Logger.info("BandwidthRTC acceptStream() called")
        rejectWhileRecovering("acceptStream")
        val sig = signaling
        if (sig == null || !isConnected) throw BandwidthRTCError.NotConnected()
        sig.acceptStream()
    }

    /** Decline an inbound call that is waiting (not auto-accepted). */
    suspend fun declineStream() {
        Logger.info("BandwidthRTC declineStream() called")
        rejectWhileRecovering("declineStream")
        val sig = signaling
        if (sig == null || !isConnected) throw BandwidthRTCError.NotConnected()
        sig.declineStream()
    }

    /** Set the SDK log level. */
    fun setLogLevel(level: LogLevel) {
        Logger.level = level
    }

    /**
     * Gateway `sdpOffer`s received and not yet applied and answered, on any socket of this
     * instance. A recovery is complete only once this is 0 (R-102).
     */
    private val offersInProgress = MutableStateFlow(0)

    /**
     * [recoverySocket] marks a recovery attempt's socket. A gateway `ready` on it is forwarded only
     * if the session has had none yet (its first connection was lost before its ready): a
     * recovered session is the same session, and onReady fires once per session.
     */
    private fun registerEventHandlers(signaling: SignalingClientInterface, recoverySocket: Boolean = false) {
        // The application's session this socket serves: its ready is that session's (R-113)
        val session = appSession
        signaling.onEvent("sdpOffer") { data ->
            Logger.info("Signaling event: sdpOffer")
            if (recovery?.leaveRequested?.isCompleted == true) {
                // The application has left; the socket is only kept for the leave (R-115)
                Logger.info("sdpOffer after disconnect() during a recovery - not applied")
                return@onEvent
            }
            // Counted from arrival, before the launch, so a recovery that checks right after the
            // offer came in sees it (R-102). Released on completion rather than in a finally: a
            // coroutine cancelled before it starts never runs its body, and would hold the count.
            offersInProgress.update { it + 1 }
            scope.launch {
                // Answered on the client the offer came on, never on one a later attempt installed
                handleSdpOffer(data, signaling)
            }.invokeOnCompletion {
                offersInProgress.update { it - 1 }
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
            if (session.left || session !== appSession) {
                Logger.info("ready after disconnect() was called - not forwarded")
                return@onEvent
            }
            // Once per session, at the gateway's first ready on whichever socket brings it: the
            // first connect's, or a recovery connect's when the first connection was lost before
            // its ready (R-113). A repeat, such as the ready a recovery connect brings once the
            // session is back, changes nothing (R-108).
            if (!session.readyDelivered.compareAndSet(false, true)) {
                if (recoverySocket) {
                    Logger.info("ready on a recovery socket - not forwarded, the session already had its ready")
                } else {
                    Logger.info("ready again on the same session - not forwarded")
                }
                return@onEvent
            }
            safeCallback("onReady") { onReady?.invoke(metadata) }
            // connect() returns at the session's first ready, after onReady (R-136)
            session.connectSettles.complete(Unit)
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
            if (r != null) {
                // An attempt's socket: the attempt fails on the close,
                // and a reserved code then ends the recovery
                if (closeCode != null && closeCode in TERMINAL_CLOSE_CODES) {
                    r.terminalCloseCode = closeCode
                }
                r.attemptLost.complete("socket closed (code=$closeCode)")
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
        val session: AppSession
        // Inside connect(), after the reply to setMediaPreferences, while it sends its answers or
        // waits for the gateway's ready: the session's loss too (R-14, R-136), handed over by
        // connect() once it stops setting the session up. Before that reply, connect() fails on
        // its own.
        val duringSetup: Boolean
        beforeConnectionLostLocked?.invoke()
        synchronized(lifecycleLock) {
            val state = sessionState.value
            duringSetup = (state == SessionState.CONNECTING || state == SessionState.CONNECTED) &&
                setupReplyReceived && setupLoss == null
            if (sessionState.value != SessionState.CONNECTED && !duringSetup) {
                Logger.info("Connection lost ($reason) while ${sessionState.value} - nothing to recover")
                return
            }
            lostSignaling = signaling
            signaling = null
            pcMgr = peerConnectionManager
            session = appSession
            if (terminal) {
                sessionState.value = SessionState.CLOSED
                r = null
                if (duringSetup) {
                    setupLoss = SetupLoss(
                        recovery = null,
                        terminalError = markTerminal(
                            BandwidthRTCError.ConnectionFailed("WebSocket closed with code $closeCode"),
                            BandwidthRTCErrorCode.CONNECTION_CLOSED
                        ),
                        session = session
                    )
                }
            } else {
                sessionState.value = SessionState.RECOVERING
                val windowMs = options?.recoveryWindowMs ?: RtcOptions().recoveryWindowMs
                r = Recovery(
                    session = session,
                    streamsAtLoss = remoteStreams.streamIds(),
                    trackIdsAtLoss = remoteStreams.attachedTrackIds(),
                    windowDeadline = clock() + windowMs,
                    handOver = if (duringSetup) CompletableDeferred() else null
                )
                // Started below, once the old peer connections are closed
                r.job = scope.launch(start = CoroutineStart.LAZY) { runRecovery(r) }
                recovery = r
                if (duringSetup) {
                    setupLoss = SetupLoss(recovery = r, terminalError = null, session = session)
                }
            }
        }
        if (duringSetup) {
            // A connect() waiting for the gateway's ready settles with what this loss starts (R-136)
            session.connectSettles.complete(Unit)
        }
        if (r != null) {
            // Read with no lock held (the lock rule at the top of the class): reading the remote
            // description waits for WebRTC's signaling thread, which takes the lifecycle lock above
            // when it reports a failed peer connection.
            // A socket close and a failed peer connection arriving together would otherwise wait
            // for each other for good, and connect() and disconnect() behind them. Reading it here
            // rather than under the lock changes nothing: the lock never kept the description from
            // changing, and the socket that offered it is gone. Guarded: the recovery has to start
            // whatever the media layer throws
            r.subscribeStreams = mediaCall("read the streams of the lost subscribing connection", emptyList()) {
                pcMgr?.remoteStreamRefs() ?: emptyList()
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
            if (duringSetup) {
                // connect() ends the session and throws, once it stops setting the session up
                return
            }
            endSession(
                BandwidthRTCError.ConnectionFailed("WebSocket closed with code $closeCode"),
                BandwidthRTCErrorCode.CONNECTION_CLOSED,
                session
            )
            return
        }

        // The subscribing peer connection is retired, not closed: its tracks keep playing from the
        // application's stream objects until a new one has delivered their replacements (facade
        // contract point 7). The factory, the audio device and the captured local tracks stay for
        // the new peer connections, so those stream objects are never freed during a recovery.
        // Guarded: the recovery has to start whatever the media layer throws here
        mediaCall("close the lost connection's peer connections") { pcMgr?.closePeerConnections(retainSubscribing = true) }
        r.job.start()
    }

    /**
     * Waits until [clock] reaches [deadline]. Checked at least every [WALL_CLOCK_TICK_MS], so a
     * deadline that passed while the process was frozen is noticed soon after it resumes, where a
     * plain delay would still be counting the time the process slept.
     */
    private suspend fun awaitWallClock(deadline: Long) {
        while (true) {
            val remaining = deadline - clock()
            if (remaining <= 0) {
                return
            }
            delay(minOf(remaining, WALL_CLOCK_TICK_MS))
        }
    }

    private fun windowExpired(r: Recovery): Boolean = r.windowEnded.isCompleted || clock() >= r.windowDeadline

    /**
     * Recovers the session: one attempt at a time, a pause between a failed attempt and the next,
     * and new attempts only while the window lasts. An attempt in flight when the window ends is
     * allowed to finish once its socket is open. A session that is not recovered ends: there is no
     * other way back, and never a new device id.
     *
     * What follows a completed attempt runs outside the attempt's error handling: once the session
     * is back, nothing that throws is a failed attempt, so it can neither discard what the fields
     * hold by then (the application may have connected a new session from a callback) nor start
     * another attempt. An exception from it goes to the scope's handler.
     */
    private suspend fun runRecovery(r: Recovery) {
        // A loss inside connect() (R-14): nothing starts until connect() has stopped setting the
        // session up, so no attempt races its last setup steps
        r.handOver?.await()
        // Once per loss, before any attempt; here rather than in onConnectionLost so it always
        // precedes what the attempts report, and an application callback cannot hold up the loss
        // handling. Not after disconnect()
        if (!r.session.left) {
            safeCallback("onReconnecting") { onReconnecting?.invoke() }
        }
        val windowMs = options?.recoveryWindowMs ?: RtcOptions().recoveryWindowMs
        val intervalMs = options?.recoveryAttemptIntervalMs ?: RtcOptions().recoveryAttemptIntervalMs
        val window = scope.launch {
            awaitWallClock(r.windowDeadline)
            r.windowEnded.complete(Unit)
        }
        var sessionBack = false
        // The last attempt's failure: the terminal error if the window ends without a recovery
        var lastFailure: Exception? = null
        try {
            var giveUp = false
            while (true) {
                val attempt = ++recoverAttemptCount
                Logger.info("Recovery attempt $attempt")
                try {
                    recoverOnce(r, attempt)
                    // Still part of the attempt, with the session still recovering: the published
                    // streams offered again and the gateway's round of offers (R-102). A loss
                    // meanwhile fails this attempt of the same recovery (R-125), and actions are
                    // still refused (R-117).
                    r.republishError = completeAttempt(r)
                    beforeSessionUp?.invoke()
                    if (!markSessionUpAfterAttempt(r)) {
                        // Lost between the attempt completing and the session being marked up: the
                        // close was ignored as part of the recovery, so it fails the attempt here
                        throw AttemptLostException("the connection was lost as the attempt completed")
                    }
                    sessionBack = true
                    break
                } catch (e: CancellationException) {
                    discardAttempt()
                    throw e
                } catch (e: CannotRecoverException) {
                    Logger.warn("Recovery attempt $attempt ends the recovery: ${e.message}")
                    discardAttempt()
                    lastFailure = e
                    giveUp = true
                } catch (e: Exception) {
                    // A refusal before the upgrade (a bad token, a device conflict, a server going away),
                    // a connection lost before the reply, or new peer connections that did not
                    // connect: a failed attempt like any other. The window, not the cause, stops
                    // retries.
                    Logger.warn("Recovery attempt $attempt failed: ${e.message}")
                    discardAttempt()
                    lastFailure = e
                }
                val terminalCode = r.terminalCloseCode
                if (terminalCode != null) {
                    Logger.error("Close code $terminalCode during recovery is reserved for a session that cannot continue")
                    failRecovery(
                        r,
                        BandwidthRTCError.ConnectionFailed("WebSocket closed with code $terminalCode"),
                        BandwidthRTCErrorCode.CONNECTION_CLOSED
                    )
                    return
                }
                if (giveUp) {
                    break
                }
                if (windowExpired(r)) {
                    // An attempt that was open when the window ended and then failed: the session
                    // ends at once, with no pause and no further attempt (R-47)
                    Logger.warn("Recovery window of ${windowMs}ms has ended")
                    break
                }
                // A new network becoming available during the pause starts the next attempt
                // straight away (R-83).
                withTimeoutOrNull(intervalMs) { r.networkChanged.receive() }
                if (windowExpired(r)) {
                    Logger.warn("Recovery window of ${windowMs}ms has ended")
                    break
                }
            }
        } finally {
            window.cancel()
        }
        if (sessionBack) {
            onRecovered(r)
        } else {
            onNotRecovered(r, lastFailure)
        }
    }

    /**
     * Completes an attempt whose peer connections are connected, while the session still reads
     * recovering: the published streams are offered again, then the recovery waits until no
     * gateway offer of its round is waiting or being applied (R-102, as the JavaScript SDK: the
     * gateway sends one right after our answers when a call came in while the connection was down).
     * No timeout of its own: each offer ends with its answerSdp reply or that request's timeout.
     * A loss of the attempt's connection meanwhile fails the attempt (R-125); disconnect() does not
     * wait. Returns the republish error that leaves the session up (R-28), or null.
     */
    private suspend fun completeAttempt(r: Recovery): BandwidthRTCError? = coroutineScope {
        val lost = r.attemptLost
        val work = async {
            val republishError = if (r.leaveRequested.isCompleted) {
                null
            } else {
                republishAfterSessionBack(r)
            }
            val idle = async { offersInProgress.first { it == 0 } }
            select<Unit> {
                idle.onAwait { }
                r.leaveRequested.onAwait { idle.cancel() }
            }
            republishError
        }
        select {
            work.onAwait { it }
            lost.onAwait { reason ->
                work.cancel()
                throw AttemptLostException("the attempt's connection was lost as it completed: $reason")
            }
        }
    }

    /**
     * Marks the session up after a completed attempt, unless the attempt's connection was lost in
     * the meantime. Decided under [lifecycleLock], against a loss that [onConnectionLost] only sees
     * once the state is CONNECTED, so a loss is either a failed attempt here or a new loss there,
     * never neither. Left as it is when the application has asked to leave.
     */
    private fun markSessionUpAfterAttempt(r: Recovery): Boolean = synchronized(lifecycleLock) {
        if (r.attemptLost.isCompleted) {
            return@synchronized false
        }
        if (!r.leaveRequested.isCompleted) {
            sessionState.value = SessionState.CONNECTED
        }
        true
    }

    /**
     * One recovery connect: same uniqueId, recover=N, recoverSession first, then new peer
     * connections, complete once both are connected. The connection of the attempt
     * being lost at any point before that fails it.
     */
    private suspend fun recoverOnce(r: Recovery, attempt: Int) {
        val lost = CompletableDeferred<String>()
        r.attemptLost = lost
        coroutineScope {
            val work = async { runAttempt(r, attempt) }
            select {
                work.onAwait { }
                lost.onAwait { reason ->
                    work.cancel()
                    throw AttemptLostException("the attempt's connection was lost: $reason")
                }
            }
        }
    }

    private suspend fun runAttempt(r: Recovery, attempt: Int) {
        val authParams = this.authParams ?: throw BandwidthRTCError.NotConnected()

        val sig: SignalingClientInterface = injectedSignaling ?: signalingClientFactory(uniqueId)
        signaling = sig
        registerEventHandlers(sig, recoverySocket = true)
        // An attempt whose socket has not opened when the window ends is abandoned, and the session
        // ends at once. Once the socket is open the attempt is never abandoned: it
        // runs to the recoverSession reply however long the server takes.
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

        // The two offers to answer on the new peer connections: recoverSession's, or, from a gateway
        // that does not know recoverSession, those of an ordinary setup on this same socket (R-43)
        // Read per attempt, so a stream unpublished during the recovery is not presented. Under the
        // publish lock: a publish() whose offer was written when the connection was lost decides
        // under it whether its stream is kept, so a kept one is presented on every attempt (R-135)
        val publishStreamIds = publishMutex.withLock { publishRecords.map { it.id } }
        val (publishOffer, subscribeOffer) = try {
            val result = sig.recoverSession(
                RecoverSessionParams(
                    attempt = attempt,
                    publishStreamIds = publishStreamIds,
                    subscribeStreams = r.subscribeStreams,
                    // The value this session's setMediaPreferences carried (R-116)
                    autoAccept = options?.autoAccept ?: true
                )
            )
            if (!result.recovered) {
                throw recoveryRefused(result.reason ?: "not recovered")
            }
            if (r.leaveRequested.isCompleted) {
                // The application called disconnect() during the recovery: the session is back
                // only to be left. No new peer connections and no answers; the leave goes out on
                // this socket now that the gateway has answered recovered (R-66).
                Logger.info("Session recovered after disconnect() - leaving without rebuilding it")
                return
            }
            result.publishSdpOffer to result.subscribeSdpOffer
        } catch (e: BandwidthRTCError.RpcError) {
            if (e.code != JSON_RPC_METHOD_NOT_FOUND) {
                throw recoveryRefused("recoverSession rejected: ${e.message}")
            }
            // A gateway from before session recovery (an older server version): set this socket
            // up as a first connect would, with the same id. For the application it is a recovery
            // that brought no call back (R-105): its call streams are reported ended once the
            // session is up, no error, and the gateway's ready for this setup is not forwarded
            // (R-108; this is a recovery socket).
            if (r.leaveRequested.isCompleted) {
                // Only the leave is owed, and this gateway knows no recovered session to leave: no
                // setup and no leave. The socket is closed bare, which every gateway version
                // handles, and the attempts stop, with no callback.
                Logger.info("The gateway does not know recoverSession and disconnect() was called - closing without a leave")
                throw CannotRecoverException("recoverSession unknown to the gateway after disconnect()")
            }
            Logger.info("The gateway does not know recoverSession - setting this connection up as a new session of the same device")
            val prefs = sig.setMediaPreferences(autoAccept = options?.autoAccept ?: true)
            prefs.publishSdpOffer to prefs.subscribeSdpOffer
        } catch (e: BandwidthRTCError.InvalidToken) {
            throw recoveryRefused("recoverSession rejected: ${e.message}")
        }

        // Read only now: until the rebuild an attempt needs only its socket, and a disconnect()
        // during the recovery has already released the media (R-129)
        val pcMgr = peerConnectionManager
        if (r.leaveRequested.isCompleted) {
            Logger.info("disconnect() before the rebuild - leaving on this socket without one")
            return
        }
        if (pcMgr == null) {
            throw BandwidthRTCError.NotConnected()
        }

        // The rebuild, raced against disconnect(): once the app has left, the leave goes out on
        // this socket at once rather than after the new peers are built (R-66). A leave that
        // wins cancels the rebuild; the recovery then ends with the leave and nothing rebuilt.
        val rebuilt = coroutineScope {
            val rebuild = async {
                try {
                    // New peer connections, never an ICE restart: the old DTLS keys belong to the
                    // connection that was lost. The gateway stays the offerer.
                    pcMgr.setupPublishingPeerConnection()
                    pcMgr.setupSubscribingPeerConnection()
                    publishOffer?.sdpOffer?.let { offer ->
                        val answer = pcMgr.answerInitialOffer(sdpOffer = offer, pcType = PeerConnectionType.PUBLISH)
                        // A native SDP step cannot be interrupted: nothing goes out once the app has left
                        ensureActive()
                        sig.answerSdp(sdpAnswer = answer, peerType = "publish")
                    }
                    try {
                        subscribeOffer?.sdpOffer?.let { offer ->
                            // With the details of any call it presents (R-26)
                            val answer = pcMgr.answerInitialOffer(
                                sdpOffer = offer,
                                pcType = PeerConnectionType.SUBSCRIBE,
                                metadata = subscribeOffer.trackMetadata,
                                streamMetadata = subscribeOffer.streamMetadata
                            )
                            ensureActive()
                            sig.answerSdp(sdpAnswer = answer, peerType = "subscribe")
                        }
                    } finally {
                        // Applying the new subscribe offer delivered its tracks, and each was added to its
                        // stream object before the old one came out. Whatever still holds a track of the old
                        // connection was not brought back; it is emptied, then the old connection is closed.
                        remoteStreams.detachAllExcept(r.returnedStreams)
                        mediaCall("close the retired subscribing connection") { pcMgr.closeRetiredSubscribing() }
                        synchronized(r.completionLock) {
                            if (r.phase == RecoveryPhase.ATTEMPTING) {
                                r.phase = RecoveryPhase.SUBSCRIBING_TAKEN_OVER
                            }
                        }
                    }
                    // The recovery is complete when both new peer connections are connected. The local
                    // streams are offered again after that, outside the attempt.
                    pcMgr.waitForIceConnected()
                } catch (e: Exception) {
                    if (e is CancellationException || !r.leaveRequested.isCompleted) {
                        throw e
                    }
                    // disconnect() released the media under the rebuild (R-129): not a failed
                    // attempt; the leave below wins
                    awaitCancellation()
                }
            }
            select<Boolean> {
                rebuild.onAwait { true }
                r.leaveRequested.onAwait {
                    rebuild.cancel()
                    false
                }
            }
        }
        if (!rebuilt) {
            Logger.info("disconnect() during the rebuild - leaving on this socket without finishing it")
        }
    }

    /** Drops an attempt that did not complete, keeping the media for the next one. */
    private fun discardAttempt() {
        // Streams that attempt brought back must come back again on the next one
        recovery?.let { r ->
            r.returnedStreams.clear()
            synchronized(r.recoveredEvents) {
                r.recoveredEvents.clear()
            }
            r.republishError = null
        }
        // A call stream that appeared during the attempt dies with its peer connections
        endInCallStatsTrace("reconnect")
        signaling?.closeWithoutLeave()
        signaling = null
        val r = recovery
        var takenOver = r == null
        if (r != null) {
            // Streams this attempt brought that the application never heard of go with it. The
            // phase goes back to ATTEMPTING: the next attempt's subscribing connection takes over
            // again (the one step back RecoveryPhase allows)
            val unannounced = synchronized(r.completionLock) {
                if (r.phase == RecoveryPhase.SUBSCRIBING_TAKEN_OVER) {
                    takenOver = true
                    r.phase = RecoveryPhase.ATTEMPTING
                }
                r.newStreams.keys.toList().also { r.newStreams.clear() }
            }
            for (streamId in unannounced) {
                remoteStreams.remove(streamId)
            }
        }
        if (takenOver) {
            // The stream objects hold this attempt's tracks: out before its connections close
            remoteStreams.detachAll()
        }
        // A subscribing connection still retired from the loss is kept for the next attempt.
        // Guarded like everything here: this runs in the attempt loop's error handling, and an
        // exception would leave the loop with no further attempt and no outcome
        mediaCall("close a failed attempt's peer connections") { peerConnectionManager?.closePeerConnections() }
    }

    /**
     * Every remote stream a peer connection reports, on a first connect, after a recovery's new peer
     * connections, or when a known stream's media is renegotiated. [RemoteStreamRegistry] decides
     * whether it is new to the application or new tracks behind a stream the application holds.
     */
    private fun onRemoteStream(native: MediaStream, mediaTypes: List<MediaType>, metadata: TrackMetadata?) {
        // During a recovery attempt, a stream the application held at the loss that this attempt
        // has not yet brought back is always rewired: its tracks come from the new peer connection
        // even when the gateway repeats the old track id, so matching ids are not a duplicate here.
        // Not a stream new during the recovery: WebRTC may report a new call twice (onAddStream and
        // onAddTrack), and its second report is a duplicate, never a recovered stream.
        // Only while the session is down: once it is marked up again, even before the recovery has
        // finished, what arrives belongs to the live session
        val r = recoveryInProgress()
        val fromNewPeer = r != null && native.id in r.streamsAtLoss && native.id !in r.returnedStreams
        val result = remoteStreams.onRemoteStream(native, mediaTypes, metadata, rewireEvenIfSameIds = fromNewPeer) { streamId ->
            peerConnectionManager?.createStreamContainer(streamId)
        }
        when (result) {
            null -> Logger.warn("Remote stream ${native.id} arrived after the media was released - ignored")
            is RemoteStreamRegistry.Result.New -> {
                val stream = result.stream
                // A stream the gateway presents during a recovery that the application never had:
                // announced once the recovery has completed, not by an attempt that may yet fail.
                // Held until then also once the session is marked up again while the recovery's
                // round of offers is still being applied (R-102, R-124)
                val holder = r ?: recovery
                val held = holder != null && synchronized(holder.completionLock) {
                    if (holder.phase == RecoveryPhase.NEW_STREAMS_TAKEN) {
                        false
                    } else {
                        holder.newStreams[stream.streamId] = stream
                        true
                    }
                }
                if (held) {
                    Logger.info("New remote stream during a recovery: ${stream.streamId} - announced once it completes")
                    return
                }
                Logger.info("onStreamAvailable: ${stream.streamId}")
                onCallStreamAvailable(stream.streamId)
                safeCallback("onStreamAvailable") { onStreamAvailable?.invoke(stream) }
            }
            is RemoteStreamRegistry.Result.Rewired -> {
                val stream = result.stream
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
                r?.returnedStreams?.add(result.stream.streamId)
                Logger.debug("Remote stream reported again, nothing changed: ${result.stream.streamId}")
            }
        }
    }

    /**
     * ICE on either peer connection. A transient DISCONNECTED is left for ICE to resolve: the call and
     * its streams are still there, so it clears nothing and tells the application nothing. FAILED
     * means the peer connection will not carry media again: on a connected session it is a lost
     * connection, and during a recovery it fails the attempt whose new peer connection it is. The
     * peer connection manager reports only its current peer connections, never a retired one.
     */
    private fun onIceStateChange(pcType: PeerConnectionType, state: PeerConnection.IceConnectionState) {
        Logger.info("$pcType ICE state changed: $state")
        if (state != PeerConnection.IceConnectionState.FAILED) {
            return
        }
        when (sessionState.value) {
            SessionState.CONNECTED -> onConnectionLost("$pcType ICE failed")
            SessionState.RECOVERING -> recovery?.attemptLost?.complete("$pcType ICE failed")
            else -> {}
        }
    }

    /**
     * The gateway pings on the heartbeat data channel every few seconds. Once the first ping has
     * arrived, a gap longer than [RtcOptions.heartbeatTimeoutMs] means the connection is gone even
     * if the socket has not noticed yet. The gap is judged on [clock], so a process that was frozen
     * past it notices as soon as it resumes.
     */
    private fun onGatewayHeartbeat() {
        val timeoutMs = options?.heartbeatTimeoutMs ?: RtcOptions().heartbeatTimeoutMs
        if (timeoutMs <= 0 || sessionState.value != SessionState.CONNECTED) {
            return
        }
        val deadline = clock() + timeoutMs
        synchronized(heartbeatLock) {
            heartbeatWatchdog?.cancel()
            heartbeatWatchdog = scope.launch {
                awaitWallClock(deadline)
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

    /**
     * The recovery succeeded. The session is marked up, the published streams are offered again
     * and the recovery is finished (releasing the actions held during it) before any application
     * callback runs: a handler that calls the SDK and waits for the answer would otherwise wait on
     * the very recovery that is calling it. The attempt itself has already offered the published
     * streams again and waited for the round's offers (R-102). Then, in order: streams that did not come back are
     * reported ended, survivors recovered, streams new to the application available, and a failed
     * republish reported. A disconnect() from one of those handlers makes it the last (R-78).
     */
    private suspend fun onRecovered(r: Recovery) {
        if (r.leaveRequested.isCompleted) {
            Logger.info("Session recovered after disconnect() was called - leaving")
            leaveAfterRecovery(r)
            return
        }

        // Already marked up by markSessionUpAfterAttempt(). hasActiveCall is left as it was before
        // the loss: a recovery does not change it (R-130)
        Logger.info("Session recovered")
        // Decided under lifecycleLock, where cleanupSession() marks the session ended before it
        // ends the traces: a disconnect() from another thread, or a new loss, that got in after
        // the check above is seen here and nothing is started; one that comes after this block
        // ends what it started. Ending them in the branch below instead could end the traces of a
        // session a connect() has started since.
        synchronized(lifecycleLock) {
            if (sessionState.value == SessionState.CONNECTED && !r.leaveRequested.isCompleted) {
                startCallStatsTrace()
                for (streamId in r.returnedStreams) {
                    onCallStreamAvailable(streamId)
                }
            }
        }
        // The published streams were offered again and the round's offers applied as part of the
        // attempt (completeAttempt), while the session still read recovering
        val republishError = r.republishError
        if (r.leaveRequested.isCompleted) {
            // disconnect() came in after the session was marked up and has already ended the
            // session, its stream objects included: nothing more is said about them
            Logger.info("Session left as it came back - no stream callbacks")
            finishRecovery(r, RecoveryOutcome.FAILED)
            return
        }
        // The batch is taken after the round's offers have been applied, and while this is still
        // the recovery in progress: a stream an offer of the round removed, one this recovery
        // brought back included, is in it as ended and not as recovered (R-100). A removal after
        // this is the live session's. Under the lock such a removal takes.
        val (ended, recoveredEvents) = synchronized(r.completionLock) {
            r.phase = RecoveryPhase.BATCH_TAKEN
            // A stream whose call ended during the outage did not come back
            Pair(
                r.streamsAtLoss - r.returnedStreams,
                synchronized(r.recoveredEvents) { r.recoveredEvents.values.toList() }
            )
        }
        finishRecovery(r, RecoveryOutcome.RECOVERED)

        // Each callback below is skipped once the application has left, from one of these handlers
        // or from another thread: disconnect() has then already released the streams
        reportStreamsEnded(ended, r.session)
        // The map runs to the tracks each stream holds now: a renegotiation since the attempt
        // completed may already have moved it on
        val held = remoteStreams.attachedTrackIds()
        val events = recoveredEvents.map { event ->
            val now = held[event.streamId] ?: return@map event
            event.copy(trackIds = (r.trackIdsAtLoss[event.streamId] ?: emptyList()).zip(now).toMap())
        }
        for (event in events) {
            if (r.session.left) {
                return
            }
            safeCallback("onStreamRecovered") { onStreamRecovered?.invoke(event) }
        }
        // The session is back: after the batch above and before any call offered during the
        // rebuild is announced. Also when no stream came back (R-105) and after the ordinary setup
        // on a gateway without recoverSession (R-43), which complete through here as well
        if (r.session.left) {
            return
        }
        safeCallback("onReconnected") { onReconnected?.invoke() }
        val newStreams = synchronized(r.completionLock) {
            r.phase = RecoveryPhase.NEW_STREAMS_TAKEN
            r.newStreams.values.toList()
        }
        for (stream in newStreams) {
            // The in-call trace is started under lifecycleLock against a disconnect(), as above:
            // one that came first is seen here, one that comes later ends the trace
            val left = synchronized(lifecycleLock) {
                if (!r.session.left) {
                    onCallStreamAvailable(stream.streamId)
                }
                r.session.left
            }
            if (left) {
                return
            }
            Logger.info("onStreamAvailable: ${stream.streamId}")
            safeCallback("onStreamAvailable") { onStreamAvailable?.invoke(stream) }
        }
        if (republishError != null && !r.session.left) {
            safeCallback("onError") { onError?.invoke(republishError) }
        }
    }

    /**
     * The session could not be recovered within the window. Each call stream
     * the application holds is reported ended, then the one terminal error: no fresh connection,
     * never a new device id (R-45, R-46, R-47, R-82, R-85). The terminal error is the last attempt's
     * failure, so the application can tell a refused token from a network that never came back.
     * Nothing is reported to an application that has left.
     */
    private suspend fun onNotRecovered(r: Recovery, lastFailure: Exception?) {
        if (r.leaveRequested.isCompleted) {
            Logger.info("Session not recovered and disconnect() was called - nothing to report")
            leaveAfterRecovery(r)
            return
        }
        Logger.error("Session not recovered - the session is over")
        failRecovery(
            r,
            lastFailure ?: BandwidthRTCError.ConnectionFailed("The session could not be recovered"),
            BandwidthRTCErrorCode.CONNECTION_LOST
        )
    }

    /**
     * Offers the published streams again once the session is back. A failure leaves the session up
     * and is returned as one error that is not terminal (R-28), for the caller to deliver
     * once the recovery has finished. Null if it worked, or if the session was lost again
     * meanwhile, in which case the next recovery offers the streams anyway.
     */
    private suspend fun republishAfterSessionBack(r: Recovery): BandwidthRTCError? {
        try {
            republishStreams()
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (r.attemptLost.isCompleted || r.leaveRequested.isCompleted) {
                Logger.info("Republish interrupted by the attempt's loss or a leave - the next attempt offers the streams again")
                return null
            }
            Logger.error("Published streams could not be offered again; the session stays up: ${e.message}")
            val error = BandwidthRTCError.PublishFailed("published streams could not be offered again after the session came back: ${e.message}")
            error.initCause(e)
            error.terminal = false
            error.errorCode = BandwidthRTCErrorCode.REPUBLISH_FAILED
            return error
        }
    }

    /**
     * Ends a recovery the application asked to leave: sends the leave on the session if there is one
     * and releases everything, its stream objects included, quietly: the application hears nothing
     * more about a session it left (R-66, R-67, R-76). The teardown runs first and cannot be
     * cancelled half way, then the recovery is finished, so a connect() racing it builds a session
     * nothing of the old one touches afterwards. The stream objects and the media factory behind
     * them are released last.
     */
    private suspend fun leaveAfterRecovery(r: Recovery) {
        var containers: List<MediaStream> = emptyList()
        var pcMgrToRelease: PeerConnectionManagerInterface? = null
        var mixingToRelease: MixingAudioDevice? = null
        withContext(NonCancellable) {
            synchronized(lifecycleLock) {
                sessionState.value = SessionState.IDLE
            }
            stopNetworkMonitor()
            stopHeartbeatWatchdog()
            endCallStatsTraces("session cleanup")
            // The leave before any media is touched, so nothing the media layer throws can stop it
            signaling?.disconnect()
            signaling = null
            diagnosticsBatcher.stop()
            containers = remoteStreams.takeAll()
            synchronized(mediaLock) {
                pcMgrToRelease = peerConnectionManager
                peerConnectionManager = null
                mixingToRelease = mixingDevice
                mixingDevice = null
            }
            mediaCall("close the peer connections") { pcMgrToRelease?.closePeerConnections() }
            mediaCall("close the retired subscribing connection") { pcMgrToRelease?.closeRetiredSubscribing() }
            mediaCall("restore the audio routing") { mixingToRelease?.restoreAudioRouting() }
            hasActiveCall = false
        }
        finishRecovery(r, RecoveryOutcome.FAILED)
        disposeWhileTheFactoryLives(containers, pcMgrToRelease)
        mediaCall("release the peer connections and the media factory") { pcMgrToRelease?.cleanup() }
        mediaCall("release the audio device") { mixingToRelease?.release() }
    }

    private fun finishRecovery(r: Recovery, outcome: RecoveryOutcome) {
        synchronized(lifecycleLock) {
            if (recovery === r) {
                recovery = null
            }
        }
        r.outcome.complete(outcome)
    }

    /** The recovery ends with the session: a waiting connect() gets [cause]. */
    private fun failRecovery(r: Recovery, cause: Throwable, code: BandwidthRTCErrorCode) {
        val error = markTerminal(asBandwidthError(cause), code)
        r.terminalError = error
        finishRecovery(r, RecoveryOutcome.FAILED)
        endSession(error, code, r.session)
    }

    private fun asBandwidthError(cause: Throwable): BandwidthRTCError =
        cause as? BandwidthRTCError
            ?: BandwidthRTCError.ConnectionFailed(cause.message ?: cause.toString()).also { it.initCause(cause) }

    /**
     * Tells the application these streams ended, one after the other and before this returns, so
     * whatever the caller does next (the terminal error) comes after every
     * one of them (R-05, R-06, R-42). Called inline, as the JavaScript SDK emits them: disconnect()
     * from a handler returns at once during a recovery, so nothing here can wait on itself.
     *
     * Stops once the application has left [session], from one of these handlers or from another
     * thread: the stream objects not yet reported are then released quietly by the disconnect()
     * (R-78).
     */
    private fun reportStreamsEnded(streamIds: Set<String>, session: AppSession) {
        val held = remoteStreams.streamIds()
        for (streamId in streamIds) {
            if (session.left) {
                return
            }
            if (streamId !in held) {
                continue
            }
            Logger.info("Remote stream ended during the outage: $streamId")
            onCallStreamUnavailable(streamId)
            safeCallback("onStreamUnavailable") { onStreamUnavailable?.invoke(streamId) }
            // Disposed only now: the stream object stays valid until the callback has returned
            // (facade contract point 13)
            remoteStreams.remove(streamId)
        }
    }

    /**
     * Adopts [error] as the one the session ends with: marks it terminal, with [code], and returns
     * it. Every terminal error is marked here before it is stored where another thread reads it (a
     * recovery's terminalError, a setup loss, the session's endError): a connect() or publish() that
     * resumes as soon as it is stored, before [endSession] has run, already sees it marked.
     */
    private fun markTerminal(error: BandwidthRTCError, code: BandwidthRTCErrorCode): BandwidthRTCError {
        error.terminal = true
        error.errorCode = code
        return error
    }

    /**
     * Ends the session for good after a failure, and tells the application once: each call stream
     * it still held is reported ended, then [error], marked terminal with [code]. Nothing is said
     * once the application has left [session], before this or from one of these handlers: the
     * streams are then released quietly and there is no terminal error (R-79).
     *
     * The teardown finishes before any of those callbacks runs, so a handler that starts a new
     * session at once (connect() from onStreamUnavailable or onError) builds it on a clean slate
     * that nothing of the old session touches afterwards.
     */
    private fun endSession(error: BandwidthRTCError, code: BandwidthRTCErrorCode, session: AppSession) {
        synchronized(lifecycleLock) {
            sessionState.value = SessionState.CLOSED
        }
        session.endError = markTerminal(error, code)
        stopNetworkMonitor()
        stopHeartbeatWatchdog()
        diagnosticsBatcher.stop()
        val ended = remoteStreams.streamIds()
        for (streamId in ended) {
            onCallStreamUnavailable(streamId)
        }
        endCallStatsTraces("session ended")
        // The session's state is torn down now; the native objects behind the application's stream
        // objects (their containers, and the media factory that made them) are released only after
        // the callbacks, so each stream object stays valid until its onStreamUnavailable returns
        // (facade contract point 13). Taken out of the fields first, so a new session started from a
        // callback builds its own and nothing below touches it.
        val containers = remoteStreams.takeAll()
        val pcMgrToRelease: PeerConnectionManagerInterface?
        val mixingToRelease: MixingAudioDevice?
        synchronized(mediaLock) {
            pcMgrToRelease = peerConnectionManager
            peerConnectionManager = null
            mixingToRelease = mixingDevice
            mixingDevice = null
        }
        // Guarded (mediaCall): a media failure must not cost the application its callbacks below
        mediaCall("close the peer connections") { pcMgrToRelease?.closePeerConnections() }
        mediaCall("close the retired subscribing connection") { pcMgrToRelease?.closeRetiredSubscribing() }
        // The process-wide audio state goes back now: a new session started from a callback below
        // reads and sets it on its own, and must not have it reset under it afterwards
        mediaCall("restore the audio routing") { mixingToRelease?.restoreAudioRouting() }
        hasActiveCall = false

        // Inline and in order, after the teardown: every stream ended, then the one terminal error
        for (streamId in ended) {
            if (session.left) {
                break
            }
            Logger.info("Remote stream ended with the session: $streamId")
            safeCallback("onStreamUnavailable") { onStreamUnavailable?.invoke(streamId) }
        }
        if (session.left) {
            Logger.info("Session ended after disconnect() was called - no terminal error")
        } else {
            safeCallback("onError") { onError?.invoke(error) }
        }

        disposeWhileTheFactoryLives(containers, pcMgrToRelease)
        mediaCall("release the peer connections and the media factory") { pcMgrToRelease?.cleanup() }
        mediaCall("release the audio device") { mixingToRelease?.release() }
    }

    /**
     * Disposes stream objects the registry handed out, before [owner] (the peer connection manager
     * whose media factory made them) is released. With no owner left, the factory is already gone
     * (disconnect() released it during a recovery) and a dispose would call into it: the app would
     * crash. Such objects are dropped instead; disconnect() disposes the stream objects before it
     * releases the media, so none is expected here.
     */
    private fun disposeWhileTheFactoryLives(containers: List<MediaStream>, owner: PeerConnectionManagerInterface?) {
        if (owner == null) {
            if (containers.isNotEmpty()) {
                Logger.warn("${containers.size} stream object(s) outlived the media that made them - dropped, not disposed")
            }
            return
        }
        for (container in containers) {
            RemoteStreamRegistry.disposeContainer(container)
        }
    }

    /**
     * Nothing is queued during a recovery (R-117): an action made from the loss
     * until the recovery is complete (both new peer connections connected, including the rebuild
     * after recoverSession was answered) fails at once with the existing NotConnected error and is
     * never sent, then or after the recovery. The application calls again after onStreamRecovered.
     * The one exception is disconnect(), whose leave goes out in the background.
     */
    private fun rejectWhileRecovering(action: String) {
        if (recoveryInProgress() != null) {
            Logger.info("Not connected: recovering - $action fails at once and is not kept")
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
            // The application's stream object stays as it is while its tracks are still live
            if (mediaStream !== record.stream.mediaStream) {
                record.stream = RtcStream(
                    mediaStream = mediaStream,
                    mediaTypes = record.stream.mediaTypes,
                    alias = record.alias
                )
            }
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
    private suspend fun handleSdpOffer(data: String, via: SignalingClientInterface) {
        Logger.debug("SDP offer received (${data.length} chars)")
        // Every offer is applied and answered, whatever the app did before (VAPI-4678), and nothing
        // about a hang-up gates it: the gateway sends no further offer while one is left unanswered,
        // so a dropped offer would stall every later inbound call.

        val notification = try {
            json.decodeFromString(SDPOfferNotification.serializer(), data)
        } catch (e: Exception) {
            Logger.error("Failed to decode SDPOfferNotification: ${e.message}")
            Logger.error("Raw data preview: ${data.take(500)}")
            return
        }

        if (notification.peerType == "publish") {
            handlePublishSdpOffer(notification, via)
        } else {
            handleSubscribeSdpOffer(notification, via)
        }
    }

    private suspend fun handleSubscribeSdpOffer(notification: SDPOfferNotification, sig: SignalingClientInterface) {
        val pcManager = peerConnectionManager
        if (pcManager == null) {
            Logger.error("Subscribe SDP offer received but pcManager is null")
            return
        }
        if (signaling !== sig) {
            // Came on a connection that is gone: never applied, never answered on another one
            Logger.info("Subscribe SDP offer from a connection that is no longer the session's - not applied")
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
    private suspend fun handlePublishSdpOffer(notification: SDPOfferNotification, sig: SignalingClientInterface) {
        val pcManager = peerConnectionManager
        if (pcManager == null) {
            Logger.error("Publish SDP offer received but pcManager is null")
            return
        }
        if (signaling !== sig) {
            // Came on a connection that is gone: never applied, never answered on another one
            Logger.info("Publish SDP offer from a connection that is no longer the session's - not applied")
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
