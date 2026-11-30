package app.ptgallery.ui.encryption

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.security.PassphraseAssessment
import app.ptgallery.common.security.PassphraseStrength
import app.ptgallery.crypto.Argon2Settings
import app.ptgallery.crypto.Argon2id
import app.ptgallery.crypto.KdfCalibrator
import app.ptgallery.crypto.RecoveryKey
import app.ptgallery.data.security.VaultRepository
import app.ptgallery.data.security.VaultStatus
import app.ptgallery.data.settings.SettingsStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.random.Random
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SetupStep { CHOOSE, DEVICE_WARNING, PASSPHRASE, SHOW_RECOVERY_KEY, CONFIRM_RECOVERY_KEY, ACKNOWLEDGE, WORKING, DONE }

data class EncryptionUiState(
    val step: SetupStep = SetupStep.CHOOSE,
    val vault: VaultStatus = VaultStatus(),
    val cloudBackupEnabled: Boolean = false,
    /** Shown once during setup and never persisted. */
    val recoveryKeyGroups: List<String> = emptyList(),
    val useRecoveryKey: Boolean = true,
    /** 0-based indices of the groups the user must type back. */
    val challenge: List<Int> = emptyList(),
    val confirmationFailed: Boolean = false,
    val calibrationMs: Long? = null,
    val error: AppError? = null,
)

/** Calibrates Argon2id on this device. Separate so tests can avoid the real cost. */
fun interface KdfBenchmark {
    fun calibrate(): Pair<Argon2Settings, Long>
}

object DeviceKdfBenchmark : KdfBenchmark {
    override fun calibrate(): Pair<Argon2Settings, Long> {
        val runtime = Runtime.getRuntime()
        val available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        val salt = ByteArray(16)
        val result = KdfCalibrator.calibrate(available) { settings ->
            measureTimeMillis { Argon2id.derive("benchmark".toByteArray(), salt, settings) }
        }
        return result.settings to result.measuredMs
    }
}

@HiltViewModel
class EncryptionViewModel(
    private val vaults: VaultRepository,
    private val settings: SettingsStore,
    private val scheduler: BackupScheduler,
    private val benchmark: KdfBenchmark,
    private val compute: CoroutineDispatcher,
) : ViewModel() {

    @Inject
    constructor(vaults: VaultRepository, settings: SettingsStore, scheduler: BackupScheduler) :
        this(vaults, settings, scheduler, DeviceKdfBenchmark, Dispatchers.Default)

    private val mutableState = MutableStateFlow(EncryptionUiState())
    val state: StateFlow<EncryptionUiState> = mutableState.asStateFlow()

    // Held only in memory while setup is on screen.
    private var passphrase: String = ""
    private var recoveryKey: ByteArray? = null

    init {
        viewModelScope.launch { vaults.status.collect { status -> mutableState.update { it.copy(vault = status) } } }
        viewModelScope.launch {
            settings.settings.collect { current ->
                mutableState.update { it.copy(cloudBackupEnabled = current.cloudBackupEnabled) }
            }
        }
    }

    fun assess(text: String): PassphraseAssessment = PassphraseStrength.assess(text)

    /**
     * A vault recovered during a restore already has its secrets; this only switches backup
     * on for it, so that new uploads join the same backup.
     */
    fun enableWithExistingVault() {
        if (!vaults.status.value.isConfigured) return
        viewModelScope.launch {
            settings.update { it.copy(cloudBackupEnabled = true) }
            scheduler.initialBackup()
            mutableState.update { it.copy(step = SetupStep.DONE) }
        }
    }

    fun chooseDeviceBound() = mutableState.update { it.copy(step = SetupStep.DEVICE_WARNING, error = null) }

    fun chooseRecoverable() = mutableState.update { it.copy(step = SetupStep.PASSPHRASE, error = null) }

    fun backToStart() {
        forgetSecrets()
        mutableState.update { it.copy(step = SetupStep.CHOOSE, recoveryKeyGroups = emptyList(), error = null) }
    }

    fun submitPassphrase(first: String, second: String, withRecoveryKey: Boolean) {
        if (first != second || !PassphraseStrength.assess(first).acceptable) return
        passphrase = first
        if (withRecoveryKey) {
            val key = RecoveryKey.generate()
            recoveryKey = key
            mutableState.update {
                it.copy(step = SetupStep.SHOW_RECOVERY_KEY, recoveryKeyGroups = RecoveryKey.groups(key), useRecoveryKey = true)
            }
        } else {
            recoveryKey = null
            mutableState.update {
                it.copy(step = SetupStep.ACKNOWLEDGE, recoveryKeyGroups = emptyList(), useRecoveryKey = false)
            }
        }
    }

    fun recoveryKeyText(): String = recoveryKey?.let(RecoveryKey::format).orEmpty()

    fun proceedToConfirmation(random: Random = Random.Default) {
        val count = mutableState.value.recoveryKeyGroups.size
        val challenge = (0 until count).shuffled(random).take(CHALLENGE_GROUPS).sorted()
        mutableState.update { it.copy(step = SetupStep.CONFIRM_RECOVERY_KEY, challenge = challenge, confirmationFailed = false) }
    }

    fun showRecoveryKeyAgain() = mutableState.update { it.copy(step = SetupStep.SHOW_RECOVERY_KEY) }

    fun confirmRecoveryKey(answers: List<String>) {
        val current = mutableState.value
        val correct = answers.size == current.challenge.size && current.challenge.indices.all {
            RecoveryKey.normalize(answers[it]) == current.recoveryKeyGroups[current.challenge[it]]
        }
        mutableState.update {
            if (correct) it.copy(step = SetupStep.ACKNOWLEDGE, confirmationFailed = false) else it.copy(confirmationFailed = true)
        }
    }

    /** Final step of either path. Cloud backup is enabled only after this. */
    fun finish(deviceBound: Boolean) {
        val step = mutableState.value.step
        val expected = if (deviceBound) SetupStep.DEVICE_WARNING else SetupStep.ACKNOWLEDGE
        if (step != expected) return
        mutableState.update { it.copy(step = SetupStep.WORKING, error = null) }
        viewModelScope.launch {
            try {
                withContext(compute) {
                    if (deviceBound) {
                        vaults.createDeviceBound()
                    } else {
                        val (kdf, millis) = benchmark.calibrate()
                        mutableState.update { it.copy(calibrationMs = millis) }
                        vaults.setRecoverySecrets(passphrase, recoveryKey, kdf)
                    }
                }
                settings.update { it.copy(cloudBackupEnabled = true, catalogDirty = it.initialBackupDone) }
                scheduler.initialBackup()
                forgetSecrets()
                mutableState.update { it.copy(step = SetupStep.DONE, recoveryKeyGroups = emptyList()) }
            } catch (e: AppException) {
                mutableState.update { it.copy(step = expected, error = e.error) }
            } catch (_: OutOfMemoryError) {
                mutableState.update { it.copy(step = expected, error = AppError.Unexpected("OutOfMemory")) }
            }
        }
    }

    private fun forgetSecrets() {
        passphrase = ""
        recoveryKey?.fill(0)
        recoveryKey = null
    }

    override fun onCleared() = forgetSecrets()

    private companion object {
        const val CHALLENGE_GROUPS = 3
    }
}
