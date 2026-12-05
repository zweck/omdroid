package com.phoshdroid.app.extraction

import com.phoshdroid.app.extraction.OverlayFixtures.Member
import com.phoshdroid.app.extraction.OverlayFixtures.NioLinkCreator
import com.phoshdroid.app.extraction.OverlayFixtures.baseTar
import com.phoshdroid.app.extraction.OverlayFixtures.overlayTar
import com.phoshdroid.app.extraction.OverlayFixtures.sha256
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/** The chain table in image-updates-formats.md section 3: which tree extracts, which applies what. */
class OverlayChainTest {

    @TempDir
    lateinit var tempDir: File

    private fun marker(): File = File(tempDir, GuestImageStamp.FILE_NAME)

    private fun stamp(): GuestImageStamp? = GuestImageStamp.read(marker())

    private fun shipped(vararg versions: Long): List<GuestImageOverlay> =
        versions.map { GuestImageOverlay(it, "rootfs-$it.tar.zst") }

    /** The chain with a recording applier: [result] decides each overlay's outcome. */
    private fun chain(
        asset: ByteArray,
        overlays: List<GuestImageOverlay>,
        versionCode: Long = 37,
        calls: MutableList<Long> = mutableListOf(),
        opens: IntArray = IntArray(1),
        onApply: (Long) -> Unit = {},
        result: (Long) -> OverlayApplier.Outcome = { OverlayApplier.Outcome.Applied },
    ): GuestImageChainOutcome =
        GuestImageInstaller.ensureChain(
            targetDir = tempDir,
            image = GuestImage("rootfs.bin", versionCode),
            openAsset = {
                opens[0]++
                ByteArrayInputStream(asset)
            },
            overlays = overlays,
            openOverlay = { error("the recording applier never opens an overlay") },
            extractor = AssetExtractor(NioLinkCreator()),
            keepExisting = GuestImageInstaller::keepGuestHome,
            applyOverlay = { overlay, _ ->
                calls += overlay.versionCode
                onApply(overlay.versionCode)
                result(overlay.versionCode)
            },
        )

    @Test
    fun `the chain applies only the unseen overlays in ascending order`() {
        val asset = baseTar("etc/hostname" to "base")
        GuestImageStamp(37, "rootfs.bin", sha256(asset), base = sha256(asset), overlays = listOf(36L)).write(marker())
        val calls = mutableListOf<Long>()
        val opens = IntArray(1)
        val stampedBefore38 = mutableListOf<List<Long>>()

        val outcome =
            chain(asset, shipped(38, 36, 37), calls = calls, opens = opens, onApply = {
                if (it == 38L) stampedBefore38 += stamp()!!.overlays
            })

        assertEquals(GuestImageChainOutcome.Ready(null, listOf(37L, 38L)), outcome)
        assertEquals(listOf(37L, 38L), calls)
        assertEquals(listOf(listOf(36L, 37L)), stampedBefore38, "each overlay is stamped before the next starts")
        assertEquals(listOf(36L, 37L, 38L), stamp()!!.overlays)
        assertEquals(0, opens[0], "a stamp this versionCode wrote proves the base without reading the asset")
        assertFalse(File(tempDir, "etc/hostname").exists(), "no full extract")
    }

    @Test
    fun `a changed base preserves installed files and stamp for staged migration`() {
        val asset = baseTar("etc/hostname" to "new base")
        File(tempDir, "etc").mkdirs()
        File(tempDir, "etc/hostname").writeText("user hostname")
        GuestImageStamp(35, "rootfs.bin", "old", base = "old", overlays = listOf(36L)).write(marker())
        val before = marker().readText()
        val calls = mutableListOf<Long>()

        assertEquals(GuestImageChainOutcome.RequiresMigration,
            chain(asset, shipped(38), versionCode = 38, calls = calls))
        assertEquals("user hostname", File(tempDir, "etc/hostname").readText())
        assertEquals(before, marker().readText())
        assertEquals(emptyList<Long>(), calls)
    }

    @Test
    fun `legacy and foreign markers never trigger in-place extraction`() {
        val asset = baseTar("etc/hostname" to "replacement")
        for (contents in listOf("", "legacy", "versionCode=35\nasset=rootfs-agent.bin\n",
                "versionCode=35\nasset=rootfs.bin\nsha256=${"0".repeat(64)}\n")) {
            marker().writeText(contents)
            val calls = mutableListOf<Long>()
            assertEquals(GuestImageChainOutcome.RequiresMigration, chain(asset, shipped(36), calls = calls))
            assertEquals(contents, marker().readText())
            assertFalse(File(tempDir, "etc/hostname").exists())
            assertEquals(emptyList<Long>(), calls)
        }
    }

    @Test
    fun `overlay-only entry point cannot recreate a missing base`() {
        val outcome = GuestImageInstaller.ensureChain(
            targetDir = tempDir, image = GuestImage("rootfs.bin", 36),
            openAsset = { error("must not open the base") }, overlays = shipped(36),
            openOverlay = { error("must not open an overlay") }, allowFreshExtraction = false,
        )
        assertEquals(GuestImageChainOutcome.RequiresMigration, outcome)
        assertFalse(marker().exists())
    }

