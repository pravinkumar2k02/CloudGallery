package app.ptgallery.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.ptgallery.AppCoordinator
import app.ptgallery.common.gallery.VideoAspect
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.data.db.DatabaseFactory
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.di.Clock
import app.ptgallery.lock.AppLockManager
import app.ptgallery.lock.AuthRequest
import app.ptgallery.lock.AuthResult
import app.ptgallery.lock.BiometricAuthenticator
import app.ptgallery.lock.LockState
import dagger.Lazy
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RootUiState(
    val settings: AppSettings? = null,
    val lock: LockState = LockState.UNKNOWN,
    val fakeTelegram: Boolean = false,
    val lockMessage: String? = null,
    /** Monotonic time until which restore screens stay authorized; 0 = not authorized. */
    val restoreAuthorizedUntil: Long = 0,
    val showIndexResetNotice: Boolean = false,
)

@HiltViewModel
class RootViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settings: SettingsStore,
    private val lock: AppLockManager,
    private val authenticator: BiometricAuthenticator,
    private val clock: Clock,
    private val coordinator: Lazy<AppCoordinator>,
    private val gateway: Lazy<TelegramGateway>,
) : ViewModel() {

    private data class Local(
        val fake: Boolean = false,
        val lockMessage: String? = null,
        val restoreAuthorizedUntil: Long = 0,
        val resetNotice: Boolean = false,
    )

    private val local = MutableStateFlow(Local())

    val state: StateFlow<RootUiState> = combine(settings.settings, lock.state, local) { current, locked, ui ->
        RootUiState(
            settings = current, lock = locked, fakeTelegram = ui.fake, lockMessage = ui.lockMessage,
            restoreAuthorizedUntil = if (locked == LockState.UNLOCKED) ui.restoreAuthorizedUntil else 0,
            showIndexResetNotice = ui.resetNotice,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, RootUiState())

    init {
        viewModelScope.launch {
            val fake = withContext(Dispatchers.IO) { gateway.get().isFake }
            local.update { it.copy(fake = fake) }
        }
        viewModelScope.launch {
            lock.state.collect { value ->
                // Locking also ends any restore authorization.
                if (value == LockState.LOCKED) local.update { it.copy(restoreAuthorizedUntil = 0) }
            }
        }
    }

    fun expectSystemScreen() = lock.expectSystemScreen()

    fun setVideoAspect(aspect: VideoAspect) {
        viewModelScope.launch { settings.update { it.copy(videoAspect = aspect) } }
    }

    private fun prompt(title: String, proof: Boolean, onSuccess: () -> Unit) {
        if (lock.authenticating) return
        viewModelScope.launch {
            lock.authenticating = true
            try {
                val allowCredential = settings.current().allowDeviceCredential
                when (authenticator.authenticate(AuthRequest(title, "Cloud Gallery", allowCredential, proof))) {
                    AuthResult.SUCCESS -> {
                        local.update { it.copy(lockMessage = null) }
                        onSuccess()
                    }

                    AuthResult.UNAVAILABLE -> local.update {
                        it.copy(lockMessage = "Set up a screen lock or biometric in Android settings to unlock.")
                    }

                    AuthResult.KEY_INVALIDATED -> local.update {
                        it.copy(
                            lockMessage = "Biometric enrollment changed. Open Settings, Security and turn restore " +
                                "authentication off and on again.",
                        )
                    }

                    AuthResult.CANCELLED -> Unit
                    AuthResult.FAILED -> local.update { it.copy(lockMessage = "Authentication failed. Try again.") }
                }
            } finally {
                lock.authenticating = false
            }
        }
    }

    fun unlock() = prompt("Unlock", proof = false) { lock.unlock() }

    fun authorizeRestore() = prompt("Authorize restore", proof = true) {
        local.update { it.copy(restoreAuthorizedUntil = clock.elapsed() + RESTORE_SESSION_MS) }
    }

    /** Checked when a protected screen is composed, so the session really expires. */
    fun isRestoreSessionValid(until: Long): Boolean = until > clock.elapsed()

    fun completeOnboarding() {
        viewModelScope.launch {
            settings.update { it.copy(onboardingComplete = true) }
            coordinator.get().refreshLibrary()
        }
    }

    fun onPermissionResult() {
        viewModelScope.launch { coordinator.get().refreshLibrary() }
    }

    fun checkIndexReset() {
        if (DatabaseFactory.consumeResetNotice(context)) local.update { it.copy(resetNotice = true) }
    }

    fun dismissResetNotice() = local.update { it.copy(resetNotice = false) }

    private companion object {
        const val RESTORE_SESSION_MS = 5 * 60_000L
    }
}
