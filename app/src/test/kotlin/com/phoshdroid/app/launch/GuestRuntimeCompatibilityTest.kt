package com.phoshdroid.app.launch

import java.io.File
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GuestRuntimeCompatibilityTest {
    @TempDir lateinit var root: File
    private val manifest = "tested graphics cohort\n"
    private val requirement = GuestRuntimeCompatibility.Requirement(
        "20261130-1",
        MessageDigest.getInstance("SHA-256").digest(manifest.toByteArray())
            .joinToString("") { "%02x".format(it) },
    )

    private fun file(path: String, contents: String) = File(root, path).apply {
        parentFile!!.mkdirs()
        writeText(contents)
    }

    private fun installed(arch: String = "aarch64") {
        file("var/lib/pacman/local/omdroid-graphics-runtime-20261130-1/desc",
            "%NAME%\nomdroid-graphics-runtime\n\n%VERSION%\n20261130-1\n\n%ARCH%\n$arch\n")
        file("usr/share/omdroid/graphics-runtime.json", manifest)
    }

    @Test fun `old guest is rejected without modifying desktop or user files`() {
        val desktop = file("usr/share/omarchy/shell/shell.qml", "old desktop")
        val autostart = file("home/omarchy/.config/hypr/autostart.lua", "user application")
        assertThrows(IllegalStateException::class.java) { GuestRuntimeCompatibility.check(root, requirement) }
        assertEquals("old desktop", desktop.readText())
        assertEquals("user application", autostart.readText())
        assertFalse(File(root, "var/lib/pacman/local").exists())
    }

    @Test fun `matching registered graphics cohort is accepted`() {
        installed()
        assertDoesNotThrow { GuestRuntimeCompatibility.check(root, requirement) }
    }

    @Test fun `unchanged graphics do not hide a changed package target`() {
        installed()
        file("usr/share/omdroid/runtime-target", "a".repeat(64) + "\n")
        assertDoesNotThrow { GuestRuntimeCompatibility.checkTarget(root, requirement.copy(targetId = "a".repeat(64))) }
        assertThrows(IllegalStateException::class.java) {
            GuestRuntimeCompatibility.checkTarget(root, requirement.copy(targetId = "b".repeat(64)))
        }
    }

    @Test fun `an old guest without a package target needs migration even with current graphics`() {
        installed()
        assertThrows(IllegalStateException::class.java) {
            GuestRuntimeCompatibility.checkTarget(root, requirement.copy(targetId = "a".repeat(64)))
        }
    }

    @Test fun `unregistered manifest cannot make a guest compatible`() {
        file("usr/share/omdroid/graphics-runtime.json", manifest)
        assertThrows(IllegalStateException::class.java) { GuestRuntimeCompatibility.check(root, requirement) }
    }

    @Test fun `wrong architecture or build manifest is rejected`() {
        installed("x86_64")
        assertThrows(IllegalStateException::class.java) { GuestRuntimeCompatibility.check(root, requirement) }
        installed()
        file("usr/share/omdroid/graphics-runtime.json", "another build")
        assertThrows(IllegalStateException::class.java) { GuestRuntimeCompatibility.check(root, requirement) }
    }

    @Test fun `manifest rejects a version that could escape the package directory`() {
        val text = "format=1\ngraphics_version=../../wrong\ngraphics_manifest_sha256=${requirement.manifestSha256}\n"
        assertThrows(IllegalArgumentException::class.java) {
            GuestRuntimeCompatibility.Requirement.read(text.byteInputStream())
        }
    }
}
