package app.ptgallery.ui.backup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.ptgallery.backup.BackupRepository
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
    val queue: List<QueueItem> = emptyList(),
    val message: String? = null,
)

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
) : ViewModel() {

    private val message = MutableStateFlow<String?>(null)

    private val data = combine(
        database.backup().observeComplete(), database.backup().observeEncryptedBytes(), database.queue().observeItems(),
    ) { objects, bytes, queue -> Triple(objects, bytes, queue) }

    private val environment = combine(
        settings.settings, network.changes.onStart { emit(network.current()) }, gateway.authState, vaults.status,
    ) { current, _, live, vault ->
        val auth = displayedAuthState(live, current.telegramWasAuthorized) { credentials.load() != null }
        Triple(current, auth, vault.isConfigured)
    }.flowOn(Dispatchers.IO) // Reading stored credentials decrypts them with a Keystore key.

    val state: StateFlow<BackupUiState> = combine(data, environment, message) { (objects, bytes, queue), (current, auth, vault), text ->
        val latest = latestVersions(objects)
        val pending = queue.count { it.status.isPending || it.status == BackupStatus.PAUSED }
        BackupUiState(
            loading = false,
            backedUpPhotos = latest.count { it.kind == MediaKind.PHOTO },
            backedUpVideos = latest.count { it.kind == MediaKind.VIDEO },
            pending = pending,
            failed = queue.count { it.status.isFailed },
            encryptedBytes = bytes,
            policy = current.policyDescription(),
            lastSuccessMs = current.lastSuccessfulBackupMs,
            nextCondition = nextCondition(current, auth, vault, pending),
            auth = auth,
            encryptionReady = vault && current.cloudBackupEnabled,
            // After a restart the client may not have reported yet; remember the last known session.
            telegramReady = auth is TelegramAuthState.Authorized ||
                (auth == TelegramAuthState.Initializing && current.telegramWasAuthorized),
            paused = current.queuePaused,
            queue = queue,
            message = text,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BackupUiState())

    val history: StateFlow<List<BackupEventEntity>?> = database.events().observeRecent(500)
        .stateIn<List<BackupEventEntity>?>(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private fun latestVersions(objects: List<BackupObjectEntity>): List<BackupObjectEntity> {
        val superseded = objects.mapNotNullTo(HashSet()) { it.previousObjectId }
        return objects.filter { it.objectId !in superseded }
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

    /** Queues everything eligible, and gives waiting items user priority. */
    fun backupNow() {
        viewModelScope.launch {
            val current = settings.current()
            if (!current.cloudBackupEnabled) return@launch
            repository.setPaused(false)
            val unqueued = database.localMedia().unqueued()
                .filter { current.autoBackupBucketIds.isEmpty() || it.bucketId in current.autoBackupBucketIds }
                .map { it.mediaKey }
            val waiting = database.queue().all()
                .filter { it.status != BackupStatus.PAUSED && it.status != BackupStatus.DISCOVERED && !it.status.isActive }
                .map { it.mediaKey }
            val count = (unqueued + waiting).chunked(500).sumOf { repository.enqueue(it, userInitiated = true) }
            scheduler.backupNow()
            message.value = if (count > 0) "Backing up $count items" else "Nothing new to back up"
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
