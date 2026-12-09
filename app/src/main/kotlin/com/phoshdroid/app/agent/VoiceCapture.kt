package com.phoshdroid.app.agent

/**
 * Pure continuous-capture rule: when does a finished recogniser session restart instead of ending?
 *
 * r21 contract: `final` no longer ends capture. The page keeps one capture open by calling
 * `start()` once and `stop()` when it is done, and the bridge restarts the recogniser after every
 * delivered result. The recogniser's own endpointing also fires two errors that only mean "the
 * engine heard silence" — `ERROR_SPEECH_TIMEOUT` (6) and `ERROR_NO_MATCH` (7) — and during
 * continuous capture those are not errors to the page: capture restarts and nothing is emitted.
 *
 * Every other recogniser error keeps its old meaning (busy/client retry once, then report), and a
 * session the page ended is never restarted, so a `stop()` cannot be undone by a late callback.
 */
object VoiceCapture {
    /** `SpeechRecognizer.ERROR_SPEECH_TIMEOUT`: the engine's own silence threshold fired. */
    const val ERROR_SPEECH_TIMEOUT = 6

    /** `SpeechRecognizer.ERROR_NO_MATCH`: the engine heard nothing it could transcribe. */
    const val ERROR_NO_MATCH = 7

    /**
     * The one decision.
     *
     * @param errorCode the recogniser error, or null when the callback carries a result or a clean
     *   end of utterance.
     * @param stoppedByUser the page asked to stop, the activity paused, or capture was torn down.
     * @param captureLive the page called `start()` and has not called `stop()` since.
     * @return true to restart capture silently, false to let the caller end or report.
     */
    fun shouldRestart(errorCode: Int?, stoppedByUser: Boolean, captureLive: Boolean): Boolean {
        if (!captureLive || stoppedByUser) return false
        return errorCode == null ||
            errorCode == ERROR_SPEECH_TIMEOUT ||
            errorCode == ERROR_NO_MATCH
    }
}
