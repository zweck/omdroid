package com.phoshdroid.app.extraction

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.github.luben.zstd.ZstdInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * Creates one symbolic link. `android.system.Os` exists only on Android, so the
 * syscall sits behind this seam: production runs [OsLinkCreator], the JVM tests
 * inject a fake that records the calls.
 */
internal fun interface LinkCreator {
    fun create(target: String, link: String)
}

/**
 * [Os.symlink] for the guest image's symlink members. Android's `ln` was only
 * ever a fork/exec of this syscall, and the two images carry 6,656 symlinks, so
 * one process per link was most of the first-launch extraction time.
 *
 * The syscall fails with [OsConstants.EEXIST] when the path is already there (a
 * re-run over a partially extracted tree), so the existing entry is removed
 * exactly then: `ln -sf` semantics without a delete for every entry.
 */
internal object OsLinkCreator : LinkCreator {
    override fun create(target: String, link: String) {
        try {
            Os.symlink(target, link)
        } catch (existing: ErrnoException) {
            if (existing.errno != OsConstants.EEXIST) throw existing
            File(link).delete()
            Os.symlink(target, link)
        }
    }
}

/** The shape of a tar member the extractor is about to materialise; see [MemberHooks]. */
internal enum class MemberKind { DIRECTORY, SYMLINK, HARD_LINK, FILE }

/**
 * The overlay applier's seam into the one extraction loop. A full image runs with
 * [NONE] and behaves exactly as before; `OverlayApplier` uses it to leave its own
 * metadata out of the tree, back up what a member replaces, clear a path whose
 * type changed and leave an identical file alone.
 */
internal interface MemberHooks {
    /** True consumes the member without writing anything. */
    fun skip(name: String): Boolean

    /**
     * Called just before [entry] is written at [file] (for a regular file, only
     * once the keep-existing rule has let it through). False consumes the member
     * without writing it.
     */
    fun beforeWrite(entry: TarArchiveEntry, file: File, kind: MemberKind): Boolean

    companion object {
        val NONE: MemberHooks =
            object : MemberHooks {
                override fun skip(name: String): Boolean = false

                override fun beforeWrite(entry: TarArchiveEntry, file: File, kind: MemberKind): Boolean = true
            }
    }
}

class AssetExtractor internal constructor(private val linkCreator: LinkCreator) {

    constructor() : this(OsLinkCreator)

    /** Members that could not be materialised: hard links without their target, links the kernel refused. */
    var skippedLinks: Int = 0
        private set

    /**
     * Extracts the archive into [targetDir], **over whatever is already there**:
     * image files are replaced, and a member the image does not carry is left
     * alone, so a tree the user has been working in survives an image update. A
     * half-written tree from an earlier failed run converges on the next run
     * (symlinks are re-created with `ln -sf` semantics, regular files rewritten).
     *
     * Returns the SHA-256 of the bytes read, i.e. of the asset file itself, so
     * the caller can record it without a second pass over the image.
     *
     * [keepExisting] decides per member whether an already-present file wins over
     * the image's copy (the guest launcher keeps the user's home); its bytes are
     * still read, so the digest is unaffected.
     */
    fun extract(
        input: InputStream,
        totalBytes: Long,
        targetDir: File,
        keepExisting: (member: String) -> Boolean = { false },
        onProgress: (percent: Int) -> Unit = {}
    ): String = extract(input, totalBytes, targetDir, keepExisting, onProgress, MemberHooks.NONE)

