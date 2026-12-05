package com.phoshdroid.app.launch

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale
import java.util.Properties

/** Transient progress only; root publication and recovery keep their own durable state. */
class GuestUpdateProgress(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    enum class Stage {
        PREPARING, CHECKING_STORAGE, COPYING, CHECKING_PACKAGES, DOWNLOADING,
        INSTALLING, VERIFYING, SETTINGS, DESKTOP_FILES, FINISHING,
    }

    data class Snapshot(val stage: Stage, val startedAtMillis: Long) {
        fun elapsed(nowMillis: Long): String {
            val seconds = ((nowMillis - startedAtMillis) / 1000).coerceAtLeast(0)
            return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
        }
    }

    @Volatile var snapshot: Snapshot? = null
        private set

    @Synchronized fun begin() { snapshot = Snapshot(Stage.PREPARING, clock()) }
    @Synchronized fun stage(stage: Stage) { snapshot = snapshot?.copy(stage = stage) }
    @Synchronized fun finish() { snapshot = null }
    fun elapsed(snapshot: Snapshot): String = snapshot.elapsed(clock())

    companion object {
        /** The guest publishes a small atomic stage record, never UI text or log lines. */
        internal fun readGuestStage(file: File): Stage? = runCatching {
            if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() !in 1..512) return null
            val values = Properties().apply { file.inputStream().use { load(it) } }
            if (values.getProperty("format") != "1") return null
            when (values.getProperty("stage")) {
                "checking_packages" -> Stage.CHECKING_PACKAGES
                "downloading" -> Stage.DOWNLOADING
                "installing" -> Stage.INSTALLING
                "verifying" -> Stage.VERIFYING
                "settings" -> Stage.SETTINGS
                else -> null
            }
        }.getOrNull()
    }
}
