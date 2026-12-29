package com.nuvio.tv.core.tmdb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PersonLookupTest {
    private val found = listOf(
        PersonMatch(1, "Steve McQueen", "Acting", 9.0),
        PersonMatch(2, "Steve McQueen", "Directing", 2.0),
        PersonMatch(3, "Penélope Cruz", "Acting", 1.0)
    )

    @Test
    fun `namesakes are split by job`() {
        assertEquals(2, pickPersonByName(found, "Steve McQueen", isCrew = true)?.id)
        assertEquals(1, pickPersonByName(found, "Steve McQueen", isCrew = false)?.id)
    }

    @Test
    fun `only a full name matches, with or without accents`() {
        assertEquals(3, pickPersonByName(found, "Penelope Cruz", isCrew = false)?.id)
        assertNull(pickPersonByName(found, "Penelope", isCrew = false))
    }
}
