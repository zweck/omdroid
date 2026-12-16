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
        assertNotNull(manifest.bytes)
        assertNotNull(manifest.expandedBytes)
        assertEquals(payload.length(), manifest.bytes)
        assertTrue(manifest.expandedBytes!! > 0L)
        val update = DesktopUpdate(root)
        assertTrue(update.install(manifest) { payload.inputStream() })
        assertTrue(File(live, "bin/omarchy").canExecute())
        assertTrue(File(live, "omdroid-release.json").readText().contains(manifest.commit))
        assertTrue(File(live, "shell/plugins/panels/network/Panel.qml").readText().contains("Android.AndroidNetworks"))
        assertTrue(File(live, "shell/Android/AndroidState.qml").isFile)
        assertEquals(manifest.sha256, File(live, DesktopUpdate.ID_FILE).readText().trim())
        update.confirmBoot()
    }

    @Test fun `fails fast with InsufficientSpaceException before opening payload when storage is low`() {
        oldDesktop()
        val bytes = payload()
        val m = manifest(bytes).copy(bytes = 26L * 1024 * 1024, expandedBytes = 70L * 1024 * 1024)
        val required = DesktopUpdate.requiredBytes(m)
        assertEquals((26L + 70L + 32L) * 1024 * 1024, required)
        val low = required - 1L
        val error = assertThrows(DesktopUpdate.InsufficientSpaceException::class.java) {
            DesktopUpdate(root, availableBytes = { low }).install(m) { error("must not open payload when low on space") }
        }
        assertEquals(required, error.requiredBytes)
        assertEquals(low, error.availableBytes)
        assertEquals("old", File(live, "version").readText())
        assertFalse(DesktopUpdate(root).isRejected(m))
        assertFalse(journal.exists())
        // Once space is available, retrying the same manifest succeeds.
        assertTrue(DesktopUpdate(root, availableBytes = { required }).install(m) { bytes.inputStream() })
    }

    @Test fun `uses default space floor when manifest omits size fields`() {
        oldDesktop()
        val bytes = payload()
        val m = manifest(bytes)
        assertNull(m.bytes)
        assertNull(m.expandedBytes)
        assertEquals(DesktopUpdate.DEFAULT_REQUIRED_BYTES, DesktopUpdate.requiredBytes(m))
        val error = assertThrows(DesktopUpdate.InsufficientSpaceException::class.java) {
            DesktopUpdate(root, availableBytes = { DesktopUpdate.DEFAULT_REQUIRED_BYTES - 1L })
                .install(m) { error("must fail before opening payload") }
        }
        assertEquals(DesktopUpdate.DEFAULT_REQUIRED_BYTES, error.requiredBytes)
    }

    @Test fun `already installed or rejected desktop skips the free-space check`() {
        oldDesktop()
        val bytes = payload()
        val m = manifest(bytes)
        val installed = DesktopUpdate(root)
        assertTrue(installed.install(m) { bytes.inputStream() })
        installed.confirmBoot()
        assertFalse(DesktopUpdate(root, availableBytes = { 0L }).install(m) { error("must skip already installed") })

        val failed = payload { tar ->
            tar.putArchiveEntry(TarArchiveEntry("other").apply { size = 1 })
            tar.write(byteArrayOf(2))
            tar.closeArchiveEntry()
        }
        val fm = manifest(failed)
        DesktopUpdate(root).install(fm) { failed.inputStream() }
        DesktopUpdate(root).recover()
        assertFalse(DesktopUpdate(root, availableBytes = { 0L }).install(fm) { error("must skip rejected") })
    }

    @Test fun `manifest read parses optional archive and expanded sizes and rejects invalid ones`() {
        val sha = "a".repeat(64)
        val commit = "b".repeat(40)
        val withSizes = DesktopUpdate.Manifest.read(
            "format=1\nversion=4.6.0\ncommit=$commit\nsha256=$sha\nbytes=26000000\nexpanded_bytes=70000000\n".byteInputStream(),
        )
        assertEquals(26_000_000L, withSizes.bytes)
        assertEquals(70_000_000L, withSizes.expandedBytes)

        val withoutSizes = DesktopUpdate.Manifest.read(
            "format=1\nversion=4.6.0\ncommit=$commit\nsha256=$sha\n".byteInputStream(),
        )
        assertNull(withoutSizes.bytes)
        assertNull(withoutSizes.expandedBytes)

        for (bad in listOf("bytes=0", "bytes=-5", "bytes=abc", "expanded_bytes=0", "expanded_bytes=999999999999")) {
            assertThrows(IllegalArgumentException::class.java) {
                DesktopUpdate.Manifest.read("format=1\ncommit=$commit\nsha256=$sha\n$bad\n".byteInputStream())
            }
        }
    }

    @Test fun `cleanup removes read-only directories from previous desktop tree`() {
        oldDesktop()
        val readOnlyDir = File(live, "readonly").apply { mkdirs() }
        val readOnlyFile = File(readOnlyDir, "locked.txt").apply { writeText("locked") }
        assertTrue(readOnlyFile.setWritable(false))
        assertTrue(readOnlyDir.setWritable(false))
        val bytes = payload()
        val update = DesktopUpdate(root)
        try {
            assertTrue(update.install(manifest(bytes)) { bytes.inputStream() })
            update.confirmBoot()
            assertFalse(previous.exists())
        } finally {
            readOnlyDir.setWritable(true)
            readOnlyFile.setWritable(true)
        }
    }

    @Test fun `updated desktop waits for a drawn frame instead of accepting a compositor alone`() {
        assertEquals(ReadyDecision.Waiting, LaunchReadiness.decide(false, 30_000, 30_000, true, requireMarker = true))
        assertEquals(ReadyDecision.Done(ReadyReason.MARKER), LaunchReadiness.decide(true, 30_000, 30_000, true, requireMarker = true))
        assertEquals(ReadyDecision.Done(ReadyReason.TIMEOUT), LaunchReadiness.decide(false, 120_000, 120_000, true, requireMarker = true))
    }
}
