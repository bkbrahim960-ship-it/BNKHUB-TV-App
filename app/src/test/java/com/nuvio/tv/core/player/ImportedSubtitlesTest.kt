package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImportedSubtitlesTest {
    @Test
    fun `format comes from the content`() {
        assertEquals("srt", subtitleFileExtension("1\r\n00:00:01,000 --> 00:00:02,000\r\nHello"))
        assertEquals("vtt", subtitleFileExtension("\uFEFFWEBVTT\n\n00:01.000 --> 00:02.000\nHello"))
        assertEquals("ass", subtitleFileExtension("[Script Info]\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,,,,,,,Hi"))
        assertNull(subtitleFileExtension("Just some notes"))
    }

    @Test
    fun `language is read from the end of the name`() {
        assertEquals("en", subtitleLanguageFromFileName("Movie.2024.1080p.en.srt"))
        assertEquals("hi", subtitleLanguageFromFileName("Movie.2024.hi.srt"))
        assertEquals("en", subtitleLanguageFromFileName("Movie.2024.en.hi.srt"))
        assertEquals("hi", subtitleLanguageFromFileName("Movie [Hindi].srt"))
        assertEquals("fr", subtitleLanguageFromFileName("Movie.fre.forced.srt"))
        assertEquals("und", subtitleLanguageFromFileName("Movie.2024.1080p.srt"))
        assertEquals("und", subtitleLanguageFromFileName("It.srt"))
    }

    @Test
    fun `other addresses are not read from this device`() {
        assertNull(ImportedSubtitles.textFor("https://example.com/sub-0123456789abcdef.srt"))
        assertNull(ImportedSubtitles.textFor("file:///etc/hosts"))
    }
}
