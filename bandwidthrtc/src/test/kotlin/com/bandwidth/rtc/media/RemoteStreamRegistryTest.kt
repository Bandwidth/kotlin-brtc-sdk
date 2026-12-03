package com.bandwidth.rtc.media

import com.bandwidth.rtc.types.MediaType
import com.bandwidth.rtc.types.TrackMetadata
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.AudioTrack
import org.webrtc.MediaStream

/**
 * The facade bookkeeping on mocked natives. What the native objects themselves do is shown on a
 * device by RemoteStreamFacadeInstrumentedTest.
 */
class RemoteStreamRegistryTest {

    private val registry = RemoteStreamRegistry()
    private val containers = mutableMapOf<String, MediaStream>()
    private val createContainer: (String) -> MediaStream? = { id -> container(id).also { containers[id] = it } }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `a new stream id gets an SDK-owned container holding the remote track`() {
        val native = native("s1", "t1")

        val result = registry.onRemoteStream(native, listOf(MediaType.AUDIO), TrackMetadata(from = "+1555"), createContainer = createContainer)

        val stream = (result as RemoteStreamRegistry.Result.New).stream
        assertEquals("s1", stream.streamId)
        assertEquals("+1555", stream.from)
        assertSame("the facade wraps the container, never the peer's own stream", containers["s1"], stream.mediaStream)
        assertNotSame(native, stream.mediaStream)
        assertEquals(listOf("t1"), stream.mediaStream.audioTracks.map { it.id() })
    }

    @Test
    fun `a known stream id on new tracks is rewired into the same facade, new track first`() {
        val first = (registry.onRemoteStream(native("s1", "t1"), listOf(MediaType.AUDIO), null, createContainer = createContainer) as RemoteStreamRegistry.Result.New).stream
        val container = first.mediaStream
        val oldTrack = container.audioTracks.single()

        val second = native("s1", "t2")
        val newTrack = second.audioTracks.single()
        val result = registry.onRemoteStream(second, listOf(MediaType.AUDIO), null, createContainer = createContainer)

        val rewired = result as RemoteStreamRegistry.Result.Rewired
        assertSame(first, rewired.stream)
        assertEquals(mapOf("t1" to "t2"), rewired.trackIds)
        assertEquals(listOf("t2"), container.audioTracks.map { it.id() })
        verifyOrder {
            container.addTrack(newTrack)
            container.removeTrack(oldTrack)
        }
        assertEquals("one container per stream id", 1, containers.size)
    }

    @Test
    fun `detachAll empties every container before the peers are disposed, and the map survives it`() {
        val first = (registry.onRemoteStream(native("s1", "t1"), listOf(MediaType.AUDIO), null, createContainer = createContainer) as RemoteStreamRegistry.Result.New).stream

        registry.detachAll()
        assertTrue(first.mediaStream.audioTracks.isEmpty())

        val rewired = registry.onRemoteStream(native("s1", "t2"), listOf(MediaType.AUDIO), null, createContainer = createContainer) as RemoteStreamRegistry.Result.Rewired
        assertSame(first, rewired.stream)
        assertEquals(mapOf("t1" to "t2"), rewired.trackIds)
        assertEquals(listOf("t2"), first.mediaStream.audioTracks.map { it.id() })
    }

    @Test
    fun `detachAllExcept empties only the streams that were not rewired`() {
        val kept = (registry.onRemoteStream(native("s1", "t1"), listOf(MediaType.AUDIO), null, createContainer = createContainer) as RemoteStreamRegistry.Result.New).stream
        val gone = (registry.onRemoteStream(native("s2", "t2"), listOf(MediaType.AUDIO), null, createContainer = createContainer) as RemoteStreamRegistry.Result.New).stream
        registry.onRemoteStream(native("s1", "t1b"), listOf(MediaType.AUDIO), null, createContainer = createContainer)

        registry.detachAllExcept(setOf("s1"))

        assertEquals(listOf("t1b"), kept.mediaStream.audioTracks.map { it.id() })
        assertTrue(gone.mediaStream.audioTracks.isEmpty())
        assertEquals(setOf("s1", "s2"), registry.streamIds())
        assertEquals(mapOf("s1" to listOf("t1b"), "s2" to emptyList<String>()), registry.attachedTrackIds())
    }

