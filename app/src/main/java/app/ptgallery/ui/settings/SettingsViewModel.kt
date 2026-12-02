package app.ptgallery.ui.settings

import android.annotation.SuppressLint
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.ptgallery.backup.BackupMaintenance
import app.ptgallery.backup.SizeLimitActions
import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.telegram.BackupDestination
import app.ptgallery.common.telegram.DestinationType
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.common.telegram.displayedAuthState
import app.ptgallery.data.db.AlbumEntity
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.security.KeyBacking
import app.ptgallery.data.security.KeystoreCipher
import app.ptgallery.data.security.VaultRepository
import app.ptgallery.data.security.VaultStatus
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.data.telegram.CredentialStore
import app.ptgallery.di.AppDirectories
import app.ptgallery.faces.PeopleRepository
import app.ptgallery.lock.AuthAvailability
import app.ptgallery.lock.AuthRequest
import app.ptgallery.lock.AuthResult
import app.ptgallery.lock.BiometricAuthenticator
import app.ptgallery.restore.RestoreEngine
import app.ptgallery.sync.RemoteTaskControl
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.Formats
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class StorageUsage(val ciphertextBytes: Long = 0, val restoreBytes: Long = 0, val databaseBytes: Long = 0, val freeBytes: Long = 0)

data class SettingsUiState(
    val loading: Boolean = true,
    val settings: AppSettings = AppSettings(),
    val vault: VaultStatus = VaultStatus(),
    val auth: TelegramAuthState = TelegramAuthState.Initializing,
    val isFake: Boolean = false,
    val albums: List<AlbumEntity> = emptyList(),
    val destinations: List<BackupDestination>? = null,
    val storage: StorageUsage = StorageUsage(),
    val keyBacking: KeyBacking = KeyBacking.UNKNOWN,
    val lockAvailability: AuthAvailability = AuthAvailability.UNSUPPORTED,
    val busy: Boolean = false,
    val message: String? = null,
    /** A pending change that needs the one-time mobile data warning. */
    val mobileWarningFor: MobileChoice? = null,
    val backedUpObjects: Int = 0,
    val faceCount: Int = 0,
    /** Files left out of backup by the size limit or an unknown size. */
    val skippedCount: Int = 0,
    /** Skipped files that fit again and wait for a re-evaluation. */
    val fitsAgainCount: Int = 0,
)

