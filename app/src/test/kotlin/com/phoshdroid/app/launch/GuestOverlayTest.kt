package com.phoshdroid.app.launch

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

class GuestOverlayTest {

    @TempDir
    lateinit var guestRoot: File

    private fun permissions(file: File): String =
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))

    private fun entry(path: String, text: String): GuestOverlay.Entry {
        val bytes = text.toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return GuestOverlay.Entry(path, bytes.size.toLong(), sha)
    }

    @Test
    fun `unchanged overlay verifies disk without opening APK assets`() {
        File(guestRoot, "start.sh").apply { writeText("correct"); setExecutable(true) }
        val changed = GuestOverlay.sync(listOf(entry("start.sh", "correct")), guestRoot) {
            error("Unchanged APK asset was opened")
        }
        assertTrue(changed.isEmpty())
    }

    @Test
    fun `unchanged script with lost execute permission is repaired without asset read or content rewrite`() {
        val target = File(guestRoot, "session-child.sh").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(false, false)
            setLastModified(1234000)
        }
        val originalMtime = target.lastModified()
        val changed = GuestOverlay.sync(listOf(entry("session-child.sh", target.readText())), guestRoot) {
            error("Mode repair should not open the APK asset")
        }
        assertEquals(listOf("session-child.sh"), changed)
        assertEquals("rwxr-xr-x", permissions(target))
        assertEquals(originalMtime, target.lastModified())
    }

    @Test
    fun `cached script repairs lost execute permission without hashing or asset read`() {
        val target = File(guestRoot, "session-child.sh").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }
        val entries = listOf(entry("session-child.sh", target.readText()))
        GuestOverlay.sync(entries, guestRoot) { error("No asset read expected") }
        val mtime = target.lastModified()
        target.setExecutable(false, false)
        val changed = GuestOverlay.sync(entries, guestRoot,
            { error("Cached mode repair should not read assets") },
            { _, _ -> error("Cached mode repair should not hash content") })
        assertEquals(listOf("session-child.sh"), changed)
        assertEquals("rwxr-xr-x", permissions(target))
        assertEquals(mtime, target.lastModified())
    }

    @Test
    fun `repairs edited bytes even when size and mtime match and also restores missing files`() {
        val target = File(guestRoot, "start.sh").apply { writeText("wrong!!"); setLastModified(1234000) }
        val entries = listOf(entry("start.sh", "correct"), entry("missing.py", "correct"))
        val opened = mutableListOf<String>()
        val changed = GuestOverlay.sync(entries, guestRoot) { path -> opened.add(path); "correct".byteInputStream() }
        assertEquals(listOf("start.sh", "missing.py"), changed)
        assertEquals(changed, opened)
        assertEquals("correct", target.readText())
    }

    @Test
    fun `bad packaged checksum leaves previous file intact and removes staging file`() {
        val target = File(guestRoot, "start.sh").apply { writeText("old") }
        assertThrows(IllegalStateException::class.java) {
            GuestOverlay.sync(listOf(entry("start.sh", "correct")), guestRoot) { "corrupt".byteInputStream() }
        }
        assertEquals("old", target.readText())
        assertFalse(File(guestRoot, "start.sh.new").exists())
    }

    @Test
    fun `new build manifest updates the existing overlay`() {
        File(guestRoot, "start.sh").writeText("old")
        val entry = entry("start.sh", "new")
        val manifest = "omdroid-overlay-v1\n${entry.sha256}\t${entry.size}\t${entry.path}\n"
        val parsed = GuestOverlay.readManifest(manifest.byteInputStream())
        assertEquals(listOf("start.sh"), GuestOverlay.sync(parsed, guestRoot) { "new".byteInputStream() })
        assertEquals("new", File(guestRoot, "start.sh").readText())
        assertThrows(IllegalArgumentException::class.java) {
            GuestOverlay.readManifest((manifest + "${entry.sha256}\t3\tstart.sh\n").byteInputStream())
        }
        assertThrows(IllegalArgumentException::class.java) {
            GuestOverlay.readManifest(manifest.replace("start.sh", "../outside").byteInputStream())
        }
    }

    @Test
    fun `writes a missing file and reports it`() {
        val start = "#!/bin/sh\necho start\n".toByteArray()

        val changed = GuestOverlay.sync(mapOf("etc/phoshdroid/start.sh" to start), guestRoot)

        assertEquals(listOf("etc/phoshdroid/start.sh"), changed)
        assertArrayEquals(start, File(guestRoot, "etc/phoshdroid/start.sh").readBytes())
    }

    @Test
    fun `leaves an identical file alone`() {
        val content = "print('fit')\n".toByteArray()
        val target = File(guestRoot, "etc/phoshdroid/fit-x11.py").apply {
            parentFile!!.mkdirs()
            writeBytes(content)
            setExecutable(true)
            setLastModified(1_700_000_000_000L)
        }

        val changed = GuestOverlay.sync(mapOf("etc/phoshdroid/fit-x11.py" to content), guestRoot)

        assertTrue(changed.isEmpty())
        assertEquals(1_700_000_000_000L, target.lastModified())
    }

    @Test
    fun `replaces a file whose content differs`() {
        val target = File(guestRoot, "etc/phoshdroid/session-child.sh").apply {
            parentFile!!.mkdirs()
            writeText("#!/bin/sh\nold\n")
        }

        val changed =
            GuestOverlay.sync(
                mapOf("etc/phoshdroid/session-child.sh" to "#!/bin/sh\nnew\n".toByteArray()),
                guestRoot,
            )

        assertEquals(listOf("etc/phoshdroid/session-child.sh"), changed)
        assertEquals("#!/bin/sh\nnew\n", target.readText())
    }

    @Test
    fun `sets the executable bit on scripts and bundled native helpers`() {
        GuestOverlay.sync(
            mapOf(
                "etc/phoshdroid/start.sh" to "#!/bin/sh\n".toByteArray(),
                "etc/phoshdroid/fit-x11.py" to "print(1)\n".toByteArray(),
                "etc/phoshdroid/ai/bin/vulkan_tf" to byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()),
                "etc/phoshdroid/bin/omdroid-ime-type" to byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()),
            ),
            guestRoot,
        )

        assertEquals("rwxr-xr-x", permissions(File(guestRoot, "etc/phoshdroid/start.sh")))
        assertEquals("rwxr-xr-x", permissions(File(guestRoot, "etc/phoshdroid/fit-x11.py")))
        assertEquals("rwxr-xr-x", permissions(File(guestRoot, "etc/phoshdroid/ai/bin/vulkan_tf")))
        assertEquals("rwxr-xr-x", permissions(File(guestRoot, "etc/phoshdroid/bin/omdroid-ime-type")))
    }

    @Test
    fun `sets the executable bit on the bundled llama-server but not on its licence texts`() {
        GuestOverlay.sync(
            mapOf(
                "etc/phoshdroid/ai/bin/llama-server" to byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()),
                "etc/phoshdroid/ai/bin/licenses/LICENSE-llama.cpp" to "MIT License\n".toByteArray(),
            ),
            guestRoot,
        )

        assertEquals("rwxr-xr-x", permissions(File(guestRoot, "etc/phoshdroid/ai/bin/llama-server")))
        assertEquals('-', permissions(File(guestRoot, "etc/phoshdroid/ai/bin/licenses/LICENSE-llama.cpp"))[2])
    }

    @Test
    fun `rejects a path that tries to leave the guest root`() {
        val changed = GuestOverlay.sync(mapOf("../escape.sh" to "x".toByteArray()), guestRoot)

        assertTrue(changed.isEmpty())
        assertEquals(0, guestRoot.listFiles()?.size ?: 0)
    }

    @Test
    fun `unchanged file with matching size and mtime is not hashed on repeat sync`() {
        val entries = listOf(entry("etc/phoshdroid/start.sh", "content-v1"))
        val initial = GuestOverlay.sync(entries, guestRoot) { "content-v1".byteInputStream() }
        assertEquals(listOf("etc/phoshdroid/start.sh"), initial)

        var hashCalls = 0
        val repeat =
            GuestOverlay.sync(
                entries = entries,
                guestRoot = guestRoot,
                openAsset = { error("Unchanged APK asset was opened") },
                hashFile = { _, _ ->
                    hashCalls++
                    error("Unchanged file with matching size and mtime was hashed")
                },
            )

        assertTrue(repeat.isEmpty())
        assertEquals(0, hashCalls)
    }

    @Test
    fun `changed file or manifest falls back to content check and is repaired`() {
        val entries = listOf(entry("etc/phoshdroid/start.sh", "correct"))
        GuestOverlay.sync(entries, guestRoot) { "correct".byteInputStream() }
        val target = File(guestRoot, "etc/phoshdroid/start.sh")

        fun realHash(file: File): String =
            MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

        // 1. Mtime-only touch (same bytes): falls back to hash once, does not rewrite, re-caches mtime.
        target.setLastModified(target.lastModified() + 5_000L)
        var hashCalls = 0
        val afterTouch =
            GuestOverlay.sync(
                entries = entries,
                guestRoot = guestRoot,
                openAsset = { error("Identical touched file should not open APK asset") },
                hashFile = { file, _ ->
                    hashCalls++
                    realHash(file)
                },
            )
        assertTrue(afterTouch.isEmpty())
        assertEquals(1, hashCalls)

        // Next sync after mtime refresh skips hashing again.
        hashCalls = 0
        GuestOverlay.sync(
            entries = entries,
            guestRoot = guestRoot,
            openAsset = { error("Unchanged APK asset was opened") },
            hashFile = { file, _ ->
                hashCalls++
                realHash(file)
            },
        )
        assertEquals(0, hashCalls)

        // 2. Same-size edit with updated mtime: falls back to hash and repairs bytes.
        target.writeText("wrong!!")
        target.setLastModified(target.lastModified() + 10_000L)
        hashCalls = 0
        val repairedSameSize =
            GuestOverlay.sync(
                entries = entries,
                guestRoot = guestRoot,
                openAsset = { "correct".byteInputStream() },
                hashFile = { file, _ ->
                    hashCalls++
                    realHash(file)
                },
            )
        assertEquals(listOf("etc/phoshdroid/start.sh"), repairedSameSize)
        assertEquals(1, hashCalls)
        assertEquals("correct", target.readText())

        // 3. Size change: repaired without even needing to hash the wrong file.
        target.writeText("short")
        hashCalls = 0
        val repairedDifferentSize =
            GuestOverlay.sync(
                entries = entries,
                guestRoot = guestRoot,
                openAsset = { "correct".byteInputStream() },
                hashFile = { file, _ ->
                    hashCalls++
                    realHash(file)
                },
            )
        assertEquals(listOf("etc/phoshdroid/start.sh"), repairedDifferentSize)
        assertEquals(0, hashCalls)
        assertEquals("correct", target.readText())

        // 4. New APK build manifest (same size on disk, different expected sha): detected and updated.
        val updatedEntries = listOf(entry("etc/phoshdroid/start.sh", "updated"))
        hashCalls = 0
        val updated =
            GuestOverlay.sync(
                entries = updatedEntries,
                guestRoot = guestRoot,
                openAsset = { "updated".byteInputStream() },
                hashFile = { file, _ ->
                    hashCalls++
                    realHash(file)
                },
            )
        assertEquals(listOf("etc/phoshdroid/start.sh"), updated)
        assertEquals(1, hashCalls)
        assertEquals("updated", target.readText())
    }

    @Test
    fun `corrupt overlay state falls back to hashing and rewrites valid state`() {
        val entries = listOf(entry("etc/phoshdroid/start.sh", "correct"))
        GuestOverlay.sync(entries, guestRoot) { "correct".byteInputStream() }
        File(guestRoot, GuestOverlay.STATE_FILE).writeText("corrupt-header\n")

        var hashCalls = 0
        val changed =
            GuestOverlay.sync(
                entries = entries,
                guestRoot = guestRoot,
                openAsset = { error("Unchanged file after corrupt state should not open APK asset") },
                hashFile = { file, _ ->
                    hashCalls++
                    MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
                },
            )
        assertTrue(changed.isEmpty())
        assertEquals(1, hashCalls)

        // State was rewritten, so the following sync skips hashing again.
        hashCalls = 0
        GuestOverlay.sync(
            entries = entries,
            guestRoot = guestRoot,
            openAsset = { error("Unchanged APK asset was opened") },
            hashFile = { _, _ ->
                hashCalls++
                error("Should have used refreshed state")
            },
        )
        assertEquals(0, hashCalls)
    }
}