    /** [extract] with the overlay applier's [hooks] around every member. */
    internal fun extract(
        input: InputStream,
        totalBytes: Long,
        targetDir: File,
        keepExisting: (member: String) -> Boolean,
        onProgress: (percent: Int) -> Unit,
        hooks: MemberHooks,
    ): String {
        skippedLinks = 0
        targetDir.mkdirs()
        var bytesRead = 0L
        var lastPercent = -1

        // One digest, one copy buffer and one directory cache for the whole run:
        // the guest images hold ~67k regular files and ~6.6k symlinks, so a
        // fresh BufferedOutputStream plus a fresh copy buffer per file (what
        // InputStream.copyTo allocates) and a mkdirs for every entry are paid
        // tens of thousands of times.
        val digest = MessageDigest.getInstance("SHA-256")
        val copyBuffer = ByteArray(COPY_BUFFER_BYTES)
        val createdDirs = HashSet<String>()

        CountingInputStream(DigestInputStream(input, digest)) { count ->
            bytesRead = count
            val percent = if (totalBytes > 0) ((count * 100) / totalBytes).toInt().coerceAtMost(100) else 0
            if (percent != lastPercent) {
                lastPercent = percent
                onProgress(percent)
            }
        }.let { counting ->
            val buffered = BufferedInputStream(counting)
            TarArchiveInputStream(decompress(buffered)).use { tar ->
                var entry = tar.nextEntry
                while (entry != null) {
                    if (hooks.skip(entry.name)) {
                        // The reader skips the member's data on the next call.
                        entry = tar.nextEntry
                        continue
                    }
                    val outFile = File(targetDir, entry.name)
                    if (entry.isDirectory) {
                        if (hooks.beforeWrite(entry, outFile, MemberKind.DIRECTORY)) {
                            createdDirs.add(outFile.path)
                            outFile.mkdirs()
                        }
                    } else if (entry.isSymbolicLink) {
                        ensureParent(outFile, createdDirs)
                        if (hooks.beforeWrite(entry, outFile, MemberKind.SYMLINK)) {
                            try {
                                linkCreator.create(entry.linkName, outFile.absolutePath)
                            } catch (_: ErrnoException) {
                                // `ln -sf` ignored its exit status, so a link the
                                // kernel refuses leaves the member missing instead
                                // of failing the whole extraction; count it so the
                                // real-image test can see it.
                                skippedLinks++
                            }
                        }
                    } else if (entry.isLink) {
                        // Hard-link member into the archive (terminfo and zoneinfo
                        // aliases); the entry carries no data, so the member has to
                        // be materialised from its target. Android denies apps hard
                        // links inside app data, and the old `ln -f` failed without
                        // throwing, which silently left these members missing on
                        // device; copy the target instead (all copies together are
                        // only a few megabytes).
                        ensureParent(outFile, createdDirs)
                        if (hooks.beforeWrite(entry, outFile, MemberKind.HARD_LINK)) {
                            outFile.delete()
                            val target = File(targetDir, entry.linkName)
                            try {
                                if (target.isFile) {
                                    target.copyTo(outFile, overwrite = true)
                                    restoreExecutePermissions(outFile, Files.getPosixFilePermissions(target.toPath()))
                                } else {
                                    skippedLinks++
                                }
                            } catch (_: Exception) {
                                skippedLinks++
                            }
                        }
                    } else {
                        ensureParent(outFile, createdDirs)
                        if ((outFile.exists() && keepExisting(entry.name)) ||
                            !hooks.beforeWrite(entry, outFile, MemberKind.FILE)
                        ) {
                            // The user's file wins (or the overlay found the same
                            // bytes already there). Its archive member still has
                            // to be consumed so the next header lands right, and
                            // the bytes still pass through the digest.
                            var remaining = entry.size
                            while (remaining > 0) {
                                val read = tar.read(copyBuffer, 0, minOf(remaining, copyBuffer.size.toLong()).toInt())
                                if (read < 0) break
                                remaining -= read
                            }
                        } else {
                            FileOutputStream(outFile).use { out ->
                                var read = tar.read(copyBuffer)
                                while (read > 0) {
                                    out.write(copyBuffer, 0, read)
                                    read = tar.read(copyBuffer)
                                }
                            }
                            val mode = entry.mode
                            if (mode and 0b001_001_001 != 0) {
                                restoreExecutePermissions(outFile, EXECUTE_BITS.filterKeys { mode and it != 0 }.values.toSet())
                            }
                        }
                    }
                    entry = tar.nextEntry
                }
                // A decompressor stops where its last block ends, not
                // necessarily at the stream's end; drain the rest so the digest
                // covers every byte of the asset the caller will compare.
                val sink = ByteArray(COPY_BUFFER_BYTES)
                while (buffered.read(sink) >= 0) {
                    // discard
                }
            }
        }

        onProgress(100)
        return digest.digest().toHex()
    }

