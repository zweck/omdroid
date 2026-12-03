package com.phoshdroid.app.debug

import com.phoshdroid.app.extraction.GuestImage
import com.phoshdroid.app.extraction.GuestImageInstaller
import com.phoshdroid.app.launch.GuestPackageTransaction
import com.phoshdroid.app.launch.GuestRootUpdate
import com.phoshdroid.app.launch.GuestRuntimeCompatibility
import com.phoshdroid.app.launch.GuestUpdateBundle
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Actual Android transaction fixture; never selects or writes the user's original guest. */
object GuestMigrationProbe {
    @JvmStatic fun main(args: Array<String>) {
        try {
            require(args.size == 5) { "Expected isolated fixture parent, APK, native library directory, old image and checksum" }
            val parent = File(args[0])
            check(parent.name.startsWith("omdroid-migration-probe-") && !parent.exists() && parent.mkdir()) { "Use a new named isolated migration fixture" }
            val source = File(parent, "fixture")
            val image = File(args[3])
            val digest = MessageDigest.getInstance("SHA-256")
            image.inputStream().use { stream ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == args[4]) { "Old fixture image checksum mismatch" }
            check(GuestImageInstaller.installFresh(source, GuestImage(image.name, 1), { image.inputStream() })) { "Old-image extraction failed" }
            File(parent, "fixture-source.txt").writeText("reference-installed.apk:assets/rootfs.bin\nsha256=${args[4]}\n")
            // An extracted image has not had ProotService's normal DNS setup.
            // Reproduce that preparation in this fixture before downloading packages.
            File(source, "etc/resolv.conf").writeText("# Fixture: same resolvers as ProotService.\n" +
                "nameserver 1.1.1.1\nnameserver 1.0.0.1\nnameserver 8.8.8.8\nnameserver 8.8.4.4\n")
            val autostart = File(source, "home/omarchy/.config/autostart/migration-preserve.desktop")
            autostart.parentFile!!.mkdirs()
            autostart.writeText("[Desktop Entry]\nExec=/home/omarchy/My App/start\n")
            val document = File(source, "home/omarchy/Documents/migration-preserve.txt")
            document.parentFile!!.mkdirs()
            document.writeText("user document\n")
            println("OLD_IMAGE_EXTRACTED ${source.absolutePath}")
            ZipFile(args[1]).use { apk ->
                fun open(name: String) = apk.getInputStream(checkNotNull(apk.getEntry("assets/$name")))
                val manifest = open(GuestUpdateBundle.MANIFEST_ASSET).use(GuestUpdateBundle.Manifest::read)
                val requirement = open(GuestRuntimeCompatibility.MANIFEST_ASSET).use(GuestRuntimeCompatibility.Requirement::read)
                val inputs = GuestUpdateBundle(File(parent, "verified-inputs")).prepare(manifest) {
                    open(GuestUpdateBundle.PAYLOAD_ASSET)
                }
                val update = GuestRootUpdate(parent, "fixture")
                val candidate = update.prepare(manifest.cohort) { clone ->
                    check(update.activeRoot() == source)
                    val log = GuestPackageTransaction(File(args[2]), File(parent, "transactions"), File(parent.parentFile, ".gu"))
                        .run(source, clone, inputs, manifest)
                    GuestRuntimeCompatibility.checkTarget(clone, requirement)
                    println("TRANSACTION_VALIDATED $log")
                }
                check(update.activeRoot() == candidate)
                check(File(candidate, "home/omarchy/.config/autostart/migration-preserve.desktop").readText() == autostart.readText())
                check(File(candidate, "home/omarchy/Documents/migration-preserve.txt").readText() == document.readText())
                // No desktop was launched: exercising recovery must select the original.
                update.recover()
                check(update.activeRoot() == source)
                println("PASS Android signed migration and unpublished-root recovery")
                println("Candidate retained: ${candidate.absolutePath}")
            }
        } catch (error: Throwable) {
            error.printStackTrace(System.err)
            kotlin.system.exitProcess(1)
        }
    }
}
