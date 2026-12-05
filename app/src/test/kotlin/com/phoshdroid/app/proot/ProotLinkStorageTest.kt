package com.phoshdroid.app.proot

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ProotLinkStorageTest {
    @TempDir
    lateinit var root: File

    @Test
    fun `host aliases use the canonical root without following the backing directory`() {
        val guest = File(root, "guest").apply { mkdir() }
        val alias = File(root, "alias")
        Files.createSymbolicLink(alias.toPath(), guest.toPath())
        ProotLinkStorage.prepare(alias)
        assertEquals(File(guest, ".l2s"), ProotLinkStorage.directory(alias))
        File(guest, ".l2s").delete()
        val outside = File(root, "outside").apply { mkdir() }
        Files.createSymbolicLink(File(guest, ".l2s").toPath(), outside.toPath())
        assertEquals(File(guest, ".l2s"), ProotLinkStorage.directory(alias))
        assertThrows(IOException::class.java) { ProotLinkStorage.prepare(alias) }
    }

    @Test
    fun `preparing another session preserves backing data`() {
        ProotLinkStorage.prepare(root)
        val data = File(root, ".l2s/backing").apply { writeText("user data") }
        ProotLinkStorage.prepare(root)
        assertEquals("user data", data.readText())
    }

    @Test
    fun `a symlink cannot redirect link storage`() {
        val elsewhere = File(root, "elsewhere").apply { mkdir() }
        Files.createSymbolicLink(File(root, ".l2s").toPath(), elsewhere.toPath())
        assertThrows(IOException::class.java) { ProotLinkStorage.prepare(root) }
        assertEquals(0, elsewhere.listFiles()!!.size)
    }

    @Test
    fun `an existing file is preserved and rejected`() {
        val data = File(root, ".l2s").apply { writeText("keep") }
        assertThrows(IOException::class.java) { ProotLinkStorage.prepare(root) }
        assertEquals("keep", data.readText())
    }
}
