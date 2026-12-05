package com.phoshdroid.app.launch

/** Keep downloads and file mutations out of a root being copied or reset. */
class GuestRootAccessGate {
    @Volatile var mutating = false
        private set
    private var writers = 0

    @Synchronized fun beginMutation() {
        check(!mutating) { "A desktop update is already running" }
        check(writers == 0) { "Finish or cancel model file operations before updating or resetting" }
        mutating = true
    }

    @Synchronized fun endMutation() { mutating = false }

    fun <T> withWriter(action: () -> T): T {
        synchronized(this) {
            check(!mutating) { "The desktop is being updated or reset" }
            writers++
        }
        try {
            return action()
        } finally {
            synchronized(this) { writers-- }
        }
    }
}
