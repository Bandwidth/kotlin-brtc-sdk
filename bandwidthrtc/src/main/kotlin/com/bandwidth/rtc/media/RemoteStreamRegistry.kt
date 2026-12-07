package com.bandwidth.rtc.media

import com.bandwidth.rtc.types.MediaType
import com.bandwidth.rtc.types.RtcStream
import com.bandwidth.rtc.types.TrackMetadata
import org.webrtc.AudioTrack
import org.webrtc.MediaStream

/**
 * The one owner of "gateway stream id to the stream object the application holds".
 *
 * The [RtcStream] handed to the application in onStreamAvailable is a facade the SDK owns for the
 * life of the call stream. It is keyed on the gateway's stream id (the msid), never on a native
 * track, peer connection or SSRC, because those all change when the session is recovered onto new
 * peer connections or a stream's media is renegotiated.
 *
 * The facade's MediaStream is an SDK-owned container made by the media factory, not the stream the
 * peer connection delivers: that one belongs to its peer connection and is disposed with it. The
 * remote audio tracks are kept in the container's own track list (`audioTracks`, what the
 * application reads) and moved when their source changes: the new track goes in before the old one
 * comes out, so a stream that had a live track always has one. They are never added to the native
 * stream behind the container: nothing reads that, the audio device plays every remote track
 * whatever stream holds it, and a native stream call waits for WebRTC's own thread (below). A
 * container holds no remote track when it is disposed, so dispose() never disposes a receiver's
 * track. The media factory has to outlive every container.
 *
 * Threads: WebRTC reports remote streams on its own thread, and other SDK threads change the
 * streams at the same time (a recovery, disconnect(), the end of a session), so every method is
 * safe to call from any thread. No call that waits for WebRTC's thread is ever made while this
 * object's lock is held: a WebRTC callback waiting for that lock would never let it go. This is
 * the SDK's lock rule, and this lock's place in the lock order, both written at the top of
 * BandwidthRTC. A device
 * probe shows which calls wait: a stream object's removeTrack does, a track's id() does not
 * (RemoteStreamFacadeInstrumentedTest). So the lock only guards the bookkeeping and the containers'
 * track lists; containers are made and disposed outside it.
 *
 * No method throws for what the media layer throws: every native call goes through [mediaCall],
 * which logs and goes on. These methods run inside WebRTC's callbacks, where an exception aborts the
 * app, and on the way to a leave or an application callback, which a media failure must not stop.
 * [mediaCall] cannot stop a native crash, though: calling into an object after it is disposed is
 * one, and no try/catch catches it. Lifetimes follow the five rules at the top of
 * [com.bandwidth.rtc.webrtc.PeerConnectionManager]; here that means: a stream object is disposed by
 * its one owner after it is taken out of this registry (rule 1); a call that finds it gone does
 * nothing (rule 2); it is disposed while the media factory that made it is alive, so before the
 * peer connection manager is released, and never after it (rule 5); and a remote track is never
 * disposed here, its receiver owns it.
 */
internal class RemoteStreamRegistry {

    sealed class Result {
        /** A stream id not seen before: hand [stream] to the application. */
        data class New(val stream: RtcStream) : Result()

        /** A known stream id on new tracks: [stream] is the application's object, now rewired. */
        data class Rewired(val stream: RtcStream, val trackIds: Map<String, String>) : Result()

        /** The same tracks reported again: nothing changed. */
        data class Duplicate(val stream: RtcStream) : Result()
    }

    private class Entry(val stream: RtcStream, val container: MediaStream) {
        /** The remote tracks in [container]'s list now; empty between a loss and its recovery. */
        val attached = mutableListOf<AudioTrack>()

        /** Ids of the tracks last attached, kept through a detach for the old-to-new map. */
        var lastTrackIds: List<String> = emptyList()
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()

    /**
     * Test hook: runs inside [detachAllExcept] while the lock is held, so a device test can make a
     * WebRTC callback wait for the lock at exactly that point. Never set outside tests.
     */
    @Volatile
    internal var whileDetachingLocked: (() -> Unit)? = null

    /**
     * Every remote stream notification goes through here; see [Result]. [createContainer] makes the
     * SDK-owned container for a new stream id, or returns null once the media is released. With
     * [rewireEvenIfSameIds], a known stream is rewired onto [native]'s tracks even when their ids
     * are the ones it holds: a new peer connection's tracks are new objects whatever their ids.
     */
    fun onRemoteStream(
        native: MediaStream,
        mediaTypes: List<MediaType>,
        metadata: TrackMetadata?,
        rewireEvenIfSameIds: Boolean = false,
        createContainer: (String) -> MediaStream?
    ): Result? {
        val streamId = mediaCall("read a remote stream's id", null) { native.id } ?: return null
        // A track whose id cannot be read (WebRTC has disposed it) cannot be attached either
        val readable = native.audioTracks.toList().mapNotNull { track -> idOf(track)?.let { track to it } }
        val tracks = readable.map { it.first }
        val newIds = readable.map { it.second }
        // A new stream id's container is made outside the lock: the media factory's calls wait for
        // WebRTC's thread. Made again if the id was forgotten in between, which takes another thread
        // releasing it at that very moment.
        // So is its facade, which reads the container's id
        var fresh: RtcStream? = null
        while (true) {
            if (fresh == null && synchronized(lock) { streamId !in entries }) {
                val container = createContainer(streamId) ?: return null
                fresh = RtcStream(
                    mediaStream = container,
                    mediaTypes = mediaTypes,
                    from = metadata?.from,
                    fromType = metadata?.fromType,
                    // A gateway may omit the field when it is false, and a call with no entry needs
                    // the user's accept too (R-104)
                    autoAccepted = metadata?.autoAccepted ?: false,
                    tags = metadata?.tags
                )
            }
            val made = fresh
            var used = false
            val result = synchronized(lock) {
                val known = entries[streamId]
                when {
                    known != null -> rewire(known, tracks, newIds, rewireEvenIfSameIds)
                    made != null -> {
                        used = true
                        val entry = Entry(made, made.mediaStream)
                        attach(entry, tracks, newIds)
                        entries[streamId] = entry
                        Result.New(made)
                    }
                    else -> null
                }
            } ?: continue
            if (!used && made != null) {
                // Another report of the same id got its container in first
                disposeContainer(made.mediaStream)
            }
            return result
        }
    }

