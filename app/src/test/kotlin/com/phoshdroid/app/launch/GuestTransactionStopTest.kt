package com.phoshdroid.app.launch

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

class GuestTransactionStopTest {
    private class Child(private val exitOnWait: Boolean) : Process() {
        var alive = true
        var waits = 0
        override fun isAlive() = alive
        override fun toString() = "Process[pid=1234]"
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
        override fun destroy() = error("SIGTERM must not replace PRoot cleanup")
        override fun destroyForcibly(): Process = error("SIGKILL can orphan a detached tracee")
        override fun waitFor(): Int = error("Cleanup must use a bounded wait")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waits++
            if (Thread.interrupted()) throw InterruptedException()
            if (exitOnWait) alive = false else TimeUnit.NANOSECONDS.sleep(unit.toNanos(timeout))
            return !alive
        }
    }

    @Test fun `a second cancellation does not abandon cleanup and retains interrupt status`() {
        val child = Child(exitOnWait = true)
        val signals = mutableListOf<Pair<Int, Int>>()
        try {
            GuestTransactionStop.stop(child, tracees = { emptyList() }, signal = { pid, signal ->
                signals += pid to signal
                Thread.currentThread().interrupt()
            })
            assertEquals(listOf(1234 to 3), signals)
            assertEquals(2, child.waits)
            assertFalse(child.isAlive)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun `a cleanup timeout leaves the live worker observable instead of force killing its tracer`() {
        val child = Child(exitOnWait = false)
        val started = System.nanoTime()
        val error = assertThrows(IllegalStateException::class.java) {
            GuestTransactionStop.stop(child, timeoutMs = 20, signal = { _, _ -> }, tracees = { listOf(4321) })
        }
        assertTrue(error.message!!.contains("restart the app"))
        assertTrue(child.isAlive)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000)
    }

    @Test fun `an exited transaction needs no signal`() {
        val child = Child(exitOnWait = true).apply { alive = false }
        GuestTransactionStop.stop(child, signal = { _, _ -> fail("Exited process was signalled") })
        assertEquals(0, child.waits)
    }

    @Test fun `blocked cleanup signal still kills all reported tracees before the tracer`() {
        val child = Child(exitOnWait = false)
        val signals = mutableListOf<Pair<Int, Int>>()
        GuestTransactionStop.stop(child, timeoutMs = 1_000, tracees = {
            assertEquals(1234, it)
            listOf(4321, 4322)
        }, signal = { pid, signal ->
            signals += pid to signal
            if (pid == 4322 && signal == 9) child.alive = false
        })
        assertEquals(listOf(1234 to 3, 4321 to 9, 4322 to 9), signals)
        assertFalse(child.isAlive)
    }
}
