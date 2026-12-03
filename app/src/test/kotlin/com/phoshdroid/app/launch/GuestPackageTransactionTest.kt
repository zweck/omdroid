package com.phoshdroid.app.launch

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class GuestPackageTransactionTest {
    @TempDir lateinit var parent: File
    private val manifest = GuestUpdateBundle.Manifest("a".repeat(64), "b".repeat(64), 100, 200)

    @Test fun `progress polling can be interrupted and terminates the transaction`() {
        val transaction = GuestPackageTransaction(parent, parent, parent) { child ->
            GuestTransactionStop.stop(child, tracees = { com.phoshdroid.app.proot.ProcTree.descendants(it) }, signal = { pid, signal ->
                check(ProcessBuilder("kill", "-$signal", "$pid").start().waitFor() == 0)
            })
        }
        val progress = File(parent, "progress.properties").apply { writeText("format=1\nstage=downloading\n") }
        // Like PRoot, this supervisor owns cleanup of a worker. Killing only the
        // supervisor bypasses its handler and leaves the worker alive.
        val workerPid = File(parent, "worker.pid")
        val script = """
            import os, signal, sys, time
            child = os.fork()
            if child == 0:
                time.sleep(30)
                os._exit(0)
            def stop(signum, frame):
                try:
                    os.kill(child, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                os.waitpid(child, 0)
                sys.exit(0)
            signal.signal(signal.SIGQUIT, stop)
            signal.pthread_sigmask(signal.SIG_UNBLOCK, {signal.SIGQUIT})
            with open(sys.argv[1], 'w') as stream:
                stream.write(str(child))
            while True:
                time.sleep(1)
        """.trimIndent()
        val child = ProcessBuilder("python3", "-c", script, workerPid.path).start()
        val reported = CountDownLatch(1)
        val outcome = AtomicReference<Throwable?>()
        val worker = thread {
            try {
                transaction.awaitTransaction(child, progress) { reported.countDown() }
            } catch (error: Throwable) {
                outcome.set(error)
            }
        }
        try {
            assertTrue(reported.await(5, TimeUnit.SECONDS), "Progress must be reported while the child runs")
            assertTrue(workerPid.isFile, "Supervisor must have registered its cleanup handler")
            val descendant = ProcessHandle.of(workerPid.readText().toLong()).orElseThrow()
            assertTrue(descendant.isAlive)
            worker.interrupt()
            worker.join(7000)
            assertFalse(worker.isAlive, "Cancel must interrupt the wait promptly")
            assertInstanceOf(InterruptedException::class.java, outcome.get())
            assertTrue(child.waitFor(5, TimeUnit.SECONDS), "Cancel must terminate the child")
            assertFalse(descendant.isAlive, "Cancel must stop the supervised worker before returning")
            assertFalse(transaction.hasLiveProcess)
        } finally {
            worker.interrupt()
            if (workerPid.isFile) ProcessHandle.of(workerPid.readText().toLong()).ifPresent { it.destroyForcibly() }
            child.destroyForcibly()
            worker.join(5000)
            child.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `a reported stage does not hide a failed transaction exit`() {
        val transaction = GuestPackageTransaction(parent, parent, parent)
        val progress = File(parent, "progress.properties").apply { writeText("format=1\nstage=settings\n") }
        val stages = mutableListOf<GuestUpdateProgress.Stage>()
        val child = ProcessBuilder("sh", "-c", "exit 7").start()
        try {
            assertEquals(7, transaction.awaitTransaction(child, progress, stages::add))
            assertEquals(listOf(GuestUpdateProgress.Stage.SETTINGS), stages)
        } finally {
            child.destroyForcibly()
        }
    }

    @Test fun `same source and candidate is rejected before touching guest files`() {
        val source = File(parent, "guest").apply { mkdir() }
        val preserved = File(source, "user-data").apply { writeText("keep") }
        val work = File(parent, "work")
        assertThrows(IllegalArgumentException::class.java) {
            GuestPackageTransaction(File(parent, "native"), work, File(parent, "runtime")).run(source, source, parent, manifest)
        }
        assertEquals("keep", preserved.readText())
        assertFalse(work.exists())
    }

    @Test fun `transaction isolates tmp and never binds external user storage`() {
        val command = GuestPackageTransaction(File(parent, "native"), File(parent, "work"), File(parent, "runtime")).command(
            File(parent, "new guest"), File(parent, "verified inputs"), manifest, File(parent, "private tmp"))
        assertEquals(File(parent, "new guest").absolutePath, command[command.indexOf("-r") + 1])
        assertTrue(command.contains("${File(parent, "private tmp").absolutePath}:/tmp"))
        assertTrue(command.contains("${File(parent, "verified inputs").absolutePath}:/run/omdroid-update"))
        assertFalse(command.any { "sdcard" in it || "omarchy-runtime" in it })
        assertTrue(command.contains("OMDROID_GUEST_UPDATE=${manifest.cohort}"))
        assertTrue(command.contains("--kill-on-exit"))
    }

    @Test fun `overlong proot temporary path is rejected before starting the package transaction`() {
        val source = File(parent, "original").apply { mkdir() }
        val clone = File(parent, "clone").apply { mkdir() }
        val error = assertThrows(IllegalStateException::class.java) {
            GuestPackageTransaction(File(parent, "native"), File(parent, "logs"), File(parent, "x".repeat(100)))
                .run(source, clone, parent, manifest)
        }
        assertTrue(error.message!!.contains("temporary path is too long"))
        assertEquals(0, clone.listFiles()!!.size)
    }
}
