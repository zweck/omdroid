package com.phoshdroid.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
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
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.switchmaterial.SwitchMaterial
import com.phoshdroid.app.agent.EngineProbeStatus
import com.phoshdroid.app.agent.VoiceBridge
import com.phoshdroid.app.agent.VoiceChoice
import com.phoshdroid.app.agent.VoiceRanking
import com.phoshdroid.app.agent.VoiceSnapshot
import com.phoshdroid.app.ai.AiModelFile
import com.phoshdroid.app.ai.AppearancePreferences
import com.phoshdroid.app.ai.DownloadNetworkDecision
import com.phoshdroid.app.ai.DownloadSpacePlan
import com.phoshdroid.app.ai.MatrixSplashView
import com.phoshdroid.app.ai.ModelCatalogue
import com.phoshdroid.app.ai.ModelCatalogueStore
import com.phoshdroid.app.ai.HuggingFaceGgufImporter
import com.phoshdroid.app.ai.resolveNight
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
import com.phoshdroid.app.ai.TensorFoldMasthead
import com.phoshdroid.app.ai.TensorFoldPalette
import com.phoshdroid.app.ai.TensorFoldReadinessDecision
import com.phoshdroid.app.ai.TensorFoldSessionStatus
import com.phoshdroid.app.ai.TensorFoldStartAction
import com.phoshdroid.app.ai.TensorFoldWaitPhase
import com.phoshdroid.app.extraction.AssetExtractor
import com.phoshdroid.app.extraction.GuestImage
import com.phoshdroid.app.extraction.GuestImageInstaller
import com.phoshdroid.app.extraction.OverlayBackup
import com.phoshdroid.app.launch.GuestRuntimeAccess
import com.phoshdroid.app.proot.ProotLinkStorage
import com.phoshdroid.app.launch.OverlayOta
import com.phoshdroid.app.launch.GuestPrefixSeed
import com.phoshdroid.app.launch.GuestPrefixSeedAssets
import com.phoshdroid.app.launch.SessionPrep
import com.phoshdroid.app.proot.HeadlessExitEvent
import com.phoshdroid.app.proot.ProotService
import com.phoshdroid.app.storage.AgentStorage
import com.phoshdroid.app.storage.ModelsMigrationOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalTime
import java.util.Locale

/**
 * Headless TensorFold entry point: boots the guest via `/etc/phoshdroid/ai/omdroid-ai.sh` without
 * cage, Hyprland or Quickshell, enforces the free-RAM gate, shows a model picker from `models.json`,
 * displays startup progress states, and presents the local chat page (`http://127.0.0.1:8081`) in
 * a WebView once the engine is answering.
 */
class TensorFoldActivity : AppCompatActivity() {
    private lateinit var rootContainer: LinearLayout
    private lateinit var masthead: LinearLayout
    private lateinit var mastheadBrand: TextView
    private lateinit var mastheadClock: TextView
    private lateinit var mastheadModel: TextView
    private lateinit var statusDot: TextView
    private lateinit var headerDivider: View
    private lateinit var contentFrame: FrameLayout
    private lateinit var statusLine: TextView
    private lateinit var ramLine: TextView
    private lateinit var startStopButton: MaterialButton
    private lateinit var openChatButton: MaterialButton
    private lateinit var pickerContainer: ScrollView
    private lateinit var loadingSplash: LinearLayout
    private lateinit var matrixSplashView: MatrixSplashView
    private lateinit var splashStatusDot: TextView
    private lateinit var splashStatusWord: TextView
    private lateinit var progressCard: LinearLayout
    private lateinit var progressRule: View
    private lateinit var progressMessage: TextView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var progressLogTail: TextView
    private lateinit var errorCard: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var errorCopyHint: TextView
    private lateinit var errorRecoveryButton: MaterialButton
    private lateinit var noModelsCard: LinearLayout
    private lateinit var noModelsText: TextView
    private lateinit var modelsHeading: TextView
    private lateinit var modelsHeaderDivider: View
    private lateinit var wifiOnlySwitch: SwitchMaterial
    private lateinit var modelListContainer: LinearLayout
    private lateinit var voiceRow: LinearLayout
    private lateinit var voiceHeading: TextView
    private lateinit var voiceQualityBadge: TextView
    private lateinit var voiceSummary: TextView
    private lateinit var voiceChangeHint: TextView
    private lateinit var voicePoorQualityNotice: TextView
    private lateinit var voiceTtsSettingsButton: MaterialButton
    private lateinit var voiceLogLine: TextView
    private lateinit var voiceSectionDivider: View
    private lateinit var thermalNotice: TextView
    private lateinit var chatWebView: WebView
    private lateinit var monoTypeface: Typeface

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
    /**
     * The palette the panel is painted with. `system` follows the phone; an explicit choice in the
     * appearance preference overrides it. The chat page resolves its own palette from the same
     * signal, so the masthead and the page agree in either mode.
     */
    private var paletteIsNight: Boolean = TensorFoldPalette.DEFAULT_IS_NIGHT
    private var palette: TensorFoldColors = TensorFoldPalette.LIGHT
    private var voiceBridge: VoiceBridge? = null
    private var voiceSnapshot: VoiceSnapshot = VoiceSnapshot()
    private var voiceSheetDialog: BottomSheetDialog? = null
    private var voiceSheetBinding: VoiceSheetBinding? = null
    private var voiceSheetShowAllLanguages = false
    private var openedSystemTtsSettings = false

    /**
     * The masthead clock ticks on the next minute boundary, not every second: it prints `HH:MM`,
     * so a per-second handler would burn wakeups for no visible change.
     */
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockTick =
        object : Runnable {
            override fun run() {
                refreshMastheadClock()
                val now = System.currentTimeMillis()
                clockHandler.postDelayed(this, 60_000L - now % 60_000L)
            }
        }

    private data class ModelRowBinding(
        val statusView: TextView,
        val progressContainer: LinearLayout,
        val progressBar: LinearProgressIndicator,
        val progressText: TextView,
    )

    private data class VoiceSheetBinding(
        val allowNetworkSwitch: SwitchMaterial,
        val listContainer: LinearLayout,
        val languagesButton: MaterialButton,
        val logContainer: LinearLayout,
        val logBody: TextView,
        val sampleButton: MaterialButton,
        var updatingToggle: Boolean = false,
    )

    private val notificationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { /* proceed regardless */ }

