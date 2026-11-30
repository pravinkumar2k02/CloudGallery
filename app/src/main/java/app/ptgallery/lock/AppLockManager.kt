package app.ptgallery.lock

import app.ptgallery.common.security.LockPolicy
import app.ptgallery.data.settings.SettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class LockState {
    /** Settings not read yet: show nothing. */
    UNKNOWN,
    LOCKED,
    UNLOCKED,
}

/** Session lock for the UI. It guards access to the app, not the encryption itself. */
class AppLockManager(
    private val settings: SettingsStore,
    private val elapsedRealtime: () -> Long,
) {
    private val mutableState = MutableStateFlow(LockState.UNKNOWN)
    val state: StateFlow<LockState> = mutableState.asStateFlow()

    private var leftAtMs: Long? = null
    private var openedSystemScreen = false

    /** The system credential screen stops the activity; that must not lock it again. */
    @Volatile var authenticating = false

    /** Call before launching a picker, share sheet, permission or confirmation screen. */
    fun expectSystemScreen() {
        openedSystemScreen = true
    }

    fun onStop(changingConfigurations: Boolean) {
        if (changingConfigurations || authenticating) return
        if (mutableState.value == LockState.UNLOCKED) leftAtMs = elapsedRealtime()
    }

    suspend fun onStart() {
        val current = settings.current()
        when {
            mutableState.value == LockState.UNKNOWN ->
                mutableState.value = if (current.appLockEnabled) LockState.LOCKED else LockState.UNLOCKED

            LockPolicy.shouldLockOnReturn(
                current.appLockEnabled, current.lockTimeout, leftAtMs, elapsedRealtime(), openedSystemScreen,
            ) -> mutableState.value = LockState.LOCKED
        }
        leftAtMs = null
        openedSystemScreen = false
    }

    fun unlock() {
        mutableState.value = LockState.UNLOCKED
        leftAtMs = null
    }

    fun lockNow() {
        mutableState.value = LockState.LOCKED
    }
}
