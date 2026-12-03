package com.phoshdroid.app.launch

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GuestUpdateProgressTest {
    @TempDir lateinit var parent: File

    @Test fun `elapsed time spans stages and resets for a new update`() {
        var now = 1000L
        val progress = GuestUpdateProgress { now }
        progress.stage(GuestUpdateProgress.Stage.COPYING)
        assertNull(progress.snapshot)
        progress.begin()
        now += 65_000
        progress.stage(GuestUpdateProgress.Stage.DOWNLOADING)
        assertEquals("1:05", progress.elapsed(progress.snapshot!!))
        now += 500_000
        progress.stage(GuestUpdateProgress.Stage.VERIFYING)
        assertEquals("9:25", progress.elapsed(progress.snapshot!!))
        progress.finish()
        assertNull(progress.snapshot)
        progress.begin()
        assertEquals("0:00", progress.elapsed(progress.snapshot!!))
        now -= 10_000
        assertEquals("0:00", progress.elapsed(progress.snapshot!!))
    }

    @Test fun `reader tolerates missing invalid and replaced progress records`() {
        val file = File(parent, "progress.properties")
        assertNull(GuestUpdateProgress.readGuestStage(file))
        for (text in listOf("", "format=2\nstage=installing\n", "format=1\nstage=complete\n",
                "format=1\nstage=installing\n" + " ".repeat(512), "format=1\nstage=\\uNOPE")) {
            file.writeText(text)
            assertNull(GuestUpdateProgress.readGuestStage(file))
        }
        file.writeText("format=1\nstage=downloading\n")
        assertEquals(GuestUpdateProgress.Stage.DOWNLOADING, GuestUpdateProgress.readGuestStage(file))
        val replacement = File(parent, "progress.new").apply { writeText("format=1\nstage=installing\n") }
        Files.move(replacement.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        assertEquals(GuestUpdateProgress.Stage.INSTALLING, GuestUpdateProgress.readGuestStage(file))
        val link = File(parent, "link")
        Files.createSymbolicLink(link.toPath(), file.toPath())
        assertNull(GuestUpdateProgress.readGuestStage(link))
    }
}
