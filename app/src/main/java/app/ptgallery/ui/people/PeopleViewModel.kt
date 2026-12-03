package app.ptgallery.ui.people

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.common.faces.FaceSourcePolicy
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.faces.FaceIndexStatus
import app.ptgallery.faces.FaceIndexer
import app.ptgallery.faces.PeopleRepository
import app.ptgallery.faces.PersonSummary
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class PeopleUiState(
    val loading: Boolean = true,
    val disclosureAccepted: Boolean = false,
    val enabled: Boolean = false,
    val chargingOnly: Boolean = false,
    val idleOnly: Boolean = false,
    val whileClosed: Boolean = true,
    val analysis: FaceIndexStatus = FaceIndexStatus(),
    val includeInCatalog: Boolean = true,
    val people: List<PersonSummary> = emptyList(),
    val media: Map<String, LocalMediaEntity> = emptyMap(),
    val indexed: Int = 0,
    val total: Int = 0,
    val faceCount: Int = 0,
    val message: String? = null,
)

@HiltViewModel
class PeopleViewModel @Inject constructor(
    private val repository: PeopleRepository,
    private val indexer: FaceIndexer,
    private val settings: SettingsStore,
    private val scheduler: BackupScheduler,
    database: PtgDatabase,
) : ViewModel() {

    private val message = MutableStateFlow<String?>(null)

    private data class Progress(val indexed: Int, val total: Int, val faces: Int, val analysis: FaceIndexStatus)

    private val progress = combine(
        database.localMedia().observeFaceIndexedCount(indexer.modelId, FaceIndexer.STILL_TYPES),
        database.localMedia().observeFaceEligibleCount(FaceIndexer.STILL_TYPES),
        database.faces().observeFaceCount(),
        indexer.status,
    ) { indexed, total, faces, analysis -> Progress(indexed, total, faces, analysis) }

    val state: StateFlow<PeopleUiState> = combine(
        settings.settings, repository.observePeople(), database.localMedia().observeAll(), progress, message,
    ) { current, people, items, counts, text ->
        val media = items.associateBy { it.mediaKey }
        PeopleUiState(
            loading = false,
            disclosureAccepted = current.faceDisclosureAccepted,
            enabled = current.faceGroupingEnabled,
            chargingOnly = current.faceIndexChargingOnly,
            idleOnly = current.faceIndexIdleOnly,
            whileClosed = current.faceGroupingWhileClosed,
            includeInCatalog = current.includePeopleInCatalog,
            people = photoGroups(people, media),
            media = media,
            indexed = counts.indexed,
            total = counts.total,
            faceCount = counts.faces,
            analysis = counts.analysis,
            message = text,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PeopleUiState())

    /** Groups show still photos only, whatever the database held before it was cleaned up. */
    private fun photoGroups(people: List<PersonSummary>, media: Map<String, LocalMediaEntity>): List<PersonSummary> =
        people.mapNotNull { person ->
            val faces = person.faces.filter { view ->
                val item = media[view.face.mediaKey]
                item == null || FaceSourcePolicy.isEligible(item.kind, item.mimeType)
            }
            if (faces.isEmpty()) null else person.copy(faces = faces)
        }

    fun messageShown() {
        message.value = null
    }

    private fun action(success: String? = null, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
                if (success != null) message.value = success
            } catch (_: IllegalArgumentException) {
                message.value = "That change isn't possible. For a split, leave at least one face in the group."
            } catch (_: IllegalStateException) {
                message.value = "That group has changed. Try again."
            }
        }
    }

    /** Applies a change the user made, restarting any waiting run with the new conditions. */
    private suspend fun schedule() {
        val current = settings.current()
        if (current.faceGroupingEnabled) {
            scheduler.faceIndex(current.faceIndexChargingOnly, current.faceIndexNeedsIdle, replace = true)
        }
    }

    fun analyseNow() = action {
        if (settings.current().faceGroupingEnabled) scheduler.faceIndexNow()
    }

    fun acceptDisclosureAndEnable() = action {
        settings.update { it.copy(faceDisclosureAccepted = true, faceGroupingEnabled = true) }
        schedule()
    }

    fun setEnabled(enabled: Boolean) = action {
        settings.update { it.copy(faceGroupingEnabled = enabled) }
        if (enabled) schedule() else scheduler.cancelFaceIndex()
    }

    /** Whether grouping carries on with the app closed, or only runs while it's open. */
    fun setWhileClosed(on: Boolean) = action {
        settings.update { it.copy(faceGroupingWhileClosed = on) }
        schedule()
    }

    fun setConstraints(chargingOnly: Boolean, idleOnly: Boolean) = action {
        settings.update { it.copy(faceIndexChargingOnly = chargingOnly, faceIndexIdleOnly = idleOnly) }
        schedule()
    }

    fun setIncludeInCatalog(include: Boolean) = action {
        settings.update { it.copy(includePeopleInCatalog = include, catalogDirty = it.catalogDirty || it.cloudBackupEnabled) }
    }

    fun rename(personId: Long, name: String) = action { repository.rename(personId, name) }

    fun setHidden(personId: Long, hidden: Boolean) =
        action(if (hidden) "Group hidden" else "Group shown") { repository.setHidden(personId, hidden) }

    fun merge(targetId: Long, sources: List<Long>) = action("Groups merged") { repository.merge(targetId, sources) }

    fun split(personId: Long, faceIds: Set<Long>) = action("Moved to a new group") { repository.split(personId, faceIds) }

    fun move(personId: Long, targetId: Long, faceIds: Set<Long>) = action("Moved to the chosen person") {
        repository.move(personId, targetId, faceIds)
    }

    fun removeFaces(personId: Long, faceIds: Set<Long>) =
        action("Removed from this person") { repository.removeFaces(personId, faceIds) }

    fun delete(personId: Long) = delete(listOf(personId))

    fun delete(personIds: Collection<Long>) = action(
        "${if (personIds.size == 1) "Group" else "Groups"} and face data deleted. Photos are unchanged.",
    ) {
        repository.delete(personIds)
    }

    fun deleteAllFaceData() = action("All face data deleted. Photos are unchanged.") {
        scheduler.cancelFaceIndex()
        settings.update { it.copy(faceGroupingEnabled = false) }
        repository.deleteAllFaceData()
    }

    fun regroup() = action("Groups rebuilt; your corrections were kept") { indexer.regroup() }

    /** Erases the index, including names and corrections, then analyses everything again. */
    fun rebuildIndex() = action("Rebuilding the face index") {
        repository.deleteAllFaceData()
        schedule()
    }
}
