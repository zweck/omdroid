package com.phoshdroid.app.debug

import com.phoshdroid.app.launch.GuestRootUpdate
import java.io.File
import java.nio.file.Files

/** Run with app_process under run-as to check the actual Android filesystem. */
object GuestRootProbe {
    @JvmStatic fun main(args: Array<String>) {
        try {
            runProbe(args)
        } catch (error: Throwable) {
            error.printStackTrace(System.err)
            // app_process crash reporting may itself fail under run-as. Return
            // a useful status directly rather than relying on RuntimeInit.
            kotlin.system.exitProcess(1)
        }
    }

    private fun runProbe(args: Array<String>) {
        require(args.size == 1)
        val directory = File(args.single())
        check(!directory.exists() && directory.mkdir()) { "Use a new diagnostic directory" }
        val original = File(directory, "omarchy").apply { mkdir() }
        val home = File(original, "home/omarchy").apply { mkdirs() }
        val links = File(original, ".l2s").apply { mkdir() }
        val data = File(links, ".l2s.probe.0001").apply { writeText("old user data") }
        val count = File(links, ".l2s.probe.0002")
        Files.createSymbolicLink(count.toPath(), data.toPath())
        Files.createSymbolicLink(File(home, "first").toPath(), count.toPath())
        val androidAlias = count.absolutePath.replace("/data/user/0/", "/data/data/")
        Files.createSymbolicLink(File(home, "second").toPath(), File(androidAlias).toPath())
        File(home, "autostart.lua").writeText("my application")
        val update = GuestRootUpdate(directory, "omarchy")
        val staged = update.prepare("a".repeat(64)) { candidate ->
            check(update.activeRoot() == original)
            File(candidate, "home/omarchy/first").writeText("new user data")
        }
        check(File(staged, "home/omarchy/second").readText() == "new user data")
        check(data.readText() == "old user data")
        check(File(staged, "home/omarchy/autostart.lua").readText() == "my application")
        check(update.activeRoot() == staged)
        GuestRootUpdate(directory, "omarchy").recover()
        check(update.activeRoot() == original)
        val next = update.prepare("b".repeat(64)) { }
        update.confirmBoot()
        val restarted = GuestRootUpdate(directory, "omarchy")
        restarted.recover()
        check(restarted.activeRoot() == next)
        println("PASS Android copy, directory fsync, link isolation, path aliases, rollback and confirmation")
        println("Diagnostic files retained at ${directory.absolutePath}")
    }
}
