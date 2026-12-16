package com.phoshdroid.app.launch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

class DesktopUpdateFailureTest {
    @Test fun `classifies direct and wrapped InsufficientSpaceException with exact byte counts`() {
        val direct = DesktopUpdate.InsufficientSpaceException(130_000_000L, 40_000_000L)
        assertEquals(
            DesktopUpdateError.InsufficientSpace(130_000_000L, 40_000_000L),
            DesktopUpdateFailure.classify(direct),
        )
        val wrapped = RuntimeException("outer", direct)
        assertEquals(
            DesktopUpdateError.InsufficientSpace(130_000_000L, 40_000_000L),
            DesktopUpdateFailure.classify(wrapped),
        )
    }

    @Test fun `surfaces check messages directly and includes exception type for IO failures`() {
        assertEquals(
            DesktopUpdateError.Failed("Missing managed desktop"),
            DesktopUpdateFailure.classify(IllegalStateException("Missing managed desktop")),
        )
        assertEquals(
            DesktopUpdateError.Failed("Desktop payload checksum mismatch"),
            DesktopUpdateFailure.classify(IllegalStateException("Desktop payload checksum mismatch")),
        )
        assertEquals(
            DesktopUpdateError.Failed("IOException: No space left on device"),
            DesktopUpdateFailure.classify(IOException("No space left on device")),
        )
    }

    @Test fun `sanitizes control characters, falls back to class name, and bounds length`() {
        assertEquals(
            DesktopUpdateError.Failed("Cannot stage desktop update"),
            DesktopUpdateFailure.classify(IllegalStateException("  Cannot stage\n\tdesktop\r update  ")),
        )
        assertEquals(
            DesktopUpdateError.Failed("IOException"),
            DesktopUpdateFailure.classify(IOException()),
        )
        val longError = DesktopUpdateFailure.classify(IllegalStateException("x".repeat(500))) as DesktopUpdateError.Failed
        assertEquals(240, longError.detail.length)
        assertTrue(longError.detail.endsWith("\u2026"))
    }
}
