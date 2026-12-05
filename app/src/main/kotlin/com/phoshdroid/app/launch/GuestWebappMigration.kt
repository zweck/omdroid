package com.phoshdroid.app.launch

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.util.Properties

/** The reviewed HEY/Zoom metadata migration, run only inside the validated clone. */
object GuestWebappMigration {
    fun applyToClone(source: File, clone: File): Map<String, String> {
        require(source.canonicalFile != clone.canonicalFile && source.parentFile!!.canonicalFile == clone.parentFile!!.canonicalFile)
        require(!Files.isSymbolicLink(clone.toPath()))
        check(ordinaryPath(clone, File(clone, "var/lib/omdroid/update-stage.json"))) { "Missing clone stage marker" }
        val outcomes = linkedMapOf<String, String>()
        for ((name, handler, windowClass) in listOf(
            Triple("HEY", "omarchy-webapp-handler-hey", "chrome-app.hey.com__-Default"),
            Triple("Zoom", "omarchy-webapp-handler-zoom", "chrome-app.zoom.us__wc_home-Default"),
        )) {
            val file = File(clone, "home/omarchy/.local/share/applications/$name.desktop")
            if (!ordinaryPath(clone, file)) { outcomes[name] = "absent-or-linked; preserved"; continue }
            if (file.length() > 128 * 1024) { outcomes[name] = "oversized; preserved"; continue }
            val before = file.readText()
            val after = addClass(before, handler, windowClass)
            if (before == after) { outcomes[name] = "custom-or-already-current; preserved"; continue }
            val temporary = Files.createTempFile(file.parentFile!!.toPath(), ".omdroid-webapp-", ".tmp")
            try {
                FileOutputStream(temporary.toFile()).use { it.write(after.toByteArray()); it.fd.sync() }
                Files.setPosixFilePermissions(temporary, Files.getPosixFilePermissions(file.toPath(), NOFOLLOW_LINKS))
                Files.move(temporary, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                FileChannel.open(file.parentFile!!.toPath(), READ).use { it.force(true) }
            } finally { Files.deleteIfExists(temporary) }
            outcomes[name] = "updated"
        }
        val receipt = File(clone, "var/lib/omdroid/webapp-migration.properties")
        check(!Files.isSymbolicLink(receipt.toPath()))
        FileOutputStream(receipt).use { output ->
            Properties().apply { putAll(outcomes); setProperty("migration", "1795961905") }
                .store(output, "Applied before guest root publication")
            output.fd.sync()
        }
        return outcomes
    }

    /** Linked launcher files/directories belong to the user; never follow them from the host. */
    private fun ordinaryPath(root: File, file: File): Boolean {
        val base = root.toPath().toAbsolutePath().normalize()
        val path = file.toPath().toAbsolutePath().normalize()
        require(path.startsWith(base))
        var current = base
        for (part in base.relativize(path)) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) return false
        }
        return Files.isRegularFile(path, NOFOLLOW_LINKS)
    }

    internal fun addClass(text: String, handler: String, windowClass: String): String {
        // Scope keys to Desktop Entry: a Desktop Action's Exec is unrelated.
        val header = Regex("(?m)^\\[Desktop Entry]\\r?$").find(text) ?: return text
        val bodyStart = text.indexOf('\n', header.range.last + 1).let { if (it < 0) text.length else it + 1 }
        val nextSection = Regex("(?m)^\\[").find(text, bodyStart)?.range?.first ?: text.length
        val body = text.substring(bodyStart, nextSection)
        if (Regex("(?m)^StartupWMClass=").containsMatchIn(body)) return text
        val commands = Regex("(?m)^Exec=([^\\r\\n]*)").findAll(body).toList()
        if (commands.size != 1 || !Regex(Regex.escape(handler) + "(?:[ \\t].*)?").matches(commands.single().groupValues[1])) return text
        val newline = if (text.contains("\r\n")) "\r\n" else "\n"
        val prefix = text.substring(0, nextSection)
        return prefix + (if (prefix.endsWith('\n')) "" else newline) + "StartupWMClass=$windowClass" + newline + text.substring(nextSection)
    }
}