    /**
     * Asked the first time the chat page starts listening. The bridge makes available() return
     * "0" after a denial so the page hides its voice controls.
     */
    private val micPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted -> voiceBridge?.onMicPermissionResult(granted) }

    override fun onCreate(savedInstanceState: Bundle?) {
        // ONE switch decides the appearance: the stored choice (system unless set). It sets the
        // AppCompat night mode — so every resource, theme attribute and dialog resolves the same
        // way — and the palette that `applyTheme` paints with. The stored appearance decides;
        // `system` follows the phone, and the chat page resolves the same signal, so the two
        // cannot disagree.
        paletteIsNight = resolveNight(AppearancePreferences.read(this), systemNight())
        delegate.localNightMode = appCompatNightMode(paletteIsNight)
        super.onCreate(savedInstanceState)
        // Draw edge-to-edge consistently on Android 12-16 so the masthead extends behind the
        // status bar and window.decorView's background fills the navigation bar area.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_tensorfold)

        rootContainer = findViewById(R.id.rootContainer)
        masthead = findViewById(R.id.masthead)
        mastheadBrand = findViewById(R.id.mastheadBrand)
        mastheadClock = findViewById(R.id.mastheadClock)
        mastheadModel = findViewById(R.id.mastheadModel)
        statusDot = findViewById(R.id.statusDot)
        headerDivider = findViewById(R.id.headerDivider)
        contentFrame = findViewById(R.id.contentFrame)
        statusLine = findViewById(R.id.statusLine)
        ramLine = findViewById(R.id.ramLine)
        startStopButton = findViewById(R.id.startStopButton)
        openChatButton = findViewById(R.id.openChatButton)
        pickerContainer = findViewById(R.id.pickerContainer)
        loadingSplash = findViewById(R.id.loadingSplash)
        matrixSplashView = findViewById(R.id.matrixSplashView)
        splashStatusDot = findViewById(R.id.splashStatusDot)
        splashStatusWord = findViewById(R.id.splashStatusWord)
        progressCard = findViewById(R.id.progressCard)
        progressRule = findViewById(R.id.progressRule)
        progressMessage = findViewById(R.id.progressMessage)
        progressBar = findViewById(R.id.progressBar)
        progressLogTail = findViewById(R.id.progressLogTail)
        errorCard = findViewById(R.id.errorCard)
        errorText = findViewById(R.id.errorText)
        errorCopyHint = findViewById(R.id.errorCopyHint)
        errorRecoveryButton =
            MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                text = "Refresh runtime"
                isAllCaps = true
                letterSpacing = 0.12f
                textSize = 11f
                cornerRadius = 0
                minHeight = dpToPx(48f)
                visibility = View.GONE
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = dpToPx(10f)
                    }
            }
        errorCard.addView(errorRecoveryButton)
        noModelsCard = findViewById(R.id.noModelsCard)
        noModelsText = findViewById(R.id.noModelsText)
        modelsHeading = findViewById(R.id.modelsHeading)
        modelsHeaderDivider = findViewById(R.id.modelsHeaderDivider)
        wifiOnlySwitch = findViewById(R.id.wifiOnlySwitch)
        modelListContainer = findViewById(R.id.modelListContainer)
        voiceRow = findViewById(R.id.voiceRow)
        voiceHeading = findViewById(R.id.voiceHeading)
        voiceQualityBadge = findViewById(R.id.voiceQualityBadge)
        voiceSummary = findViewById(R.id.voiceSummary)
        voiceChangeHint = findViewById(R.id.voiceChangeHint)
        voicePoorQualityNotice = findViewById(R.id.voicePoorQualityNotice)
        voiceTtsSettingsButton = findViewById(R.id.voiceTtsSettingsButton)
        voiceLogLine = findViewById(R.id.voiceLogLine)
        voiceSectionDivider = findViewById(R.id.voiceSectionDivider)
        thermalNotice = findViewById(R.id.thermalNotice)
        chatWebView = findViewById(R.id.chatWebView)
        monoTypeface = ResourcesCompat.getFont(this, R.font.jetbrains_mono) ?: Typeface.MONOSPACE
        errorRecoveryButton.typeface = monoTypeface
        matrixSplashView.setMonoTypeface(monoTypeface)

        palette = TensorFoldPalette.forNightMode(paletteIsNight)

        val mastheadBaseLeft = masthead.paddingLeft
        val mastheadBaseTop = masthead.paddingTop
        val mastheadBaseRight = masthead.paddingRight
        val mastheadBaseBottom = masthead.paddingBottom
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
            // Extend the paper masthead behind the status bar (and side cutouts) while keeping
            // its own XML padding below the status-bar inset.
            masthead.setPadding(
                mastheadBaseLeft + edgeBars.left,
                mastheadBaseTop + edgeBars.top,
                mastheadBaseRight + edgeBars.right,
                mastheadBaseBottom,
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

        // The chat page's microphone and speaker. Created before configureWebView() so the
        // interface is registered before the first page load.
        voiceBridge =
            VoiceBridge(
                activity = this,
                webView = chatWebView,
                requestMicPermission = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                isNetworkOnline = { readNetworkStatus().first },
                onVoiceStateChanged = { snapshot ->
                    voiceSnapshot = snapshot
                    renderVoiceRow(snapshot)
                    renderVoiceSheet(snapshot)
                },
            )
        voiceRow.setOnClickListener { openVoiceSheet() }
        voiceTtsSettingsButton.setOnClickListener { openSystemTtsSettings() }
        configureWebView()
        openChatButton.setOnClickListener {
            if (engineReady) showChatReady()
        }
        findViewById<MaterialButton>(R.id.addModelButton).setOnClickListener { showAddModelDialog() }
        wifiOnlySwitch.isChecked = isWifiOnlyEnabled()
        wifiOnlySwitch.setOnCheckedChangeListener { _, isChecked ->
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_WIFI_ONLY, isChecked)
                .apply()
        }
        applyTheme(paletteIsNight)
        loadCatalogue()
        refreshRamReadout()

        startStopButton.setOnClickListener {
            if (startInProgress) return@setOnClickListener
            if (ProotService.isHeadlessRunning()) {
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
        matrixSplashView.setActivityResumed(true)
        voiceBridge?.onResume()
        if (openedSystemTtsSettings) {
            openedSystemTtsSettings = false
            voiceBridge?.refreshEnginesAndRebind()
        }
        startMastheadClock()
        refreshInstalledModels()
        refreshRamReadout()
        syncEntryState()
    }

    override fun onPause() {
        // No microphone, no speech, and no splash rain animation once the screen leaves the
        // foreground; a resume re-enables them without recreating anything.
        matrixSplashView.setActivityResumed(false)
        clockHandler.removeCallbacks(clockTick)
        voiceBridge?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        matrixSplashView.setActivityResumed(false)
        clockHandler.removeCallbacks(clockTick)
        ramWarningDialog?.dismiss()
        ramWarningDialog = null
        activeActionDialog?.dismiss()
        activeActionDialog = null
        voiceSheetDialog?.dismiss()
        voiceSheetDialog = null
        voiceSheetBinding = null
        activeJob?.cancel()
        activeJob = null
        // Never stop ProotService here: the foreground service + wake lock keep inference alive
        // while the screen is off or the user switches apps.
        voiceBridge?.shutdown()
        voiceBridge = null
        chatWebView.stopLoading()
        chatWebView.destroy()
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        chatWebView.setBackgroundColor(palette.background)
        voiceBridge?.let { bridge ->
            // Only the local chat page can load here (see shouldOverrideUrlLoading below), and the
            // page degrades gracefully in a plain browser when this object is absent.
            chatWebView.addJavascriptInterface(bridge, VoiceBridge.JS_NAME)
        }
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

                override fun onPageCommitVisible(
                    view: WebView?,
                    url: String?,
                ) {
                    if (engineReady && TensorFoldEndpoints.isAllowedChatUrl(url)) {
                        hideSplash()
                    }
                }

                override fun onPageFinished(
                    view: WebView?,
                    url: String?,
                ) {
                    if (engineReady && TensorFoldEndpoints.isAllowedChatUrl(url)) {
                        hideSplash()
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    if (request?.isForMainFrame == true && engineReady) {
                        // Let the picker's "Open chat" button reload the page instead of showing
                        // the same failed load again.
                        webViewLoadedForCurrentSession = false
                        val description = error?.description?.toString() ?: "connection error"
                        showFailure(
                            detail = getString(R.string.tf_error_webview, description),
                        )
                    }
                }
            }
    }

    private fun loadCatalogue() {
        try {
            val loaded = ModelCatalogueStore.load(this)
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
                detail = getString(R.string.tf_error_catalogue, e.message ?: e.javaClass.simpleName),
                starting = false,
                headlessRunning = false,
            )
        }
    }

    private fun showAddModelDialog() {
        val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dpToPx(20f), dpToPx(8f), dpToPx(20f), 0) }
        val nameInput = EditText(this).apply { hint = "Название модели"; isSingleLine = true; setTextColor(palette.onSurface) }
        val urlInput = EditText(this).apply { hint = "https://huggingface.co/автор/модель"; isSingleLine = true; setTextColor(palette.onSurface) }
        fields.addView(nameInput); fields.addView(urlInput)
        val dialog = MaterialAlertDialogBuilder(this).setTitle("Добавить модель")
            .setMessage("Вставь ссылку на публичный репозиторий Hugging Face с GGUF-файлами.")
            .setView(fields).setNegativeButton("Отмена", null).setPositiveButton("Применить", null).create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameInput.text.toString().trim(); val url = urlInput.text.toString().trim()
                if (name.isBlank()) { nameInput.error = "Введи название модели"; return@setOnClickListener }
                if (url.isBlank()) { urlInput.error = "Вставь ссылку Hugging Face"; return@setOnClickListener }
                dialog.dismiss(); inspectHuggingFaceModel(url, name)
            }
        }
        dialog.show()
    }

    private fun inspectHuggingFaceModel(url: String, name: String) {
        Toast.makeText(this, "Проверяю репозиторий Hugging Face…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { HuggingFaceGgufImporter.inspect(url, name) }
                val options = result.alternatives
                if (options.size == 1) saveCustomModel(options.first()) else {
                    val labels = options.map { it.name + " · " + ModelDownloadPlan.formatBytes(it.totalDownloadBytes) }.toTypedArray()
                    MaterialAlertDialogBuilder(this@TensorFoldActivity).setTitle("Выбери вариант GGUF")
                        .setItems(labels) { _, which -> saveCustomModel(options[which]) }.setNegativeButton("Отмена", null).show()
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Hugging Face model import failed", e)
                MaterialAlertDialogBuilder(this@TensorFoldActivity).setTitle("Не удалось добавить модель")
                    .setMessage(e.message ?: "Проверь ссылку и подключение к интернету.").setPositiveButton("Понятно", null).show()
            }
        }
    }

    private fun saveCustomModel(entry: ModelEntry) {
        try { ModelCatalogueStore.add(this, entry); loadCatalogue(); Toast.makeText(this, "Модель добавлена: " + entry.name, Toast.LENGTH_LONG).show() }
        catch (e: Exception) { showDownloadError(e.message ?: "Не удалось сохранить модель") }
    }
    private fun ensureAgentModelsMigrated(rootfs: File) {
        val outcome =
            try {
                AgentStorage.ensureModelsMigrated(rootfs) { msg ->
                    android.util.Log.i(TAG, msg)
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "agent-storage: models migration failed", e)
                val detail = "Could not migrate existing models to app storage: ${e.message ?: e.javaClass.simpleName}"
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    if (!isFinishing && !isDestroyed) showDownloadError(detail)
                } else {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) showDownloadError(detail)
                    }
                }
                return
            } ?: return
        when (outcome) {
            is ModelsMigrationOutcome.Migrated -> {
                val msg =
                    getString(
                        R.string.tf_models_migrated_toast,
                        outcome.movedEntries.size,
                        ModelDownloadPlan.formatBytes(outcome.totalBytes),
                    )
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                } else {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            is ModelsMigrationOutcome.SkippedTargetNotEmpty -> {
                android.util.Log.w(
                    TAG,
                    "agent-storage: skipped models migration; ${outcome.legacyReport.summary()}; " +
                        "target already contains ${outcome.existingEntries.joinToString(", ")}",
                )
            }
            is ModelsMigrationOutcome.SkippedAlreadyMigrated -> {
                if (outcome.legacyReport.hasModels) {
                    android.util.Log.w(
                        TAG,
                        "agent-storage: migration marker present but legacy rootfs still has ${outcome.legacyReport.summary()}",
                    )
                }
            }
            ModelsMigrationOutcome.SkippedNothingToMigrate -> Unit
        }
    }

    private fun refreshInstalledModels() {
        val loaded = catalogue ?: return
        val rootfs = guestRootfsDir()
        ensureAgentModelsMigrated(rootfs)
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
        refreshMastheadModel()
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
        val catalogueKey = catalogue?.models?.joinToString(",") { it.id }.orEmpty()
        return "$catalogueKey|$installedKey|$selectedModelId|$sessionBusy|$phaseKey|$stagedKey"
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
        val runningModelPath =
            ProotService.currentHeadlessModelPath
                ?: if (startInProgress) selectedModel()?.path else null

        for (entry in entries) {
            val row = inflater.inflate(R.layout.item_tensorfold_model, modelListContainer, false)
            val installed = entry.path in installedModelPaths
            val isSelected = installed && entry.id == selectedModelId
            val isRunningModel = sessionBusy && runningModelPath != null && entry.path == runningModelPath
            val rowSelectable = installed && !sessionBusy
            val dl = downloadState
            val isDownloadingThis = dl is ModelDownloadState.Downloading && dl.modelId == entry.id
            val isVerifyingThis = dl is ModelDownloadState.Verifying && dl.modelId == entry.id
            val isActiveDownloadThis = isDownloadingThis || isVerifyingThis
            val otherDownloadActive = activeDownloadId != null && activeDownloadId != entry.id
            val stagedBytes = if (!installed && !isActiveDownloadThis) stagedBytesByModelId[entry.id] ?: 0L else 0L
            val isResumable = !installed && !isActiveDownloadThis && stagedBytes > 0L

            // Flat rows separated by hairlines: no card, no stroke, no shadow, and no fill even on
            // the selected row — the 2 dp vermilion rule and the accent radio carry the state.
            row.background = flatFill(Color.TRANSPARENT)
            row.findViewById<View>(R.id.modelActiveRule).visibility =
                if (isSelected) View.VISIBLE else View.INVISIBLE
            row.findViewById<View>(R.id.modelRowDivider).setBackgroundColor(colors.outline)

            val radio = row.findViewById<RadioButton>(R.id.modelRadio)
            radio.isChecked = isSelected
            radio.isEnabled = installed
            radio.buttonTintList =
                ColorStateList.valueOf(
                    when {
                        !installed -> colors.outline
                        isSelected -> colors.accent
                        else -> colors.onSurfaceVariant
                    },
                )

            val nameView = row.findViewById<TextView>(R.id.modelName)
            nameView.text = entry.name
            nameView.setTextColor(
                if (installed || isActiveDownloadThis) colors.onSurface else colors.onSurfaceVariant,
            )

            val statusView = row.findViewById<TextView>(R.id.modelStatus)
            // Status is type, not a pill: tracked small caps, accent only where the state is a
            // live signal (downloading/verifying/in use) or an absence (not installed).
            statusView.background = null
            when {
                isDownloadingThis -> {
                    statusView.text = getString(R.string.tf_status_downloading)
                    statusView.setTextColor(colors.accentText)
                }
                isVerifyingThis -> {
                    statusView.text = getString(R.string.tf_status_verifying)
                    statusView.setTextColor(colors.accentText)
                }
                isResumable -> {
                    statusView.text = getString(R.string.tf_status_resumable)
                    statusView.setTextColor(colors.accentText)
                }
                !installed -> {
                    statusView.text = getString(R.string.tf_status_not_installed)
                    statusView.setTextColor(colors.accentText)
                }
                isRunningModel -> {
                    statusView.text = getString(R.string.tf_status_in_use)
                    statusView.setTextColor(colors.accentText)
                }
                else -> {
                    statusView.text = entry.statusLabel()
                    statusView.setTextColor(
                        if (entry.status == ModelEntry.STATUS_VERIFIED_ADRENO_840) {
                            colors.onSurface
                        } else {
                            colors.onSurfaceVariant
                        },
                    )
                }
            }

            val weightsView = row.findViewById<TextView>(R.id.modelWeights)
            weightsView.text =
                if (entry.llamaCpp != null) {
                    // Paged experts: the file size is not the footprint, and saying it needs 23 GiB of
                    // free RAM for a model that starts in 6 GiB contradicted the start dialog.
                    getString(
                        R.string.tf_model_weights_paged,
                        entry.weightsGib,
                        entry.ramGib,
                        RamGate.requiredGibFor(entry),
                    )
                } else {
                    getString(R.string.tf_model_weights, entry.weightsGib, RamGate.requiredGibFor(entry))
                }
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
                    // Removing the model the session is using cannot act from here: the
                    // Start/Stop control above is the one that releases it.
                    primaryAction.isEnabled = !isRunningModel
                    if (isRunningModel) {
                        primaryAction.backgroundTintList = ColorStateList.valueOf(colors.surfaceVariant)
                        primaryAction.setTextColor(colors.onSurfaceVariant)
                        primaryAction.strokeColor = ColorStateList.valueOf(colors.outline)
                        primaryAction.strokeWidth = dpToPx(1f)
                    } else {
                        val deleteFill = if (isSelected) colors.surface else colors.surfaceVariant
                        primaryAction.backgroundTintList = ColorStateList.valueOf(deleteFill)
                        primaryAction.setTextColor(colors.accentText)
                        primaryAction.strokeColor = ColorStateList.valueOf(colors.outline)
                        primaryAction.strokeWidth = dpToPx(1f)
                    }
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
                        refreshMastheadModel()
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
                            updateSessionBar()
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
                            if (AgentRuntimeRecovery.isStandaloneAgentFlavour(BuildConfig.FLAVOR) &&
                                state.message.contains("runtime needs an update", ignoreCase = true)
                            ) {
                                showIncompatibleAgentRecovery(openDialog = false)
                            } else {
                                showDownloadError(state.message)
                            }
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

        val rootfs = guestRootfsDir()
        ensureAgentModelsMigrated(rootfs)
        val alreadyStaged = ModelDownloadPlan.scanStagedBytes(entry, rootfs)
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
                    if (ModelDownloadService.state.value.activeModelId() == entry.id) {
                        return@withContext "download is in progress for ${entry.name}"
                    }
                    try {
                        val root = guestRootfsDir()
                        ensureAgentModelsMigrated(root)
                        val targetDir = File(ModelSelection.resolveModelsDir(root), entry.path)
                        if (ModelDownloadPlan.deleteInstalledModel(root, entry.path)) null else "could not remove ${targetDir.path}"
                    } catch (e: Exception) {
                        e.message ?: "could not remove model files"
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
            updateSessionBar()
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
                            val root = guestRootfsDir()
                            ensureAgentModelsMigrated(root)
                            check(ModelDownloadPlan.discardStagedModel(root, entry.path)) {
                                "Could not discard staged files"
                            }
                            null
                        } catch (e: Exception) {
                            e.message ?: "could not discard staged files"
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
        // A squared sheet with one hairline: dialogs carry the same editorial chrome as the panel,
        // in the same mono face, and never a gradient.
        dialog.window?.setBackgroundDrawable(
            roundedCard(colors.surface, colors.outline, strokeWidthDp = 1f, radiusDp = 0f),
        )
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.apply {
            setTextColor(colors.onSurface)
            typeface = monoTypeface
        }
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            setTextColor(colors.onSurfaceVariant)
            typeface = monoTypeface
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            setTextColor(if (positiveAccent) colors.accentText else colors.onSurface)
            typeface = monoTypeface
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
            setTextColor(colors.onSurfaceVariant)
            typeface = monoTypeface
        }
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
        updateSessionBar()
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
        val (availBytes, _) = readMemoryInfo()
        val availGib = availBytes.toDouble() / RamGate.BYTES_PER_GIB
        ramLine.text = getString(R.string.tf_free_ram, availGib)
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
        hideSplash()
        pickerContainer.visibility = View.VISIBLE
        val headline = getString(R.string.tf_error_exited, event.exitCode)
        val tail = event.outputTail.trim().ifEmpty { readAiLogTail() }
        val detail = if (tail.isEmpty()) headline else "$headline\n\n$tail"
        showFailure(
            detail = detail,
            starting = false,
            headlessRunning = false,
        )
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
                updateSessionBar(starting = true, headlessRunning = false)
                renderModelRows()
                showProgress(
                    detail = getString(R.string.tf_progress_starting_session),
                )
                if (activeJob?.isActive != true && ProotService.isHeadlessRunning()) {
                    attachReadinessPoller()
                }
            }
            TensorFoldEntryAction.SHOW_READY -> {
                updateSessionBar(starting = false, headlessRunning = true)
                renderModelRows()
                showChatReady()
            }
            TensorFoldEntryAction.ATTACH_WAITING -> {
                updateSessionBar(starting = false, headlessRunning = true)
                renderModelRows()
                showProgress(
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
                hideSplash()
                pickerContainer.visibility = View.VISIBLE
                updateSessionBar(starting = false, headlessRunning = false)
                renderModelRows()
            }
        }
    }

    private fun startSelectedModel(confirmLowRam: Boolean = false) {
        val loaded = catalogue
        if (loaded != null) {
            val rootfs = guestRootfsDir()
            ensureAgentModelsMigrated(rootfs)
            installedModelPaths = ModelSelection.scanInstalledPaths(loaded, rootfs)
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
                    detail = getString(R.string.tf_error_no_model),
                    starting = false,
                    headlessRunning = false,
                )
            }
            is TensorFoldStartAction.ModelNotInstalled -> {
                selectedModelId = null
                noModelsMessage = decision.message
                refreshMastheadModel()
                updateSessionBar(starting = false, headlessRunning = false)
                renderModelRows()
            }
            is TensorFoldStartAction.FallbackToInstalled -> {
                selectedModelId = decision.model.id
                noModelsMessage = null
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putString(KEY_SELECTED_MODEL, decision.model.id)
                    .apply()
                refreshMastheadModel()
                showFailure(
                    detail = getString(R.string.tf_fallback_to_installed, decision.model.name),
                    starting = false,
                    headlessRunning = false,
                )
                renderModelRows()
            }
            TensorFoldStartAction.AlreadyRunning -> Unit
            is TensorFoldStartAction.BlockedByRam -> {
                android.util.Log.i(TAG, "tensorfold: start blocked by RAM gate: ${decision.check.message}")
                showFailure(
                    detail = decision.check.message,
                    starting = false,
                    headlessRunning = false,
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
            showFailure(
                detail = pageCheck.message,
                starting = false,
                headlessRunning = false,
            )
            return
        }
        clearError(refreshBar = false)
        ProotService.clearHeadlessExitEvent()
        requestNotificationPermission()
        startInProgress = true
        engineReady = false
        webViewLoadedForCurrentSession = false
        showProgress(detail = getString(R.string.tf_progress_starting_session))
        renderModelRows()

        activeJob?.cancel()
        activeJob =
            lifecycleScope.launch {
                try {
                    if (stopDesktopFirst || ProotService.hasLiveProcesses()) {
                        showProgress(
                            detail = getString(R.string.tf_progress_stopping_desktop),
                        )
                        withContext(Dispatchers.IO) {
                            ProotService.stopAndAwait(applicationContext, PREVIOUS_SESSION_STOP_TIMEOUT_MS)
                        }
                    }

                    val prepared = prepareGuestEnvironment()
                    if (!prepared) {
                        startInProgress = false
                        hideSplash()
                        updateSessionBar(starting = false, headlessRunning = false)
                        renderModelRows()
                        return@launch
                    }

                    val tmpDir = File(prefixDir(), "tmp")
                    withContext(Dispatchers.IO) {
                        SessionPrep(tmpDir).prepare(keepXServer = true)
                        RootBrokerToken.writeFresh(File(tmpDir, "omarchy-runtime"))
                        GuestRuntimeAccess.withWritableRoot(this@TensorFoldActivity) { root ->
                            ensureAgentModelsMigrated(root)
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
                        detail = getString(R.string.tf_progress_starting_session),
                    )
                    ProotService.startHeadless(
                        context = this@TensorFoldActivity,
                        modelName = model.name,
                        modelPath = model.path,
                    )
                    startInProgress = false
                    refreshMastheadModel()
                    updateSessionBar(starting = false, headlessRunning = true)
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
                        detail = "Startup failed: ${e.message ?: e.javaClass.simpleName}",
                        starting = false,
                        headlessRunning = false,
                    )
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
                                    getString(R.string.tf_error_stopped)
                                }
                            val tail = ProotService.lastHeadlessOutput.trim().ifEmpty { readAiLogTail() }
                            val detail = if (tail.isEmpty()) headline else "$headline\n\n$tail"
                            showFailure(
                                detail = detail,
                                starting = false,
                                headlessRunning = false,
                            )
                        }
                        TensorFoldFailureReason.TIMED_OUT -> {
                            ProotService.stop(applicationContext)
                            val tail = ProotService.lastHeadlessOutput.trim().ifEmpty { readAiLogTail() }
                            val base = getString(R.string.tf_error_timeout)
                            val detail = if (tail.isEmpty()) base else "$base\n\n$tail"
                            showFailure(
                                detail = detail,
                                starting = false,
                                headlessRunning = false,
                            )
                        }
                    }
                    renderModelRows()
                    return
                }
            }
        }
    }

    private fun updateWaitingPhase(phase: TensorFoldWaitPhase) {
        val progressRes =
            when (phase) {
                TensorFoldWaitPhase.STARTING_SESSION -> R.string.tf_progress_starting_session
                TensorFoldWaitPhase.WAITING_FOR_ENGINE -> R.string.tf_progress_waiting_engine
                TensorFoldWaitPhase.WAITING_FOR_PROXY -> R.string.tf_progress_waiting_proxy
            }
        showProgress(
            detail = getString(progressRes),
            logTail = ProotService.lastHeadlessOutput,
        )
    }

    private fun showChatReady() {
        errorCard.visibility = View.GONE
        pickerContainer.visibility = View.GONE
        chatWebView.visibility = View.VISIBLE
        refreshMastheadModel()
        updateSessionBar(starting = false, headlessRunning = true)
        if (!webViewLoadedForCurrentSession) {
            // Keep the loading splash above WebView until the chat page commits its first frame,
            // preventing a flash of either the model picker or an empty WebView underneath.
            loadingSplash.visibility = View.VISIBLE
            progressCard.visibility = View.VISIBLE
            progressMessage.text = getString(R.string.tf_progress_opening_chat)
            progressLogTail.visibility = View.GONE
            webViewLoadedForCurrentSession = true
            chatWebView.loadUrl(TensorFoldEndpoints.CHAT_UI_URL)
        } else {
            hideSplash()
        }
    }

    private fun stopSession() {
        activeJob?.cancel()
        activeJob = null
        startInProgress = false
        engineReady = false
        webViewLoadedForCurrentSession = false
        ProotService.stop(applicationContext)
        RootBrokerToken.clear(File(prefixDir(), "tmp/omarchy-runtime"))
        chatWebView.stopLoading()
        chatWebView.loadUrl("about:blank")
        chatWebView.visibility = View.GONE
        hideSplash()
        pickerContainer.visibility = View.VISIBLE
        clearError(refreshBar = false)
        refreshInstalledModels()
        refreshMastheadModel(useRunningModel = false)
        updateSessionBar(starting = false, headlessRunning = false)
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
                    detail = getString(R.string.tf_error_extract_bootstrap),
                    starting = false,
                    headlessRunning = false,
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

        var rootfsDir = guestRootfsDir()
        if (AgentRuntimeRecovery.isStandaloneAgentFlavour(BuildConfig.FLAVOR) &&
            GuestRuntimeAccess.pending(this)
        ) {
            withContext(Dispatchers.IO) { GuestRuntimeAccess.rejectUnconfirmed(applicationContext) }
            rootfsDir = guestRootfsDir()
        }
        // Never write a new overlay or model selection into an old/unconfirmed
        // runtime. On the desktop flavour migration stays owned by LauncherActivity;
        // on standalone Agent (no LauncherActivity) offer data-preserving recovery.
        if (File(rootfsDir, ".extraction_complete").exists() &&
            (!GuestRuntimeAccess.matchesTarget(this) || GuestRuntimeAccess.pending(this))) {
            handleIncompatibleRuntime()
            return false
        }
        if (!File(rootfsDir, ".extraction_complete").exists()) {
            showProgress(
                detail = getString(R.string.tf_progress_extracting_rootfs),
            )
            val availableBytes = StatFs(filesDir.absolutePath).availableBytes
            if (availableBytes < BuildConfig.GUEST_IMAGE_REQUIRED_BYTES) {
                showFailure(
                    detail =
                        getString(
                            R.string.error_no_space,
                            formatSize(BuildConfig.GUEST_IMAGE_REQUIRED_BYTES),
                            formatSize(availableBytes),
                        ),
                    starting = false,
                    headlessRunning = false,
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
                    detail = getString(R.string.tf_error_extract_rootfs),
                    starting = false,
                    headlessRunning = false,
                )
                return false
            }
        }

        try {
            withContext(Dispatchers.IO) { GuestRuntimeAccess.prepareImageOverlays(this@TensorFoldActivity, rootfsDir) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            handleIncompatibleRuntime()
            return false
        }

        if (GuestRuntimeAccess.availableRoot(this) == null) {
            handleIncompatibleRuntime()
            return false
        }
        if (File(rootfsDir, ".extraction_complete").exists()) {
            showProgress(
                detail = getString(R.string.tf_progress_syncing_overlay),
            )
            try {
                withContext(Dispatchers.IO) {
                    // Headless sessions never start NativeAudio (ProotService.startSession returns
                    // before NativeAudio for SessionKind.AI), so skip HostRuntimeUpdate here.
                    // Desktop sessions still prepare files/host-runtime/<sha> in LauncherActivity.
                    ProotLinkStorage.prepare(rootfsDir)
                    val t0 = SystemClock.elapsedRealtime()
                    // The verified downloaded overlay when its generation is above this APK's, else the APK's.
                    val synced = OverlayOta.syncGuest(applicationContext, rootfsDir)
                    val elapsedMs = SystemClock.elapsedRealtime() - t0
                    android.util.Log.i(
                        TAG,
                        "tensorfold: guest-overlay source=${synced.origin} changed=${synced.changed.size} elapsed_ms=$elapsedMs",
                    )
                    OverlayOta.maybeAutoCheck(applicationContext)
                    // The baked prefix seed, written once per seed version so the first engine start
                    // loads the system prompt instead of prefilling it. An APK without a seed (the
                    // desktop flavour's headless mode, CI) or a guest that cannot take it only costs
                    // that prefill: never the session.
                    try {
                        val seedAssets = GuestPrefixSeedAssets(assets)
                        val seedFiles = seedAssets.manifest()
                        val seedStart = SystemClock.elapsedRealtime()
                        val placed = GuestPrefixSeed.sync(seedFiles, rootfsDir, seedAssets::open)
                        android.util.Log.i(
                            TAG,
                            "tensorfold: prefix-seed files=${seedFiles.size} changed=${placed.size} " +
                                "elapsed_ms=${SystemClock.elapsedRealtime() - seedStart}",
                        )
                    } catch (missing: java.io.FileNotFoundException) {
                        android.util.Log.i(TAG, "tensorfold: this APK carries no prefix seed; the first engine start prefills")
                    } catch (e: Exception) {
                        android.util.Log.w(TAG, "tensorfold: could not install the prefix seed: ${e.message}", e)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "tensorfold: guest overlay sync failed: ${e.message}", e)
                showFailure(
                    detail = "Could not update guest scripts: ${e.message ?: e.javaClass.simpleName}",
                    starting = false,
                    headlessRunning = false,
                )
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
        detail: String,
        logTail: String = "",
    ) {
        pickerContainer.visibility = View.GONE
        chatWebView.visibility = View.GONE
        loadingSplash.visibility = View.VISIBLE
        progressCard.visibility = View.VISIBLE
        updateSessionBar()
        progressMessage.text = detail
        val trimmed = logTail.trim()
        if (trimmed.isNotEmpty()) {
            val lastLines = trimmed.lines().takeLast(4).joinToString("\n")
            progressLogTail.text = lastLines
            progressLogTail.visibility = View.VISIBLE
        } else {
            progressLogTail.visibility = View.GONE
        }
    }

    private fun hideSplash() {
        loadingSplash.visibility = View.GONE
        progressCard.visibility = View.GONE
    }

    private fun handleIncompatibleRuntime() {
        if (AgentRuntimeRecovery.isStandaloneAgentFlavour(BuildConfig.FLAVOR)) {
            showIncompatibleAgentRecovery(openDialog = true)
        } else {
            showFailure(
                detail = getString(R.string.tf_error_runtime_update),
                starting = false,
                headlessRunning = false,
            )
        }
    }

    private fun showIncompatibleAgentRecovery(
        detail: String =
            "The installed runtime is incompatible with this Omdroid Agent build. " +
                "Tap Refresh runtime to move the old runtime aside (nothing is deleted), " +
                "extract this build's runtime fresh, and keep your models, chats, and workspace.",
        openDialog: Boolean,
    ) {
        showFailure(
            detail = detail,
            starting = false,
            headlessRunning = false,
        )
        errorRecoveryButton.visibility = View.VISIBLE
        errorRecoveryButton.setOnClickListener { confirmRecoverIncompatibleAgentRuntime() }
        if (openDialog) {
            confirmRecoverIncompatibleAgentRuntime()
        }
    }

    private fun confirmRecoverIncompatibleAgentRuntime() {
        showStyledDialog(
            title = "Refresh Agent runtime?",
            message =
                "The installed runtime is incompatible with this Omdroid Agent build. " +
                    "Refreshing moves the old runtime aside (nothing is deleted), extracts " +
                    "this APK's runtime fresh, and keeps your models, chats, and workspace.",
            positiveLabel = "Refresh runtime",
            positiveAccent = true,
            onPositive = { recoverIncompatibleAgentRuntime() },
        )
    }

    private fun recoverIncompatibleAgentRuntime() {
        if (startInProgress) return
        if (ModelDownloadService.state.value.isActive()) {
            showIncompatibleAgentRecovery(
                detail = "Cancel the active model download before refreshing the Agent runtime.",
                openDialog = false,
            )
            return
        }
        clearError(refreshBar = false)
        startInProgress = true
        engineReady = false
        webViewLoadedForCurrentSession = false
        showProgress(detail = getString(R.string.tf_progress_extracting_rootfs))
        renderModelRows()

        activeJob?.cancel()
        activeJob =
            lifecycleScope.launch {
                try {
                    if (ProotService.hasLiveProcesses()) {
                        withContext(Dispatchers.IO) {
                            ProotService.stopAndAwait(applicationContext, PREVIOUS_SESSION_STOP_TIMEOUT_MS)
                        }
                    }
                    check(!ProotService.hasLiveProcesses()) {
                        "Stop the running session before refreshing the runtime."
                    }

                    val outcome =
                        withContext(Dispatchers.IO) {
                            if (GuestRuntimeAccess.pending(this@TensorFoldActivity)) {
                                GuestRuntimeAccess.rejectUnconfirmed(applicationContext)
                            }
                            val activeRoot = guestRootfsDir()
                            if (File(activeRoot, ".extraction_complete").exists() &&
                                GuestRuntimeAccess.matchesTarget(this@TensorFoldActivity)
                            ) {
                                return@withContext null
                            }
                            AgentRuntimeRecovery.recover(
                                activeRoot = activeRoot,
                                requiredFreeBytes = BuildConfig.GUEST_IMAGE_REQUIRED_BYTES,
                                availableBytes = {
                                    StatFs(applicationContext.filesDir.absolutePath).availableBytes
                                },
                                stamp = Instant.now().epochSecond.toString(),
                            ) { root ->
                                GuestRuntimeAccess.prepareFreshRoot(this@TensorFoldActivity, root)
                            }
                        }

                    startInProgress = false
                    hideSplash()
                    refreshInstalledModels()
                    clearError(refreshBar = false)
                    updateSessionBar(starting = false, headlessRunning = false)
                    renderModelRows(forceRebuild = true)
                    val note =
                        if (outcome == null) {
                            "Agent runtime restored. Tap Start to launch."
                        } else {
                            android.util.Log.i(
                                TAG,
                                "tensorfold: recovered runtime backup=${outcome.backupRoot.name} " +
                                    "preserved=${outcome.preservedPaths.joinToString(",")}",
                            )
                            "Agent runtime refreshed (previous runtime kept at ${outcome.backupRoot.name}). Tap Start to launch."
                        }
                    Toast.makeText(this@TensorFoldActivity, note, Toast.LENGTH_LONG).show()
                } catch (c: CancellationException) {
                    startInProgress = false
                    throw c
                } catch (e: Exception) {
                    android.util.Log.e(TAG, "tensorfold: runtime recovery failed", e)
                    startInProgress = false
                    showIncompatibleAgentRecovery(
                        detail =
                            "Could not refresh the Agent runtime: ${e.message ?: e.javaClass.simpleName}. " +
                                "Your existing files were not deleted.",
                        openDialog = false,
                    )
                    renderModelRows()
                }
            }
    }

    private fun showFailure(
        detail: String,
        starting: Boolean = startInProgress,
        headlessRunning: Boolean = ProotService.isHeadlessRunning(),
    ) {
        hideSplash()
        chatWebView.visibility = View.GONE
        pickerContainer.visibility = View.VISIBLE
        errorCard.visibility = View.VISIBLE
        errorText.text = detail
        errorRecoveryButton.visibility = View.GONE
        errorRecoveryButton.setOnClickListener(null)
        updateSessionBar(starting = starting, headlessRunning = headlessRunning)
    }

    private fun clearError(refreshBar: Boolean = true) {
        errorCard.visibility = View.GONE
        errorText.text = ""
        errorRecoveryButton.visibility = View.GONE
        errorRecoveryButton.setOnClickListener(null)
        if (refreshBar) updateSessionBar()
    }

    /** Masthead right-hand label: the mode and the live time, e.g. `AGENT · 21:04`. */
    private fun refreshMastheadClock() {
        val time = LocalTime.now()
        mastheadClock.text =
            getString(
                R.string.tf_masthead_clock,
                getString(R.string.tf_masthead_agent),
                TensorFoldMasthead.clock(time.hour, time.minute),
            )
    }

    private fun startMastheadClock() {
        clockHandler.removeCallbacks(clockTick)
        refreshMastheadClock()
        val now = System.currentTimeMillis()
        clockHandler.postDelayed(clockTick, 60_000L - now % 60_000L)
    }

    /** Active or selected model id shown once in the compressed masthead's session summary. */
    private fun refreshMastheadModel(useRunningModel: Boolean = true) {
        val model =
            (if (useRunningModel) ProotService.currentHeadlessModelPath?.let { catalogue?.byPath(it) } else null)
                ?: selectedModel()
        mastheadModel.text = model?.id ?: getString(R.string.tf_engine_line_none)
    }

    private fun updateChatEntry() {
        openChatButton.visibility = if (engineReady) View.VISIBLE else View.GONE
    }

    private fun updateSessionBar(
        starting: Boolean = startInProgress,
        headlessRunning: Boolean = ProotService.isHeadlessRunning(),
        hasError: Boolean = errorCard.visibility == View.VISIBLE,
    ) {
        val colors = palette
        val missingMsg = noModelsMessage
        val canStart = missingMsg == null && selectedModelId != null
        val control =
            TensorFoldMasthead.startStopState(
                startInProgress = starting,
                headlessRunning = headlessRunning,
                canStart = canStart,
                hasError = hasError,
            )

        statusLine.text =
            when (control.status) {
                TensorFoldSessionStatus.STOPPED -> getString(R.string.tf_status_stopped)
                TensorFoldSessionStatus.STARTING -> getString(R.string.tf_status_starting)
                TensorFoldSessionStatus.RUNNING -> getString(R.string.tf_status_running)
                TensorFoldSessionStatus.ERROR -> getString(R.string.tf_status_error)
            }
        val dotColor = if (control.status == TensorFoldSessionStatus.STOPPED) colors.onSurfaceVariant else colors.accent
        statusLine.setTextColor(if (control.isError) colors.accentText else colors.onSurfaceVariant)
        statusDot.setTextColor(dotColor)
        splashStatusWord.text = statusLine.text
        splashStatusWord.setTextColor(if (control.isError) colors.accentText else colors.onSurfaceVariant)
        splashStatusDot.setTextColor(dotColor)

        startStopButton.text =
            getString(if (control.isStopAction) R.string.tf_glyph_stop else R.string.tf_glyph_start)
        startStopButton.contentDescription =
            getString(if (control.isStopAction) R.string.tf_cd_stop_session else R.string.tf_cd_start_session)
        ViewCompat.setStateDescription(
            startStopButton,
            if (control.busy) getString(R.string.tf_state_starting) else null,
        )
        startStopButton.isEnabled = control.enabled
        startStopButton.alpha = 1.0f
        startStopButton.strokeColor = ColorStateList.valueOf(colors.outline)
        startStopButton.strokeWidth = dpToPx(1f)
        when {
            !control.enabled -> {
                startStopButton.backgroundTintList = ColorStateList.valueOf(colors.surfaceVariant)
                startStopButton.setTextColor(colors.onSurfaceVariant)
            }
            control.isStopAction -> {
                startStopButton.backgroundTintList = ColorStateList.valueOf(colors.surface)
                startStopButton.setTextColor(colors.accentText)
            }
            else -> {
                startStopButton.backgroundTintList = ColorStateList.valueOf(colors.surface)
                startStopButton.setTextColor(colors.onSurface)
            }
        }

        if (!control.busy && !control.isStopAction && missingMsg != null) {
            noModelsText.text = missingMsg
            noModelsCard.visibility = View.VISIBLE
        } else {
            noModelsCard.visibility = View.GONE
        }
        updateChatEntry()
    }

    private fun applyTheme(isNight: Boolean) {
        val colors = TensorFoldPalette.forNightMode(isNight)
        palette = colors
        // Edge-to-edge (forced on targetSdk 35 and enabled via WindowCompat on API 31-34):
        // decorView fills the bottom navigation/gesture bar with `colors.background`, and the
        // paper masthead reaches behind the transparent status bar.
        window.decorView.setBackgroundColor(colors.background)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.isStatusBarContrastEnforced = false
        WindowInsetsControllerCompat(window, window.decorView).apply {
            // Both bars sit on the page token now, so their icons follow the theme: ink on paper,
            // bone on charcoal. (The old white icons existed for the indigo -> magenta gradient,
            // which no longer exists.)
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        masthead.setBackgroundColor(colors.background)
        mastheadBrand.setTextColor(colors.onSurface)
        mastheadClock.setTextColor(colors.onSurfaceVariant)
        mastheadModel.setTextColor(colors.onSurfaceVariant)
        headerDivider.setBackgroundColor(colors.outline)
        ramLine.setTextColor(colors.onSurfaceVariant)
        openChatButton.backgroundTintList = ColorStateList.valueOf(colors.primary)
        openChatButton.setTextColor(colors.onPrimary)
        startStopButton.typeface = monoTypeface
        updateSessionBar()

        loadingSplash.setBackgroundColor(colors.background)
        matrixSplashView.applyPalette(colors)
        progressCard.background = flatFill(colors.background)
        progressRule.setBackgroundColor(colors.outline)
        progressMessage.setTextColor(colors.onSurface)
        progressBar.setIndicatorColor(colors.primary)
        progressBar.trackColor = colors.surfaceVariant
        progressLogTail.setTextColor(colors.onSurfaceVariant)

        errorCard.background = flatFill(colors.errorSurface)
        errorText.setTextColor(colors.onErrorSurface)
        errorCopyHint.setTextColor(colors.onSurfaceVariant)
        errorRecoveryButton.setTextColor(colors.accentText)
        errorRecoveryButton.strokeColor = ColorStateList.valueOf(colors.outline)
        errorRecoveryButton.strokeWidth = dpToPx(1f)
        errorRecoveryButton.backgroundTintList = ColorStateList.valueOf(colors.surface)

        noModelsCard.background = flatFill(colors.surface)
        noModelsText.setTextColor(colors.onPrimaryContainer)

        modelsHeading.setTextColor(colors.onSurfaceVariant)
        modelsHeaderDivider.setBackgroundColor(colors.outline)
        wifiOnlySwitch.setTextColor(colors.onSurfaceVariant)
        val switchStates =
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked),
            )
        wifiOnlySwitch.thumbTintList =
            ColorStateList(switchStates, intArrayOf(colors.accent, colors.onSurfaceVariant))
        wifiOnlySwitch.trackTintList =
            ColorStateList(switchStates, intArrayOf(colors.surfaceVariant, colors.surfaceVariant))

        voiceHeading.setTextColor(colors.onSurfaceVariant)
        voiceChangeHint.setTextColor(colors.onSurfaceVariant)
        voicePoorQualityNotice.setTextColor(colors.accentText)
        voiceTtsSettingsButton.setTextColor(colors.accentText)
        voiceTtsSettingsButton.strokeColor = ColorStateList.valueOf(colors.outline)
        voiceLogLine.setTextColor(colors.onSurfaceVariant)
        voiceSectionDivider.setBackgroundColor(colors.outline)
        renderVoiceRow(voiceSnapshot)

        thermalNotice.setTextColor(colors.onSurfaceVariant)
        chatWebView.setBackgroundColor(colors.background)
    }

    private fun renderVoiceRow(snapshot: VoiceSnapshot) {
        val colors = palette
        when {
            snapshot.ttsFailed -> {
                voiceQualityBadge.text = getString(R.string.tf_voice_status_unavailable)
                voiceQualityBadge.setTextColor(colors.accentText)
                voiceSummary.text = getString(R.string.tf_voice_summary_unavailable)
                voiceSummary.setTextColor(colors.accentText)
            }
            !snapshot.ttsReady -> {
                voiceQualityBadge.text = getString(R.string.tf_voice_status_checking)
                voiceQualityBadge.setTextColor(colors.onSurfaceVariant)
                voiceSummary.text = getString(R.string.tf_voice_checking)
                voiceSummary.setTextColor(colors.onSurfaceVariant)
            }
            else -> {
                val tier = snapshot.activeQualityTier
                voiceQualityBadge.text =
                    if (snapshot.choice is VoiceChoice.Auto) {
                        getString(R.string.tf_voice_badge_auto, tier.label)
                    } else {
                        tier.label
                    }
                voiceQualityBadge.setTextColor(
                    if (snapshot.isPoorQuality || tier.isPoor) colors.accentText else colors.onSurface,
                )
                val engineLabel = snapshot.activeEngine?.displayLabel ?: "System TTS"
                val voiceName = snapshot.activeVoice?.name
                voiceSummary.text =
                    when {
                        snapshot.choice is VoiceChoice.Auto && voiceName != null ->
                            getString(R.string.tf_voice_summary_auto, engineLabel, voiceName)
                        snapshot.choice is VoiceChoice.Auto ->
                            getString(R.string.tf_voice_summary_auto_engine_only, engineLabel)
                        else ->
                            getString(R.string.tf_voice_summary_manual, engineLabel, voiceName ?: "default")
                    }
                voiceSummary.setTextColor(colors.onSurface)
            }
        }

        if (snapshot.isPoorQuality) {
            voicePoorQualityNotice.visibility = View.VISIBLE
            voicePoorQualityNotice.text =
                if (snapshot.ttsFailed) {
                    getString(R.string.tf_voice_unavailable_notice)
                } else {
                    getString(
                        R.string.tf_voice_poor_quality_notice,
                        snapshot.bestQualityTier.label.lowercase(Locale.US),
                    )
                }
            voiceTtsSettingsButton.visibility = View.VISIBLE
        } else {
            voicePoorQualityNotice.visibility = View.GONE
            voiceTtsSettingsButton.visibility = View.GONE
        }

        val lastNote = snapshot.lastDegradation
        if (!lastNote.isNullOrBlank()) {
            voiceLogLine.visibility = View.VISIBLE
            voiceLogLine.text = lastNote
        } else {
            voiceLogLine.visibility = View.GONE
        }
    }

    private fun openVoiceSheet() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { openVoiceSheet() }
            return
        }
        if (isFinishing || isDestroyed) return
        voiceSheetDialog?.dismiss()
        voiceSheetDialog = null
        voiceSheetBinding = null

        val colors = palette
        val sheetView = LayoutInflater.from(this).inflate(R.layout.sheet_tensorfold_voice, rootContainer, false)
        sheetView.background = flatFill(colors.surface)
        sheetView.findViewById<View>(R.id.voiceSheetTopRule).setBackgroundColor(colors.outline)
        sheetView.findViewById<View>(R.id.voiceSheetHeaderRule).setBackgroundColor(colors.outline)
        sheetView.findViewById<View>(R.id.voiceSheetToggleRule).setBackgroundColor(colors.outline)
        sheetView.findViewById<View>(R.id.voiceSheetFooterRule).setBackgroundColor(colors.outline)
        sheetView.findViewById<TextView>(R.id.voiceSheetTitle).setTextColor(colors.onSurface)
        sheetView.findViewById<TextView>(R.id.voiceAllowNetworkLabel).setTextColor(colors.onSurface)
        sheetView.findViewById<TextView>(R.id.voiceAllowNetworkHint).setTextColor(colors.onSurfaceVariant)
        sheetView.findViewById<TextView>(R.id.voiceSheetLogHeading).setTextColor(colors.onSurfaceVariant)

        val settingsButton = sheetView.findViewById<MaterialButton>(R.id.voiceSheetSettingsButton)
        settingsButton.setTextColor(colors.onSurfaceVariant)
        settingsButton.setOnClickListener { openSystemTtsSettings() }

        val allowNetworkSwitch = sheetView.findViewById<SwitchMaterial>(R.id.voiceAllowNetworkSwitch)
        val switchStates =
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked),
            )
        allowNetworkSwitch.thumbTintList =
            ColorStateList(switchStates, intArrayOf(colors.accent, colors.onSurfaceVariant))
        allowNetworkSwitch.trackTintList =
            ColorStateList(switchStates, intArrayOf(colors.surfaceVariant, colors.surfaceVariant))

        val scrollView = sheetView.findViewById<NestedScrollView>(R.id.voiceSheetScroll)
        val maxListHeight = (resources.displayMetrics.heightPixels * 0.52f).toInt().coerceAtLeast(dpToPx(200f))
        scrollView.layoutParams =
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxListHeight)

        val listContainer = sheetView.findViewById<LinearLayout>(R.id.voiceSheetListContainer)
        val languagesButton = sheetView.findViewById<MaterialButton>(R.id.voiceSheetLanguagesButton)
        languagesButton.setTextColor(colors.onSurfaceVariant)
        val logContainer = sheetView.findViewById<LinearLayout>(R.id.voiceSheetLogContainer)
        val logBody = sheetView.findViewById<TextView>(R.id.voiceSheetLogBody)
        logBody.setTextColor(colors.onSurfaceVariant)

        val sampleButton = sheetView.findViewById<MaterialButton>(R.id.voiceSampleButton)
        sampleButton.backgroundTintList = ColorStateList.valueOf(colors.primary)
        sampleButton.setTextColor(colors.onPrimary)
        sampleButton.typeface = monoTypeface

        val doneButton = sheetView.findViewById<MaterialButton>(R.id.voiceSheetDoneButton)
        doneButton.setTextColor(colors.onSurface)
        doneButton.strokeColor = ColorStateList.valueOf(colors.outline)
        doneButton.typeface = monoTypeface

        val footer = sheetView.findViewById<LinearLayout>(R.id.voiceSheetFooter)
        val footerBaseBottom = footer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(sheetView) { _, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            footer.setPadding(footer.paddingLeft, footer.paddingTop, footer.paddingRight, footerBaseBottom + navBottom)
            insets
        }

        val binding =
            VoiceSheetBinding(
                allowNetworkSwitch = allowNetworkSwitch,
                listContainer = listContainer,
                languagesButton = languagesButton,
                logContainer = logContainer,
                logBody = logBody,
                sampleButton = sampleButton,
            )

        allowNetworkSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!binding.updatingToggle) {
                voiceBridge?.setAllowNetworkVoices(isChecked)
            }
        }
        languagesButton.setOnClickListener {
            voiceSheetShowAllLanguages = !voiceSheetShowAllLanguages
            renderVoiceSheet(voiceSnapshot)
        }
        sampleButton.setOnClickListener {
            voiceBridge?.speakSample()
        }

        val dialog = BottomSheetDialog(this)
        dialog.setContentView(sheetView)
        doneButton.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            voiceBridge?.stopSample()
            if (voiceSheetDialog === dialog) {
                voiceSheetDialog = null
                voiceSheetBinding = null
            }
        }

        voiceSheetDialog = dialog
        voiceSheetBinding = binding
        voiceSnapshot = voiceBridge?.currentSnapshot() ?: voiceSnapshot
        renderVoiceSheet(voiceSnapshot)
        voiceBridge?.probeAllEnginesForSheet()

        dialog.show()
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { sheet ->
            sheet.background = flatFill(colors.surface)
            val behavior = BottomSheetBehavior.from(sheet)
            behavior.skipCollapsed = true
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    private fun renderVoiceSheet(snapshot: VoiceSnapshot) {
        val binding = voiceSheetBinding ?: return
        val colors = palette
        val inflater = LayoutInflater.from(this)

        binding.updatingToggle = true
        binding.allowNetworkSwitch.isChecked = snapshot.allowNetworkVoices
        binding.updatingToggle = false

        binding.sampleButton.isEnabled = !snapshot.ttsFailed
        binding.listContainer.removeAllViews()

        // 1. AUTO row at top of sheet.
        val autoRow = inflater.inflate(R.layout.item_tensorfold_voice, binding.listContainer, false)
        val isAutoSelected = snapshot.choice is VoiceChoice.Auto
        bindVoiceRowView(
            row = autoRow,
            title = getString(R.string.tf_voice_auto_title),
            qualityLabel =
                when {
                    snapshot.ttsFailed -> getString(R.string.tf_voice_status_unavailable)
                    !snapshot.ttsReady -> getString(R.string.tf_voice_status_checking)
                    else -> snapshot.activeQualityTier.label
                },
            qualityIsPoor = snapshot.ttsFailed || (snapshot.ttsReady && snapshot.activeQualityTier.isPoor),
            meta =
                when {
                    snapshot.ttsReady && snapshot.activeEngine != null && snapshot.activeVoice != null ->
                        getString(
                            R.string.tf_voice_auto_subtitle,
                            snapshot.activeEngine.displayLabel,
                            snapshot.activeVoice.name,
                            if (snapshot.activeVoice.requiresNetwork) "Network" else "Local",
                        )
                    snapshot.ttsReady && snapshot.activeEngine != null ->
                        getString(R.string.tf_voice_auto_subtitle_engine, snapshot.activeEngine.displayLabel)
                    else -> getString(R.string.tf_voice_auto_subtitle_pending)
                },
            radioChecked = isAutoSelected,
            highlighted = isAutoSelected,
            colors = colors,
            onClick = { voiceBridge?.selectVoice(VoiceChoice.Auto) },
        )
        binding.listContainer.addView(autoRow)

        // 2. Installed engines and their voices.
        val policy = voiceBridge?.currentRankingPolicy()
            ?: com.phoshdroid.app.agent.VoiceRankingPolicy(
                targetLocale = Locale.getDefault(),
                isOnline = readNetworkStatus().first,
                allowNetworkVoices = snapshot.allowNetworkVoices,
            )
        var totalHiddenOtherLanguages = 0

        for (entry in snapshot.engines) {
            val engineHeader =
                TextView(this).apply {
                    text =
                        if (entry.engine.isSystemDefault) {
                            getString(R.string.tf_voice_engine_header_default, entry.engine.displayLabel)
                        } else {
                            entry.engine.displayLabel
                        }
                    typeface = monoTypeface
                    setTypeface(monoTypeface, Typeface.BOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    letterSpacing = 0.10f
                    isAllCaps = true
                    setTextColor(colors.onSurfaceVariant)
                    setPadding(0, dpToPx(14f), 0, dpToPx(2f))
                }
            binding.listContainer.addView(engineHeader)

            val packageLine =
                TextView(this).apply {
                    text = entry.engine.packageName
                    typeface = monoTypeface
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                    setTextColor(colors.onSurfaceVariant)
                    setPadding(0, 0, 0, dpToPx(6f))
                }
            binding.listContainer.addView(packageLine)

            when (entry.status) {
                EngineProbeStatus.LOADING -> {
                    binding.listContainer.addView(
                        quietVoiceNote(getString(R.string.tf_voice_engine_loading), colors.onSurfaceVariant),
                    )
                }
                EngineProbeStatus.FAILED -> {
                    binding.listContainer.addView(
                        quietVoiceNote(getString(R.string.tf_voice_engine_failed), colors.accentText),
                    )
                }
                EngineProbeStatus.READY -> {
                    val installedCount = entry.voices.count { !it.notInstalled && it.name.isNotBlank() }
                    val displayed =
                        VoiceRanking.selectVoicesForDisplay(
                            voices = entry.voices,
                            policy = policy,
                            showAllLanguages = voiceSheetShowAllLanguages,
                        )
                    if (!voiceSheetShowAllLanguages && installedCount > displayed.size) {
                        totalHiddenOtherLanguages += installedCount - displayed.size
                    }
                    if (displayed.isEmpty()) {
                        binding.listContainer.addView(
                            quietVoiceNote(getString(R.string.tf_voice_engine_no_voices), colors.onSurfaceVariant),
                        )
                    } else {
                        for (candidate in displayed) {
                            val row = inflater.inflate(R.layout.item_tensorfold_voice, binding.listContainer, false)
                            val manualChoice = VoiceChoice.Manual(entry.engine.packageName, candidate.name)
                            val isSelectedManual = snapshot.choice == manualChoice
                            val isActiveVoice =
                                snapshot.activeEngine?.packageName == entry.engine.packageName &&
                                    snapshot.activeVoice?.name == candidate.name
                            val baseMeta = VoiceRanking.formatVoiceMeta(candidate)
                            bindVoiceRowView(
                                row = row,
                                title = candidate.name,
                                qualityLabel = candidate.qualityTier.label,
                                qualityIsPoor = candidate.qualityTier.isPoor,
                                meta =
                                    if (isActiveVoice) {
                                        getString(R.string.tf_voice_active_meta, baseMeta)
                                    } else {
                                        baseMeta
                                    },
                                radioChecked = isSelectedManual,
                                highlighted = isSelectedManual || isActiveVoice,
                                colors = colors,
                                onClick = { voiceBridge?.selectVoice(manualChoice) },
                            )
                            binding.listContainer.addView(row)
                        }
                    }
                }
            }
        }

        if (voiceSheetShowAllLanguages || totalHiddenOtherLanguages > 0) {
            binding.languagesButton.visibility = View.VISIBLE
            binding.languagesButton.text =
                if (voiceSheetShowAllLanguages) {
                    getString(R.string.tf_voice_show_device_language)
                } else {
                    getString(R.string.tf_voice_show_all_languages, totalHiddenOtherLanguages)
                }
        } else {
            binding.languagesButton.visibility = View.GONE
        }

        if (snapshot.degradationLog.isNotEmpty()) {
            binding.logContainer.visibility = View.VISIBLE
            binding.logBody.text = snapshot.degradationLog.takeLast(6).joinToString("\n")
        } else {
            binding.logContainer.visibility = View.GONE
        }
    }

    private fun bindVoiceRowView(
        row: View,
        title: String,
        qualityLabel: String,
        qualityIsPoor: Boolean,
        meta: String,
        radioChecked: Boolean,
        highlighted: Boolean,
        colors: TensorFoldColors,
        onClick: () -> Unit,
    ) {
        row.background = flatFill(Color.TRANSPARENT)
        row.findViewById<View>(R.id.voiceActiveRule).apply {
            setBackgroundColor(colors.accent)
            visibility = if (highlighted) View.VISIBLE else View.INVISIBLE
        }
        row.findViewById<View>(R.id.voiceItemDivider).setBackgroundColor(colors.outline)
        row.findViewById<RadioButton>(R.id.voiceRadio).apply {
            isChecked = radioChecked
            buttonTintList =
                ColorStateList.valueOf(if (highlighted) colors.accent else colors.onSurfaceVariant)
        }
        row.findViewById<TextView>(R.id.voiceItemName).apply {
            text = title
            setTextColor(colors.onSurface)
            setTypeface(monoTypeface, if (highlighted) Typeface.BOLD else Typeface.NORMAL)
        }
        row.findViewById<TextView>(R.id.voiceItemQuality).apply {
            text = qualityLabel
            setTextColor(if (qualityIsPoor) colors.accentText else colors.onSurface)
        }
        row.findViewById<TextView>(R.id.voiceItemMeta).apply {
            text = meta
            setTextColor(colors.onSurfaceVariant)
        }
        row.setOnClickListener { onClick() }
    }

    private fun quietVoiceNote(
        message: String,
        textColor: Int,
    ): TextView =
        TextView(this).apply {
            text = message
            typeface = monoTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(textColor)
            setPadding(0, dpToPx(4f), 0, dpToPx(8f))
        }

    private fun openSystemTtsSettings() {
        val intents =
            listOf(
                Intent("com.android.settings.TTS_SETTINGS"),
                Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
                Intent(Settings.ACTION_SETTINGS),
            )
        for (intent in intents) {
            try {
                openedSystemTtsSettings = true
                startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                openedSystemTtsSettings = false
            }
        }
        Toast.makeText(this, getString(R.string.android_settings_unavailable), Toast.LENGTH_SHORT).show()
    }

    private fun appCompatNightMode(isNight: Boolean): Int =
        if (isNight) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO

    /** The phone's own night setting, which only the `system` appearance choice consults. */
    private fun systemNight(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    /** A flat fill with no stroke and no radius: the editorial replacement for the old cards. */
    private fun flatFill(fillColor: Int): GradientDrawable = GradientDrawable().apply { setColor(fillColor) }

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

/** Outcome of moving an incompatible standalone Agent rootfs aside and extracting a fresh one. */
internal data class AgentRuntimeRecoveryResult(
    val activeRoot: File,
    val backupRoot: File,
    val preservedPaths: List<String>,
)

/**
 * Pure, data-preserving recovery for an incompatible standalone Agent rootfs.
 *
 * Uses only the existing root path chosen by `GuestRootUpdate`: renames the incompatible
 * root directory aside to a sibling `<name>-backup-<stamp>` directory (never deleting it and
 * never matching `GuestRootUpdate`'s root-name regex), extracts the APK's image fresh at
 * [activeRoot], and moves `models/`, `.local/share/tensorfold` (`chats/` + `ui-prefs.json`),
 * and `workspace/` into the refreshed root. If extraction fails, rolls the backup back into
 * place so no user data is deleted or stranded.
 */
internal object AgentRuntimeRecovery {
    val PRESERVED_RELATIVE_PATHS: List<String> =
        listOf(
            "home/omarchy/models",
            "home/omarchy/.local/share/tensorfold",
            "home/omarchy/workspace",
        )

    fun isStandaloneAgentFlavour(flavor: String): Boolean = flavor == "tensorfold"

    fun backupDirectoryFor(
        activeRoot: File,
        stamp: String,
    ): File = uniqueSiblingFor(activeRoot, "backup", stamp)

    fun recover(
        activeRoot: File,
        requiredFreeBytes: Long,
        availableBytes: () -> Long,
        stamp: String,
        extractFresh: (File) -> Boolean,
    ): AgentRuntimeRecoveryResult {
        val parent = checkNotNull(activeRoot.parentFile) { "Guest root has no parent directory" }
        check(!Files.isSymbolicLink(parent.toPath())) { "Guest root parent is a symlink" }
        check(Files.isDirectory(parent.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Guest root parent is missing" }
        check(!Files.isSymbolicLink(activeRoot.toPath())) { "Guest root is a symlink" }
        check(Files.isDirectory(activeRoot.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Installed guest root is missing" }

        val free = availableBytes()
        check(free >= requiredFreeBytes) {
            "Not enough free storage space to refresh the runtime (need $requiredFreeBytes bytes, have $free bytes)"
        }

        val backupRoot = backupDirectoryFor(activeRoot, stamp)
        movePath(activeRoot, backupRoot)

        val extracted =
            try {
                extractFresh(activeRoot)
            } catch (e: Exception) {
                rollbackAfterFailedExtract(activeRoot, backupRoot, stamp, e)
                throw e
            }
        if (!extracted) {
            val failure = IllegalStateException("Fresh runtime extraction did not complete")
            rollbackAfterFailedExtract(activeRoot, backupRoot, stamp, failure)
            throw failure
        }

        val preserved = mutableListOf<String>()
        for (rel in PRESERVED_RELATIVE_PATHS) {
            if (preserveUserDirectory(File(backupRoot, rel), File(activeRoot, rel))) {
                preserved.add(rel)
            }
        }
        return AgentRuntimeRecoveryResult(
            activeRoot = activeRoot,
            backupRoot = backupRoot,
            preservedPaths = preserved,
        )
    }

    private fun uniqueSiblingFor(
        activeRoot: File,
        tag: String,
        stamp: String,
    ): File {
        val parent = checkNotNull(activeRoot.parentFile) { "Guest root has no parent directory" }
        val cleanStamp = stamp.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifEmpty { "0" }
        var candidate = File(parent, "${activeRoot.name}-$tag-$cleanStamp")
        var suffix = 1
        while (Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            candidate = File(parent, "${activeRoot.name}-$tag-$cleanStamp-$suffix")
            suffix++
        }
        return candidate
    }

    private fun movePath(
        from: File,
        to: File,
    ) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath())
        }
    }

    private fun rollbackAfterFailedExtract(
        activeRoot: File,
        backupRoot: File,
        stamp: String,
        originalError: Exception,
    ) {
        try {
            if (Files.exists(activeRoot.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                val failed = uniqueSiblingFor(activeRoot, "failed", stamp)
                movePath(activeRoot, failed)
            }
            if (Files.exists(backupRoot.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                movePath(backupRoot, activeRoot)
            }
        } catch (rollbackError: Exception) {
            originalError.addSuppressed(rollbackError)
        }
    }

    private fun preserveUserDirectory(
        source: File,
        destination: File,
    ): Boolean {
        val sourcePath = source.toPath()
        if (!Files.exists(sourcePath, LinkOption.NOFOLLOW_LINKS)) return false
        if (Files.isSymbolicLink(sourcePath) || !Files.isDirectory(sourcePath, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        val destPath = destination.toPath()
        if (!Files.exists(destPath, LinkOption.NOFOLLOW_LINKS)) {
            destination.parentFile?.mkdirs()
            movePath(source, destination)
            return true
        }
        if (Files.isSymbolicLink(destPath) || !Files.isDirectory(destPath, LinkOption.NOFOLLOW_LINKS)) {
            val displaced = uniqueSiblingFor(destination, "image-default", "0")
            movePath(destination, displaced)
            movePath(source, destination)
            return true
        }
        val destChildren = destination.list()
        if (destChildren != null && destChildren.isEmpty()) {
            Files.delete(destPath)
            movePath(source, destination)
            return true
        }
        mergeDirectoryContents(source, destination)
        return true
    }

    private fun mergeDirectoryContents(
        sourceDir: File,
        destinationDir: File,
    ) {
        val children = sourceDir.listFiles() ?: return
        for (child in children) {
            val target = File(destinationDir, child.name)
            val childPath = child.toPath()
            val targetPath = target.toPath()
            if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                movePath(child, target)
            } else if (!Files.isSymbolicLink(childPath) &&
                Files.isDirectory(childPath, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(targetPath) &&
                Files.isDirectory(targetPath, LinkOption.NOFOLLOW_LINKS)
            ) {
                mergeDirectoryContents(child, target)
            } else {
                val displaced = uniqueSiblingFor(target, "image-default", "0")
                movePath(target, displaced)
                movePath(child, target)
            }
        }
    }
}

/**
 * Generates and stores a fresh 256-bit per-session secret token for `omdroid-rootd.py` inside the
 * session's 0700 `XDG_RUNTIME_DIR` (`<prefix>/tmp/omarchy-runtime/omdroid-root.token`, mode 0600).
 *
 * Desktop launches wipe `omarchy-runtime` in `SessionPrep` without writing this file, so desktop
 * `sudo`/`fakeroot` keep their existing behaviour while headless Agent sessions require the token.
 */
internal object RootBrokerToken {
    const val FILE_NAME = "omdroid-root.token"
    private const val TOKEN_BYTES = 32
    private val secureRandom = SecureRandom()

    fun tokenFile(runtimeDir: File): File = File(runtimeDir, FILE_NAME)

    fun writeFresh(runtimeDir: File): String {
        val dirPath = runtimeDir.toPath()
        check(!Files.isSymbolicLink(dirPath)) { "Session runtime directory is a symlink" }
        check(runtimeDir.isDirectory || runtimeDir.mkdirs()) { "Cannot create session runtime directory" }
        val bytes = ByteArray(TOKEN_BYTES).also { secureRandom.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        val target = tokenFile(runtimeDir)
        val targetPath = target.toPath()
        check(!Files.isSymbolicLink(targetPath)) { "Session broker token path is a symlink" }
        val ownerOnly = PosixFilePermissions.fromString("rw-------")
        val tmp = File(runtimeDir, ".$FILE_NAME.tmp.${System.nanoTime()}")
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

    fun clear(runtimeDir: File) {
        val targetPath = tokenFile(runtimeDir).toPath()
        if (!Files.isSymbolicLink(targetPath)) {
            runCatching { Files.deleteIfExists(targetPath) }
        }
    }
}
