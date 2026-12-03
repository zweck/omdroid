package com.phoshdroid.app.debug

import com.phoshdroid.app.BuildConfig
import com.phoshdroid.app.extraction.GuestImage
import com.phoshdroid.app.extraction.GuestImageInstaller
import java.io.File
import java.security.MessageDigest

/** Create only the dedicated old-image fixture used by the real launcher test. */
object GuestLauncherFixture {
    @JvmStatic fun main(args: Array<String>) {
        try {
            check(BuildConfig.DEBUG && BuildConfig.GUEST_DISTRO == "omarchy-catchup-upgrade")
            require(args.size == 3)
            val parent = File(args[0])
            check(parent.absolutePath == "/data/user/0/com.phoshdroid.app/files/usr/var/lib/proot-distro/installed-rootfs")
            check(parent.isDirectory)
            val root = File(parent, BuildConfig.GUEST_DISTRO)
            check(!java.nio.file.Files.exists(root.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "Use a fresh test guest" }
            val image = File(args[1])
            val digest = MessageDigest.getInstance("SHA-256")
            image.inputStream().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            check(sha == args[2]) { "Old-image checksum mismatch" }
            check(GuestImageInstaller.installFresh(root, GuestImage(image.name, 1), { image.inputStream() }))
            File(root, "home/omarchy/Documents/migration-preserve.txt").apply {
                parentFile!!.mkdirs(); writeText("launcher migration user document\n")
            }
            File(root, "home/omarchy/.config/autostart/migration-preserve.desktop").apply {
                parentFile!!.mkdirs(); writeText("[Desktop Entry]\nExec=/home/omarchy/My App/start\n")
            }
            File(root, ".omdroid-launcher-fixture").writeText("reference-rootfs-sha256=$sha\n")
            println("PASS prepared dedicated old-image launcher fixture: $root")
        } catch (error: Throwable) {
            error.printStackTrace(System.err)
            kotlin.system.exitProcess(1)
        }
    }
}
