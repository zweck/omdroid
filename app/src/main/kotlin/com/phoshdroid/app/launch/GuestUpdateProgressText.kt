package com.phoshdroid.app.launch

import android.content.Context
import com.phoshdroid.app.R

fun Context.guestUpdateProgressText(): String {
    val progress = GuestRuntimeAccess.progress
    val snapshot = progress.snapshot ?: return getString(R.string.updating_desktop)
    val label = when (snapshot.stage) {
        GuestUpdateProgress.Stage.PREPARING -> R.string.guest_update_preparing
        GuestUpdateProgress.Stage.CHECKING_STORAGE -> R.string.guest_update_checking_storage
        GuestUpdateProgress.Stage.COPYING -> R.string.guest_update_copying
        GuestUpdateProgress.Stage.CHECKING_PACKAGES -> R.string.guest_update_checking_packages
        GuestUpdateProgress.Stage.DOWNLOADING -> R.string.guest_update_downloading
        GuestUpdateProgress.Stage.INSTALLING -> R.string.guest_update_installing
        GuestUpdateProgress.Stage.VERIFYING -> R.string.guest_update_verifying
        GuestUpdateProgress.Stage.SETTINGS -> R.string.guest_update_settings
        GuestUpdateProgress.Stage.DESKTOP_FILES -> R.string.guest_update_desktop_files
        GuestUpdateProgress.Stage.FINISHING -> R.string.guest_update_finishing
    }
    return getString(R.string.guest_update_stage_elapsed, getString(label), progress.elapsed(snapshot))
}
