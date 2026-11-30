package app.ptgallery.ui.restore

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.ptgallery.backup.BackupMaintenance
import app.ptgallery.backup.metadata
import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.crypto.RecoveryKey
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RestoreJobEntity
import app.ptgallery.data.db.RestoreStatus
import app.ptgallery.data.settings.DuplicatePolicy
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.restore.ExportResult
import app.ptgallery.restore.RemoteCatalogService
import app.ptgallery.restore.RestoreEngine
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.Formats
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class RestoreItem(
    val objectId: String,
    val kind: MediaKind,
    val name: String,
    val takenAtMs: Long,
    val sizeBytes: Long,
    val album: String,
    /** Thumbnail source when an identical original is still on this device. */
    val localUri: String?,
    val job: RestoreJobEntity?,
) {
    val isReady: Boolean get() = job?.previewPath != null &&
        (job.status == RestoreStatus.READY || job.status == RestoreStatus.EXPORTED || job.status == RestoreStatus.SKIPPED_DUPLICATE)
}

data class RestoreUiState(
    val loading: Boolean = true,
    val signedIn: Boolean = false,
    val items: List<RestoreItem> = emptyList(),
    val people: Map<String, Set<String>> = emptyMap(),
    val selection: Set<String> = emptySet(),
    val busy: String? = null,
    val error: AppError? = null,
    val needsSecret: Boolean = false,
    val confirmMobile: Boolean = false,
    val removeLocationDefault: Boolean = false,
    val duplicatePolicy: DuplicatePolicy = DuplicatePolicy.SKIP,
    val message: String? = null,
)

