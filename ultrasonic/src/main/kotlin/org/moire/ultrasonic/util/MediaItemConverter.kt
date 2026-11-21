/*
 * MediaItemConverter.kt
 * Copyright (C) 2009-2022 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.util

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import androidx.core.net.toUri
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
import androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC
import androidx.media3.common.StarRating
import java.text.DateFormat
import java.text.ParseException
import java.util.Date
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.provider.AlbumArtContentProvider

// Copied from androidx.media.utils.MediaConstants in order to avoid importing a whole dependency
// for a single string value
private const val DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE =
    "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"

object MediaItemConverter {
    /**
     * Entries kept by each of the two caches below. Every full-queue operation (publishing the
     * queue, saving the playback state, the Up Next list) converts every queued item back with
     * `toTrack()`, so a queue larger than this misses on every item of every pass: on a Pixel 7
     * the cost per transition went from 3 ms at 250 tracks to 31 ms at 251 and 395 ms at 1,000.
     * With 2,000 entries it stays at 9 ms at 1,000 tracks (docs/technical/TAKI_QUEUE_SCALABILITY.md).
     *
     * Twice the largest queue validated (1,000), because browse and search lists share these caches.
     * `QueueLimitCacheGuardTest` fails if MAX_QUEUE_SIZE is raised without revisiting this.
     */
    internal const val CACHE_SIZE = 2_000
    private const val CACHE_EXPIRY_MINUTES = 10L

    val mediaItemCache: LRUCache<String, TimeLimitedCache<MediaItem>> = LRUCache(CACHE_SIZE)
    val trackCache: LRUCache<String, TimeLimitedCache<Track>> = LRUCache(CACHE_SIZE)

    /**
     * Adds a MediaItem to the cache with default expiry time
     */
    fun addToCache(key: String, item: MediaItem) {
        val cache: TimeLimitedCache<MediaItem> = TimeLimitedCache(CACHE_EXPIRY_MINUTES)
        cache.set(item)
        mediaItemCache.put(key, cache)
    }

    /**
     * Add a Track object to the cache with default expiry time
     */
    fun addToCache(key: String, item: Track) {
        val cache: TimeLimitedCache<Track> = TimeLimitedCache(CACHE_EXPIRY_MINUTES)
        cache.set(item)
        trackCache.put(key, cache)
    }
}

/**
 * Extension function to convert a Track to an MediaItem, using the cache if possible
 */
fun Track.toMediaItem(mediaId: String = id): MediaItem = toMediaItem(mediaId) { Settings.maxBitRate }

/**
 * Converts the tracks of one list with a single evaluation of the stream bitrate.
 *
 * [Settings.maxBitRate] asks the system for the network state and reads a preference on every
 * call, and it gives the same answer for every track converted in the same moment. Reading it
 * per track was about 60% of the conversion time of a list (measured on a Pixel 7, see
 * docs/technical/TAKI_QUEUE_SCALABILITY.md).
 *
 * The bitrate is read when the first track that is not already cached is converted, so it is
 * the bitrate of the network at conversion time, exactly as for a single [toMediaItem] call; a
 * list whose items are all cached never reads it. A batch is meant for one list, converted in
 * one go: do not keep it.
 */
class MediaItemBatch internal constructor(maxBitRate: () -> Int) {
    constructor() : this({ Settings.maxBitRate })

    private val bitrate: Int by lazy(maxBitRate)

    fun convert(track: Track, mediaId: String = track.id): MediaItem =
        track.toMediaItem(mediaId) { bitrate }
}

/** Converts a list of tracks, evaluating the stream bitrate once. See [MediaItemBatch]. */
fun List<Track>.toMediaItems(): List<MediaItem> = toMediaItems(MediaItemBatch())

internal fun List<Track>.toMediaItems(batch: MediaItemBatch): List<MediaItem> =
    map { batch.convert(it) }

/**
 * The conversion itself. [maxBitRate] is only asked when the item is not in the cache.
 */