    @Test
    fun `a fresh tree extracts the base and then applies every overlay`() {
        val asset = baseTar("etc/hostname" to "base")
        val calls = mutableListOf<Long>()

        val outcome = chain(asset, shipped(37, 36), calls = calls)

        assertEquals(GuestImageChainOutcome.Ready(sha256(asset), listOf(36L, 37L)), outcome)
        assertEquals(listOf(36L, 37L), calls)
        assertEquals(GuestImageStamp(37, "rootfs.bin", sha256(asset), base = sha256(asset), overlays = listOf(36L, 37L)), stamp())
    }

    @Test
    fun `a legacy stamp without base and a matching sha256 applies the unseen overlay and ends with base set`() {
        // What 0.0.35 left: its tree (with a file that differs from the asset, to
        // catch a re-extract) and a stamp that names versionCode, asset and sha256 only.
        val asset = baseTar("etc/hostname" to "base", "usr/bin/bwrap" to "old shim")
        File(tempDir, "etc").mkdirs()
        File(tempDir, "etc/hostname").writeText("tree")
        File(tempDir, "usr/bin").mkdirs()
        File(tempDir, "usr/bin/bwrap").writeText("old shim")
        marker().writeText("versionCode=35\nasset=rootfs.bin\nsha256=${sha256(asset)}\n")
        val overlay36 = overlayTar(emptyList(), Member.Regular("./usr/bin/bwrap", "new shim"))
        val opens = IntArray(1)

        val outcome =
            GuestImageInstaller.ensureChain(
                targetDir = tempDir,
                image = GuestImage("rootfs.bin", 36),
                openAsset = {
                    opens[0]++
                    ByteArrayInputStream(asset)
                },
                overlays = shipped(36),
                openOverlay = { ByteArrayInputStream(overlay36) },
                extractor = AssetExtractor(NioLinkCreator()),
                keepExisting = GuestImageInstaller::keepGuestHome,
            )

        assertEquals(GuestImageChainOutcome.Ready(null, listOf(36L)), outcome)
        assertEquals(1, opens[0], "one hash proves the base")
        assertEquals("tree", File(tempDir, "etc/hostname").readText(), "the base is not re-extracted")
        assertEquals("new shim", File(tempDir, "usr/bin/bwrap").readText())
        assertEquals(GuestImageStamp(36, "rootfs.bin", sha256(asset), base = sha256(asset), overlays = listOf(36L)), stamp())
    }

    @Test
    fun `a Failed apply leaves the stamp unchanged so the next launch retries it`() {
        val asset = baseTar("etc/hostname" to "base")
        GuestImageStamp(37, "rootfs.bin", sha256(asset), base = sha256(asset), overlays = listOf(36L)).write(marker())
        val before = marker().readText()
        val calls = mutableListOf<Long>()

        val noSpace =
            chain(asset, shipped(36, 37, 38), calls = calls, result = {
                if (it == 37L) OverlayApplier.Outcome.NoSpace(1200, 10) else OverlayApplier.Outcome.Applied
            })
        val failed =
            chain(asset, shipped(36, 37, 38), calls = calls, result = {
                if (it == 37L) OverlayApplier.Outcome.Failed(IOException("corrupt")) else OverlayApplier.Outcome.Applied
            })

        assertEquals(GuestImageChainOutcome.NoSpace(1200, 10, overlay = 37L), noSpace)
        assertEquals(37L, (failed as GuestImageChainOutcome.Failed).overlay)
        assertEquals(listOf(37L, 37L), calls, "a stopped overlay stops the chain: 38 is never tried")
        assertEquals(before, marker().readText(), "the stamp does not list a stopped overlay")

        val retried = chain(asset, shipped(36, 37, 38), calls = calls)

        assertEquals(GuestImageChainOutcome.Ready(null, listOf(37L, 38L)), retried)
        assertEquals(listOf(36L, 37L, 38L), stamp()!!.overlays)
    }

    @Test
    fun `an up-to-date tree reads nothing and writes nothing`() {
        val asset = baseTar("etc/hostname" to "base")
        GuestImageStamp(37, "rootfs.bin", "abc", base = "abc", overlays = listOf(36L, 37L)).write(marker())
        val before = marker().readText()
        val calls = mutableListOf<Long>()
        val opens = IntArray(1)

        val outcome = chain(asset, shipped(36, 37), calls = calls, opens = opens)

        assertEquals(GuestImageChainOutcome.Ready(null, emptyList()), outcome)
        assertEquals(0, opens[0])
        assertEquals(emptyList<Long>(), calls)
        assertEquals(before, marker().readText())
    }

    @Test
    fun `overlay asset names parse to ascending versionCodes`() {
        assertEquals(emptyList<GuestImageOverlay>(), GuestImageOverlay.parseList(""))
        assertEquals(emptyList<GuestImageOverlay>(), GuestImageOverlay.parseList(" , "))
        assertEquals(
            listOf(GuestImageOverlay(36, "rootfs-36.tar.zst"), GuestImageOverlay(100, "rootfs-100.tar.zst")),
            GuestImageOverlay.parseList("rootfs-100.tar.zst, rootfs-36.tar.zst,rootfs.bin"),
        )
    }
}
