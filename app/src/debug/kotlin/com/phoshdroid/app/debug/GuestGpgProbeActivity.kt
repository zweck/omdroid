package com.phoshdroid.app.debug

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView
import com.phoshdroid.app.BuildConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Properties

/** Compare the app's real process context with app_process on a failed test clone. */
class GuestGpgProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = TextView(this).apply { text = "Checking the failed test copy's keyring." }
        setContentView(view)
        Thread {
            val result = runCatching { GuestGpgProbe.run(filesDir, File(applicationInfo.nativeLibraryDir), "app") }
            runOnUiThread { view.text = result.fold({ "Keyring probe finished: $it" }, { "Keyring probe failed: ${it.message}" }) }
        }.start()
    }
}

object GuestGpgProbe {
    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 2)
        println(run(File(args[0]), File(args[1]), "shell"))
    }

    fun run(files: File, native: File, label: String): Int {
        check(BuildConfig.DEBUG && BuildConfig.GUEST_DISTRO == "omarchy-catchup-upgrade")
        check(Files.isSameFile(files.toPath(), File("/data/user/0/com.phoshdroid.app/files").toPath()))
        require(label in setOf("app", "shell"))
        val parent = File(files, "usr/var/lib/proot-distro/installed-rootfs")
        val state = Properties().apply {
            File(parent, ".omarchy-catchup-upgrade-runtime.properties").inputStream().use { load(it) }
        }
        check(state.getProperty("phase") == "failed")
        check(state.getProperty("previous") == "omarchy-catchup-upgrade")
        val name = state.getProperty("candidate")
        check(name.matches(Regex("omarchy-catchup-upgrade-runtime-[0-9a-f]{12}-[0-9a-f]{8}")))
        val root = File(parent, name)
        check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
        check(File(root, "var/lib/omdroid/update-stage.json").isFile)
        val output = File(files, "gpg-context-probe-22-$label")
        check(output.mkdir()) { "Use a fresh diagnostic output" }
        File(output, "paths.txt").writeText("root=${root.absolutePath}\ncanonical=${root.canonicalPath}\nl2s=${File(root, ".l2s").canonicalPath}\n")
        File(output, "parent-status.txt").writeText(File("/proc/self/status").readText())
        val temporary = File(files, ".gu/gpg22-$label")
        check(temporary.mkdir())
        val script = """
            import os,subprocess
            p='/etc/pacman.d/gnupg/.omdroid-context-probe-22-$label'
            print('directory',os.stat(os.path.dirname(p)),flush=True)
            with open(p,'x') as stream:stream.write('probe\n')
            os.link(p,p+'.link')
            print('link count',os.stat(p).st_nlink,flush=True)
            os.unlink(p+'.link');os.unlink(p)
            subprocess.run(['gpg','--homedir','/etc/pacman.d/gnupg','--check-trustdb'],check=True)
        """.trimIndent()
        val process = ProcessBuilder(native.resolve("libproot.so").absolutePath,
            "--kill-on-exit", "--link2symlink", "-v", "3", "-0", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "${temporary.absolutePath}:/tmp",
            "/usr/bin/env", "-i", "HOME=/root", "USER=root", "LANG=C.UTF-8", "PATH=/usr/bin:/bin", "TMPDIR=/tmp",
            "/usr/bin/timeout", "30", "/usr/bin/python3", "-c", script)
        process.environment().apply {
            clear()
            put("PATH", "/system/bin")
            put("HOME", output.absolutePath)
            put("TMPDIR", temporary.absolutePath)
            put("PROOT_TMP_DIR", temporary.absolutePath)
            put("PROOT_L2S_DIR", File(root, ".l2s").canonicalPath)
            put("PROOT_LOADER", native.resolve("libproot-loader.so").absolutePath)
            put("LD_LIBRARY_PATH", native.absolutePath)
        }
        val child = process.redirectErrorStream(true).redirectOutput(File(output, "probe.log")).start()
        child.outputStream.close()
        val result = child.waitFor()
        File(output, "status.txt").writeText("$result\n")
        return result
    }
}
