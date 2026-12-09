package com.phoshdroid.app.agent

/**
 * Pure policy for the `level` events the bridge emits while the microphone captures.
 *
 * `RecognitionListener.onRmsChanged` fires far faster than the chat page's ASCII meter needs (on
 * many engines several hundred times a second), so this class throttles it to one event per
 * [INTERVAL_MS] and clamps the reported decibels to [MIN_DB]..[MAX_DB]. Those three numbers are the
 * r21 contract's; the page asserts them from its side and `VoiceLevelTest` pins them here.
 *
 * Push model, no timer: every recogniser callback offers a value and the class answers with the
 * value to emit now, or `null` when the page should not see this sample. A sample inside the window
 * is dropped, and because the next offer carries the freshest RMS the value eventually emitted is
 * always the latest one the engine reported. [start] and [stop] reset the window, so the first
 * value of each capture is emitted at once.
 */
class VoiceLevel(
    private val minDb: Float = MIN_DB,
    private val maxDb: Float = MAX_DB,
    private val intervalMs: Long = INTERVAL_MS,
) {
    private var capturing = false
    private var emittedAtMs = NOTHING

    /** True between [start] and [stop]; no level is ever emitted outside that span. */
    val isCapturing: Boolean
        get() = capturing

    /** Starts a capture; the next offered value is emitted regardless of the last emission. */
    fun start() {
        capturing = true
        emittedAtMs = NOTHING
    }

    /** Ends a capture; [offer] answers null until the next [start]. */
    fun stop() {
        capturing = false
        emittedAtMs = NOTHING
    }

    /**
     * One `onRmsChanged` sample at [nowMs] (a monotonic clock, e.g. `SystemClock.elapsedRealtime`).
     *
     * @return the clamped value to emit, or null when not capturing, when [rmsDb] is not finite, or
     *   when the previous emission is less than [intervalMs] old.
     */
    fun offer(rmsDb: Float, nowMs: Long): Float? {
        if (!capturing) return null
        if (!rmsDb.isFinite()) return null
        val value = rmsDb.coerceIn(minDb, maxDb)
        if (emittedAtMs != NOTHING && nowMs - emittedAtMs < intervalMs) return null
        emittedAtMs = nowMs
        return value
    }

    companion object {
        /** Lower clamp: quieter than this reads as silence. */
        const val MIN_DB = -2f

        /** Upper clamp: the loudest value the meter distinguishes. */
        const val MAX_DB = 10f

        /** At most one level event per this interval (12.5 Hz). */
        const val INTERVAL_MS = 80L

        private const val NOTHING = Long.MIN_VALUE
    }
}
