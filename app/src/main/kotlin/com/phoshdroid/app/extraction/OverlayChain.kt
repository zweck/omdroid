package com.phoshdroid.app.extraction

import java.io.File
import java.io.InputStream

/**
 * One delta overlay the APK ships: the asset `rootfs-<versionCode>.tar.zst`
 * (docs/omarchy/image-updates-formats.md, section 2).
 */
data class GuestImageOverlay(val versionCode: Long, val asset: String) {
    companion object {
        private val NAME = Regex("""-(\d+)\.tar\.zst$""")

        /**
         * `BuildConfig.GUEST_IMAGE_OVERLAYS`: asset names, comma-separated, empty
         * for none. A name that carries no versionCode is dropped; the result is
         * ascending by versionCode whatever the input order.
         */
        fun parseList(names: String): List<GuestImageOverlay> =
            names
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapNotNull { name ->
                    NAME.find(name)?.groupValues?.get(1)?.toLongOrNull()?.let { GuestImageOverlay(it, name) }
                }
                .distinctBy { it.versionCode }
                .sortedBy { it.versionCode }
    }
}

/** What [ensureChain] did. */
sealed interface GuestImageChainOutcome {
    /** An installed tree is not the shipped base. It must use staged migration. */
    data object RequiresMigration : GuestImageChainOutcome

    /**
     * The tree holds the shipped base and every shipped overlay. [extractedSha] is
     * the base's digest when this call did the full extract (null when the tree was
     * already on the base); [applied] lists the overlays this call applied, ascending.
     */
    data class Ready(val extractedSha: String?, val applied: List<Long>) : GuestImageChainOutcome

    /**
     * Not enough free space for the full extract ([overlay] null) or for that
     * overlay. Nothing of that step was written; earlier steps keep their stamp.
     */
    data class NoSpace(val requiredBytes: Long, val availableBytes: Long, val overlay: Long?) : GuestImageChainOutcome

    /**
     * The full extract ([overlay] null; no marker is left) or that overlay failed
     * (it stays out of `overlays=`). Either way the next launch retries it.
     */
    data class Failed(val cause: Throwable, val overlay: Long?) : GuestImageChainOutcome
}

/**
 * The decision behind [ensureChain], pure so the table is testable without a tree:
 *
 * | stamp | plan |
 * | --- | --- |
 * | none, another asset, or a base other than the shipped one | [Plan.FullExtract] |
 * | on the shipped base (`base=`, or a pre-chain `sha256=` that matches it) | [Plan.OnBase] with the overlays it has not applied |
 *
 * Proving "the shipped base" costs one hash of the asset, paid only when the stamp
 * was written under another versionCode. A stamp written under this versionCode was
 * proved when it was written, which is the rule [GuestImageInstaller.ensure]'s fast
 * path already relies on (same versionCode and asset name, same bytes).
 */
internal object OverlayChain {

    sealed interface Plan {
        data object FullExtract : Plan

        /** [stamp] is what the marker must hold now (rewritten when it differs); [pending] is ascending. */
        data class OnBase(val stamp: GuestImageStamp, val pending: List<GuestImageOverlay>) : Plan
    }

    fun plan(
        stamp: GuestImageStamp?,
        image: GuestImage,
        overlays: List<GuestImageOverlay>,
        shippedSha: () -> String,
    ): Plan {
        if (stamp == null || stamp.asset != image.asset) return Plan.FullExtract
        // A chain stamp names its base. A stamp from before the chain (0.0.35) has
        // only sha256, the digest of the same base asset: a match adopts it, so the
        // tree takes the overlays instead of a full re-extract.
        val recorded = stamp.base ?: stamp.sha256 ?: return Plan.FullExtract
        val base =
            if (stamp.versionCode == image.versionCode) {
                recorded
            } else {
                shippedSha().takeIf { it == recorded } ?: return Plan.FullExtract
            }
        val onBase = GuestImageStamp(image.versionCode, image.asset, base, base = base, overlays = stamp.overlays)
        return Plan.OnBase(onBase, overlays.filter { it.versionCode !in stamp.overlays }.sortedBy { it.versionCode })
    }
}

