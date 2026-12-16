package com.phoshdroid.app.proot

import com.phoshdroid.app.launch.GuestTimezone
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

class GuestEnvironmentSyncTest {
    @TempDir lateinit var root: File

    @Test fun `syncs both DNS and timezone and isolates errors between them`() {
        val errors = mutableListOf<String>()
        var tzCalled = false
        val updater =
            GuestEnvironmentUpdater(
                syncDns = { throw IOException("transient link read") },
                syncTimezone = {
                    tzCalled = true
                    true
                },
                onError = { phase, _ -> errors += phase },
            )

        assertFalse(updater.runDnsSync())
        assertTrue(updater.runTimezoneSync())
        assertTrue(tzCalled)
        assertEquals(listOf("dns"), errors)
    }

    @Test fun `live updates both resolv conf and localtime in the same guest root`() {
        File(root, "etc").mkdirs()
        File(root, "usr/share/zoneinfo/UTC").apply { parentFile!!.mkdirs(); writeText("UTC-tz") }
        File(root, "usr/share/zoneinfo/America/New_York").apply { parentFile!!.mkdirs(); writeText("NY-tz") }

        var currentDns = listOf("192.168.0.1")
        var currentZone = "UTC"
        val updater =
            GuestEnvironmentUpdater(
                syncDns = { GuestResolver.syncFile(root, currentDns) },
                syncTimezone = { GuestTimezone.sync(root, currentZone) },
                onError = { phase, err -> throw AssertionError("unexpected $phase error", err) },
            )

        assertTrue(updater.runDnsSync())
        assertTrue(updater.runTimezoneSync())
        assertFalse(updater.runDnsSync())
        assertFalse(updater.runTimezoneSync())

        currentDns = listOf("192.0.2.53")
        currentZone = "America/New_York"
        assertTrue(updater.runDnsSync())
        assertTrue(updater.runTimezoneSync())
        assertTrue(File(root, "etc/resolv.conf").readText().contains("nameserver 192.0.2.53"))
        assertEquals("NY-tz", File(root, "etc/localtime").readText())
    }
}
