package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackLanguageToRememberTest {
    @Test
    fun `track codes become the code used in settings`() {
        assertEquals("hi", trackLanguageToRemember("hin"))
        assertEquals("hi", trackLanguageToRemember("Hindi"))
        assertEquals("en", trackLanguageToRemember("en-US"))
        assertEquals("pt-br", trackLanguageToRemember("Portuguese (BR)"))
    }

    @Test
    fun `tracks without a real language are not remembered`() {
        assertNull(trackLanguageToRemember(null))
        assertNull(trackLanguageToRemember(""))
        assertNull(trackLanguageToRemember("und"))
    }
}
