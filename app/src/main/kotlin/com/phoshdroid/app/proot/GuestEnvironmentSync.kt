package com.phoshdroid.app.proot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import com.phoshdroid.app.launch.GuestTimezone
import java.io.File
import java.util.TimeZone

/**
 * Keeps the running guest's `/etc/resolv.conf` and `/etc/localtime` aligned with Android across
 * network handoffs (Wi-Fi <-> cellular), VPN toggles and time-zone changes.
 *
 * Pure event-driven observers: zero polling. Network callbacks coalesce over [DEBOUNCE_MS] on a
 * dedicated background [HandlerThread] so a Wi-Fi/cellular or VPN transition produces a single
 * atomic write, and glibc picks up the updated `/etc/resolv.conf` on the next lookup without
 * restarting the Linux session.
 */
class GuestEnvironmentSync(
    private val context: Context,
    private val guestRoot: File,
    private val log: (String) -> Unit,
) {
    private val state =
        GuestEnvironmentUpdater(
            syncDns = {
                val dns = GuestResolver.systemDns(context.getSystemService(ConnectivityManager::class.java))
                val updated = GuestResolver.syncFile(guestRoot, dns)
                if (updated) log("dns: updated resolv.conf (network=${dns.size})")
                updated
            },
            syncTimezone = {
                val zoneId = TimeZone.getDefault().id
                val updated = GuestTimezone.sync(guestRoot, zoneId)
                if (updated) log("timezone: updated guest localtime ($zoneId)")
                updated
            },
            onError = { phase, error ->
                log("env-sync: $phase failed: ${error.message}")
            },
        )

    @Volatile private var running = false
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var networkRegistered = false
    private var timezoneRegistered = false

    private val syncDnsTask =
        Runnable {
            if (!running) return@Runnable
            state.runDnsSync()
        }

    private val syncTimezoneTask =
        Runnable {
            if (!running) return@Runnable
            state.runTimezoneSync()
        }

    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleDnsSync()

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: LinkProperties,
            ) = scheduleDnsSync()

            override fun onLost(network: Network) = scheduleDnsSync()
        }

    private val timezoneReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (intent.action == Intent.ACTION_TIMEZONE_CHANGED) {
                    scheduleTimezoneSync()
                }
            }
        }

    /**
     * Performs the initial synchronous DNS and time-zone sync before proot starts, then attaches
     * live host listeners for the remainder of the session.
     */
    @Synchronized fun start() {
        if (running) return
        state.runDnsSync()
        state.runTimezoneSync()

        running = true
        val thread = HandlerThread("GuestEnvSync").apply {
            isDaemon = true
            start()
        }
        val handler = Handler(thread.looper)
        workerThread = thread
        workerHandler = handler

        try {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            if (connectivity != null) {
                connectivity.registerDefaultNetworkCallback(networkCallback, handler)
                networkRegistered = true
            }
        } catch (error: Exception) {
            log("env-sync: could not watch default network: ${error.message}")
        }

        try {
            val filter = IntentFilter(Intent.ACTION_TIMEZONE_CHANGED)
            ContextCompat.registerReceiver(
                context,
                timezoneReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            timezoneRegistered = true
        } catch (error: Exception) {
            log("env-sync: could not watch time zone changes: ${error.message}")
        }
    }

    /** Non-blocking teardown safe to call from the main thread on service stop/destroy. */
    @Synchronized fun stop() {
        if (!running && workerThread == null) return
        running = false
        if (networkRegistered) {
            networkRegistered = false
            runCatching {
                context.getSystemService(ConnectivityManager::class.java)
                    ?.unregisterNetworkCallback(networkCallback)
            }
        }
        if (timezoneRegistered) {
            timezoneRegistered = false
            runCatching { context.unregisterReceiver(timezoneReceiver) }
        }
        workerHandler?.removeCallbacksAndMessages(null)
        workerHandler = null
        workerThread?.quitSafely()
        workerThread = null
    }

    private fun scheduleDnsSync() {
        if (!running) return
        val handler = workerHandler ?: return
        handler.removeCallbacks(syncDnsTask)
        handler.postDelayed(syncDnsTask, DEBOUNCE_MS)
    }

    private fun scheduleTimezoneSync() {
        if (!running) return
        val handler = workerHandler ?: return
        handler.removeCallbacks(syncTimezoneTask)
        handler.post(syncTimezoneTask)
    }

    companion object {
        /** Coalesces Wi-Fi/cellular/VPN transition callback bursts into one atomic file replace. */
        const val DEBOUNCE_MS = 500L
    }
}

/**
 * Pure JVM-testable execution and error-isolation layer behind [GuestEnvironmentSync].
 * A failure in one sync step is logged and never prevents the other step or session start.
 */
internal class GuestEnvironmentUpdater(
    private val syncDns: () -> Boolean,
    private val syncTimezone: () -> Boolean,
    private val onError: (String, Exception) -> Unit,
) {
    fun runDnsSync(): Boolean =
        try {
            syncDns()
        } catch (error: Exception) {
            onError("dns", error)
            false
        }

    fun runTimezoneSync(): Boolean =
        try {
            syncTimezone()
        } catch (error: Exception) {
            onError("timezone", error)
            false
        }
}
