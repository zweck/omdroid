package com.phoshdroid.app.launch

import android.content.Context
import android.os.StatFs
import android.provider.Settings
import com.phoshdroid.app.BuildConfig
import com.phoshdroid.app.extraction.GuestImage
import com.phoshdroid.app.extraction.GuestImageInstaller
import com.phoshdroid.app.extraction.GuestImageChainOutcome
import com.phoshdroid.app.extraction.GuestImageOverlay
import com.phoshdroid.app.extraction.GuestImageStamp
import com.phoshdroid.app.extraction.ensureChain
import com.phoshdroid.app.proot.ProotService
import java.io.File
import java.security.MessageDigest

/** One root selection and recovery decision for every entry point in this process. */
object GuestRuntimeAccess {
    val progress = GuestUpdateProgress()
    private data class Selection(
        val roots: GuestRootUpdate,
        val requirement: GuestRuntimeCompatibility.Requirement,
        val bundle: GuestUpdateBundle.Manifest,
        val bootGate: GuestMigrationBootGate,
        val installationId: String,
    )

    private var selection: Selection? = null
    private val accessGate = GuestRootAccessGate()
    @Volatile private var retryRequested = false
    @Volatile private var migrationThread: Thread? = null
    private val imageOverlays = GuestImageOverlay.parseList(BuildConfig.GUEST_IMAGE_OVERLAYS)

    private fun imageOverlaysReady(root: File): Boolean = imageOverlays.isEmpty() || runCatching {
        val applied = GuestImageStamp.read(File(root, GuestImageStamp.FILE_NAME))?.overlays.orEmpty()
        imageOverlays.all { it.versionCode in applied }
    }.getOrDefault(false)

