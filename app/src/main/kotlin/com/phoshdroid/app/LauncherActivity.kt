package com.phoshdroid.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import android.os.SystemClock
import android.system.Os
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.phoshdroid.app.extraction.AssetExtractor
import com.phoshdroid.app.extraction.GuestImage
import com.phoshdroid.app.extraction.GuestImageInstaller
import com.phoshdroid.app.extraction.OverlayBackup
import com.phoshdroid.app.launch.DeviceMemory
import com.phoshdroid.app.launch.DisplayGeometry
import com.phoshdroid.app.launch.DisplayLaunch
import com.phoshdroid.app.launch.DockState
import com.phoshdroid.app.launch.DockStatus
import com.phoshdroid.app.launch.DockStatusReader
import com.phoshdroid.app.launch.FailedLaunch
import com.phoshdroid.app.launch.FailedLaunchScreen
import com.phoshdroid.app.launch.GpuModeRule
import com.phoshdroid.app.launch.OverlayOta
import com.phoshdroid.app.launch.DesktopUpdate
import com.phoshdroid.app.launch.DesktopUpdateError
import com.phoshdroid.app.launch.DesktopUpdateFailure
import com.phoshdroid.app.launch.GuestRuntimeAccess
import com.phoshdroid.app.launch.GuestUpdateService
import com.phoshdroid.app.launch.guestUpdateProgressText
import com.phoshdroid.app.launch.HostRuntimeUpdate
import com.phoshdroid.app.launch.ReadyReason
import com.phoshdroid.app.launch.KeyCapture
import com.phoshdroid.app.launch.LaunchAction
import com.phoshdroid.app.launch.LaunchDecision
import com.phoshdroid.app.launch.LaunchReadiness
import com.phoshdroid.app.launch.ReadyDecision
import com.phoshdroid.app.launch.RefreshRate
import com.phoshdroid.app.launch.SessionPrep
import com.phoshdroid.app.launch.SoftwareResolution
import com.phoshdroid.app.launch.UiModeFile
import com.phoshdroid.app.launch.UiModePolicy
import com.phoshdroid.app.launch.UiScale
import com.phoshdroid.app.launch.UiScaleFile
import com.phoshdroid.app.launch.X11SocketWaiter
import com.phoshdroid.app.launch.XGeometry
import com.phoshdroid.app.proot.ProotCommandBuilder
import com.phoshdroid.app.proot.ProotDistroManager
import com.phoshdroid.app.proot.ProotService
import com.phoshdroid.app.settings.PhoshdroidPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.File

class LauncherActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var errorText: TextView

    /** Shown with the session-ended/did-not-start screens; hidden otherwise. */
    private lateinit var startAgainButton: android.widget.Button

    private val notificationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { /* proceed regardless */ }

    // The running proot session's XLORIE dimensions are persisted in
    // SharedPreferences. onCreate compares CURRENT display to LAST SAVED
    // dimensions; if they differ (e.g. user folded the phone between launches)
    // we kill the process and relaunch so the new proot run picks up the
    // current metrics. Persisted state survives process death.
    private var restartInFlight = false
    private var showingSettings = false

    /** Milliseconds since the launcher was created, for the contract's `launch:` lines. */
    private val createdAtMs = SystemClock.elapsedRealtime()

    /** The X root size predicted for this hand-over; every consumer shares it. */
    private var geometry = XGeometry(0, 0, 0)
    private var winWidth = 0
    private var winHeight = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent?.action == ACTION_SETTINGS) {
            showSettings()
            return
        }

        showLauncher()

        if (checkForDisplayShift("onCreate")) return

        // The guest asked for a restart (Reboot in the Omarchy menu): the service has
        // already ended the old session, so this is the START path (launch contract, section 11).
        if (consumeSessionRestart(intent)) {
            logLaunch("restart requested by the guest")
            if (!bootstrapInProgress) startBootstrap()
            return
        }

        // The service brought us here because the guest exited on its own.
        // Show it; a session must never start from this screen.
        val endedExitCode = consumeSessionEnded(intent)
        if (endedExitCode != null) {
            showSessionEnded(endedExitCode)
            return
        }

        when (LaunchDecision.decide(bootstrapInProgress, bootstrapCompleted, ProotService.activeKind())) {
            LaunchAction.WAIT -> {
                // A previous LauncherActivity instance in this process already
                // kicked off bootstrap — it is extracting or suspended in
                // waitForDesktopReady. Starting a second one would tear down the
                // first's X11 socket mid-setup, so show the splash and let it
                // finish.
                logLaunch("decision wait")
            }

            LaunchAction.FORWARD -> {
                // The desktop is up behind MainActivity from a previous
                // bootstrap in this process. Re-tapping the icon lands here;
                // forward instead of sitting on the loading screen.
                logLaunch("decision forward")
                forwardToMainActivity()
            }

            LaunchAction.START -> {
                logLaunch("decision start")
                startBootstrap()
            }
        }
    }

    private fun showSettings() {
        showingSettings = true
        // The preference fragment is transparent. Give it an empty host so
        // launcher artwork and progress controls cannot show through it.
        setContentView(FrameLayout(this))
        applySystemBarInsets()
        supportFragmentManager.beginTransaction()
            .replace(android.R.id.content, SettingsFragment()).commitNow()
    }

    /** Protect both launcher controls and the Settings fragment from Android's bars. */
    private fun applySystemBarInsets() {
        val content = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(content)
    }

    private fun showLauncher() {
        // singleTask reuses the Settings activity for a launcher icon tap and
        // for the return after factory reset. Recreate and bind the launcher
        // views before any START/FORWARD/error path touches them.
        supportFragmentManager.findFragmentById(android.R.id.content)?.let {
            supportFragmentManager.beginTransaction().remove(it).commitNow()
        }
        showingSettings = false
        setContentView(R.layout.activity_launcher)
        // Target 35 draws behind Android's bars. Keep retry controls outside
        // the taskbar/cutout, including when a long session log needs scrolling.
        applySystemBarInsets()
        statusText = findViewById(R.id.statusText)
        progressBar = findViewById(R.id.progressBar)
        errorText = findViewById(R.id.errorText)
        startAgainButton = findViewById(R.id.startAgainButton)
        startAgainButton.setOnClickListener {
            if (!bootstrapInProgress) {
                logLaunch("explicit retry requested")
                GuestRuntimeAccess.requestRetry()
                startBootstrap()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // The launcher icon (or the FGS notification) was tapped while this
        // LauncherActivity was already alive in the background. The same
        // decision as onCreate: forward if the desktop is up, wait if a
        // bootstrap is running, start otherwise (the previous session ended).
        setIntent(intent)
        if (intent.action == ACTION_SETTINGS) {
            showSettings()
            return
        }
        if (showingSettings) {
            showLauncher()
            if (checkForDisplayShift("settings return")) return
        }
        if (restartInFlight) return
        if (consumeSessionRestart(intent)) {
            logLaunch("restart requested by the guest")
            if (!bootstrapInProgress) startBootstrap()
            return
        }
        val endedExitCode = consumeSessionEnded(intent)
        if (endedExitCode != null) {
            showSessionEnded(endedExitCode)
            return
        }
        when (LaunchDecision.decide(bootstrapInProgress, bootstrapCompleted, ProotService.activeKind())) {
            LaunchAction.WAIT -> logLaunch("decision wait")
            LaunchAction.FORWARD -> {
                logLaunch("decision forward")
                forwardToMainActivity()
            }
            LaunchAction.START -> {
                logLaunch("decision start")
                startBootstrap()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (showingSettings || restartInFlight || isFinishing) return
        // Catches the case where bootstrap completed while we were paused
        // (Android backed our startActivity call out as BAL_BLOCK). Only
        // FORWARD acts here: a START from onResume would restart the session
        // every time an error screen is resumed.
        if (LaunchDecision.decide(bootstrapInProgress, bootstrapCompleted, ProotService.activeKind()) ==
            LaunchAction.FORWARD
        ) {
            logLaunch("decision forward")
            forwardToMainActivity()
        }
    }

    /** The START path: one bootstrap at a time, from the splash or an error screen. */
    private fun startBootstrap() {
        if (bootstrapInProgress) return
        bootstrapInProgress = true
        bootstrapCompleted = false
        // A Start again or an icon tap clears whatever the error screen showed.
        startAgainButton.visibility = View.GONE
        showProgress(getString(R.string.preparing_desktop))
        requestNotificationPermission()
        lifecycleScope.launch {
            try {
                // bootstrap() returning false means the error screen is up: the
                // flag stays unset, so the next icon tap takes the START path
                // again instead of forwarding to a display nothing draws on.
                if (bootstrap() && ProotService.isDesktopRunning()) bootstrapCompleted = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showError("Startup failed: ${e.message}\n\n${e.stackTraceToString()}", copyable = true)
            } finally {
                bootstrapInProgress = false
            }
        }
    }

    // onConfigurationChanged / onResume / DisplayListener inside this
    // activity intentionally do NOT trigger shift detection — splash-time
    // dimension flicker would otherwise look like a shift and tear down
    // the in-flight bootstrap. The cold-start onCreate check below covers
    // initial-launch shifts; subsequent foreground events (including ones
    // that happen while MainActivity is on top, not LauncherActivity) are
    // handled by DisplayShiftMonitor at the Application level.

    private fun currentDisplayId(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.displayId ?: 0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay?.displayId ?: 0
        }

    /**
     * Compares the activity's current display to whatever the running proot
     * session was started against.
     *
     * A size change is never a reason to die by default: a fresh process has
     * no session to restart, and a live one follows the X root (contract
     * section 3), so a restart would only destroy the user's open apps. The
     * old restart path stays reachable behind [RESTART_SESSION_ON_DISPLAY_SHIFT]
     * for a device round that finds the guest fails to follow. Returns true
     * only when a restart was actually initiated.
     *
     * Uses WindowManager.currentWindowMetrics instead of resources.displayMetrics
     * because the latter can return stale values during onCreate before Android
     * has finished propagating the activity's final configuration — which would
     * otherwise cause false-positive shifts on subsequent lifecycle callbacks.
     */
    private fun checkForDisplayShift(source: String): Boolean {
        if (restartInFlight) return true
        val bounds = windowManager.currentWindowMetrics.bounds
        val currentW = bounds.width()
        val currentH = bounds.height()
        val currentId = currentDisplayId()
        val prefs = getSharedPreferences(DISPLAY_STATE_PREFS, MODE_PRIVATE)
        val lastW = prefs.getInt("last_w", 0)
        val lastH = prefs.getInt("last_h", 0)
        val lastId = prefs.getInt("last_id", -1)

        if (lastW != 0 && (lastW != currentW || lastH != currentH || lastId != currentId)) {
            val freshProcess = !bootstrapCompleted && !bootstrapInProgress && !ProotService.isDesktopRunning()
            val restart = RESTART_SESSION_ON_DISPLAY_SHIFT && !freshProcess
            android.util.Log.i(
                "Phoshdroid",
                "[$source] display shift ${lastW}x$lastH@$lastId -> ${currentW}x$currentH@$currentId, " +
                    if (restart) "restarting" else "recording",
            )
            prefs
                .edit()
                .putInt("last_w", currentW)
                .putInt("last_h", currentH)
                .putInt("last_id", currentId)
                .commit() // sync so a restarted process sees the new values
            if (restart) {
                restartInFlight = true
                restartApp()
                return true
            }
            return false
        }
        // First run or same dimensions — record and move on.
        prefs
            .edit()
            .putInt("last_w", currentW)
            .putInt("last_h", currentH)
            .putInt("last_id", currentId)
            .apply()
        return false
    }

    /**
     * Predicts the X root size for this hand-over from the window it will be
     * shown in (contract section 1). One prediction feeds XLORIE_WIDTH/HEIGHT,
     * the guest's `OMARCHY_OUTPUT_*` hint and MainActivity's bottom margin, so
     * all three agree and no resize happens at hand-over.
     *
     * Three sources of dimensions for a 0x0 window, in order of preference:
     *   1. WindowManager.currentWindowMetrics — authoritative once the activity
     *      is attached, but can return 0x0 during very early lifecycle phases
     *      (observed on Pixel 9 Pro Fold coming out of Doze).
     *   2. resources.displayMetrics — activity bounds on Android 11+, same edge
     *      case.
     *   3. The last-known dims checkForDisplayShift already wrote — always
     *      populated, a guaranteed-non-zero fallback.
     *
     * Without (3) an empty XLORIE_WIDTH/HEIGHT propagates into the guest's
     * start.sh, which writes an empty `mode=` line and the compositor falls
     * back to wlroots' default 1024x768.
     *
     * Docked (a3), every input comes from the TARGET display instead: the X
     * activity runs full screen on the monitor at the monitor's density.
     *
     * r12: the Termux:X11 extra-key bar is an overlay that starts hidden, so no
     * display reserves space for it and no preference is read here any more.
     */
    private fun computeGeometry(): XGeometry {
        val dock = dockStatus()
        val dockedDisplay = dock.display
        if (dock.docked && dockedDisplay != null && dockedDisplay.width > 0 && dockedDisplay.height > 0) {
            winWidth = dockedDisplay.width
            winHeight = dockedDisplay.height
            return DisplayGeometry.forDisplay(
                displayWidth = dockedDisplay.width,
                displayHeight = dockedDisplay.height,
            )
        }
        return builtinGeometry(recordWindow = true)
    }

    /**
     * The undocked prediction: the launcher's own window on the built-in display.
     * [recordWindow] false leaves [winWidth]/[winHeight] alone.
     */
    private fun builtinGeometry(recordWindow: Boolean): XGeometry {
        val metrics = windowManager.currentWindowMetrics
        val bounds = metrics.bounds
        var width = bounds.width()
        var height = bounds.height()
        var insetLeft = 0
        var insetTop = 0
        var insetRight = 0
        var insetBottom = 0
        if (width > 0 && height > 0) {
            val cutout =
                metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout())
            insetLeft = cutout.left
            insetTop = cutout.top
            insetRight = cutout.right
            insetBottom = cutout.bottom
        } else {
            val dm = resources.displayMetrics
            width = dm.widthPixels
            height = dm.heightPixels
        }
        if (width <= 0 || height <= 0) {
            val prefs = getSharedPreferences(DISPLAY_STATE_PREFS, MODE_PRIVATE)
            width = prefs.getInt("last_w", 0)
            height = prefs.getInt("last_h", 0)
        }
        if (recordWindow) {
            winWidth = width
            winHeight = height
        }

        return DisplayGeometry.compute(
            windowWidth = width,
            windowHeight = height,
            insetLeft = insetLeft,
            insetTop = insetTop,
            insetRight = insetRight,
            insetBottom = insetBottom,
        )
    }

    private fun forwardToMainActivity() {
        // A re-forward in this process (notification tap, onResume) may be the
        // first hand-over this activity instance sees; predict the geometry now
        // so the margins match the running X root.
        if (geometry.width <= 0) geometry = computeGeometry()
        val dock = dockStatus()
        try {
            val waylandIntent =
                Intent(this, Class.forName("com.termux.x11.MainActivity"))
                    .putExtra("phoshdroid_top_padding_px", 0)
                    .putExtra("phoshdroid_bottom_padding_px", geometry.bottomGap)
                    // r12: the key bar overlays the desktop, so no display keeps a gap.
                    .putExtra("phoshdroid_builtin_bottom_padding_px", 0)
                    .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            // a4: docked, the X activity belongs on the monitor. A refusal (a
            // private display, or a device without secondary-display activities)
            // falls back to exactly the old launch.
            val onTarget = DisplayLaunch.start(this, waylandIntent, dock.launchDisplayId)
            logLaunch("handover done display=${dock.launchDisplayId ?: "default"} on-target=$onTarget")
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        } catch (e: Exception) {
            android.util.Log.e("Phoshdroid", "Failed to forward to MainActivity", e)
            statusText.text = "Display failed: ${e.message}"
        }
    }

    /** The dock state right now (a1), from the Android edge. */
    private fun dockStatus(): DockStatus = DockStatusReader.read(this)

    /** a3: the scale is resolved against the display the desktop will be on. */
    private fun targetDensityDpi(dock: DockStatus): Int {
        val fromDisplay = if (dock.docked) dock.display?.densityDpi ?: 0 else 0
        return if (fromDisplay > 0) fromDisplay else resources.displayMetrics.densityDpi
    }

    private fun restartApp() {
        try {
            com.phoshdroid.app.proot.ProotService
                .stop(this)
        } catch (_: Exception) {
        }
        val restartIntent = packageManager.getLaunchIntentForPackage(packageName)
        if (restartIntent != null) {
            restartIntent.addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK,
            )
            val pending =
                android.app.PendingIntent.getActivity(
                    this,
                    0,
                    restartIntent,
                    android.app.PendingIntent.FLAG_IMMUTABLE,
                )
            val am = getSystemService(android.app.AlarmManager::class.java)
            am?.set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 200, pending)
        }
        finishAffinity()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        // Do not open the all-files settings page from the launch path. That
        // system activity stops LauncherActivity, so the Android 14 BAL guard
        // at the end of bootstrap() sees a non-STARTED activity and skips the
        // MainActivity hand-over on every cold start: the phone lands on the
        // Settings screen and the desktop only appears once the user backs out.
        // MANAGE_EXTERNAL_STORAGE is only needed by the "Mount /sdcard"
        // preference, so requestAllFilesAccess() belongs behind that setting,
        // not here.
    }

    private suspend fun bootstrap(): Boolean {
        val filesDir = applicationContext.filesDir
        val extractor = AssetExtractor()

        // A START that finds a live session (a Stop that has not reached the
        // service yet, or a guest exit is still being noticed) stops it first:
        // one X server, one guest, one session. Off the main thread, bounded —
        // a guest that will not die must not hang the launch forever.
        if (ProotService.hasLiveProcesses()) {
            runInterruptible(Dispatchers.IO) { ProotService.stopAndAwait(applicationContext) }
            logLaunch("stopped previous session")
        }

        // Phases 1 and 2: the Termux prefix with its host runtime, and the guest image.
        val prefixDir = "$filesDir/usr"
        var rootfsDir = extractHostAndGuest(filesDir, extractor) ?: return false
        // Never mix a new native overlay with the old guest's libraries. A
        // complete dependency migration must finish before either is updated.
        var desktopUpdate: DesktopUpdate? = null
        if (!GuestRuntimeAccess.matchesTarget(this)) {
            if (!GuestRuntimeAccess.bootReady(this)) {
                showError(getString(R.string.guest_update_restart))
                return false
            }
            if (GuestRuntimeAccess.rejected(this)) {
                showSessionProblem(getString(R.string.guest_update_retry))
                return false
            }
            showProgress(getString(R.string.updating_desktop))
            progressBar.isIndeterminate = true
            // A foreground service must be started from the visible launcher.
            while (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) delay(100)
            val progressUpdates = lifecycleScope.launch {
                while (true) {
                    statusText.text = guestUpdateProgressText()
                    delay(1000)
                }
            }
            try {
                GuestUpdateService.start(this)
                rootfsDir = runInterruptible(Dispatchers.IO) {
                    GuestRuntimeAccess.prepare(applicationContext) { clone ->
                        desktopUpdate = installGuestPayload(clone, requireCurrentDesktop = true)
                    }
                }
                logLaunch("guest-migrated root=${rootfsDir.name}")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.e("Phoshdroid", "Guest package update failed", error)
                showSessionProblem(getString(R.string.guest_update_retry))
                return false
            } finally {
                progressUpdates.cancel()
                GuestUpdateService.stop(applicationContext)
            }
        }
        try {
            if (desktopUpdate == null) desktopUpdate = withContext(Dispatchers.IO) {
                GuestRuntimeAccess.prepareImageOverlays(applicationContext, rootfsDir)
                installGuestPayload(rootfsDir).also { OverlayOta.maybeAutoCheck(applicationContext) }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            android.util.Log.e("Phoshdroid", "Desktop update failed", error)
            when (val failure = DesktopUpdateFailure.classify(error)) {
                is DesktopUpdateError.InsufficientSpace ->
                    showError(
                        getString(
                            R.string.error_no_space,
                            formatSize(failure.requiredBytes),
                            formatSize(failure.availableBytes),
                        ),
                        copyable = true,
                    )
                is DesktopUpdateError.Failed ->
                    showError(
                        getString(R.string.error_desktop_update) +
                            "\n\n" +
                            getString(R.string.error_desktop_update_reason, failure.detail),
                        copyable = true,
                    )
            }
            startAgainButton.visibility = View.VISIBLE
            return false
        }
        val installedDesktop = checkNotNull(desktopUpdate)
        val requireMarker = installedDesktop.pending || GuestRuntimeAccess.pending(this)
        // Do not launch a new desktop behind another foreground app after a long download.
        while (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) delay(100)

        // Phase 3: Set up rootfs for proot (bypass proot-distro, call proot directly)
        statusText.text = getString(R.string.preparing_desktop)
        progressBar.visibility = View.GONE

        // Ensure shared tmp dir exists for the Wayland socket and X11 socket
        File(prefixDir, "tmp").mkdirs()
        withContext(Dispatchers.IO) {
            com.phoshdroid.app.proot.ProotLinkStorage.prepare(rootfsDir)
        }

        // Phase 4 is gone: the guest session runs as uid 1000 (proot -i), so
        // there is no root-side prep script to feed. The launcher prepares the
        // runtime dir (SessionPrep); ProotService writes resolv.conf.

        // Termux:X11 input mode "3" = direct touch: each finger reaches the X server as an XI2
        // touch point, cage turns it into wl_touch for the nested Hyprland, and the patched
        // aquamarine the APK syncs to /etc/phoshdroid/lib (rootfs/overlay/etc/phoshdroid/lib,
        // patch 0002) gives Hyprland the touch device that aquamarine 0.14.0 lacked. So a tap,
        // a quick flick, a swipe with no hold and a second finger all arrive as real touch,
        // which the mobile UI gestures (dock swipe-up, back edge, card flicks) need. Measured
        // on device in round 5, see docs/omarchy/r5-touch-device-report.md. Without that
        // library Hyprland has no touch device and every touch is dropped (round 4,
        // docs/omarchy/r4-touch-report.md); "2" (simulated touch: a tap is a click, a drag
        // needs a hold first) is the fallback for that case.
        // Also hide the additional keyboard toolbar so phosh owns the full surface
        // height — its lockscreen unlock gesture needs to originate from the bottom edge.
        //
        // The dock state is read once here, before any of it is written, because
        // the extra-key bar is a phone affordance: docked (a7) means no bar, no
        // bottom gap, and the desktop UI — the same preference the geometry
        // prediction below reads back, so the two agree.
        val dock = dockStatus()
        android.util.Log.i("Phoshdroid", DockState.logLine(dock))
        android.util.Log.i("Phoshdroid", "dock: inputs ${DockStatusReader.describeInputs(this)}")
        // The predicted X root is computed before the Termux:X11 preferences because the
        // software half-resolution rule needs the window the session will be shown in (its
        // scale is resolved from that window). One prediction feeds XLORIE_WIDTH/HEIGHT, the
        // guest's OMARCHY_OUTPUT_* hint and MainActivity's bottom margin (contract section 1).
        geometry = computeGeometry()
        // One display decision per session (SoftwareResolution): the GPU path the guest will
        // actually rasterise on, the resolved UI scale, and the dock state. The Termux:X11
        // preferences, the predicted X root, OMARCHY_SCALE and the live ui-scale file all read
        // this one answer, so they cannot disagree.
        val sessionPrefs = PhoshdroidPreferences(this)
        val memoryTier = DeviceMemory.read(this)
        val gpuMode = GpuModeRule.resolve(sessionPrefs.gpuMode, GpuModeRule.isKgslUsable())
        val sessionDisplay =
            SoftwareResolution.forSession(
                gpu = gpuMode,
                scale =
                    UiScale.resolve(
                        sessionPrefs.uiScale,
                        targetDensityDpi(dock),
                        minOf(winWidth, winHeight),
                    ),
                docked = dock.docked,
                preference = sessionPrefs.displayResolution,
                tightMemory = memoryTier.tightMemory,
            )
        val targetDisplay = if (dock.docked) dock.display else dock.builtin
        val sessionRefreshMhz =
            RefreshRate.resolve(
                stored = sessionPrefs.refreshMode,
                displayRefreshHz = targetDisplay?.refreshHz ?: 0f,
                gpu = gpuMode,
                lowMemory = memoryTier.lowMemory,
            )
        if (sessionDisplay.halfResolution) geometry = SoftwareResolution.xRoot(geometry)
        logLaunch(
            "display-mode ${sessionDisplay.resolutionMode} scale=${sessionDisplay.displayScale} " +
                "gpu=${gpuMode.value} guest-scale=${sessionDisplay.guestScale} " +
                "refresh=${sessionRefreshMhz}mHz low-mem=${memoryTier.lowMemory} " +
                "tight-mem=${memoryTier.tightMemory} root=${geometry.width}x${geometry.height}",
        )
        androidx.preference.PreferenceManager
            .getDefaultSharedPreferences(this)
            .edit()
            .putString("touchMode", "3")
            // Software GPU mode rasterises on the CPU, so an undocked scale-2 session draws at
            // half each axis and Xlorie upscales the texture to the surface (a quarter of the
            // pixels for the same desktop; docs/omarchy/r11-memory.md). Every other case — the
            // GPU path, scale 1, a docked monitor — keeps the native root. The guest agrees
            // through OMARCHY_SCALE and the ui-scale file below.
            // displayResolutionMode is a ListPreference (a String); displayScale is an
            // IntPreference, and writing it as a string is a ClassCastException at the first
            // surface change (Prefs.java: displayScale = new IntPreference(..., 100)).
            .putString("displayResolutionMode", sessionDisplay.resolutionMode)
            .putInt("displayScale", sessionDisplay.displayScale)
            // Hardware keyboard and touchpad, r4-input K3 (docs/omarchy/r4-input-research.md
            // §2.2). This block is the only place that can set them: LoriePreferences is
            // android:enabled="false" in our manifest, so the submodule's own screen is
            // unreachable in this APK.
            // preferScancodes=true: every key goes to Xlorie as a keycode, so the guest's
            // keymap owns layout and autorepeat instead of the guest receiving Unicode text.
            .putBoolean("preferScancodes", true)
            // showIMEWhileExternalConnected=false: the soft keyboard must not pop up over the
            // desktop while the keyboard cover is attached.
            .putBoolean("showIMEWhileExternalConnected", false)
            // pointerCapture=false: absolute pointer — one cursor, the guest cursor follows the
            // finger/touchpad and Android's pointer icon stays hidden by the app. Relative
            // capture is not part of this round.
            .putBoolean("pointerCapture", false)
            // pauseKeyInterceptingWithEsc=false: Esc must reach the guest (vim, menus, htop).
            // The way back to Android is the bottom-edge navigation gesture and the power
            // button, not Esc.
            .putBoolean("pauseKeyInterceptingWithEsc", false)
            // filterOutWinkey=false: `true` drops Meta and every Meta-modified key before the
            // X server sees it, which is exactly the SUPER this round is about.
            .putBoolean("filterOutWinkey", false)
            // enableAccessibilityServiceAutomatically=false: our own code enables the service
            // (launch/KeyCapture.kt), so the shared accessibility list is merged in one
            // unit-tested place instead of being overwritten by the submodule.
            .putBoolean("enableAccessibilityServiceAutomatically", false)
            // hardwareKbdScancodesWorkaround=false: intercept hardware keys before the IME so no
            // input method can swallow SUPER. This is the single most likely typing regression
            // (upstream issue 635) — if K4's typing test fails, set this back to `true` first.
            .putBoolean("hardwareKbdScancodesWorkaround", false)
            // Raw fallback for standalone X input. During a desktop session ImeBridge
            // supplies a composing connection and delivers Unicode directly to the inner desktop.
            .putBoolean("enforceCharBasedInput", true)
            // Immersive sticky fullscreen — keeps Android nav bar hidden so bottom-edge
            // swipes go to phosh instead of being consumed by the Android home gesture.
            .putBoolean("fullscreen", true)
            // hideCutout=false keeps the window clear of a display cutout in every
            // rotation, so the host needs no top gap. adjustHeightForEK stays
            // false: it changes the layout only after the X client connects,
            // which would resize the root on every launch.
            .putBoolean("hideCutout", false)
            .putBoolean("adjustHeightForEK", false)
            .apply()

        // Phase 5: Start X11 server, then proot, then launch display activity
        statusText.text = getString(R.string.starting_desktop)

        // Termux:X11's KeyInterceptor accessibility service is the only component in front of
        // Android 16's own Meta handling (r4-input K2): without it a Meta press opens the app
        // drawer and Meta+Tab / Meta+Esc become recents and back before the X server ever sees
        // them, so SUPER never reaches Hyprland. Our code enables it — not the submodule's
        // LoriePreferences switch — so the shared accessibility list is merged instead of
        // overwritten. No grant, or a refused write, is a log line: the desktop then runs with
        // Android's key handling exactly as before.
        val keyCapture = withContext(Dispatchers.IO) { KeyCapture.enable(this@LauncherActivity) }
        logLaunch("key-capture ${keyCapture.detail}")

        // Start the Termux:X11 server
        val tmpDir = File(prefixDir, "tmp")
        tmpDir.mkdirs()
        File(tmpDir, ".X11-unix").mkdirs()
        // One wipe for the whole session, before the X server and the service
        // start so nothing can recreate the paths behind our back: the guest's
        // XDG_RUNTIME_DIR (nothing in it survives a session), stale proot
        // sockets from killed sessions, and the previous run's X/Wayland
        // sockets. Logs stay — they are the only evidence after a failed
        // start. ProotService no longer wipes anything itself.
        // A second bootstrap in this process keeps the live server's socket and
        // lock (xServerStarted): they are not stale, they are in use.
        SessionPrep(tmpDir).prepare(keepXServer = xServerStarted).forEach {
            android.util.Log.i("Phoshdroid", "launch: removed stale $it")
        }
        // The predicted X root size, decided above with the Termux:X11 preferences (halved on
        // the software half-resolution path). ProotService needs the same numbers for the
        // guest's OMARCHY_OUTPUT_* env.
        val launchWidth = geometry.width
        val launchHeight = geometry.height

        if (xServerStarted) {
            logLaunch("restart-in-process")
        } else {
            startXServer(rootfsDir, prefixDir, tmpDir)
        }

        // Wait for the socket on both paths: after a restart the live server's
        // socket must still be there, and this line is the evidence.
        withContext(Dispatchers.IO) {
            val socketFile = File(prefixDir, "tmp/.X11-unix/X0")
            val wait = X11SocketWaiter.waitUntilConnectable(socketFile)
            android.util.Log.e(
                "Phoshdroid",
                "X11 socket connectable: ${wait.connectable} (exists=${socketFile.exists()}, attempts=${wait.attempts}, ${wait.elapsedMs}ms)",
            )
            logLaunch(
                "x11-socket exists=${socketFile.exists()} connectable=${wait.connectable} " +
                    "attempts=${wait.attempts} waitMs=${wait.elapsedMs}",
            )
        }

        // Start the guest while the user still sees this loading screen
        // (logo + "Starting desktop…").
        android.util.Log.e("Phoshdroid", "Starting ProotService...")
        // a2/r13: the guest UI mode for this session, written before start.sh reads it
        // (omdroid-ui.sh runs once per session). The rule is keyboard + panel size
        // (UiModePolicy): a docked monitor alone no longer writes desktop, so a
        // foldable's cover screen cannot land in desktop layout. Display selection
        // and scaling stay display-only. The pin rule lives in UiMode: a pinned
        // mode is never overwritten.
        val ui =
            UiModeFile(rootfsDir).apply(
                keyboard = dock.keyboard,
                diagonalInches = dock.builtinDiagonalInches,
                thresholdInches = sessionPrefs.uiModeThreshold,
            )
        logLaunch(
            "ui ${ui.effective} ${if (ui.written != null) "written" else "kept"} (${ui.reason}) " +
                "kb=${if (dock.keyboard) 1 else 0} " +
                "in=${UiModePolicy.formatInches(dock.builtinDiagonalInches)} " +
                "thr=${UiModePolicy.formatInches(sessionPrefs.uiModeThreshold)} " +
                "mouse=${if (dock.mouse) 1 else 0}",
        )
        // The scale of the display the desktop will be on (a3) unless the user chose one
        // (contract section 4). Software half resolution keeps the same desktop and runs the
        // guest at scale 1 (SoftwareResolution), so OMARCHY_SCALE, this file and the Xlorie
        // preferences all carry the decision taken above.
        val sessionScale = sessionDisplay.guestScale
        // F6: the same number goes into the guest's live scale file, so the watcher's
        // baseline is what monitors.lua uses at start and only a later dock change moves it.
        val scaleOutcome =
            try {
                UiScaleFile(rootfsDir).apply(sessionScale)
            } catch (e: Exception) {
                null
            }
        logLaunch(
            "ui-scale $sessionScale half=${sessionDisplay.halfResolution} " +
                "${if (scaleOutcome?.written == true) "written" else "kept"}",
        )
        val launchStartedAtMs = System.currentTimeMillis()
        ProotService.start(
            this,
            launchWidth,
            launchHeight,
            sessionScale,
            dock.launchDisplayId,
            sessionRefreshMhz,
        )
        logLaunch("session-started")
        statusText.text = getString(R.string.starting_desktop)

        // Hand over only once the guest is actually drawn (contract section 2):
        // the ready marker, or the fallback for a guest image that has no marker
        // writer. The old probe treated any `hypr/<instance>` directory as ready,
        // so a leftover from the previous run made it return at once.
        val decision = waitForDesktopReady(File(prefixDir, "tmp/omarchy-runtime"), requireMarker)
        logLaunch("ready ${decision.reason.name.lowercase()}")
        if (!decision.ready || (requireMarker && decision.reason != ReadyReason.MARKER)) {
            // A blank display is worse than an error screen: stop the
            // half-started session, say what went wrong and let the user retry.
            // The old path handed over anyway and left the user staring at a
            // display nothing drew on.
            val reason = decision.reason.name.lowercase()
            logLaunch("failed $reason")
            runInterruptible(Dispatchers.IO) {
                if (ProotService.isDesktopRunning()) ProotService.stopAndAwait(applicationContext)
                GuestRuntimeAccess.rejectUnconfirmed(applicationContext)
            }
            // A guest that died during this launch is told by its exit code, like the ended screen.
            when (
                val screen =
                    FailedLaunch.screen(
                        decision.reason,
                        ProotService.lastExitCode,
                        ProotService.lastExitAtMs,
                        launchStartedAtMs,
                    )
            ) {
                is FailedLaunchScreen.ExitCode -> showSessionEnded(screen.code)
                is FailedLaunchScreen.NotStarted ->
                    showSessionProblem(getString(R.string.error_desktop_not_started, screen.reason))
            }
            return false
        }

        withContext(Dispatchers.IO) {
            installedDesktop.confirmBoot()
            GuestRuntimeAccess.confirmBoot(applicationContext)
        }

        // The session drew its ready marker on this tree, so the overlays it runs on
        // are good: drop their rollback copies, all but the newest applied one
        // (OverlayBackup). Never fatal: a failed prune is retried at the next ready.
        if (decision.reason == ReadyReason.MARKER) {
            withContext(Dispatchers.IO) {
                try {
                    val pruned = OverlayBackup.prune(rootfsDir, OverlayBackup.newestApplied(rootfsDir))
                    if (pruned.isNotEmpty()) logLaunch("overlay-backup pruned=${pruned.joinToString(",")}")
                } catch (e: Exception) {
                    android.util.Log.w("Phoshdroid", "launch: overlay-backup prune failed: ${e.message}", e)
                }
            }
        }

        android.util.Log.e("Phoshdroid", "Launching X11 activity...")
        // Hand over only from RESUMED. A permission dialog pauses the
        // launcher, and starting the display under it buries the dialog; when
        // that happens onResume() completes the hand-over from a foreground
        // context, which is also what Android 14+ BAL allows.
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            logLaunch("handover deferred")
            android.util.Log.i(
                "Phoshdroid",
                "bootstrap finished while not resumed; onResume will hand over",
            )
            return true
        }
        forwardToMainActivity()
        return true
    }

    /**
     * Phases 1 and 2 of a launch: the Termux prefix with its versioned host runtime, and
     * the guest image. Each is skipped when its marker is there, which is every launch but
     * the first.
     *
     * On a first start all three are unpacked, and they share no file: the guest root is
     * its own directory under the prefix, and the host runtime is beside it. So the guest
     * image, by far the longest of the three, starts first and unpacks while the host side
     * is prepared, instead of waiting behind it.
     *
     * Returns the guest root, or null when an error screen is already showing.
     */
    private suspend fun extractHostAndGuest(filesDir: File, extractor: AssetExtractor): File? = coroutineScope {
        val bootstrapDir = File(filesDir, "usr")
        // The marker is the whole readiness test: the host no longer ships a
        // compositor, so there is no weston library to check for.
        val prefixReady = File(bootstrapDir, ".extraction_complete").exists()
        val hostManifest =
            try {
                withContext(Dispatchers.IO) {
                    assets.open(HostRuntimeUpdate.MANIFEST_ASSET).use(HostRuntimeUpdate.Manifest::read)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.e("Phoshdroid", "Host runtime update failed", error)
                showError(getString(R.string.error_host_runtime_update))
                return@coroutineScope null
            }

        // Phase 2 is decided first so that it can run beside phase 1. The guest goes
        // directly into proot's expected location: the old "extract to files/rootfs/, then
        // rename-move" layout left a half-populated rootfs when the process was killed
        // between the two steps.
        withContext(Dispatchers.IO) { GuestRuntimeAccess.rejectUnconfirmed(applicationContext) }
        val rootfsDir = GuestRuntimeAccess.selectedRoot(this@LauncherActivity)
        var guestImage: Deferred<Boolean>? = null
        if (!File(rootfsDir, ".extraction_complete").exists()) {
            showProgress(getString(R.string.extracting_rootfs))

            // On a first start the prefix and the host runtime are written while the image
            // unpacks, so their space is asked for up front too: the bootstrap twice.
            val hostBytes = if (prefixReady) 0L else 2 * hostManifest.expandedBytes + 64L * 1024 * 1024
            val availableBytes = StatFs(filesDir.absolutePath).availableBytes
            // The Omarchy guest is ~900 MB as a zstd asset and ~3.4 GB extracted;
            // the required free space is a per-flavour BuildConfig value because an
            // agent APK ships a much smaller guest than the desktop one.
            val requiredBytes = BuildConfig.GUEST_IMAGE_REQUIRED_BYTES + hostBytes
            if (availableBytes < requiredBytes) {
                showError(
                    getString(
                        R.string.error_no_space,
                        formatSize(requiredBytes),
                        formatSize(availableBytes),
                    ),
                )
                return@coroutineScope null
            }

            progressBar.isIndeterminate = true
            rootfsDir.mkdirs()
            // Clean up any leftover staging dir from older APK versions that
            // used the two-phase layout, plus the pmOS guest from the Phosh
            // build, so we reclaim that disk space.
            withContext(Dispatchers.IO) {
                File(filesDir, "rootfs").deleteRecursively()
                File(bootstrapDir, "var/lib/proot-distro/installed-rootfs/postmarketos").deleteRecursively()
            }
            // GUEST_IMAGE_ASSET is rootfs.bin in every flavour that has desktop
            // mode (the tensorfold APK removes LauncherActivity from its manifest).
            guestImage =
                async(Dispatchers.IO) {
                    GuestRuntimeAccess.prepareFreshRoot(this@LauncherActivity, rootfsDir, hostBytes)
                }
        }

        // Phase 1: the Termux prefix.
        if (!prefixReady) {
            if (guestImage == null) {
                showProgress(getString(R.string.extracting_termux))
                progressBar.isIndeterminate = true
            }
            val extracted =
                withContext(Dispatchers.IO) {
                    GuestImageInstaller.installFresh(
                        bootstrapDir, GuestImage("bootstrap.bin", BuildConfig.VERSION_CODE.toLong()),
                        { assets.open("bootstrap.bin") }, extractor,
                    )
                }
            if (!extracted) {
                showError("Failed to extract Termux environment.")
                return@coroutineScope null
            }
        }
        logLaunch("prefix-extracted already=$prefixReady")
        // The prefix contains user guest roots. Update managed host binaries in
        // a separate versioned directory instead of extracting over that tree.
        try {
            withContext(Dispatchers.IO) {
                HostRuntimeUpdate(File(filesDir, "host-runtime")).prepare(hostManifest, { assets.open("bootstrap.bin") }) { input, target ->
                    GuestImageInstaller.installFresh(
                        target, GuestImage("bootstrap.bin", BuildConfig.VERSION_CODE.toLong()),
                        { input }, extractor,
                    )
                }
                logLaunch("host-runtime-ready ${hostManifest.sha256.take(12)}")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            android.util.Log.e("Phoshdroid", "Host runtime update failed", error)
            showError(getString(R.string.error_host_runtime_update))
            return@coroutineScope null
        }
        // Create symlinks from prefix/bin to native lib dir binaries
        // (native lib dir is the only place Android allows exec)
        val nativeLibDir = applicationInfo.nativeLibraryDir
        withContext(Dispatchers.IO) {
            val binDir = File(bootstrapDir, "bin")
            binDir.mkdirs()
            mapOf("bash" to "libbash.so", "proot" to "libproot.so").forEach { (name, soName) ->
                val link = File(binDir, name)
                val target = File(nativeLibDir, soName)
                if (target.exists() && !link.exists()) {
                    Runtime.getRuntime().exec(arrayOf("ln", "-sf", target.absolutePath, link.absolutePath)).waitFor()
                }
            }
        }

        if (guestImage != null && !guestImage.await()) {
            showError("Failed to extract the guest image.")
            return@coroutineScope null
        }
        logLaunch("rootfs-extracted")
        rootfsDir
    }

    /** A native overlay failure is fatal: running mixed ABI files is not a fallback. */
    private fun installGuestPayload(root: File, requireCurrentDesktop: Boolean = false): DesktopUpdate {
        val update = DesktopUpdate(root)
        val manifest = assets.open("desktop.properties").use(DesktopUpdate.Manifest::read)
        val changed = update.install(manifest) { assets.open("desktop.bin") }
        // A migrated package cohort must boot its matching desktop. A regular
        // desktop-only update retains the established prior-desktop fallback.
        if (requireCurrentDesktop) check(!update.isRejected(manifest)) { "The desktop payload failed its previous boot" }
        // The downloaded overlay (docs/omarchy/overlay-ota.md) when it is verified and of a higher generation than this
        // APK, otherwise the APK's own; either way the same GuestOverlay.sync writes it.
        val synced = OverlayOta.syncGuest(applicationContext, root)
        logLaunch(
            "desktop-update version=${manifest.version} changed=$changed overlay=${synced.changed.size} " +
                "overlay-source=${synced.origin}",
        )
        return update
    }

    /**
     * Starts the in-process X server (Xlorie). Runs at most once per process:
     * the server lives here, and a second instance on :0 would fight the first
     * for the socket. The caller checks [xServerStarted] and skips the whole
     * block — env, class load, thread — on a later bootstrap.
     */
    private fun startXServer(
        rootfsDir: File,
        prefixDir: String,
        tmpDir: File,
    ) {
        try {
            Os.setenv("TMPDIR", tmpDir.absolutePath, true)
            Os.setenv("TERMUX_X11_OVERRIDE_PACKAGE", packageName, true)
            // XKB keyboard config. Lorie's JNI exits the process when this is
            // unset. Both build trees ship /usr/share/X11/xkb as an absolute
            // symlink into their own namespace (/usr/share/xkeyboard-config-2),
            // which is a broken link from the app side, so the real directory
            // is passed instead.
            val xkbCandidates =
                listOf(
                    File(rootfsDir, "usr/share/xkeyboard-config-2"),
                    File(prefixDir, "share/xkeyboard-config-2"),
                    File(rootfsDir, "usr/share/X11/xkb"),
                    File(prefixDir, "share/X11/xkb"),
                )
            val xkbDir = xkbCandidates.firstOrNull { it.isDirectory }
            if (xkbDir != null) {
                Os.setenv("XKB_CONFIG_ROOT", xkbDir.absolutePath, true)
                android.util.Log.i("Phoshdroid", "XKB_CONFIG_ROOT=${xkbDir.absolutePath}")
            } else {
                android.util.Log.e(
                    "Phoshdroid",
                    "no XKB config root found: ${xkbCandidates.joinToString { it.absolutePath }}",
                )
            }
            // Tell the X server to boot at the real device size so its initial
            // root matches the surface. One prediction feeds XLORIE_WIDTH/HEIGHT,
            // the guest's OMARCHY_OUTPUT_* hint and MainActivity's bottom margin
            // (contract section 1), so no resize happens at hand-over.
            if (geometry.width > 0 && geometry.height > 0) {
                Os.setenv("XLORIE_WIDTH", geometry.width.toString(), true)
                Os.setenv("XLORIE_HEIGHT", geometry.height.toString(), true)
                android.util.Log.i(
                    "Phoshdroid",
                    "XLORIE geometry: ${geometry.width}x${geometry.height} " +
                        "(window ${winWidth}x$winHeight, bottom gap ${geometry.bottomGap})",
                )
            } else {
                android.util.Log.e(
                    "Phoshdroid",
                    "Could not determine display size; the X root will follow the surface",
                )
            }
            android.util.Log.e("Phoshdroid", "=== Phase 5: About to start X11 server ===")

            // First test: can we even load the CmdEntryPoint class?
            val cls = Class.forName("com.termux.x11.CmdEntryPoint")
            android.util.Log.e("Phoshdroid", "CmdEntryPoint class loaded OK: ${cls.name}")

            // Start X11 server with full constructor + Looper (needed for work queue)
            Thread({
                android.os.Looper.prepare()
                try {
                    com.termux.x11.CmdEntryPoint.startEmbedded(applicationContext, arrayOf(":0"))
                    android.util.Log.e("Phoshdroid", "X11 server running with Looper")
                    android.os.Looper.loop() // Keep alive for work queue processing
                } catch (e: Throwable) {
                    android.util.Log.e("Phoshdroid", "X11 server error: ${e.message}", e)
                }
            }, "X11Server").start()
            xServerStarted = true
        } catch (e: Throwable) {
            android.util.Log.e("Phoshdroid", "X11 setup failed", e)
        }
    }

    /**
     * Waits for the guest to report the desktop as drawn (contract section 2):
     * the `omarchy-ready` marker, or — for a guest image that has no marker
     * writer — a `hypr/<instance>` directory that has existed for 25 s. Gives
     * up at once when the session dies, and after 120 s regardless. The rule
     * itself is the pure [LaunchReadiness.decide].
     */
    private suspend fun waitForDesktopReady(runtimeDir: File, requireMarker: Boolean = false): ReadyDecision.Done =
        withContext(Dispatchers.IO) {
            val marker = File(runtimeDir, "omarchy-ready")
            val hyprDir = File(runtimeDir, "hypr")
            val startedAt = SystemClock.elapsedRealtime()
            var instanceFirstSeen: Long? = null
            var decision: ReadyDecision = ReadyDecision.Waiting
            while (decision is ReadyDecision.Waiting) {
                val instance = hyprDir.listFiles()?.firstOrNull { it.isDirectory }
                if (instance != null && instanceFirstSeen == null) {
                    instanceFirstSeen = SystemClock.elapsedRealtime()
                }
                val now = SystemClock.elapsedRealtime()
                decision =
                    LaunchReadiness.decide(
                        markerPresent = marker.exists(),
                        instanceDirAgeMs = instanceFirstSeen?.let { now - it },
                        elapsedMs = now - startedAt,
                        sessionAlive = ProotService.isDesktopRunning(),
                        requireMarker = requireMarker,
                    )
                // Retain the old polling bound for session death, old images
                // and devices where inotify is unavailable. An event wakes early.
                if (decision is ReadyDecision.Waiting) ProotService.awaitReadyEvent(200)
            }
            decision as ReadyDecision.Done
        }

    /** One line per launch phase; the contract's log section reads these. */
    private fun logLaunch(phase: String) {
        android.util.Log.i("Phoshdroid", "launch: $phase ${SystemClock.elapsedRealtime() - createdAtMs}ms")
    }

    /**
     * Reads and clears the `session_ended` extra. One shot: a later icon tap
     * must fall through to the START path, not replay the ended screen.
     */
    private fun consumeSessionEnded(intent: Intent?): Int? {
        if (intent == null || !intent.getBooleanExtra(EXTRA_SESSION_ENDED, false)) return null
        val exitCode = intent.getIntExtra(EXTRA_SESSION_EXIT_CODE, -1)
        intent.removeExtra(EXTRA_SESSION_ENDED)
        intent.removeExtra(EXTRA_SESSION_EXIT_CODE)
        return exitCode
    }

    /** Reads and clears the `session_restart` extra, one shot like [consumeSessionEnded]. */
    private fun consumeSessionRestart(intent: Intent?): Boolean {
        if (intent == null || !intent.getBooleanExtra(EXTRA_SESSION_RESTART, false)) return false
        intent.removeExtra(EXTRA_SESSION_RESTART)
        return true
    }

    /**
     * The guest exited on its own: show why, with the session log's tail, and
     * wait for Start again. Never starts a session — the launcher decides that,
     * and the decision for this screen is the user's.
     */
    private fun showSessionEnded(exitCode: Int) {
        logLaunch("ended-screen exit=$exitCode")
        val headline =
            if (exitCode == 0) {
                getString(R.string.error_session_ended)
            } else {
                getString(R.string.error_session_stopped_unexpectedly, exitCode)
            }
        showSessionProblem(headline)
    }

    /** Error view for a failed launch: the headline, the log tail and Start again. */
    private fun showSessionProblem(headline: String) {
        val tail = sessionLogTail(SESSION_LOG_TAIL_LINES)
        showError(if (tail.isEmpty()) headline else "$headline\n\n$tail", copyable = true)
        startAgainButton.visibility = View.VISIBLE
    }

    /**
     * The last [lines] lines of the guest session log. Read streaming so a
     * long-running session's log does not have to fit in memory; missing or
     * unreadable means an empty tail, never a failed error screen.
     */
    private fun sessionLogTail(lines: Int): String =
        try {
            val log = File(applicationContext.filesDir, "usr/tmp/omarchy-session.log")
            if (!log.isFile) {
                ""
            } else {
                val tail = ArrayDeque<String>()
                log.bufferedReader().useLines { sequence ->
                    sequence.forEach { line ->
                        if (tail.size == lines) tail.removeFirst()
                        tail.addLast(line)
                    }
                }
                tail.joinToString("\n")
            }
        } catch (e: Exception) {
            "could not read the session log: ${e.message}"
        }

    private fun showProgress(message: String) {
        statusText.visibility = View.VISIBLE
        statusText.text = message
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        errorText.visibility = View.GONE
    }

    private fun showError(
        message: String,
        copyable: Boolean = false,
    ) {
        statusText.visibility = View.GONE
        progressBar.visibility = View.GONE
        errorText.visibility = View.VISIBLE
        errorText.text = message

        if (copyable) {
            errorText.setOnClickListener {
                val clipboard = getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText("Omdroid Error", message))
                Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
            }
        } else {
            errorText.setOnClickListener(null)
        }
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024 * 1024)
        return if (mb > 1024) "${mb / 1024} GB" else "$mb MB"
    }

    companion object {
        const val ACTION_SETTINGS = "com.phoshdroid.app.SETTINGS"

        // One switch shared by LauncherActivity and DisplayShiftMonitor: by
        // default a display size change is only recorded, because the guest
        // follows the X root (contract section 3) and a restart would destroy
        // the user's open apps. Flip this only if a device round shows the
        // guest cannot follow a live size change.
        const val RESTART_SESSION_ON_DISPLAY_SHIFT = false

        private const val DISPLAY_STATE_PREFS = "phoshdroid_display_state"

        /** Extras the service sets when the guest exited on its own. */
        const val EXTRA_SESSION_ENDED = "session_ended"
        const val EXTRA_SESSION_EXIT_CODE = "session_exit_code"

        /** Set by the service after a guest `restart` request: start a fresh session. */
        const val EXTRA_SESSION_RESTART = "session_restart"

        /** Lines of `<prefix>/tmp/omarchy-session.log` shown under an error. */
        private const val SESSION_LOG_TAIL_LINES = 20

        // Per-process flag: true once desktop bootstrap() has run to completion.
        // Cleared whenever the desktop session ends, is replaced by another kind,
        // or a new bootstrap begins; also resets when the process is killed.
        @Volatile
        private var bootstrapCompleted = false

        // Per-process flag: set while bootstrap() is actively running so a
        // second onCreate in the same process (e.g. user re-tapping the icon
        // while the first bootstrap is still in waitForPhoshReady) doesn't
        // kick off a concurrent second bootstrap and wipe the first's sockets.
        @Volatile
        private var bootstrapInProgress = false

        // Per-process flag: the X server lives in this process and is started at
        // most once. A later bootstrap reuses it instead of wiping its socket and
        // starting a second server on :0.
        @Volatile
        private var xServerStarted = false

        /**
         * Clears the desktop bootstrap-completed flag when the desktop session ends
         * or is replaced, so a later launch starts cleanly instead of forwarding to
         * a blank X11 surface.
         */
        fun clearDesktopBootstrapCompleted() {
            bootstrapCompleted = false
        }

        /**
         * Read-only view of bootstrapInProgress for DisplayShiftMonitor.
         * Lives here rather than in the monitor because the same flag also
         * gates the duplicate-bootstrap branch of onCreate.
         */
        fun bootstrapInProgressForMonitor(): Boolean = bootstrapInProgress
    }
}
