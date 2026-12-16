package com.phoshdroid.app.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AndroidTorchTest {
    @Test fun `picks back-facing flash camera first and falls back to any flash camera`() {
        assertEquals(
            "1",
            AndroidTorchState.pickCameraId(
                listOf(
                    TorchCameraInfo(id = "0", backFacing = false, hasFlash = true),
                    TorchCameraInfo(id = "1", backFacing = true, hasFlash = true),
                    TorchCameraInfo(id = "2", backFacing = true, hasFlash = false),
                ),
            ),
        )
        assertEquals(
            "0",
            AndroidTorchState.pickCameraId(
                listOf(
                    TorchCameraInfo(id = "0", backFacing = false, hasFlash = true),
                    TorchCameraInfo(id = "1", backFacing = true, hasFlash = false),
                ),
            ),
        )
        assertNull(
            AndroidTorchState.pickCameraId(
                listOf(TorchCameraInfo(id = "0", backFacing = true, hasFlash = false)),
            ),
        )
    }

    @Test fun `tracks availability and enabled state only for the selected camera`() {
        val state = AndroidTorchState()
        assertEquals("0", state.configure(listOf(TorchCameraInfo("0", backFacing = true, hasFlash = true))))
        // Unknown until the platform TorchCallback delivers its initial state.
        assertNull(state.available)
        assertNull(state.enabled)

        // Events for unrelated cameras are ignored.
        assertFalse(state.onTorchModeChanged("1", true))
        assertNull(state.available)
        assertNull(state.enabled)

        assertTrue(state.onTorchModeChanged("0", false))
        assertEquals(true, state.available)
        assertEquals(false, state.enabled)
        // Duplicate callbacks do not trigger extra snapshot writes.
        assertFalse(state.onTorchModeChanged("0", false))

        assertTrue(state.onTorchModeChanged("0", true))
        assertEquals(true, state.available)
        assertEquals(true, state.enabled)

        // Camera occupied by another app makes torch temporarily unavailable.
        assertTrue(state.onTorchModeUnavailable("0"))
        assertEquals(false, state.available)
        assertNull(state.enabled)
        assertFalse(state.onTorchModeUnavailable("0"))

        // Returning from the camera restores availability and state.
        assertTrue(state.onTorchModeChanged("0", false))
        assertEquals(true, state.available)
        assertEquals(false, state.enabled)

        state.clear()
        assertNull(state.cameraId)
        assertNull(state.available)
        assertNull(state.enabled)
    }

    @Test fun `reports unavailable when no camera has a flash LED`() {
        val state = AndroidTorchState()
        assertNull(state.configure(listOf(TorchCameraInfo("0", backFacing = true, hasFlash = false))))
        assertEquals(false, state.available)
        assertNull(state.enabled)
        assertFalse(state.onTorchModeChanged("0", true))
    }
}
