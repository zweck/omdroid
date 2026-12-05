package com.phoshdroid.app.launch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class UiModeTest {

    @TempDir
    lateinit var rootfs: File

    private val modeFile: File
        get() = File(rootfs, UiMode.MODE_PATH)

    private val pinFile: File
        get() = File(rootfs, UiMode.PIN_PATH)

    private fun apply(
        keyboard: Boolean = true,
        diagonalInches: Double? = INNER_PANEL,
        thresholdInches: Double = UiModePolicy.DEFAULT_THRESHOLD_INCHES,
    ): UiModeOutcome =
        UiModeFile(rootfs).apply(
            keyboard = keyboard,
            diagonalInches = diagonalInches,
            thresholdInches = thresholdInches,
        )

    @Test
    fun `no pin follows the keyboard and screen rule`() {
        assertEquals(
            UiMode.DESKTOP,
            UiModePolicy.target(
                pin = null,
                current = null,
                keyboard = true,
                diagonalInches = INNER_PANEL,
                thresholdInches = UiModePolicy.DEFAULT_THRESHOLD_INCHES,
            ),
        )
        assertEquals(
            UiMode.MOBILE,
            UiModePolicy.target(
                pin = null,
                current = null,
                keyboard = false,
                diagonalInches = INNER_PANEL,
                thresholdInches = UiModePolicy.DEFAULT_THRESHOLD_INCHES,
            ),
        )
    }

    @Test
    fun `the default pin is auto even when the file is missing or garbage`() {
        assertEquals(UiMode.AUTO, UiMode.normalisePin(null))
        assertEquals(UiMode.AUTO, UiMode.normalisePin(""))
        assertEquals(UiMode.AUTO, UiMode.normalisePin("Desktop please"))
        assertEquals(UiMode.DESKTOP, UiMode.normalisePin(" desktop\n"))
    }

    @Test
    fun `a pin stops the host writing anything`() {
        assertEquals(
            null,
            UiModePolicy.target(
                pin = "mobile",
                current = "desktop",
                keyboard = true,
                diagonalInches = INNER_PANEL,
                thresholdInches = UiModePolicy.DEFAULT_THRESHOLD_INCHES,
            ),
        )
        assertEquals(
            null,
            UiModePolicy.target(
                pin = "desktop",
                current = "mobile",
                keyboard = false,
                diagonalInches = COVER_PANEL,
                thresholdInches = UiModePolicy.DEFAULT_THRESHOLD_INCHES,
            ),
        )
    }

    @Test
    fun `an unchanged mode is not rewritten`() {
        assertEquals(
            null,
            UiModePolicy.target(
                pin = "auto",
                current = "desktop",
                keyboard = true,
                diagonalInches = INNER_PANEL,
                thresholdInches = UiModePolicy.DEFAULT_THRESHOLD_INCHES,
            ),
        )
        assertEquals(
            null,
            UiModePolicy.target(
                pin = null,
                current = "mobile",
                keyboard = false,
                diagonalInches = INNER_PANEL,
                thresholdInches = UiModePolicy.DEFAULT_THRESHOLD_INCHES,
            ),
        )
    }

    @Test
    fun `an unknown mode file is replaced by the rule`() {
        assertEquals(
            UiMode.DESKTOP,
            UiModePolicy.target(
                pin = null,
                current = "fancy",
                keyboard = true,
                diagonalInches = INNER_PANEL,
                thresholdInches = UiModePolicy.DEFAULT_THRESHOLD_INCHES,
            ),
        )
    }

    @Test
    fun `apply creates the config dir and writes desktop for a keyboard on the inner panel`() {
        val outcome = apply()

        assertEquals(UiMode.DESKTOP, outcome.written)
        assertEquals(UiMode.DESKTOP, outcome.effective)
        assertEquals("desktop", outcome.reason)
        assertEquals("desktop", modeFile.readText().trim())
    }

    @Test
    fun `apply keeps mobile when the keyboard is gone`() {
        apply(keyboard = true)

        val outcome = apply(keyboard = false)

        assertEquals(UiMode.MOBILE, outcome.written)
        assertEquals("mobile", outcome.reason)
        assertEquals("mobile", modeFile.readText().trim())
    }

    @Test
    fun `a cover panel with a keyboard is mobile even on the first start`() {
        val outcome = apply(keyboard = true, diagonalInches = COVER_PANEL)

        assertEquals(UiMode.MOBILE, outcome.written)
        assertEquals("mobile", outcome.reason)
        assertEquals("mobile", modeFile.readText().trim())
    }

    @Test
    fun `an unknown diagonal keeps mobile`() {
        val outcome = apply(keyboard = true, diagonalInches = null)

        assertEquals(UiMode.MOBILE, outcome.written)
        assertEquals(UiMode.MOBILE, outcome.effective)
    }

    @Test
    fun `a second apply with the same state writes nothing`() {
        apply()
        val stamp = modeFile.lastModified()

        val outcome = apply()

        assertNull(outcome.written)
        assertEquals("unchanged", outcome.reason)
        assertEquals(UiMode.DESKTOP, outcome.effective)
        assertEquals(stamp, modeFile.lastModified())
    }

    @Test
    fun `a pinned mode is never overwritten by a rule change`() {
        pinFile.parentFile!!.mkdirs()
        pinFile.writeText("mobile\n")

        val desktopRule = apply(keyboard = true)
        val mobileRule = apply(keyboard = false)

        assertNull(desktopRule.written)
        assertNull(mobileRule.written)
        assertEquals("pinned", desktopRule.reason)
        assertEquals(UiMode.MOBILE, desktopRule.effective)
        assertFalse(modeFile.exists())
    }

    @Test
    fun `a pinned desktop survives a mobile rule`() {
        pinFile.parentFile!!.mkdirs()
        pinFile.writeText("desktop")
        modeFile.parentFile!!.mkdirs()
        modeFile.writeText("desktop")

        val outcome = apply(keyboard = false)

        assertNull(outcome.written)
        assertEquals(UiMode.DESKTOP, outcome.effective)
        assertEquals("desktop", modeFile.readText().trim())
    }

    @Test
    fun `a pin of auto is not a pin`() {
        pinFile.parentFile!!.mkdirs()
        pinFile.writeText("auto\n")

        val outcome = apply()

        assertEquals(UiMode.DESKTOP, outcome.written)
        assertEquals("desktop", modeFile.readText().trim())
    }

    @Test
    fun `a missing mode file is written explicitly on the first start`() {
        val desktop = apply(keyboard = true)
        assertEquals(UiMode.DESKTOP, desktop.written)

        rootfs.deleteRecursively()
        rootfs.mkdirs()
        val mobile = apply(keyboard = false)

        assertEquals(UiMode.MOBILE, mobile.written)
        assertEquals(UiMode.MOBILE, mobile.effective)
        assertEquals("mobile", mobile.reason)
        assertEquals("mobile", modeFile.readText().trim())
    }

    @Test
    fun `the written file is one clean line with no temp left behind`() {
        apply()

        assertTrue(modeFile.isFile)
        assertEquals(1, modeFile.readLines().size)
        assertEquals(
            listOf("ui"),
            modeFile.parentFile.listFiles()?.map { it.name }?.sorted(),
        )
        assertTrue(modeFile.readText().endsWith("\n"))
    }

    @Test
    fun `the outcome names the mode just written, not the one it replaced`() {
        modeFile.parentFile!!.mkdirs()
        modeFile.writeText("mobile\n")
        val desktop = apply(keyboard = true)
        assertEquals(UiMode.DESKTOP, desktop.written)
        assertEquals(UiMode.DESKTOP, desktop.effective)
        val mobile = apply(keyboard = false)
        assertEquals(UiMode.MOBILE, mobile.written)
        assertEquals(UiMode.MOBILE, mobile.effective)
    }

    @Test
    fun `a pinned outcome names the pin the guest applies`() {
        pinFile.parentFile!!.mkdirs()
        pinFile.writeText("desktop\n")
        modeFile.writeText("mobile\n")
        val outcome = apply(keyboard = false)
        assertEquals(null, outcome.written)
        assertEquals(UiMode.DESKTOP, outcome.effective)
        assertEquals("pinned", outcome.reason)
        assertEquals("mobile", modeFile.readText().trim())
    }

    @Test
    fun `writePin stores the normalised pin the settings screen chooses`() {
        UiModeFile(rootfs).writePin("desktop")

        assertEquals("desktop", pinFile.readText().trim())
        assertEquals(UiMode.DESKTOP, UiModeFile(rootfs).pin())

        UiModeFile(rootfs).writePin("nonsense")

        assertEquals("auto", pinFile.readText().trim())
        assertEquals(UiMode.AUTO, UiModeFile(rootfs).pin())
    }

    private companion object {
        /** The Fold's cover panel, as the owner reports it. */
        const val COVER_PANEL = 6.3

        /** The Fold's inner panel, as the owner reports it. */
        const val INNER_PANEL = 7.8
    }
}
