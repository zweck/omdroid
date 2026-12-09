package com.phoshdroid.app.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceCaptureTest {
    @Test
    fun `error codes mirror the framework constants`() {
        assertEquals(6, VoiceCapture.ERROR_SPEECH_TIMEOUT)
        assertEquals(7, VoiceCapture.ERROR_NO_MATCH)
    }

    @Test
    fun `restarts after a final while the page keeps capture open`() {
        assertTrue(VoiceCapture.shouldRestart(null, stoppedByUser = false, captureLive = true))
    }

    @Test
    fun `restarts silently on speech timeout and no match`() {
        assertTrue(VoiceCapture.shouldRestart(6, stoppedByUser = false, captureLive = true))
        assertTrue(VoiceCapture.shouldRestart(7, stoppedByUser = false, captureLive = true))
    }

    @Test
    fun `does not restart on a real recognition error`() {
        for (code in listOf(1, 2, 3, 4, 5, 8, 9, 10, 11, 12, 13)) {
            assertFalse(
                VoiceCapture.shouldRestart(code, stoppedByUser = false, captureLive = true),
                "error code $code must be reported, not restarted",
            )
        }
    }

    @Test
    fun `never restarts after the page stopped`() {
        assertFalse(VoiceCapture.shouldRestart(null, stoppedByUser = true, captureLive = true))
        assertFalse(VoiceCapture.shouldRestart(6, stoppedByUser = true, captureLive = true))
        assertFalse(VoiceCapture.shouldRestart(7, stoppedByUser = true, captureLive = true))
    }

    @Test
    fun `never restarts when capture is not open`() {
        assertFalse(VoiceCapture.shouldRestart(null, stoppedByUser = false, captureLive = false))
        assertFalse(VoiceCapture.shouldRestart(6, stoppedByUser = false, captureLive = false))
        assertFalse(VoiceCapture.shouldRestart(7, stoppedByUser = false, captureLive = false))
    }
}
