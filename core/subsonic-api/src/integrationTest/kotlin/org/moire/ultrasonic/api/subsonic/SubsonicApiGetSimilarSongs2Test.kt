package org.moire.ultrasonic.api.subsonic

import kotlinx.coroutines.test.runTest
import org.amshove.kluent.`should be empty`
import org.amshove.kluent.`should be equal to`
import org.amshove.kluent.`should be`
import org.junit.Test
import org.moire.ultrasonic.api.subsonic.response.SubsonicResponse

class SubsonicApiGetSimilarSongs2Test : SubsonicAPIClientTest() {
    @Test
    fun `Should parse similar songs in the order the server returned them`() = runTest {
        mockWebServerRule.enqueueResponse("get_similar_songs2_ok.json")

        val response = client.api.getSimilarSongs2Suspend("song-1", count = 50)

        response.status `should be` SubsonicResponse.Status.OK
        response.songsList.map { it.id } `should be equal to` listOf("song-2", "song-3")
        with(response.songsList.first()) {
            title `should be equal to` "Highway to Hell"
            artist `should be equal to` "AC/DC"
            artistId `should be equal to` "artist-1"
            album `should be equal to` "Highway to Hell"
        }
        with(response.songsList.last()) {
            title `should be equal to` "Paranoid"
            artist `should be equal to` "Black Sabbath"
        }
    }

    @Test
    fun `Should pass the seed id and the count`() = runTest {
        mockWebServerRule.assertRequestParamSuspend(expectedParam = "id=song-1") {
            client.api.getSimilarSongs2Suspend("song-1", count = 50)
        }
        mockWebServerRule.assertRequestParamSuspend(expectedParam = "count=50") {
            client.api.getSimilarSongs2Suspend("song-1", count = 50)
        }
    }

    @Test
    fun `Should not send a count when none is given`() = runTest {
        mockWebServerRule.enqueueResponse("get_similar_songs2_ok.json")

        client.api.getSimilarSongs2Suspend("song-1")

        val request = mockWebServerRule.mockWebServer.takeRequest()
        (request.path!!.contains("count=")) `should be` false
        request.path!!.contains("getSimilarSongs2.view") `should be` true
    }

    @Test
    fun `Should read every way a server says nothing is similar as an empty list`() = runTest {
        for (fixture in listOf(
            "get_similar_songs2_empty_list.json",
            "get_similar_songs2_empty_object.json",
            "get_similar_songs2_no_key.json",
            "get_similar_songs2_null.json",
            "get_similar_songs2_null_song.json"
        )) {
            mockWebServerRule.enqueueResponse(fixture)

            val response = client.api.getSimilarSongs2Suspend("song-1")

            response.status `should be` SubsonicResponse.Status.OK
            response.songsList.`should be empty`()
        }
    }

    @Test
    fun `Should report a server error for an id it does not know`() = runTest {
        mockWebServerRule.enqueueResponse("request_data_not_found_error_response.json")

        val response = client.api.getSimilarSongs2Suspend("unknown")

        response.status `should be` SubsonicResponse.Status.ERROR
        response.error `should be` SubsonicError.RequestedDataWasNotFound
        response.songsList.`should be empty`()
    }
}
