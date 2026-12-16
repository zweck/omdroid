package com.phoshdroid.app.settings

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

class AndroidControlRequestsTest {
    @TempDir lateinit var directory: File

    @Test fun `only fixed settings pages are accepted`() {
        assertEquals("wifi", AndroidControlRequests.parse("wifi\n"))
        assertEquals("wifi-name", AndroidControlRequests.parse("wifi-name\n"))
        for (input in listOf("intent:evil", "wifi; reboot", "../settings", "volume 100", "x".repeat(100))) {
            assertNull(AndroidControlRequests.parse(input))
        }
    }

    @Test fun `published requests are consumed once and incomplete writes ignored`() {
        File(directory, "a.request").writeText("bluetooth")
        File(directory, "b.new").writeText("wifi")
        val mailbox = AndroidControlRequests(directory)
        assertEquals(listOf("bluetooth"), mailbox.take())
        assertEquals(emptyList<String>(), mailbox.take())
        assertTrue(File(directory, "b.new").exists())
    }

    @Test fun `rotation requests specify a direction and are consumed once`() {
        val mailbox = AndroidControlRequests(directory)
        for (action in listOf("rotation-lock", "rotation-auto")) {
            File(directory, "rotation.request").writeText(action)
            assertEquals(listOf(action), mailbox.take())
            assertTrue(mailbox.take().isEmpty())
        }
        assertNull(AndroidControlRequests.parse("rotation-toggle"))
        // Keep the previous native settings-page request compatible with older callers.
        assertEquals("rotation", AndroidControlRequests.parse("rotation"))
    }

    @Test fun `torch requests specify an explicit direction and keyboard request is accepted`() {
        val mailbox = AndroidControlRequests(directory)
        for (action in listOf("torch-on", "torch-off", "keyboard")) {
            File(directory, "action.request").writeText("$action\n")
            assertEquals(listOf(action), mailbox.take())
            assertTrue(mailbox.take().isEmpty())
        }
        assertNull(AndroidControlRequests.parse("torch-toggle"))
        assertNull(AndroidControlRequests.parse("torch"))
    }

    @Test fun `stale requests are not replayed`() {
        val file = File(directory, "old.request").also { it.writeText("wifi") }
        file.setLastModified(System.currentTimeMillis() - 60_000)
        assertTrue(AndroidControlRequests(directory).take().isEmpty())
        assertFalse(file.exists())
    }

    @Test fun `symbolic links cannot consume another file`() {
        val target = File(directory, "target").also { it.writeText("wifi") }
        Files.createSymbolicLink(File(directory, "link.request").toPath(), target.toPath())
        assertTrue(AndroidControlRequests(directory).take().isEmpty())
        assertEquals("wifi", target.readText())
    }

    @Test fun `only one request is served per cycle and the surplus is deleted`() {
        File(directory, "a.request").writeText("wifi")
        File(directory, "b.request").writeText("bluetooth")
        File(directory, "c.request").writeText("volume")
        val mailbox = AndroidControlRequests(directory)
        assertEquals(listOf("wifi"), mailbox.take())
        // The other two are gone unread: one page per cycle is the whole mailbox's throughput.
        assertFalse(File(directory, "b.request").exists())
        assertFalse(File(directory, "c.request").exists())
        assertEquals(emptyList<String>(), mailbox.take())
    }

    @Test fun `a directory named like a request is removed without being walked out of the tree`() {
        val outside = File(directory.parentFile, "outside").also { it.mkdirs() }
        File(outside, "keep").writeText("data")
        val intruder = File(directory, "x.request")
        Files.createSymbolicLink(intruder.toPath(), outside.toPath())
        val mailbox = AndroidControlRequests(directory)
        File(directory, "a.request").writeText("wifi")
        assertEquals(listOf("wifi"), mailbox.take())
        // The link went, the directory it pointed at and its contents stayed.
        assertFalse(intruder.exists())
        assertTrue(File(outside, "keep").isFile)
    }

    @Test fun `a directory at the head of the listing does not wedge the mailbox`() {
        // delete(2) cannot remove a non-empty directory on its own, so one left at the head of the
        // sort was re-listed for ever while every real request behind it was discarded as surplus.
        val blocker = File(directory, "0.request").also { it.mkdirs() }
        File(blocker, "keep").writeText("data")
        File(directory, "1.request").writeText("bluetooth")
        assertEquals(listOf("bluetooth"), AndroidControlRequests(directory).take())
        // Walked past, pruned, and the request behind it served and consumed.
        assertFalse(blocker.exists())
        assertFalse(File(directory, "1.request").exists())
    }

    @Test fun `a deeply nested directory is walked past, not walked into`() {
        // The guest owns this tree and can nest it as deep as it likes; the prune must stop at its
        // own depth cap instead of recursing until the stack goes.
        val top = File(directory, "0.request").also { it.mkdirs() }
        var leaf = top
        repeat(12) { leaf = File(leaf, "d").also { it.mkdirs() } }
        File(leaf, "keep").writeText("data")
        File(directory, "1.request").writeText("wifi")
        val mailbox = AndroidControlRequests(directory)
        repeat(40) { assertEquals(if (it == 0) listOf("wifi") else emptyList<String>(), mailbox.take()) }
        // Left in place below the cap: the mailbox is not wedged, and nothing overflowed.
        assertTrue(top.exists())
        assertEquals("data", File(leaf, "keep").readText())
    }
}
