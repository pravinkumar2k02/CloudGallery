package app.ptgallery.ui.restore

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.ptgallery.backup.BackupMaintenance
import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.gallery.BrowserSelection
import app.ptgallery.data.settings.DuplicatePolicy
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.preview.PreviewLoader
import app.ptgallery.restore.RestoreEngine
import app.ptgallery.ui.common.Formats
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BrowserUiState(
    val selection: Set<String> = emptySet(),
    /** An action waiting for the user to allow this connection once. */
    val confirmMobile: Boolean = false,
    val message: String? = null,
    val error: AppError? = null,
    val duplicatePolicy: DuplicatePolicy = DuplicatePolicy.SKIP,
    val removeLocationDefault: Boolean = false,
)

/** The services behind every screen that browses backups. */
class BrowserServices @Inject constructor(
    val engine: RestoreEngine,
    val maintenance: BackupMaintenance,
    val scheduler: BackupScheduler,
    val settings: SettingsStore,
    val previews: PreviewLoader,
)

/** Downloads and decrypts one original into private storage, to be viewed. */
suspend fun BrowserServices.fetchOriginal(objectId: String, allowOnce: Boolean) {
    engine.enqueue(listOf(objectId))
    scheduler.openForViewing(objectId, allowOnce)
}

/**
 * Selection and actions shared by the backup timeline, albums, people, search results and the
 * recovery scan. The selection survives rotation and process death.
 */
abstract class BackupBrowserViewModel(
    private val saved: SavedStateHandle,
    protected val services: BrowserServices,
) : ViewModel() {

    private data class Local(
        val pending: (suspend () -> Unit)? = null,
        val message: String? = null,
        val error: AppError? = null,
    )

    private val selection = saved.getStateFlow(KEY_SELECTION, ArrayList<String>())
    private val local = MutableStateFlow(Local())

    /** @param known the ids currently listed; a selected item that disappears is deselected. */
    protected fun browserState(known: Flow<Set<String>>): Flow<BrowserUiState> =
        combine(selection, local, services.settings.settings, known) { selected, ui, current, ids ->
            BrowserUiState(
                selection = selected.filterTo(LinkedHashSet()) { it in ids },
                confirmMobile = ui.pending != null,
                message = ui.message,
                error = ui.error,
                duplicatePolicy = current.duplicatePolicy,
                removeLocationDefault = current.removeLocationOnExport,
            )
        }

    fun toggle(id: String) = select(BrowserSelection.toggle(selection.value.toSet(), id).toList())

    fun select(ids: List<String>) {
        saved[KEY_SELECTION] = ArrayList(ids)
    }

    fun clearSelection() = select(emptyList())

    fun messageShown() = local.update { it.copy(message = null) }

    protected fun say(text: String, error: AppError? = null) = local.update { it.copy(message = text, error = error) }

    /** Runs [action] now, or after the user allows a connection the settings would rule out. */
    protected fun withConnection(action: suspend (allowOnce: Boolean) -> Unit) {
        viewModelScope.launch {
            if (services.engine.mobileConfirmationNeeded()) {
                local.update { it.copy(pending = { action(true) }) }
            } else {
                action(false)
            }
        }
    }

    fun confirmMobile() {
        val pending = local.value.pending ?: return
        local.update { it.copy(pending = null) }
        viewModelScope.launch { pending() }
    }

    fun dismissMobile() = local.update { it.copy(pending = null) }

    /** Downloads and decrypts into private storage; nothing reaches the gallery. */
    fun download(ids: List<String>) {
        if (ids.isEmpty()) return
        withConnection { allowOnce ->
            services.engine.enqueue(ids)
            services.scheduler.restore(allowOnce)
            say("Downloading ${Formats.counted(ids.size, "item")}")
            clearSelection()
        }
    }

    /** "Restore to device": downloads, then saves copies to the gallery. Only after confirmation. */
    open fun restoreToDevice(ids: List<String>, removeLocation: Boolean, policy: DuplicatePolicy) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            services.settings.update { it.copy(duplicatePolicy = policy, removeLocationOnExport = removeLocation) }
            withConnection { allowOnce ->
                services.engine.enqueueExport(ids, removeLocation, policy)
                services.scheduler.restore(allowOnce)
                say("Restoring ${Formats.counted(ids.size, "item")} to this device")
                clearSelection()
            }
        }
    }

    fun deleteFromBackup(ids: List<String>) {
        viewModelScope.launch {
            when (val result = services.maintenance.deleteFromBackup(ids)) {
                is Outcome.Success -> {
                    services.scheduler.upload(userInitiated = true)
                    say("Deleted ${Formats.counted(result.value, "backup version")} from Telegram")
                    clearSelection()
                }

                is Outcome.Failure -> local.update { it.copy(error = result.error) }
            }
        }
    }

    fun clearPreviews() {
        viewModelScope.launch {
            services.engine.clearPreviews()
            say("Decrypted previews removed")
        }
    }

    fun needPreview(objectId: String) {
        viewModelScope.launch { if (services.previews.request(objectId)) services.scheduler.previews() }
    }

    fun retryPreview(objectId: String) {
        viewModelScope.launch {
            services.previews.retry(objectId)
            services.scheduler.previews()
        }
    }

    fun brokenPreview(objectId: String) {
        viewModelScope.launch { services.previews.discard(objectId) }
    }

    private companion object {
        const val KEY_SELECTION = "backupSelection"
    }
}
