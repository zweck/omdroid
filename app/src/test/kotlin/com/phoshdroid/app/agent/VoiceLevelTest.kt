package com.phoshdroid.app.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceLevelTest {
    private val level = VoiceLevel()

    @Test
    fun `contract numbers are the tick rate and the clamp band`() {
        assertEquals(80L, VoiceLevel.INTERVAL_MS)
        assertEquals(-2f, VoiceLevel.MIN_DB)
        assertEquals(10f, VoiceLevel.MAX_DB)
    }

    @Test
    fun `emits nothing before capture starts`() {
        assertNull(level.offer(3f, 0L))
    }

    @Test
    fun `emits the first value immediately`() {
        level.start()
        assertEquals(3.5f, level.offer(3.5f, 1_000L))
    }

    @Test
    fun `drops every value inside the eighty millisecond window`() {
        level.start()
        assertEquals(1f, level.offer(1f, 0L))
        assertNull(level.offer(2f, 20L))
        assertNull(level.offer(3f, 79L))
    }

    @Test
    fun `emits the latest value once the window opens`() {
        level.start()
        assertEquals(1f, level.offer(1f, 0L))
        assertNull(level.offer(2f, 20L))
        assertNull(level.offer(3f, 40L))
        assertEquals(4f, level.offer(4f, 90L))
    }

    @Test
    fun `emits again exactly one interval later`() {
        level.start()
        assertEquals(1f, level.offer(1f, 0L))
        assertEquals(2f, level.offer(2f, 80L))
    }

    @Test
    fun `clamps values above the ceiling and below the floor`() {
        level.start()
        assertEquals(10f, level.offer(15f, 0L))
        assertEquals(10f, level.offer(11f, 100L))
        assertEquals(-2f, level.offer(-30f, 200L))
    }

    @Test
    fun `ignores non-finite samples`() {
        level.start()
        assertNull(level.offer(Float.NaN, 0L))
        assertNull(level.offer(Float.POSITIVE_INFINITY, 1L))
        assertEquals(1f, level.offer(1f, 2L))
    }

    @Test
    fun `stops emitting after stop and reads as not capturing`() {
        level.start()
        assertEquals(1f, level.offer(1f, 0L))
        level.stop()
        assertFalse(level.isCapturing)
        assertNull(level.offer(1f, 1_000L))
    }

    @Test
    fun `a new capture resets the window`() {
        level.start()
        assertEquals(1f, level.offer(1f, 0L))
        level.stop()
        level.start()
        assertTrue(level.isCapturing)
        assertEquals(2f, level.offer(2f, 10L))
    }

    @Test
    fun `a restart inside the old window emits at once`() {
        level.start()
        assertEquals(1f, level.offer(1f, 0L))
        level.stop()
        level.start()
        assertEquals(5f, level.offer(5f, 40L))
    }
}
