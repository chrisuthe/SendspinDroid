package com.sendspindroid.playback

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaSession
import androidx.preference.PreferenceManager
import com.sendspindroid.UnifiedServerRepository
import com.sendspindroid.UserSettings
import com.sendspindroid.coordinator.TransportState
import com.sendspindroid.sendspin.SendSpin
import com.sendspindroid.sendspin.protocol.TrackMetadata
import com.sendspindroid.sendspin.protocol.TrackProgress
import io.mockk.every
import io.mockk.just
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.ByteArrayOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * How the service carries the metadata role's album artist, year and track
 * from SendSpin's callback to PlaybackState and on to the session's
 * MediaMetadata, and the album artist and year to the session extras that
 * MainActivity reads. MetadataForwardingPlayer replaces those three on every
 * update, so each of the service's two calls into it must pass them: one
 * that leaves them out wipes them from the session.
 *
 * Title, artist and album it keeps when given null, so for one the track
 * has none of the service must pass "": server/state carries the role's full
 * state (messaging.md), and the last track's must not stay on the lock
 * screen. The platform session reads the forwarding player's
 * getMediaMetadata, which is what these tests read too.
 *
 * The callback, the forwarding player and the URL artwork path are private
 * to the service, so they are reached by reflection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackServiceMetadataTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val prefs = PreferenceManager.getDefaultSharedPreferences(context)
    private var controller: ServiceController<PlaybackService>? = null
    private lateinit var service: PlaybackService
    private lateinit var callback: SendSpin.Callback

    private val compilationTrack = TrackMetadata(
        timestamp = 1,
        title = "Bohemian Rhapsody",
        artist = "Queen",
        albumArtist = "Various Artists",
        album = "Now 44",
        year = 1999,
        track = 7,
        progress = TrackProgress(trackProgress = 0, trackDuration = 354_000, playbackSpeed = 1000),
    )

    /** A track the server has no album artist, year, track or progress for. */
    private val bareTrack = TrackMetadata(timestamp = 2, title = "Radio Edit", artist = "Queen", album = "Singles")

    @Before
    fun setUp() {
        UserSettings.resetForTesting()
        UserSettings.initializeForTesting(prefs, context.getSharedPreferences("sensitive", Context.MODE_PRIVATE))
        mockkObject(UnifiedServerRepository)
        every { UnifiedServerRepository.initialize(any()) } just runs
        every { UnifiedServerRepository.getDefaultServer() } returns null
        mockkConstructor(SendSpin::class)
        every { anyConstructed<SendSpin>().connectionState } returns MutableStateFlow<TransportState>(TransportState.Idle)

        val created = Robolectric.buildService(PlaybackService::class.java).create()
        controller = created
        service = created.get()
        idle()
        callback = PlaybackService::class.java.declaredClasses
            .first { it.simpleName == "SendSpinClientCallback" }
            .getDeclaredConstructor(PlaybackService::class.java)
            .apply { isAccessible = true }
            .newInstance(service) as SendSpin.Callback
    }

    @After
    fun tearDown() {
        controller?.destroy()
        unmockkAll()
        UserSettings.resetForTesting()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun metadataArrives(metadata: TrackMetadata) {
        callback.onMetadataUpdate(metadata, 0L)
        idle()
    }

    private fun forwardingPlayer(): MetadataForwardingPlayer =
        PlaybackService::class.java.getDeclaredField("forwardingPlayer")
            .apply { isAccessible = true }.get(service) as MetadataForwardingPlayer

    private fun sessionMetadata(): MediaMetadata = forwardingPlayer().mediaMetadata

    /** What the service last published to its controllers, MainActivity among them. */
    private fun sessionExtras(): Bundle {
        val session = PlaybackService::class.java.getDeclaredField("mediaSession")
            .apply { isAccessible = true }.get(service) as MediaSession
        return session.sessionExtras
    }

    /** The image fetched from the track's artwork URL reaches the session. */
    private fun urlArtworkArrives() {
        PlaybackService::class.java.getDeclaredMethod("updateMediaSessionArtwork", Bitmap::class.java)
            .apply { isAccessible = true }
            .invoke(service, Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
        idle()
    }

    @Test
    fun `the server's album artist, year and track reach the state and the session`() {
        metadataArrives(compilationTrack)

        val state = service.playbackState.value
        assertEquals("Various Artists", state.albumArtist)
        assertEquals(1999, state.year)
        assertEquals(7, state.track)
        val session = sessionMetadata()
        assertEquals("Various Artists", session.albumArtist?.toString())
        assertEquals(1999, session.releaseYear)
        assertEquals(1999, session.recordingYear)
        assertEquals(7, session.trackNumber)
    }

    @Test
    fun `artwork that arrives after the metadata keeps them on the session`() {
        metadataArrives(compilationTrack)

        urlArtworkArrives()

        val session = sessionMetadata()
        assertNotNull("the artwork reached the session", session.artworkData)
        assertEquals("Various Artists", session.albumArtist?.toString())
        assertEquals(1999, session.recordingYear)
        assertEquals(7, session.trackNumber)
    }

    @Test
    fun `a track without an image shows none of the last track's`() {
        metadataArrives(compilationTrack.copy(artworkUrl = "http://server/1.jpg"))
        urlArtworkArrives()
        assertNotNull(sessionMetadata().artworkData)

        metadataArrives(bareTrack)

        assertNull(sessionMetadata().artworkData)
        assertNull(sessionMetadata().artworkUri)
    }

    @Test
    fun `an image the server clears leaves the session`() {
        metadataArrives(bareTrack)
        val image = ByteArrayOutputStream().also {
            Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        callback.onArtwork(image)
        val deadline = System.currentTimeMillis() + 5_000
        while (sessionMetadata().artworkData == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
            idle()
        }
        assertNotNull(sessionMetadata().artworkData)

        callback.onArtworkCleared()
        idle()

        assertNull(sessionMetadata().artworkData)
    }

    @Test
    fun `the next track's image URL replaces the last track's image`() {
        metadataArrives(compilationTrack.copy(artworkUrl = "http://server/1.jpg"))
        urlArtworkArrives()

        metadataArrives(bareTrack.copy(artworkUrl = "http://server/2.jpg"))

        assertNull(sessionMetadata().artworkData)
        assertEquals("http://server/2.jpg", sessionMetadata().artworkUri?.toString())
    }

    @Test
    fun `a track without them keeps none of the last track's`() {
        metadataArrives(compilationTrack)

        metadataArrives(bareTrack)

        val state = service.playbackState.value
        assertNull(state.albumArtist)
        assertNull(state.year)
        assertNull(state.track)
        val session = sessionMetadata()
        // The track artist stands in for the album artist.
        assertEquals("Queen", session.albumArtist?.toString())
        assertNull(session.releaseYear)
        assertNull(session.recordingYear)
        assertNull(session.trackNumber)
    }

    @Test
    fun `a track without an album shows none of the last track's`() {
        metadataArrives(bareTrack)

        metadataArrives(TrackMetadata(timestamp = 3, title = "Live Aid", artist = "Queen"))

        val session = sessionMetadata()
        assertNull(session.albumTitle)
        // Android Auto's second line is the artist alone.
        assertEquals("Queen", session.subtitle?.toString())
    }

    @Test
    fun `a track without an artist shows none of the last track's`() {
        metadataArrives(bareTrack)

        metadataArrives(TrackMetadata(timestamp = 3, title = "Interlude", album = "Singles"))

        val session = sessionMetadata()
        assertNull(session.artist)
        // The track artist stood in for the album artist, so it goes too.
        assertNull(session.albumArtist)
        assertEquals("Singles", session.subtitle?.toString())
    }

    @Test
    fun `a track without a title shows none of the last track's`() {
        metadataArrives(bareTrack)

        metadataArrives(TrackMetadata(timestamp = 3, artist = "Queen", album = "Singles"))

        val session = sessionMetadata()
        assertNull(session.title)
        assertNull(session.displayTitle)
    }

    @Test
    fun `a cleared track leaves none of the last track's text on the session`() {
        metadataArrives(bareTrack)

        // A metadata object with only a timestamp: the server has no track.
        metadataArrives(TrackMetadata(timestamp = 3))

        // With no title and no artist the session shows SendSpinPlayer's
        // item, which never carries a subtitle. The " - " guard for the
        // subtitle built from the track is in the no-album and no-artist tests.
        val session = sessionMetadata()
        assertNull(session.title)
        assertNull(session.artist)
        assertNull(session.albumTitle)
        assertNull(session.albumArtist)
        assertNull(session.subtitle)
        val item = forwardingPlayer().currentMediaItem
        assertNotNull(item)
        assertNull(item!!.mediaMetadata.title)
        assertNull(item.mediaMetadata.subtitle)
    }

    @Test
    fun `the session extras carry the album artist and year`() {
        metadataArrives(compilationTrack)

        val extras = sessionExtras()
        assertEquals("Various Artists", extras.getString(PlaybackService.EXTRA_ALBUM_ARTIST))
        assertEquals(1999, extras.getInt(PlaybackService.EXTRA_YEAR))
    }

    @Test
    fun `the session extras leave out the album artist and year of a track without them`() {
        metadataArrives(compilationTrack)

        metadataArrives(bareTrack)

        // Absent, with no "" or 0 standing in for "none".
        val extras = sessionExtras()
        assertFalse(extras.containsKey(PlaybackService.EXTRA_ALBUM_ARTIST))
        assertFalse(extras.containsKey(PlaybackService.EXTRA_YEAR))
        assertEquals("Radio Edit", extras.getString(PlaybackService.EXTRA_TITLE))
    }

    @Test
    fun `the playback speed is the progress object's, and 0 without one`() {
        metadataArrives(compilationTrack.copy(progress = TrackProgress(0, 354_000, 1500)))
        assertEquals(1500, service.playbackState.value.playbackSpeed)

        // roles/metadata/v1.md: "`progress?`: object - ... Omitting it clears
        // the client's position", so there is nothing to advance.
        metadataArrives(bareTrack)
        assertEquals(0, service.playbackState.value.playbackSpeed)
    }
}
