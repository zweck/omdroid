package com.phoshdroid.app.launch

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GuestWebappMigrationTest {
    @TempDir lateinit var parent: File
    private val handler = "omarchy-webapp-handler-hey"
    private fun migrate(text: String) = GuestWebappMigration.addClass(text, handler, "chrome-app.hey.com__-Default")
    private fun write(root: File, name: String, text: String) = File(root, name).apply { parentFile!!.mkdirs(); writeText(text) }

    @Test fun `missing newline stays valid and repeated migration is unchanged`() {
        val before = "[Desktop Entry]\nExec=$handler"
        val after = migrate(before)
        assertEquals("$before\nStartupWMClass=chrome-app.hey.com__-Default\n", after)
        assertEquals(after, migrate(after))
    }

    @Test fun `custom handler and explicit window class are preserved`() {
        for (text in listOf("[Desktop Entry]\nExec=$handler-custom\n", "[Desktop Entry]\nExec=$handler\nStartupWMClass=user\n")) {
            assertEquals(text, migrate(text))
        }
    }

    @Test fun `action commands cannot trigger migration and new key belongs to main entry`() {
        val custom = "[Desktop Entry]\nExec=custom\n[Desktop Action Open]\nExec=$handler\n"
        assertEquals(custom, migrate(custom))
        val standard = "[Desktop Entry]\r\nExec=$handler %U\r\n[Desktop Action Open]\r\nExec=custom\r\n"
        assertEquals(standard.replace("[Desktop Action", "StartupWMClass=chrome-app.hey.com__-Default\r\n[Desktop Action"), migrate(standard))
    }

    @Test fun `migration operates on copy and preserves original document and launcher modes`() {
        val original = File(parent, "omarchy").apply { mkdir() }
        val path = "home/omarchy/.local/share/applications/HEY.desktop"
        val before = "[Desktop Entry]\nExec=$handler"
        val launcher = write(original, path, before).apply { setExecutable(true) }
        val modes = Files.getPosixFilePermissions(launcher.toPath())
        val candidate = GuestRootUpdate(parent, "omarchy").prepare("a".repeat(64)) { clone ->
            write(clone, "var/lib/omdroid/update-stage.json", "{}")
            assertEquals("updated", GuestWebappMigration.applyToClone(original, clone)["HEY"])
        }
        assertEquals(before, launcher.readText())
        assertEquals(migrate(before), File(candidate, path).readText())
        assertEquals(modes, Files.getPosixFilePermissions(File(candidate, path).toPath()))
    }

    @Test fun `linked launcher parent cannot redirect writes outside clone`() {
        val source = File(parent, "source").apply { mkdir() }
        val clone = File(parent, "clone").apply { mkdir() }
        write(clone, "var/lib/omdroid/update-stage.json", "{}")
        val outside = File(parent, "outside").apply { mkdir() }
        val launcher = write(outside, "HEY.desktop", "[Desktop Entry]\nExec=$handler")
        val apps = File(clone, "home/omarchy/.local/share/applications")
        apps.parentFile!!.mkdirs()
        Files.createSymbolicLink(apps.toPath(), outside.toPath())
        assertEquals("absent-or-linked; preserved", GuestWebappMigration.applyToClone(source, clone)["HEY"])
        assertFalse(launcher.readText().contains("StartupWMClass"))
        assertThrows(IllegalArgumentException::class.java) { GuestWebappMigration.applyToClone(clone, clone) }
    }
}
