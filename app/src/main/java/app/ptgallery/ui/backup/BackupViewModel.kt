package app.ptgallery.ui.backup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.ptgallery.backup.BackupRepository
import app.ptgallery.backup.ManualBackup
import app.ptgallery.backup.ManualBackupResult
import app.ptgallery.backup.SizeLimitActions
import app.ptgallery.backup.UploadSupervisor
import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.common.telegram.displayedAuthState
import app.ptgallery.data.db.BackupEventEntity
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.QueueItem
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.security.VaultRepository
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.data.telegram.CredentialStore
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.Formats
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class BackupUiState(
    val loading: Boolean = true,
    val backedUpPhotos: Int = 0,
    val backedUpVideos: Int = 0,
    val pending: Int = 0,
    val failed: Int = 0,
    val encryptedBytes: Long = 0,
    val policy: String = "",
    val lastSuccessMs: Long = 0,
    val nextCondition: String = "",
    val auth: TelegramAuthState = TelegramAuthState.Initializing,
    val encryptionReady: Boolean = false,
    val telegramReady: Boolean = false,
    val paused: Boolean = false,
    /** The user wants backup to carry on while the app is closed. */
    val whileClosed: Boolean = false,
    val queue: List<QueueItem> = emptyList(),
    /**
     * Files left out of backup, over the size limit or of unknown size, plus ones that fit again
     * but haven't been queued yet.
     */
    val skipped: List<LocalMediaEntity> = emptyList(),
    val sizeLimitBytes: Long = 0,
    val message: String? = null,
) {
    val overLimit: List<LocalMediaEntity> get() = skipped.filter { it.status == BackupStatus.SKIPPED_SIZE_LIMIT }
    val needsAttention: List<LocalMediaEntity> get() = skipped.filter { it.status == BackupStatus.SIZE_UNKNOWN }
    val fitsAgain: List<LocalMediaEntity> get() = skipped.filter { it.sizeSkipLifted }

    /** What the size-limit list shows: skipped files, and ones waiting to be re-evaluated. */
    val sizeLimitList: List<LocalMediaEntity>
        get() = skipped.filter { it.status == BackupStatus.SKIPPED_SIZE_LIMIT || it.sizeSkipLifted }
}

/** What to tell the user after "Back up now", including why a file wasn't queued. */
fun ManualBackupResult.summary(): String {
    if (queued > 0) {
        val removed = if (removedBefore > 0) ", including $removedBefore removed from backup earlier" else ""
        val skipped = if (newlySkipped > 0) ". $newlySkipped skipped by the size limit" else ""
        return "Backing up ${Formats.counted(queued, "item")}$removed$skipped"
    }
    if (uploading > 0) return "Backup is already running"
    val leftOut = listOfNotNull(
        "$excluded excluded".takeIf { excluded > 0 },
        "$paused paused".takeIf { paused > 0 },
        "$otherFolders in folders not chosen for backup".takeIf { otherFolders > 0 },
        "$sizeSkipped over the size limit or of unknown size".takeIf { sizeSkipped > 0 },
    )
    return if (leftOut.isEmpty()) {
        "Everything on this phone is already backed up"
    } else {
        "Nothing to back up. Left out: ${leftOut.joinToString()}"
    }
}

fun AppSettings.policyDescription(): String = when (backupMode) {
    BackupMode.WIFI_ONLY -> "Wi-Fi only" + if (allowMeteredWifi) ", including metered Wi-Fi" else ", unmetered"
    BackupMode.WIFI_OR_MOBILE -> "Wi-Fi or mobile data" + if (allowRoaming) ", including roaming" else ""
    BackupMode.MANUAL_ONLY -> "Manual backup only" + if (manualMayUseMobile) ", mobile data allowed" else ", Wi-Fi"
}

