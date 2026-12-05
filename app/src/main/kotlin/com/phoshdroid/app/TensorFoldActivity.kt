package com.phoshdroid.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.switchmaterial.SwitchMaterial
import com.phoshdroid.app.ai.AiModelFile
import com.phoshdroid.app.ai.DownloadNetworkDecision
import com.phoshdroid.app.ai.DownloadSpacePlan
import com.phoshdroid.app.ai.ModelCatalogue
import android.system.Os
import android.system.OsConstants
import com.phoshdroid.app.ai.AiEngineFile
import com.phoshdroid.app.ai.InferenceBackend
import com.phoshdroid.app.ai.LlamaServerLaunch
import com.phoshdroid.app.ai.LlamaThreadPlan
import com.phoshdroid.app.ai.PageSizeDecision
import com.phoshdroid.app.ai.PageSizeGuard
import com.phoshdroid.app.ai.ThreadPlan
import com.phoshdroid.app.launch.DockStatusReader
import java.net.InetAddress
import java.net.ServerSocket
import com.phoshdroid.app.ai.ModelDeleteDecision
import com.phoshdroid.app.ai.ModelDownloadPlan
import com.phoshdroid.app.ai.ModelDownloadService
import com.phoshdroid.app.ai.ModelDownloadState
import com.phoshdroid.app.ai.ModelEntry
import com.phoshdroid.app.ai.ModelSelection
import com.phoshdroid.app.ai.ModelSelectionResult
import com.phoshdroid.app.ai.RamGate
import com.phoshdroid.app.ai.TensorFoldColors
import com.phoshdroid.app.ai.TensorFoldEndpoints
import com.phoshdroid.app.ai.TensorFoldEntryAction
import com.phoshdroid.app.ai.TensorFoldFailureReason
import com.phoshdroid.app.ai.TensorFoldHttpProbe
import com.phoshdroid.app.ai.TensorFoldLaunchDecision
import com.phoshdroid.app.ai.TensorFoldPalette
import com.phoshdroid.app.ai.TensorFoldReadinessDecision
import com.phoshdroid.app.ai.TensorFoldStartAction
import com.phoshdroid.app.ai.TensorFoldWaitPhase
import com.phoshdroid.app.extraction.AssetExtractor
import com.phoshdroid.app.extraction.GuestImage
import com.phoshdroid.app.extraction.GuestImageInstaller
import com.phoshdroid.app.extraction.OverlayBackup
import com.phoshdroid.app.launch.GuestOverlay
import com.phoshdroid.app.launch.GuestRuntimeAccess
import com.phoshdroid.app.launch.HostRuntimeUpdate
import com.phoshdroid.app.proot.ProotLinkStorage
import com.phoshdroid.app.launch.GuestOverlayAssets
import com.phoshdroid.app.launch.SessionPrep
import com.phoshdroid.app.proot.HeadlessExitEvent
import com.phoshdroid.app.proot.ProotService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Headless TensorFold entry point: boots the guest via `/etc/phoshdroid/ai/omdroid-ai.sh` without
 * cage, Hyprland or Quickshell, enforces the free-RAM gate, shows a model picker from `models.json`,
 * displays startup progress states, and presents the local chat page (`http://127.0.0.1:8081`) in
 * a WebView once the engine is answering.
 */
class TensorFoldActivity : AppCompatActivity() {
    private lateinit var rootContainer: LinearLayout
    private lateinit var brandBanner: LinearLayout
    private lateinit var headerTitle: TextView
    private lateinit var headerBar: LinearLayout
    private lateinit var headerDivider: View
    private lateinit var contentFrame: FrameLayout
    private lateinit var statusLine: TextView
    private lateinit var ramLine: TextView
    private lateinit var startStopButton: MaterialButton
    private lateinit var pickerContainer: ScrollView
    private lateinit var progressCard: LinearLayout
    private lateinit var progressGradientBar: View
    private lateinit var progressMessage: TextView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var progressLogTail: TextView
    private lateinit var errorCard: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var errorCopyHint: TextView
    private lateinit var noModelsCard: LinearLayout
    private lateinit var noModelsText: TextView
    private lateinit var modelsHeading: TextView
    private lateinit var wifiOnlySwitch: SwitchMaterial
    private lateinit var modelListContainer: LinearLayout
    private lateinit var thermalNotice: TextView
    private lateinit var chatWebView: WebView

    private var catalogue: ModelCatalogue? = null
    private var selectedModelId: String? = null
    private var installedModelPaths: Set<String> = emptySet()
    private var stagedBytesByModelId: Map<String, Long> = emptyMap()
    private var downloadState: ModelDownloadState = ModelDownloadState.Idle
    private var renderedStructureKey: String = ""
    private val rowBindings = LinkedHashMap<String, ModelRowBinding>()
    private var noModelsMessage: String? = null
    private var activeJob: Job? = null
    private var ramWarningDialog: AlertDialog? = null
    private var activeActionDialog: AlertDialog? = null
    private var activeActionDialogPositiveAccent = false
    private var webViewLoadedForCurrentSession = false
    private var currentNightMode = false
    private var palette: TensorFoldColors = TensorFoldPalette.LIGHT

    private data class ModelRowBinding(
        val statusView: TextView,
        val progressContainer: LinearLayout,
        val progressBar: LinearProgressIndicator,
        val progressText: TextView,
    )