    /** A known stream on [tracks]: rewired, or a duplicate report. Called with the lock held. */
    private fun rewire(known: Entry, tracks: List<AudioTrack>, newIds: List<String>, rewireEvenIfSameIds: Boolean): Result {
        if (!rewireEvenIfSameIds && known.attached.isNotEmpty() && newIds == known.attached.mapNotNull { idOf(it) }) {
            return Result.Duplicate(known.stream)
        }
        val oldIds = known.lastTrackIds
        val previous = known.attached.toList()
        // The new tracks go in before the old ones come out, so the container is never empty when
        // there was a live track to begin with; an old track whose id a new one repeats comes out
        // first, so no id is held twice. All of it under the lock, with nothing in between
        val clashing = previous.filter { idOf(it) in newIds }
        for (track in clashing) {
            detach(known, track)
        }
        attach(known, tracks, newIds)
        for (track in previous - clashing.toSet()) {
            detach(known, track)
        }
        return Result.Rewired(known.stream, oldIds.zip(newIds).toMap())
    }

    /**
     * Takes every remote track out of its container. Called before the peer connections that own
     * those tracks are closed and disposed.
     */
    fun detachAll() {
        synchronized(lock) {
            for (entry in entries.values) {
                empty(entry)
            }
        }
    }

    /**
     * Takes the remote tracks out of every container except those of [keep]. A recovery calls it
     * once the new subscribing peer connection has delivered its tracks: the streams in [keep] were
     * rewired onto them, and the rest still hold tracks of the old connection, which is about to be
     * closed.
     */
    fun detachAllExcept(keep: Set<String>) {
        synchronized(lock) {
            whileDetachingLocked?.invoke()
            for ((streamId, entry) in entries) {
                if (streamId in keep) {
                    continue
                }
                empty(entry)
            }
        }
    }

    /**
     * The ids of the remote tracks attached to each stream now, by stream id. A track's id() does
     * not wait for WebRTC's thread, so it may be read under the lock.
     */
    fun attachedTrackIds(): Map<String, List<String>> = synchronized(lock) {
        entries.mapValues { (_, entry) -> entry.attached.mapNotNull { idOf(it) } }
    }

    /** Forgets a stream whose call ended and disposes its container. Returns it, or null if not held. */
    fun remove(streamId: String): RtcStream? {
        val entry = synchronized(lock) { entries.remove(streamId)?.also { empty(it) } } ?: return null
        disposeContainer(entry.container)
        return entry.stream
    }

    /** Whether this very stream object is still held: false once its call ended and it was removed. */
    fun holds(stream: RtcStream): Boolean = synchronized(lock) { entries[stream.streamId]?.stream === stream }

    fun streamIds(): Set<String> = synchronized(lock) { entries.keys.toSet() }

    /**
     * Forgets every stream without disposing it: the remote tracks come out of the containers, and
     * the containers are returned for the caller to dispose once the application has been told the
     * streams ended. Dispose them while the media factory is still alive.
     */
    fun takeAll(): List<MediaStream> = synchronized(lock) {
        val containers = entries.values.map { entry ->
            empty(entry)
            entry.container
        }
        entries.clear()
        containers
    }

    /** Disposes every container. Must run while the media factory is still alive. */
    fun clear() {
        for (container in takeAll()) {
            disposeContainer(container)
        }
    }

    /** Puts [tracks] (whose ids are [ids]) into [entry]'s container. Called with the lock held. */
    private fun attach(entry: Entry, tracks: List<AudioTrack>, ids: List<String>) {
        for (track in tracks) {
            entry.container.audioTracks.add(track)
            entry.attached.add(track)
        }
        entry.lastTrackIds = ids
    }

    /** Takes [track] out of [entry]'s container. Called with the lock held. */
    private fun detach(entry: Entry, track: AudioTrack) {
        entry.container.audioTracks.remove(track)
        entry.attached.remove(track)
    }

    /** Takes every remote track out of [entry]'s container. Called with the lock held. */
    private fun empty(entry: Entry) {
        // The whole list, not only [Entry.attached]: dispose() would dispose any track left in it,
        // and a remote track is its receiver's to dispose
        entry.container.audioTracks.clear()
        entry.attached.clear()
    }

    /**
     * The id of a remote track, or null once WebRTC has disposed it: an offer that removes a remote
     * track disposes its Java object before WebRTC reports the stream removed.
     */
    private fun idOf(track: AudioTrack): String? =
        mediaCall("read a remote track's id", null, disposedTrackExpected = true) { track.id() }

    companion object {
        /**
         * Disposes a stream object [takeAll] handed out, or one this registry releases. Never under
         * a lock: dispose() waits for WebRTC's thread. Never throws (see [mediaCall]).
         */
        fun disposeContainer(container: MediaStream) {
            mediaCall("dispose a stream object") { container.dispose() }
        }
    }
}
