package com.phoshdroid.app.agent

import java.net.URI
import java.util.Locale

/**
 * A validated call of the agent's `device` tool: one action from the guest proxy, with the
 * arguments after [DeviceActions] checked their types and ranges.
 */
data class DeviceCall(
    val action: String,
    val args: Map<String, Any?>,
)

/** A launcher-visible app: the package the activity lives in and the label its icon shows. */
data class DeviceApp(
    val packageName: String,
    val label: String,
)

/** Result of validating one guest request. */
sealed class DeviceValidation {
    data class Accepted(val call: DeviceCall) : DeviceValidation()

    data class Rejected(val code: String, val message: String) : DeviceValidation()
}

/** Result of resolving `open_app`'s `package` or `query` against the launcher list. */
sealed class DeviceAppMatch {
    data class Found(val app: DeviceApp) : DeviceAppMatch()

    data class Ambiguous(val candidates: List<DeviceApp>) : DeviceAppMatch()

    object NotFound : DeviceAppMatch()
}

/**
 * Pure rules for the agent's `device` tool.
 *
 * The guest proxy sends one action at a time over [DeviceBridge]'s socket. This object decides
 * whether that action exists and whether its arguments are legal, and resolves a label query to
 * an installed app; [DeviceBridge] owns the socket and the Android calls. Nothing here touches
 * the framework, so the JVM unit test pins every rule without a device.
 *
 * The action set is closed: anything not in [ACTIONS] is `unknown_action`, and an action's
 * argument map is closed too, so a typo cannot silently do something else.
 */
object DeviceActions {
    val ACTIONS =
        listOf(
            "device_info",
            "list_apps",
            "open_app",
            "open_url",
            "share",
            "clipboard_get",
            "clipboard_set",
            "notify",
            "volume",
            "torch",
            "vibrate",
            "open_settings",
        )

    val VOLUME_STREAMS = listOf("media", "ring", "alarm", "call")

    val SETTINGS_PAGES =
        listOf(
            "wifi",
            "bluetooth",
            "battery",
            "apps",
            "display",
            "sound",
            "location",
            "data_usage",
            "notifications",
        )

    const val MAX_TEXT = 8192
    const val MAX_URL = 2048
    const val MAX_TITLE = 128
    const val MAX_BODY = 1024
    const val MAX_SUBJECT = 200
    const val MAX_PACKAGE = 255

    /** Launcher entries the bridge reports; a phone has far fewer, this only bounds the frame. */
    const val MAX_APPS = 400

    /** Candidates named in an `ambiguous` error, most useful first. */
    const val MAX_CANDIDATES = 8

    /** Longest clipboard text this tool reads or writes. */
    fun capText(text: String): String = if (text.length > MAX_TEXT) text.substring(0, MAX_TEXT) else text

    fun validate(
        action: String?,
        args: Map<String, Any?>?,
    ): DeviceValidation {
        val name = action?.trim().orEmpty()
        if (name.isEmpty()) return DeviceValidation.Rejected("invalid_action", "action must be a non-empty string")
        if (name !in ACTIONS) return DeviceValidation.Rejected("unknown_action", "unknown device action: $name")
        val raw = args ?: emptyMap()
        val extra = raw.keys - allowedArgs(name)
        if (extra.isNotEmpty()) {
            return DeviceValidation.Rejected("invalid_args", "unexpected arg(s) for $name: ${extra.sorted().joinToString(", ")}")
        }
        return try {
            DeviceValidation.Accepted(DeviceCall(name, buildArgs(name, raw)))
        } catch (bad: BadArg) {
            DeviceValidation.Rejected(bad.code, bad.message ?: "invalid args")
        }
    }