@Suppress("LongMethod")
internal fun Track.toMediaItem(mediaId: String, maxBitRate: () -> Int): MediaItem {
    // Check Cache
    val cachedItem = MediaItemConverter.mediaItemCache[mediaId]?.get()
    if (cachedItem != null) return cachedItem

    // No cache hit, generate it
    val filePath = FileUtil.getSongFile(this)
    val bitrate = maxBitRate()
    val uri = "$id|$bitrate|$filePath"

    val artworkUri = AlbumArtContentProvider.mapArtworkToContentProviderUri(this)

    val mediaItem = buildMediaItem(
        title = title ?: "",
        mediaId = mediaId,
        isPlayable = !isDirectory,
        isBrowsable = isDirectory,
        album = album,
        artist = artist,
        genre = genre,
        sourceUri = uri.toUri(),
        imageUri = artworkUri,
        starred = starred,
        group = null,
        mediaType = if (isDirectory) {
            MEDIA_TYPE_FOLDER_MIXED
        } else {
            MEDIA_TYPE_MUSIC
        }
    )

    val metadataBuilder = mediaItem.mediaMetadata.buildUpon()
        .setTrackNumber(track)
        .setReleaseYear(year)
        .setTotalTrackCount(songCount?.toInt())
        .setDiscNumber(discNumber)

    mediaItem.mediaMetadata.extras?.putInt("serverId", serverId)
    mediaItem.mediaMetadata.extras?.putString("parent", parent)
    mediaItem.mediaMetadata.extras?.putString("albumId", albumId)
    mediaItem.mediaMetadata.extras?.putString("artistId", artistId)
    mediaItem.mediaMetadata.extras?.putString("contentType", contentType)
    mediaItem.mediaMetadata.extras?.putString("suffix", suffix)
    mediaItem.mediaMetadata.extras?.putString("transcodedContentType", transcodedContentType)
    mediaItem.mediaMetadata.extras?.putString("transcodedSuffix", transcodedSuffix)
    mediaItem.mediaMetadata.extras?.putString("coverArt", coverArt)
    if (size != null) mediaItem.mediaMetadata.extras?.putLong("size", size!!)
    if (duration != null) mediaItem.mediaMetadata.extras?.putInt("duration", duration!!)
    if (bitRate != null) mediaItem.mediaMetadata.extras?.putInt("bitRate", bitRate!!)
    mediaItem.mediaMetadata.extras?.putString("path", path)
    mediaItem.mediaMetadata.extras?.putBoolean("isVideo", isVideo)
    mediaItem.mediaMetadata.extras?.putBoolean("starred", starred)
    mediaItem.mediaMetadata.extras?.putString("type", type)
    if (created != null) {
        mediaItem.mediaMetadata.extras?.putString(
            "created",
            DateFormat.getDateInstance().format(created!!)
        )
    }
    mediaItem.mediaMetadata.extras?.putInt("closeness", closeness)
    mediaItem.mediaMetadata.extras?.putInt("bookmarkPosition", bookmarkPosition)
    mediaItem.mediaMetadata.extras?.putString("name", name)

    if (userRating != null) {
        mediaItem.mediaMetadata.extras?.putInt("userRating", userRating!!)
        // Deliberately NOT calling metadataBuilder.setUserRating(StarRating(...)) here (as this
        // used to) - it would overwrite the HeartRating that buildMediaItem() already set above
        // from `starred`, and metadataBuilder inherits that value unchanged if left alone. The
        // app UI dropped 5-star rating for a single heart a while ago (see HANDOFF.md), but a
        // track can still carry a legacy non-null userRating from the server's old 5-star field,
        // and MediaMetadata.userRating's *type* (Heart vs Star) is what the OS derives its
        // rating control from for the system media notification and Android Auto - a non-null
        // legacy userRating here was silently swapping their heart icon for a 5-star widget the
        // app itself no longer has anywhere. userRating is still kept in `extras` above for
        // whatever legacy internal reads still expect it.
    }
    if (averageRating != null) {
        mediaItem.mediaMetadata.extras?.putFloat("averageRating", averageRating!!)
        metadataBuilder.setOverallRating(StarRating(5, averageRating!!))
    }

    val item = mediaItem.buildUpon().setMediaMetadata(metadataBuilder.build()).build()

    // Add MediaItem and Track to the cache
    MediaItemConverter.addToCache(mediaId, item)
    MediaItemConverter.addToCache(mediaId, this)

    return item
}

/**
 * Convenience function to get the Track Id of the MediaItem
 */
fun MediaItem.getTrackId(): String = mediaId

/**
 * Updates the "starred" metadata of the MediaItem
 */
fun MediaItem.setStarred(starred: Boolean) {
    mediaMetadata.extras?.putBoolean("starred", starred)
    MediaItemConverter.trackCache[mediaId]?.clear()
    MediaItemConverter.mediaItemCache[mediaId]?.clear()
}

/**
 * Updates the "userRating" metadata of the MediaItem
 */
fun MediaItem.setRating(rating: Int) {
    mediaMetadata.extras?.putInt("userRating", rating)
    MediaItemConverter.trackCache[mediaId]?.clear()
    MediaItemConverter.mediaItemCache[mediaId]?.clear()
}

/**
 * Extension function to convert a MediaItem to a Track, using the cache if possible
 */