    /**
     * Creates [file]'s parent directory once per run instead of once per entry:
     * every member of the same directory shares the cache key.
     */
    private fun ensureParent(file: File, createdDirs: MutableSet<String>) {
        val parent = file.parentFile ?: return
        if (createdDirs.add(parent.toPath().normalize().toString())) {
            parent.mkdirs()
        }
    }

    /**
     * Keep the archive's execute bits for each permission class. Hyprland's
     * executable lookup checks OTHER_EXECUTE, so File.setExecutable(true)
     * leaves Xwayland undiscoverable in a freshly extracted image. Read/write
     * permissions and the private Android parent directories stay unchanged.
     */
    private fun restoreExecutePermissions(file: File, source: Set<PosixFilePermission>) {
        val permissions = Files.getPosixFilePermissions(file.toPath()).toMutableSet()
        permissions.removeAll(EXECUTE_PERMISSIONS)
        permissions.addAll(source.intersect(EXECUTE_PERMISSIONS))
        Files.setPosixFilePermissions(file.toPath(), permissions)
    }

    /**
     * Picks the decompressor from the stream's own magic bytes: gzip for
     * `bootstrap.bin` (and every `rootfs.bin` up to 0.0.17) and zstd for the
     * 0.0.18 guest image, so an updated APK still extracts an old asset and the
     * bootstrap keeps its format. Unknown bytes fail loudly instead of letting
     * the tar reader report a truncated archive.
     */
    internal fun decompress(input: BufferedInputStream): InputStream {
        input.mark(MAGIC_BYTES)
        val magic = ByteArray(MAGIC_BYTES)
        var read = 0
        while (read < magic.size) {
            val n = input.read(magic, read, magic.size - read)
            if (n < 0) break
            read += n
        }
        input.reset()
        return when {
            read >= 2 && magic[0] == GZIP_MAGIC_0 && magic[1] == GZIP_MAGIC_1 ->
                GZIPInputStream(input)
            read >= 4 && magic.copyOf(4).contentEquals(ZSTD_MAGIC) ->
                ZstdInputStream(input)
            else ->
                throw IOException(
                    "unknown image compression: " +
                        magic.take(read).joinToString(" ") { "%02x".format(it) }
                )
        }
    }

    private companion object {
        val EXECUTE_BITS = mapOf(
            0b001_000_000 to PosixFilePermission.OWNER_EXECUTE,
            0b000_001_000 to PosixFilePermission.GROUP_EXECUTE,
            0b000_000_001 to PosixFilePermission.OTHERS_EXECUTE,
        )
        val EXECUTE_PERMISSIONS = EXECUTE_BITS.values.toSet()
        const val MAGIC_BYTES = 4

        /** Large enough that a whole regular file usually lands in one write. */
        const val COPY_BUFFER_BYTES = 256 * 1024

        val GZIP_MAGIC_0: Byte = 0x1f
        val GZIP_MAGIC_1: Byte = 0x8b.toByte()
        val ZSTD_MAGIC = byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte())
    }
}

private class CountingInputStream(
    private val wrapped: InputStream,
    private val onBytesRead: (Long) -> Unit
) : InputStream() {

    private var totalRead = 0L

    override fun read(): Int {
        val b = wrapped.read()
        if (b >= 0) {
            totalRead++
            onBytesRead(totalRead)
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = wrapped.read(b, off, len)
        if (n > 0) {
            totalRead += n
            onBytesRead(totalRead)
        }
        return n
    }

    override fun close() = wrapped.close()
}
