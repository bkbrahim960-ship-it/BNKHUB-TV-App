package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPlayProviderRankTest {
    @Test
    fun everyMovieSourceHasItsOwnPlaceInTheOrder() {
        val order = listOf(
            "Movy", "HdHub", "Wing", "MovieBox", "4Movies", "LMScript", "MoveNerds", "Hindmoviez", "4KHDHub", "VegaMovies",
            "HDhub4u", "Movies4u", "MoviesDrive", "VidRock", "Punkflix", "PurStream", "NetMovie", "111477", "DesiFlix",
        )
        val ranks = order.map { autoPlayProviderRank("BNKHUB · $it") }
        assertEquals(ranks.sortedDescending(), ranks)
        assertEquals(order.size, ranks.toSet().size)
        assertTrue(ranks.all { it > 0 })
    }

    @Test
    fun bundledBnkHubSourcesKeepTopPriorityWhileLegacyStreamsRemainSupported() {
        assertEquals(100, autoPlayProviderRank("BNKHUB Sources"))
        assertEquals(100, animeProviderRank("BNKHUB"))
        assertEquals(100, autoPlayProviderRank("CinemaOS"))
    }
}