    /** Providers may initialize before Application.onCreate; do not rely on activity setup. */
    @Synchronized
    private fun state(context: Context): Selection {
        selection?.let { return it }
        val app = context.applicationContext
        val parent = File(app.filesDir, "usr/var/lib/proot-distro/installed-rootfs")
        check(parent.isDirectory || parent.mkdirs()) { "Cannot create guest root parent" }
        val roots = GuestRootUpdate(parent, ProotService.DISTRO_NAME)
        // A reset can require deleting gigabytes. The launcher resumes that on
        // its worker; provider initialization must never do it on the main thread.
        if (!roots.resetPending) roots.recover()
        val requirement = app.assets.open(GuestRuntimeCompatibility.MANIFEST_ASSET)
            .use(GuestRuntimeCompatibility.Requirement::read)
        checkNotNull(requirement.targetId) { "Missing required package target" }
        val bundle = app.assets.open("guest-update.properties").use(GuestUpdateBundle.Manifest::read)
        @Suppress("DEPRECATION")
        val updated = app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
        val installation = app.applicationInfo.sourceDir + "\n" + updated
        val identity = MessageDigest.getInstance("SHA-256").digest(installation.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return Selection(roots, requirement, bundle, GuestMigrationBootGate(File(app.filesDir, "guest-update-boot")), identity)
            .also { selection = it }
    }

    /** Read-only selection; callers must use the access checks before writing/starting a guest. */
    fun selectedRoot(context: Context): File = state(context).roots.activeRoot()

    fun pending(context: Context): Boolean = state(context).roots.pending

    fun matchesTarget(context: Context): Boolean {
        val state = state(context)
        if (state.roots.resetPending) return false
        val root = state.roots.activeRoot()
        if (!File(root, ".extraction_complete").isFile) return false
        return runCatching { GuestRuntimeCompatibility.checkTarget(root, state.requirement) }.isSuccess
    }

    /** No new document/settings/dock writer may enter an incompatible or unconfirmed root. */
    fun availableRoot(context: Context): File? {
        if (accessGate.mutating) return null
        val state = state(context)
        if (state.roots.resetPending) return null
        if (state.roots.pending) return null
        if (matchesTarget(context) && imageOverlaysReady(root = state.roots.activeRoot())) return state.roots.activeRoot()
        if (File(state.roots.activeRoot(), ".extraction_complete").isFile) bootReady(context)
        return null
    }

    /** Retain the selected root until a download or model-file edit has finished. */
    fun <T> withWritableRoot(context: Context, action: (File) -> T): T = accessGate.withWriter {
        val root = checkNotNull(availableRoot(context)) { "The runtime needs an update before model files can change" }
        action(root)
    }

    /** Worker-only: initialize a fresh image before launch or the first model download. */
    fun prepareFreshRoot(context: Context, expectedRoot: File, extraRequiredBytes: Long = 0): Boolean {
        val state = state(context)
        GuestFreshRootPreparation(accessGate).prepare(
            expectedRoot,
            isAvailable = {
                !state.roots.pending && state.roots.activeRoot() == expectedRoot && matchesTarget(context)
            },
            canInitialize = {
                !state.roots.pending && !state.roots.resetPending &&
                    state.roots.activeRoot() == expectedRoot && !ProotService.hasLiveProcesses()
            },
        ) { root ->
            val free = StatFs(context.filesDir.absolutePath).availableBytes
            check(free >= BuildConfig.GUEST_IMAGE_REQUIRED_BYTES + extraRequiredBytes) {
                "Not enough free space for the guest image and model download"
            }
            GuestImageInstaller.installFresh(
                root, GuestImage(BuildConfig.GUEST_IMAGE_ASSET, BuildConfig.VERSION_CODE.toLong()),
                { context.assets.open(BuildConfig.GUEST_IMAGE_ASSET) },
            )
        }
        prepareImageOverlays(context, expectedRoot)
        return true
    }

    /** Same-base delta updates exclude live sessions and document/model/settings writers. */
    fun prepareImageOverlays(context: Context, expectedRoot: File) {
        if (imageOverlays.isEmpty() || imageOverlaysReady(expectedRoot)) return
        accessGate.beginMutation()
        try {
            val state = state(context)
            check(!state.roots.resetPending && state.roots.activeRoot() == expectedRoot && !ProotService.hasLiveProcesses()) {
                "Stop the desktop before applying image updates"
            }
            GuestRuntimeCompatibility.checkTarget(expectedRoot, state.requirement)
            applyImageOverlays(context, expectedRoot)
            GuestRuntimeCompatibility.checkTarget(expectedRoot, state.requirement)
        } finally {
            accessGate.endMutation()
        }
    }

    /** Also used on the private migration clone while the mutation gate is already held. */
    private fun applyImageOverlays(context: Context, root: File) {
        if (imageOverlays.isEmpty()) return // No asset hash or stamp rewrite on ordinary RC3 starts.
        when (val result = GuestImageInstaller.ensureChain(
            targetDir = root,
            image = GuestImage(BuildConfig.GUEST_IMAGE_ASSET, BuildConfig.VERSION_CODE.toLong()),
            openAsset = { context.assets.open(BuildConfig.GUEST_IMAGE_ASSET) },
            overlays = imageOverlays,
            openOverlay = { context.assets.open(it.asset) },
            availableBytes = { StatFs(context.filesDir.absolutePath).availableBytes },
            keepExisting = GuestImageInstaller::keepGuestHome,
            allowFreshExtraction = false,
        )) {
            is GuestImageChainOutcome.Ready -> Unit
            is GuestImageChainOutcome.NoSpace -> error("Not enough free space for the guest image update")
            is GuestImageChainOutcome.Failed -> throw result.cause
            GuestImageChainOutcome.RequiresMigration -> error("Image update requires its original base; use a full staged runtime update")
        }
    }

    fun canStartSession(context: Context): Boolean = !accessGate.mutating && matchesTarget(context) &&
        imageOverlaysReady(state(context).roots.activeRoot())

    fun bootReady(context: Context): Boolean {
        val state = state(context)
        return state.bootGate.ready(checkNotNull(state.requirement.targetId),
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1), state.installationId)
    }

