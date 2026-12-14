package com.phoshdroid.app.ai

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.phoshdroid.app.PhoshdroidApp
import com.phoshdroid.app.R
import com.phoshdroid.app.TensorFoldActivity
import com.phoshdroid.app.launch.GuestRuntimeAccess
import com.phoshdroid.app.proot.ProotService
import com.phoshdroid.app.storage.AgentModelsLock
import com.phoshdroid.app.storage.AgentStorage
import com.phoshdroid.app.storage.AgentStorageLayout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Observable lifecycle state of [ModelDownloadService]. */
sealed class ModelDownloadState {
    data object Idle : ModelDownloadState()

    data class Downloading(
        val modelId: String,
        val modelName: String,
        val progress: DownloadProgress,
    ) : ModelDownloadState()

    data class Verifying(
        val modelId: String,
        val modelName: String,
        val filePath: String,
        val progress: DownloadProgress,
    ) : ModelDownloadState()

    data class Completed(
        val modelId: String,
        val modelName: String,
        val totalBytes: Long,
        val transferredBytes: Long,
        val elapsedMs: Long,
        val atMs: Long,
    ) : ModelDownloadState()

    data class Cancelled(
        val modelId: String,
        val modelName: String,
        val stagedBytes: Long,
        val totalBytes: Long,
        val atMs: Long,
    ) : ModelDownloadState()

    data class Failed(
        val modelId: String,
        val modelName: String,
        val filePath: String?,
        val message: String,
        val atMs: Long,
    ) : ModelDownloadState()

    fun activeModelId(): String? =
        when (this) {
            is Downloading -> modelId
            is Verifying -> modelId
            else -> null
        }

    fun isActive(): Boolean = activeModelId() != null
}

/**
 * Foreground `dataSync` service that downloads, verifies and atomically installs one TensorFold
 * model checkpoint into the externalized app-private models directory (`filesDir/models/agent/<dir>`,
 * locked read-only after install and bound read-only at `/home/omarchy/models` in headless sessions).
 *
 * Runs independently of [ProotService] (separate notification ID and worker thread) so a large
 * download survives backgrounding and never disturbs an already-running inference session.
 */
