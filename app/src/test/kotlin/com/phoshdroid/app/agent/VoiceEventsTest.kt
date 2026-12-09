package com.phoshdroid.app.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceEventsTest {
    @Test
    fun `builds every documented partial event`() {
        assertEquals(
            "{\"type\":\"partial\",\"text\":\"hello\"}",
            VoiceEvents.partial("hello"),
        )
    }

    @Test
    fun `builds every documented final event`() {
        assertEquals(
            "{\"type\":\"final\",\"text\":\"hello there\"}",
            VoiceEvents.final("hello there"),
        )
    }

    @Test
    fun `builds an error event with a numeric code`() {
        assertEquals(
            "{\"type\":\"error\",\"code\":7,\"message\":\"No speech recognised\"}",
            VoiceEvents.error(7, "No speech recognised"),
        )
    }

    @Test
    fun `builds the bodyless lifecycle events`() {
        assertEquals("{\"type\":\"end\"}", VoiceEvents.end())
        assertEquals("{\"type\":\"speakStart\"}", VoiceEvents.speakStart())
        assertEquals("{\"type\":\"speakDone\"}", VoiceEvents.speakDone())
    }

    @Test
    fun `escapes quotes, backslashes and controls in text`() {
        val payload = VoiceEvents.partial("say \"hi\"\\\n\tthere\u0001")
        assertEquals(
            "{\"type\":\"partial\",\"text\":\"say \\\"hi\\\"\\\\\\n\\tthere\\u0001\"}",
            payload,
        )
    }

    @Test
    fun `keeps non-ascii text readable`() {
        assertTrue(VoiceEvents.final("héllo 世界 🙂").contains("héllo 世界 🙂"))
    }

    @Test
    fun `escapes javascript line separators`() {
        assertTrue(VoiceEvents.partial("a\u2028b").contains("a\\u2028b"))
    }

    @Test
    fun `builds a level event as a plain JSON number`() {
        assertEquals("{\"type\":\"level\",\"db\":3.4}", VoiceEvents.level(3.4f))
        assertEquals("{\"type\":\"level\",\"db\":0.0}", VoiceEvents.level(0f))
        assertEquals("{\"type\":\"level\",\"db\":-2.0}", VoiceEvents.level(-2.04f))
    }

    @Test
    fun `clamps level events to the contract band`() {
        assertEquals("{\"type\":\"level\",\"db\":10.0}", VoiceEvents.level(15f))
        assertEquals("{\"type\":\"level\",\"db\":-2.0}", VoiceEvents.level(-30f))
        assertEquals("{\"type\":\"level\",\"db\":-2.0}", VoiceEvents.level(Float.NaN))
    }

    @Test
    fun `wraps a payload as one quoted javascript argument`() {
        val call = VoiceEvents.invocation(VoiceEvents.end())
        assertEquals("window.__omdroidVoiceEmit(\"{\\\"type\\\":\\\"end\\\"}\")", call)
    }
}