    fun rejected(context: Context): Boolean = state(context).let { it.roots.rejected(it.bundle.cohort) && !retryRequested }

    /** Only an explicit retry-button action calls this, never lifecycle resume/recovery. */
    fun requestRetry() { retryRequested = true }

    /** Run on a worker while the update foreground service retains network eligibility. */
    fun prepare(context: Context, finishClone: (File) -> Unit): File {
        val app = context.applicationContext
        val state = state(app)
        check(!ProotService.hasLiveProcesses()) { "The desktop must be stopped before migration" }
        check(bootReady(app)) { "Restart Android before migrating this installed desktop" }
        check(!rejected(app)) { "The previous update failed; an explicit retry is required" }
        accessGate.beginMutation()
        retryRequested = false
        migrationThread = Thread.currentThread()
        progress.begin()
        val transaction = GuestPackageTransaction(File(app.applicationInfo.nativeLibraryDir),
            File(app.filesDir, "guest-update-transactions"), File(app.filesDir, ".gu"))
        try {
            check(GuestUpdateService.isActive()) { "The desktop update service has stopped" }
            val source = state.roots.activeRoot()
            val inputs = GuestUpdateBundle(File(app.filesDir, "guest-update-inputs"))
                .prepare(state.bundle) { app.assets.open("guest-update.bin") }
            progress.stage(GuestUpdateProgress.Stage.CHECKING_STORAGE)
            return state.roots.prepare(state.bundle.cohort,
                onCopyStarted = { progress.stage(GuestUpdateProgress.Stage.COPYING) }) { clone ->
                // Same resolver configuration used by ProotService. It belongs
                // only to this clone; the previous guest remains unchanged.
                File(clone, "etc/resolv.conf").writeText(
                    "# Managed by Omdroid.\nnameserver 1.1.1.1\nnameserver 1.0.0.1\n" +
                        "nameserver 8.8.8.8\nnameserver 8.8.4.4\n",
                )
                transaction.run(source, clone, inputs, state.bundle, progress::stage)
                progress.stage(GuestUpdateProgress.Stage.VERIFYING)
                GuestRuntimeCompatibility.checkTarget(clone, state.requirement)
                applyImageOverlays(app, clone)
                GuestRuntimeCompatibility.checkTarget(clone, state.requirement)
                progress.stage(GuestUpdateProgress.Stage.DESKTOP_FILES)
                finishClone(clone)
                progress.stage(GuestUpdateProgress.Stage.SETTINGS)
                GuestWebappMigration.applyToClone(source, clone)
                progress.stage(GuestUpdateProgress.Stage.FINISHING)
            }
        } finally {
            progress.finish()
            migrationThread = null
            // A timed-out cancellation must not admit reset/retry while its worker still writes.
            // Retain the gate until the app process restarts in this exceptional case.
            if (!transaction.hasLiveProcess) accessGate.endMutation()
        }
    }

    fun cancelMigration() { migrationThread?.interrupt() }

    /** Invoked only by the explicit factory-reset confirmation. */
    fun reset(context: Context) {
        accessGate.beginMutation()
        try {
            ProotService.stopAndAwait(context)
            state(context).roots.reset()
            retryRequested = false
        } finally {
            accessGate.endMutation()
        }
    }

    /** A failed first boot cannot be retried automatically against a partial session. */
    fun rejectUnconfirmed(context: Context) {
        check(!accessGate.mutating) { "The guest is being prepared, updated or reset" }
        check(!ProotService.hasLiveProcesses()) { "Stop the desktop before recovering its root" }
        state(context).roots.recover()
    }

    /** Called only after an actual ready marker, before external writers are admitted. */
    fun confirmBoot(context: Context) {
        val state = state(context)
        GuestRuntimeCompatibility.checkTarget(state.roots.activeRoot(), state.requirement)
        check(imageOverlaysReady(state.roots.activeRoot())) { "Guest image updates have not finished" }
        state.roots.confirmBoot()
    }
}
