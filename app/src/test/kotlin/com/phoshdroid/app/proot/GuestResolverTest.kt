package com.phoshdroid.app.proot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GuestResolverTest {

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
}
