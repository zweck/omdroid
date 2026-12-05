package com.phoshdroid.app

import android.app.Application
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.phoshdroid.app.launch.DisplayLaunch
import com.phoshdroid.app.launch.DockState
import com.phoshdroid.app.launch.DockStatus
import com.phoshdroid.app.launch.DockStatusReader
import com.phoshdroid.app.launch.UiModeFile
import com.phoshdroid.app.launch.UiModePolicy
import com.phoshdroid.app.launch.UiScale
import com.phoshdroid.app.launch.UiScaleFile
import com.phoshdroid.app.settings.PhoshdroidPreferences
import com.phoshdroid.app.proot.ProotService
import java.io.File

/**
 * Process-level dock edge (a1/a2/a4/a7): one `dock:` line per change, the guest's
 * UI mode file, and — when a session is already running — the X activity
 * re-launched onto the monitor.
 *
 * A `DisplayManager.DisplayListener` and an `InputManager.InputDeviceListener`
 * registered for the application's lifetime, so a monitor or a physical keyboard
 * and pointer appearing or disappearing is noticed while the X activity is on
 * top (the launcher's own lifecycle callbacks never fire then). Display changes
 * that keep the same shape (refresh rate, HDR, rotation of the phone) are
 * filtered by [signature]; the rest are debounced, because plugging a monitor or
 * keyboard case in produces bursts of add/change events.
 *
 * Only display changes move the session or rewrite `ui-scale`; an input-only or
 * built-in-panel change (attaching a keyboard, folding the phone) updates only the
 * guest's UI mode file, which the guest's `omarchy-watch.py` applies live by
 * restarting only the shell.
 *
 * The registration call itself only records and logs the state: the launcher owns
 * the launch decision, and re-launching the X activity on a process start would
 * fight it.
 */
