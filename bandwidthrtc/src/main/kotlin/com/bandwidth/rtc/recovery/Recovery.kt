package com.bandwidth.rtc.recovery

import com.bandwidth.rtc.signaling.rpc.SubscribeStreamRef
import com.bandwidth.rtc.types.BandwidthRTCError
import com.bandwidth.rtc.types.RtcStream
import com.bandwidth.rtc.types.StreamRecoveredEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap

// The state of session recovery: the application's session, a connection lost during its setup,
// one recovery and where its completion is, and how a recovery or one of its attempts ends.
// BandwidthRTC runs the recovery (its "Session recovery" section) and owns the locks named here;
// the lock order and the one lock rule are written at the top of BandwidthRTC.

/**
 * The application's own session, from its connect() to its disconnect(). Its recoveries belong
 * to it; only the application's next connect() starts a new one. Once
 * [left], nothing more is said about it: no stream callback and no terminal error, wherever
 * disconnect() was called from, a handler of that session's own callbacks included.
 */
internal class AppSession {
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

/**
 * A connection lost inside connect() after the setup reply: either the recovery it started or,
 * for a reserved close code, the terminal error the session ends with. connect() hands the
 * session over to it once it has stopped setting it up. Held in BandwidthRTC's setupLoss,
 * guarded by its lifecycleLock.
 */
internal class SetupLoss(val recovery: Recovery?, val terminalError: BandwidthRTCError?, val session: AppSession)

/**
 * Where a recovery's completion is. It moves forward only, through these values in order;
 * BandwidthRTC.discardAttempt() is the one step back, from [SUBSCRIBING_TAKEN_OVER] to [ATTEMPTING]. Read and
 * written under the recovery's [Recovery.completionLock], which also guards
 * [Recovery.newStreams]; a recovery's recoveredEvents lock is only ever taken inside it (lock
 * order at the top of BandwidthRTC).
 */
internal enum class RecoveryPhase {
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
internal class Recovery(
    /** The application's session this recovery belongs to. */
    val session: AppSession,
    val streamsAtLoss: Set<String>,
    /**
     * The remote track ids each stream's object held when the connection was lost: the tracks
     * the application last saw, which a recovered event maps from whichever attempt succeeds.
     */
    val trackIdsAtLoss: Map<String, List<String>>,
    /** When new attempts stop starting, on BandwidthRTC's clock: the window measured from the loss. */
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
     * BandwidthRTC.onConnectionLost()), and set before [job] starts, which is the only reader.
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
internal class CannotRecoverException(reason: String) : Exception(reason)

/** The gateway refused to recover the session on this attempt: see BandwidthRTC.recoveryRefused(). */
internal class RecoveryRefusedException(reason: String) : Exception(reason)

/** The current attempt's connection was lost: a failed attempt, like any other. */
internal class AttemptLostException(reason: String) : Exception(reason)

/**
 * How a recovery ended. A connect() made during it waits for this: it returns after RECOVERED
 * and throws after FAILED (R-71). Nothing else waits: app actions fail at once.
 */
internal enum class RecoveryOutcome { RECOVERED, FAILED }
