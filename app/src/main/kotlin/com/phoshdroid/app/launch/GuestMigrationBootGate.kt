package com.phoshdroid.app.launch

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.util.Properties

/**
 * A new Android boot drains raw document descriptors exported by older APKs.
 * The caller must block new guest writers from the first incompatible-cohort
 * observation until migration is confirmed. This ledger alone is not a lock.
 * A process restart, activity restart or elapsed time is never sufficient.
 */
class GuestMigrationBootGate(private val directory: File) {
    private val stateFile = File(directory, "boot-gate.properties")

    /**
     * Call only for an incompatible guest, with Settings.Global.BOOT_COUNT and
     * a digest of the current APK installation identity (sourceDir/update time).
     * Reinstalling after a rollback must not reuse an earlier boot proof.
     */
    @Synchronized
    fun ready(cohort: String, bootCount: Int, installationId: String): Boolean {
        require(cohort.matches(Regex("[0-9a-f]{64}"))) { "Invalid migration cohort" }
        require(installationId.matches(Regex("[0-9a-f]{64}"))) { "Invalid APK installation identity" }
        require(bootCount >= 0) { "Android boot count is unavailable" }
        check(!Files.isSymbolicLink(directory.toPath())) { "Invalid boot-gate directory" }
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create boot-gate directory" }
        val previous = read()?.takeIf { it.first == cohort && it.second == installationId }
        if (previous != null && bootCount > previous.third) return true
        // A reset counter can occur after backup/restore onto another device.
        // Arm on that device's current boot instead of accepting the old proof.
        if (previous == null || bootCount < previous.third) {
            write(cohort, bootCount, installationId)
        }
        return false
    }

    private fun read(): Triple<String, String, Int>? {
        if (!Files.exists(stateFile.toPath(), NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(stateFile.toPath(), NOFOLLOW_LINKS) && stateFile.length() <= 4096) {
            "Invalid boot-gate state"
        }
        val values = Properties().apply { stateFile.inputStream().use { load(it) } }
        val cohort = values.getProperty("cohort", "")
        val count = values.getProperty("boot_count", "").toIntOrNull()
        val installation = values.getProperty("installation", "")
        check(values.getProperty("format") == "1" && cohort.matches(Regex("[0-9a-f]{64}")) &&
            installation.matches(Regex("[0-9a-f]{64}")) &&
            count != null && count >= 0) { "Invalid boot-gate state" }
        return Triple(cohort, installation, count)
    }

    private fun write(cohort: String, bootCount: Int, installationId: String) {
        val temporary = File(directory, "boot-gate.properties.new")
        check(!Files.isSymbolicLink(temporary.toPath())) { "Invalid temporary boot-gate state" }
        FileOutputStream(temporary).use {
            it.write("format=1\ncohort=$cohort\nboot_count=$bootCount\ninstallation=$installationId\n".toByteArray())
            it.fd.sync()
        }
        Files.move(temporary.toPath(), stateFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        FileChannel.open(directory.toPath(), READ).use { it.force(true) }
    }
}
