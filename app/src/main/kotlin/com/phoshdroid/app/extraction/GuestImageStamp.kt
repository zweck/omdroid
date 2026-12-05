package com.phoshdroid.app.extraction

import com.phoshdroid.app.storage.GuestTree
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * What `.extraction_complete` records: the guest image that produced the tree.
 *
 * One `key=value` per line, written after a successful extraction and read
 * before the next one. An empty marker (every install up to the release that
 * introduced this file) carries no `versionCode` and no `asset`, so it parses as
 * "unknown image". Production treats that tree as installed and routes updates
 * through staged migration; an older build reading a newer marker simply
 * ignores the keys it does not know.
 *
 * [base] and [overlays] are the overlay chain (docs/omarchy/image-updates-formats.md,
 * section 3): the digest of the base asset the tree was extracted from, and the
 * versionCodes of the delta overlays applied on top of it, ascending. A marker
 * written before the chain existed has neither and parses as `base=null`,
 * `overlays=[]`. A stamp outside the chain (the Termux prefix) writes neither key,
 * so its marker stays byte-for-byte what it was.
 */
data class GuestImageStamp(
    val versionCode: Long,
    val asset: String,
    val sha256: String?,
    val base: String? = null,
    val overlays: List<Long> = emptyList(),
) {

    fun encode(): String = buildString {
        append(VERSION_CODE).append('=').append(versionCode).append('\n')
        append(ASSET).append('=').append(asset).append('\n')
        if (sha256 != null) append(SHA256).append('=').append(sha256).append('\n')
        if (base != null) append(BASE).append('=').append(base).append('\n')
        // A chain stamp always names its overlays, even none (`overlays=`).
        if (base != null || overlays.isNotEmpty()) {
            append(OVERLAYS).append('=').append(overlays.distinct().sorted().joinToString(",")).append('\n')
        }
    }

    /** Replaces [file] in one step, so a kill mid-write cannot leave half a stamp. */
    fun write(file: File) {
        val tmp = File(file.parentFile ?: File("."), file.name + ".tmp")
        tmp.writeText(encode())
        try {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            // A filesystem without atomic rename (fine for app-private storage,
            // but cheap to keep working): fall back to the plain replace.
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        /** File name inside the extracted tree; unchanged since the first release. */
        const val FILE_NAME = ".extraction_complete"

        private const val VERSION_CODE = "versionCode"
        private const val ASSET = "asset"
        private const val SHA256 = "sha256"
        private const val BASE = "base"
        private const val OVERLAYS = "overlays"

        /** The stamp a tree holds, or null when the marker is absent or names no image. */
        fun read(file: File): GuestImageStamp? =
            if (file.isFile) parse(file.readText()) else null

        /**
         * Tolerant parser: unknown keys, blank lines and trailing whitespace are
         * ignored. A missing `base`/`overlays` key reads as `null`/empty, and an
         * `overlays` entry that is not a number is dropped (that overlay is then
         * simply applied again, which is safe: applying one is idempotent).
         */
        fun parse(text: String): GuestImageStamp? {
            val values = HashMap<String, String>()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                val separator = line.indexOf('=')
                if (separator <= 0) continue
                values[line.substring(0, separator).trim()] = line.substring(separator + 1).trim()
            }
            val versionCode = values[VERSION_CODE]?.toLongOrNull() ?: return null
            val asset = values[ASSET]?.takeIf { it.isNotEmpty() } ?: return null
            val sha256 = values[SHA256]?.lowercase()?.takeIf { it.isNotEmpty() }
            val base = values[BASE]?.lowercase()?.takeIf { it.isNotEmpty() }
            val overlays =
                values[OVERLAYS]
                    ?.split(',')
                    ?.mapNotNull { it.trim().toLongOrNull() }
                    ?.distinct()
                    ?.sorted()
                    .orEmpty()
            return GuestImageStamp(versionCode, asset, sha256, base, overlays)
        }
    }
}

/** The image the running APK ships: `BuildConfig.GUEST_IMAGE_ASSET` and `BuildConfig.VERSION_CODE`. */
data class GuestImage(val asset: String, val versionCode: Long)

/** What [GuestImageInstaller.ensure] did. */
sealed interface GuestImageOutcome {
    /** The asset was extracted over the tree; [sha256] is the digest it recorded. */
    data class Extracted(val sha256: String) : GuestImageOutcome

    /** The tree already holds this image (no extraction, and no hashing unless the version moved). */
    data object Skipped : GuestImageOutcome

    /** The image would have been extracted but the free-space precheck failed; the tree is untouched. */
    data object NoSpace : GuestImageOutcome

    /** Extraction threw. The marker was removed first, so the next launch retries. */
    data class Failed(val cause: Exception) : GuestImageOutcome
}

