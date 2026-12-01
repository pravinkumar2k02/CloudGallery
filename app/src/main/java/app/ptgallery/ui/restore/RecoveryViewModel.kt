package app.ptgallery.ui.restore

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.ptgallery.backup.metadata
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.recovery.RecoveryCategory
import app.ptgallery.common.recovery.RepairAction
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RecoveryActionState
import app.ptgallery.data.db.RecoveryItemEntity
import app.ptgallery.data.db.RemoteTaskEntity
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.settings.DuplicatePolicy
import app.ptgallery.sync.ConnectionNeed
import app.ptgallery.sync.RecoveryEngine
import app.ptgallery.sync.RemoteTaskStarter
import app.ptgallery.sync.summaryData
import app.ptgallery.ui.common.Formats
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** One recovery result with what's needed to show it. */
data class RecoveryRow(
    val result: RecoveryItemEntity,
    val name: String,
    /** The file on this phone, if there is one. */
    val localUri: String?,
    /** The backup, for results about one. */
    val backup: BackupItem?,
    /** Only actions that can succeed; none once one has been taken. */
    val actions: Set<RepairAction>,
) {
    val key: String get() = result.itemKey
}

/** Results that need attention; "discovered" and "protected" don't. */
private val ISSUES = setOf(
    RecoveryCategory.DELETED_LOCALLY, RecoveryCategory.BACKUP_MISSING, RecoveryCategory.NOT_BACKED_UP,
    RecoveryCategory.UNRECOVERABLE,
)

data class RecoveryUiState(
    val loading: Boolean = true,
    val signedIn: Boolean = false,
    val task: RemoteTaskEntity? = null,
    val rows: List<RecoveryRow> = emptyList(),
    val confirmStart: ConnectionNeed? = null,
    val browser: BrowserUiState = BrowserUiState(),
) {
    val counts: Map<RecoveryCategory, Int> get() = rows.groupingBy { it.result.category }.eachCount()

    /** Items checked so far in this run. */
    val checked: Int get() = task?.summaryData()?.checked ?: 0

    val issues: Int
        get() {
            val summary = task?.summaryData()
            return rows.count { it.result.category in ISSUES } + (summary?.unreadable ?: 0) + (summary?.incomplete ?: 0)
        }
}

@HiltViewModel
class RecoveryViewModel @Inject constructor(
    saved: SavedStateHandle,
    services: BrowserServices,
    source: BackupItemSource,
    database: PtgDatabase,
    private val recovery: RecoveryEngine,
    private val starter: RemoteTaskStarter,
    gateway: TelegramGateway,
) : BackupBrowserViewModel(saved, services) {

    private data class PendingScan(val need: ConnectionNeed, val resume: Boolean, val secret: RecoverySecret?)

    private val pendingScan = MutableStateFlow<PendingScan?>(null)

    private val task = recovery.observe().shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    private val results = task.map { it?.runId }.distinctUntilChanged().flatMapLatest { runId ->
        if (runId == null) flowOf(emptyList()) else database.remoteTasks().observeResults(runId)
    }

    private val rows = combine(
        results, database.localMedia().observeAll(), source.observe(database.backup().observeComplete()),
        database.backup().observeComplete(),
    ) { found, media, backups, objects ->
        val byKey = media.associateBy { it.mediaKey }
        val items = backups.associateBy { it.objectId }
        val names = objects.associate { it.objectId to it.metadata().displayName }
        found.filter { it.actionState != RecoveryActionState.REMOVED.name }.map { result ->
            val local = result.mediaKey?.let(byKey::get)
            RecoveryRow(
                result = result,
                name = local?.displayName ?: result.objectId?.let(names::get) ?: "Backup item",
                localUri = local?.takeIf { it.availability == LocalAvailability.AVAILABLE }?.uri,
                backup = result.objectId?.let(items::get),
                actions = recovery.actionsFor(result),
            )
        }
    }.shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    private val session = combine(gateway.authState, services.settings.settings, task, pendingScan) { auth, current, run, waiting ->
        val signedIn = auth is TelegramAuthState.Authorized ||
            (auth == TelegramAuthState.Initializing && current.telegramWasAuthorized)
        Triple(signedIn, run, waiting?.need)
    }

    val state: StateFlow<RecoveryUiState> = combine(
        rows, session, browserState(rows.map { list -> list.mapTo(HashSet()) { it.key } }),
    ) { list, (signedIn, run, confirm), browser ->
        RecoveryUiState(false, signedIn, run, list, confirm, browser)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RecoveryUiState())

    fun scan(secretText: String) = start(resume = false, recoverySecretOf(secretText))

    fun resume() = start(resume = true, secret = null)

    /** A passphrase or recovery key for a run that asked for one. */
    fun unlock(secretText: String) {
        viewModelScope.launch {
            val allowOnce = recovery.current()?.allowOnce == true
            starter.launch(RemoteTaskKind.RECOVERY, true, recoverySecretOf(secretText), allowOnce)
        }
    }

    fun useThisConnection() {
        viewModelScope.launch { starter.launch(RemoteTaskKind.RECOVERY, true, null, allowOnce = true) }
    }

    fun cancelScan() {
        viewModelScope.launch { starter.cancel(RemoteTaskKind.RECOVERY) }
    }

    private fun start(resume: Boolean, secret: RecoverySecret?) {
        viewModelScope.launch {
            val need = starter.connectionNeed()
            if (need == ConnectionNeed.NONE) {
                starter.launch(RemoteTaskKind.RECOVERY, resume, secret, allowOnce = false)
            } else {
                pendingScan.value = PendingScan(need, resume, secret)
            }
        }
    }

    fun confirmStart() {
        val waiting = pendingScan.value ?: return
        pendingScan.value = null
        viewModelScope.launch {
            starter.launch(RemoteTaskKind.RECOVERY, waiting.resume, waiting.secret, waiting.need == ConnectionNeed.OVERRIDE)
        }
    }

    fun dismissStart() {
        pendingScan.value = null
    }

    /** "Restore selected": downloads and saves to the gallery, after confirmation. */
    override fun restoreToDevice(ids: List<String>, removeLocation: Boolean, policy: DuplicatePolicy) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            services.settings.update { it.copy(duplicatePolicy = policy, removeLocationOnExport = removeLocation) }
            withConnection { allowOnce ->
                val count = recovery.restoreItems(ids, removeLocation, policy)
                if (count > 0) services.scheduler.restore(allowOnce)
                say("Restoring ${Formats.counted(count, "item")} to this device")
                clearSelection()
            }
        }
    }

    fun backUp(keys: List<String>) {
        viewModelScope.launch {
            val result = recovery.backUpItems(keys)
            if (result.queued > 0) services.scheduler.backupNow()
            val skipped = if (result.skipped > 0) ". ${result.skipped} skipped by the size limit" else ""
            say("Queued ${result.queued} for backup$skipped")
            clearSelection()
        }
    }

    fun removeEntries(keys: List<String>) {
        viewModelScope.launch {
            val result = recovery.removeItems(keys)
            val removed = Formats.counted(result.removed, "unrecoverable entry", "unrecoverable entries")
            say("Removed $removed", result.error)
            clearSelection()
        }
    }
}
