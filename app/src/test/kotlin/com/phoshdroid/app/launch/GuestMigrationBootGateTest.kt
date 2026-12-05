package com.phoshdroid.app.launch

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GuestMigrationBootGateTest {
    @TempDir
    lateinit var directory: Path

    private val cohort = "a".repeat(64)

    @Test
    fun `process recreation does not substitute for a new Android boot`() {
        assertFalse(GuestMigrationBootGate(directory.toFile()).ready(cohort, 20, "1".repeat(64)))
        assertFalse(GuestMigrationBootGate(directory.toFile()).ready(cohort, 20, "1".repeat(64)))
        assertTrue(GuestMigrationBootGate(directory.toFile()).ready(cohort, 21, "1".repeat(64)))
    }

    @Test
    fun `a new cohort must establish its own boot boundary`() {
        val gate = GuestMigrationBootGate(directory.toFile())
        assertFalse(gate.ready(cohort, 20, "1".repeat(64)))
        assertTrue(gate.ready(cohort, 21, "1".repeat(64)))
        assertFalse(gate.ready("b".repeat(64), 21, "1".repeat(64)))
        assertTrue(gate.ready("b".repeat(64), 22, "1".repeat(64)))
    }

    @Test
    fun `reinstall after APK rollback cannot reuse an earlier boot proof`() {
        val gate = GuestMigrationBootGate(directory.toFile())
        assertFalse(gate.ready(cohort, 20, "1".repeat(64)))
        assertTrue(gate.ready(cohort, 21, "1".repeat(64)))
        assertFalse(gate.ready(cohort, 21, "2".repeat(64)))
        assertTrue(gate.ready(cohort, 22, "2".repeat(64)))
    }

    @Test
    fun `a restored counter needs a new local boot and an unavailable counter is rejected`() {
        val gate = GuestMigrationBootGate(directory.toFile())
        assertFalse(gate.ready(cohort, 20, "1".repeat(64)))
        assertFalse(gate.ready(cohort, 1, "1".repeat(64)))
        assertTrue(gate.ready(cohort, 2, "1".repeat(64)))
        assertThrows(IllegalArgumentException::class.java) { gate.ready(cohort, -1, "1".repeat(64)) }
    }

    @Test
    fun `corrupt or redirected proof never permits the update`() {
        val state = directory.resolve("boot-gate.properties")
        Files.writeString(state, "format=1\ncohort=$cohort\nboot_count=bad\n")
        val gate = GuestMigrationBootGate(directory.toFile())
        assertThrows(IllegalStateException::class.java) { gate.ready(cohort, 21, "1".repeat(64)) }
        Files.delete(state)
        val other = directory.resolve("other.properties")
        Files.writeString(other, "format=1\ncohort=$cohort\nboot_count=1\ninstallation=${"1".repeat(64)}\n")
        Files.createSymbolicLink(state, other)
        assertThrows(IllegalStateException::class.java) { gate.ready(cohort, 21, "1".repeat(64)) }
    }
}
