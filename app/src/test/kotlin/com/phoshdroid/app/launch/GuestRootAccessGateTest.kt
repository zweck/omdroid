package com.phoshdroid.app.launch

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GuestRootAccessGateTest {
    @Test fun `download excludes migration until its worker exits`() {
        val gate = GuestRootAccessGate()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Thread {
            gate.withWriter { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
        }.apply { start() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertThrows(IllegalStateException::class.java) { gate.beginMutation() }
            assertFalse(gate.mutating)
        } finally {
            release.countDown()
            worker.join(5000)
        }
        assertFalse(worker.isAlive)
        gate.beginMutation()
        assertThrows(IllegalStateException::class.java) { gate.withWriter { fail<Unit>("must not write") } }
        gate.endMutation()
        assertEquals("available", gate.withWriter { "available" })
    }

    @Test fun `failed file operation releases its root`() {
        val gate = GuestRootAccessGate()
        assertThrows(IllegalArgumentException::class.java) {
            gate.withWriter { throw IllegalArgumentException("failed download") }
        }
        gate.beginMutation()
        assertTrue(gate.mutating)
        assertThrows(IllegalStateException::class.java) { gate.beginMutation() }
        gate.endMutation()
    }
}
