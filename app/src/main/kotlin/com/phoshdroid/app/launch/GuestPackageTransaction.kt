package com.phoshdroid.app.launch

import com.phoshdroid.app.proot.ProotLinkStorage
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Run only on a stopped, unpublished clone; root publication belongs to GuestRootUpdate. */
class GuestPackageTransaction(
    private val nativeLibraryDir: File,
    private val work: File,
    private val runtimeParent: File,
    private val stopTransaction: (Process) -> Unit = { GuestTransactionStop.stop(it) },
) {
    private var process: Process? = null
    val hasLiveProcess: Boolean get() = process?.isAlive == true

    fun run(source: File, candidate: File, inputs: File, manifest: GuestUpdateBundle.Manifest,
            onStage: (GuestUpdateProgress.Stage) -> Unit = {}): File {
        require(source.canonicalFile != candidate.canonicalFile) { "The original guest cannot be the migration target" }
        check(Files.isDirectory(candidate.toPath(), NOFOLLOW_LINKS)) { "Missing staged guest" }
        require(!Files.isSameFile(source.toPath(), candidate.toPath()) &&
            Files.isSameFile(source.parentFile!!.toPath(), candidate.parentFile!!.toPath())) {
            "The migration target must be a distinct sibling of the original guest"
        }
        check(!Files.isSymbolicLink(work.toPath()) && (work.isDirectory || work.mkdirs())) { "Invalid transaction work directory" }
        val scratch = File(work, candidate.name)
        check(scratch.mkdir()) { "Guest transaction work directory already exists" }
        check(!Files.isSymbolicLink(runtimeParent.toPath()) && (runtimeParent.isDirectory || runtimeParent.mkdirs())) {
            "Invalid guest transaction runtime directory"
        }
        // PRoot rewrites long UNIX socket names through PROOT_TMP_DIR. Nesting
        // it under the full clone/transaction name breaks GPG-agent startup.
        val temporary = File(runtimeParent, UUID.randomUUID().toString().take(8))
        check(temporary.absolutePath.toByteArray(Charsets.UTF_8).size <= 70) { "Guest transaction temporary path is too long" }
        check(temporary.mkdir()) { "Cannot create private guest transaction runtime" }
        ProotLinkStorage.prepare(candidate)
        val state = File(candidate, "var/lib/omdroid").apply { check(isDirectory || mkdirs()) }
        check(state.canonicalFile.toPath().startsWith(candidate.canonicalFile.toPath())) { "Guest update state escapes the clone" }
        // JSON encoding without shell interpolation. Paths are only data in this marker.
        fun quoted(value: String) = "\"" + value.map { character ->
            when (character) {
                '\\' -> "\\\\"
                '"' -> "\\\""
                else -> if (character.code < 0x20) "\\u%04x".format(character.code) else character.toString()
            }
        }.joinToString("") + "\""
        File(state, "update-stage.json").writeText("{\"format\":1,\"cohort\":${quoted(manifest.cohort)}," +
            "\"source_root\":${quoted(source.absolutePath)},\"candidate_root\":${quoted(candidate.absolutePath)}}\n")
        val log = File(scratch, "transaction.log")
        val process = ProcessBuilder(command(candidate, inputs, manifest, temporary))
        process.environment().apply {
            clear()
            put("PATH", "/system/bin")
            put("HOME", scratch.absolutePath)
            put("TMPDIR", temporary.absolutePath)
            put("PROOT_TMP_DIR", temporary.absolutePath)
            put("PROOT_L2S_DIR", ProotLinkStorage.directory(candidate).path)
            put("PROOT_LOADER", File(nativeLibraryDir, "libproot-loader.so").absolutePath)
            put("LD_LIBRARY_PATH", nativeLibraryDir.absolutePath)
        }
        val child = process.redirectErrorStream(true).redirectOutput(log).start()
        this.process = child
        child.outputStream.close()
        onStage(GuestUpdateProgress.Stage.CHECKING_PACKAGES)
        val status = awaitTransaction(child, File(state, "updates/${manifest.cohort}/progress.properties"), onStage)
        check(status == 0) { "Guest package transaction failed ($status); details: ${log.name}" }
        val receipt = File(state, "updates/${manifest.cohort}/receipt.properties")
        check(Files.isRegularFile(receipt.toPath(), NOFOLLOW_LINKS)) { "Guest update did not produce a validation receipt" }
        val values = Properties().apply { receipt.inputStream().use { load(it) } }
        check(values.getProperty("format") == "1" && values.getProperty("cohort") == manifest.cohort &&
            values.getProperty("status") == "validated-unpublished") { "Guest update validation receipt does not match" }
        return log
    }

    internal fun awaitTransaction(child: Process, progressFile: File, onStage: (GuestUpdateProgress.Stage) -> Unit): Int {
        process = child
        var lastStage: GuestUpdateProgress.Stage? = null
        try {
            while (true) {
                val finished = child.waitFor(500, TimeUnit.MILLISECONDS)
                GuestUpdateProgress.readGuestStage(progressFile)?.let { stage ->
                    if (stage != lastStage) { onStage(stage); lastStage = stage }
                }
                if (finished) return child.exitValue()
            }
        } catch (error: InterruptedException) {
            try {
                stopTransaction(child)
            } finally {
                Thread.currentThread().interrupt()
            }
            throw error
        }
    }

    internal fun command(candidate: File, inputs: File, manifest: GuestUpdateBundle.Manifest, temporary: File): List<String> =
        listOf(File(nativeLibraryDir, "libproot.so").absolutePath, "--kill-on-exit", "--link2symlink", "-0",
            "-r", candidate.absolutePath, "-w", "/", "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "${temporary.absolutePath}:/tmp", "-b", "${temporary.absolutePath}:/dev/shm",
            "-b", "${inputs.absolutePath}:/run/omdroid-update", "/usr/bin/env", "-i", "HOME=/root", "USER=root",
            "LANG=C.UTF-8", "PATH=/usr/bin:/bin", "TMPDIR=/tmp", "OMDROID_GUEST_UPDATE=${manifest.cohort}",
            "/usr/bin/python3", "/run/omdroid-update/upgrade.py", "--inputs", "/run/omdroid-update", "--cohort", manifest.cohort)
}
