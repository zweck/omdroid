package com.phoshdroid.app.launch

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Properties

/** Versioned host binaries live beside the Termux prefix, never over its nested guest roots. */
class HostRuntimeUpdate(private val parent: File) {
    data class Manifest(val sha256: String, val bytes: Long, val expandedBytes: Long) {
        init {
            require(sha256.matches(Regex("[0-9a-f]{64}"))) { "Invalid host runtime checksum" }
            require(bytes in 1..MAX_ARCHIVE_BYTES && expandedBytes in 1..MAX_EXPANDED_BYTES) {
                "Invalid host runtime size"
            }
        }

        companion object {
            fun read(input: InputStream): Manifest {
                val values = Properties().apply { load(input) }
                require(values.getProperty("format") == "1") { "Unsupported host runtime payload" }
                return Manifest(values.getProperty("sha256", ""), values.getProperty("bytes", "0").toLong(),
                    values.getProperty("expanded_bytes", "0").toLong())
            }
        }
    }

    /** Called before the service starts; only a verified, completely extracted tree is published. */
    fun prepare(manifest: Manifest, openPayload: () -> InputStream, extract: (InputStream, File) -> Boolean): File {
        check(!Files.isSymbolicLink(parent.toPath())) { "Host runtime parent is a symlink" }
        check(parent.isDirectory || parent.mkdirs()) { "Cannot create host runtime directory" }
        val live = File(parent, manifest.sha256)
        if (ready(live, manifest)) return live
        check(!Files.exists(live.toPath(), NOFOLLOW_LINKS)) { "Existing host runtime is incomplete" }
        val stage = File(parent, ".stage-${manifest.sha256}")
        val archive = File(parent, ".download-${manifest.sha256}")
        remove(stage)
        remove(archive)
        check(parent.usableSpace >= manifest.bytes + manifest.expandedBytes + 64 * 1024 * 1024) {
            "Insufficient space for the host runtime update"
        }
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            openPayload().use { input ->
                FileOutputStream(archive).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        check(total <= manifest.bytes) { "Host runtime archive exceeds declared size" }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            check(total == manifest.bytes && digest.digest().joinToString("") { "%02x".format(it) } == manifest.sha256) {
                "Host runtime checksum mismatch"
            }
            check(stage.mkdir()) { "Cannot stage host runtime" }
            archive.inputStream().use { check(extract(it, stage)) { "Host runtime extraction failed" } }
            check(REQUIRED.all { File(stage, it).isFile }) { "Incomplete host audio runtime" }
            FileOutputStream(File(stage, ID_FILE)).use {
                it.write((manifest.sha256 + "\n").toByteArray())
                it.fd.sync()
            }
            check(stage.renameTo(live)) { "Cannot publish host runtime" }
            return live
        } finally {
            remove(stage)
            remove(archive)
        }
    }

    fun installed(manifest: Manifest): File {
        check(!Files.isSymbolicLink(parent.toPath())) { "Host runtime parent is a symlink" }
        return File(parent, manifest.sha256).also { check(ready(it, manifest)) { "Host runtime is not prepared" } }
    }

    private fun ready(directory: File, manifest: Manifest): Boolean =
        !Files.isSymbolicLink(directory.toPath()) && REQUIRED.all { File(directory, it).isFile } &&
            File(directory, ID_FILE).takeIf { it.isFile }?.readText()?.trim() == manifest.sha256

    private fun remove(file: File) {
        if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return
        Files.walkFileTree(file.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(path: Path, attributes: BasicFileAttributes): FileVisitResult {
                Files.delete(path)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(path: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.delete(path)
                return FileVisitResult.CONTINUE
            }
        })
    }

    companion object {
        const val MANIFEST_ASSET = "host-prefix.properties"
        private const val ID_FILE = ".omdroid-host-runtime-id"
        private const val MAX_ARCHIVE_BYTES = 512L * 1024 * 1024
        private const val MAX_EXPANDED_BYTES = 2L * 1024 * 1024 * 1024
        private val REQUIRED = listOf("bin/pulseaudio", "lib/pulseaudio/modules/module-aaudio-sink.so")
    }
}
