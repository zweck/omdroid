package com.phoshdroid.app.launch

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.util.Properties
import java.util.UUID

/** Copy and upgrade a guest before publishing its path; never modify the old root. */
class GuestRootUpdate(
    private val parent: File,
    private val baseName: String,
    private val availableBytes: () -> Long = { parent.usableSpace },
) {
    init {
        require(baseName.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid base guest name" }
    }

    private val stateFile = File(parent, ".$baseName-runtime.properties")
    private val resetFile = File(parent, ".$baseName-reset-requested")
    val resetPending: Boolean get() = Files.exists(resetFile.toPath(), NOFOLLOW_LINKS)
    private data class State(val phase: String, val previous: String, val candidate: String, val cohort: String)

    /** Services may use the pending root only after staging and validation finish. */
    fun activeName(): String {
        check(!resetPending) { "The desktop reset must finish before starting" }
        val state = readState() ?: return baseName
        return if (state.phase in setOf("pending", "confirmed")) state.candidate else state.previous
    }

    fun activeRoot(): File = checkedRoot(activeName())

    val pending: Boolean get() = readState()?.phase == "pending"

    fun rejected(cohort: String): Boolean = readState()?.let { it.phase == "failed" && it.cohort == cohort } ?: false

    /** Call before starting guest processes. Keep unsuccessful roots for recovery/inspection. */
    fun recover() {
        if (resetPending) { reset(); return }
        val state = readState() ?: return
        if (state.phase == "copying" || state.phase == "pending") {
            writeState(state.copy(phase = "failed"))
        }
    }

    /**
     * The callback performs a complete signed package transaction and verifies
     * the resulting dependency cohort. A failure cannot publish the new root.
     * The final directory name is chosen before copying: PRoot hard-link backing
     * symlinks contain host absolute paths, so this directory is never renamed.
     */
    fun prepare(cohort: String, onCopyStarted: () -> Unit = {}, upgradeAndValidate: (File) -> Unit): File {
        require(cohort.matches(Regex("[0-9a-f]{64}"))) { "Invalid guest cohort" }
        recover()
        val previous = activeName()
        val source = checkedRoot(previous)
        check(Files.isDirectory(source.toPath(), NOFOLLOW_LINKS)) { "Missing source guest" }
        check(availableBytes() >= Math.addExact(copySize(source.toPath()), 2L * 1024 * 1024 * 1024)) {
            "Insufficient space to stage the desktop update while preserving the current guest"
        }
        val candidate = "$baseName-runtime-${cohort.take(12)}-${UUID.randomUUID().toString().take(8)}"
        val target = checkedRoot(candidate)
        val state = State("copying", previous, candidate, cohort)
        check(!Files.exists(target.toPath(), NOFOLLOW_LINKS)) { "Guest staging path already exists" }
        writeState(state)
        try {
            onCopyStarted()
            cloneRoot(source, target)
            checkInterrupted()
            upgradeAndValidate(target)
            checkInterrupted()
            writeState(state.copy(phase = "pending"))
            return target
        } catch (error: Exception) {
            // An interrupted transaction must still leave durable failure state.
            // FileChannel.open/force otherwise throws ClosedByInterruptException.
            val interrupted = Thread.interrupted()
            try {
                writeState(state.copy(phase = "failed"))
            } catch (stateError: Exception) {
                error.addSuppressed(stateError)
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
            throw error
        }
    }

    /** Commit immediately after desktop readiness, before handing control to the user. */
    fun confirmBoot() {
        val state = readState() ?: return
        if (state.phase == "pending") writeState(state.copy(phase = "confirmed"))
    }

    /** Explicit factory reset only. Interrupted deletion resumes before any root is selected. */
    fun reset() {
        check(!Files.isSymbolicLink(resetFile.toPath())) { "Invalid reset request" }
        FileOutputStream(resetFile).use { it.write("reset\n".toByteArray()); it.fd.sync() }
        FileChannel.open(parent.toPath(), READ).use { it.force(true) }
        val names = checkNotNull(parent.list()) { "Cannot list installed guests" }
        for (name in names) {
            if (name != baseName && !name.matches(Regex(Regex.escape(baseName) + "-runtime-[0-9a-f]{12}-[0-9a-f]{8}"))) continue
            val root = checkedRoot(name).toPath()
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                private fun allowOwnerAccess(path: Path): Boolean {
                    val modes = Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).toMutableSet()
                    val changed = modes.addAll(setOf(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE))
                    if (changed) Files.setPosixFilePermissions(path, modes)
                    return changed
                }

                override fun preVisitDirectory(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkInterrupted()
                    // Package directories can be read-only. Never follow symlinks,
                    // including guest-absolute links and PRoot's .l2s backing links.
                    allowOwnerAccess(path)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(path: Path, error: IOException): FileVisitResult {
                    checkInterrupted()
                    // The walker opens directories before preVisitDirectory. A mode-000
                    // package directory therefore needs repair here, then one retry.
                    // If permissions already allow access, propagate the original failure.
                    if (error !is AccessDeniedException ||
                        !Files.isDirectory(path, NOFOLLOW_LINKS) || !allowOwnerAccess(path)) throw error
                    Files.walkFileTree(path, this)
                    return FileVisitResult.CONTINUE
                }
                override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkInterrupted()
                    Files.delete(path)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(path: Path, error: java.io.IOException?): FileVisitResult {
                    if (error != null) throw error
                    Files.delete(path)
                    return FileVisitResult.CONTINUE
                }
            })
        }
        Files.deleteIfExists(stateFile.toPath())
        Files.deleteIfExists(File(parent, ".$baseName-runtime.properties.new").toPath())
        Files.delete(resetFile.toPath())
        FileChannel.open(parent.toPath(), READ).use { it.force(true) }
    }

    private fun checkedRoot(name: String): File {
        check(name == baseName || name.matches(Regex(Regex.escape(baseName) + "-runtime-[0-9a-f]{12}-[0-9a-f]{8}"))) {
            "Invalid guest root selection"
        }
        check(Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS)) { "Invalid guest root parent" }
        val file = File(parent, name)
        check(!Files.isSymbolicLink(file.toPath())) { "Guest root is a symlink" }
        return file
    }

    private fun readState(): State? {
        if (!Files.exists(stateFile.toPath(), NOFOLLOW_LINKS)) return null
        check(!Files.isSymbolicLink(stateFile.toPath()) && stateFile.length() <= 4096) { "Invalid guest update state" }
        val p = Properties().apply { stateFile.inputStream().use { load(it) } }
        check(p.getProperty("format") == "1") { "Unsupported guest update state" }
        val state = State(p.getProperty("phase", ""), p.getProperty("previous", ""),
            p.getProperty("candidate", ""), p.getProperty("cohort", ""))
        check(state.phase in setOf("copying", "pending", "confirmed", "failed")) { "Invalid guest update phase" }
        checkedRoot(state.previous)
        checkedRoot(state.candidate)
        check(state.previous != state.candidate && state.cohort.matches(Regex("[0-9a-f]{64}"))) { "Invalid guest update state" }
        return state
    }

    private fun writeState(state: State) {
        val temporary = File(parent, ".$baseName-runtime.properties.new")
        check(!Files.isSymbolicLink(temporary.toPath())) { "Guest update state redirects outside its parent" }
        val text = "format=1\nphase=${state.phase}\nprevious=${state.previous}\ncandidate=${state.candidate}\ncohort=${state.cohort}\n"
        FileOutputStream(temporary).use { it.write(text.toByteArray()); it.fd.sync() }
        Files.move(temporary.toPath(), stateFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        FileChannel.open(parent.toPath(), READ).use { it.force(true) }
    }

    private fun cloneRoot(source: File, destination: File) {
        val from = source.toPath().toAbsolutePath().normalize()
        // Copied backing links need the same canonical host prefix PRoot uses.
        // The destination does not exist yet; canonicalize its existing parent.
        val to = File(destination.parentFile!!.canonicalFile, destination.name).toPath()
        // Runtime mounts and sockets are recreated by session setup. All home,
        // config, package metadata, user applications and durable .l2s data copy.
        fun copyDirectoryAttributes(path: Path, out: Path) {
            Files.setLastModifiedTime(out, Files.getLastModifiedTime(path, NOFOLLOW_LINKS))
            Files.setPosixFilePermissions(out, Files.getPosixFilePermissions(path, NOFOLLOW_LINKS))
        }
        Files.walkFileTree(from, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkInterrupted()
                val relative = from.relativize(path)
                val out = Files.createDirectory(to.resolve(relative))
                if (isRuntimeDirectory(from, path)) {
                    copyDirectoryAttributes(path, out)
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(path: Path, error: IOException): FileVisitResult {
                checkInterrupted()
                // walkFileTree opens a directory before preVisitDirectory. PRoot
                // bind placeholders can be mode 000, so handle that refusal here
                // without changing permissions in the installed source guest.
                if (error !is AccessDeniedException || !isRuntimeDirectory(from, path)) throw error
                val out = Files.createDirectory(to.resolve(from.relativize(path)))
                copyDirectoryAttributes(path, out)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkInterrupted()
                val out = to.resolve(from.relativize(path))
                when {
                    attrs.isSymbolicLink -> {
                        val link = Files.readSymbolicLink(path)
                        // Includes link2symlink backing chains and any host-absolute
                        // links into this root. Ordinary /usr/... guest links stay.
                        val rebased = rebaseLink(link, from, to)
                        Files.createSymbolicLink(out, rebased)
                    }
                    attrs.isRegularFile -> Files.copy(path, out, COPY_ATTRIBUTES, NOFOLLOW_LINKS)
                    else -> error("Unsupported persistent guest file: ${from.relativize(path)}")
                }
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(path: Path, error: java.io.IOException?): FileVisitResult {
                if (error != null) throw error
                checkInterrupted()
                val out = to.resolve(from.relativize(path))
                copyDirectoryAttributes(path, out)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun rebaseLink(link: Path, source: Path, target: Path): Path {
        if (!link.isAbsolute) return link
        val normalized = link.normalize()
        if (normalized.startsWith(source)) return target.resolve(source.relativize(normalized))
        // Android can spell the same app directory /data/data or /data/user/0.
        // Compare directory identity: Android bind-mount aliases need not have
        // equal real-path strings. Never follow the final backing-file link,
        // which would collapse PRoot's reference-count chain.
        var ancestor = normalized.parent
        while (ancestor != null) {
            val same = try { Files.isSameFile(ancestor, source) } catch (_: java.io.IOException) { false }
            if (same) return target.resolve(ancestor.relativize(normalized))
            ancestor = ancestor.parent
        }
        return link
    }

    private fun copySize(root: Path): Long {
        var bytes = 0L
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkInterrupted()
                return if (isRuntimeDirectory(root, path)) {
                    FileVisitResult.SKIP_SUBTREE
                } else FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(path: Path, error: IOException): FileVisitResult {
                checkInterrupted()
                if (error !is AccessDeniedException || !isRuntimeDirectory(root, path)) throw error
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkInterrupted()
                if (attrs.isRegularFile) bytes = Math.addExact(bytes, attrs.size())
                return FileVisitResult.CONTINUE
            }
        })
        return bytes
    }

    private fun isRuntimeDirectory(root: Path, path: Path): Boolean {
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) return false
        val relative = root.relativize(path).toString()
        if (relative in setOf("dev", "proc", "sys", "run", "tmp")) return true
        // PRoot creates mode-000 placeholders for these Android storage binds.
        // A readable directory with either name may contain real guest files;
        // preserve it normally, and never follow a symlink as a mount point.
        return relative in setOf("sdcard", "home/omarchy/Phone") &&
            Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).isEmpty()
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Desktop update cancelled")
    }
}
