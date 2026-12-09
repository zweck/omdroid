package com.phoshdroid.app.agent

/**
 * Builds the one-way events the voice bridge hands to the chat page.
 *
 * The page receives exactly one call per event:
 *
 * ```
 * window.__omdroidVoiceEmit("<json>")
 * ```
 *
 * so every payload is built and escaped here, then wrapped in that call. Keeping the wire format
 * in pure Kotlin lets a JVM unit test pin the contract without a device.
 *
 * Payloads (the strings the page parses):
 * - `{"type":"partial","text":"..."}`
 * - `{"type":"final","text":"..."}`
 * - `{"type":"error","code":<int>,"message":"..."}`
 * - `{"type":"end"}`
 * - `{"type":"speakStart"}`
 * - `{"type":"speakDone"}`
 * - `{"type":"level","db":4.2}` — while capturing, at most every 80 ms
 */
object VoiceEvents {
    const val JS_FUNCTION = "window.__omdroidVoiceEmit"

    fun partial(text: String): String = event("partial", "\"text\":${quote(text)}")

    fun final(text: String): String = event("final", "\"text\":${quote(text)}")

    fun error(code: Int, message: String): String =
        event("error", "\"code\":$code,\"message\":${quote(message)}")

    fun end(): String = event("end", "")

    fun speakStart(): String = event("speakStart", "")

    fun speakDone(): String = event("speakDone", "")

    /**
     * One microphone level while capturing; [db] is clamped to the contract's `[-2, 10]` (as
     * [VoiceLevel] already did) and written with one decimal place, so the payload is a plain JSON
     * number with no locale-dependent decimal separator.
     */
    fun level(db: Float): String = event("level", "\"db\":${decimalClamped(db)}")

    /** The single `evaluateJavascript` argument for [payload]. */
    fun invocation(payload: String): String = "$JS_FUNCTION(${quote(payload)})"

    private fun event(type: String, fields: String): String =
        if (fields.isEmpty()) {
            "{\"type\":${quote(type)}}"
        } else {
            "{\"type\":${quote(type)},$fields}"
        }

    private fun decimalClamped(value: Float): String {
        val clamped =
            if (value.isFinite()) {
                value.coerceIn(VoiceLevel.MIN_DB, VoiceLevel.MAX_DB)
            } else {
                VoiceLevel.MIN_DB
            }
        val tenths = Math.round(clamped * 10f)
        val sign = if (tenths < 0) "-" else ""
        val magnitude = kotlin.math.abs(tenths)
        return "$sign${magnitude / 10}.${magnitude % 10}"
    }

    /** A JSON (and JavaScript) string literal holding [value]. */
    fun quote(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                // JavaScript line separators end a string literal before ES2019.
                '\u2028' -> out.append("\\u2028")
                '\u2029' -> out.append("\\u2029")
                else ->
                    if (ch < ' ') {
                        out.append("\\u")
                        val hex = Integer.toHexString(ch.code)
                        repeat(4 - hex.length) { out.append('0') }
                        out.append(hex)
                    } else {
                        out.append(ch)
                    }
            }
        }
        return out.append('"').toString()
    }
}
