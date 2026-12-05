package com.phoshdroid.app.launch

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GuestRootUpdateTest {
    @TempDir lateinit var parent: File
    private val cohort = "a".repeat(64)
    private fun file(root: File, name: String, value: String): File = File(root, name).apply {
        parentFile!!.mkdirs()
        writeText(value)
    }
    private fun original(): File = File(parent, "omarchy").apply {
        mkdir()
        file(this, "usr/bin/application", "old binary")
        file(this, "home/omarchy/.config/hypr/autostart.lua", "user autostart")
        file(this, "home/omarchy/Documents/user.txt", "user document")
        file(this, "var/lib/pacman/local/user-app/desc", "user-installed package")
    }

    @Test fun `upgrade preserves originals and publishes only after callback succeeds`() {
        val old = original()
        val updater = GuestRootUpdate(parent, "omarchy")
        val candidate = updater.prepare(cohort) { stage ->
            assertEquals(old, updater.activeRoot())
            assertEquals("user autostart", File(stage, "home/omarchy/.config/hypr/autostart.lua").readText())
            assertEquals("user-installed package", File(stage, "var/lib/pacman/local/user-app/desc").readText())
            file(stage, "usr/bin/application", "new binary")
        }
        assertEquals(candidate, updater.activeRoot())
        assertEquals("old binary", File(old, "usr/bin/application").readText())
        assertEquals("new binary", File(candidate, "usr/bin/application").readText())
    }

    @Test fun `copy stage is reported before copying and transaction sees the copied files`() {
        val old = original()
        val updater = GuestRootUpdate(parent, "omarchy")
        var copyReported = false
        updater.prepare(cohort, onCopyStarted = {
            assertEquals(old, updater.activeRoot())
            assertFalse(parent.listFiles()!!.any { it.isDirectory && it != old })
            copyReported = true
        }) { clone ->
            assertTrue(copyReported)
            assertEquals("user document", File(clone, "home/omarchy/Documents/user.txt").readText())
        }
    }

    @Test fun `failed package transaction keeps original selected and candidate recoverable`() {
        val old = original()
        var staged: File? = null
        val updater = GuestRootUpdate(parent, "omarchy")
        assertThrows(IllegalStateException::class.java) {
            updater.prepare(cohort) { stage ->
                staged = stage
                file(stage, "usr/bin/application", "partial transaction")
                error("dependency solver rejected upgrade")
            }
        }
        assertEquals(old, updater.activeRoot())
        assertEquals("old binary", File(old, "usr/bin/application").readText())
        assertEquals("user document", File(staged, "home/omarchy/Documents/user.txt").readText())
    }

    @Test fun `unconfirmed boot returns to previous guest without deleting either root`() {
        val old = original()
        val candidate = GuestRootUpdate(parent, "omarchy").prepare(cohort) { }
        val recovered = GuestRootUpdate(parent, "omarchy")
        recovered.recover()
        assertEquals(old, recovered.activeRoot())
        assertTrue(candidate.isDirectory)
        recovered.recover()
        assertEquals(old, recovered.activeRoot())
    }

    @Test fun `cancellation durably rejects clone even when worker interrupt flag is set`() {
        val old = original()
        val updater = GuestRootUpdate(parent, "omarchy")
        try {
            assertThrows(InterruptedException::class.java) {
                updater.prepare(cohort) {
                    Thread.currentThread().interrupt()
                    throw InterruptedException("cancelled transaction")
                }
            }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals(old, updater.activeRoot())
        assertTrue(updater.rejected(cohort))
        assertTrue(File(parent, ".omarchy-runtime.properties").readText().contains("phase=failed"))
        assertEquals("user document", File(old, "home/omarchy/Documents/user.txt").readText())
    }

    @Test fun `cancelled callback cannot publish a candidate when it returns normally`() {
        original()
        val updater = GuestRootUpdate(parent, "omarchy")
        try {
            assertThrows(InterruptedException::class.java) {
                updater.prepare(cohort) { Thread.currentThread().interrupt() }
            }
        } finally {
            Thread.interrupted()
        }
        assertFalse(updater.pending)
        assertTrue(updater.rejected(cohort))
    }

    @Test fun `confirmed boot remains active after recovery and next failed update`() {
        original()
        val updater = GuestRootUpdate(parent, "omarchy")
        val confirmed = updater.prepare(cohort) { }
        updater.confirmBoot()
        val recovered = GuestRootUpdate(parent, "omarchy")
        recovered.recover()
        assertEquals(confirmed, recovered.activeRoot())
        assertThrows(IllegalStateException::class.java) {
            recovered.prepare("b".repeat(64)) { error("second update failed") }
        }
        assertEquals(confirmed, recovered.activeRoot())
    }

    @Test fun `hard-link backing symlinks are rebased and do not share old guest data`() {
        val old = original()
        val backing = file(old, ".l2s/.l2s.example.0002", "linked data")
        val first = File(old, "home/omarchy/first")
        val second = File(old, "home/omarchy/second")
        Files.createSymbolicLink(first.toPath(), backing.toPath())
        Files.createSymbolicLink(second.toPath(), backing.toPath())
        Files.createSymbolicLink(File(old, "home/omarchy/guest-link").toPath(), File("/usr/bin/application").toPath())
        val copy = GuestRootUpdate(parent, "omarchy").prepare(cohort) { }
        File(copy, "home/omarchy/first").writeText("new linked data")
        assertEquals("new linked data", File(copy, "home/omarchy/second").readText())
        assertEquals("linked data", first.readText())
        assertEquals(File("/usr/bin/application").toPath(), Files.readSymbolicLink(File(copy, "home/omarchy/guest-link").toPath()))
    }

    @Test fun `runtime mount contents are omitted while ordinary files retain modes`() {
        val old = original()
        file(old, "run/stale-socket-name", "stale runtime")
        val program = File(old, "usr/bin/application")
        program.setExecutable(true)
        val copy = GuestRootUpdate(parent, "omarchy").prepare(cohort) { }
        assertTrue(File(copy, "run").isDirectory)
        assertFalse(File(copy, "run/stale-socket-name").exists())
        assertEquals(Files.getPosixFilePermissions(program.toPath()),
            Files.getPosixFilePermissions(File(copy, "usr/bin/application").toPath()))
    }

    @Test fun `Android storage placeholders do not block sizing or cloning and retain their modes`() {
        val old = original()
        val mounts = listOf("sdcard", "home/omarchy/Phone", "run")
        val ownerAccess = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
        var copy: File? = null
        for (name in mounts) {
            file(old, "$name/not-guest-data", "runtime mount contents")
            Files.setPosixFilePermissions(File(old, name).toPath(), emptySet())
        }
        try {
            copy = GuestRootUpdate(parent, "omarchy").prepare(cohort) { stage ->
                assertEquals("user document", File(stage, "home/omarchy/Documents/user.txt").readText())
            }
            for (name in mounts) {
                val source = File(old, name).toPath()
                val target = File(copy, name).toPath()
                assertTrue(Files.isDirectory(target))
                assertEquals(emptySet<java.nio.file.attribute.PosixFilePermission>(), Files.getPosixFilePermissions(source))
                assertEquals(Files.getPosixFilePermissions(source), Files.getPosixFilePermissions(target))
                Files.setPosixFilePermissions(target, ownerAccess)
                assertEquals(emptyList<String>(), target.toFile().list()!!.toList())
                Files.setPosixFilePermissions(source, ownerAccess)
                assertEquals("runtime mount contents", source.resolve("not-guest-data").toFile().readText())
            }
        } finally {
            for (root in listOfNotNull(old, copy)) for (name in mounts) {
                val path = File(root, name).toPath()
                if (Files.isDirectory(path)) Files.setPosixFilePermissions(path, ownerAccess)
            }
        }
    }

    @Test fun `readable storage names and storage symlinks retain user data`() {
        val old = original()
        file(old, "home/omarchy/Phone/user.txt", "local phone directory")
        Files.createSymbolicLink(File(old, "sdcard").toPath(), File("/home/omarchy/Documents").toPath())
        val copy = GuestRootUpdate(parent, "omarchy").prepare(cohort) { }
        assertEquals("local phone directory", File(copy, "home/omarchy/Phone/user.txt").readText())
        assertEquals(File("/home/omarchy/Documents").toPath(), Files.readSymbolicLink(File(copy, "sdcard").toPath()))
    }

    @Test fun `an unreadable ordinary directory still refuses migration instead of dropping files`() {
        val old = original()
        val privateDirectory = File(old, "home/omarchy/Documents")
        Files.setPosixFilePermissions(privateDirectory.toPath(), emptySet())
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(privateDirectory.toPath()),
                "This regression requires a non-root process")
            assertThrows(java.nio.file.AccessDeniedException::class.java) {
                GuestRootUpdate(parent, "omarchy").prepare(cohort) { error("must not publish") }
            }
            assertEquals(listOf("omarchy"), parent.list()!!.toList())
            assertEquals(emptySet<java.nio.file.attribute.PosixFilePermission>(),
                Files.getPosixFilePermissions(privateDirectory.toPath()))
        } finally {
            Files.setPosixFilePermissions(privateDirectory.toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
        assertEquals("user document", File(privateDirectory, "user.txt").readText())
    }

    @Test fun `host path aliases rebase without collapsing backing link chains`() {
        val old = original()
        val backing = file(old, ".l2s/.l2s.example.0001", "old data")
        val counted = File(old, ".l2s/.l2s.example.0002")
        Files.createSymbolicLink(counted.toPath(), backing.toPath())
        val alias = File(parent, "android-path-alias").toPath()
        Files.createSymbolicLink(alias, old.toPath())
        Files.createSymbolicLink(File(old, "home/omarchy/linked").toPath(), alias.resolve(".l2s/.l2s.example.0002"))
        val copy = GuestRootUpdate(parent, "omarchy").prepare(cohort) { }
        val linked = File(copy, "home/omarchy/linked")
        assertEquals(File(copy, ".l2s/.l2s.example.0002").toPath(), Files.readSymbolicLink(linked.toPath()))
        linked.writeText("new data")
        assertEquals("old data", backing.readText())
    }

    @Test fun `an interrupted copying phase never selects the partial root`() {
        val old = original()
        val candidate = "omarchy-runtime-${cohort.take(12)}-12345678"
        File(parent, candidate).mkdir()
        file(parent, ".omarchy-runtime.properties", "format=1\nphase=copying\nprevious=omarchy\ncandidate=$candidate\ncohort=$cohort\n")
        val recovered = GuestRootUpdate(parent, "omarchy")
        recovered.recover()
        assertEquals(old, recovered.activeRoot())
        assertTrue(File(parent, candidate).isDirectory)
    }

    @Test fun `cloning through a parent alias writes canonical backing chains`() {
        val base = parent
        parent = File(base, "real/guests").apply { mkdirs() }
        val old = original()
        val backing = file(old, ".l2s/data.0002", "old data")
        val intermediate = File(old, ".l2s/data.0001")
        Files.createSymbolicLink(intermediate.toPath(), backing.toPath())
        Files.createSymbolicLink(File(old, "home/omarchy/linked").toPath(), intermediate.toPath())
        val alias = File(base, "parent-alias")
        Files.createSymbolicLink(alias.toPath(), parent.parentFile!!.toPath())
        val copy = GuestRootUpdate(File(alias, "guests"), "omarchy").prepare(cohort) { }
        val linked = File(copy, "home/omarchy/linked")
        assertEquals(File(copy.canonicalFile, ".l2s/data.0001").toPath(), Files.readSymbolicLink(linked.toPath()))
        assertEquals(File(copy.canonicalFile, ".l2s/data.0002").toPath(),
            Files.readSymbolicLink(File(copy, ".l2s/data.0001").toPath()))
        linked.writeText("new data")
        assertEquals("old data", backing.readText())
        assertEquals("new data", File(copy, ".l2s/data.0002").readText())
    }

    @Test fun `insufficient space does not create transaction state or invoke updater`() {
        original()
        val updater = GuestRootUpdate(parent, "omarchy") { 0L }
        assertThrows(IllegalStateException::class.java) { updater.prepare(cohort) { error("must not run") } }
        assertEquals(listOf("omarchy"), parent.listFiles()!!.map { it.name })
    }

    @Test fun `factory reset clears owned versions without following links or removing another guest`() {
        val old = original()
        val other = file(parent, "other-guest/document", "keep other guest")
        Files.createSymbolicLink(File(old, "home/omarchy/outside").toPath(), other.parentFile.toPath())
        val updater = GuestRootUpdate(parent, "omarchy")
        updater.prepare(cohort) { }
        updater.confirmBoot()
        updater.reset()
        assertFalse(old.exists())
        assertEquals("keep other guest", other.readText())
        assertEquals(listOf("other-guest"), parent.list()!!.toList())
        assertEquals(old, updater.activeRoot())
    }

    @Test fun `interrupted factory reset resumes before a guest can be selected`() {
        original()
        file(parent, ".omarchy-reset-requested", "reset\n")
        val updater = GuestRootUpdate(parent, "omarchy")
        assertThrows(IllegalStateException::class.java) { updater.activeRoot() }
        updater.recover()
        assertFalse(updater.resetPending)
        assertFalse(updater.activeRoot().exists())
    }

    @Test fun `factory reset can enter package directories with no permission bits`() {
        val old = original()
        val privateDirectory = File(old, "run/systemd/dissect-root").apply { mkdirs() }
        File(privateDirectory, "fixture").writeText("private package data")
        val other = file(parent, "other-guest/document", "preserve")
        Files.createSymbolicLink(File(privateDirectory, "outside").toPath(), other.toPath())
        Files.setPosixFilePermissions(privateDirectory.toPath(), emptySet())
        try {
            GuestRootUpdate(parent, "omarchy").reset()
            assertFalse(old.exists())
            assertEquals("preserve", other.readText())
        } finally {
            if (privateDirectory.exists()) Files.setPosixFilePermissions(privateDirectory.toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test fun `a selected root symlink is rejected before traversing it`() {
        val outside = File(parent, "preserved").apply { mkdir() }
        file(outside, "user.txt", "keep")
        Files.createSymbolicLink(File(parent, "omarchy").toPath(), outside.toPath())
        assertThrows(IllegalStateException::class.java) {
            GuestRootUpdate(parent, "omarchy").prepare(cohort) { error("must not run") }
        }
        assertEquals("keep", File(outside, "user.txt").readText())
    }
}