@HiltViewModel
class BackupViewModel @Inject constructor(
    private val database: PtgDatabase,
    private val repository: BackupRepository,
    private val scheduler: BackupScheduler,
    private val supervisor: UploadSupervisor,
    private val settings: SettingsStore,
    network: NetworkStatusProvider,
    gateway: TelegramGateway,
    vaults: VaultRepository,
    credentials: CredentialStore,
    private val sizeLimits: SizeLimitActions,
    private val manualBackup: ManualBackup,
) : ViewModel() {

    private val message = MutableStateFlow<String?>(null)

    private data class Data(
        val objects: List<BackupObjectEntity>,
        val bytes: Long,
        val queue: List<QueueItem>,
        val skipped: List<LocalMediaEntity>,
    )

    private val data = combine(
        database.backup().observeComplete(), database.backup().observeEncryptedBytes(), database.queue().observeItems(),
        database.localMedia().observeSkipped(),
    ) { objects, bytes, queue, skipped -> Data(objects, bytes, queue, skipped) }

    private val environment = combine(
        settings.settings, network.changes.onStart { emit(network.current()) }, gateway.authState, vaults.status,
    ) { current, _, live, vault ->
        val auth = displayedAuthState(live, current.telegramWasAuthorized) { credentials.load() != null }
        Triple(current, auth, vault.isConfigured)
    }.flowOn(Dispatchers.IO) // Reading stored credentials decrypts them with a Keystore key.

    val state: StateFlow<BackupUiState> = combine(data, environment, message) { backups, (current, auth, vault), text ->
        val queue = backups.queue
        val latest = latestVersions(backups.objects)
        val pending = queue.count { it.status.isPending || it.status == BackupStatus.PAUSED }
        BackupUiState(
            loading = false,
            backedUpPhotos = latest.count { it.kind == MediaKind.PHOTO },
            backedUpVideos = latest.count { it.kind == MediaKind.VIDEO },
            pending = pending,
            failed = queue.count { it.status.isFailed },
            encryptedBytes = backups.bytes,
            policy = current.policyDescription(),
            lastSuccessMs = current.lastSuccessfulBackupMs,
            nextCondition = nextCondition(current, auth, vault, pending),
            auth = auth,
            encryptionReady = vault && current.cloudBackupEnabled,
            // After a restart the client may not have reported yet; remember the last known session.
            telegramReady = auth is TelegramAuthState.Authorized ||
                (auth == TelegramAuthState.Initializing && current.telegramWasAuthorized),
            paused = current.queuePaused,
            whileClosed = current.backupWhileClosed,
            queue = queue,
            skipped = backups.skipped,
            sizeLimitBytes = current.maxBackupFileBytes,
            message = text,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BackupUiState())

    val history: StateFlow<List<BackupEventEntity>?> = database.events().observeRecent(500)
        .stateIn<List<BackupEventEntity>?>(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The newest version of each item that Telegram still holds. */
    private fun latestVersions(objects: List<BackupObjectEntity>): List<BackupObjectEntity> {
        val usable = objects.filter { it.remoteAvailability.isUsable }
        val superseded = usable.mapNotNullTo(HashSet()) { it.previousObjectId }
        return usable.filter { it.objectId !in superseded }
    }

    private fun nextCondition(current: AppSettings, auth: TelegramAuthState, vault: Boolean, pending: Int): String {
        if (!vault || !current.cloudBackupEnabled) return "Set up encryption to start backing up"
        if (auth !is TelegramAuthState.Authorized && !(auth == TelegramAuthState.Initializing && current.telegramWasAuthorized)) {
            return "Sign in to Telegram"
        }
        if (current.queuePaused) return "Paused. Resume to continue"
        val now = System.currentTimeMillis()
        if (current.floodWaitUntilMs > now) {
            return "Telegram asked to wait ${Formats.waitTime((current.floodWaitUntilMs - now) / 1000 + 1)}"
        }
        val blocking = supervisor.blockingReason(current, userInitiated = false, itemBytes = 0, bytesToSend = 0)
        return when {
            blocking != null -> ErrorText.waiting(blocking)
            pending > 0 -> "Ready: pending items can upload now"
            else -> "Up to date. New items can upload now"
        }
    }

    fun messageShown() {
        message.value = null
    }

    /** Queues every file that has no backup, and gives waiting items user priority. */
    fun backupNow() {
        viewModelScope.launch {
            if (!settings.current().cloudBackupEnabled) return@launch
            repository.setPaused(false)
            val result = manualBackup.queueMissing()
            scheduler.backupNow()
            message.value = result.summary()
        }
    }

    fun reevaluateSkipped() {
        viewModelScope.launch {
            val result = sizeLimits.reevaluate()
            message.value = if (result.queued > 0) {
                "Queued ${Formats.counted(result.queued, "file that now fits", "files that now fit")} the limit"
            } else {
                "No skipped files can be queued with the current limit"
            }
        }
    }

    fun setPaused(paused: Boolean) {
        viewModelScope.launch {
            repository.setPaused(paused)
            if (!paused) scheduler.upload(userInitiated = false)
        }
    }

    fun retryFailed() {
        viewModelScope.launch {
            repository.retryAllFailed()
            scheduler.upload(userInitiated = true)
        }
    }

    fun pause(key: String) {
        viewModelScope.launch { repository.pause(key) }
    }

    fun resume(key: String) {
        viewModelScope.launch {
            repository.resume(key)
            scheduler.upload(userInitiated = true)
        }
    }

    fun remove(key: String) {
        viewModelScope.launch {
            repository.removeFromQueue(key)
            message.value = "Removed from the queue"
        }
    }
}
