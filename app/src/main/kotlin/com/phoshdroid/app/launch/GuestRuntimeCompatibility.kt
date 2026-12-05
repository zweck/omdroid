package com.phoshdroid.app.launch

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.Properties

/** Check the library cohort before updating the desktop or its native overlay. */
object GuestRuntimeCompatibility {
    const val MANIFEST_ASSET = "guest-runtime.properties"

    data class Requirement(val version: String, val manifestSha256: String, val targetId: String? = null) {
        companion object {
            fun read(input: InputStream): Requirement {
                val values = Properties().apply { load(input) }
                require(values.getProperty("format") == "1") { "Unsupported guest runtime requirement" }
                val version = values.getProperty("graphics_version", "")
                val hash = values.getProperty("graphics_manifest_sha256", "")
                val targetId = values.getProperty("target_id")
                require(version.matches(Regex("[A-Za-z0-9.+_-]+"))) { "Invalid graphics version" }
                require(hash.matches(Regex("[0-9a-f]{64}"))) { "Invalid graphics manifest hash" }
                require(targetId == null || targetId.matches(Regex("[0-9a-f]{64}"))) { "Invalid package target identity" }
                return Requirement(version, hash, targetId)
            }
        }
    }

    /**
     * A matching graphics build alone does not establish the package target:
     * Qt/media/font/provider updates can leave the graphics build unchanged.
     * This marker is written by fresh-image validation or a validated clone.
     * It records the last accepted distribution target, not arbitrary later
     * packages installed by the user, and is checked before root publication.
     */
    fun checkTarget(root: File, requirement: Requirement) {
        check(root, requirement)
        val targetId = checkNotNull(requirement.targetId) { "The APK has no package target identity" }
        val marker = File(root, "usr/share/omdroid/runtime-target")
        check(Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) && marker.length() <= 65 &&
            marker.readText().trim() == targetId) { "The guest requires a complete package migration" }
    }

    /** Read-only: an incompatible existing guest remains usable with its prior APK. */
    fun check(root: File, requirement: Requirement) {
        val packageDir = File(root, "var/lib/pacman/local/omdroid-graphics-runtime-${requirement.version}")
        val desc = File(packageDir, "desc")
        check(desc.isFile) { "The required graphics package is not installed" }
        val fields = desc.readText().trim().split("\n\n").associate { block ->
            val lines = block.lines()
            lines.first() to lines.drop(1)
        }
        check(fields["%NAME%"] == listOf("omdroid-graphics-runtime") &&
            fields["%VERSION%"] == listOf(requirement.version) &&
            fields["%ARCH%"] == listOf("aarch64")) { "The graphics package metadata does not match" }
        val manifest = File(root, "usr/share/omdroid/graphics-runtime.json")
        check(manifest.isFile) { "The graphics package is incomplete" }
        val actual = MessageDigest.getInstance("SHA-256").digest(manifest.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(actual == requirement.manifestSha256) { "The graphics build cohort does not match this APK" }
    }
}
