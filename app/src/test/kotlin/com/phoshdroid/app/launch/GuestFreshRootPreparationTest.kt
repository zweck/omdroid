package com.phoshdroid.app.launch

import java.io.File
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GuestFreshRootPreparationTest {
    @TempDir lateinit var root: File

    @Test fun `first download prepares and validates while excluding every writer`() {
        val gate = GuestRootAccessGate()
        var validated = false
        GuestFreshRootPreparation(gate).prepare(root, { validated }, { true }) {
            assertTrue(gate.mutating)
            assertThrows(IllegalStateException::class.java) { gate.withWriter {} }
            assertThrows(IllegalStateException::class.java) { gate.beginMutation() }
            File(it, ".extraction_complete").createNewFile()
            validated = true
        }
        assertFalse(gate.mutating)
        gate.withWriter { assertTrue(validated) }
        GuestFreshRootPreparation(gate).prepare(root, { validated }, { false }) {
            fail<Unit>("An available runtime must not be extracted again")
        }
    }

    @Test fun `old or pending roots are never extracted over`() {
        val gate = GuestRootAccessGate()
        for (completed in listOf(false, true)) {
            if (completed) File(root, ".extraction_complete").createNewFile()
            assertThrows(IllegalStateException::class.java) {
                GuestFreshRootPreparation(gate).prepare(root, { false }, { completed }) {
                    fail<Unit>("Must not overwrite an old or unconfirmed root")
                }
            }
            assertFalse(gate.mutating)
        }
    }

    @Test fun `failed first extraction releases the gate and permits a retry`() {
        val gate = GuestRootAccessGate()
        assertThrows(IllegalArgumentException::class.java) {
            GuestFreshRootPreparation(gate).prepare(root, { false }, { true }) {
                File(it, "partial").writeText("partial extraction")
                throw IllegalArgumentException("interrupted")
            }
        }
        assertFalse(gate.mutating)
        var validated = false
        GuestFreshRootPreparation(gate).prepare(root, { validated }, { true }) {
            assertEquals("partial extraction", File(it, "partial").readText())
            validated = true
        }
        assertFalse(gate.mutating)
    }

    @Test fun `a malformed extracted image never admits a download`() {
        val gate = GuestRootAccessGate()
        assertThrows(IllegalStateException::class.java) {
            GuestFreshRootPreparation(gate).prepare(root, { false }, { true }) {
                File(it, ".extraction_complete").createNewFile()
            }
        }
        assertFalse(gate.mutating)
    }

    @Test fun `another initialization or reset excludes even a currently valid root`() {
        val gate = GuestRootAccessGate()
        gate.beginMutation()
        assertThrows(IllegalStateException::class.java) {
            GuestFreshRootPreparation(gate).prepare(root, { true }, { true }) {
                fail<Unit>("Must not enter another operation")
            }
        }
        assertTrue(gate.mutating)
        gate.endMutation()
    }
}
