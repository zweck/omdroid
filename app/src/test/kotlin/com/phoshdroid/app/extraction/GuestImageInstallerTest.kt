package com.phoshdroid.app.extraction

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

/**
 * The decision table behind `.extraction_complete`: which tree gets extracted,
 * which one is skipped, and what a launch costs in asset reads.
 */
class GuestImageInstallerTest {

    @TempDir
    lateinit var tempDir: File

    /** Mirrors OsLinkCreator's `ln -sf` behaviour without android.system.Os. */
    private class RecordingLinkCreator : LinkCreator {
        override fun create(target: String, link: String) {
            val path = Paths.get(link)
            path.parent?.let { Files.createDirectories(it) }
            Files.deleteIfExists(path)
            Files.createSymbolicLink(path, Paths.get(target))
        }
    }

    private fun archive(vararg files: Pair<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gz ->
            TarArchiveOutputStream(gz).use { tar ->
                for ((name, content) in files) {
                    val bytes = content.toByteArray()
                    val entry = TarArchiveEntry(name)
                    entry.size = bytes.size.toLong()
                    tar.putArchiveEntry(entry)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
            }
        }
        return baos.toByteArray()
    }

    private fun marker(): File = File(tempDir, GuestImageStamp.FILE_NAME)

    @Test
    fun `interruption after payload extraction leaves no marker and fresh install can retry`() {
        val image = GuestImage("rootfs.bin", 32)
        val bytes = archive("etc/hostname" to "complete-payload")
        val extractor = AssetExtractor(RecordingLinkCreator())
        val outcome = GuestImageInstaller.ensure(
            tempDir, image, { ByteArrayInputStream(bytes) }, extractor = extractor,
            onProgress = { percent ->
                if (percent == 100) {
                    assertEquals("complete-payload", File(tempDir, "etc/hostname").readText())
                    assertFalse(marker().exists(), "The extractor must not publish a bare marker")
                    throw java.io.IOException("Interrupted before stamp publication")
                }
            },
        )
        assertTrue(outcome is GuestImageOutcome.Failed)
        assertFalse(marker().exists())
        assertTrue(GuestImageInstaller.installFresh(tempDir, image, { ByteArrayInputStream(bytes) }, extractor))
        assertEquals(GuestImageStamp(32, "rootfs.bin", sha256(bytes)), GuestImageStamp.read(marker()))
    }

    @Test
    fun `fresh install stamps the actual image and retries an interrupted extraction`() {
        val image = GuestImage("rootfs-agent.bin", 33)
        val extractor = AssetExtractor(RecordingLinkCreator())
        assertThrows(Exception::class.java) {
            GuestImageInstaller.installFresh(tempDir, image, { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }, extractor)
        }
        assertFalse(marker().exists())
        val bytes = archive("etc/hostname" to "fresh-agent")
        assertTrue(GuestImageInstaller.installFresh(tempDir, image, { ByteArrayInputStream(bytes) }, extractor))
        assertEquals(GuestImageStamp(33, "rootfs-agent.bin", sha256(bytes)), GuestImageStamp.read(marker()))
        assertEquals("fresh-agent", File(tempDir, "etc/hostname").readText())
    }

    @Test
    fun `fresh entry refuses every installed marker before reading an image`() {
        val userFile = File(tempDir, "custom-system-file").apply { writeText("preserve") }
        for (stamp in listOf("", GuestImageStamp(1, "old.bin", "old").encode(), GuestImageStamp(31, "rootfs.bin", null).encode())) {
            marker().writeText(stamp)
            assertThrows(IllegalStateException::class.java) {
                GuestImageInstaller.installFresh(tempDir, GuestImage("rootfs.bin", 32), {
                    error("An installed root must reach staged migration before extraction")
                })
            }
            assertEquals(stamp, marker().readText())
            assertEquals("preserve", userFile.readText())
        }
    }

