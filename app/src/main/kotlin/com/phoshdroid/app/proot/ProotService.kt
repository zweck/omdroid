package com.phoshdroid.app.proot

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.phoshdroid.app.LauncherActivity
import com.phoshdroid.app.PhoshdroidApp
import com.phoshdroid.app.R
import com.phoshdroid.app.TensorFoldActivity
import com.phoshdroid.app.ime.HardwareKeyboardUse
import com.phoshdroid.app.ime.ImeAction
import com.phoshdroid.app.ime.ImeFocusRule
import com.phoshdroid.app.ime.TextFocusState
import com.phoshdroid.app.ime.ImeBridge
import com.phoshdroid.app.ime.TextFocusWatcher
import com.phoshdroid.app.launch.DeviceMemory
import com.phoshdroid.app.launch.DockStatusReader
import com.phoshdroid.app.launch.GpuMode
import com.phoshdroid.app.launch.GpuModeRule
import com.phoshdroid.app.launch.GuestRuntimeAccess
import com.phoshdroid.app.launch.MemorySignals
import com.phoshdroid.app.launch.ProcessLimits
import com.phoshdroid.app.launch.RefreshRate
import com.phoshdroid.app.launch.RootBrokerPolicy
import com.phoshdroid.app.launch.SessionAction
import com.phoshdroid.app.launch.SessionKind
import com.phoshdroid.app.launch.SessionRequest
import com.phoshdroid.app.launch.UiScale
import com.phoshdroid.app.settings.AndroidControls
import com.phoshdroid.app.settings.PhoshdroidPreferences
import com.phoshdroid.app.storage.ShareRule
import com.termux.x11.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Reported when a headless TensorFold session exits on its own. */
data class HeadlessExitEvent(
    val exitCode: Int,
    val outputTail: String,
    val atMs: Long,
)

/**
 * Pure decision for releasing the headless AI engine under Android memory pressure.
 *
 * Kept free of Android framework calls so unit tests exercise every trim level,
 * session state, and cooldown boundary directly on the JVM.
 */
object EngineMemoryRelease {
    // ComponentCallbacks2 constants duplicated as plain ints so this object stays JVM-testable.
    const val TRIM_MEMORY_RUNNING_MODERATE = 5
    const val TRIM_MEMORY_RUNNING_LOW = 10
    const val TRIM_MEMORY_RUNNING_CRITICAL = 15
    const val TRIM_MEMORY_UI_HIDDEN = 20
    const val TRIM_MEMORY_BACKGROUND = 40
    const val TRIM_MEMORY_MODERATE = 60
    const val TRIM_MEMORY_COMPLETE = 80

    /** Minimum interval between automatic memory-pressure releases so repeated trims never thrash. */
    const val COOLDOWN_MS = 2 * 60 * 1000L

    /** Relative to the guest rootfs; `/etc/phoshdroid/ai/omdroid-ai.sh` polls this file. */
    const val RELEASE_MARKER_PATH = "home/omarchy/.local/state/omdroid/engine/engine.release"

    enum class Reason {
        RELEASE,
        NO_ACTIVE_AI_SESSION,
        BELOW_CRITICAL_LEVEL,
        IN_COOLDOWN,
    }

    data class Decision(
        val shouldRelease: Boolean,
        val reason: Reason,
        val nextLastReleaseAtMs: Long?,
    )

    /**
     * True for memory-pressure levels at or above [TRIM_MEMORY_RUNNING_CRITICAL].
     *
     * [TRIM_MEMORY_UI_HIDDEN] (20) sits numerically above [TRIM_MEMORY_RUNNING_CRITICAL] (15) in
     * `ComponentCallbacks2`, but signals only that the user switched away from the UI — not memory
     * pressure — so it must not evict a warm engine on every app switch.
     */
    fun isCriticalLevel(level: Int): Boolean =
        level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_BACKGROUND

    fun decideOnTrimMemory(
        level: Int,
        sessionRunning: Boolean,
        sessionKind: SessionKind?,
        nowMs: Long,
        lastReleaseAtMs: Long?,
        cooldownMs: Long = COOLDOWN_MS,
    ): Decision =
        decide(
            critical = isCriticalLevel(level),
            sessionRunning = sessionRunning,
            sessionKind = sessionKind,
            nowMs = nowMs,
            lastReleaseAtMs = lastReleaseAtMs,
            cooldownMs = cooldownMs,
        )

    fun decideOnLowMemory(
        sessionRunning: Boolean,
        sessionKind: SessionKind?,
        nowMs: Long,
        lastReleaseAtMs: Long?,
        cooldownMs: Long = COOLDOWN_MS,
    ): Decision =
        decide(
            critical = true,
            sessionRunning = sessionRunning,
            sessionKind = sessionKind,
            nowMs = nowMs,
            lastReleaseAtMs = lastReleaseAtMs,
            cooldownMs = cooldownMs,
        )

    private fun decide(
        critical: Boolean,
        sessionRunning: Boolean,
        sessionKind: SessionKind?,
        nowMs: Long,
        lastReleaseAtMs: Long?,
        cooldownMs: Long,
    ): Decision {
        if (!sessionRunning || sessionKind != SessionKind.AI) {
            return Decision(
                shouldRelease = false,
                reason = Reason.NO_ACTIVE_AI_SESSION,
                nextLastReleaseAtMs = lastReleaseAtMs,
            )
        }
        if (!critical) {
            return Decision(
                shouldRelease = false,
                reason = Reason.BELOW_CRITICAL_LEVEL,
                nextLastReleaseAtMs = lastReleaseAtMs,
            )
        }
        if (lastReleaseAtMs != null && nowMs >= lastReleaseAtMs && nowMs - lastReleaseAtMs < cooldownMs) {
            return Decision(
                shouldRelease = false,
                reason = Reason.IN_COOLDOWN,
                nextLastReleaseAtMs = lastReleaseAtMs,
            )
        }
        return Decision(
            shouldRelease = true,
            reason = Reason.RELEASE,
            nextLastReleaseAtMs = nowMs,
        )
    }

    /** Writes `engine.release` atomically under [rootfsDir] so `omdroid-ai.sh` releases the engine. */
    fun writeReleaseMarker(
        rootfsDir: File,
        epochSeconds: Long = System.currentTimeMillis() / 1000L,
    ): File {
        val file = File(rootfsDir, RELEASE_MARKER_PATH)
        file.parentFile?.mkdirs()
        val payload = "$epochSeconds\n"
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(payload)
        if (!tmp.renameTo(file)) {
            file.writeText(payload)
            tmp.delete()
        }
        return file
    }
}

/**
 * Per-session token management, broker argument/environment wiring, and guest-shell sanitization
 * for `omdroid-rootd.py` in headless AI sessions.
 *
 * Mirrors `RootBrokerToken` in `TensorFoldActivity.kt` (on `r20/durability-standalone`) using the
 * same `<prefix>/tmp/omarchy-runtime/omdroid-root.token` path, mode `0600`, symlink checks, and
 * 32-byte `SecureRandom` hex format so `ProotService` stays self-contained on this branch and
 * collides with nothing when merged into `r20/integration`.
 *
 * Desktop sessions (`SessionKind.DESKTOP`) keep their existing unauthenticated broker command and
 * environment unchanged.
 */
object RootBrokerAuth {
    const val TOKEN_FILE_NAME = "omdroid-root.token"
    const val GUEST_TOKEN_PATH = "/run/user/1000/$TOKEN_FILE_NAME"
    const val FLAG_REQUIRE_TOKEN = "--require-token"
    const val FLAG_TOKEN_FILE = "--token-file"
    const val ENV_TOKEN_VALUE = "OMDROID_ROOTD_TOKEN"
    const val ENV_TOKEN_FILE = "OMDROID_ROOTD_TOKEN_FILE"
    const val ENV_REQUIRE_TOKEN = "OMDROID_ROOTD_REQUIRE_TOKEN"

    val SENSITIVE_TOKEN_ENV_KEYS: Set<String> =
        setOf(ENV_TOKEN_VALUE, ENV_TOKEN_FILE, ENV_REQUIRE_TOKEN)

    private const val TOKEN_BYTES = 32
    private val secureRandom = SecureRandom()

    fun tokenFile(runtimeDir: File): File = File(runtimeDir, TOKEN_FILE_NAME)