@Suppress("ComplexMethod", "LongMethod")
fun MediaItem.toTrack(cacheResult: Boolean = true): Track {
    // Check Cache
    val cachedTrack = MediaItemConverter.trackCache[mediaId]?.get()
    if (cachedTrack != null) return cachedTrack

    // No cache hit, generate it
    val created = mediaMetadata.extras?.getString("created")
    val createdDate = safeParseDate(created)

    val track = Track(
        mediaId,
        mediaMetadata.extras?.getInt("serverId") ?: -1,
        mediaMetadata.extras?.getString("parent"),
        !(mediaMetadata.isPlayable ?: true),
        mediaMetadata.title as String?,
        mediaMetadata.albumTitle as String?,
        mediaMetadata.extras?.getString("albumId"),
        mediaMetadata.artist as String?,
        mediaMetadata.extras?.getString("artistId"),
        mediaMetadata.trackNumber,
        mediaMetadata.releaseYear,
        mediaMetadata.genre as String?,
        mediaMetadata.extras?.getString("contentType"),
        mediaMetadata.extras?.getString("suffix"),
        mediaMetadata.extras?.getString("transcodedContentType"),
        mediaMetadata.extras?.getString("transcodedSuffix"),
        mediaMetadata.extras?.getString("coverArt"),
        if (mediaMetadata.extras?.containsKey("size") == true) {
            mediaMetadata.extras?.getLong("size")
        } else {
            null
        },
        mediaMetadata.totalTrackCount?.toLong(),
        if (mediaMetadata.extras?.containsKey("duration") == true) {
            mediaMetadata.extras?.getInt("duration")
        } else {
            null
        },
        if (mediaMetadata.extras?.containsKey("bitRate") == true) {
            mediaMetadata.extras?.getInt("bitRate")
        } else {
            null
        },
        mediaMetadata.extras?.getString("path"),
        mediaMetadata.extras?.getBoolean("isVideo") ?: false,
        resolveStarred(mediaMetadata),
        mediaMetadata.discNumber,
        mediaMetadata.extras?.getString("type"),
        createdDate,
        mediaMetadata.extras?.getInt("closeness", 0) ?: 0,
        mediaMetadata.extras?.getInt("bookmarkPosition", 0) ?: 0,
        mediaMetadata.extras?.getInt("userRating", 0) ?: 0,
        mediaMetadata.extras?.getFloat("averageRating", 0F) ?: 0F,
        mediaMetadata.extras?.getString("name")
    )
    if (cacheResult) {
        // Add MediaItem and Track to the cache
        MediaItemConverter.addToCache(mediaId, track)
        MediaItemConverter.addToCache(mediaId, this)
    }

    return track
}

/**
 * Resolves the liked/starred state of a track [MediaItem].
 *
 * The `"starred"` extra is authoritative: `Track.toMediaItem()` writes it together with
 * [buildMediaItem]'s [HeartRating] from the same value, and [MediaItem.setStarred] (the like
 * toggle) can only patch that mutable extras [android.os.Bundle] afterwards - a
 * [MediaMetadata], and its `userRating`, is immutable. Reading `userRating` instead would keep
 * resetting a just-liked track to its pre-like state on every player surface (issue #1).
 *
 * MediaItems built straight through [buildMediaItem] (folder / root browse nodes) carry no
 * `"starred"` extra; there the `userRating` [HeartRating] is the only signal.
 */
private fun resolveStarred(metadata: MediaMetadata): Boolean {
    val extras = metadata.extras
    if (extras?.containsKey("starred") == true) return extras.getBoolean("starred", false)
    val heartRating = metadata.userRating
    return heartRating is HeartRating && heartRating.isHeart
}

private fun safeParseDate(created: String?): Date? = if (created != null) {
    try {
        DateFormat.getDateInstance().parse(created)
    } catch (_: ParseException) {
        null
    }
} else {
    null
}

/**
 * Build a new MediaItem from a list of attributes.
 * Especially useful to create folder entries in the Auto interface.
 */
@SuppressLint("UnsafeOptInUsageError")
@Suppress("LongParameterList")
fun buildMediaItem(
    title: String,
    mediaId: String,
    isPlayable: Boolean,
    isBrowsable: Boolean = false,
    album: String? = null,
    artist: String? = null,
    genre: String? = null,
    sourceUri: Uri? = null,
    imageUri: Uri? = null,
    starred: Boolean = false,
    group: String? = null,
    mediaType: @MediaMetadata.MediaType Int? = null
): MediaItem {
    val metadataBuilder = MediaMetadata.Builder()
        .setAlbumTitle(album)
        .setTitle(title)
        .setSubtitle(artist) // Android Auto only displays this field with Title
        .setArtist(artist)
        .setAlbumArtist(artist)
        .setGenre(genre)
        .setUserRating(HeartRating(starred))
        .setIsBrowsable(isBrowsable)
        .setIsPlayable(isPlayable)

    if (imageUri != null) {
        metadataBuilder.setArtworkUri(imageUri)
    }

    if (mediaType != null) {
        metadataBuilder.setMediaType(mediaType)
    }

    if (group != null) {
        metadataBuilder.setExtras(
            Bundle().apply {
                putString(
                    DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE,
                    group
                )
            }
        )
    } else {
        metadataBuilder.setExtras(Bundle())
    }

    val metadata = metadataBuilder.build()

    val mediaItemBuilder = MediaItem.Builder()
        .setMediaId(mediaId)
        .setMediaMetadata(metadata)
        .setUri(sourceUri)

    if (sourceUri != null) {
        mediaItemBuilder.setRequestMetadata(
            MediaItem.RequestMetadata.Builder()
                .setMediaUri(sourceUri)
                .build()
        )
    }

    return mediaItemBuilder.build()
}
