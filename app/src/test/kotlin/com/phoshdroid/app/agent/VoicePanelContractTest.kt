package com.phoshdroid.app.agent

import android.content.SharedPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class VoicePanelContractTest {
    private val repoRoot: File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "app/src/main/AndroidManifest.xml").isFile }

    private fun parseXml(relativePath: String) =
        DocumentBuilderFactory
            .newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(File(repoRoot, relativePath))

    @Test
    fun `VOICE row and picker sheet layouts exist without gradients`() {
        val panelXml = File(repoRoot, "app/src/main/res/layout/activity_tensorfold.xml").readText()
        for (id in listOf("voiceRow", "voiceHeading", "voiceQualityBadge", "voiceSummary", "voicePoorQualityNotice", "voiceTtsSettingsButton", "voiceLogLine")) {
            assertTrue(panelXml.contains("@+id/$id"), "Expected $id in activity_tensorfold.xml")
        }

        val sheetXml = File(repoRoot, "app/src/main/res/layout/sheet_tensorfold_voice.xml").readText()
        for (id in listOf("voiceSheetTitle", "voiceSheetSettingsButton", "voiceAllowNetworkSwitch", "voiceSheetListContainer", "voiceSampleButton", "voiceSheetDoneButton")) {
            assertTrue(sheetXml.contains("@+id/$id"), "Expected $id in sheet_tensorfold_voice.xml")
        }

        for (layout in listOf(
            "app/src/main/res/layout/activity_tensorfold.xml",
            "app/src/main/res/layout/sheet_tensorfold_voice.xml",
            "app/src/main/res/layout/item_tensorfold_voice.xml",
        )) {
            val doc = parseXml(layout)
            assertEquals(0, doc.getElementsByTagName("gradient").length, "$layout must carry no <gradient>")
        }
    }

    @Test
    fun `VoiceBridge sets accessibility speech attributes, rate, pitch, lead-in silence, and QUEUE_ADD`() {
        val bridgeSrc = File(repoRoot, "app/src/main/kotlin/com/phoshdroid/app/agent/VoiceBridge.kt").readText()
        assertTrue(bridgeSrc.contains("USAGE_ASSISTANCE_ACCESSIBILITY"))
        assertTrue(bridgeSrc.contains("CONTENT_TYPE_SPEECH"))
        assertTrue(bridgeSrc.contains("setAudioAttributes("))
        assertTrue(bridgeSrc.contains("setSpeechRate("))
        assertTrue(bridgeSrc.contains("setPitch("))
        assertTrue(bridgeSrc.contains("playSilentUtterance("))
        assertTrue(bridgeSrc.contains("TextToSpeech.QUEUE_ADD"))
        assertTrue(bridgeSrc.contains("instance.engines"))
    }

    @Test
    fun `VoiceBridge keeps capture open and sets the advisory silence hints`() {
        val bridgeSrc = File(repoRoot, "app/src/main/kotlin/com/phoshdroid/app/agent/VoiceBridge.kt").readText()
        assertTrue(bridgeSrc.contains("VoiceCapture.shouldRestart"))
        assertTrue(bridgeSrc.contains("EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2400L"))
        assertTrue(bridgeSrc.contains("EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS"))
        assertTrue(bridgeSrc.contains("1400L"))
        assertTrue(bridgeSrc.contains("VoiceEvents.level"))
        assertTrue(bridgeSrc.contains("SystemClock.elapsedRealtime()"))
    }

    @Test
    fun `VoicePreferences defaults to Auto and round-trips Manual and network opt-in`() {
        val store = InMemorySharedPreferences()
        val prefs = VoicePreferences(store)

        assertEquals(VoiceChoice.Auto, prefs.choice)
        assertFalse(prefs.allowNetworkVoices)

        val manual = VoiceChoice.Manual(VoiceRanking.GOOGLE_TTS_PACKAGE, "en-us-x-tpf-local")
        prefs.choice = manual
        prefs.allowNetworkVoices = true

        assertEquals(manual, prefs.choice)
        assertTrue(prefs.allowNetworkVoices)

        prefs.choice = VoiceChoice.Auto
        assertEquals(VoiceChoice.Auto, prefs.choice)
        assertFalse(store.contains(VoicePreferencesCodec.KEY_VOICE_ENGINE))
        assertFalse(store.contains(VoicePreferencesCodec.KEY_VOICE_NAME))
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)

        override fun getString(key: String?, defValue: String?): String? =
            (map[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = EditorImpl()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) {
                    if (value == null) removals.add(key) else pending[key] = value
                }
                return this
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                if (key != null) {
                    if (values == null) removals.add(key) else pending[key] = values.toSet()
                }
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) {
                    removals.add(key)
                    pending.remove(key)
                }
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                pending.clear()
                removals.clear()
                return this
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach(map::remove)
                map.putAll(pending)
            }
        }
    }
}
