package com.phoshdroid.app.agent

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.StatFs
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.phoshdroid.app.PhoshdroidApp
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The app half of the agent's `device` tool.
 *
 * The guest proxy connects to the abstract AF_UNIX socket named in
 * `<runtime>/omdroid-device-endpoint`, sends one length-prefixed JSON frame and waits for one
 * reply frame: `{"v":1,"id":"...","action":"...","args":{...}}` in,
 * `{"v":1,"id":"...","ok":true,"result":{...}}` or
 * `{"v":1,"id":"...","ok":false,"error":"<code>","message":"..."}` out. Abstract sockets cross
 * the PRoot pathname boundary and kernel peer credentials, not possession of the random name,
 * are what restrict the endpoint to this app's uid -- the same transport as
 * [com.phoshdroid.app.ime.ImeBridge].
 *
 * A connection carries exactly one request, so a lost socket costs one action. The action table
 * and every argument rule live in [DeviceActions]; this class only executes an accepted call,
 * on the main thread, because every Android API here wants one.
 */
class DeviceBridge(
    private val activity: Activity,
    private val context: Context,
) {
    private class DeviceFailure(
        val code: String,
        message: String,
        val extra: JSONObject? = null,
    ) : Exception(message)

    private val main = Handler(Looper.getMainLooper())
    private val endpointName = "omdroid.device.${Process.myUid()}.${UUID.randomUUID()}"
    private val notificationId = AtomicInteger(4100)

    @Volatile private var running = false

    @Volatile private var foreground = false
    private var server: LocalServerSocket? = null
    private var worker: Thread? = null
    private var endpoint: File? = null

    /**
     * Starts the listener and publishes its name into [runtime]. Idempotent: a second call after
     * the session runtime directory was wiped only republishes the endpoint file.
     */
    fun start(runtime: File) {
        if (running) {
            publish(runtime)
            return
        }
        runtime.mkdirs()
        val listener =
            try {
                LocalServerSocket(endpointName)
            } catch (error: IOException) {
                Log.w("Phoshdroid", "device: could not listen: ${error.message}")
                return
            }
        server = listener
        running = true
        publish(runtime)
        worker = Thread({ serve(listener) }, "AgentDevice").apply { isDaemon = true; start() }
    }

    /** Rewrites the endpoint file after a session wipe deleted it. */
    fun publish(runtime: File) {
        if (!running) return
        val file = File(runtime, ENDPOINT_FILE)
        try {
            runtime.mkdirs()
            file.writeText(endpointName)
            endpoint = file
        } catch (error: IOException) {
            Log.w("Phoshdroid", "device: could not publish endpoint: ${error.message}")
        }
    }

    /** Whether the chat activity is resumed right now; activity launches are refused when it is not. */
    fun setForeground(value: Boolean) {
        foreground = value
    }

    fun stop() {
        running = false
        foreground = false
        runCatching { server?.close() }
        worker?.interrupt()
        worker = null
        server = null
        endpoint?.delete()
        endpoint = null
    }

    private fun serve(listener: LocalServerSocket) {
        while (running) {
            try {
                listener.accept().use { socket ->
                    // Abstract sockets cross the PRoot pathname boundary. Kernel credentials,
                    // not possession of the random name, restrict the endpoint to our app.
                    if (socket.peerCredentials.uid != Process.myUid()) return@use
                    socket.soTimeout = READ_TIMEOUT_MS
                    handle(socket)
                }
            } catch (_: InterruptedException) {
                break
            } catch (error: Exception) {
                if (running) Log.w("Phoshdroid", "device: transport error: ${error.message}")
            }
        }
    }

    private fun handle(socket: LocalSocket) {
        val input = DataInputStream(BufferedInputStream(socket.inputStream))
        val output = DataOutputStream(BufferedOutputStream(socket.outputStream))
        val request = readRequest(input)
        var reply = if (request == null) errorReply(null, "bad_request", "the frame is not a JSON object") else respond(request)
        var bytes = reply.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_REPLY) {
            reply = errorReply(reply.optString("id", ""), "too_large", "the reply exceeds $MAX_REPLY bytes")
            bytes = reply.toString().toByteArray(Charsets.UTF_8)
        }
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    private fun readRequest(input: DataInputStream): JSONObject? {
        val length =
            try {
                input.readInt()
            } catch (_: Exception) {
                return null
            }
        if (length <= 0 || length > MAX_REQUEST) return null
        val body = ByteArray(length)
        try {
            input.readFully(body)
        } catch (_: Exception) {
            return null
        }
        return try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun respond(request: JSONObject): JSONObject {
        val id = request.optString("id", "")
        if (request.optInt("v", 0) != 1) return errorReply(id, "bad_request", "v must be 1")
        val action = request.opt("action") as? String
        val argsJson = request.optJSONObject("args")
        val args = LinkedHashMap<String, Any?>()
        if (argsJson != null) {
            for (key in argsJson.keys()) args[key] = argsJson.get(key)
        }
        val validated = DeviceActions.validate(action, args)
        if (validated is DeviceValidation.Rejected) return errorReply(id, validated.code, validated.message)
        val call = (validated as DeviceValidation.Accepted).call
        val result =
            try {
                runOnMain(call)
            } catch (failure: DeviceFailure) {
                return errorReply(id, failure.code, failure.message ?: failure.code, failure.extra)
            } catch (error: Exception) {
                Log.w("Phoshdroid", "device: ${call.action} failed: ${error.message}")
                return errorReply(id, "failed", error.message ?: error.javaClass.simpleName)
            }
        return JSONObject().put("v", 1).put("id", id).put("ok", true).put("result", result)
    }

    private fun errorReply(
        id: String?,
        code: String,
        message: String,
        extra: JSONObject? = null,
    ): JSONObject {
        val reply = JSONObject().put("v", 1).put("id", id ?: "").put("ok", false)
        reply.put("error", code).put("message", message)
        if (extra != null) {
            for (key in extra.keys()) reply.put(key, extra.get(key))
        }
        return reply
    }

    /** Runs [call] on the main thread and waits, so the socket read stays on its worker thread. */
    private fun runOnMain(call: DeviceCall): JSONObject {
        if (Looper.myLooper() == Looper.getMainLooper()) return execute(call)
        val latch = CountDownLatch(1)
        var result: JSONObject? = null
        var failure: Exception? = null
        val posted =
            main.post {
                try {
                    result = execute(call)
                } catch (error: Exception) {
                    failure = error
                } finally {
                    latch.countDown()
                }
            }
        if (!posted) throw DeviceFailure("failed", "the chat activity is gone")
        if (!latch.await(REPLY_BUDGET_MS, TimeUnit.MILLISECONDS)) {
            throw DeviceFailure("timeout", "the app did not answer within ${REPLY_BUDGET_MS / 1000} s")
        }
        (failure as? DeviceFailure)?.let { throw it }
        failure?.let { throw DeviceFailure("failed", it.message ?: it.javaClass.simpleName) }
        return result ?: throw DeviceFailure("failed", "the action produced no result")
    }

    private fun execute(call: DeviceCall): JSONObject =
        when (call.action) {
            "device_info" -> deviceInfo()
            "list_apps" -> listApps()
            "open_app" -> openApp(call.args)
            "open_url" -> openUrl(call.args)
            "share" -> share(call.args)
            "clipboard_get" -> clipboardGet()
            "clipboard_set" -> clipboardSet(call.args)
            "notify" -> notifyUser(call.args)
            "volume" -> volume(call.args)
            "torch" -> torch(call.args)
            "vibrate" -> vibrate(call.args)
            "open_settings" -> openSettings(call.args)
            else -> throw DeviceFailure("unknown_action", "unknown device action: ${call.action}")
        }

    private fun deviceInfo(): JSONObject {
        val battery = ContextCompat.registerReceiver(context, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val activityManager = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(memory)
        val storage = StatFs(context.filesDir.absolutePath).availableBytes

        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val network =
            try {
                val active = connectivity?.activeNetwork
                val capabilities = active?.let { connectivity.getNetworkCapabilities(it) }
                when {
                    capabilities == null -> "none"
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
                    else -> "other"
                }
            } catch (_: Exception) {
                "none"
            }

        val audio = context.getSystemService(AudioManager::class.java)
        val ringer =
            when (audio?.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> "silent"
                AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
                else -> "normal"
            }
        val volumes =
            JSONObject()
                .put("media", streamPercent(AudioManager.STREAM_MUSIC))
                .put("ring", streamPercent(AudioManager.STREAM_RING))
                .put("alarm", streamPercent(AudioManager.STREAM_ALARM))
        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds

        return JSONObject()
            .put("battery_percent", percent)
            .put("charging", charging)
            .put("free_storage_bytes", storage)
            .put("mem_available_bytes", memory.availMem)
            .put("network", network)
            .put("ringer", ringer)
            .put("volume", volumes)
            .put("screen", JSONObject().put("w", bounds.width()).put("h", bounds.height()))
            .put("time_iso", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .put("tz", TimeZone.getDefault().id)
    }

    private fun streamPercent(stream: Int): Int {
        val audio = context.getSystemService(AudioManager::class.java) ?: return 0
        val max = audio.getStreamMaxVolume(stream)
        return if (max > 0) Math.round(audio.getStreamVolume(stream) * 100f / max) else 0
    }

    /** Launcher-visible activities, one entry per package, sorted by label. */
    private fun launcherApps(): List<DeviceApp> {
        val packageManager = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved =
            try {
                packageManager.queryIntentActivities(intent, 0)
            } catch (_: Exception) {
                emptyList()
            }
        val apps = LinkedHashMap<String, DeviceApp>()
        for (info in resolved) {
            val packageName = info.activityInfo?.packageName
            if (packageName.isNullOrEmpty() || packageName in apps) continue
            val label = try { info.loadLabel(packageManager).toString().trim() } catch (_: Exception) { "" }
            apps[packageName] = DeviceApp(packageName, label.ifEmpty { packageName })
        }
        return apps.values.sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    private fun listApps(): JSONObject {
        val array = JSONArray()
        for (app in launcherApps().take(DeviceActions.MAX_APPS)) {
            array.put(JSONObject().put("package", app.packageName).put("label", app.label))
        }
        return JSONObject().put("apps", array)
    }

    private fun openApp(args: Map<String, Any?>): JSONObject {
        val match = DeviceActions.matchApp(launcherApps(), packageName = args["package"] as? String, query = args["query"] as? String)
        val app =
            when (match) {
                is DeviceAppMatch.Found -> match.app
                is DeviceAppMatch.Ambiguous -> {
                    val candidates = JSONArray()
                    for (candidate in match.candidates) {
                        candidates.put(JSONObject().put("package", candidate.packageName).put("label", candidate.label))
                    }
                    throw DeviceFailure(
                        "ambiguous",
                        "more than one app matches: " + match.candidates.joinToString("; ") { "${it.label} (${it.packageName})" },
                        JSONObject().put("candidates", candidates),
                    )
                }
                DeviceAppMatch.NotFound -> throw DeviceFailure("unknown_app", "no launcher app matches that package or label")
            }
        requireForeground()
        val launch =
            context.packageManager.getLaunchIntentForPackage(app.packageName)
                ?: throw DeviceFailure("unknown_app", "${app.packageName} has no launch intent")
        activity.startActivity(launch)
        return JSONObject().put("package", app.packageName).put("label", app.label)
    }

    private fun openUrl(args: Map<String, Any?>): JSONObject {
        val url = args["url"] as String
        requireForeground()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        if (intent.resolveActivity(context.packageManager) == null) throw DeviceFailure("no_handler", "no app can open that URL")
        activity.startActivity(intent)
        return JSONObject().put("url", url)
    }

    private fun share(args: Map<String, Any?>): JSONObject {
        val send =
            Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, args["text"] as String)
        (args["subject"] as? String)?.let { send.putExtra(Intent.EXTRA_SUBJECT, it) }
        requireForeground()
        activity.startActivity(Intent.createChooser(send, "Share"))
        return JSONObject()
    }

    private fun clipboardGet(): JSONObject {
        val manager = context.getSystemService(ClipboardManager::class.java)
        val text =
            manager
                ?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(context)
                ?.toString()
                .orEmpty()
        return JSONObject().put("text", DeviceActions.capText(text))
    }

    private fun clipboardSet(args: Map<String, Any?>): JSONObject {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: throw DeviceFailure("failed", "clipboard service is unavailable")
        manager.setPrimaryClip(ClipData.newPlainText("Omdroid", args["text"] as String))
        return JSONObject()
    }

    private fun notifyUser(args: Map<String, Any?>): JSONObject {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            throw DeviceFailure("not_permission", "the notification permission is not granted; open the app to allow it")
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: throw DeviceFailure("failed", "notification service is unavailable")
        val notification =
            NotificationCompat
                .Builder(context, PhoshdroidApp.CHANNEL_ID)
                .setContentTitle(args["title"] as String)
                .setContentText(args["body"] as String)
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setAutoCancel(true)
                .build()
        manager.notify(notificationId.incrementAndGet(), notification)
        return JSONObject()
    }

    private fun volume(args: Map<String, Any?>): JSONObject {
        val audio = context.getSystemService(AudioManager::class.java) ?: throw DeviceFailure("failed", "audio service is unavailable")
        val name = args["stream"] as String
        val stream =
            when (name) {
                "media" -> AudioManager.STREAM_MUSIC
                "ring" -> AudioManager.STREAM_RING
                "alarm" -> AudioManager.STREAM_ALARM
                else -> AudioManager.STREAM_VOICE_CALL
            }
        val percent = args["percent"] as Int
        val max = audio.getStreamMaxVolume(stream)
        val target = if (max > 0) Math.round(percent * max / 100f) else 0
        try {
            audio.setStreamVolume(stream, target, 0)
        } catch (error: SecurityException) {
            throw DeviceFailure("blocked", error.message ?: "the system refused the volume change")
        }
        val applied = if (max > 0) Math.round(audio.getStreamVolume(stream) * 100f / max) else 0
        return JSONObject().put("stream", name).put("percent", applied)
    }

    private fun torch(args: Map<String, Any?>): JSONObject {
        val manager = context.getSystemService(CameraManager::class.java) ?: throw DeviceFailure("no_flash", "camera service is unavailable")
        val cameraId =
            try {
                manager.cameraIdList.firstOrNull { id ->
                    manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
            } catch (error: Exception) {
                throw DeviceFailure("no_flash", error.message ?: "could not list the cameras")
            }
        if (cameraId == null) throw DeviceFailure("no_flash", "this device has no camera flash")
        val on = args["on"] as Boolean
        try {
            manager.setTorchMode(cameraId, on)
        } catch (error: Exception) {
            throw DeviceFailure("failed", error.message ?: "the torch could not be changed")
        }
        return JSONObject().put("on", on)
    }

    private fun vibrate(args: Map<String, Any?>): JSONObject {
        val vibrator = context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        if (vibrator == null || !vibrator.hasVibrator()) throw DeviceFailure("no_vibrator", "this device has no vibrator")
        val ms = args["ms"] as Int
        vibrator.vibrate(VibrationEffect.createOneShot(ms.toLong(), VibrationEffect.DEFAULT_AMPLITUDE))
        return JSONObject().put("ms", ms)
    }

    private fun openSettings(args: Map<String, Any?>): JSONObject {
        val page = args["page"] as String
        val intent =
            when (page) {
                "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
                "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                "battery" -> Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
                "apps" -> Intent(Settings.ACTION_APPLICATION_SETTINGS)
                "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
                "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
                "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                "data_usage" -> Intent(Settings.ACTION_DATA_USAGE_SETTINGS)
                else ->
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        requireForeground()
        if (intent.resolveActivity(context.packageManager) == null) throw DeviceFailure("no_handler", "no Settings screen for $page")
        activity.startActivity(intent)
        return JSONObject()
    }

    private fun requireForeground() {
        if (!foreground || activity.isFinishing || activity.isDestroyed) {
            throw DeviceFailure("not_foreground", "the Omdroid Agent chat is not in the foreground")
        }
    }

    companion object {
        /** Name of the file in the session runtime directory that holds the socket name. */
        const val ENDPOINT_FILE = "omdroid-device-endpoint"

        const val MAX_REQUEST = 65536
        const val MAX_REPLY = 262144
        const val READ_TIMEOUT_MS = 15000
        const val REPLY_BUDGET_MS = 10000L
    }
}
