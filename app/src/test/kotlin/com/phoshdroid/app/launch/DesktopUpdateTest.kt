package com.phoshdroid.app.launch

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class DesktopUpdateTest {
    @TempDir lateinit var root: File
    private val parent get() = File(root, "usr/share")
    private val live get() = File(parent, "omarchy")
    private val previous get() = File(parent, ".omdroid-desktop-previous")
    private val journal get() = File(parent, ".omdroid-desktop-transaction")

    private fun oldDesktop() {
        File(live, "version").apply { parentFile!!.mkdirs(); writeText("old") }
        File(root, "home/omarchy/project.txt").apply { parentFile!!.mkdirs(); writeText("user work") }
        File(root, "var/lib/pacman/local/custom-package/desc").apply { parentFile!!.mkdirs(); writeText("installed") }
    }

    private fun payload(extra: (TarArchiveOutputStream) -> Unit = {}): ByteArray {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(GZIPOutputStream(bytes)).use { tar ->
            for ((name, content) in mapOf("bin/omarchy" to "#!/bin/bash\n", "shell/shell.qml" to "new shell")) {
                val entry = TarArchiveEntry(name).apply { size = content.length.toLong(); mode = 493 }
                tar.putArchiveEntry(entry)
                tar.write(content.toByteArray())
                tar.closeArchiveEntry()
            }
            extra(tar)
        }
        return bytes.toByteArray()
    }

    private fun manifest(bytes: ByteArray) = DesktopUpdate.Manifest(
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
        "4.6.0-rc1", "745271ccd293fc2e7a233b269004a9926a5c6cb4",
    )

    @Test fun `updates desktop once and preserves user files and installed packages`() {
        oldDesktop()
        val bytes = payload()
        val update = DesktopUpdate(root)
        assertTrue(update.install(manifest(bytes)) { bytes.inputStream() })
        assertTrue(update.pending)
        assertEquals("old", File(previous, "version").readText())
        assertEquals("new shell", File(live, "shell/shell.qml").readText())
        update.confirmBoot()
        assertFalse(update.pending)
        assertFalse(previous.exists())
        assertFalse(update.install(manifest(bytes)) { error("must not read the archive again") })
        assertEquals("user work", File(root, "home/omarchy/project.txt").readText())
        assertEquals("installed", File(root, "var/lib/pacman/local/custom-package/desc").readText())
    }

    @Test fun `checksum failure leaves old desktop usable`() {
        oldDesktop()
        assertThrows(IllegalStateException::class.java) {
            DesktopUpdate(root).install(manifest(payload())) { "truncated download".byteInputStream() }
        }
        assertEquals("old", File(live, "version").readText())
        assertFalse(journal.exists())
    }

    @Test fun `recovers process death before either rename and before boot confirmation`() {
        for (step in 0..2) {
            oldDesktop()
            val bytes = payload()
            journal.writeText(manifest(bytes).sha256 + "\n")
            if (step >= 1) assertTrue(live.renameTo(previous))
            if (step >= 2) File(live, "broken").apply { parentFile!!.mkdirs(); writeText("new") }
            val update = DesktopUpdate(root)
            assertFalse(update.install(manifest(bytes)) { error("interrupted payload must not be unpacked again") })
            assertTrue(update.isRejected(manifest(bytes)))
            assertEquals("old", File(live, "version").readText())
            assertFalse(File(live, "broken").exists())
            assertFalse(journal.exists())
        }
    }

    @Test fun `unconfirmed boot restores old desktop and skips rejected payload on repeated cold starts`() {
        oldDesktop()
        val bytes = payload()
        DesktopUpdate(root).install(manifest(bytes)) { bytes.inputStream() }
        repeat(3) {
            val update = DesktopUpdate(root)
            assertFalse(update.install(manifest(bytes)) { error("rejected payload must not be unpacked again") })
            assertFalse(update.pending)
            assertTrue(update.isRejected(manifest(bytes)))
            assertEquals("old", File(live, "version").readText())
            assertFalse(File(live, DesktopUpdate.ID_FILE).exists())
            update.confirmBoot()
        }
        assertEquals("user work", File(root, "home/omarchy/project.txt").readText())
    }

    @Test fun `a different payload can update after rollback`() {
        oldDesktop()
        val failed = payload()
        DesktopUpdate(root).install(manifest(failed)) { failed.inputStream() }
        DesktopUpdate(root).recover()
        val fixed = payload { tar ->
            tar.putArchiveEntry(TarArchiveEntry("fixed-version").apply { size = 1 })
            tar.write(byteArrayOf(1))
            tar.closeArchiveEntry()
        }
        val update = DesktopUpdate(root)
        assertTrue(update.install(manifest(fixed)) { fixed.inputStream() })
        assertFalse(update.isRejected(manifest(fixed)))
        assertTrue(update.pending)
        update.confirmBoot()
        assertFalse(update.install(manifest(fixed)) { error("confirmed payload must be skipped") })
        assertEquals(manifest(fixed).sha256, File(live, DesktopUpdate.ID_FILE).readText().trim())
    }

    @Test fun `checksum errors before a swap do not reject a valid payload permanently`() {
        oldDesktop()
        val bytes = payload()
        val update = DesktopUpdate(root)
        assertThrows(IllegalStateException::class.java) {
            update.install(manifest(bytes)) { "bad download".byteInputStream() }
        }
        assertFalse(update.isRejected(manifest(bytes)))
        assertTrue(update.install(manifest(bytes)) { bytes.inputStream() })
    }

    @Test fun `rejects escaping archive paths and links before touching live desktop`() {
        oldDesktop()
        for ((name, target) in listOf("../escape" to null, "link" to "../../outside", "bin/link" to "/tmp/outside")) {
            val bytes = payload { tar ->
                val entry = if (target == null) TarArchiveEntry(name) else
                    TarArchiveEntry(name, TarConstants.LF_SYMLINK).apply { linkName = target }
                tar.putArchiveEntry(entry)
                tar.closeArchiveEntry()
            }
            assertThrows(IllegalStateException::class.java) {
                DesktopUpdate(root).install(manifest(bytes)) { bytes.inputStream() }
            }
            assertEquals("old", File(live, "version").readText())
        }
    }

    @Test fun `cleanup never follows old desktop links into user data`() {
        oldDesktop()
        Files.createSymbolicLink(File(live, "user-link").toPath(), File(root, "home/omarchy").toPath())
        val bytes = payload()
        val update = DesktopUpdate(root)
        update.install(manifest(bytes)) { bytes.inputStream() }
        update.confirmBoot()
        assertEquals("user work", File(root, "home/omarchy/project.txt").readText())
    }

    @Test fun `installs the generated pinned release archive`() {
        val assets = File("src/main/assets")
        val payload = File(assets, "desktop.bin")
        assumeTrue(payload.isFile, "Run rootfs/package-desktop.py to build the pinned payload")
        oldDesktop()
        val manifest = File(assets, "desktop.properties").inputStream().use { DesktopUpdate.Manifest.read(it) }
        val update = DesktopUpdate(root)
        assertTrue(update.install(manifest) { payload.inputStream() })
        assertTrue(File(live, "bin/omarchy").canExecute())
        assertTrue(File(live, "omdroid-release.json").readText().contains(manifest.commit))
        assertTrue(File(live, "shell/plugins/panels/network/Panel.qml").readText().contains("Android.AndroidNetworks"))
        assertTrue(File(live, "shell/Android/AndroidState.qml").isFile)
        assertEquals(manifest.sha256, File(live, DesktopUpdate.ID_FILE).readText().trim())
        update.confirmBoot()
    }

    @Test fun `updated desktop waits for a drawn frame instead of accepting a compositor alone`() {
        assertEquals(ReadyDecision.Waiting, LaunchReadiness.decide(false, 30_000, 30_000, true, requireMarker = true))
        assertEquals(ReadyDecision.Done(ReadyReason.MARKER), LaunchReadiness.decide(true, 30_000, 30_000, true, requireMarker = true))
        assertEquals(ReadyDecision.Done(ReadyReason.TIMEOUT), LaunchReadiness.decide(false, 120_000, 120_000, true, requireMarker = true))
    }
}