@HiltViewModel
class RestoreViewModel @Inject constructor(
    private val saved: SavedStateHandle,
    private val database: PtgDatabase,
    private val catalogs: RemoteCatalogService,
    private val engine: RestoreEngine,
    private val maintenance: BackupMaintenance,
    private val gateway: TelegramGateway,
    private val settings: SettingsStore,
    private val scheduler: BackupScheduler,
) : ViewModel() {

    private data class Local(
        val busy: String? = null,
        val error: AppError? = null,
        val needsSecret: Boolean = false,
        val confirmMobile: Boolean = false,
        val message: String? = null,
    )

    private val local = MutableStateFlow(Local())
    private val selection = saved.getStateFlow(KEY_SELECTION, ArrayList<String>())

    private val items = combine(
        database.backup().observeComplete(), database.restore().observe(), database.localMedia().observeAvailable(),
    ) { objects, jobs, media ->
        val jobById = jobs.associateBy { it.objectId }
        val localByObject = media.filter { it.backupObjectId != null }.associateBy { it.backupObjectId }
        val localByHash = media.filter { it.contentSha256 != null }.associateBy { it.contentSha256 }
        objects.map { entity ->
            val metadata = entity.metadata()
            RestoreItem(
                objectId = entity.objectId,
                kind = entity.kind,
                name = metadata.displayName,
                takenAtMs = metadata.dateTakenMs.takeIf { it > 0 } ?: entity.createdAtMs,
                sizeBytes = entity.plaintextSize,
                album = metadata.albumName.ifBlank { "Other" },
                localUri = (localByObject[entity.objectId] ?: localByHash[entity.plaintextSha256])?.uri,
                job = jobById[entity.objectId],
            )
        }.sortedByDescending { it.takenAtMs }
    }

    private val people = database.restoredPeople().observe()

    val state: StateFlow<RestoreUiState> = combine(
        combine(items, people) { a, b -> a to b }, local, selection,
        combine(gateway.authState, settings.settings) { a, b -> a to b },
    ) { (list, named), ui, selected, (auth, current) ->
        val known = list.mapTo(HashSet()) { it.objectId }
        RestoreUiState(
            loading = false,
            signedIn = auth is TelegramAuthState.Authorized ||
                (auth == TelegramAuthState.Initializing && current.telegramWasAuthorized),
            items = list,
            people = named.groupBy({ it.name }, { it.objectId }).mapValues { it.value.toSet() },
            selection = selected.filterTo(HashSet()) { it in known },
            busy = ui.busy, error = ui.error, needsSecret = ui.needsSecret, confirmMobile = ui.confirmMobile,
            removeLocationDefault = current.removeLocationOnExport, duplicatePolicy = current.duplicatePolicy,
            message = ui.message,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RestoreUiState())

    fun messageShown() = local.update { it.copy(message = null) }

    fun toggle(objectId: String) {
        val current = selection.value
        saved[KEY_SELECTION] = ArrayList(if (objectId in current) current - objectId else current + objectId)
    }

    fun select(ids: List<String>) {
        saved[KEY_SELECTION] = ArrayList(ids)
    }

    fun clearSelection() = select(emptyList())

    private suspend fun destinationChat(): Long {
        gateway.start()
        val auth = withTimeoutOrNull(45_000) { gateway.authState.first { it != TelegramAuthState.Initializing } }
        if (auth !is TelegramAuthState.Authorized) throw AppException(AppError.TelegramAuthExpired)
        val chosen = settings.current().destinationChatId
        return if (chosen != 0L) chosen else gateway.savedMessages().getOrThrow().chatId
    }

    /** A single field accepts either secret; the recovery key's checksum identifies it. */
    private fun secretFrom(text: String): RecoverySecret? = when {
        text.isEmpty() -> null
        else -> RecoveryKey.parse(text)?.let(RecoverySecret::Key) ?: RecoverySecret.Passphrase(text)
    }

    private fun work(label: String, block: suspend () -> String) {
        if (local.value.busy != null) return
        local.update { it.copy(busy = label, error = null) }
        viewModelScope.launch {
            try {
                val done = block()
                local.update { it.copy(busy = null, needsSecret = false, message = done) }
            } catch (e: AppException) {
                local.update {
                    it.copy(
                        busy = null,
                        error = e.error.takeIf { error -> error != AppError.VaultLocked },
                        needsSecret = it.needsSecret || e.error == AppError.VaultLocked ||
                            e.error == AppError.WrongRecoverySecret,
                    )
                }
            }
        }
    }

    fun loadBackup(secretText: String = "") = work("Looking for your backup index…") {
        val summary = catalogs.restoreLatest(destinationChat(), secretFrom(secretText))
        val skipped = if (summary.corruptedSkipped > 0) {
            " ${summary.corruptedSkipped} newer damaged index(es) were skipped."
        } else {
            ""
        }
        "Loaded ${summary.objects} items from the index of ${Formats.dateTime(summary.createdAtMs)}.$skipped"
    }

    fun recoveryScan(secretText: String = "") = work("Scanning messages. This can take a long time…") {
        val summary = catalogs.recoveryScan(destinationChat(), secretFrom(secretText)) { done, total ->
            local.update { it.copy(busy = "Reading backup headers: ${done + 1} of $total") }
        }
        "Recovered ${summary.recovered} items. Incomplete: ${summary.incomplete}, unreadable: ${summary.unreadable}."
    }

    fun restoreSelected(allowMobile: Boolean = false) {
        viewModelScope.launch {
            val ids = state.value.selection.toList().ifEmpty { selection.value }
            if (ids.isEmpty()) return@launch
            if (!allowMobile && engine.mobileConfirmationNeeded()) {
                local.update { it.copy(confirmMobile = true) }
                return@launch
            }
            engine.enqueue(ids)
            scheduler.restore(allowMobile)
            local.update { it.copy(confirmMobile = false, message = "Restoring ${ids.size} items") }
            clearSelection()
        }
    }

    fun dismissMobileConfirmation() = local.update { it.copy(confirmMobile = false) }

    fun export(ids: List<String>, removeLocation: Boolean, policy: DuplicatePolicy) {
        viewModelScope.launch {
            settings.update { it.copy(duplicatePolicy = policy, removeLocationOnExport = removeLocation) }
            var exported = 0
            var skipped = 0
            var keptBoth = 0
            var failure: AppError? = null
            for (id in ids) {
                when (val result = engine.export(id, removeLocation, policy)) {
                    is ExportResult.Exported -> {
                        exported++
                        if (result.replaceImpossible) keptBoth++
                    }

                    ExportResult.SkippedDuplicate -> skipped++
                    is ExportResult.Failed -> failure = result.error
                }
            }
            val text = buildString {
                append("Exported $exported")
                if (skipped > 0) append(", skipped $skipped already on this device")
                if (keptBoth > 0) append(". $keptBoth couldn't replace another app's file, so both were kept")
                failure?.let { append(". ").append(ErrorText.message(it)) }
            }
            local.update { it.copy(message = text, error = failure) }
            clearSelection()
        }
    }

    fun deleteFromBackup(ids: List<String>) {
        viewModelScope.launch {
            when (val result = maintenance.deleteFromBackup(ids)) {
                is Outcome.Success -> {
                    scheduler.upload(userInitiated = true)
                    local.update { it.copy(message = "Deleted ${result.value} backup versions from Telegram") }
                    clearSelection()
                }

                is Outcome.Failure -> local.update { it.copy(error = result.error) }
            }
        }
    }

    fun clearPreviews() {
        viewModelScope.launch {
            engine.clearPreviews()
            local.update { it.copy(message = "Decrypted previews removed") }
        }
    }

    private companion object {
        const val KEY_SELECTION = "restoreSelection"
    }
}
