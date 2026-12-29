package com.nuvio.tv.data.repository

import org.junit.Test
import kotlinx.coroutines.runBlocking

class CinemaSourceTest {
    @Test
    fun mapsEpisodeIdsWithoutGuessingMissingEpisodes() = runBlocking {
        val imdb: suspend (Int, String) -> String? = { id, _ -> "tt$id" }
        check(cinemaRequest("anime", "kitsu:19:5", null, null, imdb) == ("series" to "kitsu:19:5"))
        check(cinemaRequest("series", "tt99:2:3", null, null, imdb) == ("series" to "tt99:2:3"))
        check(cinemaRequest("tv", "tmdb:99", 2, 3, imdb) == ("series" to "tt99:2:3"))
        check(cinemaRequest("movie", "tmdb:99", null, null, imdb) == ("movie" to "tt99"))
        check(cinemaRequest("series", "tt99", null, null, imdb) == null)
        check(cinemaRequest("sports", "tt99", null, null, imdb) == null)
    }

    @Test
    fun rejectsSuccessPagesAndNonMediaResponses() {
        check(mediaPrefix(206, "0000ftypmp42".encodeToByteArray()))
        check(mediaPrefix(200, "#EXTM3U\n#EXTINF".encodeToByteArray()))
        check(!mediaPrefix(403, "0000ftypmp42".encodeToByteArray()))
        check(!mediaPrefix(200, "<html>login</html>".encodeToByteArray()))
        check(!mediaPrefix(200, byteArrayOf()))
    }

    @Test
    fun onlyVerifiedLinksReachThePlayer() = runBlocking {
        val links = (1..10).toList()
        val checked = checkedCinemaLinks(links) { if (it == 2) error("gone") else it >= 4 }
        check(checked == listOf(4, 5, 6, 7, 8, 9, 10))
        check(checkedCinemaLinks(links) { false }.isEmpty())
    }

    @Test
    fun filtersUnrelatedAnimeReleases() = runBlocking {
        check(mappedCinemaId("mal:123:2") { """{"kitsu":99}""" } == "kitsu:99:2")
        val matches = animeReleaseFilter("kitsu:99:2") {
            """{"data":{"attributes":{"titles":{"en":"Test Series"},"startDate":"1998-04-03"}}}"""
        }
        check(!matches("Test.Series.(2021).S01E02"))
        check(!matches("Other.Show.S01E02"))
        check(matches("Test.Series.S01E02"))
    }
}