    private val notificationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { /* proceed regardless */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        super.onCreate(savedInstanceState)
        // Draw edge-to-edge consistently on Android 12-16 so brandBanner extends behind the
        // status bar and window.decorView's background fills the navigation bar area.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_tensorfold)

        rootContainer = findViewById(R.id.rootContainer)
        brandBanner = findViewById(R.id.brandBanner)
        headerTitle = findViewById(R.id.headerTitle)
        headerBar = findViewById(R.id.headerBar)
        headerDivider = findViewById(R.id.headerDivider)
        contentFrame = findViewById(R.id.contentFrame)
        statusLine = findViewById(R.id.statusLine)
        ramLine = findViewById(R.id.ramLine)
        startStopButton = findViewById(R.id.startStopButton)
        pickerContainer = findViewById(R.id.pickerContainer)
        progressCard = findViewById(R.id.progressCard)
        progressGradientBar = findViewById(R.id.progressGradientBar)
        progressMessage = findViewById(R.id.progressMessage)
        progressBar = findViewById(R.id.progressBar)
        progressLogTail = findViewById(R.id.progressLogTail)
        errorCard = findViewById(R.id.errorCard)
        errorText = findViewById(R.id.errorText)
        errorCopyHint = findViewById(R.id.errorCopyHint)
        noModelsCard = findViewById(R.id.noModelsCard)
        noModelsText = findViewById(R.id.noModelsText)
        modelsHeading = findViewById(R.id.modelsHeading)
        wifiOnlySwitch = findViewById(R.id.wifiOnlySwitch)
        modelListContainer = findViewById(R.id.modelListContainer)
        thermalNotice = findViewById(R.id.thermalNotice)
        chatWebView = findViewById(R.id.chatWebView)

        currentNightMode = isNightMode(resources.configuration)
        palette = TensorFoldPalette.forNightMode(currentNightMode)

        val bannerBaseLeft = brandBanner.paddingLeft
        val bannerBaseTop = brandBanner.paddingTop
        val bannerBaseRight = brandBanner.paddingRight
        val bannerBaseBottom = brandBanner.paddingBottom
        val headerBaseLeft = headerBar.paddingLeft
        val headerBaseTop = headerBar.paddingTop
        val headerBaseRight = headerBar.paddingRight
        val headerBaseBottom = headerBar.paddingBottom
        val contentBaseLeft = contentFrame.paddingLeft
        val contentBaseTop = contentFrame.paddingTop
        val contentBaseRight = contentFrame.paddingRight
        val contentBaseBottom = contentFrame.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val edgeBars =
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
                )
            val bottomBars =
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime(),
                )
            // Extend the brand gradient behind the status bar (and side cutouts) while keeping
            // the title's own XML padding below the status-bar inset.
            brandBanner.setPadding(
                bannerBaseLeft + edgeBars.left,
                bannerBaseTop + edgeBars.top,
                bannerBaseRight + edgeBars.right,
                bannerBaseBottom,
            )
            headerBar.setPadding(
                headerBaseLeft + edgeBars.left,
                headerBaseTop,
                headerBaseRight + edgeBars.right,
                headerBaseBottom,
            )
            // Keep scrollable content and chat WebView clear of the navigation/gesture area and
            // IME while window.decorView fills the navigation-bar strip with `colors.background`.
            contentFrame.setPadding(
                contentBaseLeft + edgeBars.left,
                contentBaseTop,
                contentBaseRight + edgeBars.right,
                contentBaseBottom + bottomBars.bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(rootContainer)

        configureWebView()
        wifiOnlySwitch.isChecked = isWifiOnlyEnabled()
        wifiOnlySwitch.setOnCheckedChangeListener { _, isChecked ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_WIFI_ONLY, isChecked)
                .apply()
        }
        applyTheme(currentNightMode)
        loadCatalogue()
        refreshRamReadout()

        startStopButton.setOnClickListener {
            if (startInProgress || ProotService.isHeadlessRunning()) {
                stopSession()
            } else {
                startSelectedModel()
            }
        }

        errorCard.setOnClickListener {
            val text = errorText.text?.toString().orEmpty()
            if (text.isNotEmpty()) {
                val clipboard = getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText("Omdroid Agent Error", text))
                Toast.makeText(this, getString(R.string.tf_copied), Toast.LENGTH_SHORT).show()
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (chatWebView.visibility == View.VISIBLE && chatWebView.canGoBack()) {
                        chatWebView.goBack()
                    } else {
                        finish()
                    }
                }
            },
        )

        observeHeadlessExits()
        observeDownloadState()
        syncEntryState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        refreshInstalledModels()
        refreshRamReadout()
        syncEntryState()
    }

    override fun onResume() {
        super.onResume()
        refreshInstalledModels()
        refreshRamReadout()
        syncEntryState()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val nowNight = isNightMode(newConfig)
        if (nowNight != currentNightMode) {
            currentNightMode = nowNight
            palette = TensorFoldPalette.forNightMode(nowNight)
            applyTheme(nowNight)
            renderModelRows(forceRebuild = true)
            updateStartStopButton(running = startInProgress || ProotService.isHeadlessRunning())
            ramWarningDialog?.takeIf { it.isShowing }?.let { styleDialog(it, positiveAccent = true) }
            activeActionDialog?.takeIf { it.isShowing }?.let {
                styleDialog(it, positiveAccent = activeActionDialogPositiveAccent)
            }
        }
    }

    override fun onDestroy() {
        ramWarningDialog?.dismiss()
        ramWarningDialog = null
        activeActionDialog?.dismiss()
        activeActionDialog = null
        activeJob?.cancel()
        activeJob = null
        // Never stop ProotService here: the foreground service + wake lock keep inference alive
        // while the screen is off or the user switches apps.
        chatWebView.stopLoading()
        chatWebView.destroy()
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        chatWebView.setBackgroundColor(palette.background)
        chatWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Our chat page honours CSS prefers-color-scheme natively with the TensorFold
                // tokens; disable algorithmic darkening so WebView never double-inverts it.
                isAlgorithmicDarkeningAllowed = false
            }
        }
        chatWebView.webViewClient =
            object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val url = request?.url?.toString()
                    return !TensorFoldEndpoints.isAllowedChatUrl(url)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    if (request?.isForMainFrame == true && engineReady) {
                        val description = error?.description?.toString() ?: "connection error"
                        showFailure(
                            status = getString(R.string.tf_status_stopped),
                            detail = getString(R.string.tf_error_webview, description),
                        )
                    }
                }
            }
    }

    private fun loadCatalogue() {
        try {
            val loaded = assets.open(ModelCatalogue.ASSET_NAME).use(ModelCatalogue::parse)
            // An entry whose backend cannot run on this kernel (the llama.cpp pager on 16 KiB pages) is
            // not offered at all: a picker row that can never start is worse than no row.
            val pageSize = pageSizeBytes()
            val runnable = PageSizeGuard.runnableModels(loaded.models, pageSize)
            if (runnable.size != loaded.models.size) {
                val hidden = loaded.models.filter { it !in runnable }.joinToString(",") { it.id }
                android.util.Log.i(TAG, "tensorfold: page size $pageSize hides catalogue entries: $hidden")
            }
            catalogue = loaded.copy(models = runnable)
            refreshInstalledModels()
            renderModelRows()
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Failed to parse ${ModelCatalogue.ASSET_NAME}", e)
            showFailure(
                status = getString(R.string.tf_status_stopped),
                detail = getString(R.string.tf_error_catalogue, e.message ?: e.javaClass.simpleName),
            )
        }
    }

    private fun refreshInstalledModels() {
        val loaded = catalogue ?: return
        val rootfs = guestRootfsDir()
        installedModelPaths = ModelSelection.scanInstalledPaths(loaded, rootfs)
        stagedBytesByModelId =
            loaded.models.associate { entry ->
                entry.id to
                    if (entry.path in installedModelPaths) {
                        0L
                    } else {
                        ModelDownloadPlan.scanStagedBytes(entry, rootfs)
                    }
            }
        val savedPath = selectedModel()?.path ?: AiModelFile(rootfs).read()
        val savedId = selectedModelId ?: getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_SELECTED_MODEL, null)
        when (
            val resolved =
                ModelSelection.resolveSelection(
                    models = loaded.models,
                    installedPaths = installedModelPaths,
                    savedPath = savedPath,
                    savedId = savedId,
                )
        ) {
            is ModelSelectionResult.Selected -> {
                selectedModelId = resolved.model.id
                noModelsMessage = null
                if (resolved.fellBackFromMissing) {
                    android.util.Log.i(
                        TAG,
                        "tensorfold: saved model '$savedPath' not installed; fell back to ${resolved.model.path}",
                    )
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit()
                        .putString(KEY_SELECTED_MODEL, resolved.model.id)
                        .apply()
                }
            }
            is ModelSelectionResult.NoneInstalled -> {
                selectedModelId = null
                noModelsMessage = resolved.message
            }
        }
    }

    private fun currentStructureKey(sessionBusy: Boolean): String {
        val phaseKey =
            when (val dl = downloadState) {
                is ModelDownloadState.Downloading -> "dl:${dl.modelId}"
                is ModelDownloadState.Verifying -> "ver:${dl.modelId}"
                else -> "idle"
            }
        val stagedKey =
            stagedBytesByModelId.entries
                .filter { it.value > 0L }
                .sortedBy { it.key }
                .joinToString(",") { "${it.key}:${it.value}" }
        val installedKey = installedModelPaths.sorted().joinToString(",")
        return "$installedKey|$selectedModelId|$sessionBusy|$phaseKey|$stagedKey|$currentNightMode"
    }

    private fun renderModelRows(forceRebuild: Boolean = false) {
        val sessionBusy = startInProgress || ProotService.isHeadlessRunning()
        val key = currentStructureKey(sessionBusy)
        if (!forceRebuild && key == renderedStructureKey && rowBindings.isNotEmpty()) {
            updateLiveDownloadRowsInPlace()
            return
        }
        renderedStructureKey = key
        rowBindings.clear()
        modelListContainer.removeAllViews()

        val entries = catalogue?.models.orEmpty()
        val inflater = LayoutInflater.from(this)
        val colors = palette
        val activeDownloadId = downloadState.activeModelId()

        for (entry in entries) {
            val row = inflater.inflate(R.layout.item_tensorfold_model, modelListContainer, false)
            val installed = entry.path in installedModelPaths
            val isSelected = installed && entry.id == selectedModelId
            val rowSelectable = installed && !sessionBusy
            val dl = downloadState
            val isDownloadingThis = dl is ModelDownloadState.Downloading && dl.modelId == entry.id
            val isVerifyingThis = dl is ModelDownloadState.Verifying && dl.modelId == entry.id
            val isActiveDownloadThis = isDownloadingThis || isVerifyingThis
            val otherDownloadActive = activeDownloadId != null && activeDownloadId != entry.id
            val stagedBytes = if (!installed && !isActiveDownloadThis) stagedBytesByModelId[entry.id] ?: 0L else 0L
            val isResumable = !installed && !isActiveDownloadThis && stagedBytes > 0L

            // Visually distinct card states without alpha-washing text contrast below 4.5:1:
            // - Selected installed: surfaceVariant + 2dp primary stroke
            // - Unselected installed / active download: surface + 1dp outline (or primary) stroke
            // - Not installed: recessed background + 1dp outline stroke + secondary text + accent badge
            row.background =
                when {
                    isActiveDownloadThis -> roundedCard(colors.surface, colors.primary, strokeWidthDp = 1.5f)
                    !installed -> roundedCard(colors.background, colors.outline, strokeWidthDp = 1f)
                    isSelected -> roundedCard(colors.surfaceVariant, colors.primary, strokeWidthDp = 2f)
                    else -> roundedCard(colors.surface, colors.outline, strokeWidthDp = 1f)
                }

            val radio = row.findViewById<RadioButton>(R.id.modelRadio)
            radio.isChecked = isSelected
            radio.isEnabled = installed
            radio.buttonTintList =
                ColorStateList.valueOf(
                    when {
                        !installed -> colors.outline
                        isSelected -> colors.primary
                        else -> colors.onSurfaceVariant
                    },
                )

            val nameView = row.findViewById<TextView>(R.id.modelName)
            nameView.text = entry.name
            nameView.setTextColor(
                if (installed || isActiveDownloadThis) colors.onSurface else colors.onSurfaceVariant,
            )

            val statusView = row.findViewById<TextView>(R.id.modelStatus)
            when {
                isDownloadingThis -> {
                    statusView.text = getString(R.string.tf_status_downloading)
                    statusView.background = roundedCard(colors.primaryContainer, colors.primary, strokeWidthDp = 0f, radiusDp = 8f)
                    statusView.setTextColor(colors.onPrimaryContainer)
                }
                isVerifyingThis -> {
                    statusView.text = getString(R.string.tf_status_verifying)
                    statusView.background = roundedCard(colors.primaryContainer, colors.primary, strokeWidthDp = 0f, radiusDp = 8f)
                    statusView.setTextColor(colors.onPrimaryContainer)
                }
                isResumable -> {
                    statusView.text = getString(R.string.tf_status_resumable)
                    statusView.background = roundedCard(colors.primaryContainer, colors.primary, strokeWidthDp = 0f, radiusDp = 8f)
                    statusView.setTextColor(colors.onPrimaryContainer)
                }
                !installed -> {
                    statusView.text = getString(R.string.tf_status_not_installed)
                    statusView.background = roundedCard(colors.surfaceVariant, colors.outline, strokeWidthDp = 0f, radiusDp = 8f)
                    statusView.setTextColor(colors.accent)
                }
                else -> {
                    statusView.text = entry.statusLabel()
                    if (entry.status == ModelEntry.STATUS_VERIFIED_ADRENO_840) {
                        statusView.background = roundedCard(colors.primaryContainer, colors.primary, strokeWidthDp = 0f, radiusDp = 8f)
                        statusView.setTextColor(colors.onPrimaryContainer)
                    } else {
                        statusView.background = roundedCard(colors.surfaceVariant, colors.outline, strokeWidthDp = 0f, radiusDp = 8f)
                        statusView.setTextColor(colors.onSurfaceVariant)
                    }
                }
            }

            val weightsView = row.findViewById<TextView>(R.id.modelWeights)
            weightsView.text =
                getString(R.string.tf_model_weights, entry.weightsGib, RamGate.requiredGib(entry.weightsGib))
            weightsView.setTextColor(colors.onSurfaceVariant)

            val detailsView = row.findViewById<TextView>(R.id.modelDetails)
            val downloadBytes = entry.totalDownloadBytes
            detailsView.text =
                when {
                    !installed && downloadBytes > 0L ->
                        getString(
                            R.string.tf_model_details_downloadable,
                            entry.statusLabel(),
                            entry.arch,
                            entry.licence,
                            ModelDownloadPlan.formatBytes(downloadBytes),
                        )
                    !installed ->
                        getString(
                            R.string.tf_model_details_not_installed,
                            entry.statusLabel(),
                            entry.arch,
                            entry.licence,
                            entry.path,
                        )
                    else -> getString(R.string.tf_model_details, entry.arch, entry.licence, entry.path)
                }
            detailsView.setTextColor(colors.onSurfaceVariant)

            val progressContainer = row.findViewById<LinearLayout>(R.id.modelProgressContainer)
            val progressBar = row.findViewById<LinearProgressIndicator>(R.id.modelProgressBar)
            val progressText = row.findViewById<TextView>(R.id.modelProgressText)
            progressBar.setIndicatorColor(colors.primary)
            progressBar.trackColor = colors.surfaceVariant
            progressText.setTextColor(colors.onSurfaceVariant)

            val binding = ModelRowBinding(statusView, progressContainer, progressBar, progressText)
            rowBindings[entry.id] = binding
            bindRowProgress(entry, binding, stagedBytes)

            val primaryAction = row.findViewById<MaterialButton>(R.id.modelPrimaryAction)
            val secondaryAction = row.findViewById<MaterialButton>(R.id.modelSecondaryAction)
            val actionsRow = row.findViewById<LinearLayout>(R.id.modelActionsRow)

            when {
                isActiveDownloadThis -> {
                    actionsRow.visibility = View.VISIBLE
                    secondaryAction.visibility = View.GONE
                    primaryAction.visibility = View.VISIBLE
                    primaryAction.text = getString(R.string.tf_action_cancel)
                    primaryAction.isEnabled = true
                    primaryAction.backgroundTintList = ColorStateList.valueOf(colors.surfaceVariant)
                    primaryAction.setTextColor(colors.onSurface)
                    primaryAction.strokeColor = ColorStateList.valueOf(colors.accent)
                    primaryAction.strokeWidth = dpToPx(1.5f)
                    primaryAction.setOnClickListener {
                        ModelDownloadService.cancel(this)
                    }
                }
                installed -> {
                    actionsRow.visibility = View.VISIBLE
                    secondaryAction.visibility = View.GONE
                    primaryAction.visibility = View.VISIBLE
                    primaryAction.text = getString(R.string.tf_action_delete)
                    primaryAction.isEnabled = true
                    val deleteFill = if (isSelected) colors.surface else colors.surfaceVariant
                    primaryAction.backgroundTintList = ColorStateList.valueOf(deleteFill)
                    primaryAction.setTextColor(colors.accent)
                    primaryAction.strokeColor = ColorStateList.valueOf(colors.outline)
                    primaryAction.strokeWidth = dpToPx(1f)
                    primaryAction.setOnClickListener {
                        requestDeleteModel(entry)
                    }
                }
                isResumable -> {
                    actionsRow.visibility = View.VISIBLE
                    secondaryAction.visibility = View.VISIBLE
                    secondaryAction.text = getString(R.string.tf_action_discard)
                    secondaryAction.isEnabled = !otherDownloadActive
                    secondaryAction.backgroundTintList = ColorStateList.valueOf(colors.surfaceVariant)
                    secondaryAction.setTextColor(colors.onSurfaceVariant)
                    secondaryAction.strokeColor = ColorStateList.valueOf(colors.outline)
                    secondaryAction.strokeWidth = dpToPx(1f)
                    secondaryAction.setOnClickListener {
                        confirmDiscardStaging(entry, stagedBytes)
                    }

                    primaryAction.visibility = View.VISIBLE
                    primaryAction.text = getString(R.string.tf_action_resume)
                    val canResume = !otherDownloadActive && entry.download != null
                    primaryAction.isEnabled = canResume
                    styleDownloadButton(primaryAction, enabled = canResume, colors = colors)
                    primaryAction.setOnClickListener {
                        requestDownloadModel(entry, allowMeteredOverride = false, skipConfirm = hasConfirmedDownload())
                    }
                }
                entry.download != null -> {
                    actionsRow.visibility = View.VISIBLE
                    secondaryAction.visibility = View.GONE
                    primaryAction.visibility = View.VISIBLE
                    primaryAction.text = getString(R.string.tf_action_download)
                    val canDownload = !otherDownloadActive
                    primaryAction.isEnabled = canDownload
                    styleDownloadButton(primaryAction, enabled = canDownload, colors = colors)
                    primaryAction.setOnClickListener {
                        requestDownloadModel(entry, allowMeteredOverride = false, skipConfirm = false)
                    }
                }
                else -> {
                    actionsRow.visibility = View.GONE
                }
            }

            row.alpha = 1.0f
            row.isEnabled = rowSelectable
            row.isClickable = rowSelectable
            if (rowSelectable) {
                row.setOnClickListener {
                    if (!startInProgress && !ProotService.isHeadlessRunning()) {
                        selectedModelId = entry.id
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                            .edit()
                            .putString(KEY_SELECTED_MODEL, entry.id)
                            .apply()
                        clearError()
                        renderModelRows(forceRebuild = true)
                    }
                }
            } else {
                row.setOnClickListener(null)
            }
            modelListContainer.addView(row)
        }
    }

    private fun styleDownloadButton(
        button: MaterialButton,
        enabled: Boolean,
        colors: TensorFoldColors,
    ) {
        if (enabled) {
            button.backgroundTintList = ColorStateList.valueOf(colors.primary)
            button.setTextColor(colors.onPrimary)
            button.strokeWidth = 0
        } else {
            button.backgroundTintList = ColorStateList.valueOf(colors.surfaceVariant)
            button.setTextColor(colors.onSurfaceVariant)
            button.strokeColor = ColorStateList.valueOf(colors.outline)
            button.strokeWidth = dpToPx(1f)
        }
    }

    private fun updateLiveDownloadRowsInPlace() {
        val entries = catalogue?.models.orEmpty()
        for (entry in entries) {
            val binding = rowBindings[entry.id] ?: continue
            val installed = entry.path in installedModelPaths
            val stagedBytes = if (!installed) stagedBytesByModelId[entry.id] ?: 0L else 0L
            bindRowProgress(entry, binding, stagedBytes)
        }
    }

    private fun bindRowProgress(
        entry: ModelEntry,
        binding: ModelRowBinding,
        stagedBytes: Long,
    ) {
        val dl = downloadState
        when {
            dl is ModelDownloadState.Downloading && dl.modelId == entry.id -> {
                binding.progressContainer.visibility = View.VISIBLE
                if (binding.progressBar.isIndeterminate) {
                    binding.progressBar.isIndeterminate = false
                }
                binding.progressBar.setProgressCompat(dl.progress.percent, false)
                val file = dl.progress.currentFile
                val summary = dl.progress.formattedWithRate()
                binding.progressText.text =
                    if (!file.isNullOrBlank() && dl.progress.totalFiles > 0) {
                        val fileNumber = (dl.progress.filesCompleted + 1).coerceAtMost(dl.progress.totalFiles)
                        getString(R.string.tf_download_file_detail, summary, file, fileNumber, dl.progress.totalFiles)
                    } else {
                        summary
                    }
            }
            dl is ModelDownloadState.Verifying && dl.modelId == entry.id -> {
                binding.progressContainer.visibility = View.VISIBLE
                if (!binding.progressBar.isIndeterminate) {
                    binding.progressBar.isIndeterminate = true
                }
                binding.progressText.text =
                    getString(
                        R.string.tf_download_verifying_detail,
                        dl.filePath,
                        dl.progress.formattedSummary(),
                    )
            }
            entry.path !in installedModelPaths && stagedBytes > 0L && entry.download != null -> {
                val stagedProgress = ModelDownloadPlan.computeProgress(stagedBytes, entry.download.totalBytes)
                binding.progressContainer.visibility = View.VISIBLE
                if (binding.progressBar.isIndeterminate) {
                    binding.progressBar.isIndeterminate = false
                }
                binding.progressBar.setProgressCompat(stagedProgress.percent, false)
                binding.progressText.text =
                    getString(R.string.tf_download_resumable_detail, stagedProgress.formattedSummary())
            }
            else -> {
                binding.progressContainer.visibility = View.GONE
            }
        }
    }

    private fun observeDownloadState() {
        lifecycleScope.launch {
            ModelDownloadService.state.collect { state ->
                downloadState = state
                when (state) {
                    is ModelDownloadState.Completed -> {
                        if (state.atMs > lastHandledDownloadTerminalAtMs) {
                            lastHandledDownloadTerminalAtMs = state.atMs
                            refreshInstalledModels()
                            clearError()
                            updateStartStopButton(running = startInProgress || ProotService.isHeadlessRunning())
                            renderModelRows(forceRebuild = true)
                            Toast.makeText(
                                this@TensorFoldActivity,
                                getString(R.string.tf_model_installed_toast, state.modelName),
                                Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            renderModelRows()
                        }
                    }
                    is ModelDownloadState.Cancelled -> {
                        if (state.atMs > lastHandledDownloadTerminalAtMs) {
                            lastHandledDownloadTerminalAtMs = state.atMs
                            refreshInstalledModels()
                            renderModelRows(forceRebuild = true)
                        } else {
                            renderModelRows()
                        }
                    }
                    is ModelDownloadState.Failed -> {
                        if (state.atMs > lastHandledDownloadTerminalAtMs) {
                            lastHandledDownloadTerminalAtMs = state.atMs
                            refreshInstalledModels()
                            showDownloadError(state.message)
                            renderModelRows(forceRebuild = true)
                        } else {
                            renderModelRows()
                        }
                    }
                    is ModelDownloadState.Downloading,
                    is ModelDownloadState.Verifying,
                    ModelDownloadState.Idle,
                    -> {
                        renderModelRows()
                    }
                }
            }
        }
    }

    private fun requestDownloadModel(
        entry: ModelEntry,
        allowMeteredOverride: Boolean,
        skipConfirm: Boolean,
    ) {
        val spec = entry.download ?: return
        clearError()

        val alreadyStaged = ModelDownloadPlan.scanStagedBytes(entry, guestRootfsDir())
        val availableBytes = StatFs(applicationContext.filesDir.absolutePath).availableBytes
        when (val spacePlan = ModelDownloadPlan.planSpace(spec.files, availableBytes, alreadyStaged)) {
            is DownloadSpacePlan.InsufficientSpace -> {
                android.util.Log.w(TAG, "tensorfold-download: insufficient space: ${spacePlan.message}")
                showDownloadError(spacePlan.message)
                return
            }
            is DownloadSpacePlan.Proceed -> Unit
        }

        val (hasNetwork, isUnmeteredWifi) = readNetworkStatus()
        val remainingBytes = (spec.totalBytes - alreadyStaged).coerceAtLeast(0L)
        when (
            val netDecision =
                ModelDownloadPlan.checkNetwork(
                    wifiOnlyEnabled = isWifiOnlyEnabled(),
                    hasNetwork = hasNetwork,
                    isUnmeteredWifi = isUnmeteredWifi,
                    allowMeteredOverride = allowMeteredOverride,
                    modelName = entry.name,
                    downloadBytes = remainingBytes,
                )
        ) {
            is DownloadNetworkDecision.Offline -> {
                showDownloadError(netDecision.message)
                return
            }
            is DownloadNetworkDecision.NeedsMeteredConfirmation -> {
                showStyledDialog(
                    title = getString(R.string.tf_metered_title),
                    message = netDecision.message,
                    positiveLabel = getString(R.string.tf_action_download_anyway),
                    positiveAccent = true,
                    onPositive = {
                        requestDownloadModel(
                            entry = entry,
                            allowMeteredOverride = true,
                            skipConfirm = skipConfirm,
                        )
                    },
                )
                return
            }
            DownloadNetworkDecision.Allowed -> Unit
        }

        if (!skipConfirm) {
            val body =
                getString(
                    R.string.tf_download_confirm_body,
                    spec.repo,
                    spec.revision.take(12),
                    entry.licence,
                    ModelDownloadPlan.formatBytes(spec.totalBytes),
                    spec.files.size,
                    entry.path,
                )
            showStyledDialog(
                title = getString(R.string.tf_download_confirm_title, entry.name),
                message = body,
                positiveLabel = getString(R.string.tf_action_download),
                positiveAccent = false,
                onPositive = {
                    markDownloadConfirmed()
                    startModelDownloadService(entry)
                },
            )
            return
        }

        markDownloadConfirmed()
        startModelDownloadService(entry)
    }

    private fun startModelDownloadService(entry: ModelEntry) {
        clearError()
        ModelDownloadService.clearTerminalState()
        requestNotificationPermission()
        ModelDownloadService.start(this, entry.id)
    }

    private fun requestDeleteModel(entry: ModelEntry) {
        val runningPath =
            ProotService.currentHeadlessModelPath
                ?: if (startInProgress) selectedModel()?.path else null
        val headlessRunning = ProotService.isHeadlessRunning() || startInProgress
        val sizeLabel =
            entry.totalDownloadBytes.takeIf { it > 0L }?.let(ModelDownloadPlan::formatBytes)
                ?: String.format(Locale.US, "%.2f GiB", entry.weightsGib)

        when (
            val decision =
                ModelDownloadPlan.deleteDecision(
                    modelPath = entry.path,
                    modelName = entry.name,
                    headlessRunning = headlessRunning,
                    runningModelPath = runningPath,
                )
        ) {
            is ModelDeleteDecision.MustStopSessionFirst -> {
                showStyledDialog(
                    title = getString(R.string.tf_delete_running_title),
                    message = getString(R.string.tf_delete_running_body, decision.message, entry.path),
                    positiveLabel = getString(R.string.tf_action_stop_and_delete),
                    positiveAccent = true,
                    onPositive = {
                        stopSessionAndDeleteModel(entry)
                    },
                )
            }
            ModelDeleteDecision.CanDeleteNow -> {
                showStyledDialog(
                    title = getString(R.string.tf_delete_confirm_title, entry.name),
                    message = getString(R.string.tf_delete_confirm_body, entry.path, sizeLabel),
                    positiveLabel = getString(R.string.tf_action_delete),
                    positiveAccent = true,
                    onPositive = {
                        deleteInstalledModel(entry, stoppedSessionFirst = false)
                    },
                )
            }
        }
    }

    private fun stopSessionAndDeleteModel(entry: ModelEntry) {
        stopSession()
        lifecycleScope.launch {
            val stoppedCleanly =
                withContext(Dispatchers.IO) {
                    val stopped = ProotService.awaitStopped(PREVIOUS_SESSION_STOP_TIMEOUT_MS)
                    stopped && (!ProotService.isHeadlessRunning() || ProotService.currentHeadlessModelPath != entry.path)
                }
            if (!stoppedCleanly) {
                showDownloadError(
                    getString(
                        R.string.tf_download_delete_failed,
                        entry.name,
                        "active session did not stop in time",
                    ),
                )
                return@launch
            }
            deleteInstalledModel(entry, stoppedSessionFirst = true)
        }
    }

    private fun deleteInstalledModel(
        entry: ModelEntry,
        stoppedSessionFirst: Boolean,
    ) {
        lifecycleScope.launch {
            val error =
                withContext(Dispatchers.IO) {
                    if (ProotService.isHeadlessRunning() && ProotService.currentHeadlessModelPath == entry.path) {
                        return@withContext "session is still serving ${entry.path}"
                    }
                    try {
                        GuestRuntimeAccess.withWritableRoot(this@TensorFoldActivity) { root ->
                            val targetDir = ModelDownloadPlan.modelFinalDir(root, entry.path)
                            if (!targetDir.exists() || targetDir.deleteRecursively()) null else "could not remove ${targetDir.path}"
                        }
                    } catch (e: Exception) {
                        e.message ?: "could not access the runtime"
                    }
                }
            if (error != null) {
                showDownloadError(getString(R.string.tf_download_delete_failed, entry.name, error))
            } else {
                clearError()
                val toastRes =
                    if (stoppedSessionFirst) {
                        R.string.tf_model_stopped_deleted_toast
                    } else {
                        R.string.tf_model_deleted_toast
                    }
                Toast.makeText(this@TensorFoldActivity, getString(toastRes, entry.name), Toast.LENGTH_SHORT).show()
            }
            refreshInstalledModels()
            updateStartStopButton(running = startInProgress || ProotService.isHeadlessRunning())
            renderModelRows(forceRebuild = true)
        }
    }

    private fun confirmDiscardStaging(
        entry: ModelEntry,
        stagedBytes: Long,
    ) {
        showStyledDialog(
            title = getString(R.string.tf_discard_confirm_title),
            message =
                getString(
                    R.string.tf_discard_confirm_body,
                    entry.name,
                    ModelDownloadPlan.formatBytes(stagedBytes),
                ),
            positiveLabel = getString(R.string.tf_action_discard),
            positiveAccent = true,
            onPositive = {
                lifecycleScope.launch {
                    val error = withContext(Dispatchers.IO) {
                        try {
                            GuestRuntimeAccess.withWritableRoot(this@TensorFoldActivity) { root ->
                                val stagingDir = ModelDownloadPlan.modelStagingDir(root, entry.path)
                                check(!stagingDir.exists() || stagingDir.deleteRecursively()) { "Could not discard staged files" }
                                stagingDir.parentFile?.let { parent ->
                                    if (parent.isDirectory && parent.list().isNullOrEmpty()) parent.delete()
                                }
                            }
                            null
                        } catch (e: Exception) {
                            e.message ?: "could not access the runtime"
                        }
                    }
                    if (error != null) showDownloadError(error)
                    refreshInstalledModels()
                    renderModelRows(forceRebuild = true)
                }
            },
        )
    }

    private fun showStyledDialog(
        title: String,
        message: String,
        positiveLabel: String,
        positiveAccent: Boolean,
        onPositive: () -> Unit,
    ) {
        activeActionDialogPositiveAccent = positiveAccent
        showActivityDialog(
            title = title,
            message = message,
            positiveLabel = positiveLabel,
            positiveAccent = positiveAccent,
            onPositive = {
                activeActionDialog = null
                onPositive()
            },
            onDismissOrCancel = {
                activeActionDialog = null
            },
            dismissExisting = {
                activeActionDialog?.dismiss()
                activeActionDialog = null
            },
            assignSlot = { activeActionDialog = it },
        )
    }

    /**
     * Builds and shows an [AlertDialog] from this live Activity context (`this`), never from a
     * derived or application context (which lacks an Activity window token and throws
     * `WindowManager$BadTokenException`). Always marshals to the main thread and refuses to show
     * once the activity is finishing or destroyed.
     */
    private fun showActivityDialog(
        title: String,
        message: String,
        positiveLabel: String,
        positiveAccent: Boolean,
        onPositive: () -> Unit,
        onDismissOrCancel: () -> Unit = {},
        dismissExisting: () -> Unit,
        assignSlot: (AlertDialog) -> Unit,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread {
                showActivityDialog(
                    title = title,
                    message = message,
                    positiveLabel = positiveLabel,
                    positiveAccent = positiveAccent,
                    onPositive = onPositive,
                    onDismissOrCancel = onDismissOrCancel,
                    dismissExisting = dismissExisting,
                    assignSlot = assignSlot,
                )
            }
            return
        }
        if (isFinishing || isDestroyed) return
        dismissExisting()
        val dialog =
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(positiveLabel) { _, _ -> onPositive() }
                .setNegativeButton(android.R.string.cancel) { _, _ -> onDismissOrCancel() }
                .setOnCancelListener { onDismissOrCancel() }
                .create()
        dialog.show()
        styleDialog(dialog, positiveAccent = positiveAccent)
        assignSlot(dialog)
    }

    private fun styleDialog(
        dialog: AlertDialog,
        positiveAccent: Boolean,
    ) {
        val colors = palette
        dialog.window?.setBackgroundDrawable(
            roundedCard(colors.surface, colors.outline, strokeWidthDp = 1f, radiusDp = 20f),
        )
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.setTextColor(colors.onSurface)
        dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(colors.onSurfaceVariant)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
            if (positiveAccent) colors.accent else colors.onSurface,
        )
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(colors.onSurfaceVariant)
    }

    private fun readNetworkStatus(): Pair<Boolean, Boolean> {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false to false
        val network = cm.activeNetwork ?: return false to false
        val caps = cm.getNetworkCapabilities(network) ?: return false to false
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val isWifiOrWired =
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        return hasInternet to (hasInternet && isUnmetered && isWifiOrWired)
    }

    private fun isWifiOnlyEnabled(): Boolean =
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(KEY_WIFI_ONLY, true)

    private fun hasConfirmedDownload(): Boolean =
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(KEY_DOWNLOAD_CONFIRMED, false)

    private fun markDownloadConfirmed() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DOWNLOAD_CONFIRMED, true)
            .apply()
    }

    private fun showDownloadError(detail: String) {
        errorCard.visibility = View.VISIBLE
        errorText.text = detail
    }

    private fun selectedModel(): ModelEntry? =
        selectedModelId?.let { catalogue?.byId(it) }

    private fun readMemoryInfo(): Pair<Long, Long> {
        val am = getSystemService(ActivityManager::class.java) ?: return 0L to 0L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem to info.totalMem
    }

    private fun refreshRamReadout() {
        val (availBytes, totalBytes) = readMemoryInfo()
        val availGib = availBytes.toDouble() / RamGate.BYTES_PER_GIB
        val totalGib = totalBytes.toDouble() / RamGate.BYTES_PER_GIB
        ramLine.text = getString(R.string.tf_free_ram, availGib, totalGib)
    }

    private fun observeHeadlessExits() {
        lifecycleScope.launch {
            ProotService.headlessExitEvents.collect { event ->
                if (event != null && event.atMs > lastHandledExitAtMs) {
                    lastHandledExitAtMs = event.atMs
                    handleUnexpectedExit(event)
                }
            }
        }
    }

    private fun handleUnexpectedExit(event: HeadlessExitEvent) {
        activeJob?.cancel()
        activeJob = null
        startInProgress = false
        engineReady = false
        webViewLoadedForCurrentSession = false
        chatWebView.stopLoading()
        chatWebView.visibility = View.GONE
        pickerContainer.visibility = View.VISIBLE
        progressCard.visibility = View.GONE
        val headline = getString(R.string.tf_error_exited, event.exitCode)
        val tail = event.outputTail.trim().ifEmpty { readAiLogTail() }
        val detail = if (tail.isEmpty()) headline else "$headline\n\n$tail"
        showFailure(
            status = getString(R.string.tf_status_exited, event.exitCode),
            detail = detail,
        )
        updateStartStopButton(running = false)
        renderModelRows()
    }

    private fun syncEntryState() {
        val action =
            TensorFoldLaunchDecision.decideOnEntry(
                startInProgress = startInProgress,
                headlessSessionRunning = ProotService.isHeadlessRunning(),
                engineReady = engineReady,
            )
        when (action) {
            TensorFoldEntryAction.WAIT_STARTING -> {
                updateStartStopButton(running = true)
                renderModelRows()
                showProgress(
                    status = getString(R.string.tf_status_starting),
                    detail = getString(R.string.tf_progress_starting_session),
                )
                if (activeJob?.isActive != true && ProotService.isHeadlessRunning()) {
                    attachReadinessPoller()
                }
            }
            TensorFoldEntryAction.SHOW_READY -> {
                updateStartStopButton(running = true)
                renderModelRows()
                showChatReady()
            }
            TensorFoldEntryAction.ATTACH_WAITING -> {
                updateStartStopButton(running = true)
                renderModelRows()
                showProgress(
                    status = getString(R.string.tf_status_waiting_engine),
                    detail = getString(R.string.tf_progress_waiting_engine),
                )
                if (activeJob?.isActive != true) {
                    attachReadinessPoller()
                }
            }
            TensorFoldEntryAction.IDLE -> {
                engineReady = false
                webViewLoadedForCurrentSession = false
                chatWebView.visibility = View.GONE
                pickerContainer.visibility = View.VISIBLE
                progressCard.visibility = View.GONE
                if (errorCard.visibility != View.VISIBLE) {
                    statusLine.text = getString(R.string.tf_status_stopped)
                }
                updateStartStopButton(running = false)
                renderModelRows()
            }
        }
    }

    private fun startSelectedModel(confirmLowRam: Boolean = false) {
        val loaded = catalogue
        if (loaded != null) {
            installedModelPaths = ModelSelection.scanInstalledPaths(loaded, guestRootfsDir())
        }
        val (availBytes, totalBytes) = readMemoryInfo()
        refreshRamReadout()
        val decision =
            TensorFoldLaunchDecision.decideStart(
                selectedModel = selectedModel(),
                startInProgress = startInProgress,
                headlessSessionRunning = ProotService.isHeadlessRunning(),
                desktopSessionRunning = ProotService.isDesktopRunning(),
                availMemBytes = availBytes,
                totalMemBytes = totalBytes,
                confirmLowRam = confirmLowRam,
                installedPaths = installedModelPaths,
                catalogueModels = loaded?.models.orEmpty(),
            )
        when (decision) {
            TensorFoldStartAction.NoModelSelected -> {
                showFailure(
                    status = getString(R.string.tf_status_stopped),
                    detail = getString(R.string.tf_error_no_model),
                )
            }
            is TensorFoldStartAction.ModelNotInstalled -> {
                selectedModelId = null
                noModelsMessage = decision.message
                updateStartStopButton(running = false)
                renderModelRows()
            }
            is TensorFoldStartAction.FallbackToInstalled -> {
                selectedModelId = decision.model.id
                noModelsMessage = null
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putString(KEY_SELECTED_MODEL, decision.model.id)
                    .apply()
                showFailure(
                    status = getString(R.string.tf_status_stopped),
                    detail = getString(R.string.tf_fallback_to_installed, decision.model.name),
                )
                updateStartStopButton(running = false)
                renderModelRows()
            }
            TensorFoldStartAction.AlreadyRunning -> Unit
            is TensorFoldStartAction.BlockedByRam -> {
                android.util.Log.i(TAG, "tensorfold: start blocked by RAM gate: ${decision.check.message}")
                showFailure(
                    status = getString(R.string.tf_status_stopped),
                    detail = decision.check.message,
                )
            }
            is TensorFoldStartAction.ConfirmLowRam -> {
                android.util.Log.i(TAG, "tensorfold: showing low-RAM confirmation: ${decision.check.message}")
                showLowRamConfirmation(decision.check.message)
            }
            is TensorFoldStartAction.Start -> {
                launchHeadlessSession(decision.model, decision.stopDesktopFirst)
            }
        }
    }

    private fun showLowRamConfirmation(message: String) {
        showActivityDialog(
            title = getString(R.string.tf_ram_warn_title),
            message = message,
            positiveLabel = getString(R.string.tf_action_start_anyway),
            positiveAccent = true,
            onPositive = {
                ramWarningDialog = null
                startSelectedModel(confirmLowRam = true)
            },
            onDismissOrCancel = {
                ramWarningDialog = null
            },
            dismissExisting = {
                ramWarningDialog?.dismiss()
                ramWarningDialog = null
            },
            assignSlot = { ramWarningDialog = it },
        )
    }

    private fun launchHeadlessSession(
        model: ModelEntry,
        stopDesktopFirst: Boolean,
    ) {
        val pageCheck = PageSizeGuard.decide(model.backend, pageSizeBytes(), model.name)
        if (pageCheck is PageSizeDecision.Refused) {
            android.util.Log.i(TAG, "tensorfold: start refused by the page-size guard: ${pageCheck.message}")
            showFailure(status = getString(R.string.tf_status_stopped), detail = pageCheck.message)
            return
        }
        clearError()
        ProotService.clearHeadlessExitEvent()
        requestNotificationPermission()
        startInProgress = true
        engineReady = false
        webViewLoadedForCurrentSession = false
        updateStartStopButton(running = true)
        renderModelRows()

        activeJob?.cancel()
        activeJob =
            lifecycleScope.launch {
                try {
                    if (stopDesktopFirst || ProotService.hasLiveProcesses()) {
                        showProgress(
                            status = getString(R.string.tf_status_starting),
                            detail = getString(R.string.tf_progress_stopping_desktop),
                        )
                        withContext(Dispatchers.IO) {
                            ProotService.stopAndAwait(applicationContext, PREVIOUS_SESSION_STOP_TIMEOUT_MS)
                        }
                    }

                    val prepared = prepareGuestEnvironment()
                    if (!prepared) {
                        startInProgress = false
                        updateStartStopButton(running = false)
                        renderModelRows()
                        return@launch
                    }

                    val tmpDir = File(prefixDir(), "tmp")
                    withContext(Dispatchers.IO) {
                        SessionPrep(tmpDir).prepare(keepXServer = true)
                        GuestRuntimeAccess.withWritableRoot(this@TensorFoldActivity) { root ->
                            AiModelFile(root).write(model.path)
                            // The backend travels as ai-engine: written for llama.cpp, deleted for TensorFold,
                            // whose guest path is then exactly the one it had before the file existed.
                            val engineFile = AiEngineFile(root)
                            when (model.backend) {
                                InferenceBackend.TENSORFOLD -> {
                                    if (!engineFile.clear()) android.util.Log.w(TAG, "tensorfold: could not delete ai-engine")
                                }
                                InferenceBackend.LLAMACPP -> {
                                    val launch = LlamaServerLaunch.build(model, pickLoopbackPort(), llamaThreadPlan())
                                    engineFile.write(launch)
                                    android.util.Log.i(TAG, "tensorfold: wrote ai-engine port=${launch.port} args=${launch.args}")
                                }
                            }
                        }
                    }
                    android.util.Log.i(TAG, "tensorfold: wrote ai-model=${model.path}, starting headless service")

                    showProgress(
                        status = getString(R.string.tf_status_starting),
                        detail = getString(R.string.tf_progress_starting_session),
                    )
                    ProotService.startHeadless(
                        context = this@TensorFoldActivity,
                        modelName = model.name,
                        modelPath = model.path,
                    )
                    startInProgress = false
                    pollUntilReady()
                } catch (c: CancellationException) {
                    startInProgress = false
                    throw c
                } catch (e: Exception) {
                    android.util.Log.e(TAG, "tensorfold: start failed", e)
                    startInProgress = false
                    engineReady = false
                    ProotService.stop(applicationContext)
                    showFailure(
                        status = getString(R.string.tf_status_stopped),
                        detail = "Startup failed: ${e.message ?: e.javaClass.simpleName}",
                    )
                    updateStartStopButton(running = false)
                    renderModelRows()
                }
            }
    }

    private fun attachReadinessPoller() {
        activeJob?.cancel()
        activeJob =
            lifecycleScope.launch {
                try {
                    pollUntilReady()
                } catch (c: CancellationException) {
                    throw c
                }
            }
    }

    /**
     * The engine answered on this tree, so the overlays it runs on are good: drop
     * their rollback copies, all but the newest applied one (OverlayBackup). Off the
     * main thread and never fatal; a failed prune is retried at the next ready.
     */
    private fun pruneOverlayBackups() {
        val rootfsDir = guestRootfsDir()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val pruned = OverlayBackup.prune(rootfsDir, OverlayBackup.newestApplied(rootfsDir))
                if (pruned.isNotEmpty()) {
                    android.util.Log.i(TAG, "tensorfold: overlay-backup pruned=${pruned.joinToString(",")}")
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "tensorfold: overlay-backup prune failed: ${e.message}", e)
            }
        }
    }

    private suspend fun pollUntilReady() {
        val startedAt = SystemClock.elapsedRealtime()
        // ai-engine names the running backend, so a re-attach after the activity was recreated polls the
        // same engine. llama-server listens on a unix socket, which the app cannot poll over TCP, so the
        // proxy's own status is the engine signal: it answers 200 only when /v1/models on the engine does.
        val llamaPort = withContext(Dispatchers.IO) { AiEngineFile(guestRootfsDir()).readPort() }
        val engineUrl =
            if (llamaPort != null) TensorFoldEndpoints.CHAT_PROXY_STATUS_URL else TensorFoldEndpoints.ENGINE_MODELS_URL
        val readyTimeoutMs =
            if (llamaPort != null) LlamaServerLaunch.READY_TIMEOUT_MS else TensorFoldLaunchDecision.DEFAULT_READY_TIMEOUT_MS
        while (lifecycleScope.isActive) {
            val probe = withContext(Dispatchers.IO) { TensorFoldHttpProbe.probe(engineModelsUrl = engineUrl) }
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            val decision =
                TensorFoldLaunchDecision.decideReadiness(
                    proxyReachable = probe.proxyReachable,
                    engineAnswering = probe.engineAnswering,
                    sessionAlive = ProotService.isHeadlessRunning(),
                    elapsedMs = elapsed,
                    timeoutMs = readyTimeoutMs,
                )
            when (decision) {
                TensorFoldReadinessDecision.Ready -> {
                    engineReady = true
                    showChatReady()
                    pruneOverlayBackups()
                    return
                }
                is TensorFoldReadinessDecision.Waiting -> {
                    updateWaitingPhase(decision.phase)
                    delay(READY_POLL_INTERVAL_MS)
                }
                is TensorFoldReadinessDecision.Failed -> {
                    engineReady = false
                    when (decision.reason) {
                        TensorFoldFailureReason.SESSION_EXITED -> {
                            val code = ProotService.lastExitCode
                            val headline =
                                if (code != Int.MIN_VALUE) {
                                    getString(R.string.tf_error_exited, code)
                                } else {
                                    getString(R.string.tf_status_stopped)
                                }
                            val tail = ProotService.lastHeadlessOutput.trim().ifEmpty { readAiLogTail() }
                            val detail = if (tail.isEmpty()) headline else "$headline\n\n$tail"
                            val status =
                                if (code != Int.MIN_VALUE) {
                                    getString(R.string.tf_status_exited, code)
                                } else {
                                    getString(R.string.tf_status_stopped)
                                }
                            showFailure(status = status, detail = detail)
                        }
                        TensorFoldFailureReason.TIMED_OUT -> {
                            ProotService.stop(applicationContext)
                            val tail = ProotService.lastHeadlessOutput.trim().ifEmpty { readAiLogTail() }
                            val base = getString(R.string.tf_error_timeout)
                            val detail = if (tail.isEmpty()) base else "$base\n\n$tail"
                            showFailure(
                                status = getString(R.string.tf_status_timeout),
                                detail = detail,
                            )
                        }
                    }
                    updateStartStopButton(running = false)
                    renderModelRows()
                    return
                }
            }
        }
    }

    private fun updateWaitingPhase(phase: TensorFoldWaitPhase) {
        val (statusRes, progressRes) =
            when (phase) {
                TensorFoldWaitPhase.STARTING_SESSION ->
                    R.string.tf_status_starting to R.string.tf_progress_starting_session
                TensorFoldWaitPhase.WAITING_FOR_ENGINE ->
                    R.string.tf_status_waiting_engine to R.string.tf_progress_waiting_engine
                TensorFoldWaitPhase.WAITING_FOR_PROXY ->
                    R.string.tf_status_waiting_proxy to R.string.tf_progress_waiting_proxy
            }
        showProgress(
            status = getString(statusRes),
            detail = getString(progressRes),
            logTail = ProotService.lastHeadlessOutput,
        )
    }

    private fun showChatReady() {
        statusLine.text = getString(R.string.tf_status_ready)
        progressCard.visibility = View.GONE
        errorCard.visibility = View.GONE
        pickerContainer.visibility = View.GONE
        chatWebView.visibility = View.VISIBLE
        if (!webViewLoadedForCurrentSession) {
            webViewLoadedForCurrentSession = true
            chatWebView.loadUrl(TensorFoldEndpoints.CHAT_UI_URL)
        }
    }

    private fun stopSession() {
        activeJob?.cancel()
        activeJob = null
        startInProgress = false
        engineReady = false
        webViewLoadedForCurrentSession = false
        ProotService.stop(applicationContext)
        chatWebView.stopLoading()
        chatWebView.loadUrl("about:blank")
        chatWebView.visibility = View.GONE
        pickerContainer.visibility = View.VISIBLE
        progressCard.visibility = View.GONE
        clearError()
        statusLine.text = getString(R.string.tf_status_stopped)
        refreshInstalledModels()
        updateStartStopButton(running = false)
        refreshRamReadout()
        renderModelRows()
    }

    /**
     * Ensures Termux bootstrap, the guest rootfs and the APK's guest overlay (including
     * `/etc/phoshdroid/ai/`) are present on disk before starting headless proot. Does not start
     * X11 or apply desktop updates.
     */
    private suspend fun prepareGuestEnvironment(): Boolean {
        val filesDir = applicationContext.filesDir
        val bootstrapDir = prefixDir()
        val extractor = AssetExtractor()

        if (!File(bootstrapDir, ".extraction_complete").exists()) {
            showProgress(
                status = getString(R.string.tf_status_extracting),
                detail = getString(R.string.tf_progress_extracting_termux),
            )
            val extracted =
                withContext(Dispatchers.IO) {
                    GuestImageInstaller.installFresh(
                        bootstrapDir, GuestImage("bootstrap.bin", BuildConfig.VERSION_CODE.toLong()),
                        { assets.open("bootstrap.bin") }, extractor,
                    )
                }
            if (!extracted) {
                showFailure(
                    status = getString(R.string.tf_status_stopped),
                    detail = getString(R.string.tf_error_extract_bootstrap),
                )
                return false
            }
        }

        val nativeLibDir = applicationInfo.nativeLibraryDir
        withContext(Dispatchers.IO) {
            val binDir = File(bootstrapDir, "bin")
            binDir.mkdirs()
            mapOf("bash" to "libbash.so", "proot" to "libproot.so").forEach { (name, soName) ->
                val link = File(binDir, name)
                val target = File(nativeLibDir, soName)
                if (target.exists() && !link.exists()) {
                    Runtime.getRuntime()
                        .exec(arrayOf("ln", "-sf", target.absolutePath, link.absolutePath))
                        .waitFor()
                }
            }
        }

        val rootfsDir = guestRootfsDir()
        // Never write a new overlay or model selection into an old/unconfirmed
        // runtime. Migration remains owned by the explicit desktop update flow.
        if (File(rootfsDir, ".extraction_complete").exists() &&
            (!GuestRuntimeAccess.matchesTarget(this) || GuestRuntimeAccess.pending(this))) {
            showFailure(getString(R.string.tf_status_stopped), getString(R.string.tf_error_runtime_update))
            return false
        }
        if (!File(rootfsDir, ".extraction_complete").exists()) {
            showProgress(
                status = getString(R.string.tf_status_extracting),
                detail = getString(R.string.tf_progress_extracting_rootfs),
            )
            val availableBytes = StatFs(filesDir.absolutePath).availableBytes
            if (availableBytes < BuildConfig.GUEST_IMAGE_REQUIRED_BYTES) {
                showFailure(
                    status = getString(R.string.tf_status_stopped),
                    detail =
                        getString(
                            R.string.error_no_space,
                            formatSize(BuildConfig.GUEST_IMAGE_REQUIRED_BYTES),
                            formatSize(availableBytes),
                        ),
                )
                return false
            }
            rootfsDir.mkdirs()
            val extracted =
                withContext(Dispatchers.IO) {
                    // The flavour names its guest image (rootfs.bin for the desktop APK,
                    // rootfs-agent.bin for Omdroid Agent); the extractor takes the stream
                    // and sniffs the codec, so nothing below depends on the name.
                    GuestRuntimeAccess.prepareFreshRoot(this@TensorFoldActivity, rootfsDir)
                }
            if (!extracted) {
                showFailure(
                    status = getString(R.string.tf_status_stopped),
                    detail = getString(R.string.tf_error_extract_rootfs),
                )
                return false
            }
        }

        try {
            withContext(Dispatchers.IO) { GuestRuntimeAccess.prepareImageOverlays(this@TensorFoldActivity, rootfsDir) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            showFailure(getString(R.string.tf_status_stopped), getString(R.string.tf_error_runtime_update))
            return false
        }

        if (GuestRuntimeAccess.availableRoot(this) == null) {
            showFailure(getString(R.string.tf_status_stopped), getString(R.string.tf_error_runtime_update))
            return false
        }
        if (File(rootfsDir, ".extraction_complete").exists()) {
            showProgress(
                status = getString(R.string.tf_status_extracting),
                detail = getString(R.string.tf_progress_syncing_overlay),
            )
            try {
                withContext(Dispatchers.IO) {
                    val manifest = assets.open(HostRuntimeUpdate.MANIFEST_ASSET).use(HostRuntimeUpdate.Manifest::read)
                    HostRuntimeUpdate(File(filesDir, "host-runtime")).prepare(manifest, { assets.open("bootstrap.bin") }) { input, target ->
                        GuestImageInstaller.installFresh(
                            target, GuestImage("bootstrap.bin", BuildConfig.VERSION_CODE.toLong()),
                            { input }, extractor,
                        )
                    }
                    ProotLinkStorage.prepare(rootfsDir)
                    val t0 = SystemClock.elapsedRealtime()
                    val overlay = GuestOverlayAssets(assets)
                    val files = overlay.manifest()
                    val changed = GuestOverlay.sync(files, rootfsDir, overlay::open)
                    val elapsedMs = SystemClock.elapsedRealtime() - t0
                    android.util.Log.i(
                        TAG,
                        "tensorfold: guest-overlay files=${files.size} changed=${changed.size} elapsed_ms=$elapsedMs",
                    )
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "tensorfold: guest preparation failed: ${e.message}", e)
                showFailure(getString(R.string.tf_status_stopped), getString(R.string.error_host_runtime_update))
                return false
            }
        }
        return true
    }

    private fun prefixDir(): File = File(applicationContext.filesDir, "usr")

    /** The kernel's memory page size: the guest shares the kernel, so this is what the pager will see. */
    private fun pageSizeBytes(): Long =
        try {
            Os.sysconf(OsConstants._SC_PAGESIZE)
        } catch (_: Exception) {
            -1L
        }

    /** A free loopback port recorded for the explicit TCP fallback; the default launch is a unix socket. */
    private fun pickLoopbackPort(): Int =
        ServerSocket(0, 1, InetAddress.getByName(LlamaServerLaunch.LOOPBACK_HOST)).use { it.localPort }

    private fun llamaThreadPlan(): ThreadPlan {
        val cpus = Runtime.getRuntime().availableProcessors()
        val capacities =
            (0 until cpus).map { cpu ->
                try {
                    File("/sys/devices/system/cpu/cpu$cpu/cpu_capacity").readText().trim().toIntOrNull()
                } catch (_: Exception) {
                    null
                }
            }
        val docked =
            try {
                DockStatusReader.read(applicationContext).docked
            } catch (_: Exception) {
                false
            }
        return LlamaThreadPlan.decide(capacities, cpus, docked).also { plan ->
            android.util.Log.i(TAG, "tensorfold: llama threads=${plan.threads} mask=${plan.cpuMask ?: "none"} docked=$docked capacities=$capacities")
        }
    }

    private fun guestRootfsDir(): File = GuestRuntimeAccess.selectedRoot(this)

    private fun readAiLogTail(maxLines: Int = 20): String =
        try {
            val log = File(prefixDir(), "tmp/${ProotService.HEADLESS_LOG_FILE}")
            if (!log.isFile) {
                ""
            } else {
                val tail = ArrayDeque<String>(maxLines)
                log.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (tail.size == maxLines) tail.removeFirst()
                        tail.addLast(line)
                    }
                }
                tail.joinToString("\n")
            }
        } catch (_: Exception) {
            ""
        }

    private fun showProgress(
        status: String,
        detail: String,
        logTail: String = "",
    ) {
        statusLine.text = status
        pickerContainer.visibility = View.VISIBLE
        chatWebView.visibility = View.GONE
        progressCard.visibility = View.VISIBLE
        progressMessage.text = detail
        val trimmed = logTail.trim()
        if (trimmed.isNotEmpty()) {
            val lastLines = trimmed.lines().takeLast(6).joinToString("\n")
            progressLogTail.text = lastLines
            progressLogTail.visibility = View.VISIBLE
        } else {
            progressLogTail.visibility = View.GONE
        }
    }

    private fun showFailure(
        status: String,
        detail: String,
    ) {
        statusLine.text = status
        pickerContainer.visibility = View.VISIBLE
        chatWebView.visibility = View.GONE
        progressCard.visibility = View.GONE
        errorCard.visibility = View.VISIBLE
        errorText.text = detail
    }

    private fun clearError() {
        errorCard.visibility = View.GONE
        errorText.text = ""
    }

    private fun updateStartStopButton(running: Boolean) {
        val colors = palette
        if (running) {
            startStopButton.text = getString(R.string.tf_action_stop)
            startStopButton.isEnabled = true
            startStopButton.alpha = 1.0f
            startStopButton.backgroundTintList = ColorStateList.valueOf(colors.surfaceVariant)
            startStopButton.setTextColor(colors.onSurface)
            startStopButton.strokeColor = ColorStateList.valueOf(colors.accent)
            startStopButton.strokeWidth = dpToPx(1.5f)
            noModelsCard.visibility = View.GONE
        } else {
            startStopButton.text = getString(R.string.tf_action_start)
            val missingMsg = noModelsMessage
            val canStart = missingMsg == null && selectedModelId != null
            startStopButton.isEnabled = canStart
            startStopButton.alpha = 1.0f
            if (canStart) {
                startStopButton.backgroundTintList = ColorStateList.valueOf(colors.primary)
                startStopButton.setTextColor(colors.onPrimary)
                startStopButton.strokeWidth = 0
            } else {
                startStopButton.backgroundTintList = ColorStateList.valueOf(colors.surfaceVariant)
                startStopButton.setTextColor(colors.onSurfaceVariant)
                startStopButton.strokeColor = ColorStateList.valueOf(colors.outline)
                startStopButton.strokeWidth = dpToPx(1f)
            }
            if (missingMsg != null) {
                noModelsText.text = missingMsg
                noModelsCard.visibility = View.VISIBLE
            } else {
                noModelsCard.visibility = View.GONE
            }
        }
    }

    private fun applyTheme(isNight: Boolean) {
        val colors = TensorFoldPalette.forNightMode(isNight)
        palette = colors
        // Edge-to-edge (forced on targetSdk 35 and enabled via WindowCompat on API 31-34):
        // decorView fills the bottom navigation/gesture bar with `colors.background`, while
        // `brandBanner` draws the indigo -> magenta gradient behind the transparent status bar.
        window.decorView.setBackgroundColor(colors.background)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.isStatusBarContrastEnforced = false
        WindowInsetsControllerCompat(window, window.decorView).apply {
            // White status-bar icons are intentional in BOTH light and dark themes because the
            // indigo -> magenta brand gradient extends behind the status bar in both themes
            // (#FFFFFF has 5.09:1..3.24:1 dark and 9.17:1..6.07:1 light contrast). Do not flip
            // this to `!isNight`.
            isAppearanceLightStatusBars = false
            // Navigation bar is backed by `colors.background`, so dark icons in light mode and
            // light icons in dark mode.
            isAppearanceLightNavigationBars = !isNight
        }

        brandBanner.background = brandGradient(colors)
        headerTitle.setTextColor(colors.onPrimary)

        headerBar.setBackgroundColor(colors.surface)
        headerDivider.setBackgroundColor(colors.outline)
        statusLine.setTextColor(colors.onSurface)
        ramLine.setTextColor(colors.onSurfaceVariant)

        progressCard.background = roundedCard(colors.surface, colors.outline, strokeWidthDp = 1f)
        progressGradientBar.background = brandGradient(colors)
        progressMessage.setTextColor(colors.onSurface)
        progressBar.setIndicatorColor(colors.primary)
        progressBar.trackColor = colors.surfaceVariant
        progressLogTail.setTextColor(colors.onSurfaceVariant)

        errorCard.background = roundedCard(colors.errorSurface, colors.accent, strokeWidthDp = 1f)
        errorText.setTextColor(colors.onErrorSurface)
        errorCopyHint.setTextColor(colors.onSurfaceVariant)

        noModelsCard.background = roundedCard(colors.primaryContainer, colors.outline, strokeWidthDp = 1f)
        noModelsText.setTextColor(colors.onPrimaryContainer)

        modelsHeading.setTextColor(colors.onSurfaceVariant)
        wifiOnlySwitch.setTextColor(colors.onSurfaceVariant)
        val switchStates =
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked),
            )
        wifiOnlySwitch.thumbTintList =
            ColorStateList(switchStates, intArrayOf(colors.primary, colors.onSurfaceVariant))
        wifiOnlySwitch.trackTintList =
            ColorStateList(switchStates, intArrayOf(colors.primaryContainer, colors.surfaceVariant))
        thermalNotice.setTextColor(colors.onSurfaceVariant)
        chatWebView.setBackgroundColor(colors.background)
    }

    private fun isNightMode(config: Configuration): Boolean =
        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun brandGradient(colors: TensorFoldColors): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(colors.primary, colors.accent),
        )

    private fun roundedCard(
        fillColor: Int,
        strokeColor: Int,
        strokeWidthDp: Float,
        radiusDp: Float = 12f,
    ): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPxFloat(radiusDp)
            setColor(fillColor)
            val strokePx = dpToPx(strokeWidthDp)
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }

    private fun dpToPx(dp: Float): Int = dpToPxFloat(dp).toInt()

    private fun dpToPxFloat(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024 * 1024)
        return if (mb > 1024) String.format(Locale.US, "%d GB", mb / 1024) else String.format(Locale.US, "%d MB", mb)
    }

    companion object {
        private const val TAG = "Phoshdroid"
        private const val PREFS_NAME = "tensorfold_prefs"
        private const val KEY_SELECTED_MODEL = "selected_model_id"
        private const val KEY_WIFI_ONLY = "wifi_only_downloads"
        private const val KEY_DOWNLOAD_CONFIRMED = "download_confirmed_once"
        private const val PREVIOUS_SESSION_STOP_TIMEOUT_MS = 5_000L
        private const val READY_POLL_INTERVAL_MS = 400L

        @Volatile
        private var startInProgress = false

        @Volatile
        private var engineReady = false

        @Volatile
        private var lastHandledExitAtMs = 0L

        @Volatile
        private var lastHandledDownloadTerminalAtMs = 0L
    }
}
