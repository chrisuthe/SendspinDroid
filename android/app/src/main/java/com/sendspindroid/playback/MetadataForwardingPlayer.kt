package com.sendspindroid.playback

import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A ForwardingPlayer that provides dynamic metadata for lock screen and notifications.
 *
 * The problem: ExoPlayer's metadata comes from the MediaItem, which is set once when
 * playback starts. For live streams like SendSpin, track metadata changes dynamically
 * but the lock screen shows stale "no title" text.
 *
 * The solution: This wrapper intercepts [getMediaMetadata] calls and returns our
 * current track metadata. The MediaSession uses this player, so lock screen and
 * notifications always show the current track.
 *
 * ## Usage
 * ```kotlin
 * val forwardingPlayer = MetadataForwardingPlayer(exoPlayer)
 * mediaSession = MediaSession.Builder(this, forwardingPlayer).build()
 *
 * // Update metadata when track changes:
 * forwardingPlayer.updateMetadata("Song Title", "Artist Name", "Album", bitmap)
 * ```
 *
 * @param player The underlying ExoPlayer instance
 */
@UnstableApi
class MetadataForwardingPlayer(player: Player) : ForwardingPlayer(player) {

    // Current metadata (updated from Go player callbacks)
    @Volatile
    private var currentTitle: String? = null

    @Volatile
    private var currentArtist: String? = null

    @Volatile
    private var currentAlbum: String? = null

    @Volatile
    private var currentArtworkData: ByteArray? = null

    @Volatile
    private var currentArtworkUri: Uri? = null

    @Volatile
    private var currentAlbumArtist: String? = null

    @Volatile
    private var currentYear: Int? = null

    @Volatile
    private var currentTrackNumber: Int? = null

    // Cached MediaMetadata object (rebuilt when metadata changes)
    @Volatile
    private var cachedMetadata: MediaMetadata = MediaMetadata.EMPTY

    /**
     * Updates the current track metadata.
     *
     * Handles three cases for each string field:
     * - null: Don't update (partial update - preserve existing value)
     * - empty string: Clear the field (track has no data for this field)
     * - non-empty string: Update with new value
     *
     * Call this when receiving metadata updates from the server.
     * The new metadata will be returned by [getMediaMetadata] for
     * lock screen and notification display.
     *
     * @param title Track title (null = preserve, empty = clear)
     * @param artist Track artist (null = preserve, empty = clear)
     * @param album Album name (null = preserve, empty = clear)
     * @param artwork Album artwork bitmap (null = preserve existing)
     * @param artworkUri Artwork URL (null = preserve, empty = clear)
     * @param clearArtwork If true and [artwork] is null, drops the previous image
     *   and URL; an [artworkUri] given with it is kept
     * @param albumArtist Album artist (null or empty = none)
     * @param year Release year (null = none)
     * @param trackNumber Track number on the album (null = none)
     *
     * Unlike the fields above, [albumArtist], [year] and [trackNumber] replace
     * the previous values on every call, so a caller that leaves them out
     * clears them. messaging.md, server/state: "Every message MUST carry the
     * full state of each role object it includes."
     */
    fun updateMetadata(
        title: String?,
        artist: String?,
        album: String?,
        artwork: Bitmap? = null,
        artworkUri: Uri? = null,
        clearArtwork: Boolean = false,
        albumArtist: String? = null,
        year: Int? = null,
        trackNumber: Int? = null
    ) {
        // null = preserve, empty = clear, value = update
        if (title != null) {
            currentTitle = title.ifEmpty { null }
        }
        if (artist != null) {
            currentArtist = artist.ifEmpty { null }
        }
        if (album != null) {
            currentAlbum = album.ifEmpty { null }
        }
        if (clearArtwork && artwork == null) {
            // First, so a URL that comes with it is kept
            currentArtworkData = null
            currentArtworkUri = null
        }
        if (artworkUri != null) {
            currentArtworkUri = if (artworkUri.toString().isEmpty()) null else artworkUri
        }
        currentAlbumArtist = albumArtist?.ifEmpty { null }
        currentYear = year
        currentTrackNumber = trackNumber

        // Handle artwork bitmap
        if (artwork != null) {
            currentArtworkData = ByteArrayOutputStream().use { stream ->
                artwork.compress(Bitmap.CompressFormat.JPEG, 90, stream)
                stream.toByteArray()
            }
        }

        // Rebuild cached metadata
        rebuildMetadata()

        // Notify listeners that metadata changed
        // This triggers the MediaSession to update notifications
        listeners.forEach { listener ->
            listener.onMediaMetadataChanged(cachedMetadata)
        }
    }

