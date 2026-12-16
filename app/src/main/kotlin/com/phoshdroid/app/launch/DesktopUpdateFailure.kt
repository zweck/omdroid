package com.phoshdroid.app.launch

/** What the launcher should show when the desktop-update phase throws before launch. */
sealed interface DesktopUpdateError {
    /** Storage fell below the precheck floor: show the exact space shortfall with a retry button. */
    data class InsufficientSpace(
        val requiredBytes: Long,
        val availableBytes: Long,
    ) : DesktopUpdateError

    /** Any other update error: show the standard safe-files headline plus a copyable [detail]. */
    data class Failed(
        val detail: String,
    ) : DesktopUpdateError
}

/**
 * Turns an exception from the desktop-update step into a bounded, copyable diagnostic for the
 * launcher screen, so a user without adb can distinguish low storage from a checksum, staging,
 * missing-tree or overlay failure.
 */
object DesktopUpdateFailure {
    private const val MAX_CAUSE_DEPTH = 8
    private const val MAX_DETAIL_CHARS = 240

    fun classify(error: Throwable): DesktopUpdateError {
        findInsufficientSpace(error)?.let { space ->
            return DesktopUpdateError.InsufficientSpace(space.requiredBytes, space.availableBytes)
        }
        return DesktopUpdateError.Failed(detail(error))
    }

    fun detail(error: Throwable): String {
        val leaf = innermostMeaningful(error)
        val raw = leaf.message?.let(::sanitize)?.takeIf { it.isNotEmpty() }
        val name = leaf::class.java.simpleName.ifEmpty { "Error" }
        val text =
            when {
                raw == null -> name
                leaf is IllegalStateException || leaf is IllegalArgumentException -> raw
                else -> "$name: $raw"
            }
        return if (text.length <= MAX_DETAIL_CHARS) text else text.take(MAX_DETAIL_CHARS - 1) + "\u2026"
    }

    private fun findInsufficientSpace(error: Throwable): DesktopUpdate.InsufficientSpaceException? {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth++ < MAX_CAUSE_DEPTH) {
            if (current is DesktopUpdate.InsufficientSpaceException) return current
            current = current.cause
        }
        return null
    }

    private fun innermostMeaningful(error: Throwable): Throwable {
        var chosen = error
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth++ < MAX_CAUSE_DEPTH) {
            if (!current.message.isNullOrBlank()) chosen = current
            current = current.cause
        }
        return chosen
    }

    private fun sanitize(message: String): String =
        buildString(message.length) {
            var lastWasSpace = true
            for (ch in message) {
                if (ch.isISOControl() || ch.isWhitespace()) {
                    if (!lastWasSpace) {
                        append(' ')
                        lastWasSpace = true
                    }
                } else {
                    append(ch)
                    lastWasSpace = false
                }
            }
        }.trim()
}
