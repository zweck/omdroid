package com.phoshdroid.app.launch

import android.annotation.SuppressLint
import android.content.res.AssetManager
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

/**
 * Keeps the guest's `/etc/phoshdroid/` identical to the scripts this APK was
 * built from.
 *
 * Before round 3 the rootfs was extracted once and never touched again, so a
 * fix in `rootfs/overlay/etc/phoshdroid/` reached an existing install only
 * after the user wiped 4 GB of app data — and one round was spent on a device
 * whose guest scripts predated the fix. Gradle copies the packager's overlay
 * files into the APK as `assets/guest-overlay/etc/phoshdroid/…`; this object
 * writes them into the extracted guest whenever the bytes differ.
 */
object GuestOverlay {
    /** Asset directory the Gradle task fills; the guest paths start after it. */
    const val ASSET_ROOT = "guest-overlay"
    const val MANIFEST_ASSET = "guest-overlay.manifest"
    const val STATE_FILE = ".guest-overlay-state"
    private const val STATE_HEADER = "omdroid-overlay-state-v1"

    data class Entry(val path: String, val size: Long, val sha256: String)

    private data class FileStamp(val size: Long, val mtimeSec: Long, val mtimeNano: Int)

    private data class RecordedEntry(
        val path: String,
        val size: Long,
        val mtimeSec: Long,
        val mtimeNano: Int,
        val sha256: String,
    )

    private fun isHexSha256(value: String): Boolean {
        if (value.length != 64) return false
        for (i in 0 until 64) {
            val c = value[i]
            if (c !in '0'..'9' && c !in 'a'..'f') return false
        }
        return true
    }

    fun readManifest(input: InputStream): List<Entry> = input.bufferedReader().use { reader ->
        require(reader.readLine() == "omdroid-overlay-v1") { "Unsupported guest overlay manifest" }
        val paths = mutableSetOf<String>()
        reader.lineSequence().map { line ->
            val fields = line.split('\t')
            require(fields.size == 3) { "Malformed guest overlay entry" }
            val (sha, size, path) = fields
            require(isHexSha256(sha) && validPath(path) && paths.add(path))
            Entry(path, size.toLong().also { require(it >= 0) }, sha)
        }.toList()
    }

    private fun validPath(path: String): Boolean =
        path.isNotEmpty() && !path.startsWith('/') && path.split('/').none { it == ".." || it == "." || it.isEmpty() }