class ModelDownloadService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var workerThread: Thread? = null
    private var cancelledFlag = AtomicBoolean(false)
    @Volatile
    private var activeModel: ModelEntry? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotificationUpdateMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_CANCEL -> {
                android.util.Log.i(TAG, "tensorfold-download: cancel requested")
                cancelledFlag.set(true)
                if (workerThread?.isAlive != true) {
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val modelId = intent.getStringExtra(EXTRA_MODEL_ID)
                if (workerThread?.isAlive == true) {
                    android.util.Log.w(
                        TAG,
                        "tensorfold-download: ignoring start for $modelId while ${activeModel?.id} is in flight",
                    )
                    return START_NOT_STICKY
                }
                if (modelId.isNullOrBlank()) {
                    startForegroundAndStop(getString(R.string.tf_download_channel_name))
                    return START_NOT_STICKY
                }

                val model =
                    try {
                        ModelCatalogueStore.load(this).byId(modelId)
                    } catch (e: Exception) {
                        android.util.Log.e(TAG, "tensorfold-download: failed to parse catalogue", e)
                        _state.value =
                            ModelDownloadState.Failed(
                                modelId = modelId,
                                modelName = modelId,
                                filePath = null,
                                message = "Could not load model catalogue: ${e.message ?: e.javaClass.simpleName}",
                                atMs = System.currentTimeMillis(),
                            )
                        startForegroundAndStop(modelId)
                        return START_NOT_STICKY
                    }

                if (model == null || model.download == null) {
                    _state.value =
                        ModelDownloadState.Failed(
                            modelId = modelId,
                            modelName = model?.name ?: modelId,
                            filePath = null,
                            message = "Model '$modelId' has no downloadable files in models.json.",
                            atMs = System.currentTimeMillis(),
                        )
                    startForegroundAndStop(model?.name ?: modelId)
                    return START_NOT_STICKY
                }

                val rootfsDir = guestRootfsDir()
                runCatching {
                    AgentStorage.ensureModelsMigrated(rootfsDir) { android.util.Log.i(TAG, it) }
                }.onFailure { e ->
                    android.util.Log.e(TAG, "tensorfold-download: legacy models migration failed", e)
                }
                val alreadyStaged = ModelDownloadPlan.scanStagedBytes(model, rootfsDir)
                val initialProgress =
                    ModelDownloadPlan.computeProgress(
                        downloadedBytes = alreadyStaged,
                        totalBytes = model.download.totalBytes,
                        currentFile = model.download.files.firstOrNull()?.path,
                        filesCompleted = 0,
                        totalFiles = model.download.files.size,
                    )

                activeModel = model
                cancelledFlag = AtomicBoolean(false)
                lastNotificationUpdateMs = SystemClock.elapsedRealtime()
                _state.value = ModelDownloadState.Downloading(model.id, model.name, initialProgress)
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(
                        title = getString(R.string.tf_download_notif_title, model.name),
                        text = initialProgress.formattedSummary(),
                        progress = initialProgress.percent,
                        indeterminate = false,
                    ),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
                acquireWakeLock()
                launchDownloadWorker(model, rootfsDir, cancelledFlag)
                return START_NOT_STICKY
            }
            else -> {
                if (workerThread?.isAlive != true) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }
        }
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        val model = activeModel
        android.util.Log.w(
            TAG,
            "tensorfold-download: foreground service timeout startId=$startId fgsType=$fgsType model=${model?.id}",
        )
        val stagedBytes =
            if (model != null) {
                runCatching { ModelDownloadPlan.scanStagedBytes(model, guestRootfsDir()) }.getOrDefault(0L)
            } else {
                0L
            }
        val decision =
            ModelDownloadTimeoutPolicy.decide(
                currentState = _state.value,
                activeModel = model,
                stagedBytes = stagedBytes,
                nowMs = System.currentTimeMillis(),
            )
        if (decision.cancelWorker) {
            cancelledFlag.set(true)
            workerThread?.interrupt()
        }
        // Leave staged .part files intact so the download resumes cleanly on the next start.
        decision.nextState?.let { _state.value = it }
        activeModel = null
        workerThread = null
        releaseWakeLock()
        if (decision.stopForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        if (decision.stopSelf) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        cancelledFlag.set(true)
        workerThread?.interrupt()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun launchDownloadWorker(
        model: ModelEntry,
        rootfsDir: File,
        cancelled: AtomicBoolean,
    ) {
        val downloader =
            ModelDownloader(
                isTargetServed = { modelPath ->
                    ProotService.isHeadlessRunning() && ProotService.currentHeadlessModelPath == modelPath
                },
            )
        val worker =
            Thread(
                {
                    android.util.Log.i(
                        TAG,
                        "tensorfold-download: starting ${model.id} (${model.path}, ${model.download?.totalBytes} bytes)",
                    )
                    val result =
                        try {
                            if (!cancelled.get()) {
                                GuestRuntimeAccess.prepareFreshRoot(
                                    this@ModelDownloadService, rootfsDir, checkNotNull(model.download).totalBytes,
                                )
                            }
                            GuestRuntimeAccess.withWritableRoot(this@ModelDownloadService) { selectedRoot ->
                                check(selectedRoot == rootfsDir) { "The selected runtime changed; retry the download" }
                                AgentStorage.ensureModelsMigrated(rootfsDir) { android.util.Log.i(TAG, it) }
                                downloader.downloadAndInstall(
                                    model = model,
                                    rootfsDir = rootfsDir,
                                    cancelled = cancelled,
                                    onProgress = { progress ->
                                        if (!cancelled.get()) {
                                            _state.value =
                                                ModelDownloadState.Downloading(
                                                    modelId = model.id,
                                                    modelName = model.name,
                                                    progress = progress,
                                                )
                                            maybeUpdateNotification(
                                                title = getString(R.string.tf_download_notif_title, model.name),
                                                text = progress.formattedWithRate(),
                                                progress = progress.percent,
                                                indeterminate = false,
                                                force = false,
                                            )
                                        }
                                    },
                                    onVerifying = { filePath, progress ->
                                        if (!cancelled.get()) {
                                            _state.value =
                                                ModelDownloadState.Verifying(
                                                    modelId = model.id,
                                                    modelName = model.name,
                                                    filePath = filePath,
                                                    progress = progress,
                                                )
                                            maybeUpdateNotification(
                                                title = getString(R.string.tf_download_notif_verifying, model.name),
                                                text = getString(R.string.tf_download_notif_verifying_file, filePath),
                                                progress = progress.percent,
                                                indeterminate = true,
                                                force = true,
                                            )
                                        }
                                    },
                                )
                            }
                        } catch (e: Exception) {
                            if (cancelled.get()) ModelDownloadResult.Cancelled
                            else ModelDownloadResult.Failed(null, e.message ?: e.javaClass.simpleName)
                        } finally {
                            AgentStorageLayout.fromRootfsDir(rootfsDir)?.modelsDir?.let { modelsDir ->
                                if (modelsDir.isDirectory) {
                                    runCatching { AgentModelsLock.lockReadOnly(modelsDir) }
                                }
                            }
                        }

                    val currentWorker = workerThread
                    val replacedByNewerDownload = currentWorker != null && currentWorker !== Thread.currentThread()
                    if (!replacedByNewerDownload) {
                        val now = System.currentTimeMillis()
                        when (result) {
                            is ModelDownloadResult.Installed -> {
                                val sec = (result.elapsedMs.coerceAtLeast(1L)) / 1000.0
                                val mibPerSec = (result.transferredBytes.toDouble() / ModelDownloadPlan.BYTES_PER_MIB) / sec
                                android.util.Log.i(
                                    TAG,
                                    String.format(
                                        Locale.US,
                                        "tensorfold-download: installed %s path=%s total=%d transferred=%d elapsed_ms=%d rate=%.2f MiB/s",
                                        model.id,
                                        result.finalDir.absolutePath,
                                        result.totalBytes,
                                        result.transferredBytes,
                                        result.elapsedMs,
                                        mibPerSec,
                                    ),
                                )
                                _state.value =
                                    ModelDownloadState.Completed(
                                        modelId = model.id,
                                        modelName = model.name,
                                        totalBytes = result.totalBytes,
                                        transferredBytes = result.transferredBytes,
                                        elapsedMs = result.elapsedMs,
                                        atMs = now,
                                    )
                            }
                            ModelDownloadResult.Cancelled -> {
                                val staged = ModelDownloadPlan.scanStagedBytes(model, rootfsDir)
                                val total = model.download?.totalBytes ?: 0L
                                android.util.Log.i(
                                    TAG,
                                    "tensorfold-download: cancelled ${model.id} staged=$staged/$total",
                                )
                                _state.value =
                                    ModelDownloadState.Cancelled(
                                        modelId = model.id,
                                        modelName = model.name,
                                        stagedBytes = staged,
                                        totalBytes = total,
                                        atMs = now,
                                    )
                            }
                            is ModelDownloadResult.Failed -> {
                                android.util.Log.w(
                                    TAG,
                                    "tensorfold-download: failed ${model.id} file=${result.filePath}: ${result.message}",
                                )
                                _state.value =
                                    ModelDownloadState.Failed(
                                        modelId = model.id,
                                        modelName = model.name,
                                        filePath = result.filePath,
                                        message = result.message,
                                        atMs = now,
                                    )
                            }
                        }
                    }

                    mainHandler.post {
                        if (workerThread === Thread.currentThread() || workerThread?.isAlive != true) {
                            activeModel = null
                            workerThread = null
                            releaseWakeLock()
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                },
                "TensorFoldModelDownload",
            )
        workerThread = worker
        worker.start()
    }

    private fun startForegroundAndStop(label: String) {
        startForeground(
            NOTIFICATION_ID,
            buildNotification(
                title = getString(R.string.tf_download_notif_title, label),
                text = "",
                progress = 0,
                indeterminate = true,
            ),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun maybeUpdateNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean,
        force: Boolean,
    ) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotificationUpdateMs < NOTIF_UPDATE_INTERVAL_MS) return
        lastNotificationUpdateMs = now
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(title, text, progress, indeterminate))
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean,
    ): Notification {
        val contentIntent =
            PendingIntent.getActivity(
                this,
                10,
                Intent(this, TensorFoldActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val cancelIntent =
            PendingIntent.getService(
                this,
                11,
                Intent(this, ModelDownloadService::class.java).apply {
                    action = ACTION_CANCEL
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        return NotificationCompat
            .Builder(this, PhoshdroidApp.DOWNLOAD_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress.coerceIn(0, 100), indeterminate)
            .addAction(0, getString(android.R.string.cancel), cancelIntent)
            .build()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        try {
            val existing = wakeLock
            if (existing != null && existing.isHeld) return
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock =
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:model_download").apply {
                    setReferenceCounted(false)
                    acquire()
                }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "tensorfold-download: could not acquire wake lock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "tensorfold-download: could not release wake lock", e)
        } finally {
            wakeLock = null
        }
    }

    private fun guestRootfsDir(): File = GuestRuntimeAccess.selectedRoot(this)

    companion object {
        private const val TAG = "Phoshdroid"
        const val NOTIFICATION_ID = 2
        const val ACTION_START = "com.phoshdroid.app.ai.DOWNLOAD_START"
        const val ACTION_CANCEL = "com.phoshdroid.app.ai.DOWNLOAD_CANCEL"
        private const val EXTRA_MODEL_ID = "model_id"
        private const val NOTIF_UPDATE_INTERVAL_MS = 500L

        private val _state = MutableStateFlow<ModelDownloadState>(ModelDownloadState.Idle)
        val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

        fun start(
            context: Context,
            modelId: String,
        ) {
            val intent =
                Intent(context, ModelDownloadService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_MODEL_ID, modelId)
                }
            context.startForegroundService(intent)
        }

        fun cancel(context: Context) {
            val intent =
                Intent(context, ModelDownloadService::class.java).apply {
                    action = ACTION_CANCEL
                }
            context.startService(intent)
        }

        fun clearTerminalState() {
            if (!_state.value.isActive()) {
                _state.value = ModelDownloadState.Idle
            }
        }
    }
}

/** Pure outcome for [ModelDownloadService.onTimeout] under targetSdk 35 `dataSync` limits. */
internal data class ModelDownloadTimeoutDecision(
    val cancelWorker: Boolean,
    val stopForeground: Boolean,
    val stopSelf: Boolean,
    val nextState: ModelDownloadState?,
)

/**
 * Decides how [ModelDownloadService.onTimeout] terminates a timed-out `dataSync` foreground
 * service without discarding resumable `.part` files.
 */
internal object ModelDownloadTimeoutPolicy {
    fun decide(
        currentState: ModelDownloadState,
        activeModel: ModelEntry?,
        stagedBytes: Long,
        nowMs: Long,
    ): ModelDownloadTimeoutDecision {
        val nextState =
            if (currentState.isActive()) {
                val modelId = activeModel?.id ?: currentState.activeModelId().orEmpty()
                val modelName =
                    activeModel?.name ?: when (currentState) {
                        is ModelDownloadState.Downloading -> currentState.modelName
                        is ModelDownloadState.Verifying -> currentState.modelName
                        else -> modelId
                    }
                val totalBytes =
                    activeModel?.download?.totalBytes ?: when (currentState) {
                        is ModelDownloadState.Downloading -> currentState.progress.totalBytes
                        is ModelDownloadState.Verifying -> currentState.progress.totalBytes
                        else -> 0L
                    }
                ModelDownloadState.Cancelled(
                    modelId = modelId,
                    modelName = modelName,
                    stagedBytes = stagedBytes.coerceAtLeast(0L),
                    totalBytes = totalBytes.coerceAtLeast(0L),
                    atMs = nowMs,
                )
            } else {
                null
            }
        return ModelDownloadTimeoutDecision(
            cancelWorker = currentState.isActive() || activeModel != null,
            stopForeground = true,
            stopSelf = true,
            nextState = nextState,
        )
    }
}