    /**
     * Rebuilds the cached MediaMetadata from current values.
     */
    private fun rebuildMetadata() {
        // Build subtitle for Android Auto's DISPLAY_SUBTITLE (e.g. "Artist - Album")
        val subtitle = buildString {
            currentArtist?.let { append(it) }
            currentAlbum?.let {
                if (isNotEmpty()) append(" - ")
                append(it)
            }
        }.ifEmpty { null }

        cachedMetadata = MediaMetadata.Builder()
            .setTitle(currentTitle)
            .setDisplayTitle(currentTitle)
            .setSubtitle(subtitle)  // Android Auto uses DISPLAY_SUBTITLE for second line
            .setArtist(currentArtist)
            .setAlbumTitle(currentAlbum)
            // The track artist stands in when the server sends no album artist.
            .setAlbumArtist(currentAlbumArtist ?: currentArtist)
            // roles/metadata/v1.md: "`year?`: integer - release year". Media3
            // 1.9.0 hands only recordingYear on to the platform session (as
            // METADATA_KEY_YEAR), so it is set as well.
            .setReleaseYear(currentYear)
            .setRecordingYear(currentYear)
            .setTrackNumber(currentTrackNumber)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .setIsPlayable(true)
            .apply {
                // Set both artworkData (for notifications) and artworkUri (for Android Auto)
                currentArtworkData?.let { setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
                currentArtworkUri?.let { setArtworkUri(it) }
            }
            .build()
    }

    /**
     * Clears all metadata (e.g., on disconnect).
     */
    fun clearMetadata() {
        currentTitle = null
        currentArtist = null
        currentAlbum = null
        currentArtworkData = null
        currentArtworkUri = null
        currentAlbumArtist = null
        currentYear = null
        currentTrackNumber = null
        cachedMetadata = MediaMetadata.EMPTY

        listeners.forEach { listener ->
            listener.onMediaMetadataChanged(cachedMetadata)
        }
    }

    /**
     * Returns our dynamic metadata instead of the static MediaItem metadata.
     *
     * This is the key override - MediaSession calls this to get metadata
     * for lock screen and notifications.
     */
    override fun getMediaMetadata(): MediaMetadata {
        return if (currentTitle != null || currentArtist != null) {
            cachedMetadata
        } else {
            super.getMediaMetadata()
        }
    }

    /**
     * Returns the current media item with our enhanced metadata injected.
     *
     * Android Auto's legacy compat bridge reads metadata from the MediaItem
     * (not getMediaMetadata()), so we must override this to include artwork
     * and other enhanced fields.
     */
    override fun getCurrentMediaItem(): MediaItem? {
        val baseItem = super.getCurrentMediaItem() ?: return null
        val metadata = getMediaMetadata()
        if (metadata == MediaMetadata.EMPTY) return baseItem

        return baseItem.buildUpon()
            .setMediaMetadata(metadata)
            .build()
    }

    // Track listeners for metadata change notifications
    // CopyOnWriteArrayList is thread-safe for iteration while allowing concurrent modification
    private val listeners = CopyOnWriteArrayList<Player.Listener>()

    override fun addListener(listener: Player.Listener) {
        super.addListener(listener)
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    override fun removeListener(listener: Player.Listener) {
        super.removeListener(listener)
        listeners.remove(listener)
    }
}
