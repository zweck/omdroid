package com.phoshdroid.app.debug

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView
import com.phoshdroid.app.BuildConfig
import com.phoshdroid.app.launch.GuestPackageTransaction
import com.phoshdroid.app.launch.GuestRuntimeCompatibility
import com.phoshdroid.app.launch.GuestUpdateBundle
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Properties

/** Retry only the retained disposable copy; never publish it or bypass a boot gate. */
class GuestFailedTransactionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = TextView(this).apply { text = "Validating the disposable migration copy." }
        setContentView(view)
        check(BuildConfig.DEBUG && BuildConfig.GUEST_DISTRO == "omarchy-catchup-upgrade")
        val output = File(filesDir, "failed-transaction-probe-23")
        check(output.mkdir()) { "Use a fresh diagnostic output" }
        Thread {
            val result = runCatching {
                val parent = File(filesDir, "usr/var/lib/proot-distro/installed-rootfs")
                val state = Properties().apply {
                    File(parent, ".omarchy-catchup-upgrade-runtime.properties").inputStream().use { load(it) }
                }
                check(state.getProperty("phase") == "failed")
                check(state.getProperty("previous") == "omarchy-catchup-upgrade")
                val name = state.getProperty("candidate")
                check(name.matches(Regex("omarchy-catchup-upgrade-runtime-[0-9a-f]{12}-[0-9a-f]{8}")))
                val root = File(parent, name)
                val source = File(parent, "omarchy-catchup-upgrade")
                check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
                check(File(root, "var/lib/omdroid/update-stage.json").isFile)
                check(File(source, ".omdroid-launcher-fixture").readText().trim() ==
                    "reference-rootfs-sha256=8858891664812b479625aef453393971a0a74d577bf33f90bac59a7c5f0fb639")
                val manifest = assets.open(GuestUpdateBundle.MANIFEST_ASSET).use(GuestUpdateBundle.Manifest::read)
                check(manifest.cohort == state.getProperty("cohort"))
                val requirement = assets.open(GuestRuntimeCompatibility.MANIFEST_ASSET).use(GuestRuntimeCompatibility.Requirement::read)
                val inputs = GuestUpdateBundle(File(output, "inputs")).prepare(manifest) {
                    assets.open(GuestUpdateBundle.PAYLOAD_ASSET)
                }
                val log = GuestPackageTransaction(File(applicationInfo.nativeLibraryDir),
                    File(output, "transactions"), File(filesDir, ".gu")).run(source, root, inputs, manifest)
                GuestRuntimeCompatibility.checkTarget(root, requirement)
                File(output, "result.txt").writeText("Validated unpublished copy: $root\nTransaction log: $log\n")
            }
            result.exceptionOrNull()?.let { File(output, "error.txt").writeText(it.stackTraceToString()) }
            File(output, "status.txt").writeText(if (result.isSuccess) "0\n" else "1\n")
            runOnUiThread { view.text = if (result.isSuccess) "Disposable transaction validated." else "Disposable transaction failed; diagnostics saved." }
        }.start()
    }
}