    /**
     * Resolves `open_app`'s target: an exact package wins; otherwise the label is matched
     * case-insensitively, and a single label containing the query is accepted as a fallback.
     * Two or more label matches are [DeviceAppMatch.Ambiguous] rather than a guess.
     */
    fun matchApp(
        apps: List<DeviceApp>,
        packageName: String? = null,
        query: String? = null,
    ): DeviceAppMatch {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isNotEmpty()) {
            val exact = apps.firstOrNull { it.packageName == pkg }
            return if (exact != null) DeviceAppMatch.Found(exact) else DeviceAppMatch.NotFound
        }
        val text = query?.trim().orEmpty()
        if (text.isEmpty()) return DeviceAppMatch.NotFound
        apps.firstOrNull { it.packageName.equals(text, ignoreCase = true) }?.let { return DeviceAppMatch.Found(it) }
        val exactLabel = apps.filter { it.label.equals(text, ignoreCase = true) }.distinctBy { it.packageName }
        if (exactLabel.size == 1) return DeviceAppMatch.Found(exactLabel[0])
        if (exactLabel.size > 1) return DeviceAppMatch.Ambiguous(exactLabel.take(MAX_CANDIDATES))
        val loose =
            apps.filter { it.label.lowercase(Locale.ROOT).contains(text.lowercase(Locale.ROOT)) }
                .distinctBy { it.packageName }
        return when {
            loose.size == 1 -> DeviceAppMatch.Found(loose[0])
            loose.size > 1 -> DeviceAppMatch.Ambiguous(loose.take(MAX_CANDIDATES))
            else -> DeviceAppMatch.NotFound
        }
    }

    private fun allowedArgs(action: String): Set<String> =
        when (action) {
            "open_app" -> setOf("package", "query")
            "open_url" -> setOf("url")
            "share" -> setOf("text", "subject")
            "clipboard_set" -> setOf("text")
            "notify" -> setOf("title", "body")
            "volume" -> setOf("stream", "percent")
            "torch" -> setOf("on")
            "vibrate" -> setOf("ms")
            "open_settings" -> setOf("page")
            else -> emptySet()
        }

    private fun buildArgs(
        action: String,
        raw: Map<String, Any?>,
    ): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        when (action) {
            "device_info", "list_apps", "clipboard_get" -> Unit
            "open_app" -> {
                val hasPackage = raw.containsKey("package")
                val hasQuery = raw.containsKey("query")
                if (hasPackage == hasQuery) {
                    throw BadArg("invalid_args", "open_app needs exactly one of package or query")
                }
                if (hasPackage) out["package"] = token(raw, "package", MAX_PACKAGE) else out["query"] = token(raw, "query", MAX_PACKAGE)
            }
            "open_url" -> out["url"] = httpUrl(token(raw, "url", MAX_URL))
            "share" -> {
                out["text"] = text(raw, "text", MAX_TEXT)
                if (raw.containsKey("subject")) out["subject"] = text(raw, "subject", MAX_SUBJECT)
            }
            "clipboard_set" -> out["text"] = text(raw, "text", MAX_TEXT, allowEmpty = true)
            "notify" -> {
                out["title"] = text(raw, "title", MAX_TITLE)
                out["body"] = if (raw.containsKey("body")) text(raw, "body", MAX_BODY, allowEmpty = true) else ""
            }
            "volume" -> {
                out["stream"] = enumArg(raw, "stream", VOLUME_STREAMS)
                out["percent"] = number(raw, "percent", 0, 100)
            }
            "torch" -> out["on"] = flag(raw, "on")
            "vibrate" -> out["ms"] = number(raw, "ms", 1, 5000)
            "open_settings" -> out["page"] = enumArg(raw, "page", SETTINGS_PAGES)
        }
        return out
    }

    private class BadArg(
        val code: String,
        message: String,
    ) : Exception(message)

    /** An identifier-like string: trimmed, non-empty, bounded. */
    private fun token(
        raw: Map<String, Any?>,
        key: String,
        max: Int,
    ): String {
        val value = raw[key] ?: throw BadArg("missing_arg", "missing arg: $key")
        if (value !is String) throw BadArg("invalid_arg", "$key must be a string")
        val trimmed = value.trim()
        if (trimmed.isEmpty()) throw BadArg("invalid_arg", "$key must not be empty")
        if (trimmed.length > max) throw BadArg("invalid_arg", "$key is longer than $max characters")
        return trimmed
    }

    /** Free text: kept as sent (surrounding whitespace is meaningful in a clipboard body). */
    private fun text(
        raw: Map<String, Any?>,
        key: String,
        max: Int,
        allowEmpty: Boolean = false,
    ): String {
        val value = raw[key] ?: throw BadArg("missing_arg", "missing arg: $key")
        if (value !is String) throw BadArg("invalid_arg", "$key must be a string")
        if (!allowEmpty && value.isBlank()) throw BadArg("invalid_arg", "$key must not be empty")
        if (value.length > max) throw BadArg("invalid_arg", "$key is longer than $max characters")
        return value
    }

    private fun number(
        raw: Map<String, Any?>,
        key: String,
        min: Int,
        max: Int,
    ): Int {
        val value = raw[key] ?: throw BadArg("missing_arg", "missing arg: $key")
        val parsed =
            when (value) {
                is Int -> value
                is Long -> value.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
                is Double -> value.takeIf { it % 1.0 == 0.0 && it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }?.toInt()
                else -> null
            } ?: throw BadArg("invalid_arg", "$key must be an integer")
        if (parsed < min || parsed > max) throw BadArg("invalid_arg", "$key must be between $min and $max")
        return parsed
    }

    private fun flag(
        raw: Map<String, Any?>,
        key: String,
    ): Boolean {
        val value = raw[key] ?: throw BadArg("missing_arg", "missing arg: $key")
        if (value !is Boolean) throw BadArg("invalid_arg", "$key must be a boolean")
        return value
    }

    private fun enumArg(
        raw: Map<String, Any?>,
        key: String,
        allowed: List<String>,
    ): String {
        val value = token(raw, key, 32).lowercase(Locale.ROOT)
        if (value !in allowed) throw BadArg("invalid_arg", "$key must be one of ${allowed.joinToString(", ")}")
        return value
    }

    private fun httpUrl(url: String): String {
        val uri =
            try {
                URI(url)
            } catch (_: Exception) {
                null
            }
        val scheme = uri?.scheme?.lowercase(Locale.ROOT)
        if (uri == null || scheme !in setOf("http", "https") || uri.host.isNullOrEmpty()) {
            throw BadArg("bad_url", "url must be an absolute http or https URL")
        }
        return url
    }
}
