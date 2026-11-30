package app.ptgallery.ui.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramCredentials
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.data.telegram.CredentialSource
import app.ptgallery.data.telegram.CredentialStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AuthUiState(
    val auth: TelegramAuthState = TelegramAuthState.Initializing,
    val busy: Boolean = false,
    val error: AppError? = null,
    /** Counts down while Telegram requires waiting; submitting is disabled meanwhile. */
    val waitSeconds: Int = 0,
    val resendSeconds: Int = 0,
    val credentialSource: CredentialSource = CredentialSource.NONE,
    val isFake: Boolean = false,
) {
    val canSubmit: Boolean get() = !busy && waitSeconds == 0
}

/** Holds no phone number, code or password: those live only in the text fields. */
@HiltViewModel
class AuthViewModel(
    private val gateway: TelegramGateway,
    private val credentials: CredentialStore,
    private val io: CoroutineDispatcher,
) : ViewModel() {

    @Inject
    constructor(gateway: TelegramGateway, credentials: CredentialStore) : this(gateway, credentials, Dispatchers.IO)

    private val mutableState = MutableStateFlow(AuthUiState(isFake = gateway.isFake))
    val state: StateFlow<AuthUiState> = mutableState.asStateFlow()

    private var waitJob: Job? = null
    private var resendJob: Job? = null

    init {
        viewModelScope.launch {
            var previous: TelegramAuthState? = null
            gateway.authState.collect { auth ->
                mutableState.update {
                    // An error belongs to the step it happened on.
                    val sameStep = previous != null && previous!!.javaClass == auth.javaClass
                    it.copy(auth = auth, error = if (sameStep) it.error else (auth as? TelegramAuthState.Failed)?.error)
                }
                if (auth is TelegramAuthState.WaitingForCode && previous !is TelegramAuthState.WaitingForCode) {
                    startResendCountdown(auth.resendAfterSeconds)
                }
                previous = auth
            }
        }
        connect()
    }

    fun connect() {
        viewModelScope.launch {
            val source = withContext(io) { credentials.source() }
            mutableState.update { it.copy(credentialSource = source) }
            try {
                withContext(io) { gateway.start() }
            } catch (e: AppException) {
                mutableState.update { it.copy(error = e.error) }
            }
        }
    }

    /** @return false if the values are not shaped like Telegram API credentials. */
    fun saveCredentials(apiId: String, apiHash: String): Boolean {
        val candidate = TelegramCredentials(apiId.trim().toIntOrNull() ?: 0, apiHash.trim())
        if (!candidate.isWellFormed) {
            mutableState.update { it.copy(error = AppError.InvalidApiCredentials) }
            return false
        }
        viewModelScope.launch {
            withContext(io) { credentials.save(candidate) }
            mutableState.update { it.copy(error = null) }
            connect()
        }
        return true
    }

    fun clearCredentials() {
        viewModelScope.launch {
            withContext(io) { credentials.clear() }
            connect()
        }
    }

    fun submitPhone(region: String, number: String) {
        val e164 = PhoneNumbers.toE164(region, number)
        if (e164 == null) {
            mutableState.update { it.copy(error = AppError.InvalidPhoneNumber) }
            return
        }
        request { gateway.submitPhoneNumber(e164) }
    }

    fun submitCode(code: String) {
        val digits = code.filter(Char::isLetterOrDigit)
        if (digits.isEmpty()) return
        request { gateway.submitCode(digits) }
    }

    fun resendCode() {
        if (mutableState.value.resendSeconds > 0) return
        request {
            gateway.resendCode().also { result ->
                val current = gateway.authState.value
                if (result is Outcome.Success && current is TelegramAuthState.WaitingForCode) {
                    startResendCountdown(current.resendAfterSeconds)
                }
            }
        }
    }

    fun submitPassword(password: String) {
        if (password.isNotEmpty()) request { gateway.submitPassword(password) }
    }

    fun submitEmail(email: String) {
        if (email.contains('@')) request { gateway.submitEmailAddress(email.trim()) }
    }

    fun submitEmailCode(code: String) {
        if (code.isNotBlank()) request { gateway.submitEmailCode(code.trim()) }
    }

    fun logOut() = request { gateway.logOut() }

    private fun request(block: suspend () -> Outcome<Unit>) {
        if (!mutableState.value.canSubmit) return
        mutableState.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            val result = block()
            mutableState.update { it.copy(busy = false, error = result.errorOrNull()) }
            val error = result.errorOrNull()
            if (error is AppError.FloodWait) startWaitCountdown(error.seconds)
        }
    }

    private fun startWaitCountdown(seconds: Int) {
        waitJob?.cancel()
        waitJob = viewModelScope.launch {
            for (remaining in seconds downTo 1) {
                mutableState.update { it.copy(waitSeconds = remaining) }
                delay(1_000)
            }
            mutableState.update { it.copy(waitSeconds = 0, error = null) }
        }
    }

    private fun startResendCountdown(seconds: Int) {
        resendJob?.cancel()
        resendJob = viewModelScope.launch {
            for (remaining in seconds downTo 1) {
                mutableState.update { it.copy(resendSeconds = remaining) }
                delay(1_000)
            }
            mutableState.update { it.copy(resendSeconds = 0) }
        }
    }
}
