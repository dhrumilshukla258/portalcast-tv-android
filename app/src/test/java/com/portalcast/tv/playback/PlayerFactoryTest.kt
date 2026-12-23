package com.portalcast.tv.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerFactoryTest {
    private val mb = 1024L * 1024

    @Test
    fun `the stream loaded ahead leaves the app most of its heap`() {
        for (heap in listOf(96L, 128L, 192L, 256L)) assertTrue("$heap MB", PlayerFactory.bufferBytes(heap * mb) <= heap * mb * 2 / 5)
        // 50 s of a 12 Mbit/s stream on a TV that gives an app 192 MB.
        assertTrue(PlayerFactory.bufferBytes(192 * mb) >= 50 * 12_000_000L / 8)
    }

    @Test
    fun `a 4K stream of 25 Mbit per second is loaded 25 s ahead`() {
        assertEquals(25L, PlayerFactory.bufferBytes(192 * mb) * 8L / 25_000_000)
    }

    @Test
    fun `at least 32 MB but never over half the heap or Media3's own limit`() {
        assertEquals((32 * mb).toInt(), PlayerFactory.bufferBytes(64 * mb))
        assertEquals((24 * mb).toInt(), PlayerFactory.bufferBytes(48 * mb))
        assertEquals((144 * mb).toInt(), PlayerFactory.bufferBytes(Long.MAX_VALUE))
    }
}
