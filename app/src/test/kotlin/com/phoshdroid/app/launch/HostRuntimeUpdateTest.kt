package com.phoshdroid.app.launch

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class HostRuntimeUpdateTest {
    @TempDir lateinit var directory: File
    private val payload = "verified host archive".toByteArray()
    private fun manifest(bytes: ByteArray = payload) = HostRuntimeUpdate.Manifest(
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, bytes.size.toLong(), 128,
    )
    private fun extracted(target: File): Boolean {
        for (name in listOf("bin/pulseaudio", "lib/pulseaudio/modules/module-aaudio-sink.so")) {
            File(target, name).apply { parentFile!!.mkdirs(); writeText("audio") }
        }
        return true
    }

    @Test fun `update leaves old prefix and guest data untouched and skips an installed payload`() {
        val guest = File(directory, "usr/var/lib/proot-distro/installed-rootfs/omarchy/home/omarchy/user.txt")
        guest.parentFile!!.mkdirs()
        guest.writeText("keep user data")
        val update = HostRuntimeUpdate(File(directory, "host-runtime"))
        val result = update.prepare(manifest(), { payload.inputStream() }) { _, target -> extracted(target) }
        assertEquals("keep user data", guest.readText())
        assertEquals(result, update.installed(manifest()))
        assertEquals(result, update.prepare(manifest(), { error("must not read asset again") }) { _, _ -> error("must not extract again") })
    }

    @Test fun `bad checksum cannot publish a runtime or invoke the extractor`() {
        val parent = File(directory, "host-runtime")
        assertThrows(IllegalStateException::class.java) {
            HostRuntimeUpdate(parent).prepare(manifest(), { ByteArray(payload.size).inputStream() }) { _, _ -> error("must not extract") }
        }
        assertTrue(parent.listFiles()!!.isEmpty())
    }

    @Test fun `interrupted extraction keeps the previous version and retries cleanly`() {
        val parent = File(directory, "host-runtime")
        val update = HostRuntimeUpdate(parent)
        val previous = update.prepare(manifest(), { payload.inputStream() }) { _, target -> extracted(target) }
        val next = "next host archive".toByteArray()
        assertThrows(IllegalStateException::class.java) {
            update.prepare(manifest(next), { next.inputStream() }) { _, target ->
                File(target, "partial").writeText("interrupted")
                error("interrupted")
            }
        }
        assertEquals(previous, update.installed(manifest()))
        assertEquals(listOf(previous), parent.listFiles()!!.toList())
        val current = update.prepare(manifest(next), { next.inputStream() }) { _, target -> extracted(target) }
        assertEquals(current, update.installed(manifest(next)))
        assertTrue(previous.isDirectory)
    }

    @Test fun `cleanup unlinks a leftover staging symlink without traversing it`() {
        val parent = File(directory, "host-runtime").apply { mkdir() }
        val outside = File(directory, "preserved").apply { mkdir() }
        File(outside, "user.txt").writeText("keep")
        Files.createSymbolicLink(File(parent, ".stage-${manifest().sha256}").toPath(), outside.toPath())
        HostRuntimeUpdate(parent).prepare(manifest(), { payload.inputStream() }) { _, target -> extracted(target) }
        assertEquals("keep", File(outside, "user.txt").readText())
    }

    @Test fun `a symlink parent or existing unverified runtime is rejected`() {
        val outside = File(directory, "preserved").apply { mkdir() }
        val parent = File(directory, "host-runtime")
        Files.createSymbolicLink(parent.toPath(), outside.toPath())
        assertThrows(IllegalStateException::class.java) {
            HostRuntimeUpdate(parent).prepare(manifest(), { payload.inputStream() }) { _, target -> extracted(target) }
        }
        Files.delete(parent.toPath())
        val live = File(parent, manifest().sha256).apply { mkdirs() }
        File(live, "existing.txt").writeText("keep")
        assertThrows(IllegalStateException::class.java) {
            HostRuntimeUpdate(parent).prepare(manifest(), { payload.inputStream() }) { _, target -> extracted(target) }
        }
        assertEquals("keep", File(live, "existing.txt").readText())
    }
}
