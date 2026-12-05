package com.phoshdroid.app.launch

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.FileVisitResult
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import java.util.zip.GZIPInputStream

/** Verify migration code and package inputs before making them available to PRoot. */
class GuestUpdateBundle(private val parent: File) {
    data class Manifest(val cohort: String, val sha256: String, val bytes: Long, val expandedBytes: Long) {
        init {
            require(listOf(cohort, sha256).all { it.matches(Regex("[0-9a-f]{64}")) }) { "Invalid guest update identity" }
            require(bytes in 1..512L * 1024 * 1024 && expandedBytes in 1..1024L * 1024 * 1024) {
                "Invalid guest update payload size"
            }
        }
        companion object {
            fun read(input: InputStream): Manifest {
                val p = Properties().apply { load(input) }
                require(p.getProperty("format") == "1") { "Unsupported guest update bundle" }
                return Manifest(p.getProperty("cohort", ""), p.getProperty("sha256", ""),
                    p.getProperty("bytes", "0").toLong(), p.getProperty("expanded_bytes", "0").toLong())
            }
        }
    }

    /** A new immutable input directory per attempt also avoids reuse after an interrupted copy. */
    fun prepare(manifest: Manifest, open: () -> InputStream): File {
        check(!Files.isSymbolicLink(parent.toPath())) { "Invalid update input parent" }
        check(parent.isDirectory || parent.mkdirs()) { "Cannot create guest update directory" }
        check(parent.usableSpace >= manifest.bytes + manifest.expandedBytes + 64L * 1024 * 1024) {
            "Insufficient space for guest update inputs"
        }
        val stage = File(parent, "${manifest.cohort.take(12)}-${UUID.randomUUID()}")
        check(stage.mkdir()) { "Cannot stage guest update inputs" }
        val archive = File(stage, "bundle.bin")
        val inputs = File(stage, "inputs")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            open().use { input ->
                FileOutputStream(archive).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        check(size <= manifest.bytes) { "Guest update archive exceeds declared size" }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            check(size == manifest.bytes && digest.digest().joinToString("") { "%02x".format(it) } == manifest.sha256) {
                "Guest update archive checksum mismatch"
            }
            check(inputs.mkdir()) { "Cannot create verified input directory" }
            unpack(archive, inputs, manifest.expandedBytes)
            for (name in listOf("upgrade.py", "plan.py", "user_elf.py", "manifest.json", "guest-packages.lock.json", "graphics-key.asc")) {
                check(Files.isRegularFile(File(inputs, name).toPath(), NOFOLLOW_LINKS)) { "Incomplete guest update bundle" }
            }
            check(archive.delete()) { "Cannot remove staged archive" }
            return inputs
        } catch (error: Exception) {
            // These are only verified-input staging files, never a guest root.
            Files.walkFileTree(stage.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(path)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(path: Path, error: java.io.IOException?): FileVisitResult {
                    if (error != null) throw error
                    Files.delete(path)
                    return FileVisitResult.CONTINUE
                }
            })
            throw error
        }
    }

    private fun unpack(archive: File, destination: File, expandedBytes: Long) {
        val base = destination.toPath()
        var total = 0L
        var count = 0
        TarArchiveInputStream(GZIPInputStream(archive.inputStream().buffered())).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                check(++count <= 10_000) { "Too many guest update files" }
                val relative = File(entry.name).toPath()
                check(!relative.isAbsolute && relative.normalize() == relative && entry.name.isNotEmpty()) { "Invalid guest update path" }
                val out = base.resolve(relative).normalize()
                check(out.startsWith(base) && out != base) { "Guest update path escapes staging" }
                var ancestor = out.parent
                while (ancestor != base) {
                    check(!Files.isSymbolicLink(ancestor)) { "Guest update path traverses a symlink" }
                    ancestor = ancestor.parent
                }
                check(!Files.exists(out, NOFOLLOW_LINKS)) { "Duplicate guest update archive member" }
                when {
                    entry.isDirectory -> Files.createDirectories(out)
                    entry.isSymbolicLink -> {
                        val target = File(entry.linkName).toPath()
                        check(!target.isAbsolute && out.parent.resolve(target).normalize().startsWith(base)) { "Guest update symlink escapes staging" }
                        Files.createDirectories(out.parent)
                        Files.createSymbolicLink(out, target)
                    }
                    entry.isFile -> {
                        check(entry.size >= 0 && entry.size <= expandedBytes - total) { "Guest update exceeds declared expanded size" }
                        total += entry.size
                        Files.createDirectories(out.parent)
                        FileOutputStream(out.toFile()).use { output ->
                            check(tar.copyTo(output) == entry.size) { "Truncated guest update file" }
                        }
                    }
                    else -> error("Unsupported guest update archive entry")
                }
            }
        }
        check(total == expandedBytes) { "Guest update expanded size mismatch" }
    }

    companion object {
        const val MANIFEST_ASSET = "guest-update.properties"
        const val PAYLOAD_ASSET = "guest-update.bin"
    }
}
