package org.moire.ultrasonic.api.subsonic.response

import com.fasterxml.jackson.annotation.JsonProperty
import org.moire.ultrasonic.api.subsonic.SubsonicAPIVersions
import org.moire.ultrasonic.api.subsonic.SubsonicError
import org.moire.ultrasonic.api.subsonic.models.MusicDirectoryChild

/**
 * `getSimilarSongs2`: `{"subsonic-response": {"similarSongs2": {"song": [...]}}}`.
 *
 * Servers differ in how they say "nothing similar": an empty list, an empty `similarSongs2` object, no
 * `similarSongs2` key at all, or an explicit null. All of them read as an empty [songsList].
 */
class GetSimilarSongs2Response(
    status: Status,
    version: SubsonicAPIVersions,
    error: SubsonicError?,
    @JsonProperty("similarSongs2") private val similarSongs: SimilarSongs2Wrapper? = null
) : SubsonicResponse(status, version, error) {
    val songsList: List<MusicDirectoryChild> get() = similarSongs?.songs.orEmpty()
}

data class SimilarSongs2Wrapper(@JsonProperty("song") val songs: List<MusicDirectoryChild>? = null)
