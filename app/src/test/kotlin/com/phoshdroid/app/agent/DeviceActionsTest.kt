package com.phoshdroid.app.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DeviceActionsTest {
    private fun accepted(
        action: String,
        args: Map<String, Any?> = emptyMap(),
    ): DeviceCall {
        val result = DeviceActions.validate(action, args)
        assertTrue(result is DeviceValidation.Accepted, "$action should be accepted, got $result")
        return (result as DeviceValidation.Accepted).call
    }

    private fun rejected(
        action: String,
        args: Map<String, Any?> = emptyMap(),
    ): DeviceValidation.Rejected {
        val result = DeviceActions.validate(action, args)
        assertTrue(result is DeviceValidation.Rejected, "$action should be rejected, got $result")
        return result as DeviceValidation.Rejected
    }

    @Test
    fun `every action validates with the arguments it documents`() {
        assertEquals(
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
            ),
            DeviceActions.ACTIONS,
        )
        accepted("device_info")
        accepted("list_apps")
        accepted("clipboard_get")
        assertEquals(mapOf("package" to "com.android.settings"), accepted("open_app", mapOf("package" to "com.android.settings")).args)
        assertEquals(mapOf("query" to "Settings"), accepted("open_app", mapOf("query" to "Settings")).args)
        assertEquals(mapOf("url" to "https://example.com/a"), accepted("open_url", mapOf("url" to "https://example.com/a")).args)
        assertEquals(mapOf("text" to "hello"), accepted("share", mapOf("text" to "hello")).args)
        assertEquals(mapOf("text" to "hello", "subject" to "s"), accepted("share", mapOf("text" to "hello", "subject" to "s")).args)
        assertEquals(mapOf("text" to ""), accepted("clipboard_set", mapOf("text" to "")).args)
        assertEquals(mapOf("title" to "T", "body" to ""), accepted("notify", mapOf("title" to "T")).args)
        assertEquals(mapOf("title" to "T", "body" to "B"), accepted("notify", mapOf("title" to "T", "body" to "B")).args)
        assertEquals(mapOf("stream" to "media", "percent" to 40), accepted("volume", mapOf("stream" to "Media", "percent" to 40)).args)
        assertEquals(mapOf("on" to true), accepted("torch", mapOf("on" to true)).args)
        assertEquals(mapOf("ms" to 40), accepted("vibrate", mapOf("ms" to 40)).args)
        assertEquals(mapOf("page" to "wifi"), accepted("open_settings", mapOf("page" to "wifi")).args)
    }

    @Test
    fun `unknown actions are rejected by name`() {
        assertEquals("unknown_action", rejected("flashlight").code)
        assertEquals("unknown_action", DeviceActions.validate("nope", emptyMap()).let { (it as DeviceValidation.Rejected).code })
        assertEquals("invalid_action", rejected("  ").code)
    }

    @Test
    fun `actions without arguments reject stray keys`() {
        for (action in listOf("device_info", "list_apps", "clipboard_get")) {
            val failure = rejected(action, mapOf("package" to "x"))
            assertEquals("invalid_args", failure.code, action)
        }
    }

    @Test
    fun `open_app needs exactly one of package or query`() {
        assertEquals("invalid_args", rejected("open_app").code)
        assertEquals("invalid_args", rejected("open_app", mapOf("package" to "a", "query" to "b")).code)
        assertEquals("invalid_arg", rejected("open_app", mapOf("package" to "  ")).code)
        assertEquals("invalid_arg", rejected("open_app", mapOf("query" to 7)).code)
        assertEquals("invalid_arg", rejected("open_app", mapOf("package" to "a".repeat(256))).code)
    }

    @Test
    fun `open_url accepts only absolute http and https URLs`() {
        for (url in listOf("javascript:alert(1)", "file:///etc/passwd", "data:text/plain,hi", "ftp://example.com", "/relative", "https://")) {
            val failure = rejected("open_url", mapOf("url" to url))
            assertEquals("bad_url", failure.code, url)
        }
        accepted("open_url", mapOf("url" to "http://example.com"))
        accepted("open_url", mapOf("url" to "HTTPS://Example.com/x?y=1"))
    }

    @Test
    fun `text arguments are bounded but keep their content`() {
        assertEquals("invalid_arg", rejected("share", mapOf("text" to "a".repeat(DeviceActions.MAX_TEXT + 1))).code)
        assertEquals("a".repeat(DeviceActions.MAX_TEXT), accepted("share", mapOf("text" to "a".repeat(DeviceActions.MAX_TEXT))).args["text"])
        assertEquals(" spaced ", accepted("share", mapOf("text" to " spaced ")).args["text"])
        assertEquals("invalid_arg", rejected("notify", mapOf("title" to "a".repeat(DeviceActions.MAX_TITLE + 1))).code)
        assertEquals("invalid_arg", rejected("notify", mapOf("title" to " ")).code)
        assertEquals("invalid_arg", rejected("notify", mapOf("title" to "t", "body" to "b".repeat(DeviceActions.MAX_BODY + 1))).code)
        assertEquals("invalid_arg", rejected("clipboard_set", mapOf("text" to "a".repeat(DeviceActions.MAX_TEXT + 1))).code)
    }

    @Test
    fun `volume and vibrate keep their ranges and types`() {
        assertEquals("invalid_arg", rejected("volume", mapOf("stream" to "media", "percent" to 101)).code)
        assertEquals("invalid_arg", rejected("volume", mapOf("stream" to "media", "percent" to -1)).code)
        assertEquals("invalid_arg", rejected("volume", mapOf("stream" to "media", "percent" to true)).code)
        assertEquals("invalid_arg", rejected("volume", mapOf("stream" to "media", "percent" to 40.5)).code)
        assertEquals(40, accepted("volume", mapOf("stream" to "media", "percent" to 40L)).args["percent"])
        assertEquals("invalid_arg", rejected("vibrate", mapOf("ms" to 0)).code)
        assertEquals("invalid_arg", rejected("vibrate", mapOf("ms" to 5001)).code)
        assertEquals("invalid_arg", rejected("torch", mapOf("on" to 1)).code)
    }

    @Test
    fun `enum arguments are closed`() {
        for (stream in DeviceActions.VOLUME_STREAMS) {
            accepted("volume", mapOf("stream" to stream, "percent" to 10))
        }
        assertEquals("invalid_arg", rejected("volume", mapOf("stream" to "system", "percent" to 10)).code)
        for (page in DeviceActions.SETTINGS_PAGES) {
            accepted("open_settings", mapOf("page" to page))
        }
        assertEquals("invalid_arg", rejected("open_settings", mapOf("page" to "developer")).code)
    }

    @Test
    fun `matchApp prefers an exact package then a case-insensitive label`() {
        val apps =
            listOf(
                DeviceApp("com.android.settings", "Settings"),
                DeviceApp("com.example.notes", "Notes"),
                DeviceApp("com.example.notepad", "Notepad"),
            )
        assertEquals(DeviceAppMatch.Found(apps[0]), DeviceActions.matchApp(apps, packageName = "com.android.settings"))
        assertEquals(DeviceAppMatch.NotFound, DeviceActions.matchApp(apps, packageName = "com.android.set"))
        assertEquals(DeviceAppMatch.Found(apps[1]), DeviceActions.matchApp(apps, query = "notes"))
        assertEquals(DeviceAppMatch.Found(apps[1]), DeviceActions.matchApp(apps, query = "  NOTES  "))
        assertEquals(DeviceAppMatch.NotFound, DeviceActions.matchApp(apps, query = "calendar"))
        assertEquals(DeviceAppMatch.NotFound, DeviceActions.matchApp(apps))
    }

    @Test
    fun `matchApp reports ambiguous label matches instead of guessing`() {
        val apps =
            listOf(
                DeviceApp("com.a.mail", "Mail"),
                DeviceApp("com.b.mail", "Mail"),
                DeviceApp("com.c.calendar", "Calendar"),
            )
        val match = DeviceActions.matchApp(apps, query = "mail")
        assertTrue(match is DeviceAppMatch.Ambiguous, "got $match")
        assertEquals(listOf("com.a.mail", "com.b.mail"), (match as DeviceAppMatch.Ambiguous).candidates.map { it.packageName })
    }

    @Test
    fun `matchApp accepts a unique label that contains the query`() {
        val apps = listOf(DeviceApp("com.example.camera", "Open Camera"), DeviceApp("com.example.maps", "Maps"))
        assertEquals(DeviceAppMatch.Found(apps[0]), DeviceActions.matchApp(apps, query = "camera"))
    }

    @Test
    fun `capText bounds a clipboard read`() {
        val long = "x".repeat(DeviceActions.MAX_TEXT + 500)
        assertEquals(DeviceActions.MAX_TEXT, DeviceActions.capText(long).length)
        assertFalse(DeviceActions.capText("short").length > DeviceActions.MAX_TEXT)
        assertEquals("", DeviceActions.capText(""))
    }
}