    @Test
    fun `R-22 a new peer's track that repeats the old track id replaces it, old out first`() {
        val first = (registry.onRemoteStream(native("s1", "t1"), listOf(MediaType.AUDIO), null, createContainer = createContainer) as RemoteStreamRegistry.Result.New).stream
        val container = first.mediaStream
        val oldTrack = container.audioTracks.single()
        val second = native("s1", "t1")
        val newTrack = second.audioTracks.single()

        // Same ids: a duplicate, unless the caller knows the tracks come from a new peer connection
        assertTrue(registry.onRemoteStream(second, listOf(MediaType.AUDIO), null, createContainer = createContainer) is RemoteStreamRegistry.Result.Duplicate)
        val result = registry.onRemoteStream(second, listOf(MediaType.AUDIO), null, rewireEvenIfSameIds = true, createContainer = createContainer)

        val rewired = result as RemoteStreamRegistry.Result.Rewired
        assertSame(first, rewired.stream)
        assertEquals(mapOf("t1" to "t1"), rewired.trackIds)
        assertEquals(1, container.audioTracks.size)
        assertSame(newTrack, container.audioTracks.single())
        verifyOrder {
            container.removeTrack(oldTrack)
            container.addTrack(newTrack)
        }
    }

    @Test
    fun `the same tracks reported again are a duplicate`() {
        registry.onRemoteStream(native("s1", "t1"), listOf(MediaType.AUDIO), null, createContainer = createContainer)

        val again = registry.onRemoteStream(native("s1", "t1"), listOf(MediaType.AUDIO), null, createContainer = createContainer)

        assertTrue(again is RemoteStreamRegistry.Result.Duplicate)
    }

    @Test
    fun `remove takes the track out before disposing the container`() {
        registry.onRemoteStream(native("s1", "t1"), listOf(MediaType.AUDIO), null, createContainer = createContainer)
        val container = containers.getValue("s1")
        val track = container.audioTracks.single()

        assertNotNull(registry.remove("s1"))

        verifyOrder {
            container.removeTrack(track)
            container.dispose()
        }
        assertTrue(registry.onRemoteStream(native("s1", "t2"), listOf(MediaType.AUDIO), null, createContainer = createContainer) is RemoteStreamRegistry.Result.New)
    }

    @Test
    fun `clear disposes every container`() {
        registry.onRemoteStream(native("s1", "t1"), listOf(MediaType.AUDIO), null, createContainer = createContainer)
        registry.onRemoteStream(native("s2", "t2"), listOf(MediaType.AUDIO), null, createContainer = createContainer)

        registry.clear()

        verify(exactly = 1) { containers.getValue("s1").dispose() }
        verify(exactly = 1) { containers.getValue("s2").dispose() }
        assertTrue(registry.streamIds().isEmpty())
    }

    @Test
    fun `no facade is made once the media is released`() {
        assertNull(registry.onRemoteStream(native("s1", "t1"), listOf(MediaType.AUDIO), null) { null })
    }

    private fun native(id: String, trackId: String): MediaStream {
        val stream = mockk<MediaStream>(relaxed = true)
        every { stream.id } returns id
        val track = mockk<AudioTrack>(relaxed = true).also { every { it.id() } returns trackId }
        setTracks(stream, mutableListOf(track))
        return stream
    }

    /** A container whose addTrack/removeTrack really change its track list. */
    private fun container(id: String): MediaStream {
        val stream = mockk<MediaStream>(relaxed = true)
        every { stream.id } returns id
        val tracks = mutableListOf<AudioTrack>()
        setTracks(stream, tracks)
        // As the native stream does: one track per id, a second with the same id is refused
        every { stream.addTrack(any<AudioTrack>()) } answers {
            val track = firstArg<AudioTrack>()
            if (tracks.any { it.id() == track.id() }) {
                false
            } else {
                tracks.add(track)
            }
        }
        every { stream.removeTrack(any<AudioTrack>()) } answers { tracks.remove(firstArg<AudioTrack>()) }
        return stream
    }

    // audioTracks is a public final Java field, which a mock leaves unset
    private fun setTracks(stream: MediaStream, tracks: MutableList<AudioTrack>) {
        MediaStream::class.java.getDeclaredField("audioTracks").also { it.isAccessible = true }.set(stream, tracks)
    }
}
