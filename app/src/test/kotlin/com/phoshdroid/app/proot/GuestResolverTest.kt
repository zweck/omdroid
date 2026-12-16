package com.phoshdroid.app.proot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

class GuestResolverTest {
    @TempDir lateinit var root: File

    private fun servers(conf: String) = conf.lineSequence()
        .filter { it.startsWith("nameserver ") }
        .map { it.removePrefix("nameserver ") }
        .toList()

    @Test
    fun `writes the network resolvers first and tops the list up with fallbacks`() {
        val conf = GuestResolver.resolvConf(listOf("192.0.2.2"))

        assertEquals(listOf("192.0.2.2", "8.8.8.8", "9.9.9.9"), servers(conf))
    }

    @Test
    fun `never lists more than three servers`() {
        val conf = GuestResolver.resolvConf(listOf("192.168.0.1", "192.168.0.2", "192.168.0.3", "192.168.0.4"))

        assertEquals(listOf("192.168.0.1", "192.168.0.2", "192.168.0.3"), servers(conf))
    }

    @Test
    fun `gives up on an empty list only after the public fallbacks`() {
        val conf = GuestResolver.resolvConf(emptyList())

        assertEquals(GuestResolver.fallbackNameservers, servers(conf))
    }

    @Test
    fun `drops ipv6 and malformed entries because the guest has no ipv6 route`() {
        val conf = GuestResolver.resolvConf(
            listOf("fe80::1", "2606:4700:4700::1111", "8.8.8", "999.8.8.8", "192.168.0.1 ", "10.5.0.1"),
        )

        assertEquals(listOf("192.168.0.1", "10.5.0.1", "8.8.8.8"), servers(conf))
        assertTrue(servers(conf).none { it.contains(":") })
    }

    @Test
    fun `does not repeat a server that is also a fallback`() {
        val conf = GuestResolver.resolvConf(listOf("8.8.8.8"))

        assertEquals(listOf("8.8.8.8", "9.9.9.9"), servers(conf))
    }

    @Test
    fun `fails fast and keeps the file marked as host managed`() {
        val conf = GuestResolver.resolvConf(listOf("192.168.0.1"))

        assertTrue(conf.startsWith("# Managed by ProotService; overwritten on every launch."))
        assertTrue(conf.contains("options timeout:1 attempts:3"))
        assertTrue(conf.contains("options edns0"))
    }

    @Test
    fun `syncFile writes atomically, skips identical content, and updates across network switches`() {
        val resolv = File(root, "etc/resolv.conf")
        assertTrue(GuestResolver.syncFile(root, listOf("192.168.1.1")))
        assertEquals(listOf("192.168.1.1", "8.8.8.8", "9.9.9.9"), servers(resolv.readText()))
        assertTrue(PosixFilePermission.OTHERS_READ in Files.getPosixFilePermissions(resolv.toPath()))

        // Identical resolvers do not rewrite the file.
        assertFalse(GuestResolver.syncFile(root, listOf("192.168.1.1")))

        // Switching to a VPN resolver (TEST-NET-1) updates the file in place.
        assertTrue(GuestResolver.syncFile(root, listOf("192.0.2.53")))
        assertEquals(listOf("192.0.2.53", "8.8.8.8", "9.9.9.9"), servers(resolv.readText()))

        // Dropping offline falls back to public resolvers.
        assertTrue(GuestResolver.syncFile(root, emptyList()))
        assertEquals(GuestResolver.fallbackNameservers, servers(resolv.readText()))
        assertTrue(File(root, "etc").listFiles()?.none { it.name.endsWith(".new") } == true)
    }

    @Test
    fun `syncFile replaces a symlink at resolv conf without touching its target`() {
        File(root, "etc").mkdirs()
        val victim = File(root, "outside.txt").apply { writeText("keep") }
        val resolv = File(root, "etc/resolv.conf")
        Files.createSymbolicLink(resolv.toPath(), victim.toPath())

        assertTrue(GuestResolver.syncFile(root, listOf("192.0.2.2")))
        assertFalse(Files.isSymbolicLink(resolv.toPath()))
        assertEquals("keep", victim.readText())
        assertEquals(listOf("192.0.2.2", "8.8.8.8", "9.9.9.9"), servers(resolv.readText()))
    }

    @Test
    fun `syncFile refuses a symlink etc directory or a directory at resolv conf`() {
        val outside = File(root.parentFile, "outside-etc-${System.nanoTime()}").apply { mkdirs() }
        try {
            Files.createSymbolicLink(File(root, "etc").toPath(), outside.toPath())
            assertFalse(GuestResolver.syncFile(root, listOf("192.0.2.2")))
            assertFalse(File(outside, "resolv.conf").exists())
        } finally {
            outside.deleteRecursively()
        }

        val root2 = File(root, "root2").apply { File(this, "etc/resolv.conf").mkdirs() }
        assertFalse(GuestResolver.syncFile(root2, listOf("192.0.2.2")))
        assertTrue(File(root2, "etc/resolv.conf").isDirectory)
    }
}