enum class MobileChoice { WIFI_OR_MOBILE, MANUAL_ON_MOBILE }

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settings: SettingsStore,
    private val gateway: TelegramGateway,
    private val maintenance: BackupMaintenance,
    private val restore: RestoreEngine,
    private val scheduler: BackupScheduler,
    private val authenticator: BiometricAuthenticator,
    private val directories: AppDirectories,
    private val people: PeopleRepository,
    private val sizeLimits: SizeLimitActions,
    private val tasks: RemoteTaskControl,
    database: PtgDatabase,
    vaults: VaultRepository,
    credentials: CredentialStore,
) : ViewModel() {

    private data class Local(
        val destinations: List<BackupDestination>? = null,
        val storage: StorageUsage = StorageUsage(),
        val keyBacking: KeyBacking = KeyBacking.UNKNOWN,
        val availability: AuthAvailability = AuthAvailability.UNSUPPORTED,
        val busy: Boolean = false,
        val message: String? = null,
        val mobileWarningFor: MobileChoice? = null,
    )

    private val local = MutableStateFlow(Local())

    private data class Counts(
        val albums: List<AlbumEntity>,
        val backups: Int,
        val faces: Int,
        val skipped: Int,
        val fitsAgain: Int,
    )

    private val data = combine(
        database.albums().observe(), database.backup().observeComplete(), database.faces().observeFaceCount(),
        database.localMedia().observeSkipped(),
    ) { albums, objects, faces, skipped ->
        Counts(albums, objects.size, faces, skipped.count { it.status.isSkipped }, skipped.count { it.sizeSkipLifted })
    }

    // Reading stored credentials decrypts them with a Keystore key, so it stays off the main thread.
    private val displayedAuth = combine(settings.settings, gateway.authState) { current, live ->
        displayedAuthState(live, current.telegramWasAuthorized) { credentials.load() != null }
    }.flowOn(Dispatchers.IO)

    val state: StateFlow<SettingsUiState> = combine(
        settings.settings, vaults.status, displayedAuth, data, local,
    ) { current, vault, auth, counts, ui ->
        SettingsUiState(
            loading = false, settings = current, vault = vault, auth = auth, isFake = gateway.isFake,
            albums = counts.albums, destinations = ui.destinations, storage = ui.storage, keyBacking = ui.keyBacking,
            lockAvailability = ui.availability, busy = ui.busy, message = ui.message,
            mobileWarningFor = ui.mobileWarningFor, backedUpObjects = counts.backups, faceCount = counts.faces,
            skippedCount = counts.skipped, fitsAgainCount = counts.fitsAgain,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    fun setSizeLimit(bytes: Long) {
        viewModelScope.launch {
            val change = sizeLimits.setLimit(bytes)
            say(
                buildString {
                    append("Size limit saved")
                    if (change.newlySkipped > 0) {
                        val skipped = Formats.counted(change.newlySkipped, "waiting file is", "waiting files are")
                        append(". $skipped now skipped")
                    }
                    if (change.requeued > 0) {
                        val fit = Formats.counted(change.requeued, "skipped file now fits and was", "skipped files now fit and were")
                        append(". $fit queued")
                    }
                    if (change.awaitingReevaluation > 0) {
                        val fit = Formats.counted(change.awaitingReevaluation, "skipped file now fits", "skipped files now fit")
                        append(". $fit: re-evaluate to queue")
                    }
                },
            )
        }
    }

    fun reevaluateSkipped() {
        viewModelScope.launch {
            val result = sizeLimits.reevaluate()
            say(
                if (result.queued > 0) {
                    "Queued ${Formats.counted(result.queued, "file that now fits", "files that now fit")} the limit"
                } else {
                    "No skipped files can be queued with the current limit"
                },
            )
        }
    }

    init {
        refreshEnvironment()
    }

    @SuppressLint("UsableSpace") // Only displayed as free space; not used to reserve storage.
    fun refreshEnvironment() {
        viewModelScope.launch {
            val availability = authenticator.availability(settings.current().allowDeviceCredential)
            val (storage, backing) = withContext(Dispatchers.IO) {
                fun size(file: File) = file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                StorageUsage(
                    ciphertextBytes = size(directories.outgoing),
                    restoreBytes = size(directories.restore) + size(directories.previews) + size(directories.thumbnails),
                    databaseBytes = context.getDatabasePath(PtgDatabase.FILE_NAME).length(),
                    freeBytes = context.noBackupFilesDir.usableSpace,
                ) to KeystoreCipher("ptg_wrap_v1").backing()
            }
            local.update { it.copy(storage = storage, keyBacking = backing, availability = availability) }
        }
    }

    fun messageShown() = local.update { it.copy(message = null) }

    private fun say(text: String) = local.update { it.copy(message = text) }

    fun update(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch { settings.update(transform) }
    }

    private fun updatePolicy(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            settings.update(transform)
            // Waiting work is rescheduled with constraints that match the new policy.
            if (settings.current().cloudBackupEnabled) scheduler.upload(userInitiated = false)
        }
    }

    fun setBackupWhileClosed(on: Boolean) = updatePolicy { it.copy(backupWhileClosed = on) }

    fun setBackupMode(mode: BackupMode) {
        if (mode == BackupMode.WIFI_OR_MOBILE && !state.value.settings.mobileWarningAcknowledged) {
            local.update { it.copy(mobileWarningFor = MobileChoice.WIFI_OR_MOBILE) }
        } else {
            updatePolicy { it.copy(backupMode = mode) }
        }
    }

    fun setManualMayUseMobile(allowed: Boolean) {
        if (allowed && !state.value.settings.mobileWarningAcknowledged) {
            local.update { it.copy(mobileWarningFor = MobileChoice.MANUAL_ON_MOBILE) }
        } else {
            updatePolicy { it.copy(manualMayUseMobile = allowed) }
        }
    }

    fun confirmMobileWarning() {
        val choice = local.value.mobileWarningFor ?: return
        local.update { it.copy(mobileWarningFor = null) }
        updatePolicy {
            val acknowledged = it.copy(mobileWarningAcknowledged = true)
            when (choice) {
                MobileChoice.WIFI_OR_MOBILE -> acknowledged.copy(backupMode = BackupMode.WIFI_OR_MOBILE)
                MobileChoice.MANUAL_ON_MOBILE -> acknowledged.copy(manualMayUseMobile = true)
            }
        }
    }

    fun dismissMobileWarning() = local.update { it.copy(mobileWarningFor = null) }

    fun changePolicy(transform: (AppSettings) -> AppSettings) = updatePolicy(transform)

    /** Turning protection on or off both require proving who you are. */
    private fun authenticated(reason: String, proof: Boolean, onSuccess: suspend () -> Unit) {
        viewModelScope.launch {
            val allowCredential = settings.current().allowDeviceCredential
            var result = authenticator.authenticate(AuthRequest("Confirm it's you", reason, allowCredential, proof))
            if (result == AuthResult.KEY_INVALIDATED) {
                // Confirm without the stale key first, then bind a new one.
                if (authenticator.authenticate(AuthRequest("Confirm it's you", reason, true)) == AuthResult.SUCCESS) {
                    authenticator.resetProofKey()
                    result = authenticator.authenticate(AuthRequest("Confirm it's you", reason, allowCredential, proof))
                }
            }
            when (result) {
                AuthResult.SUCCESS -> onSuccess()
                AuthResult.UNAVAILABLE -> say("Set up a screen lock or biometric in Android settings first")
                AuthResult.CANCELLED -> Unit
                AuthResult.KEY_INVALIDATED, AuthResult.FAILED -> say("Authentication failed")
            }
        }
    }

    fun setAppLock(enabled: Boolean) = authenticated("Change app lock", proof = false) {
        settings.update { it.copy(appLockEnabled = enabled) }
    }

    fun setRequireAuthForRestore(enabled: Boolean) = authenticated("Protect restore and previews", proof = true) {
        settings.update { it.copy(requireAuthForRestore = enabled) }
    }

    fun setAllowDeviceCredential(allowed: Boolean) = authenticated("Change unlock methods", proof = false) {
        settings.update { it.copy(allowDeviceCredential = allowed) }
        authenticator.resetProofKey()
        refreshEnvironment()
    }

    fun loadDestinations() {
        viewModelScope.launch {
            local.update { it.copy(busy = true) }
            gateway.start()
            when (val result = gateway.eligibleDestinations()) {
                is Outcome.Success -> local.update { it.copy(destinations = result.value, busy = false) }
                is Outcome.Failure -> local.update { it.copy(busy = false, message = ErrorText.message(result.error)) }
            }
        }
    }

    fun chooseDestination(destination: BackupDestination) {
        viewModelScope.launch {
            val safe = gateway.isSafeDestination(destination.chatId)
            if (safe !is Outcome.Success || !safe.value) {
                say("That chat isn't private to you")
                return@launch
            }
            settings.update {
                it.copy(
                    destinationChatId = destination.chatId, destinationTitle = destination.title,
                    destinationIsSavedMessages = destination.type == DestinationType.SAVED_MESSAGES,
                    // The new chat needs its own copy of the index.
                    catalogDirty = it.catalogDirty || it.initialBackupDone,
                )
            }
            say("New uploads go to ${destination.title}. Earlier uploads stay where they are.")
        }
    }

    /** A sync or recovery scan under way would otherwise keep reading from the account. */
    private suspend fun cancelRemoteTasks() = RemoteTaskKind.entries.forEach { tasks.cancel(it) }

    fun logOut() {
        viewModelScope.launch {
            scheduler.cancelUploads()
            cancelRemoteTasks()
            when (val result = gateway.logOut()) {
                is Outcome.Success -> {
                    settings.update { it.copy(destinationChatId = 0, destinationTitle = "", telegramWasAuthorized = false) }
                    say("Signed out of Telegram")
                }

                is Outcome.Failure -> say(ErrorText.message(result.error))
            }
        }
    }

    fun deleteFaceData() {
        viewModelScope.launch {
            scheduler.cancelFaceIndex()
            settings.update { it.copy(faceGroupingEnabled = false) }
            people.deleteAllFaceData()
            say("All face data deleted. Photos are unchanged.")
        }
    }

    fun deleteAllBackups() {
        viewModelScope.launch {
            local.update { it.copy(busy = true) }
            scheduler.cancelUploads()
            cancelRemoteTasks()
            // Pause so nothing is uploaded again; the deletion also turns automatic backup off.
            settings.update { it.copy(queuePaused = true) }
            val text = when (val result = maintenance.deleteAllRemoteBackups()) {
                is Outcome.Success ->
                    "Deleted ${result.value} messages from Telegram. Backup is paused and automatic backup is off."
                is Outcome.Failure -> ErrorText.message(result.error)
            }
            local.update { it.copy(busy = false, message = text) }
        }
    }

    fun clearPreviews() {
        viewModelScope.launch {
            restore.clearPreviews()
            refreshEnvironment()
            say("Restore cache cleared")
        }
    }

    fun clearTemporaryFiles() {
        viewModelScope.launch {
            maintenance.cleanUp(maxFileAgeMs = 60 * 60 * 1000L)
            refreshEnvironment()
            say("Removed stale temporary files")
        }
    }
}
