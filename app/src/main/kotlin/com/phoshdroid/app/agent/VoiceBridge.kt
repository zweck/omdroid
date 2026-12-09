package com.phoshdroid.app.agent

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.content.ContextCompat
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.Locale

/**
 * Native half of the Omdroid Agent voice loop: Android speech recognition and text-to-speech
 * exposed to the chat page as `window.OmdroidVoice` (see docs/briefs/r20-COMMON.md).
 *
 * The page never captures audio itself. It calls [available], [start], [stop], [speak] and
 * [stopSpeaking]; every result comes back through one function it defines,
 * `window.__omdroidVoiceEmit("<json>")`, built by [VoiceEvents]. Recogniser callbacks and TTS
 * progress arrive on the main thread, so every page event is posted there.
 *
 * Engine and voice selection:
 * - On launch, enumerates installed engines via `TextToSpeech.getEngines()` and ranks them with
 *   [VoiceRanking.rankEngines] (preferring `com.google.android.tts` when present, or the user's
 *   persisted override in [VoicePreferences]).
 * - Ranks that engine's installed voices with [VoiceRanking.rankVoices] (quality, offline/local
 *   preference, latency, locale match).
 * - Applies prosody defaults ([VoiceRanking.DEFAULT_SPEECH_RATE], [VoiceRanking.DEFAULT_PITCH]),
 *   `USAGE_ASSISTANCE_ACCESSIBILITY` / `CONTENT_TYPE_SPEECH` audio attributes, and short silent
 *   lead-in utterances so the first syllable of each chunk is not clipped.
 * - Degrades cleanly to the next voice or next engine on any missing voice, init failure, or
 *   mid-session error, recording every fallback in the panel voice log.
 */