    private fun digest(input: InputStream, buffer: ByteArray = ByteArray(65536)): String {
        val sha = MessageDigest.getInstance("SHA-256")
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            sha.update(buffer, 0, count)
        }
        val bytes = sha.digest()
        val hex = "0123456789abcdef"
        return CharArray(bytes.size * 2).also { chars ->
            bytes.forEachIndexed { index, byte ->
                val value = byte.toInt() and 0xff
                chars[index * 2] = hex[value ushr 4]
                chars[index * 2 + 1] = hex[value and 0x0f]
            }
        }.concatToString()
    }

    private fun digestFile(file: File, buffer: ByteArray): String =
        file.inputStream().use { digest(it, buffer) }

    private fun statRegularFile(file: File): FileStamp? =
        try {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attrs.isRegularFile) {
                null
            } else {
                val instant = attrs.lastModifiedTime().toInstant()
                FileStamp(attrs.size(), instant.epochSecond, instant.nano)
            }
        } catch (_: Exception) {
            null
        }

    private fun readState(stateFile: File): Map<String, RecordedEntry> {
        if (!stateFile.isFile) return emptyMap()
        return try {
            stateFile.bufferedReader().use { reader ->
                if (reader.readLine() != STATE_HEADER) return emptyMap()
                val entries = LinkedHashMap<String, RecordedEntry>()
                reader.lineSequence().forEach { line ->
                    if (line.isEmpty()) return@forEach
                    val fields = line.split('\t')
                    if (fields.size != 5) return emptyMap()
                    val (path, sizeText, secText, nanoText, sha) = fields
                    val size = sizeText.toLongOrNull() ?: return emptyMap()
                    val sec = secText.toLongOrNull() ?: return emptyMap()
                    val nano = nanoText.toIntOrNull() ?: return emptyMap()
                    if (!validPath(path) || size < 0 || !isHexSha256(sha)) return emptyMap()
                    entries[path] = RecordedEntry(path, size, sec, nano, sha)
                }
                entries
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun writeState(stateFile: File, entries: Collection<RecordedEntry>) {
        val parent = stateFile.parentFile ?: return
        parent.mkdirs()
        val temp = File(parent, "${stateFile.name}.new")
        try {
            temp.bufferedWriter().use { writer ->
                writer.appendLine(STATE_HEADER)
                for (entry in entries) {
                    writer.appendLine(
                        "${entry.path}\t${entry.size}\t${entry.mtimeSec}\t${entry.mtimeNano}\t${entry.sha256}",
                    )
                }
            }
            if (!temp.renameTo(stateFile)) {
                temp.delete()
            }
        } catch (_: Exception) {
            temp.delete()
        }
    }

    private const val EXECUTABLE = "rwxr-xr-x"

    /**
     * Writes every [files] entry (relative path to content) under [guestRoot]
     * when the file is missing or its bytes differ, and returns the paths it
     * changed. Nothing is ever deleted; identical bytes are not rewritten,
     * so mtime carries the provenance of the last content change. Missing
     * script execute permissions are repaired even when the bytes match.
     *
     * Every written `.sh` and `.py`, and `start.sh` whatever its suffix, is
     * made owner rwx / group and other r-x — the packager's modes, which matter
     * because the guest runs these as uid 1000 out of a rootfs that proot
     * presents read-only except for this tree's permissions.
     */
    fun sync(
        files: Map<String, ByteArray>,
        guestRoot: File,
    ): List<String> = sync(
        files.filterKeys(::validPath).map { (path, bytes) -> Entry(path, bytes.size.toLong(), digest(bytes.inputStream())) },
        guestRoot,
    ) { files.getValue(it).inputStream() }

    /**
     * Verify every installed file, skipping content hashing when size, mtime and
     * manifest digest match the last verified state, and opening APK assets only
     * for repairs or updates.
     */
    fun sync(entries: List<Entry>, guestRoot: File, openAsset: (String) -> InputStream): List<String> =
        sync(entries, guestRoot, openAsset, ::digestFile)

    internal fun sync(
        entries: List<Entry>,
        guestRoot: File,
        openAsset: (String) -> InputStream,
        hashFile: (File, ByteArray) -> String,
    ): List<String> {
        if (entries.isEmpty()) return emptyList()
        val changed = mutableListOf<String>()
        val root = guestRoot.canonicalFile.toPath()
        val stateFile = File(guestRoot, STATE_FILE)
        val previousState = readState(stateFile)
        val nextState = LinkedHashMap<String, RecordedEntry>(entries.size)
        val verifiedParents = HashSet<File>()
        val buffer = ByteArray(65536)
        for ((path, size, sha) in entries) {
            require(validPath(path))
            val target = File(guestRoot, path)
            val parent = target.parentFile
            if (parent != null && parent !in verifiedParents) {
                require(parent.canonicalFile.toPath().startsWith(root)) { "Guest overlay path leaves root: $path" }
                verifiedParents.add(parent)
            }
            // NOFOLLOW_LINKS ensures a symlink at target cannot bypass the root check
            // or spoof size+mtime; a regular file under a verified parent stays inside root.
            val stamp = statRegularFile(target)
            if (stamp == null) {
                require(target.canonicalFile.toPath().startsWith(root)) { "Guest overlay path leaves root: $path" }
            }
            // A mode-only change does not invalidate the size/mtime cache.
            // Preserve executable repair even when content hashing is skipped.
            if (stamp != null && isExecutable(path) && !target.canExecute()) {
                setExecutable(target)
                check(target.canExecute()) { "Cannot make guest overlay executable: $path" }
                changed.add(path)
            }
            val recorded = previousState[path]
            if (stamp != null && stamp.size == size) {
                if (recorded != null &&
                    recorded.sha256 == sha &&
                    recorded.size == size &&
                    recorded.mtimeSec == stamp.mtimeSec &&
                    recorded.mtimeNano == stamp.mtimeNano
                ) {
                    nextState[path] = recorded
                    continue
                }
                if (hashFile(target, buffer) == sha) {
                    nextState[path] = RecordedEntry(path, stamp.size, stamp.mtimeSec, stamp.mtimeNano, sha)
                    continue
                }
            }

            parent?.mkdirs()
            // Write beside the target and rename: a session that starts while
            // this runs must never see a half-written script.
            val temp = File(parent, "${target.name}.new")
            try {
                openAsset(path).use { input -> temp.outputStream().use { input.copyTo(it) } }
                check(temp.length() == size && digestFile(temp, buffer) == sha) {
                    "Guest overlay asset checksum mismatch: $path"
                }
                if (isExecutable(path)) setExecutable(temp)
                check(temp.renameTo(target)) { "Cannot replace guest overlay file: $path" }
            } finally {
                temp.delete()
            }
            statRegularFile(target)?.let { written ->
                nextState[path] = RecordedEntry(path, written.size, written.mtimeSec, written.mtimeNano, sha)
            }
            if (path !in changed) changed.add(path)
        }
        if (nextState != previousState) {
            writeState(stateFile, nextState.values)
        }
        return changed
    }

    private fun isExecutable(path: String): Boolean =
        path.endsWith(".sh") ||
            path.endsWith(".py") ||
            path.substringAfterLast('/') == "start.sh" ||
            path == "etc/phoshdroid/ai/bin/vulkan_tf" ||
            path == "etc/phoshdroid/bin/omdroid-ime-type" ||
            path == "etc/phoshdroid/ai/bin/llama-server"

    // The guest reads these as uid 1000 through proot, so group and other must
    // be able to read them; this branch only runs where the POSIX view is
    // unavailable, which Android 12+ is not.
    @SuppressLint("SetWorldReadable")
    private fun setExecutable(file: File) {
        try {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(EXECUTABLE))
        } catch (_: Exception) {
            // No POSIX view: the File API is the best that can be done.
            file.setReadable(true, false)
            file.setWritable(true, true)
            file.setExecutable(true, false)
        }
    }
}

/**
 * The Android edge: reads the overlay tree the Gradle `syncGuestOverlay` task
 * puts in the APK's assets. Kept out of [GuestOverlay] so the write logic
 * stays testable without Android classes.
 */
class GuestOverlayAssets(
    private val assets: AssetManager,
) {
    fun manifest(): List<GuestOverlay.Entry> = assets.open(GuestOverlay.MANIFEST_ASSET).use(GuestOverlay::readManifest)

    fun open(path: String): InputStream = assets.open("${GuestOverlay.ASSET_ROOT}/$path")
}