/**
 * The guest tree's install rule with the overlay chain (image-updates-formats.md,
 * sections 3 and 4): the base asset once, then every shipped overlay the stamp does
 * not list yet, ascending, stamping after each one.
 *
 * | tree state | action |
 * | --- | --- |
 * | no marker, first extraction allowed | extract (gated on [requiredBytes]), stamp `base=<sha>` and `overlays=`, then every overlay |
 * | existing marker does not prove the shipped base | require staged migration; never extract over it |
 * | on the shipped base, overlays missing | apply those, ascending |
 * | on the shipped base, all applied | nothing; no asset read when this versionCode wrote the stamp |
 *
 * An overlay that fails or lacks space stops the chain: it and every later one stay
 * out of the stamp, so the next launch retries from there. Each overlay needs its own
 * uncompressed size plus 20%, checked against a fresh [availableBytes]. The stamp's
 * `versionCode` records the APK that last proved the tree (as the existing fast
 * path already does), so the next launch of the same APK reads no asset.
 */
fun GuestImageInstaller.ensureChain(
    targetDir: File,
    image: GuestImage,
    openAsset: () -> InputStream,
    overlays: List<GuestImageOverlay>,
    openOverlay: (GuestImageOverlay) -> InputStream,
    requiredBytes: Long = 0L,
    availableBytes: () -> Long = { Long.MAX_VALUE },
    extractor: AssetExtractor = AssetExtractor(),
    keepExisting: (String) -> Boolean = { false },
    onWillExtract: () -> Unit = {},
    onWillApply: (GuestImageOverlay) -> Unit = {},
    onProgress: (percent: Int) -> Unit = {},
    log: (String) -> Unit = {},
    allowFreshExtraction: Boolean = true,
    applyOverlay: (overlay: GuestImageOverlay, availableBytes: Long) -> OverlayApplier.Outcome = { overlay, available ->
        OverlayApplier(extractor)
            .apply({ openOverlay(overlay) }, targetDir, overlay.versionCode, keepExisting, available, onProgress, log)
    },
): GuestImageChainOutcome {
    val marker = File(targetDir, GuestImageStamp.FILE_NAME)
    val shipped = overlays.distinctBy { it.versionCode }.sortedBy { it.versionCode }
    val plan =
        try {
            val stamp = GuestImageStamp.read(marker)
            OverlayChain.plan(stamp, image, shipped) { sha256(openAsset) }.also { plan ->
                // A version bump or an adopted pre-chain stamp: record it before any overlay.
                if (plan is OverlayChain.Plan.OnBase && plan.stamp != stamp) plan.stamp.write(marker)
            }
        } catch (e: Exception) {
            return GuestImageChainOutcome.Failed(e, overlay = null)
        }

    var current: GuestImageStamp
    var extractedSha: String? = null
    when (plan) {
        is OverlayChain.Plan.OnBase -> current = plan.stamp
        OverlayChain.Plan.FullExtract -> {
            // Even an empty/legacy marker identifies an installed guest. A new
            // APK or unknown base must never erase its package and user changes.
            if (java.nio.file.Files.exists(marker.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                !allowFreshExtraction) return GuestImageChainOutcome.RequiresMigration
            onWillExtract()
            val available = availableBytes()
            if (available < requiredBytes) {
                return GuestImageChainOutcome.NoSpace(requiredBytes, available, overlay = null)
            }
            // From here the tree is being replaced: no marker until the base is down,
            // so a failure or a kill makes the next launch extract again.
            marker.delete()
            val sha =
                try {
                    openAsset().use { input -> extractor.extract(input, -1, targetDir, keepExisting, onProgress) }
                } catch (e: Exception) {
                    return GuestImageChainOutcome.Failed(e, overlay = null)
                }
            current = GuestImageStamp(image.versionCode, image.asset, sha, base = sha, overlays = emptyList())
            try {
                current.write(marker)
            } catch (e: Exception) {
                return GuestImageChainOutcome.Failed(e, overlay = null)
            }
            extractedSha = sha
            log("base extracted sha=$sha")
        }
    }

    val applied = ArrayList<Long>()
    for (overlay in shipped) {
        if (overlay.versionCode in current.overlays) continue
        onWillApply(overlay)
        when (val outcome = applyOverlay(overlay, availableBytes())) {
            OverlayApplier.Outcome.Applied -> {
                current = current.copy(overlays = (current.overlays + overlay.versionCode).distinct().sorted())
                try {
                    current.write(marker)
                } catch (e: Exception) {
                    return GuestImageChainOutcome.Failed(e, overlay.versionCode)
                }
                applied += overlay.versionCode
                log("overlay ${overlay.versionCode} applied")
            }
            is OverlayApplier.Outcome.NoSpace ->
                return GuestImageChainOutcome.NoSpace(outcome.requiredBytes, outcome.availableBytes, overlay.versionCode)
            is OverlayApplier.Outcome.Failed ->
                return GuestImageChainOutcome.Failed(outcome.cause, overlay.versionCode)
        }
    }
    return GuestImageChainOutcome.Ready(extractedSha, applied)
}
