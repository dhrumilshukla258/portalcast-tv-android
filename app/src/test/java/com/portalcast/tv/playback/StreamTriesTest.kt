package com.portalcast.tv.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamTriesTest {
    @Test
    fun `a refused link is asked for anew once, and again after a minute of playing`() {
        val tries = StreamTries()
        assertTrue(tries.mayAskAnew())
        tries.opened()
        tries.played(59_000)
        assertFalse("it opened, but is refused each time", tries.mayAskAnew())
        tries.opened()
        tries.played(59_000)
        assertFalse("each opening counts its own minute", tries.mayAskAnew())
        tries.played(1_000)
        assertTrue(tries.mayAskAnew())
    }

    @Test
    fun `a live stream that ends is opened again with a growing pause`() {
        val tries = StreamTries()
        val pauses = List(7) { tries.opened(); tries.reopenPauseMs() }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), pauses)
        tries.played(60_000)
        assertEquals(1_000L, tries.reopenPauseMs())
    }
}
