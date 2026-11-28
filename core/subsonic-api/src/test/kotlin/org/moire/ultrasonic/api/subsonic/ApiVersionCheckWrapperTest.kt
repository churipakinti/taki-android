package org.moire.ultrasonic.api.subsonic

import kotlinx.coroutines.test.runTest
import org.amshove.kluent.`should throw`
import org.amshove.kluent.shouldNotBe
import org.junit.Test
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.kotlin.mock
import org.moire.ultrasonic.api.subsonic.SubsonicAPIVersions.V1_1_0
import org.moire.ultrasonic.api.subsonic.SubsonicAPIVersions.V1_2_0
import org.moire.ultrasonic.api.subsonic.models.AlbumListType.BY_GENRE

/**
 * Unit test for [ApiVersionCheckWrapper].
 */
class ApiVersionCheckWrapperTest {
    private val apiMock = mock<SubsonicAPIDefinition>()
    private val wrapper = ApiVersionCheckWrapper(apiMock, V1_1_0, isRealProtocolVersion = true)

    @Test
    fun `Should just call real api for ping`() {
        wrapper.ping()

        verify(apiMock).ping()
    }

    @Test
    fun `Should throw ApiNotSupportedException when current api level is too low for call`() {
        val throwCall = { wrapper.getBookmarks() }

        throwCall `should throw` ApiNotSupportedException::class
        verify(apiMock, never()).getBookmarks()
    }

    @Test
    fun `Should not ask for similar songs from a server older than api 1_11_0`() = runTest {
        wrapper.currentApiVersion = SubsonicAPIVersions.V1_9_0

        val thrown = try {
            wrapper.getSimilarSongs2Suspend("song-1", 50)
            null
        } catch (e: ApiNotSupportedException) {
            e
        }

        thrown shouldNotBe null
        verify(apiMock, never()).getSimilarSongs2Suspend("song-1", 50)
    }

    @Test
    fun `Should ask for similar songs from a server at api 1_11_0 and newer`() = runTest {
        for (version in listOf(SubsonicAPIVersions.V1_11_0, SubsonicAPIVersions.V1_16_0)) {
            wrapper.currentApiVersion = version

            wrapper.getSimilarSongs2Suspend("song-1", 50)

            verify(apiMock, org.mockito.Mockito.atLeastOnce()).getSimilarSongs2Suspend("song-1", 50)
        }
    }

    @Test
    fun `Should throw ApiNotSupportedException when call param is not supported by current api`() =
        runTest {
            wrapper.currentApiVersion = V1_2_0

            wrapper.getAlbumListSuspend(BY_GENRE)
            verify(apiMock).getAlbumListSuspend(BY_GENRE)

            val thrown = try {
                wrapper.getAlbumListSuspend(BY_GENRE, musicFolderId = "12")
                null
            } catch (e: ApiNotSupportedException) {
                e
            }

            thrown shouldNotBe null
            verify(apiMock, never()).getAlbumListSuspend(BY_GENRE, musicFolderId = "12")
        }
}
