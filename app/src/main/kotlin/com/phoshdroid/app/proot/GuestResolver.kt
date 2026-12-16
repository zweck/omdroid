package com.phoshdroid.app.proot

import android.net.ConnectivityManager
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions

/**
 * The resolver configuration the host writes into the guest before every launch.
 *
 * Android's resolv.conf is not readable from the guest and there is no NetworkManager
 * inside proot, so this file is the guest's only resolver configuration
 * (docs/omarchy/guest-dns.md). Two properties matter on a phone:
 *
 * - **The network's own resolvers come first.** Android's default network carries the
 *   DNS servers the system itself uses, which under an active VPN are the VPN's servers.
 *   A VPN can blackhole public resolvers, so a list of public servers alone fails with
 *   the VPN up. Public fallbacks only top the list up.
 * - **IPv4 only, three servers, one second each.** The guest has no IPv6 route, so a v6
 *   nameserver could only ever time out, and an AAAA answer is unusable. glibc tries the
 *   servers in order, so a dead one costs one second per attempt instead of the default
 *   five, and the fourth server is never worth its cost.
 */
object GuestResolver {

    /** The most servers glibc should try; each dead one costs [TIMEOUT_SECONDS]. */
    const val MAX_SERVERS = 3

    /** glibc's `options timeout`: seconds to wait for one server before the next. */
    const val TIMEOUT_SECONDS = 1

    /**
     * Public resolvers used only to fill the list up to [MAX_SERVERS]. Both answered from
     * the guest on the test tablet; 1.1.1.1 is deliberately absent because a VPN may
     * intercept it (docs/omarchy/guest-dns.md).
     */
    val fallbackNameservers = listOf("8.8.8.8", "9.9.9.9")

    /**
     * The guest's `/etc/resolv.conf`. [systemDns] is the host network's own server list,
     * highest priority first; anything that is not an IPv4 literal is ignored.
     */
    fun resolvConf(systemDns: List<String>): String {
        val servers = mutableListOf<String>()
        for (candidate in systemDns + fallbackNameservers) {
            val address = candidate.trim()
            if (!isIpv4Literal(address) || address in servers) continue
            servers.add(address)
            if (servers.size == MAX_SERVERS) break
        }
        return buildString {
            appendLine("# Managed by ProotService; overwritten on every launch.")
            // No apostrophes: start.sh has the same rule, and this text is quoted there.
            appendLine("# The network's own IPv4 resolvers first, then public fallbacks.")
            for (server in servers) appendLine("nameserver $server")
            appendLine("options timeout:$TIMEOUT_SECONDS attempts:3")
            appendLine("options edns0")
        }
    }

    /**
     * The DNS servers of Android's default network, in priority order. Under an active
     * VPN this is the VPN's list, which is exactly what the guest should ask first.
     */
    fun systemDns(connectivity: ConnectivityManager?): List<String> {
        val network = connectivity?.activeNetwork ?: return emptyList()
        val properties = runCatching { connectivity.getLinkProperties(network) }.getOrNull()
            ?: return emptyList()
        return properties.dnsServers.mapNotNull { (it as? Inet4Address)?.hostAddress }
    }

    /**
     * Atomically updates `<guestRoot>/etc/resolv.conf` when the resolved server list changed.
     *
     * Refuses to follow a symlink at `etc` or write outside [guestRoot], and replaces an existing
     * symlink at `etc/resolv.conf` without touching its target. Returns true only when new bytes
     * were written so duplicate network callbacks cause zero disk churn.
     */
    fun syncFile(guestRoot: File, systemDns: List<String>): Boolean {
        val root = guestRoot.canonicalFile.toPath()
        val etc = File(guestRoot, "etc")
        val etcPath = etc.toPath()
        if (Files.isSymbolicLink(etcPath)) return false
        if (!etc.isDirectory && !etc.mkdirs()) return false
        val etcCanonical = etc.canonicalFile.toPath()
        if (!etcCanonical.startsWith(root)) return false

        val resolv = etcCanonical.resolve("resolv.conf")
        if (Files.isDirectory(resolv, NOFOLLOW_LINKS)) return false

        val content = resolvConf(systemDns)
        val expected = content.toByteArray(Charsets.UTF_8)
        if (Files.isRegularFile(resolv, NOFOLLOW_LINKS)) {
            val current = runCatching { Files.readAllBytes(resolv) }.getOrNull()
            if (current != null && current.contentEquals(expected)) return false
        }

        val temp = Files.createTempFile(etcCanonical, ".resolv.conf-", ".new")
        try {
            FileOutputStream(temp.toFile()).use { out ->
                out.write(expected)
                out.fd.sync()
            }
            try {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-r--r--"))
            } catch (_: UnsupportedOperationException) {
                temp.toFile().setReadable(true, false)
            }
            try {
                Files.move(temp, resolv, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, resolv, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        return true
    }

    /** A dotted-quad IPv4 literal. [java.net.InetAddress] would also resolve names. */
    fun isIpv4Literal(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } &&
                part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }
}
