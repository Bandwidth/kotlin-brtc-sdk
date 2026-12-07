package com.bandwidth.rtc.media

import com.bandwidth.rtc.util.Logger
import kotlinx.coroutines.CancellationException

/**
 * The one way the SDK calls into the media layer (WebRTC's objects and the audio device) where a
 * failure there must not change what happens next: moving remote tracks between stream objects,
 * disposing stream objects, and releasing peer connections and the audio device when an attempt or
 * a session ends.
 *
 * Whatever the media layer throws is logged and [fallback] is returned, so a media failure never
 * stops a leave from being sent, never skips an application callback, and never leaves a recovery
 * without an outcome. On a device these calls throw where a mock never does: WebRTC releases some
 * of its objects on its own (a remote track is disposed as soon as an offer removes it), and every
 * later call on such an object throws IllegalStateException.
 */
internal inline fun <T> mediaCall(
    what: String,
    fallback: T,
    disposedTrackExpected: Boolean = false,
    block: () -> T
): T =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (disposedTrackExpected && isDisposedTrack(e)) {
            // The known case at every ordinary call end, not a fault: only for whoever debugs
            Logger.debug("Media layer: $what: the track was already disposed by WebRTC")
        } else {
            Logger.warn("Media layer: $what failed (${e.javaClass.simpleName}: ${e.message}) - going on")
        }
        fallback
    }

/** [mediaCall] for a call with no result. */
internal inline fun mediaCall(what: String, block: () -> Unit) {
    mediaCall(what, Unit, block = block)
}

/**
 * WebRTC's error for a track whose Java object it has already disposed. Expected where a call
 * ended: an offer that removes a remote track disposes it before WebRTC reports the stream removed.
 */
internal fun isDisposedTrack(e: Exception): Boolean =
    e is IllegalStateException && e.message?.startsWith("MediaStreamTrack has been disposed") == true
