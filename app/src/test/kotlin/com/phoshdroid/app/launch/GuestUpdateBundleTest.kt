package com.phoshdroid.app.launch

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class GuestUpdateBundleTest {
    @TempDir lateinit var parent: File
    private val files = linkedMapOf("upgrade.py" to "updater", "plan.py" to "policy", "user_elf.py" to "ABI check", "manifest.json" to "{}",
        "guest-packages.lock.json" to "{}", "graphics-key.asc" to "public key")

    private fun payload(extra: TarArchiveOutputStream.() -> Unit = {}): ByteArray {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(GZIPOutputStream(bytes)).use { tar ->
            for ((name, value) in files) {
                val data = value.toByteArray()
                tar.putArchiveEntry(TarArchiveEntry(name).apply { size = data.size.toLong() })
                tar.write(data)
                tar.closeArchiveEntry()
            }
            tar.extra()
        }
        return bytes.toByteArray()
    }

    private fun manifest(bytes: ByteArray) = GuestUpdateBundle.Manifest("a".repeat(64),
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
        bytes.size.toLong(), files.values.sumOf { it.toByteArray().size }.toLong())

    @Test fun `verified code and internal repository symlink unpack in a fresh directory`() {
        val bytes = payload {
            putArchiveEntry(TarArchiveEntry("key-alias", TarConstants.LF_SYMLINK).apply { linkName = "graphics-key.asc" })
            closeArchiveEntry()
        }
        val directory = GuestUpdateBundle(parent).prepare(manifest(bytes)) { bytes.inputStream() }
        assertEquals("updater", File(directory, "upgrade.py").readText())
        assertTrue(Files.isSymbolicLink(File(directory, "key-alias").toPath()))
        assertEquals("public key", File(directory, "key-alias").readText())
        assertFalse(File(directory.parentFile, "bundle.bin").exists())
    }

    @Test fun `bad archive checksum publishes nothing`() {
        val bytes = payload()
        assertThrows(IllegalStateException::class.java) {
            GuestUpdateBundle(parent).prepare(manifest(bytes).copy(sha256 = "b".repeat(64))) { bytes.inputStream() }
        }
        assertEquals(0, parent.listFiles()!!.size)
    }

    @Test fun `traversal and escaping links cannot touch files outside staging`() {
        val preserved = File(parent, "preserved").apply { writeText("keep") }
        for (link in listOf(false, true)) {
            val bytes = payload {
                val entry = if (link) TarArchiveEntry("bad-link", TarConstants.LF_SYMLINK).apply { linkName = "../../preserved" }
                    else TarArchiveEntry("../../preserved").apply { size = 0 }
                putArchiveEntry(entry)
                closeArchiveEntry()
            }
            assertThrows(IllegalStateException::class.java) { GuestUpdateBundle(parent).prepare(manifest(bytes)) { bytes.inputStream() } }
            assertEquals("keep", preserved.readText())
            assertEquals(listOf(preserved), parent.listFiles()!!.toList())
        }
    }

    @Test fun `cleanup does not follow a cyclic internal symlink`() {
        val bytes = payload {
            putArchiveEntry(TarArchiveEntry("loop", TarConstants.LF_SYMLINK).apply { linkName = "." })
            closeArchiveEntry()
            putArchiveEntry(TarArchiveEntry("loop/overwrite").apply { size = 0 })
            closeArchiveEntry()
        }
        assertThrows(IllegalStateException::class.java) { GuestUpdateBundle(parent).prepare(manifest(bytes)) { bytes.inputStream() } }
        assertEquals(0, parent.listFiles()!!.size)
    }

    @Test fun `declared expanded size bounds extraction`() {
        val bytes = payload()
        assertThrows(IllegalStateException::class.java) {
            GuestUpdateBundle(parent).prepare(manifest(bytes).copy(expandedBytes = 1)) { bytes.inputStream() }
        }
        assertEquals(0, parent.listFiles()!!.size)
    }
}