class VoiceBridge(
    private val activity: Activity,
    private val webView: WebView,
    private val requestMicPermission: () -> Unit,
    private val isNetworkOnline: () -> Boolean = { false },
    private val onVoiceStateChanged: (VoiceSnapshot) -> Unit = {},
) {
    private data class PendingUtterance(
        val text: String,
        val isSample: Boolean,
        val retried: Boolean,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val preferences = VoicePreferences(activity.applicationContext)
    private val speechIngest = SpeechIngest()
    private val voiceLog = VoiceLogBuffer()
    private val queuedForSpeech = ArrayDeque<String>()
    private val activeUtterances = LinkedHashSet<String>()
    private val activeSampleUtterances = LinkedHashSet<String>()
    private val inFlightUtterances = HashMap<String, PendingUtterance>()

    private val engineCatalog = LinkedHashMap<String, EngineCatalogEntry>()
    private val remainingEngineCandidates = ArrayDeque<TtsEngineInfo>()
    private val remainingVoiceCandidates = ArrayDeque<VoiceCandidate>()
    private val activeCatalogProbes = LinkedHashMap<String, TextToSpeech>()

    private var installedEngines: List<TtsEngineInfo> = emptyList()
    private var systemDefaultEngine: String? = null
    private var activeEngine: TtsEngineInfo? = null
    private var activeVoice: VoiceCandidate? = null
    private var bestAvailableVoice: VoiceCandidate? = null
    private var activeEngineRawVoices: Map<String, Voice> = emptyMap()

    @Volatile
    private var destroyed = false

    @Volatile
    private var paused = false

    @Volatile
    private var permissionDenied = false

    @Volatile
    private var ttsFailed = false

    private var recognizer: SpeechRecognizer? = null
    private var listening = false

    /** The page called `start()` and has not called `stop()`; the capture stays open. */
    private var captureRequested = false
    private val voiceLevel = VoiceLevel()
    private var retriedThisUtterance = false
    private var recreateScheduled = false
    private var endEmitted = false
    private var stoppedByUser = false

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsBindEpoch = 0
    private var speakStarted = false
    private var needsAudioWarmup = true
    private var pendingSampleSpeak = false
    private var utteranceSeq = 0
    private var audioFocusRequest: AudioFocusRequest? = null

    private var workingRequested = false
    private var workingTone: WorkingToneOutput? = null

    private val speechAudioAttributes: AudioAttributes =
        AudioAttributes
            .Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    init {
        mainHandler.post {
            if (!destroyed) startTtsDiscovery(clearCatalog = true)
        }
    }

    // ---------------------------------------------------------------------------------------
    // The page-facing contract. Methods run on the WebView's JavaScript thread, so each one
    // hops to the main thread before touching recogniser or TTS state.
    // ---------------------------------------------------------------------------------------

    /** `"1"` when recognition and speech are usable here, `"0"` otherwise. */
    @JavascriptInterface
    fun available(): String {
        if (destroyed || permissionDenied || ttsFailed) return "0"
        return if (SpeechRecognizer.isRecognitionAvailable(activity)) "1" else "0"
    }

    /** Begins one utterance, requesting the microphone permission on first use. */
    @JavascriptInterface
    fun start() {
        if (destroyed || paused) return
        mainHandler.post {
            // A microphone tap means the user is talking, so the working pulse goes quiet until
            // the page reports a new working turn.
            cancelWorkingTone()
            captureRequested = true
            startListening()
        }
    }

    /** Ends listening early; the page still receives `end`. */
    @JavascriptInterface
    fun stop() {
        if (destroyed) return
        mainHandler.post { stopListening() }
    }

    /**
     * Queues assistant text for speech. Accepts pre-split trimmed sentences from the web UI,
     * raw token deltas, or accumulated prefixes; each sentence becomes its own `QUEUE_ADD`
     * utterance.
     */
    @JavascriptInterface
    fun speak(text: String?) {
        if (destroyed) return
        val value = text.orEmpty()
        mainHandler.post { onSpeakText(value) }
    }

    /** Stops speech and clears everything queued, e.g. when a new turn starts. */
    @JavascriptInterface
    fun stopSpeaking() {
        if (destroyed) return
        mainHandler.post { stopSpeakingInternal(notifyPage = true) }
    }

    /**
     * `true` while the page has a turn streaming, `false` once it settled, was stopped or failed.
     *
     * Idempotent, and safe before TTS has initialised: the pulse comes from the working-tone
     * output and never touches TTS. Repeating the current state does nothing.
     */
    @JavascriptInterface
    fun setWorking(working: Boolean) {
        if (destroyed) return
        mainHandler.post { applyWorking(working) }
    }

    // ---------------------------------------------------------------------------------------
    // Control panel API: snapshot, engine probing, override persistence, sample playback.
    // ---------------------------------------------------------------------------------------

    fun currentSnapshot(): VoiceSnapshot = buildSnapshot()

    fun currentRankingPolicy(): VoiceRankingPolicy =
        VoiceRankingPolicy(
            targetLocale = Locale.getDefault(),
            isOnline = runCatching { isNetworkOnline() }.getOrDefault(false),
            allowNetworkVoices = preferences.allowNetworkVoices,
        )

    /** Persists a new voice choice (`Auto` or `Manual`) and applies it immediately. */
    fun selectVoice(choice: VoiceChoice) {
        if (destroyed) return
        mainHandler.post {
            if (destroyed) return@post
            preferences.choice = choice
            stopSampleInternal()
            voiceLog.clearDegradation()

            val currentEngine = activeEngine
            val currentTts = tts
            val canApplyInPlace =
                when (choice) {
                    is VoiceChoice.Manual ->
                        ttsReady &&
                            currentTts != null &&
                            currentEngine != null &&
                            currentEngine.packageName == choice.enginePackage &&
                            activeEngineRawVoices.containsKey(choice.voiceName)
                    VoiceChoice.Auto -> {
                        val preferredAuto = VoiceRanking.rankEngines(installedEngines).firstOrNull()
                        ttsReady &&
                            currentTts != null &&
                            currentEngine != null &&
                            preferredAuto != null &&
                            currentEngine.packageName == preferredAuto.packageName
                    }
                }

            if (canApplyInPlace && currentTts != null && currentEngine != null) {
                val cached = engineCatalog[currentEngine.packageName]?.voices.orEmpty()
                if (applyVoiceSelectionOnActiveEngine(currentTts, currentEngine, cached, activeEngineRawVoices)) {
                    recomputeBestAvailableVoice()
                    publishVoiceState()
                    return@post
                }
            }
            startTtsDiscovery(clearCatalog = false)
        }
    }

    /** Persists the user's network-voice preference and re-ranks AUTO immediately when active. */
    fun setAllowNetworkVoices(allow: Boolean) {
        if (destroyed) return
        mainHandler.post {
            if (destroyed) return@post
            preferences.allowNetworkVoices = allow
            if (preferences.choice == VoiceChoice.Auto && ttsReady) {
                val currentTts = tts
                val currentEngine = activeEngine
                if (currentTts != null && currentEngine != null) {
                    val cached = engineCatalog[currentEngine.packageName]?.voices.orEmpty()
                    applyVoiceSelectionOnActiveEngine(currentTts, currentEngine, cached, activeEngineRawVoices)
                }
            }
            recomputeBestAvailableVoice()
            publishVoiceState()
        }
    }

    /** Speaks the fixed two-sentence sample using the currently selected voice without notifying the chat page. */
    fun speakSample() {
        if (destroyed) return
        mainHandler.post {
            if (destroyed) return@post
            if (ttsFailed) {
                startTtsDiscovery(clearCatalog = false)
                pendingSampleSpeak = true
                return@post
            }
            if (!ttsReady) {
                pendingSampleSpeak = true
                return@post
            }
            speakSampleInternal()
        }
    }

    /** Stops an in-progress sample clip from the VOICE sheet. */
    fun stopSample() {
        if (destroyed) return
        mainHandler.post { stopSampleInternal() }
    }

    /** Probes every other installed TTS engine so the VOICE sheet can display all engines and voices. */
    fun probeAllEnginesForSheet() {
        if (destroyed) return
        mainHandler.post {
            if (destroyed) return@post
            for (engineInfo in installedEngines) {
                val pkg = engineInfo.packageName
                if (pkg.isBlank()) continue
                val existing = engineCatalog[pkg]
                if (existing?.status == EngineProbeStatus.READY) continue
                if (activeCatalogProbes.containsKey(pkg)) continue
                if (activeEngine?.packageName == pkg && tts != null && !ttsReady && !ttsFailed) continue

                engineCatalog[pkg] = EngineCatalogEntry(engineInfo, existing?.voices.orEmpty(), EngineProbeStatus.LOADING)
                val holder = arrayOfNulls<TextToSpeech>(1)
                val probe =
                    try {
                        TextToSpeech(
                            activity.applicationContext,
                            { status ->
                                mainHandler.post {
                                    onCatalogProbeInit(engineInfo, holder[0], status)
                                }
                            },
                            pkg,
                        )
                    } catch (e: RuntimeException) {
                        android.util.Log.w(TAG, "voice: probe for $pkg threw: ${e.message}")
                        engineCatalog[pkg] = EngineCatalogEntry(engineInfo, emptyList(), EngineProbeStatus.FAILED)
                        publishVoiceState()
                        null
                    }
                if (probe != null) {
                    holder[0] = probe
                    activeCatalogProbes[pkg] = probe
                }
            }
            publishVoiceState()
        }
    }

    /** Re-enumerates installed engines and voices (e.g. after returning from Android TTS settings). */
    fun refreshEnginesAndRebind() {
        if (destroyed) return
        mainHandler.post {
            if (destroyed) return@post
            startTtsDiscovery(clearCatalog = true)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Lifecycle, driven by TensorFoldActivity. Nothing survives onDestroy and no callback
    // reaches the page afterwards.
    // ---------------------------------------------------------------------------------------

    fun onMicPermissionResult(granted: Boolean) {
        if (destroyed) return
        if (granted) {
            permissionDenied = false
            startListening()
        } else {
            permissionDenied = true
            emitError(ERROR_PERMISSION_DENIED, "Microphone permission denied")
        }
    }

    fun onResume() {
        paused = false
        resumeWorkingTone()
    }

    fun onPause() {
        paused = true
        stopWorkingTone()
        stopListening()
        stopSpeakingInternal(notifyPage = true)
    }

    fun shutdown() {
        destroyed = true
        workingRequested = false
        captureRequested = false
        stopWorkingTone()
        workingTone = null
        voiceLevel.stop()
        ttsBindEpoch++
        mainHandler.removeCallbacksAndMessages(null)
        destroyRecognizer()
        speechIngest.reset()
        queuedForSpeech.clear()
        activeUtterances.clear()
        activeSampleUtterances.clear()
        inFlightUtterances.clear()
        pendingSampleSpeak = false
        speakStarted = false
        shutdownCatalogProbes()
        shutdownActiveTtsOnly()
        abandonAudioFocus()
    }

    // ---------------------------------------------------------------------------------------
    // Working tone: a quiet repeating pulse while the page reports a turn streaming.
    // ---------------------------------------------------------------------------------------

    /**
     * The cadence. Each tick re-reads the gate, so a ringer-mode or volume change takes effect
     * within one period, while every stop that must be instant (working off, microphone, speech,
     * pause, destroy) silences the output at the event itself.
     */
    private val workingPulse =
        object : Runnable {
            override fun run() {
                if (destroyed || !workingRequested) return
                if (WorkingTone.shouldPulse(workingToneInputs())) {
                    workingToneOutput().playPulse()
                } else {
                    workingTone?.stop()
                }
                mainHandler.postDelayed(this, WorkingTone.PERIOD_MS)
            }
        }

    private fun applyWorking(requested: Boolean) {
        if (destroyed || requested == workingRequested) return
        workingRequested = requested
        if (!requested) {
            stopWorkingTone()
            return
        }
        if (paused) return
        mainHandler.removeCallbacks(workingPulse)
        workingPulse.run()
    }

    /** Continues the cadence after a pause, while the page still reports a working turn. */
    private fun resumeWorkingTone() {
        if (destroyed || paused || !workingRequested) return
        mainHandler.removeCallbacks(workingPulse)
        workingPulse.run()
    }

    /** Stops the cadence and releases the output; the page's working state is remembered. */
    private fun stopWorkingTone() {
        mainHandler.removeCallbacks(workingPulse)
        workingTone?.stop()
    }

    /** Silences an in-flight pulse but keeps the cadence, so it can resume when speech ends. */
    private fun hushWorkingTone() {
        workingTone?.stop()
    }

    /** Ends the tone until the page asks again; a microphone tap takes this path. */
    private fun cancelWorkingTone() {
        workingRequested = false
        stopWorkingTone()
    }

    private fun workingToneOutput(): WorkingToneOutput =
        workingTone ?: MediaWorkingToneOutput(mainHandler).also { workingTone = it }

    private fun workingToneInputs(): WorkingToneInputs {
        val audio = activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val ringer =
            when (audio?.ringerMode) {
                AudioManager.RINGER_MODE_NORMAL -> RingerMode.NORMAL
                AudioManager.RINGER_MODE_VIBRATE -> RingerMode.VIBRATE
                else -> RingerMode.SILENT
            }
        val volume =
            audio?.let { manager ->
                runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            } ?: 0
        return WorkingToneInputs(
            working = workingRequested,
            speaking = speakStarted || activeSampleUtterances.isNotEmpty(),
            ringerMode = ringer,
            musicVolume = volume,
            foreground = !paused,
        )
    }

    // ---------------------------------------------------------------------------------------
    // Recognition
    // ---------------------------------------------------------------------------------------

    private fun startListening() {
        if (destroyed) return
        if (!micGranted()) {
            if (permissionDenied) {
                emitError(ERROR_PERMISSION_DENIED, "Microphone permission denied")
                return
            }
            requestMicPermission()
            return
        }
        // Barge-in: never let the assistant talk over the user.
        stopSpeakingInternal(notifyPage = true)
        beginUtterance(retried = false)
    }

    // The microphone permission is checked by startListening() before this runs; the callers that
    // skip it are the permission-result path (granted) and the recreation retry (re-checked).
    @SuppressLint("MissingPermission")
    private fun beginUtterance(retried: Boolean) {
        if (destroyed) return
        val engine = ensureRecognizer() ?: return
        if (listening) {
            runCatching { engine.cancel() }
            listening = false
        }
        endEmitted = false
        retriedThisUtterance = retried
        stoppedByUser = false
        try {
            engine.startListening(recognizerIntent())
            listening = true
            voiceLevel.start()
        } catch (e: RuntimeException) {
            android.util.Log.w(TAG, "voice: startListening failed: ${e.message}")
            retryAfterRecreate(e.message)
        }
    }

    /**
     * Ends capture: the page's `stop()`, the activity pausing, or teardown. `end` goes out once,
     * and only when a capture was actually open, so a late callback cannot revive the session.
     */
    private fun stopListening() {
        // A cancelled recogniser can still deliver an error on some implementations; remember
        // that this end was asked for so that error never recreates the recogniser.
        val owed = captureRequested
        captureRequested = false
        stoppedByUser = true
        mainHandler.removeCallbacks(restartCaptureRunnable)
        voiceLevel.stop()
        if (listening) {
            listening = false
            runCatching { recognizer?.cancel() }
        }
        if (owed) emitEndOnce()
    }

    /**
     * One continuous-capture restart, posted rather than called from the callback: some engines
     * reject `startListening` from inside `onResults`, and the posted hop re-checks the live state
     * so a `stop()` that lands in between cannot leave a restart queued.
     */
    private val restartCaptureRunnable =
        Runnable {
            if (destroyed || paused) return@Runnable
            if (!VoiceCapture.shouldRestart(null, stoppedByUser, captureRequested)) return@Runnable
            if (!micGranted()) return@Runnable
            beginUtterance(retried = false)
        }

    /** Schedules the next recogniser session after a delivered final, unless the page stopped. */
    private fun restartCapture() {
        mainHandler.removeCallbacks(restartCaptureRunnable)
        mainHandler.postDelayed(restartCaptureRunnable, RESTART_DELAY_MS)
    }

    /** Capture truly ends: no more restarts, no more level events, one `end`. */
    private fun endCapture() {
        captureRequested = false
        mainHandler.removeCallbacks(restartCaptureRunnable)
        voiceLevel.stop()
        emitEndOnce()
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        recognizer?.let { return it }
        val created =
            try {
                // On-device recognition (public since API 31, our minSdk) keeps audio on the
                // phone; the platform recogniser is the fallback when no pack is installed.
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(activity)) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(activity)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(activity)
                }
            } catch (e: RuntimeException) {
                android.util.Log.w(TAG, "voice: recogniser unavailable: ${e.message}")
                emitError(ERROR_UNAVAILABLE, "Speech recognition is unavailable on this device")
                null
            }
        created?.setRecognitionListener(recognitionListener)
        recognizer = created
        return created
    }

    private fun destroyRecognizer() {
        val engine = recognizer ?: return
        recognizer = null
        listening = false
        runCatching { engine.setRecognitionListener(null) }
        runCatching { engine.destroy() }
    }

    /**
     * One recreation per utterance: a recogniser that reports busy/client is destroyed and a fresh
     * one starts the same utterance; a second failure surfaces as an error instead of looping.
     */
    private fun retryAfterRecreate(reason: String?) {
        if (retriedThisUtterance || recreateScheduled) {
            emitError(ERROR_INTERNAL, reason ?: "Speech recognition failed")
            endCapture()
            return
        }
        recreateScheduled = true
        destroyRecognizer()
        mainHandler.postDelayed(
            {
                recreateScheduled = false
                if (!destroyed && !paused && captureRequested && !stoppedByUser && micGranted()) {
                    beginUtterance(retried = true)
                }
            },
            RECREATE_DELAY_MS,
        )
    }

    private fun recognizerIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Advisory endpointing hints (milliseconds): a longer complete-silence window for the
            // engines that read them. They are only hints — the on-device recogniser ignores them
            // — so the continuous-capture policy above is what actually keeps the session open.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2400L)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                1400L,
            )
        }

    private val recognitionListener =
        object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) {
                val level = voiceLevel.offer(rmsdB, SystemClock.elapsedRealtime()) ?: return
                emit(VoiceEvents.level(level))
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                // The engine closed this session's microphone; results (or a silence error) follow
                // and restart capture. `end` belongs to a real stop, not to endpointing.
                listening = false
                voiceLevel.stop()
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = firstResult(partialResults) ?: return
                emit(VoiceEvents.partial(text))
            }

            override fun onResults(results: Bundle?) {
                listening = false
                voiceLevel.stop()
                val text = firstResult(results)
                if (VoiceCapture.shouldRestart(null, stoppedByUser, captureRequested)) {
                    // A final is one chunk, not the end of the question: restart capture.
                    if (text != null) emit(VoiceEvents.final(text))
                    restartCapture()
                    return
                }
                if (stoppedByUser) {
                    // The page already ended this utterance; a late chunk must not land after the
                    // message it committed.
                    return
                }
                if (text == null) {
                    emitError(SpeechRecognizer.ERROR_NO_MATCH, "No speech recognised")
                } else {
                    emit(VoiceEvents.final(text))
                }
                endCapture()
            }

            override fun onError(error: Int) {
                listening = false
                voiceLevel.stop()
                android.util.Log.w(TAG, "voice: recognition error $error (${errorMessage(error)})")
                if (stoppedByUser) {
                    // The page (or a pause) already ended this utterance.
                    stoppedByUser = false
                    return
                }
                if (VoiceCapture.shouldRestart(error, stoppedByUser, captureRequested)) {
                    // Speech timeout / no match only means silence: restart, emit nothing.
                    restartCapture()
                    return
                }
                if ((error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_CLIENT) &&
                    !retriedThisUtterance
                ) {
                    retryAfterRecreate(errorMessage(error))
                    return
                }
                emitError(error, errorMessage(error))
                endCapture()
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }

    private fun firstResult(results: Bundle?): String? =
        results
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun errorMessage(error: Int): String =
        when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
            SpeechRecognizer.ERROR_CLIENT -> "Speech recogniser client error"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission denied"
            SpeechRecognizer.ERROR_NETWORK -> "Network error"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout"
            SpeechRecognizer.ERROR_NO_MATCH -> "No speech recognised"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recogniser is busy"
            SpeechRecognizer.ERROR_SERVER -> "Speech recogniser server error"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected"
            else -> "Speech recognition failed ($error)"
        }

    // ---------------------------------------------------------------------------------------
    // TTS engine discovery, voice ranking, and fallback
    // ---------------------------------------------------------------------------------------

    private fun startTtsDiscovery(clearCatalog: Boolean) {
        if (destroyed) return
        shutdownActiveTtsOnly()
        if (clearCatalog) {
            shutdownCatalogProbes()
            engineCatalog.clear()
            bestAvailableVoice = null
        }
        remainingEngineCandidates.clear()
        remainingVoiceCandidates.clear()
        ttsReady = false
        ttsFailed = false

        val epoch = ++ttsBindEpoch
        val choice = preferences.choice
        val preferredPkg = (choice as? VoiceChoice.Manual)?.enginePackage

        // Bind a default-engine instance first so we can query TextToSpeech.getEngines() and
        // getDefaultEngine(). If our ranked winner differs from the default engine (e.g. Google
        // TTS over com.samsung.SMT), we immediately shut down the default probe and bind the
        // preferred engine instead.
        val holder = arrayOfNulls<TextToSpeech>(1)
        val probe =
            try {
                TextToSpeech(activity.applicationContext) { status ->
                    mainHandler.post {
                        val fallbackInfo =
                            activeEngine
                                ?: TtsEngineInfo(
                                    packageName = systemDefaultEngine.orEmpty(),
                                    label = "System TTS",
                                    isSystemDefault = true,
                                )
                        onEngineInit(epoch, fallbackInfo, holder[0], status, allowReRankEngines = true)
                    }
                }
            } catch (e: RuntimeException) {
                markAllTtsFailed("TextToSpeech constructor failed: ${e.message ?: e.javaClass.simpleName}")
                return
            }
        holder[0] = probe

        val (discovered, defaultPkg) = readInstalledEngines(probe)
        if (discovered.isNotEmpty()) {
            populateInstalledEngines(discovered, defaultPkg, preferredPkg, clearCatalog)
            val first = installedEngines.firstOrNull()
            if (preferredPkg != null && installedEngines.none { it.packageName == preferredPkg }) {
                recordDegradation(
                    "Saved TTS engine $preferredPkg is not installed; degrading to ${first?.displayLabel ?: "default"}",
                )
            }
            if (first != null && first.packageName != defaultPkg) {
                recordInfo(
                    "Device default engine: ${defaultPkg ?: "unknown"}; selecting ${first.packageName}",
                )
                // Drop the default-engine probe before its callback can be accepted.
                ttsBindEpoch++
                runCatching { probe.shutdown() }
                remainingEngineCandidates.clear()
                installedEngines.drop(1).forEach(remainingEngineCandidates::addLast)
                bindEngine(first)
                return
            }
            if (first != null) {
                recordInfo("Using TTS engine ${first.packageName} (device default: ${defaultPkg ?: "unknown"})")
                activeEngine = first
                remainingEngineCandidates.clear()
                installedEngines.drop(1).forEach(remainingEngineCandidates::addLast)
            }
        }

        tts = probe
        publishVoiceState()
    }

    private fun readInstalledEngines(instance: TextToSpeech): Pair<List<TtsEngineInfo>, String?> {
        val defaultPkg = runCatching { instance.defaultEngine }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val raw = runCatching { instance.engines.orEmpty() }.getOrElse { emptyList() }
        val mapped =
            raw.mapNotNull { info ->
                val pkg = info.name?.trim().orEmpty()
                if (pkg.isEmpty()) {
                    null
                } else {
                    TtsEngineInfo(
                        packageName = pkg,
                        label = info.label?.trim().orEmpty(),
                        isSystemDefault = pkg == defaultPkg,
                    )
                }
            }
        return mapped to defaultPkg
    }

    private fun populateInstalledEngines(
        discovered: List<TtsEngineInfo>,
        defaultPkg: String?,
        preferredPkg: String?,
        clearCatalog: Boolean,
    ) {
        systemDefaultEngine = defaultPkg
        installedEngines = VoiceRanking.rankEngines(discovered, preferredEnginePackage = preferredPkg)
        if (clearCatalog) engineCatalog.clear()
        val orderedCatalog = LinkedHashMap<String, EngineCatalogEntry>()
        for (engine in installedEngines) {
            val prev = engineCatalog[engine.packageName]
            orderedCatalog[engine.packageName] =
                if (prev != null && !clearCatalog) {
                    prev.copy(engine = engine)
                } else {
                    EngineCatalogEntry(engine = engine, status = EngineProbeStatus.LOADING)
                }
        }
        engineCatalog.clear()
        engineCatalog.putAll(orderedCatalog)
    }

    private fun bindEngine(engineInfo: TtsEngineInfo) {
        if (destroyed) return
        shutdownActiveTtsOnly()
        val epoch = ++ttsBindEpoch
        activeEngine = engineInfo
        if (engineInfo.packageName.isNotBlank()) {
            val prev = engineCatalog[engineInfo.packageName]
            engineCatalog[engineInfo.packageName] =
                EngineCatalogEntry(engineInfo, prev?.voices.orEmpty(), EngineProbeStatus.LOADING)
        }
        publishVoiceState()

        val holder = arrayOfNulls<TextToSpeech>(1)
        val created =
            try {
                if (engineInfo.packageName.isNotBlank()) {
                    TextToSpeech(
                        activity.applicationContext,
                        { status ->
                            mainHandler.post {
                                onEngineInit(epoch, engineInfo, holder[0], status, allowReRankEngines = false)
                            }
                        },
                        engineInfo.packageName,
                    )
                } else {
                    TextToSpeech(activity.applicationContext) { status ->
                        mainHandler.post {
                            onEngineInit(epoch, engineInfo, holder[0], status, allowReRankEngines = false)
                        }
                    }
                }
            } catch (e: RuntimeException) {
                if (engineInfo.packageName.isNotBlank()) {
                    engineCatalog[engineInfo.packageName] =
                        EngineCatalogEntry(engineInfo, emptyList(), EngineProbeStatus.FAILED)
                }
                recordDegradation(
                    "Could not bind TTS engine ${engineInfo.displayLabel}: ${e.message ?: e.javaClass.simpleName}",
                )
                degradeToNextEngine("bind threw")
                return
            }
        holder[0] = created
        tts = created
    }

    private fun onEngineInit(
        epoch: Int,
        engineInfo: TtsEngineInfo,
        engine: TextToSpeech?,
        status: Int,
        allowReRankEngines: Boolean,
    ) {
        if (destroyed || epoch != ttsBindEpoch || engine == null) {
            runCatching { engine?.shutdown() }
            return
        }
        if (status != TextToSpeech.SUCCESS) {
            if (engineInfo.packageName.isNotBlank()) {
                engineCatalog[engineInfo.packageName] =
                    EngineCatalogEntry(engineInfo, emptyList(), EngineProbeStatus.FAILED)
            }
            recordDegradation("TTS engine ${engineInfo.displayLabel} failed to initialise (status $status)")
            degradeToNextEngine("init status $status")
            return
        }

        // Some OEM ROMs populate getEngines() only after the initial binder connection completes.
        if (allowReRankEngines && installedEngines.isEmpty()) {
            val (discovered, defaultPkg) = readInstalledEngines(engine)
            if (discovered.isNotEmpty()) {
                val preferredPkg = (preferences.choice as? VoiceChoice.Manual)?.enginePackage
                populateInstalledEngines(discovered, defaultPkg, preferredPkg, clearCatalog = true)
                val first = installedEngines.firstOrNull()
                if (first != null && first.packageName != defaultPkg) {
                    recordInfo("Device default engine: ${defaultPkg ?: "unknown"}; switching to ${first.packageName}")
                    remainingEngineCandidates.clear()
                    installedEngines.drop(1).forEach(remainingEngineCandidates::addLast)
                    bindEngine(first)
                    return
                }
                if (first != null) {
                    activeEngine = first
                    remainingEngineCandidates.clear()
                    installedEngines.drop(1).forEach(remainingEngineCandidates::addLast)
                }
            }
        }

        val effectiveEngineInfo = activeEngine ?: engineInfo
        applyProsodyAndAudioAttributes(engine)
        engine.setOnUtteranceProgressListener(progressListener)

        val defaultVoiceName = runCatching { engine.defaultVoice?.name }.getOrNull()
        val rawVoices = runCatching { engine.voices?.toList().orEmpty() }.getOrElse { emptyList() }
        val rawByName = LinkedHashMap<String, Voice>(rawVoices.size)
        val candidates = ArrayList<VoiceCandidate>(rawVoices.size)
        for (voice in rawVoices) {
            val name = voice.name ?: continue
            rawByName[name] = voice
            candidates.add(toCandidate(voice, defaultVoiceName))
        }
        activeEngineRawVoices = rawByName
        if (effectiveEngineInfo.packageName.isNotBlank()) {
            engineCatalog[effectiveEngineInfo.packageName] =
                EngineCatalogEntry(effectiveEngineInfo, candidates, EngineProbeStatus.READY)
        }

        val policy = currentRankingPolicy()
        val ranked = VoiceRanking.rankVoices(candidates, policy)
        if (preferences.choice == VoiceChoice.Auto &&
            !policy.isOnline &&
            ranked.firstOrNull()?.requiresNetwork == true &&
            remainingEngineCandidates.isNotEmpty()
        ) {
            recordDegradation(
                "${effectiveEngineInfo.displayLabel} only has network voices while offline; trying next engine",
            )
            degradeToNextEngine("offline with network-only voices")
            return
        }

        if (!applyVoiceSelectionOnActiveEngine(engine, effectiveEngineInfo, candidates, rawByName)) {
            recordDegradation(
                "TTS engine ${effectiveEngineInfo.displayLabel} has no usable voice or language; trying next engine",
            )
            degradeToNextEngine("no usable voice or language")
            return
        }

        recomputeBestAvailableVoice()
        ttsReady = true
        ttsFailed = false
        publishVoiceState()

        if (pendingSampleSpeak) {
            pendingSampleSpeak = false
            speakSampleInternal()
        }
        while (queuedForSpeech.isNotEmpty()) {
            enqueueSentence(queuedForSpeech.removeFirst())
        }
    }

    private fun applyVoiceSelectionOnActiveEngine(
        engine: TextToSpeech,
        engineInfo: TtsEngineInfo,
        candidates: List<VoiceCandidate>,
        rawByName: Map<String, Voice>,
    ): Boolean {
        val policy = currentRankingPolicy()
        val ranked = VoiceRanking.rankVoices(candidates, policy)
        val orderedToTry = ArrayList<VoiceCandidate>(ranked.size + 1)

        val choice = preferences.choice
        if (choice is VoiceChoice.Manual && choice.enginePackage == engineInfo.packageName) {
            val manual = candidates.firstOrNull { it.name == choice.voiceName && !it.notInstalled }
            if (manual != null) {
                orderedToTry.add(manual)
                ranked.filterTo(orderedToTry) { it.name != manual.name }
            } else {
                recordDegradation(
                    "Saved voice '${choice.voiceName}' is unavailable on ${engineInfo.displayLabel}; falling back to ranked voice",
                )
                orderedToTry.addAll(ranked)
            }
        } else {
            orderedToTry.addAll(ranked)
        }

        remainingVoiceCandidates.clear()
        for (index in orderedToTry.indices) {
            val candidate = orderedToTry[index]
            val rawVoice = rawByName[candidate.name] ?: continue
            val result = runCatching { engine.setVoice(rawVoice) }.getOrDefault(TextToSpeech.ERROR)
            if (result == TextToSpeech.SUCCESS) {
                // Some OEM engines reset rate/pitch/attributes when switching voices.
                applyProsodyAndAudioAttributes(engine)
                activeVoice = candidate
                for (rest in index + 1 until orderedToTry.size) {
                    remainingVoiceCandidates.addLast(orderedToTry[rest])
                }
                recordInfo(
                    "Selected ${candidate.name} (${candidate.qualityTier.label}, " +
                        "${if (candidate.requiresNetwork) "Network" else "Local"}) on ${engineInfo.displayLabel}",
                )
                return true
            }
            recordDegradation(
                "Voice '${candidate.name}' on ${engineInfo.displayLabel} failed (code $result); trying next candidate",
            )
        }

        // Degrade to engine default language when the engine exposes no usable Voice objects.
        val langOk = applyLanguage(engine, Locale.getDefault()) || applyLanguage(engine, Locale.US)
        if (!langOk) return false
        applyProsodyAndAudioAttributes(engine)
        val fallbackVoice = runCatching { engine.voice ?: engine.defaultVoice }.getOrNull()
        activeVoice = fallbackVoice?.let { toCandidate(it, fallbackVoice.name) }
        if (orderedToTry.isNotEmpty()) {
            recordDegradation("No ranked voice worked on ${engineInfo.displayLabel}; degraded to engine default")
        } else {
            recordInfo("Using engine language default on ${engineInfo.displayLabel}")
        }
        return true
    }

    private fun applyProsodyAndAudioAttributes(engine: TextToSpeech) {
        runCatching { engine.setAudioAttributes(speechAudioAttributes) }
        runCatching { engine.setSpeechRate(VoiceRanking.DEFAULT_SPEECH_RATE) }
        runCatching { engine.setPitch(VoiceRanking.DEFAULT_PITCH) }
    }

    private fun onCatalogProbeInit(
        engineInfo: TtsEngineInfo,
        probe: TextToSpeech?,
        status: Int,
    ) {
        activeCatalogProbes.remove(engineInfo.packageName)
        if (destroyed || probe == null) {
            runCatching { probe?.shutdown() }
            return
        }
        if (status == TextToSpeech.SUCCESS) {
            val defaultVoiceName = runCatching { probe.defaultVoice?.name }.getOrNull()
            val rawVoices = runCatching { probe.voices?.toList().orEmpty() }.getOrElse { emptyList() }
            val candidates = rawVoices.map { toCandidate(it, defaultVoiceName) }
            engineCatalog[engineInfo.packageName] =
                EngineCatalogEntry(engineInfo, candidates, EngineProbeStatus.READY)
        } else {
            engineCatalog[engineInfo.packageName] =
                EngineCatalogEntry(engineInfo, emptyList(), EngineProbeStatus.FAILED)
        }
        runCatching { probe.shutdown() }
        recomputeBestAvailableVoice()
        publishVoiceState()
    }

    private fun recomputeBestAvailableVoice() {
        val policy = currentRankingPolicy()
        val allBest =
            engineCatalog.values
                .filter { it.status == EngineProbeStatus.READY }
                .mapNotNull { VoiceRanking.selectBestVoice(it.voices, policy) }
        bestAvailableVoice = VoiceRanking.selectBestVoice(allBest, policy) ?: activeVoice
    }

    private fun degradeToNextEngine(reason: String) {
        shutdownActiveTtsOnly()
        val next = remainingEngineCandidates.pollFirst()
        if (next != null) {
            recordDegradation("Degrading TTS ($reason) to ${next.displayLabel}")
            bindEngine(next)
        } else {
            markAllTtsFailed("No working TTS engine remained ($reason)")
        }
    }

    private fun markAllTtsFailed(reason: String) {
        recordDegradation(reason)
        ttsFailed = true
        ttsReady = false
        queuedForSpeech.clear()
        pendingSampleSpeak = false
        activeUtterances.clear()
        activeSampleUtterances.clear()
        inFlightUtterances.clear()
        if (speakStarted) {
            speakStarted = false
            speechIngest.reset()
            abandonAudioFocus()
            emit(VoiceEvents.speakDone())
        } else {
            abandonAudioFocus()
        }
        publishVoiceState()
    }

    private fun shutdownActiveTtsOnly() {
        val engine = tts
        tts = null
        ttsReady = false
        needsAudioWarmup = true
        activeVoice = null
        activeEngineRawVoices = emptyMap()
        remainingVoiceCandidates.clear()
        runCatching { engine?.stop() }
        runCatching { engine?.shutdown() }
    }

    private fun shutdownCatalogProbes() {
        for (probe in activeCatalogProbes.values) {
            runCatching { probe.shutdown() }
        }
        activeCatalogProbes.clear()
    }

    private fun toCandidate(
        voice: Voice,
        defaultVoiceName: String?,
    ): VoiceCandidate =
        VoiceCandidate(
            name = voice.name.orEmpty(),
            locale = voice.locale ?: Locale.US,
            quality = voice.quality,
            latency = voice.latency,
            requiresNetwork = voice.isNetworkConnectionRequired,
            notInstalled = voice.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true,
            isEngineDefault = defaultVoiceName != null && voice.name == defaultVoiceName,
        )

    // ---------------------------------------------------------------------------------------
    // Speech
    // ---------------------------------------------------------------------------------------

    private fun onSpeakText(value: String) {
        if (destroyed) return
        if (value.isBlank()) {
            flushPendingSpeech()
            return
        }
        speechIngest.ingest(value).forEach(::enqueueSentence)
        mainHandler.removeCallbacks(idleFlush)
        if (speechIngest.pending.isNotEmpty()) {
            mainHandler.postDelayed(idleFlush, IDLE_FLUSH_MS)
        }
    }

    private val idleFlush =
        Runnable {
            if (destroyed) return@Runnable
            flushPendingSpeech()
        }

    private fun flushPendingSpeech() {
        mainHandler.removeCallbacks(idleFlush)
        speechIngest.flush().forEach(::enqueueSentence)
        if (activeUtterances.isEmpty() && queuedForSpeech.isEmpty() && speakStarted) {
            scheduleSpeakDone()
        }
    }

    private fun enqueueSentence(
        sentence: String,
        isRetry: Boolean = false,
    ) {
        val clean = sentence.trim()
        if (clean.isBlank()) return
        mainHandler.removeCallbacks(speakDone)
        if (ttsFailed) return
        if (!ttsReady) {
            queuedForSpeech.addLast(clean)
            return
        }
        val engine = tts ?: return
        val isFirstChunk = !speakStarted
        if (isFirstChunk) {
            speakStarted = true
            // The answer is audible now; the pulse must not sit under it. The cadence keeps
            // running and its gate stays closed until speech ends.
            hushWorkingTone()
            requestAudioFocus()
            emit(VoiceEvents.speakStart())
        }

        val silenceMs =
            if (isFirstChunk || needsAudioWarmup) {
                needsAudioWarmup = false
                VoiceRanking.LEAD_IN_SILENCE_MS
            } else {
                VoiceRanking.INTER_CHUNK_SILENCE_MS
            }
        val silenceId = "omdroid-silence-${utteranceSeq++}"
        activeUtterances.add(silenceId)
        val silenceQueued =
            runCatching { engine.playSilentUtterance(silenceMs, TextToSpeech.QUEUE_ADD, silenceId) }
                .getOrDefault(TextToSpeech.ERROR)
        if (silenceQueued != TextToSpeech.SUCCESS) {
            activeUtterances.remove(silenceId)
        }

        val utteranceId = "omdroid-voice-${utteranceSeq++}"
        activeUtterances.add(utteranceId)
        inFlightUtterances[utteranceId] = PendingUtterance(text = clean, isSample = false, retried = isRetry)
        val queued =
            runCatching { engine.speak(clean, TextToSpeech.QUEUE_ADD, null, utteranceId) }
                .getOrDefault(TextToSpeech.ERROR)
        if (queued != TextToSpeech.SUCCESS) {
            activeUtterances.remove(utteranceId)
            val failed = inFlightUtterances.remove(utteranceId)
            handleRuntimeSpeechFailure(failed, errorCode = queued, reason = "speak returned $queued")
            return
        }
        if (activeUtterances.isEmpty()) scheduleSpeakDone()
    }

    private fun speakSampleInternal(isRetry: Boolean = false) {
        val engine = tts ?: return
        stopSampleInternal()
        val sampleIngest = SpeechIngest()
        val sentences = sampleIngest.ingest(VoiceRanking.SAMPLE_SENTENCE) + sampleIngest.flush()
        if (sentences.isEmpty()) return

        hushWorkingTone()
        requestAudioFocus()
        sentences.forEachIndexed { index, sentence ->
            val silenceMs =
                if (index == 0) VoiceRanking.LEAD_IN_SILENCE_MS else VoiceRanking.INTER_CHUNK_SILENCE_MS
            val silenceId = "omdroid-sample-silence-${utteranceSeq++}"
            activeSampleUtterances.add(silenceId)
            val silenceQueued =
                runCatching { engine.playSilentUtterance(silenceMs, TextToSpeech.QUEUE_ADD, silenceId) }
                    .getOrDefault(TextToSpeech.ERROR)
            if (silenceQueued != TextToSpeech.SUCCESS) {
                activeSampleUtterances.remove(silenceId)
            }

            val utteranceId = "omdroid-sample-${utteranceSeq++}"
            activeSampleUtterances.add(utteranceId)
            inFlightUtterances[utteranceId] =
                PendingUtterance(text = sentence, isSample = true, retried = isRetry)
            val queued =
                runCatching { engine.speak(sentence, TextToSpeech.QUEUE_ADD, null, utteranceId) }
                    .getOrDefault(TextToSpeech.ERROR)
            if (queued != TextToSpeech.SUCCESS) {
                activeSampleUtterances.remove(utteranceId)
                val failed = inFlightUtterances.remove(utteranceId)
                handleRuntimeSpeechFailure(failed, errorCode = queued, reason = "sample speak returned $queued")
                return
            }
        }
    }

    private fun stopSampleInternal() {
        pendingSampleSpeak = false
        if (activeSampleUtterances.isEmpty()) return
        activeSampleUtterances.forEach { inFlightUtterances.remove(it) }
        activeSampleUtterances.clear()
        if (activeUtterances.isEmpty()) {
            runCatching { tts?.stop() }
            abandonAudioFocus()
        }
    }

    private fun handleRuntimeSpeechFailure(
        failed: PendingUtterance?,
        errorCode: Int,
        reason: String,
    ) {
        val engine = tts
        val currentEngineInfo = activeEngine
        val isNetworkError =
            errorCode == TextToSpeech.ERROR_NETWORK ||
                errorCode == TextToSpeech.ERROR_NETWORK_TIMEOUT
        val isVoiceScopedError =
            isNetworkError ||
                errorCode == TextToSpeech.ERROR_NOT_INSTALLED_YET ||
                errorCode == TextToSpeech.ERROR_SYNTHESIS

        if (engine != null && currentEngineInfo != null && isVoiceScopedError) {
            val previousVoiceName = activeVoice?.name ?: "default"
            while (remainingVoiceCandidates.isNotEmpty()) {
                val nextVoice = remainingVoiceCandidates.removeFirst()
                if (isNetworkError && nextVoice.requiresNetwork) continue
                val raw = activeEngineRawVoices[nextVoice.name] ?: continue
                val applied = runCatching { engine.setVoice(raw) }.getOrDefault(TextToSpeech.ERROR)
                if (applied == TextToSpeech.SUCCESS) {
                    applyProsodyAndAudioAttributes(engine)
                    activeVoice = nextVoice
                    recordDegradation(
                        "Voice '$previousVoiceName' failed ($reason); degraded to '${nextVoice.name}'",
                    )
                    publishVoiceState()
                    if (failed != null && !failed.retried) {
                        if (failed.isSample) {
                            speakSampleInternal(isRetry = true)
                        } else {
                            enqueueSentence(failed.text, isRetry = true)
                        }
                    }
                    return
                }
            }
        }

        if (remainingEngineCandidates.isNotEmpty()) {
            val deadLabel = currentEngineInfo?.displayLabel ?: "current engine"
            val nextEngine = remainingEngineCandidates.removeFirst()
            recordDegradation("TTS engine '$deadLabel' failed mid-session ($reason); degrading to ${nextEngine.displayLabel}")
            activeUtterances.clear()
            activeSampleUtterances.clear()
            inFlightUtterances.clear()
            if (failed != null && !failed.retried) {
                if (failed.isSample) {
                    pendingSampleSpeak = true
                } else {
                    queuedForSpeech.addFirst(failed.text)
                }
            }
            bindEngine(nextEngine)
            return
        }

        if (failed?.isSample == true) {
            recordDegradation("Sample playback failed ($reason); no fallback voice remained")
            activeSampleUtterances.clear()
            if (activeUtterances.isEmpty()) abandonAudioFocus()
            publishVoiceState()
            return
        }

        markAllTtsFailed("TTS failed mid-session ($reason) and no fallback engine remained")
    }

    private val speakDone =
        Runnable {
            if (destroyed) return@Runnable
            if (activeUtterances.isEmpty() && queuedForSpeech.isEmpty() && speechIngest.pending.isBlank()) {
                val wasSpeaking = speakStarted
                speakStarted = false
                needsAudioWarmup = true
                speechIngest.reset()
                if (activeSampleUtterances.isEmpty()) abandonAudioFocus()
                if (wasSpeaking) emit(VoiceEvents.speakDone())
            }
        }

    /** Gives a mid-answer stream pause a chance to arrive before declaring the answer spoken. */
    private fun scheduleSpeakDone() {
        mainHandler.removeCallbacks(speakDone)
        mainHandler.postDelayed(speakDone, SPEAK_DONE_GRACE_MS)
    }

    private fun stopSpeakingInternal(notifyPage: Boolean) {
        mainHandler.removeCallbacks(idleFlush)
        mainHandler.removeCallbacks(speakDone)
        speechIngest.reset()
        queuedForSpeech.clear()
        activeUtterances.clear()
        activeSampleUtterances.clear()
        inFlightUtterances.clear()
        pendingSampleSpeak = false
        runCatching { tts?.stop() }
        val wasSpeaking = speakStarted
        speakStarted = false
        needsAudioWarmup = true
        abandonAudioFocus()
        if (notifyPage && wasSpeaking) emit(VoiceEvents.speakDone())
    }

    private val progressListener =
        object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                postUtteranceFinished(utteranceId, failed = false, errorCode = TextToSpeech.SUCCESS)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                postUtteranceFinished(utteranceId, failed = true, errorCode = TextToSpeech.ERROR)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                postUtteranceFinished(utteranceId, failed = true, errorCode = errorCode)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                postUtteranceFinished(utteranceId, failed = false, errorCode = TextToSpeech.STOPPED)
            }
        }

    private fun postUtteranceFinished(
        utteranceId: String?,
        failed: Boolean,
        errorCode: Int,
    ) {
        mainHandler.post {
            if (destroyed || utteranceId == null) return@post
            val pending = inFlightUtterances.remove(utteranceId)
            val wasSample = activeSampleUtterances.remove(utteranceId)
            activeUtterances.remove(utteranceId)

            if (failed && pending != null) {
                handleRuntimeSpeechFailure(pending, errorCode = errorCode, reason = "utterance error $errorCode")
                return@post
            }
            if (wasSample && activeSampleUtterances.isEmpty() && activeUtterances.isEmpty() && !speakStarted) {
                abandonAudioFocus()
            }
            if (activeUtterances.isEmpty() && queuedForSpeech.isEmpty() && speakStarted) {
                scheduleSpeakDone()
            }
        }
    }

    private fun applyLanguage(engine: TextToSpeech, locale: Locale): Boolean =
        when (runCatching { engine.setLanguage(locale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)) {
            TextToSpeech.LANG_MISSING_DATA, TextToSpeech.LANG_NOT_SUPPORTED -> false
            else -> true
        }

    // ---------------------------------------------------------------------------------------
    // State & logging
    // ---------------------------------------------------------------------------------------

    private fun recordInfo(message: String) {
        android.util.Log.i(TAG, "voice: $message")
        voiceLog.recordInfo(message)
    }

    private fun recordDegradation(message: String) {
        android.util.Log.w(TAG, "voice: $message")
        voiceLog.recordDegradation(message)
    }

    private fun buildSnapshot(): VoiceSnapshot =
        VoiceSnapshot(
            choice = preferences.choice,
            allowNetworkVoices = preferences.allowNetworkVoices,
            systemDefaultEngine = systemDefaultEngine,
            activeEngine = activeEngine,
            activeVoice = activeVoice,
            bestAvailableVoice = bestAvailableVoice ?: activeVoice,
            engines = engineCatalog.values.toList(),
            ttsReady = ttsReady,
            ttsFailed = ttsFailed,
            degradationLog = voiceLog.snapshot(),
            lastDegradation = voiceLog.lastDegradation,
        )

    private fun publishVoiceState() {
        if (destroyed) return
        val snapshot = buildSnapshot()
        mainHandler.post {
            if (!destroyed) onVoiceStateChanged(snapshot)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Audio focus
    // ---------------------------------------------------------------------------------------

    private fun requestAudioFocus() {
        if (audioFocusRequest != null) return
        val manager = activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val request =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(speechAudioAttributes)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS ||
                        change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    ) {
                        mainHandler.post { stopSpeakingInternal(notifyPage = true) }
                    }
                }
                .build()
        if (manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            audioFocusRequest = request
        }
    }

    private fun abandonAudioFocus() {
        val request = audioFocusRequest ?: return
        audioFocusRequest = null
        val manager = activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        manager.abandonAudioFocusRequest(request)
    }

    // ---------------------------------------------------------------------------------------
    // Event delivery
    // ---------------------------------------------------------------------------------------

    private fun emitError(code: Int, message: String) = emit(VoiceEvents.error(code, message))

    private fun emitEndOnce() {
        if (endEmitted) return
        endEmitted = true
        emit(VoiceEvents.end())
    }

    private fun emit(payload: String) {
        if (destroyed) return
        mainHandler.post {
            if (destroyed) return@post
            try {
                webView.evaluateJavascript(VoiceEvents.invocation(payload), null)
            } catch (e: RuntimeException) {
                android.util.Log.w(TAG, "voice: event delivery failed: ${e.message}")
            }
        }
    }

    private fun micGranted(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        const val JS_NAME = "OmdroidVoice"

        /** The page was not granted the microphone. */
        const val ERROR_PERMISSION_DENIED = 1001

        /** No speech recognition service can run on this device. */
        const val ERROR_UNAVAILABLE = 1002

        /** Internal recogniser failure after the single allowed recreation. */
        const val ERROR_INTERNAL = 1003

        private const val TAG = "Phoshdroid"
        private const val IDLE_FLUSH_MS = 700L
        private const val RESTART_DELAY_MS = 60L
        private const val SPEAK_DONE_GRACE_MS = 900L
        private const val RECREATE_DELAY_MS = 60L
    }
}
