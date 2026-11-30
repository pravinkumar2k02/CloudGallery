package app.ptgallery.common.security

enum class LockTimeout(val graceMs: Long) {
    /** Locks whenever the screen is left, including system pickers and share sheets. */
    IMMEDIATELY(0),

    /** Locks when the app goes to the background, but not for system screens the app opened itself. */
    ON_BACKGROUND(0),
    AFTER_1_MINUTE(60_000),
    AFTER_5_MINUTES(5 * 60_000L),
    AFTER_15_MINUTES(15 * 60_000L),
}

/** Times are monotonic (elapsed real time), so changing the wall clock cannot bypass the lock. */
object LockPolicy {
    /** How long an app-launched system screen may keep the session alive. */
    const val EXTERNAL_SCREEN_ALLOWANCE_MS = 3 * 60_000L

    fun shouldLockOnReturn(
        enabled: Boolean,
        timeout: LockTimeout,
        leftAtMs: Long?,
        nowMs: Long,
        openedSystemScreen: Boolean,
    ): Boolean {
        if (!enabled || leftAtMs == null) return false
        val away = nowMs - leftAtMs
        if (away < 0) return true // reboot or clock anomaly: fail closed
        return when (timeout) {
            LockTimeout.IMMEDIATELY -> true
            LockTimeout.ON_BACKGROUND -> !openedSystemScreen || away > EXTERNAL_SCREEN_ALLOWANCE_MS
            else -> away >= timeout.graceMs
        }
    }
}
