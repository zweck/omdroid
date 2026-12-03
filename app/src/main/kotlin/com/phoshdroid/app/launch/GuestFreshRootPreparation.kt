package com.phoshdroid.app.launch

import java.io.File

/** Serialize first extraction across launchers and model downloads, excluding other root users. */
class GuestFreshRootPreparation(private val gate: GuestRootAccessGate) {
    fun prepare(
        root: File,
        isAvailable: () -> Boolean,
        canInitialize: () -> Boolean,
        extract: (File) -> Unit,
    ) {
        if (isAvailable() && !gate.mutating) return
        gate.beginMutation()
        try {
            check(canInitialize()) { "The runtime needs an update before model files can change" }
            if (isAvailable()) return
            // Existing installations belong to the explicit migration flow. A
            // partial first extraction has no marker and can be safely retried.
            check(!File(root, ".extraction_complete").exists()) {
                "The runtime needs an update before model files can change"
            }
            extract(root)
            check(isAvailable()) { "The extracted runtime did not pass validation" }
        } finally {
            gate.endMutation()
        }
    }
}