/**
 * The one extract-or-skip rule for a guest tree.
 *
 * Both launchers use [GuestImageInstaller.installFresh], which rejects every
 * installed marker before this rule can replace an image. The lower-level
 * [GuestImageInstaller.ensure] operation has the following decision table:
 *
 * | marker state | action |
 * | --- | --- |
 * | absent, or too old to name an image | extract |
 * | names a different asset (flavour change) | extract |
 * | same asset, same versionCode | skip, without opening the asset |
 * | same asset, other versionCode | hash the asset once; equal sha256 skips and rewrites the
 *   versionCode, anything else (including a marker with no sha256) extracts |
 *
 * Extraction goes over the existing tree: the image replaces its own files,
 * everything the image does not carry survives, and with [keepExisting] the
 * guest home keeps the user's copy of a file the image also carries. A failed
 * extraction leaves no marker, because the old one is deleted before the first
 * byte is read.
 */
object GuestImageInstaller {

    /**
     * Stamp a first extraction or its interrupted retry. Installed roots must
     * use the signed staged migration, never an in-place image replacement.
     * Callers serialize this with other guest writers and migrations.
     */
    fun installFresh(
        targetDir: File,
        image: GuestImage,
        openAsset: () -> InputStream,
        extractor: AssetExtractor = AssetExtractor(),
    ): Boolean {
        check(!File(targetDir, GuestImageStamp.FILE_NAME).exists()) {
            "An installed runtime must use staged migration"
        }
        return when (val result = ensure(targetDir, image, openAsset, extractor = extractor)) {
            is GuestImageOutcome.Extracted -> true
            is GuestImageOutcome.Failed -> throw result.cause
            else -> error("Unexpected initial image outcome: $result")
        }
    }

    fun ensure(
        targetDir: File,
        image: GuestImage,
        openAsset: () -> InputStream,
        requiredBytes: Long = 0L,
        availableBytes: Long = Long.MAX_VALUE,
        extractor: AssetExtractor = AssetExtractor(),
        keepExisting: (String) -> Boolean = { false },
        onWillExtract: () -> Unit = {},
        onProgress: (percent: Int) -> Unit = {},
    ): GuestImageOutcome {
        val marker = File(targetDir, GuestImageStamp.FILE_NAME)
        val stamp = GuestImageStamp.read(marker)

        // The common case: the marker names this APK and this version, so a
        // launch never pays for a 194 MiB hash.
        if (stamp != null && stamp.asset == image.asset && stamp.versionCode == image.versionCode) {
            return GuestImageOutcome.Skipped
        }

        // The APK moved on. If the asset did not change, the tree is still
        // right: hash the asset once, keep the tree, and refresh the marker's
        // versionCode so the next launch takes the cheap path. A marker with no
        // sha256 (the first release that carries a stamp) cannot prove a match.
        if (stamp != null && stamp.asset == image.asset) {
            val assetSha = sha256(openAsset)
            if (stamp.sha256 != null && stamp.sha256 == assetSha) {
                // Same bytes: keep whatever chain the tree records, only the version moves.
                stamp.copy(versionCode = image.versionCode, sha256 = assetSha).write(marker)
                return GuestImageOutcome.Skipped
            }
        }

        onWillExtract()
        if (availableBytes < requiredBytes) return GuestImageOutcome.NoSpace
        // From here the tree is being replaced: no marker until the new image
        // has been written, so a failure or a kill makes the next launch retry.
        marker.delete()
        return try {
            val sha = openAsset().use { input ->
                extractor.extract(input, -1, targetDir, keepExisting, onProgress)
            }
            GuestImageStamp(image.versionCode, image.asset, sha).write(marker)
            GuestImageOutcome.Extracted(sha)
        } catch (e: Exception) {
            GuestImageOutcome.Failed(e)
        }
    }

    /**
     * The extract rule for a guest tree: an existing file under the guest home is
     * the user's, so a re-extraction adds the image's new default files but never
     * replaces one that is already there (configs, chats, models). Every system
     * path is still replaced.
     */
    fun keepGuestHome(member: String): Boolean {
        val path = member.removePrefix("./").trimStart('/')
        return path.length > GUEST_HOME.length && path.startsWith("$GUEST_HOME/")
    }

    /** `GuestTree.DEFAULT_HOME` without the leading slash: `home/omarchy`. */
    private val GUEST_HOME: String = GuestTree.DEFAULT_HOME.trim('/')

    /** The digest of the whole asset, read once; the extraction path gets the same value for free. */
    internal fun sha256(openAsset: () -> InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        openAsset().use { input ->
            val buffer = ByteArray(HASH_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private const val HASH_BUFFER_BYTES = 256 * 1024
}

/** Lowercase hex, the form the marker stores and compares. */
internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
