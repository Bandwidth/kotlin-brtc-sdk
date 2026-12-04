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
 * remote audio tracks are attached to the container and moved when their source changes: the new
 * track goes in before the old one comes out, so a stream that had a live track always has one. A
 * container must lose its remote tracks before the peer connection that owns them is disposed
 * ([detachAll], [detachAllExcept]), and is disposed only once it holds no remote track ([remove],
 * [clear]), so no track is ever disposed twice. The media factory has to outlive every container.
 *
 * The audio device plays every remote track whatever stream holds it, so the container never
 * affects what the user hears.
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
        /** The remote tracks attached to [container] now; empty between a loss and its recovery. */
        val attached = mutableListOf<AudioTrack>()

        /** Ids of the tracks last attached, kept through a detach for the old-to-new map. */
        var lastTrackIds: List<String> = emptyList()
    }

    private val entries = LinkedHashMap<String, Entry>()

    /**
     * Every remote stream notification goes through here; see [Result]. [createContainer] makes the
     * SDK-owned container for a new stream id, or returns null once the media is released. With
     * [rewireEvenIfSameIds], a known stream is rewired onto [native]'s tracks even when their ids
     * are the ones it holds: a new peer connection's tracks are new objects whatever their ids.
     */
    @Synchronized
    fun onRemoteStream(
        native: MediaStream,
        mediaTypes: List<MediaType>,
        metadata: TrackMetadata?,
        rewireEvenIfSameIds: Boolean = false,
        createContainer: (String) -> MediaStream?
    ): Result? {
        val streamId = native.id
        val tracks = native.audioTracks.toList()
        val known = entries[streamId]
        if (known == null) {
            val container = createContainer(streamId) ?: return null
            val stream = RtcStream(
                mediaStream = container,
                mediaTypes = mediaTypes,
                from = metadata?.from,
                fromType = metadata?.fromType,
                // A gateway may omit the field when it is false, and a call with no entry needs
                // the user's accept too (R-104)
                autoAccepted = metadata?.autoAccepted ?: false,
                tags = metadata?.tags
            )
            val entry = Entry(stream, container)
            attach(entry, tracks)
            entries[streamId] = entry
            return Result.New(stream)
        }

        val newIds = tracks.map { it.id() }
        if (!rewireEvenIfSameIds && known.attached.isNotEmpty() && newIds == known.attached.map { idOf(it) }) {
            return Result.Duplicate(known.stream)
        }
        val oldIds = known.lastTrackIds
        val previous = known.attached.toList()
        // A stream holds one track per id, so an old track whose id a new one repeats has to come
        // out first; both steps happen here, under this object's lock, with nothing in between
        val clashing = previous.filter { idOf(it) in newIds }
        for (track in clashing) {
            detach(known.container, track)
            known.attached.remove(track)
        }
        // Otherwise the new source goes in before the old one comes out, so the container is never
        // empty when there was a live track to begin with
        attach(known, tracks)
        for (track in previous - clashing.toSet()) {
            detach(known.container, track)
            known.attached.remove(track)
        }
        return Result.Rewired(known.stream, oldIds.zip(newIds).toMap())
    }

    /**
     * Takes every remote track out of its container. Called before the peer connections that own
     * those tracks are closed and disposed.
     */
    @Synchronized
    fun detachAll() {
        for (entry in entries.values) {
            for (track in entry.attached) {
                detach(entry.container, track)
            }
            entry.attached.clear()
        }
    }

    /**
     * Takes the remote tracks out of every container except those of [keep]. A recovery calls it
     * once the new subscribing peer connection has delivered its tracks: the streams in [keep] were
     * rewired onto them, and the rest still hold tracks of the old connection, which is about to be
     * closed.
     */
    @Synchronized
    fun detachAllExcept(keep: Set<String>) {
        for ((streamId, entry) in entries) {
            if (streamId in keep) {
                continue
            }
            for (track in entry.attached) {
                detach(entry.container, track)
            }
            entry.attached.clear()
        }
    }

    /** The ids of the remote tracks attached to each stream now, by stream id. */
    @Synchronized
    fun attachedTrackIds(): Map<String, List<String>> =
        entries.mapValues { (_, entry) -> entry.attached.mapNotNull { idOf(it) } }

    /** Forgets a stream whose call ended and disposes its container. Returns it, or null if not held. */
    @Synchronized
    fun remove(streamId: String): RtcStream? {
        val entry = entries.remove(streamId) ?: return null
        release(entry)
        return entry.stream
    }

    @Synchronized
    fun streamIds(): Set<String> = entries.keys.toSet()

    /**
     * Forgets every stream without disposing it: the remote tracks come out of the containers, and
     * the containers are returned for the caller to dispose once the application has been told the
     * streams ended. Dispose them while the media factory is still alive.
     */
    @Synchronized
    fun takeAll(): List<MediaStream> {
        val containers = entries.values.map { entry ->
            for (track in entry.attached) {
                detach(entry.container, track)
            }
            entry.attached.clear()
            entry.container
        }
        entries.clear()
        return containers
    }

    /** Disposes every container. Must run while the media factory is still alive. */
    @Synchronized
    fun clear() {
        for (entry in entries.values) {
            release(entry)
        }
        entries.clear()
    }

    private fun attach(entry: Entry, tracks: List<AudioTrack>) {
        for (track in tracks) {
            entry.container.addTrack(track)
            entry.attached.add(track)
        }
        entry.lastTrackIds = tracks.map { it.id() }
    }

    private fun release(entry: Entry) {
        // Remote tracks belong to their receivers; take them out so dispose() frees only the container
        for (track in entry.attached) {
            detach(entry.container, track)
        }
        entry.attached.clear()
        entry.container.dispose()
    }

    /**
     * Takes a remote [track] out of [container]. WebRTC disposes a remote track's Java object as soon
     * as an offer removes the track from its stream, before it reports the stream removed; such a
     * track can no longer be reached natively (removeTrack throws), so it only leaves the container's
     * own list, and the native container drops its reference when it is disposed. Never throws for
     * that case: this runs inside WebRTC's observer callbacks too, where an exception aborts the app.
     */
    private fun detach(container: MediaStream, track: AudioTrack) {
        try {
            container.removeTrack(track)
        } catch (e: IllegalStateException) {
            container.audioTracks.remove(track)
        }
    }

    /** The id of a remote track, or null once WebRTC has disposed it (see [detach]). */
    private fun idOf(track: AudioTrack): String? =
        try {
            track.id()
        } catch (e: IllegalStateException) {
            null
        }
}
