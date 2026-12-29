package com.nuvio.tv.data.music

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

class MusicQueueTest {
    private val a = MusicItem(id = "aaaaaaaaaaa", title = "A")
    private val b = MusicItem(id = "bbbbbbbbbbb", title = "B")
    private val c = MusicItem(id = "ccccccccccc", title = "C")

    private fun titles(state: MusicPlaybackState) = state.queue.map { it.title }

    @Test
    fun playNextKeepsTheCurrentSongCurrent() {
        val playingB = MusicPlaybackState(queue = listOf(a, b, c), index = 1)

        val earlier = playingB.withNext(a)
        assertEquals(b, earlier.current)
        assertEquals(listOf("B", "A", "C"), titles(earlier))

        val later = MusicPlaybackState(queue = listOf(a, b, c), index = 0).withNext(c)
        assertEquals(a, later.current)
        assertEquals(listOf("A", "C", "B"), titles(later))
    }

    @Test
    fun playNextOnTheCurrentSongChangesNothing() {
        val playingB = MusicPlaybackState(queue = listOf(a, b, c), index = 1)
        assertEquals(playingB, playingB.withNext(b))
    }

    @Test
    fun playNextOnAnEmptyQueueLeavesItToBeStarted() {
        val state = MusicPlaybackState().withNext(a)
        assertEquals(listOf("A"), titles(state))
        assertNull(state.current)
    }
}
