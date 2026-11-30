package app.ptgallery.common.backup

import app.ptgallery.common.model.WaitReason

data class DeviceConditions(
    val charging: Boolean,
    val batteryPercent: Int,
    val powerSaveMode: Boolean,
    /** True when the platform reports THERMAL_STATUS_SEVERE or worse. */
    val thermallyThrottled: Boolean,
)

data class ConditionSettings(
    val onlyWhileCharging: Boolean = false,
    val minimumBatteryPercent: Int = 15,
    val pauseInBatterySaver: Boolean = true,
    val pauseWhenHot: Boolean = true,
)

object ConditionEvaluator {
    /** Returns why work must wait, or null when it may run. */
    fun blockingReason(device: DeviceConditions, settings: ConditionSettings): WaitReason? = when {
        settings.pauseWhenHot && device.thermallyThrottled -> WaitReason.DEVICE_HOT
        settings.onlyWhileCharging && !device.charging -> WaitReason.NOT_CHARGING
        !device.charging && device.batteryPercent < settings.minimumBatteryPercent -> WaitReason.BATTERY_LOW
        settings.pauseInBatterySaver && device.powerSaveMode -> WaitReason.BATTERY_SAVER
        else -> null
    }
}