class DockMonitor(
    private val app: Application,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var last: DockStatus? = null
    private var signature: String? = null
    private var lastInputsDump: String? = null

    private val pending = Runnable { evaluate("change") }

    private val displayListener =
        object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = schedule()

            override fun onDisplayRemoved(displayId: Int) = schedule()

            override fun onDisplayChanged(displayId: Int) = schedule()
        }

    private val inputListener =
        object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) = schedule()

            override fun onInputDeviceRemoved(deviceId: Int) = schedule()

            override fun onInputDeviceChanged(deviceId: Int) = schedule()
        }

    fun register() {
        if (registered) return
        val displayManager =
            try {
                app.getSystemService(DisplayManager::class.java)
            } catch (e: Exception) {
                null
            }
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, handler)
        }
        val inputManager =
            try {
                app.getSystemService(InputManager::class.java)
            } catch (e: Exception) {
                null
            }
        if (inputManager != null) {
            try {
                inputManager.registerInputDeviceListener(inputListener, handler)
            } catch (e: Exception) {
                Log.w(TAG, "dock: input listener registration failed: ${e.message}")
            }
        }
        if (displayManager != null || inputManager != null) {
            registered = true
        }
        evaluate("start")
    }

    /** Re-reads the dock state now; safe to call from anywhere on the main thread. */
    fun evaluate(reason: String) {
        val status =
            try {
                DockStatusReader.read(app)
            } catch (e: Exception) {
                Log.w(TAG, "dock: state unreadable: ${e.message}")
                return
            }
        val previous = last
        val first = previous == null
        val displayChanged = previous != null && displaySignatureOf(previous) != displaySignatureOf(status)
        val changed = signature != signatureOf(status)
        val inputsDump = DockStatusReader.describeInputs(app)
        val inputsChanged = inputsDump != lastInputsDump
        last = status
        signature = signatureOf(status)
        lastInputsDump = inputsDump
        if (!first && !changed) {
            if (inputsChanged) {
                Log.i(TAG, "dock: inputs $inputsDump ($reason)")
            }
            return
        }
        Log.i(TAG, DockState.logLine(status) + if (reason == "start") "" else " ($reason)")
        Log.i(TAG, "dock: inputs $inputsDump")
        react(status, relaunch = !first, displayChanged = first || displayChanged)
    }

    /** The dock state as last observed, or a fresh read when nothing was observed yet. */
    fun status(): DockStatus = last ?: DockStatusReader.read(app)

    private fun schedule() {
        handler.removeCallbacks(pending)
        handler.postDelayed(pending, DEBOUNCE_MS)
    }

    /**
     * [relaunch] is false for the first observation of a process: the launcher is
     * about to decide the launch itself and must not be raced. [displayChanged] is
     * true on first observation and whenever the display shape changed; an input-only
     * change rewrites only the UI mode file (which the guest watcher applies live by
     * restarting the shell alone) without rewriting `ui-scale` or moving the session.
     */
    private fun react(
        status: DockStatus,
        relaunch: Boolean,
        displayChanged: Boolean,
    ) {
        // F6: the scale first, then the mode, so a guest that reacts to the mode change
        // already finds the scale of the same display and restarts its shell once.
        if (displayChanged) {
            applyUiScale(status)
        }
        applyUiMode(status)

        if (!relaunch || !displayChanged) return
        if (!ProotService.isDesktopRunning()) return
        if (status.docked) {
            moveSession(status)
        } else {
            // The display is gone; Android migrates its windows to the default
            // display itself. Do not re-launch: that would steal focus from
            // whatever the user is doing on the phone.
            Log.i(TAG, "dock: monitor gone, the session follows to the default display")
        }
    }

    /** a2/b2/r13: the guest's `~/.config/omdroid/ui` for the current keyboard and panel, with the pin rule. */
    private fun applyUiMode(status: DockStatus) {
        val rootfs = guestRootfs()
        if (rootfs == null) {
            Log.i(TAG, "dock: ui not written, no guest rootfs yet")
            return
        }
        val diagonal = status.builtinDiagonalInches
        val threshold =
            try {
                PhoshdroidPreferences(app).uiModeThreshold
            } catch (e: Exception) {
                UiModePolicy.DEFAULT_THRESHOLD_INCHES
            }
        val outcome =
            try {
                UiModeFile(rootfs).apply(
                    keyboard = status.keyboard,
                    diagonalInches = diagonal,
                    thresholdInches = threshold,
                )
            } catch (e: Exception) {
                Log.w(TAG, "dock: ui write failed: ${e.message}")
                return
            }
        val verb = if (outcome.written != null) "written" else "kept"
        // kb/in/thr are the measurement the rule used: a device log alone has to
        // show whether the fold reports a cover-sized or inner-sized diagonal.
        Log.i(
            TAG,
            "dock: ui ${outcome.effective} $verb (${outcome.reason}) " +
                "kb=${if (status.keyboard) 1 else 0} " +
                "in=${UiModePolicy.formatInches(diagonal)} " +
                "thr=${UiModePolicy.formatInches(threshold)} " +
                "mouse=${if (status.mouse) 1 else 0}",
        )
    }

    /**
     * F6: the UI scale for the display the desktop is on now, next to the mode file.
     * The user's `ui_scale` setting wins (UiScale.resolve), else the display's own
     * density and shorter edge. The guest watcher applies it live.
     */
    private fun applyUiScale(status: DockStatus) {
        val rootfs = guestRootfs() ?: return
        val target = if (status.docked) status.display else status.builtin
        val scale =
            UiScale.forDisplay(
                try {
                    PhoshdroidPreferences(app).uiScale
                } catch (e: Exception) {
                    null
                },
                target,
            )
        if (scale == null) {
            Log.i(TAG, "dock: ui-scale not written, display unreadable")
            return
        }
        val outcome =
            try {
                UiScaleFile(rootfs).apply(scale)
            } catch (e: Exception) {
                Log.w(TAG, "dock: ui-scale write failed: ${e.message}")
                return
            }
        val on = target?.let { " display=${it.id} ${it.width}x${it.height}@${it.densityDpi}" } ?: ""
        Log.i(TAG, "dock: ui-scale $scale ${if (outcome.written) "written" else "kept"}$on")
    }

    /** a4: put the already-running X activity on the monitor. */
    private fun moveSession(status: DockStatus) {
        val displayId =
            status.launchDisplayId ?: run {
                Log.i(TAG, "dock: display ${status.displayId} is private; open Omdroid on it instead")
                return
            }
        val intent =
            Intent()
                .setClassName(app, X_ACTIVITY)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra("phoshdroid_top_padding_px", 0)
                .putExtra("phoshdroid_bottom_padding_px", 0)
        try {
            val onDisplay = DisplayLaunch.start(app, intent, displayId)
            Log.i(
                TAG,
                if (onDisplay) {
                    "dock: session asked onto display $displayId"
                } else {
                    "dock: session launch fell back to the default display"
                },
            )
        } catch (e: Exception) {
            // No visible window of ours (BAL refusal, or the activity is gone):
            // tapping the icon on the monitor opens it there instead.
            Log.w(TAG, "dock: could not move the session: ${e.message}")
        }
    }

    private fun guestRootfs(): File? {
        return com.phoshdroid.app.launch.GuestRuntimeAccess.availableRoot(app)
    }

    private fun displaySignatureOf(status: DockStatus): String =
        listOf(
            status.docked,
            status.displayId,
            status.launchDisplayId,
            status.display?.width,
            status.display?.height,
            status.display?.densityDpi,
        ).joinToString("|")

    private fun signatureOf(status: DockStatus): String =
        "${displaySignatureOf(status)}|${status.keyboard}|${status.mouse}|${builtinSignatureOf(status)}"

    /**
     * The built-in panel's own shape. A fold's cover/inner swap changes it even
     * when Android reports no external display, and the UI mode rule measures
     * exactly this panel — without it in the signature a fold would be ignored.
     */
    private fun builtinSignatureOf(status: DockStatus): String =
        status.builtin?.let { "${it.id}:${it.width}x${it.height}@${it.densityDpi}:${it.xdpi}x${it.ydpi}" } ?: "-"

    companion object {
        private const val TAG = "Phoshdroid"
        private const val DEBOUNCE_MS = 400L
        private const val X_ACTIVITY = "com.termux.x11.MainActivity"

        /** Set by [register]; guards a second registration in the same process. */
        @Volatile
        private var registered = false
    }
}