    /**
     * Generates a fresh 32-byte random hex token and writes it atomically to
     * `<runtimeDir>/omdroid-root.token` with mode `0600` (`rw-------`), failing closed if either
     * the runtime directory or target file is a symlink.
     */
    fun writeFreshToken(runtimeDir: File): String {
        val dirPath = runtimeDir.toPath()
        check(!Files.isSymbolicLink(dirPath)) { "Session runtime directory is a symlink" }
        check(runtimeDir.isDirectory || runtimeDir.mkdirs()) { "Cannot create session runtime directory" }
        val ownerDir = PosixFilePermissions.fromString("rwx------")
        Files.setPosixFilePermissions(dirPath, ownerDir)

        val bytes = ByteArray(TOKEN_BYTES).also { secureRandom.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        val target = tokenFile(runtimeDir)
        val targetPath = target.toPath()
        check(!Files.isSymbolicLink(targetPath)) { "Session broker token path is a symlink" }

        val ownerOnly = PosixFilePermissions.fromString("rw-------")
        val tmp = File(runtimeDir, ".$TOKEN_FILE_NAME.tmp.${System.nanoTime()}")
        val tmpPath = tmp.toPath()
        check(!Files.exists(tmpPath, LinkOption.NOFOLLOW_LINKS)) { "Temporary token path already exists" }
        try {
            Files.createFile(tmpPath, PosixFilePermissions.asFileAttribute(ownerOnly))
            FileOutputStream(tmp).use { out ->
                out.write((token + "\n").toByteArray(Charsets.US_ASCII))
                out.fd.sync()
            }
            try {
                Files.move(tmpPath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
            Files.setPosixFilePermissions(targetPath, ownerOnly)
        } finally {
            Files.deleteIfExists(tmpPath)
        }
        return token
    }

    /** Removes the per-session token file when not a symlink so desktop sessions never inherit it. */
    fun clearToken(runtimeDir: File) {
        val targetPath = tokenFile(runtimeDir).toPath()
        if (!Files.isSymbolicLink(targetPath)) {
            runCatching { Files.deleteIfExists(targetPath) }
        }
    }

    /**
     * Builds the root-broker argv for [sessionKind]. Headless AI sessions append
     * `--require-token --token-file /run/user/1000/omdroid-root.token`; desktop sessions keep
     * [baseCommand] untouched.
     */
    fun buildBrokerCommand(
        baseCommand: List<String>,
        sessionKind: SessionKind,
    ): List<String> =
        when (sessionKind) {
            SessionKind.AI -> baseCommand + listOf(FLAG_REQUIRE_TOKEN, FLAG_TOKEN_FILE, GUEST_TOKEN_PATH)
            SessionKind.DESKTOP -> baseCommand
        }

    /**
     * Builds the root-broker environment for [sessionKind]. Never carries the raw secret value
     * (`OMDROID_ROOTD_TOKEN`); for AI sessions sets `OMDROID_ROOTD_TOKEN_FILE` and
     * `OMDROID_ROOTD_REQUIRE_TOKEN=1`, and for desktop strips all token keys.
     */
    fun buildBrokerEnvironment(
        baseEnv: Map<String, String>,
        sessionKind: SessionKind,
    ): Map<String, String> {
        val clean = stripTokenEnvironment(baseEnv)
        return when (sessionKind) {
            SessionKind.AI ->
                clean +
                    mapOf(
                        ENV_TOKEN_FILE to GUEST_TOKEN_PATH,
                        ENV_REQUIRE_TOKEN to "1",
                    )
            SessionKind.DESKTOP -> clean
        }
    }

    /** Strips all root-broker token variables before an environment reaches the guest shell. */
    fun stripTokenEnvironment(env: Map<String, String>): Map<String, String> =
        env.filterKeys { it !in SENSITIVE_TOKEN_ENV_KEYS }

    /** Strips any broker token CLI flags before an argv reaches the guest shell. */
    fun stripTokenArguments(argv: List<String>): List<String> {
        val out = ArrayList<String>(argv.size)
        var i = 0
        while (i < argv.size) {
            val arg = argv[i]
            when {
                arg == FLAG_REQUIRE_TOKEN -> i += 1
                arg == FLAG_TOKEN_FILE || arg == "--token" -> i += 2
                arg.startsWith("$FLAG_TOKEN_FILE=") || arg.startsWith("--token=") -> i += 1
                else -> {
                    out.add(arg)
                    i += 1
                }
            }
        }
        return out
    }
}

/**
 * [ProcessRunner] for guest proot sessions that strips broker token flags and environment
 * variables (including any inherited from the host process) before launching the unprivileged
 * guest shell.
 */
internal class SanitizedGuestProcessRunner : ProcessRunner {
    override fun run(
        command: List<String>,
        environment: Map<String, String>,
    ): ProcessResult {
        val process = start(command, environment)
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        return ProcessResult(exitCode, output)
    }

    override fun start(
        command: List<String>,
        environment: Map<String, String>,
    ): Process = buildProcessBuilder(command, environment).start()

    internal fun buildProcessBuilder(
        command: List<String>,
        environment: Map<String, String>,
    ): ProcessBuilder {
        val sanitizedCommand = RootBrokerAuth.stripTokenArguments(command)
        val sanitizedEnv = RootBrokerAuth.stripTokenEnvironment(environment)
        return ProcessBuilder(sanitizedCommand).apply {
            redirectErrorStream(true)
            RootBrokerAuth.SENSITIVE_TOKEN_ENV_KEYS.forEach { environment().remove(it) }
            sanitizedEnv.forEach { (k, v) -> environment()[k] = v }
        }
    }
}

/**
 * Owns the host-side process of the desktop: the proot guest running the
 * session script (cage -> Hyprland -> shell). The guest's own cage is the
 * Wayland parent now, so there is no host compositor any more.
 */
class ProotService : Service() {
    private var prootProcess: Process? = null
        set(value) { value?.let { managedProcesses.add(it) }; field = value }
    private var nativeAudio: NativeAudio? = null
    private var brokerProcess: Process? = null
        set(value) { value?.let { managedProcesses.add(it) }; field = value }
    private var commandBuilder: ProotCommandBuilder? = null
    private var manager: ProotDistroManager? = null
    private var androidControls: AndroidControls? = null
    private var guestEnvironmentSync: GuestEnvironmentSync? = null

    @Volatile private var stopping = false
    @Volatile private var lastMemoryReleaseAtMs: Long? = null
    private var destroyed = false
    private var lastStartId = 0

    // The guest's own request to end, restart or leave the session (launch contract,
    // section 11). Set before the guest process is destroyed so the monitor thread
    // reports what the user asked for instead of a crash.
    @Volatile
    private var userRequest: SessionAction? = null
    private var requestObserver: FileObserver? = null
    private var brokerWakeObserver: FileObserver? = null
    private var textFocusWatcher: TextFocusWatcher? = null
    private var imeBridge: ImeBridge? = null
    private val requestFinished = java.util.concurrent.atomic.AtomicBoolean(false)
    private var width = 0
    private var height = 0
    private var scale = 2
    // The display the desktop was handed to (a4): Android's settings pages open there too, so a
    // docked session raises them on the monitor instead of out of sight on the built-in screen.
    private var sessionDisplayId: Int? = null
    private var refreshMhz = RefreshRate.MHZ_60
    private var bindSdcard = true
    private var gpu = GpuMode.KGSL
    private var gpuSource = GpuModeRule.SOURCE_SETTING
    private var lowMemory = false
    private var textFocusEnabled = true
    private var sessionKind = SessionKind.DESKTOP
    private var headlessScript = ProotCommandBuilder.HEADLESS_AI_SCRIPT
    private var headlessModelName: String? = null
    private var headlessModelPath: String? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // Set when Android's child-process limit is on and this app cannot lift it: the foreground
    // notification then carries the adb command (ProcessLimits.instruction).
    private var limitsNote: String? = null

    private val prefixDir get() = "${applicationContext.filesDir}/usr"

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        val nativeLibDir = applicationInfo.nativeLibraryDir
        android.util.Log.e("ProotService", "nativeLibDir=$nativeLibDir")
        val builder =
            ProotCommandBuilder(
                nativeLibDir = nativeLibDir,
                prefixDir = prefixDir,
                distroName = GuestRuntimeAccess.selectedRoot(this).name,
            )
        commandBuilder = builder
        manager =
            ProotDistroManager(
                commandBuilder = builder,
                installedRootfsDir = File(prefixDir, "var/lib/proot-distro/installed-rootfs"),
                distroName = GuestRuntimeAccess.selectedRoot(this).name,
                processRunner = SanitizedGuestProcessRunner(),
            )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_STOP -> {
                stopSession()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }

        // A null intent means Android restarted a sticky service: this process
        // has no X server and no geometry, so a guest started here could never
        // be shown. Do not start one.
        if (intent == null) {
            android.util.Log.w(
                "ProotService",
                "null intent (system restart of a sticky service); stopping instead of starting a session",
            )
            stopSession()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (!GuestRuntimeAccess.canStartSession(this)) {
            android.util.Log.e("ProotService", "Desktop packages are not ready; open the launcher to update")
            stopSession()
            stopSelf()
            return START_NOT_STICKY
        }

        val prefs = PhoshdroidPreferences(this)
        val requestedKind =
            if (intent.getStringExtra(EXTRA_SESSION_MODE) == MODE_TENSORFOLD) {
                SessionKind.AI
            } else {
                SessionKind.DESKTOP
            }
        if (requestedKind == SessionKind.AI && GuestRuntimeAccess.availableRoot(this) == null) {
            android.util.Log.e("ProotService", "Headless session requires a confirmed compatible runtime")
            stopSession()
            stopSelf()
            return START_NOT_STICKY
        }

        // Same kind is already live: refresh the foreground notification and keep the session.
        if (prootProcess != null && sessionKind == requestedKind) {
            promoteToForeground(buildNotification())
            return START_NOT_STICKY
        }

        // Cross-kind switch: detach the previous session's host resources and processes now,
        // then wait for those processes (and any in-flight stop) to exit off the main thread
        // before starting the replacement session so the two guests never race on /tmp or
        // omarchy-runtime.
        val oldProcesses =
            if (prootProcess != null || brokerProcess != null) {
                detachActiveSession(clearDesktopBootstrap = sessionKind == SessionKind.DESKTOP)
            } else {
                emptyList()
            }
        if (requestedKind != SessionKind.DESKTOP) {
            LauncherActivity.clearDesktopBootstrapCompleted()
        }

        sessionKind = requestedKind
        headlessScript =
            intent.getStringExtra(EXTRA_HEADLESS_SCRIPT)
                ?: ProotCommandBuilder.HEADLESS_AI_SCRIPT
        headlessModelName = intent.getStringExtra(EXTRA_MODEL_NAME)
        headlessModelPath = intent.getStringExtra(EXTRA_MODEL_PATH)

        // The GPU path is decided once per session and handed to the guest as OMDROID_GPU
        // (contract section 9). One log line, so a device round can see why a path was chosen.
        val gpuPreference = prefs.gpuMode
        val kgslUsable = GpuModeRule.isKgslUsable()
        gpu = GpuModeRule.resolve(gpuPreference, kgslUsable)
        gpuSource = GpuModeRule.source(gpuPreference)
        val memoryTier = DeviceMemory.read(this)
        lowMemory = memoryTier.lowMemory
        textFocusEnabled = prefs.keyboardFollowsFocus
        android.util.Log.i(
            "Phoshdroid",
            "gpu: preference=$gpuPreference kgsl-usable=$kgslUsable -> ${gpu.value} source=$gpuSource " +
                "low-mem=$lowMemory text-focus=$textFocusEnabled",
        )

        if (sessionKind == SessionKind.DESKTOP) {
            width = intent.getIntExtra(EXTRA_WIDTH, 0)
            height = intent.getIntExtra(EXTRA_HEIGHT, 0)
            sessionDisplayId = intent.getIntExtra(EXTRA_DISPLAY, -1).takeIf { it >= 0 }
            // The launcher resolves the scale from the window it predicted (UiScale)
            // and passes the integer; the density fallback covers an older caller.
            scale =
                intent.getIntExtra(EXTRA_SCALE, 0).takeIf { it in 1..2 }
                    ?: UiScale.resolve(
                        prefs.uiScale,
                        resources.displayMetrics.densityDpi,
                        minOf(width, height),
                    )
            refreshMhz =
                intent.getIntExtra(EXTRA_REFRESH_MHZ, 0)
                    .takeIf { it in RefreshRate.MIN_EXPLICIT_MHZ..RefreshRate.MAX_EXPLICIT_MHZ }
                    ?: RefreshRate.resolve(
                        stored = prefs.refreshMode,
                        displayRefreshHz = 0f,
                        gpu = gpu,
                        lowMemory = lowMemory,
                    )
        }
        // Android storage at ~/Phone (contract section 10): the tri-state rule decides (`on` by
        // default, `auto` follows all-files access, `off` disables sharing). One log line, so a
        // device round can read the decision and the grant state together.
        val shareMode = prefs.bindSdcardMode
        val allFiles = Environment.isExternalStorageManager()
        bindSdcard = ShareRule.resolve(shareMode, allFiles)
        android.util.Log.i(
            "Phoshdroid",
            "share: mode=$shareMode all-files=$allFiles -> bind=$bindSdcard",
        )

        // Android 12+ kills a session's child processes past a limit; lift it when the grant allows, else
        // say so in the notification. One log line per start, whatever happened.
        val limits = ProcessLimits.apply(this, prefs.phantomLimitFix)
        limitsNote = limits.userNote
        android.util.Log.i("Phoshdroid", "limits: ${limits.log}")

        active = true
        currentKind = sessionKind
        if (sessionKind == SessionKind.AI) {
            currentHeadlessModelName = headlessModelName
            currentHeadlessModelPath = headlessModelPath
        } else {
            currentHeadlessModelName = null
            currentHeadlessModelPath = null
        }

        promoteToForeground(buildNotification())
        coordinator.switchTo(oldProcesses) { gen ->
            if (!destroyed) startSession(gen)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteToForeground(notification: Notification) {
        val serviceType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
            }
        startForeground(NOTIFICATION_ID, notification, serviceType)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val levelName = MemorySignals.trimLevelName(level)
        android.util.Log.i("Phoshdroid", "memory: onTrimMemory $levelName ($level)")
        val decision =
            EngineMemoryRelease.decideOnTrimMemory(
                level = level,
                sessionRunning = isLiveAiSession(),
                sessionKind = activeKind(),
                nowMs = SystemClock.elapsedRealtime(),
                lastReleaseAtMs = lastMemoryReleaseAtMs,
            )
        applyMemoryReleaseDecision(decision, "onTrimMemory($levelName/$level)")
        if (RootBrokerPolicy.shouldReclaimOnTrim(level, activeKind(), brokerProcess?.isAlive == true)) {
            reclaimIdleDesktopBroker("onTrimMemory($levelName/$level)")
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        android.util.Log.i("Phoshdroid", "memory: onLowMemory")
        val decision =
            EngineMemoryRelease.decideOnLowMemory(
                sessionRunning = isLiveAiSession(),
                sessionKind = activeKind(),
                nowMs = SystemClock.elapsedRealtime(),
                lastReleaseAtMs = lastMemoryReleaseAtMs,
            )
        applyMemoryReleaseDecision(decision, "onLowMemory")
        if (RootBrokerPolicy.shouldReclaimOnLowMemory(activeKind(), brokerProcess?.isAlive == true)) {
            reclaimIdleDesktopBroker("onLowMemory")
        }
    }

    private fun reclaimIdleDesktopBroker(source: String) {
        try {
            val marker = RootBrokerPolicy.writeReclaimMarker(File(prefixDir, "tmp"))
            android.util.Log.i("Phoshdroid", "memory: $source requested idle root-broker reclaim (${marker.name})")
        } catch (e: Exception) {
            android.util.Log.w("Phoshdroid", "memory: $source could not write root-broker reclaim marker", e)
        }
    }

    private fun isLiveAiSession(): Boolean =
        active && !stopping && currentKind == SessionKind.AI && prootProcess?.isAlive == true

    private fun applyMemoryReleaseDecision(
        decision: EngineMemoryRelease.Decision,
        source: String,
    ) {
        if (!decision.shouldRelease) {
            if (decision.reason == EngineMemoryRelease.Reason.IN_COOLDOWN) {
                android.util.Log.i("Phoshdroid", "memory: $source skipped (engine release cooldown active)")
            }
            return
        }
        try {
            val marker = EngineMemoryRelease.writeReleaseMarker(GuestRuntimeAccess.selectedRoot(this))
            lastMemoryReleaseAtMs = decision.nextLastReleaseAtMs
            android.util.Log.w("Phoshdroid", "memory: $source wrote ${marker.name} to release AI engine")
        } catch (e: Exception) {
            android.util.Log.w("Phoshdroid", "memory: $source could not write engine.release", e)
        }
    }

    override fun onDestroy() {
        destroyed = true
        stopSession()
        super.onDestroy()
    }

    private fun startSession(gen: Long) {
        if (prootProcess != null || !coordinator.isCurrent(gen)) return
        stopping = false
        userRequest = null
        requestFinished.set(false)
        // The launcher wipes <prefix>/tmp/omarchy-runtime and the stale sockets
        // before it starts the X server and this service (SessionPrep). Wiping
        // again here would run after the guest may already have started writing
        // into XDG_RUNTIME_DIR.
        File(prefixDir, "tmp").mkdirs()
        guestEnvironmentSync?.stop()
        guestEnvironmentSync =
            GuestEnvironmentSync(applicationContext, GuestRuntimeAccess.selectedRoot(this)) {
                android.util.Log.i("ProotService", it)
            }.also { it.start() }

        if (sessionKind == SessionKind.AI) {
            acquireWakeLock()
            // Fake root for the agent session too, exactly as for the desktop (launch contract
            // section 7): the same broker command, socket and peer check, started before the guest.
            startBroker()
            startHeadlessProot(gen)
            return
        }

        startRequestWatcher()
        startTextFocusWatcher()
        imeBridge = ImeBridge(File(commandBuilder!!.runtimeDir)).also { it.start() }
        androidControls =
            AndroidControls(applicationContext, File(prefixDir), sessionDisplayId).also { it.start() }

        startBrokerWakeWatcher()
        if (RootBrokerPolicy.startEagerly(sessionKind, lowMemory)) {
            startBroker()
        } else {
            android.util.Log.i("ProotService", "session: root-broker deferred (low-memory mode; starts on demand)")
        }
        val hostManifest = assets.open(com.phoshdroid.app.launch.HostRuntimeUpdate.MANIFEST_ASSET)
            .use(com.phoshdroid.app.launch.HostRuntimeUpdate.Manifest::read)
        val hostRuntime = com.phoshdroid.app.launch.HostRuntimeUpdate(File(filesDir, "host-runtime")).installed(hostManifest)
        nativeAudio = NativeAudio(hostRuntime, File(filesDir, "audio")) { android.util.Log.i("ProotService", it) }.also { it.start() }
        startProot(gen)
    }

    /**
     * Watches `<prefix>/tmp/omdroid-host` for the guest's `request` file (inotify, so an
     * idle session costs nothing). A leftover file from a session that died is removed
     * first; [SessionRequest.parse] also drops a stamp older than 30 s.
     */
    private fun startRequestWatcher() {
        val dir = File(prefixDir, SessionRequest.DIR)
        dir.mkdirs()
        File(dir, SessionRequest.FILE).delete()
        requestObserver?.stopWatching()
        val observer =
            object : FileObserver(dir, MOVED_TO or CLOSE_WRITE) {
                override fun onEvent(
                    event: Int,
                    path: String?,
                ) {
                    if (path == SessionRequest.FILE) {
                        Handler(Looper.getMainLooper()).post { takeRequest(dir) }
                    }
                }
            }
        observer.startWatching()
        requestObserver = observer
    }

    private fun stopRequestWatcher() {
        requestObserver?.stopWatching()
        requestObserver = null
    }

    /**
     * Follows the guest's text-focus state files, `<prefix>/tmp/omarchy-runtime/omdroid-text-focus`
     * and `.../omdroid-text-focus-a11y` (the guest's `/run/user/1000/omdroid-text-focus*`;
     * SessionPrep wipes the runtime dir before a session, so no stale record survives). The first
     * comes from the Wayland text-input sensor, the second from the AT-SPI watcher; either one
     * holding a field means text focus. Started and stopped with the session: a record the guest
     * wrote before the observer existed is read once at start.
     */
    private fun startTextFocusWatcher() {
        textFocusWatcher?.stop()
        // The builder owns the path (it also binds the dir as the guest's XDG_RUNTIME_DIR).
        val builder = commandBuilder ?: return
        val dir = File(builder.runtimeDir)
        readyEvents.drainPermits()
        textFocusWatcher =
            TextFocusWatcher(
                dir,
                onFocus = { focus -> applyTextFocus(focus) },
                onReady = { readyEvents.release() },
            ).also { it.start() }
    }

    private fun stopTextFocusWatcher() {
        textFocusWatcher?.stop()
        textFocusWatcher = null
    }

    /**
     * One settled answer from the guest's two text-focus files: [ImeFocusRule] decides, this acts,
     * and the single log line is what the device pass greps. The dock state is read live, so
     * plugging a monitor in mid-session takes effect, and the hardware-keyboard reading is *use*
     * rather than attachment ([HardwareKeyboardUse]): the guest's own keys reach
     * [MainActivity.lastHardwareKeyDownUptime] as they are typed on the desktop.
     *
     * `src=` in the log line names which producer held the field (im, a11y or both), so a device
     * pass can tell which source raised the keyboard for a given application.
     */
    private fun applyTextFocus(state: TextFocusState) {
        val focus = state.focus
        MainActivity.getInstance()?.lorieView?.setImePassword(focus.purpose == "8" || focus.purpose == "9")
        val dock = DockStatusReader.read(this)
        val lastKeyDown = MainActivity.lastHardwareKeyDownUptime()
        val now = SystemClock.uptimeMillis()
        val hardwareKeyboard =
            HardwareKeyboardUse.inUse(
                configKeyboard = resources.configuration.keyboard,
                lastKeyDownMs = lastKeyDown,
                nowMs = now,
            )
        val action =
            ImeFocusRule.decide(
                focus = focus,
                keyboardFollowsFocus = PhoshdroidPreferences(this).keyboardFollowsFocus,
                hardwareKeyboard = hardwareKeyboard,
                docked = dock.docked,
                keyboardWithHardwareKeyboard = MainActivity.showImeWhileExternalConnected(),
            )
        // For HIDE this is whether the keyboard ended up down; for SHOW it is whether the show was
        // requested at all (the toggle reports nothing synchronously, see MainActivity).
        val accepted =
            when (action) {
                ImeAction.SHOW -> MainActivity.showKeyboard()
                ImeAction.HIDE -> MainActivity.hideKeyboard()
                ImeAction.LEAVE -> null
            }
        android.util.Log.i(
            "Phoshdroid",
            "ime: focus=${if (state.field) 1 else 0} src=${state.source.label}" +
                " hint=${focus.hint} purpose=${focus.purpose}" +
                " action=$action kbd=${if (hardwareKeyboard) 1 else 0}" +
                " typed=${if (lastKeyDown > 0) (now - lastKeyDown) / 1000 else -1}s" +
                " docked=${if (dock.docked) 1 else 0}" +
                (accepted?.let { " ok=$it" } ?: ""),
        )
    }

    /** Reads, acknowledges (deletes) and acts on one guest request. Main thread. */
    private fun takeRequest(dir: File) {
        val file = File(dir, SessionRequest.FILE)
        val text =
            try {
                if (file.isFile) file.readText() else return
            } catch (e: Exception) {
                return
            }
        // The guest waits for the file to go away: that is its acknowledgement.
        file.delete()
        val action = SessionRequest.parse(text, System.currentTimeMillis() / 1000)
        if (action == null) {
            android.util.Log.w("Phoshdroid", "session: request ignored: ${text.trim().take(60)}")
            return
        }
        if (!active || stopping || sessionKind != SessionKind.DESKTOP) {
            android.util.Log.i("Phoshdroid", "session: request $action ignored, no session is running")
            return
        }
        android.util.Log.i("Phoshdroid", "session: request $action")
        when (action) {
            SessionAction.HOME -> handBackToAndroid()
            else -> {
                userRequest = action
                val gen = coordinator.currentGeneration()
                // Not stopSession(): the monitor thread must see this exit and report the
                // request instead of retrying a cold-start collapse. Off the main thread: a
                // process that is slow to die must never freeze the looper, which also carries
                // the next request, the notification and the launcher.
                Thread({ endGuestForRequest(action, gen) }, "SessionRequest").start()
            }
        }
    }

    /**
     * Ends the broker and the guest for a Logout, Restart or Shutdown. Off the main thread.
     *
     * The guest ends itself first: `omdroid-session` sends SIGTERM to Hyprland once the request is
     * acknowledged, and proot then exits normally. Signalling proot from here did not end the
     * guest on the device (r11 phase 3: the process survived SIGTERM, then SIGKILL, and the exit
     * never reached the monitor thread), so SIGTERM and SIGKILL are only the fallback, after
     * [GUEST_EXIT_WAIT_MS]. A guest that is still alive after both is reported, never papered over.
     */
    private fun endGuestForRequest(
        action: SessionAction,
        gen: Long,
    ) {
        stopBroker(wait = true)
        val proc = prootProcess
        if (proc == null) {
            android.util.Log.w("Phoshdroid", "session: request $action: no guest process to end")
            return
        }
        var how = "by itself"
        if (!waitDead(proc, GUEST_EXIT_WAIT_MS)) {
            how = "after SIGTERM"
            proc.destroy()
            if (!waitDead(proc, GUEST_STOP_WAIT_S * 1000)) {
                how = "after SIGKILL"
                proc.destroyForcibly()
                if (!waitDead(proc, GUEST_STOP_WAIT_S * 1000)) {
                    android.util.Log.w("Phoshdroid", "session: request $action: guest process still alive after SIGKILL")
                    return
                }
            }
        }
        android.util.Log.i("Phoshdroid", "session: request $action: guest process ended $how")
        // The monitor thread normally reports the exit; when it cannot (a pipe still held open),
        // this does, once.
        Thread.sleep(500)
        finishRequested(action, gen)
    }

    private fun waitDead(
        proc: Process,
        ms: Long,
    ): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (proc.isAlive) {
            if (SystemClock.elapsedRealtime() >= end) return false
            Thread.sleep(100)
        }
        return true
    }

    /** Suspend and Lock: the Android home screen comes up, the session keeps running. */
    private fun handBackToAndroid() {
        try {
            startActivity(
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            android.util.Log.i("Phoshdroid", "session: handed back to Android (home)")
        } catch (e: Exception) {
            android.util.Log.w("Phoshdroid", "session: could not open the Android home screen: ${e.message}")
        }
    }

    /**
     * Starts the fake-root broker: a second proot of the same rootfs with `-0`
     * instead of the session's `-i 1000:1000`, running
     * /etc/phoshdroid/omdroid-rootd.py. The guest's `sudo` client talks to it
     * over a Unix socket under the shared /tmp, and it is the only way anything
     * in the guest can become root (the image has no sudo, and setuid does
     * not work under proot).
     *
     * Both session kinds get one: the desktop and the headless agent session
     * start it the same way, and it belongs to the session that started it
     * ([detachActiveSession] hands it to the coordinator on every switch, stop
     * and session end).
     *
     * It is deliberately decoupled from the session: a broker that fails to
     * start, or dies later, is logged and nothing else. The session runs either
     * way, and `sudo` answers with its one-line error while it is gone.
     */
    private fun startBrokerWakeWatcher() {
        val dir = File(File(prefixDir, "tmp"), RootBrokerPolicy.DIR)
        dir.mkdirs()
        dir.setReadable(false, false)
        dir.setWritable(false, false)
        dir.setExecutable(false, false)
        dir.setReadable(true, true)
        dir.setWritable(true, true)
        dir.setExecutable(true, true)
        File(dir, RootBrokerPolicy.WAKE_FILE).delete()
        try {
            File(dir, RootBrokerPolicy.WATCHER_FILE).writeText("1\n")
        } catch (_: Exception) {
        }
        brokerWakeObserver?.stopWatching()
        val observer =
            object : FileObserver(dir, CREATE or MOVED_TO or CLOSE_WRITE) {
                override fun onEvent(
                    event: Int,
                    path: String?,
                ) {
                    if (path == RootBrokerPolicy.WAKE_FILE) {
                        File(dir, RootBrokerPolicy.WAKE_FILE).delete()
                        if (!stopping && !destroyed && active && sessionKind == SessionKind.DESKTOP) {
                            startBroker()
                        }
                    }
                }
            }
        observer.startWatching()
        brokerWakeObserver = observer
    }

    private fun stopBrokerWakeWatcher() {
        brokerWakeObserver?.stopWatching()
        brokerWakeObserver = null
        try {
            File(File(File(prefixDir, "tmp"), RootBrokerPolicy.DIR), RootBrokerPolicy.WATCHER_FILE).delete()
        } catch (_: Exception) {
        }
    }

    @Synchronized private fun startBroker() {
        val builder = commandBuilder ?: return
        if (brokerProcess?.isAlive == true) return
        val brokerDir = File(File(prefixDir, "tmp"), RootBrokerPolicy.DIR)
        File(brokerDir, RootBrokerPolicy.RECLAIM_FILE).delete()
        File(brokerDir, RootBrokerPolicy.WAKE_FILE).delete()
        val runtimeDir = File(builder.runtimeDir)
        if (sessionKind == SessionKind.AI) {
            try {
                RootBrokerAuth.writeFreshToken(runtimeDir)
            } catch (e: Exception) {
                android.util.Log.w(
                    "ProotService",
                    "session: failed to create root-broker token; refusing to start broker: ${e.message}",
                )
                return
            }
        } else {
            // Ensure desktop sessions never inherit an orphan AI broker token file.
            RootBrokerAuth.clearToken(runtimeDir)
        }
        // The session's own environment: proot needs its loader, temp dir and libraries
        // exactly as the session's proot gets them. The broker does not pass it on: every
        // command it runs gets the environment its request carries.
        val baseEnv =
            when (sessionKind) {
                SessionKind.AI ->
                    builder.buildHeadlessEnvironment(
                        bindSdcard = bindSdcard,
                        gpu = gpu,
                        gpuSource = gpuSource,
                    )
                SessionKind.DESKTOP ->
                    builder.buildEnvironment(
                        width = width,
                        height = height,
                        scale = scale,
                        refreshMhz = refreshMhz,
                        bindSdcard = bindSdcard,
                        gpu = gpu,
                        gpuSource = gpuSource,
                        lowMemory = lowMemory,
                        textFocusEnabled = textFocusEnabled,
                    )
            }
        val brokerCommand =
            RootBrokerAuth.buildBrokerCommand(
                baseCommand = builder.buildRootBrokerCommand(bindSdcard),
                sessionKind = sessionKind,
            )
        val brokerEnv =
            RootBrokerAuth.buildBrokerEnvironment(
                baseEnv = baseEnv,
                sessionKind = sessionKind,
            )
        val idleTimeout = RootBrokerPolicy.idleTimeoutSeconds(sessionKind, lowMemory)
        val process =
            try {
                ProcessBuilder(brokerCommand)
                    .redirectErrorStream(true)
                    .apply {
                        RootBrokerAuth.SENSITIVE_TOKEN_ENV_KEYS.forEach { environment().remove(it) }
                        environment().putAll(brokerEnv)
                        if (idleTimeout > 0) {
                            environment()["OMDROID_ROOTD_IDLE_TIMEOUT"] = idleTimeout.toString()
                        }
                    }
                    .start()
            } catch (e: Exception) {
                android.util.Log.w("ProotService", "session: root-broker failed to start: ${e.message}")
                return
            }
        brokerProcess = process
        android.util.Log.i("ProotService", "session: root-broker started")
        Thread({
            val output =
                try {
                    process.inputStream.bufferedReader().readText()
                } catch (e: java.io.IOException) {
                    "<root-broker read interrupted: ${e.message}>"
                }
            val code =
                try {
                    process.waitFor()
                } catch (_: InterruptedException) {
                    -1
                }
            synchronized(this@ProotService) {
                if (brokerProcess === process) {
                    brokerProcess = null
                }
            }
            android.util.Log.i("ProotService", "session: root-broker exited $code: $output")
            try {
                File(prefixDir, "tmp/root-broker.log").writeText("exit=$code\n$output")
            } catch (_: Exception) {
            }
        }, "RootBrokerMonitor").start()
    }

    /**
     * Ends the fake-root broker. Never waits on the calling thread: this runs from `onDestroy`
     * on the main thread, and the broker proot has outlived SIGTERM and SIGKILL on the device.
     * The R10 build waited here with an unbounded `waitFor()`, which froze the main thread when a
     * session ended from inside (no ended screen, then an ANR). [wait] is for the request thread,
     * which is off the main thread and wants the outcome in its log before it goes on.
     */
    private fun stopBroker(wait: Boolean = false) {
        val process = brokerProcess ?: return
        brokerProcess = null
        val done = java.util.concurrent.CountDownLatch(1)
        val stoppable = JavaProcessStoppable(process)
        ProcessStop.stopAsync("BrokerStop", stoppable, GUEST_STOP_WAIT_S * 1000, GUEST_STOP_WAIT_S * 1000) {
            when (it) {
                StopOutcome.SURVIVED ->
                    android.util.Log.w("ProotService", "session: root-broker still alive after SIGKILL: ${stoppable.survivorStatus()}")
                else -> android.util.Log.i("ProotService", "session: root-broker stopped ($it)")
            }
            done.countDown()
        }
        if (wait) done.await(GUEST_STOP_WAIT_S * 2 + 1, java.util.concurrent.TimeUnit.SECONDS)
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        try {
            val existing = wakeLock
            if (existing != null && existing.isHeld) return
            val powerManager = getSystemService(PowerManager::class.java) ?: return
            wakeLock =
                powerManager
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:tensorfold")
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
        } catch (e: Exception) {
            android.util.Log.w("ProotService", "Could not acquire TensorFold wake lock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { lock ->
                if (lock.isHeld) lock.release()
            }
        } catch (e: Exception) {
            android.util.Log.w("ProotService", "Could not release TensorFold wake lock", e)
        } finally {
            wakeLock = null
        }
    }

    @Synchronized private fun startHeadlessProot(gen: Long) {
        val script = headlessScript
        android.util.Log.i("ProotService", "Starting headless TensorFold proot with script: $script")
        lastMemoryReleaseAtMs = null
        active = true
        currentKind = SessionKind.AI
        currentHeadlessModelName = headlessModelName
        currentHeadlessModelPath = headlessModelPath
        lastHeadlessOutput = ""
        val launched =
            manager?.loginHeadless(
                startupScript = script,
                bindSdcard = bindSdcard,
                gpu = gpu,
                gpuSource = gpuSource,
            )
        prootProcess = launched

        Thread({
            val (exitCode, outputTail) = runHeadlessProcess(launched)
            if (stopping || !coordinator.isCurrent(gen) || prootProcess !== launched) return@Thread
            finishHeadlessSession(exitCode, outputTail, gen)
        }, "ProotHeadlessMonitor").start()
    }

    /**
     * Streams headless guest output line-by-line into `<prefix>/tmp/omdroid-ai.log` and keeps a
     * bounded tail in memory so the UI can show progress or a readable startup failure immediately.
     */
    private fun runHeadlessProcess(proc: Process?): Pair<Int, String> {
        val tail = ArrayDeque<String>(HEADLESS_LOG_TAIL_LINES)
        val logFile = File(prefixDir, "tmp/$HEADLESS_LOG_FILE")
        val logWriter =
            try {
                logFile.parentFile?.mkdirs()
                FileWriter(logFile, false)
            } catch (_: Exception) {
                null
            }
        try {
            proc?.inputStream?.bufferedReader()?.use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    android.util.Log.i("ProotService.AI", line)
                    try {
                        logWriter?.write("$line\n")
                        logWriter?.flush()
                    } catch (_: Exception) {
                    }
                    if (tail.size == HEADLESS_LOG_TAIL_LINES) tail.removeFirst()
                    tail.addLast(line)
                    lastHeadlessOutput = tail.joinToString("\n")
                }
            }
        } catch (e: java.io.IOException) {
            val note = "<headless read interrupted: ${e.message}>"
            if (tail.size == HEADLESS_LOG_TAIL_LINES) tail.removeFirst()
            tail.addLast(note)
        } finally {
            try {
                logWriter?.close()
            } catch (_: Exception) {
            }
        }
        val exitCode =
            try {
                proc?.waitFor() ?: -1
            } catch (_: InterruptedException) {
                -1
            }
        val outputTail = tail.joinToString("\n")
        lastHeadlessOutput = outputTail
        android.util.Log.i("ProotService", "headless proot exited ($exitCode)")
        try {
            File(prefixDir, "tmp/proot-exit.log").writeText("exit=$exitCode\n$outputTail")
        } catch (_: Exception) {
        }
        return exitCode to outputTail
    }

    private fun finishHeadlessSession(
        exitCode: Int,
        outputTail: String,
        gen: Long,
    ) {
        Handler(Looper.getMainLooper()).post {
            if (stopping || !coordinator.isCurrent(gen) || currentKind != SessionKind.AI) return@post
            val now = System.currentTimeMillis()
            lastExitCode = exitCode
            lastExitAtMs = now
            lastHeadlessOutput = outputTail
            lastMemoryReleaseAtMs = null
            active = false
            currentKind = null
            currentHeadlessModelName = null
            currentHeadlessModelPath = null
            prootProcess = null
            // The broker belongs to this session and ends with it: off the main thread through the
            // coordinator, exactly like the desktop session end (finishSession). This also releases
            // the wake lock and resolves a Stop that was already on its way.
            coordinator.stop(detachActiveSession(clearDesktopBootstrap = false))
            _headlessExitEvents.value = HeadlessExitEvent(exitCode = exitCode, outputTail = outputTail, atMs = now)
            stopForeground(STOP_FOREGROUND_REMOVE)
            android.util.Log.i("Phoshdroid", "launch: headless session ended exit=$exitCode")
            stopSelf(lastStartId)
        }
    }

    @Synchronized private fun startProot(gen: Long) {
        val prefs = PhoshdroidPreferences(this)
        val startupScript = prefs.customStartupScript ?: DEFAULT_STARTUP_SCRIPT
        android.util.Log.i("ProotService", "Starting proot with script: $startupScript")
        active = true
        currentKind = SessionKind.DESKTOP
        val startedAtMs = SystemClock.elapsedRealtime()
        val launched =
            manager?.login(
                startupScript = startupScript,
                bindSdcard = bindSdcard,
                width = width,
                height = height,
                scale = scale,
                refreshMhz = refreshMhz,
                gpu = gpu,
                gpuSource = gpuSource,
                lowMemory = lowMemory,
                textFocusEnabled = textFocusEnabled,
            )
        prootProcess = launched

        Thread({
            val (firstCode, _) = runProcess(launched, "proot")

            // stopSession() or a cross-kind switch invalidates `gen` while this thread is
            // blocked on readText(). Only the active generation may retry or report exit.
            if (stopping || !coordinator.isCurrent(gen)) return@Thread

            // The guest asked for this end (Logout, Restart, Shutdown): no retry.
            userRequest?.let { requested ->
                finishRequested(requested, gen)
                return@Thread
            }

            val ranForMs = SystemClock.elapsedRealtime() - startedAtMs
            val finalCode =
                if (SessionExit.shouldRetry(firstCode, ranForMs) && launched != null) {
                    val retried = synchronized(this@ProotService) {
                        if (stopping || !coordinator.isCurrent(gen)) return@synchronized null
                        manager?.login(
                            startupScript = startupScript,
                            bindSdcard = bindSdcard,
                            width = width,
                            height = height,
                            scale = scale,
                            refreshMhz = refreshMhz,
                            gpu = gpu,
                            gpuSource = gpuSource,
                            lowMemory = lowMemory,
                            textFocusEnabled = textFocusEnabled,
                        ).also { prootProcess = it }
                    }
                    if (stopping || !coordinator.isCurrent(gen)) {
                        if (retried != null) {
                            ProcessStop.stop(
                                JavaProcessStoppable(retried),
                                GUEST_STOP_WAIT_S * 1000,
                                GUEST_STOP_WAIT_S * 1000,
                            )
                        }
                        return@Thread
                    }
                    prootProcess = retried
                    val (retryCode, _) = runProcess(retried, "proot retry")
                    if (stopping || !coordinator.isCurrent(gen)) return@Thread
                    retryCode
                } else {
                    firstCode
                }
            // The guest has finally exited: whatever the code, nothing is
            // running any more, and the service must say so (H11).
            finishSession(finalCode, gen)
        }, "ProotMonitor").start()
    }

    /** Reads the guest's output to EOF, waits for it and records the exit code. */
    private fun runProcess(
        proc: Process?,
        label: String,
    ): Pair<Int, String> {
        val output =
            try {
                proc?.inputStream?.bufferedReader()?.readText() ?: ""
            } catch (e: java.io.IOException) {
                "<$label read interrupted: ${e.message}>"
            }
        val exitCode =
            try {
                proc?.waitFor() ?: -1
            } catch (_: InterruptedException) {
                -1
            }
        android.util.Log.i("ProotService", "$label exited ($exitCode): $output")
        try {
            File(prefixDir, "tmp/proot-exit.log").writeText("exit=$exitCode\n$output")
        } catch (_: Exception) {
        }
        return exitCode to output
    }

    /**
     * The guest asked to end (Logout), restart (Reboot) or close the app (Shutdown).
     * Same ordering as [finishSession]: the flag, the notification and the service
     * teardown happen on the main thread, in that order.
     */
    private fun finishRequested(
        action: SessionAction,
        gen: Long,
    ) {
        if (!requestFinished.compareAndSet(false, true)) return
        Handler(Looper.getMainLooper()).post {
            if (stopping || !coordinator.isCurrent(gen) || currentKind != SessionKind.DESKTOP) return@post
            lastExitCode = 0
            lastExitAtMs = System.currentTimeMillis()
            LauncherActivity.clearDesktopBootstrapCompleted()
            active = false
            currentKind = null
            prootProcess = null
            val lingering = detachActiveSession(clearDesktopBootstrap = true)
            coordinator.stop(lingering)
            stopForeground(STOP_FOREGROUND_REMOVE)
            when (action) {
                SessionAction.RESTART -> showLauncher(restart = true)
                SessionAction.SHUTDOWN -> closeApp()
                else -> showLauncher(restart = false)
            }
            android.util.Log.i("Phoshdroid", "launch: session ended by request $action")
            stopSelf(lastStartId)
        }
    }

    private fun showLauncher(restart: Boolean) {
        try {
            startActivity(
                Intent(this, LauncherActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (restart) {
                        putExtra(LauncherActivity.EXTRA_SESSION_RESTART, true)
                    } else {
                        putExtra(LauncherActivity.EXTRA_SESSION_ENDED, true)
                        putExtra(LauncherActivity.EXTRA_SESSION_EXIT_CODE, 0)
                    }
                },
            )
        } catch (e: Exception) {
            // Android 14+ may refuse a background activity start; the next icon tap takes START.
            android.util.Log.w("Phoshdroid", "could not show the launcher after a request", e)
        }
    }

    /** Shutdown: remove the app's tasks, then end the process (the X server lives in it). */
    private fun closeApp() {
        try {
            getSystemService(android.app.ActivityManager::class.java)
                .appTasks
                .forEach { it.finishAndRemoveTask() }
        } catch (e: Exception) {
            android.util.Log.w("Phoshdroid", "could not remove the app tasks: ${e.message}")
        }
        Handler(Looper.getMainLooper()).postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 400)
    }

    /**
     * The session ended on its own. Runs on the main thread so the flag, the
     * notification and the service teardown are ordered: a launcher that reads
     * [isRunning] right after this sees the truth, and the "running"
     * notification never outlives the guest.
     *
     * The user is told, unless Android refuses a background activity start —
     * in that case the next icon tap takes the START path anyway.
     */
    private fun finishSession(
        exitCode: Int,
        gen: Long,
    ) {
        Handler(Looper.getMainLooper()).post {
            // The Stop action or a cross-kind switch may have arrived between the guest's exit
            // and this runnable: only the active desktop generation owns the ended screen.
            if (stopping || !coordinator.isCurrent(gen) || currentKind != SessionKind.DESKTOP) return@post
            // The exit is recorded before `active` drops: a launcher thread that sees the session
            // dead must find this exit, not the previous one.
            lastExitCode = exitCode
            lastExitAtMs = System.currentTimeMillis()
            LauncherActivity.clearDesktopBootstrapCompleted()
            active = false
            currentKind = null
            prootProcess = null
            val lingering = detachActiveSession(clearDesktopBootstrap = true)
            coordinator.stop(lingering)
            stopForeground(STOP_FOREGROUND_REMOVE)
            val shown =
                try {
                    startActivity(
                        Intent(this, LauncherActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            putExtra(LauncherActivity.EXTRA_SESSION_ENDED, true)
                            putExtra(LauncherActivity.EXTRA_SESSION_EXIT_CODE, exitCode)
                        },
                    )
                    true
                } catch (e: Exception) {
                    android.util.Log.w("Phoshdroid", "could not show the session-ended screen", e)
                    false
                }
            android.util.Log.i(
                "Phoshdroid",
                "launch: session ended exit=$exitCode ui=${if (shown) "shown" else "blocked"}",
            )
            stopSelf(lastStartId)
        }
    }

    @Synchronized private fun detachActiveSession(clearDesktopBootstrap: Boolean): List<NamedStoppable> {
        if (clearDesktopBootstrap) {
            LauncherActivity.clearDesktopBootstrapCompleted()
        }
        releaseWakeLock()
        stopRequestWatcher()
        stopBrokerWakeWatcher()
        stopTextFocusWatcher()
        imeBridge?.stop()
        imeBridge = null
        androidControls?.stop()
        androidControls = null
        guestEnvironmentSync?.stop()
        guestEnvironmentSync = null
        nativeAudio?.stop()
        nativeAudio = null
        val processes = mutableListOf<NamedStoppable>()
        prootProcess?.let { proc ->
            processes += NamedStoppable("GuestStop", JavaProcessStoppable(proc))
        }
        prootProcess = null
        brokerProcess?.let { proc ->
            processes += NamedStoppable("BrokerStop", JavaProcessStoppable(proc))
        }
        brokerProcess = null
        if (sessionKind == SessionKind.AI) {
            commandBuilder?.let { RootBrokerAuth.clearToken(File(it.runtimeDir)) }
        }
        return processes
    }

    @Synchronized private fun stopSession() {
        stopping = true
        lastMemoryReleaseAtMs = null
        active = false
        currentKind = null
        currentHeadlessModelName = null
        currentHeadlessModelPath = null
        // Main thread (the notification Stop and onDestroy): no waiting here. A guest that already
        // exited is a no-op; a live one is signalled off the main thread via the coordinator, and
        // monitor threads return on `stopping` / invalidated generation when it exits.
        val processes = detachActiveSession(clearDesktopBootstrap = true)
        coordinator.stop(processes)
    }

    private fun buildNotification(): Notification {
        val stopIntent =
            PendingIntent.getService(
                this,
                2,
                Intent(this, ProotService::class.java).apply {
                    action = ACTION_STOP
                },
                PendingIntent.FLAG_IMMUTABLE,
            )

        if (sessionKind == SessionKind.AI) {
            val contentIntent =
                PendingIntent.getActivity(
                    this,
                    3,
                    Intent(this, TensorFoldActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            val contentText =
                headlessModelName?.takeIf { it.isNotBlank() }?.let {
                    getString(R.string.tf_notification_text_model, it)
                } ?: getString(R.string.tf_notification_text)
            val builder =
                NotificationCompat
                    .Builder(this, PhoshdroidApp.CHANNEL_ID)
                    .setContentTitle(getString(R.string.tf_notification_title))
                    .setContentText(contentText)
                    .setSmallIcon(android.R.drawable.ic_menu_manage)
                    .setContentIntent(contentIntent)
                    .setOngoing(true)
                    .addAction(0, getString(R.string.action_stop), stopIntent)
            limitsNote?.let { note ->
                builder
                    .setContentText(getString(R.string.notification_limits_short))
                    .setStyle(NotificationCompat.BigTextStyle().bigText(note))
            }
            return builder.build()
        }

        // Tapping the notification body brings the user back to
        // LauncherActivity, which forwards straight to the display activity once
        // bootstrap is done. A plain startActivity from the service is BAL-blocked
        // on Android 14+, but a notification-tap-initiated launch is exempt.
        val contentIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, LauncherActivity::class.java).apply {
                    action = Intent.ACTION_MAIN
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        val settingsIntent =
            PendingIntent.getActivity(
                this,
                1,
                Intent(this, LauncherActivity::class.java).apply {
                    action = LauncherActivity.ACTION_SETTINGS
                },
                PendingIntent.FLAG_IMMUTABLE,
            )

        val builder =
            NotificationCompat
                .Builder(this, PhoshdroidApp.CHANNEL_ID)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(getString(R.string.notification_text))
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .addAction(0, getString(R.string.action_settings), settingsIntent)
                .addAction(0, getString(R.string.action_stop), stopIntent)
        limitsNote?.let { note ->
            builder
                .setContentText(getString(R.string.notification_limits_short))
                .setStyle(NotificationCompat.BigTextStyle().bigText(note))
        }
        return builder.build()
    }

    companion object {
        const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "com.phoshdroid.app.STOP"
        const val DISTRO_NAME = com.phoshdroid.app.BuildConfig.GUEST_DISTRO
        const val DEFAULT_STARTUP_SCRIPT = "/etc/phoshdroid/start.sh"
        const val HEADLESS_LOG_FILE = "omdroid-ai.log"
        private const val HEADLESS_LOG_TAIL_LINES = 60
        private const val EXTRA_WIDTH = "width"
        private const val EXTRA_HEIGHT = "height"
        private const val EXTRA_SCALE = "scale"
        private const val EXTRA_DISPLAY = "display"
        private const val EXTRA_REFRESH_MHZ = "refresh_mhz"
        private const val EXTRA_SESSION_MODE = "session_mode"
        private const val EXTRA_HEADLESS_SCRIPT = "headless_script"
        private const val EXTRA_MODEL_NAME = "model_name"
        private const val EXTRA_MODEL_PATH = "model_path"
        private const val MODE_DESKTOP = "desktop"
        private const val MODE_TENSORFOLD = "tensorfold"

        /** How long a process may take to die after SIGTERM before it is killed. */
        private const val GUEST_STOP_WAIT_S = 3L

        /** How long a guest that was asked to end itself may take before the host signals proot. */
        private const val GUEST_EXIT_WAIT_MS = 10_000L

        // True from the moment a session is requested until it is stopped, the
        // guest exits for good or the service dies. The launcher's readiness
        // probe and LaunchDecision both read it, so it must never outlive the
        // guest (finishSession).
        @Volatile
        private var active = false

        @Volatile
        private var currentKind: SessionKind? = null

        private val coordinator =
            SessionSwitchCoordinator(
                termWaitMs = GUEST_STOP_WAIT_S * 1000,
                killWaitMs = GUEST_STOP_WAIT_S * 1000,
                dispatchToMain = { block -> Handler(Looper.getMainLooper()).post(block) },
                onStopOutcome = { item, outcome ->
                    val stoppable = item.process as? JavaProcessStoppable
                    when {
                        item.name == "BrokerStop" && outcome == StopOutcome.SURVIVED ->
                            android.util.Log.w(
                                "ProotService",
                                "session: root-broker still alive after SIGKILL: ${stoppable?.survivorStatus()}",
                            )
                        item.name == "BrokerStop" ->
                            android.util.Log.i("ProotService", "session: root-broker stopped ($outcome)")
                        outcome == StopOutcome.SURVIVED ->
                            android.util.Log.w(
                                "ProotService",
                                "session: guest process still alive after SIGKILL: ${stoppable?.survivorStatus()}",
                            )
                        else ->
                            android.util.Log.i("ProotService", "session: guest process stopped ($outcome)")
                    }
                },
            )

        @Volatile
        var currentHeadlessModelName: String? = null
            private set

        /** Model directory name currently served by a headless session, or null when stopped. */
        @Volatile
        var currentHeadlessModelPath: String? = null
            private set

        /** Last lines emitted by the current or most recent headless TensorFold session. */
        @Volatile
        var lastHeadlessOutput: String = ""
            private set

        private val _headlessExitEvents = MutableStateFlow<HeadlessExitEvent?>(null)
        val headlessExitEvents: StateFlow<HeadlessExitEvent?> = _headlessExitEvents.asStateFlow()

        /** Exit code of the last guest that ended on its own; [Int.MIN_VALUE] if none yet. */
        @Volatile
        var lastExitCode: Int = Int.MIN_VALUE
            private set

        /** Wall-clock time of that exit, `0` if none yet. */
        @Volatile
        var lastExitAtMs: Long = 0L
            private set

        private val readyEvents = Semaphore(0)
        private val managedProcesses = java.util.concurrent.ConcurrentHashMap.newKeySet<Process>()

        /** An event only wakes the launcher; LaunchReadiness still decides when to hand over. */
        fun awaitReadyEvent(timeoutMs: Long) {
            readyEvents.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)
        }

        fun isRunning(): Boolean = active

        /** Unlike the UI flag, this also covers children still stopping asynchronously. */
        fun hasLiveProcesses(): Boolean {
            managedProcesses.removeAll { !it.isAlive }
            return active || coordinator.isStopping() || managedProcesses.isNotEmpty()
        }

        /** Worker only. Never copy or delete a guest merely because its UI flag was cleared. */
        fun stopAndAwait(context: Context, timeoutMs: Long = 10_000) {
            if (!hasLiveProcesses()) return
            stop(context)
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (hasLiveProcesses() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
            check(!hasLiveProcesses()) { "The desktop is still stopping; try again shortly" }
        }

        /** True while a previous session's stop is still finishing off the main thread. */
        fun isStopping(): Boolean = coordinator.isStopping()

        /**
         * Blocks a background thread (never the main thread) until any in-flight stop finishes,
         * or [timeoutMs] elapses.
         */
        fun awaitStopped(timeoutMs: Long): Boolean = coordinator.awaitStopped(timeoutMs)

        fun activeKind(): SessionKind? = if (active) currentKind else null

        fun isDesktopRunning(): Boolean = active && currentKind == SessionKind.DESKTOP

        fun isHeadlessRunning(): Boolean = active && currentKind == SessionKind.AI

        fun clearHeadlessExitEvent() {
            _headlessExitEvents.value = null
        }

        fun start(
            context: Context,
            width: Int,
            height: Int,
            scale: Int,
            displayId: Int? = null,
            refreshMhz: Int? = null,
        ) {
            active = true
            currentKind = SessionKind.DESKTOP
            val intent =
                Intent(context, ProotService::class.java).apply {
                    putExtra(EXTRA_SESSION_MODE, MODE_DESKTOP)
                    putExtra(EXTRA_WIDTH, width)
                    putExtra(EXTRA_HEIGHT, height)
                    putExtra(EXTRA_SCALE, scale)
                    // Absent means "the default display": an undocked launch never asks for one.
                    if (displayId != null) putExtra(EXTRA_DISPLAY, displayId)
                    if (refreshMhz != null) putExtra(EXTRA_REFRESH_MHZ, refreshMhz)
                }
            context.startForegroundService(intent)
        }

        fun startHeadless(
            context: Context,
            script: String = ProotCommandBuilder.HEADLESS_AI_SCRIPT,
            modelName: String? = null,
            modelPath: String? = null,
        ) {
            LauncherActivity.clearDesktopBootstrapCompleted()
            active = true
            currentKind = SessionKind.AI
            currentHeadlessModelName = modelName
            currentHeadlessModelPath = modelPath
            lastHeadlessOutput = ""
            _headlessExitEvents.value = null
            val intent =
                Intent(context, ProotService::class.java).apply {
                    putExtra(EXTRA_SESSION_MODE, MODE_TENSORFOLD)
                    putExtra(EXTRA_HEADLESS_SCRIPT, script)
                    if (!modelName.isNullOrBlank()) putExtra(EXTRA_MODEL_NAME, modelName)
                    if (!modelPath.isNullOrBlank()) putExtra(EXTRA_MODEL_PATH, modelPath)
                }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            LauncherActivity.clearDesktopBootstrapCompleted()
            val token = if (active) coordinator.beginStopRequest() else null
            val intent =
                Intent(context, ProotService::class.java).apply {
                    action = ACTION_STOP
                }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                if (token != null) coordinator.cancelStopRequest(token)
                android.util.Log.w("ProotService", "Could not deliver stop intent", e)
            }
        }
    }
}
