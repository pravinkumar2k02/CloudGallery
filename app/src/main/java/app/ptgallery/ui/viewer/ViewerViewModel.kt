package app.ptgallery.ui.viewer

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.common.gallery.MediaSort
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.restore.RestoreEngine
import app.ptgallery.ui.gallery.SmartAlbum
import app.ptgallery.ui.gallery.apply
import app.ptgallery.ui.gallery.forItems
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The most recent search result order, so the viewer can swipe through it. */
@Singleton
class ViewerPlaylist @Inject constructor() {
    var keys: List<String> = emptyList()
}

data class MediaDetail(
    val item: LocalMediaEntity,
    val backup: BackupObjectEntity?,
    val encryptedBytes: Long,
    val peopleNames: List<String>,
    val faceCount: Int,
)

data class ViewerUiState(
    val loading: Boolean = true,
    val items: List<LocalMediaEntity> = emptyList(),
    val detail: MediaDetail? = null,
    val message: String? = null,
)

@HiltViewModel
class ViewerViewModel @Inject constructor(
    private val saved: SavedStateHandle,
    private val database: PtgDatabase,
    private val restore: RestoreEngine,
    private val scheduler: BackupScheduler,
    playlist: ViewerPlaylist,
    settings: SettingsStore,
) : ViewModel() {

    val startKey: String = saved.get<String>("key").orEmpty()
    private val scope: String = saved.get<String>("scope") ?: "all"
    private val argument: String = saved.get<String>("arg").orEmpty()
    private val current = saved.getStateFlow("current", startKey)
    private val message = MutableStateFlow<String?>(null)
    private val searchKeys = playlist.keys

    private val personRefs = database.faces().observeRefs()

    /** The order of the grid the viewer was opened from, so swiping follows it. */
    private val order = settings.settings.map {
        when (scope) {
            "all" -> it.photoSort
            "videos" -> it.videoSort
            "album" -> it.albumSort
            else -> MediaSort.NEWEST
        }
    }.distinctUntilChanged()

    private val items = combine(database.localMedia().observeAvailable(), personRefs, order) { all, refs, sort ->
        fun sorted(list: List<LocalMediaEntity>) = sort.forItems(list).apply(list)
        when (scope) {
            "videos" -> sorted(all.filter { it.kind == MediaKind.VIDEO })
            "album" -> sorted(SmartAlbum.itemsOf(argument, all))
            "person" -> {
                val keys = refs.filter { it.personId == argument.toLongOrNull() }.mapTo(HashSet()) { it.mediaKey }
                all.filter { it.mediaKey in keys }
            }

            // Search results keep the order they were shown in.
            "search" -> {
                val byKey = all.associateBy { it.mediaKey }
                searchKeys.mapNotNull(byKey::get).ifEmpty { all }
            }

            else -> sorted(all)
        }
    }

    private val detail = current.flatMapLatest { key ->
        combine(database.localMedia().observe(key), personRefs, database.faces().observePeople()) { item, refs, people ->
            Triple(item, refs.filter { it.mediaKey == key }, people)
        }.flatMapLatest { (item, refs, people) ->
            flow {
                if (item == null) {
                    emit(null)
                    return@flow
                }
                val backup = item.backupObjectId?.let { database.backup().getObject(it) }
                val bytes = backup?.let { o -> database.backup().parts(o.objectId).sumOf { it.ciphertextSize } } ?: 0
                val ids = refs.mapNotNull { it.personId }.toSet()
                val names = people.filter { it.personId in ids }.map { it.name?.takeIf(String::isNotBlank) ?: "Unnamed person" }
                emit(MediaDetail(item, backup, bytes, names, refs.size))
            }
        }
    }

    val state: StateFlow<ViewerUiState> = combine(items, detail, message) { list, info, text ->
        ViewerUiState(loading = false, items = list, detail = info, message = text)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ViewerUiState())

    fun onPageChanged(key: String) {
        saved["current"] = key
    }

    val currentKey: String get() = current.value

    fun messageShown() {
        message.value = null
    }

    /** Downloads and decrypts a copy into private storage; exporting is a separate step. */
    fun restoreCopy(objectId: String) {
        viewModelScope.launch {
            restore.enqueue(listOf(objectId))
            if (restore.requireNetwork(false) != null) {
                message.value = "Queued. Open Restore to allow mobile data or wait for Wi-Fi."
            } else {
                scheduler.restore(allowMobile = false)
                message.value = "Restoring. Find it under Backup, then Restore."
            }
        }
    }
}
