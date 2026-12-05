package com.phoshdroid.app.launch

import com.phoshdroid.app.proot.ProcTree
import java.util.concurrent.TimeUnit

/** Let PRoot kill its tracees, including GPG helpers reparented outside its process tree. */
internal object GuestTransactionStop {
    fun stop(
        process: Process,
        timeoutMs: Long = 5_000,
        signal: (Int, Int) -> Unit = android.os.Process::sendSignal,
        tracees: (Int) -> List<Int> = { ProcTree.tracees(it) },
    ) {
        if (!process.isAlive) return
        val pid = ProcTree.pidOf(process)
        check(pid > 0) { "Cannot identify the desktop update process" }
        // PRoot handles SIGQUIT by killing every tracee and draining its event loop.
        // SIGTERM is ignored; killing only the tracer can orphan gpg-agent.
        signal(pid, 3)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var interrupted = false
        try {
            while (process.isAlive) {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Desktop update cancellation is still running; restart the app before retrying" }
                try {
                    if (process.waitFor(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)) return
                } catch (_: InterruptedException) {
                    // Service teardown may cancel again. Finish cleanup before releasing the root.
                    interrupted = true
                    continue
                }
                if (process.isAlive) {
                    // ART can leave SIGQUIT blocked in a ProcessBuilder child. Kill the
                    // kernel-reported tracees, including detached signing workers, first.
                    // Re-scan while PRoot drains exit events, covering concurrent forks.
                    val workers = tracees(pid)
                    workers.forEach { signal(it, 9) }
                    if (workers.isEmpty()) process.destroyForcibly()
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