    private fun writeMarker(versionCode: Long, asset: String = "rootfs.bin", sha256: String?) {
        GuestImageStamp(versionCode, asset, sha256).write(marker())
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** `opens` counts how many times the installer touched the asset stream. */
    private fun ensure(
        versionCode: Long = 32L,
        asset: String = "rootfs.bin",
        bytes: ByteArray = archive("etc/hostname" to "guest"),
        requiredBytes: Long = 0L,
        availableBytes: Long = Long.MAX_VALUE,
        opens: IntArray = IntArray(1),
        openAsset: (() -> InputStream)? = null,
    ): GuestImageOutcome =
        GuestImageInstaller.ensure(
            targetDir = tempDir,
            image = GuestImage(asset, versionCode),
            openAsset =
                openAsset ?: {
                    opens[0]++
                    ByteArrayInputStream(bytes)
                },
            requiredBytes = requiredBytes,
            availableBytes = availableBytes,
            extractor = AssetExtractor(RecordingLinkCreator()),
            keepExisting = GuestImageInstaller::keepGuestHome,
        )

    @Test
    fun `a stamp round-trips and tolerates unknown keys and blank lines`() {
        val stamp = GuestImageStamp(31, "rootfs.bin", "abc123")

        assertEquals(stamp, GuestImageStamp.parse(stamp.encode()))
        assertEquals(
            stamp,
            GuestImageStamp.parse(
                "future-key=whatever\n \nversionCode = 31 \r\nasset=rootfs.bin\nsha256=abc123\n",
            ),
        )
        assertEquals(
            GuestImageStamp(31, "rootfs.bin", null),
            GuestImageStamp.parse("versionCode=31\nasset=rootfs.bin"),
        )
    }

    @Test
    fun `a stamp round-trips base and overlays and an old marker parses with none`() {
        val chained = GuestImageStamp(36, "rootfs.bin", "abc123", base = "abc123", overlays = listOf(36L, 38L))

        assertEquals(
            "versionCode=36\nasset=rootfs.bin\nsha256=abc123\nbase=abc123\noverlays=36,38\n",
            chained.encode(),
        )
        assertEquals(chained, GuestImageStamp.parse(chained.encode()))
        // On the chain but nothing applied yet: the key is present and empty.
        val onBase = GuestImageStamp(36, "rootfs.bin", "abc123", base = "abc123")
        assertTrue(onBase.encode().endsWith("base=abc123\noverlays=\n"), onBase.encode())
        assertEquals(onBase, GuestImageStamp.parse(onBase.encode()))
        // Tolerant: unknown keys, spaces, unsorted or repeated versions, junk entries.
        assertEquals(
            chained,
            GuestImageStamp.parse(
                "versionCode=36\nasset=rootfs.bin\nsha256=ABC123\nfuture=1\nbase = ABC123\noverlays= 38, 36,x,36 \n",
            ),
        )

        // What 0.0.35 wrote: no base, no overlays.
        val legacy = GuestImageStamp.parse("versionCode=35\nasset=rootfs.bin\nsha256=abc123\n")!!
        assertNull(legacy.base)
        assertEquals(emptyList<Long>(), legacy.overlays)
        assertEquals(GuestImageStamp(35, "rootfs.bin", "abc123"), legacy)
        // A stamp outside the chain (the Termux prefix) encodes exactly as before.
        assertEquals("versionCode=35\nasset=bootstrap.bin\nsha256=abc123\n", GuestImageStamp(35, "bootstrap.bin", "abc123").encode())
    }

    @Test
    fun `a version bump with the same asset keeps the chain the tree records`() {
        val bytes = archive("etc/hostname" to "guest")
        GuestImageStamp(36, "rootfs.bin", sha256(bytes), base = sha256(bytes), overlays = listOf(36L)).write(marker())

        assertSame(GuestImageOutcome.Skipped, ensure(versionCode = 37, bytes = bytes))

        val stamp = GuestImageStamp.read(marker())!!
        assertEquals(37L, stamp.versionCode)
        assertEquals(sha256(bytes), stamp.base)
        assertEquals(listOf(36L), stamp.overlays)
    }

    @Test
    fun `a marker that names no image parses as absent`() {
        // The bare marker every install up to this release carries.
        assertNull(GuestImageStamp.parse(""))
        // A marker whose image fields are missing or unusable.
        assertNull(GuestImageStamp.parse("sha256=abc123"))
        assertNull(GuestImageStamp.parse("versionCode=not-a-number\nasset=rootfs.bin"))
        assertNull(GuestImageStamp.parse("versionCode=31\nasset="))
    }

    @Test
    fun `the same versionCode skips without opening the asset`() {
        writeMarker(versionCode = 31, sha256 = "abc123")

        val outcome =
            ensure(
                versionCode = 31,
                openAsset = { error("a same-version launch must not read the asset") },
            )

        assertSame(GuestImageOutcome.Skipped, outcome)
        assertFalse(File(tempDir, "etc/hostname").exists(), "nothing may be extracted")
    }

    @Test
    fun `a different asset extracts even at the same versionCode`() {
        writeMarker(versionCode = 31, asset = "rootfs.bin", sha256 = "abc123")
        File(tempDir, "home/omarchy/.config").mkdirs()
        File(tempDir, "home/omarchy/.config/chat").writeText("kept")

        val bytes = archive("etc/hostname" to "agent-guest")
        val outcome = ensure(versionCode = 31, asset = "rootfs-agent.bin", bytes = bytes)

        assertTrue(outcome is GuestImageOutcome.Extracted, "flavour change must extract")
        assertEquals("agent-guest", File(tempDir, "etc/hostname").readText())
        assertEquals("kept", File(tempDir, "home/omarchy/.config/chat").readText())
        val stamp = GuestImageStamp.read(marker())!!
        assertEquals(31L, stamp.versionCode)
        assertEquals("rootfs-agent.bin", stamp.asset)
        assertEquals(sha256(bytes), stamp.sha256)
    }

    @Test
    fun `a new versionCode with the same asset hash skips and records the new version`() {
        val bytes = archive("etc/hostname" to "guest")
        writeMarker(versionCode = 31, sha256 = sha256(bytes))
        val opens = IntArray(1)

        val outcome = ensure(versionCode = 32, bytes = bytes, opens = opens)

        assertSame(GuestImageOutcome.Skipped, outcome)
        assertEquals(1, opens[0], "the version bump must hash the asset exactly once")
        val stamp = GuestImageStamp.read(marker())!!
        assertEquals(32L, stamp.versionCode, "the marker records the running version")
        assertEquals("rootfs.bin", stamp.asset)
        assertEquals(sha256(bytes), stamp.sha256)
        assertFalse(File(tempDir, "etc/hostname").exists(), "nothing may be extracted")
    }

    @Test
    fun `a new versionCode with a different hash extracts over the tree and keeps user files`() {
        val oldBytes = archive("etc/hostname" to "old-guest")
        val newBytes = archive("etc/hostname" to "new-guest", "usr/bin/tool" to "#!/bin/sh\n")
        writeMarker(versionCode = 31, sha256 = sha256(oldBytes))
        File(tempDir, "etc").mkdirs()
        File(tempDir, "etc/hostname").writeText("old-guest")
        File(tempDir, "home/omarchy/chats").mkdirs()
        File(tempDir, "home/omarchy/chats/one.txt").writeText("mine")

        val outcome = ensure(versionCode = 32, bytes = newBytes)

        assertTrue(outcome is GuestImageOutcome.Extracted, "a new image must extract")
        assertEquals("new-guest", File(tempDir, "etc/hostname").readText())
        assertTrue(File(tempDir, "usr/bin/tool").isFile)
        assertEquals("mine", File(tempDir, "home/omarchy/chats/one.txt").readText())
        assertEquals(sha256(newBytes), (outcome as GuestImageOutcome.Extracted).sha256)
        val stamp = GuestImageStamp.read(marker())!!
        assertEquals(32L, stamp.versionCode)
        assertEquals(sha256(newBytes), stamp.sha256)
    }

    @Test
    fun `a marker without a sha256 cannot prove a match and extracts`() {
        // A first-release stamp: it names a version and an asset but no digest.
        writeMarker(versionCode = 31, sha256 = null)

        val outcome = ensure(versionCode = 32)

        assertTrue(outcome is GuestImageOutcome.Extracted, "an unknown image must extract")
        assertEquals("guest", File(tempDir, "etc/hostname").readText())
        assertEquals(32L, GuestImageStamp.read(marker())!!.versionCode)
    }

    @Test
    fun `a bare marker from an older release extracts`() {
        marker().writeText("")

        val outcome = ensure(versionCode = 32)

        assertTrue(outcome is GuestImageOutcome.Extracted)
        assertEquals("guest", File(tempDir, "etc/hostname").readText())
        assertEquals("rootfs.bin", GuestImageStamp.read(marker())!!.asset)
    }

    @Test
    fun `only the guest home is protected from replacement`() {
        assertTrue(GuestImageInstaller.keepGuestHome("./home/omarchy/.config/kitty/kitty.conf"))
        assertTrue(GuestImageInstaller.keepGuestHome("home/omarchy/.bashrc"))
        assertFalse(GuestImageInstaller.keepGuestHome("./home/omarchy"))
        assertFalse(GuestImageInstaller.keepGuestHome("./usr/bin/cage"))
        assertFalse(GuestImageInstaller.keepGuestHome("./etc/phoshdroid/start.sh"))
        assertFalse(GuestImageInstaller.keepGuestHome("./home/other/file"))
    }

    @Test
    fun `a re-extraction keeps a user-edited file the image also carries`() {
        // The images do carry home defaults (the desktop and agent trees both
        // have ~/.config/kitty, ~/.bashrc and friends), so a literal overwrite
        // would undo the user's edits on every image update.
        val oldBytes = archive("home/omarchy/.config/kitty/kitty.conf" to "default-v1")
        writeMarker(versionCode = 31, sha256 = sha256(oldBytes))
        File(tempDir, "home/omarchy/.config/kitty").mkdirs()
        File(tempDir, "home/omarchy/.config/kitty/kitty.conf").writeText("edited by the user")

        val newBytes =
            archive(
                "home/omarchy/.config/kitty/kitty.conf" to "default-v2",
                "home/omarchy/.config/new-tool.conf" to "new default",
                "usr/share/new-tool/readme" to "system file",
            )
        val outcome = ensure(versionCode = 32, bytes = newBytes)

        assertTrue(outcome is GuestImageOutcome.Extracted)
        assertEquals(
            "edited by the user",
            File(tempDir, "home/omarchy/.config/kitty/kitty.conf").readText(),
            "the user's config must win over the image's default",
        )
        assertEquals(
            "new default",
            File(tempDir, "home/omarchy/.config/new-tool.conf").readText(),
            "a home file the tree does not have yet still arrives",
        )
        assertEquals("system file", File(tempDir, "usr/share/new-tool/readme").readText())
    }

    @Test
    fun `an extraction failure leaves no marker and the next launch converges`() {
        val oldBytes = archive("etc/hostname" to "old-guest")
        writeMarker(versionCode = 31, sha256 = sha256(oldBytes))
        File(tempDir, "home/omarchy").mkdirs()
        File(tempDir, "home/omarchy/notes.txt").writeText("survives")

        val failed = ensure(versionCode = 32, bytes = byteArrayOf(0x00, 0x01, 0x02, 0x03))

        assertTrue(failed is GuestImageOutcome.Failed, "bogus asset must fail: $failed")
        assertFalse(marker().exists(), "a failed extraction must leave no marker")
        assertEquals("survives", File(tempDir, "home/omarchy/notes.txt").readText())

        // No marker means the next launch retries, not skips.
        val retried = ensure(versionCode = 32)
        assertTrue(retried is GuestImageOutcome.Extracted, "the retry must extract")
        assertEquals("guest", File(tempDir, "etc/hostname").readText())
        assertEquals("survives", File(tempDir, "home/omarchy/notes.txt").readText())
    }

    @Test
    fun `the free-space rule gates a first extraction and a re-extraction`() {
        val short = ensure(requiredBytes = 1_000, availableBytes = 999)
        assertSame(GuestImageOutcome.NoSpace, short)
        assertFalse(marker().exists(), "a first extraction that cannot start leaves no marker")
        assertFalse(File(tempDir, "etc/hostname").exists())

        val oldBytes = archive("etc/hostname" to "old-guest")
        writeMarker(versionCode = 31, sha256 = sha256(oldBytes))
        val before = marker().readText()

        val blocked = ensure(versionCode = 32, bytes = archive("etc/hostname" to "new"), requiredBytes = 1_000, availableBytes = 999)

        assertSame(GuestImageOutcome.NoSpace, blocked)
        assertEquals(before, marker().readText(), "the old stamp is untouched when nothing was written")
        assertFalse(File(tempDir, "etc/hostname").exists())
    }

    @Test
    fun `a half-written tree converges on re-extraction`() {
        // No marker, and the previous run died after writing part of the image:
        // one member is truncated, another is a dangling path the image replaces.
        File(tempDir, "etc").mkdirs()
        File(tempDir, "etc/hostname").writeText("half")
        File(tempDir, "usr/share").mkdirs()
        File(tempDir, "usr/share/leftover").writeText("from the old image")

        val outcome = ensure(versionCode = 32, bytes = archive("etc/hostname" to "complete"))

        assertTrue(outcome is GuestImageOutcome.Extracted)
        assertEquals("complete", File(tempDir, "etc/hostname").readText())
        assertEquals("from the old image", File(tempDir, "usr/share/leftover").readText())
        assertTrue(marker().isFile)
    }
}
