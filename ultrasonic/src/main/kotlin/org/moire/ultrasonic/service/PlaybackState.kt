package org.moire.ultrasonic.service

import androidx.media3.session.MediaSession
import java.io.Serializable
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.util.toMediaItems

/**
 * Represents the state of the Media Player implementation
 */
data class PlaybackState(
    val songs: List<Track> = listOf(),
    val currentPlayingIndex: Int = 0,
    val currentPlayingPosition: Int = 0,
    var shufflePlay: Boolean = false,
    var repeatMode: Int = 0,
    /**
     * The play order while Shuffle was on: queue positions in the order they play. Null when Shuffle was
     * off, when the queue was cut to the size limit, and in states saved before the order was recorded
     * (those still read, and restore with the player's own new order as they always did).
     */
    val shuffleOrder: IntArray? = null,
    /** [queueFingerprint] of the queue [shuffleOrder] was recorded for, so it is never applied to another. */
    val shuffleOrderFingerprint: Long? = null
) : Serializable {
    companion object {
        private const val serialVersionUID = -293487987L
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
fun PlaybackState.toMediaItemsWithStartPosition(): MediaSession.MediaItemsWithStartPosition =
    MediaSession.MediaItemsWithStartPosition(
        songs.toMediaItems(),
        currentPlayingIndex,
        currentPlayingPosition.toLong()
    )
