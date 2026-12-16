package com.phoshdroid.app.settings

/** Camera flash capability summary used to pick the device's torch without Android framework state. */
data class TorchCameraInfo(
    val id: String,
    val backFacing: Boolean,
    val hasFlash: Boolean,
)

/**
 * Tracks the observed state of Android's rear flash LED (torch).
 *
 * Unknown state stays null rather than being guessed as false (launch contract section 13).
 * Only callbacks for the selected camera ID affect the published readings.
 */
class AndroidTorchState {
    var cameraId: String? = null
        private set

    var available: Boolean? = null
        private set

    var enabled: Boolean? = null
        private set

    /** Selects the preferred torch camera: first back-facing camera with flash, else any with flash. */
    fun configure(cameras: List<TorchCameraInfo>): String? {
        val chosen = pickCameraId(cameras)
        cameraId = chosen
        if (chosen == null) {
            available = false
            enabled = null
        } else {
            available = null
            enabled = null
        }
        return chosen
    }

    /** Records a platform torch state change; returns true when published fields changed. */
    fun onTorchModeChanged(
        id: String,
        on: Boolean,
    ): Boolean {
        if (cameraId == null || id != cameraId) return false
        if (available == true && enabled == on) return false
        available = true
        enabled = on
        return true
    }

    /** Records temporary unavailability (for example, while another app owns the camera). */
    fun onTorchModeUnavailable(id: String): Boolean {
        if (cameraId == null || id != cameraId) return false
        if (available == false && enabled == null) return false
        available = false
        enabled = null
        return true
    }

    fun clear() {
        cameraId = null
        available = null
        enabled = null
    }

    companion object {
        fun pickCameraId(cameras: List<TorchCameraInfo>): String? =
            cameras.firstOrNull { it.hasFlash && it.backFacing }?.id
                ?: cameras.firstOrNull { it.hasFlash }?.id
    }
}
