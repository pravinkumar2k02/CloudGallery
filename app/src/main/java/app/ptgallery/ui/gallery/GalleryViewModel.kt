package app.ptgallery.ui.gallery

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.ptgallery.AppCoordinator
import app.ptgallery.backup.BackupMaintenance
import app.ptgallery.backup.BackupRepository
import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.gallery.MediaSort
import app.ptgallery.common.gallery.TimelineGrouping
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.AlbumEntity
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.media.DeleteStep
import app.ptgallery.data.media.DeviceDeleter
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.data.media.MediaScanner
import app.ptgallery.data.media.MediaSource
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.faces.PeopleRepository
import app.ptgallery.preview.PreviewLoader
import app.ptgallery.restore.RestoreEngine
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.Formats
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class GalleryUiState(
    val loading: Boolean = true,
    val items: List<LocalMediaEntity> = emptyList(),
    val albums: List<AlbumEntity> = emptyList(),
    val grouping: TimelineGrouping = TimelineGrouping.DAY,
    val access: MediaAccess = MediaAccess.FULL,
    val refreshing: Boolean = false,
    val selection: Set<String> = emptySet(),
    val message: String? = null,
    val cloudBackupEnabled: Boolean = false,
    val autoBackupBuckets: Set<String> = emptySet(),
    /** Person names per media key, for search. */
    val people: Map<String, List<String>> = emptyMap(),
    val photoSort: MediaSort = MediaSort.NEWEST,
    val videoSort: MediaSort = MediaSort.NEWEST,
    val albumSort: MediaSort = MediaSort.NEWEST,
    /** Backups with no copy on this phone; see [cloudOnlyItems]. */
    val cloud: List<LocalMediaEntity> = emptyList(),
) {
    /** Everything the Photos and Videos tabs show: the phone's files and the backups beyond them. */
    val timeline: List<LocalMediaEntity> by lazy { if (cloud.isEmpty()) items else items + cloud }

    val selected: List<LocalMediaEntity> get() = timeline.filter { it.mediaKey in selection }
}

/** Screens that remember their own sort order. */
enum class SortScope { PHOTOS, VIDEOS, ALBUMS }

/** Virtual albums that exist alongside the device's own folders. */
enum class SmartAlbum(val id: String, val title: String) {
    FAVORITES("smart:favorites", "Favorites"),
    RECENT("smart:recent", "Recently added"),
    CAMERA("smart:camera", "Camera"),
    SCREENSHOTS("smart:screenshots", "Screenshots"),
    DOWNLOADS("smart:downloads", "Downloads"),
    VIDEOS("smart:videos", "Videos");

    fun matches(item: LocalMediaEntity, nowMs: Long): Boolean = when (this) {
        FAVORITES -> item.favorite
        RECENT -> item.dateAddedSec * 1000 >= nowMs - RECENT_WINDOW_MS
        CAMERA -> item.relativePath.contains("DCIM/Camera", ignoreCase = true) || item.bucketName.equals("Camera", true)
        SCREENSHOTS -> item.relativePath.contains("Screenshots", true) || item.bucketName.contains("Screenshot", true)
        DOWNLOADS -> item.relativePath.startsWith("Download", true) || item.bucketName.equals("Download", true)
        VIDEOS -> item.kind == MediaKind.VIDEO
    }

    companion object {
        private const val RECENT_WINDOW_MS = 30L * 24 * 60 * 60 * 1000

        fun itemsOf(albumId: String, items: List<LocalMediaEntity>, nowMs: Long = System.currentTimeMillis()) =
            entries.firstOrNull { it.id == albumId }?.let { smart -> items.filter { smart.matches(it, nowMs) } }
                ?: items.filter { it.bucketId == albumId }
    }
}

@HiltViewModel
class GalleryViewModel @Inject constructor(
    private val saved: SavedStateHandle,
    private val database: PtgDatabase,
    private val repository: BackupRepository,
    private val maintenance: BackupMaintenance,
    private val scheduler: BackupScheduler,
    private val scanner: MediaScanner,
    private val media: MediaSource,
    private val deleter: DeviceDeleter,
    private val settings: SettingsStore,
    private val coordinator: AppCoordinator,
    private val previews: PreviewLoader,
    private val restore: RestoreEngine,
    cloudLibrary: CloudLibrary,
    people: PeopleRepository,
) : ViewModel() {

    private data class Local(
        val access: MediaAccess,
        val refreshing: Boolean = false,
        val message: String? = null,
    )

    private val local = MutableStateFlow(Local(media.access()))
    private val selection = saved.getStateFlow(KEY_SELECTION, ArrayList<String>())
    private val grouping = saved.getStateFlow(KEY_GROUPING, TimelineGrouping.DAY.name)

    private val names = combine(database.faces().observePeople(), people.observeFaces()) { persons, faces ->
        val named = persons.filter { !it.name.isNullOrBlank() && !it.hidden }.associate { it.personId to it.name!! }
        faces.filter { it.personId in named }
            .groupBy({ it.face.mediaKey }, { named.getValue(it.personId!!) })
            .mapValues { it.value.distinct() }
    }

    private var prefetched = emptySet<String>()

    private val cloud = cloudLibrary.observe().onEach(::prefetch)

    private val library = combine(
        database.localMedia().observeAvailable(), database.albums().observe(), settings.settings, names, cloud,
    ) { items, albums, current, personNames, backups ->
        GalleryUiState(
            loading = false, items = items, albums = albums, cloudBackupEnabled = current.cloudBackupEnabled,
            autoBackupBuckets = current.autoBackupBucketIds, people = personNames,
            photoSort = current.photoSort, videoSort = current.videoSort, albumSort = current.albumSort,
            cloud = backups,
        )
    }

    /**
     * Fetches missing thumbnails before they're scrolled to: the newest items first on any allowed
     * connection, and the rest of them on unmetered Wi-Fi.
     */
    private suspend fun prefetch(backups: List<LocalMediaEntity>) {
        val keys = backups.mapTo(HashSet()) { it.mediaKey }
        if (keys == prefetched || !settings.current().cloudBackupEnabled) return
        prefetched = keys
        val newestFirst = backups.sortedByDescending { it.takenAtMs }
        fun missing(list: List<LocalMediaEntity>) = list.filter { it.uri.isEmpty() }.mapNotNull { it.cloudObjectId }
        if (previews.prefetch(missing(newestFirst.take(PREFETCH)), missing(newestFirst.drop(PREFETCH)))) {
            scheduler.previews()
        }
    }

    /** A cloud-only tile came on screen without a thumbnail. */
    fun needPreview(item: LocalMediaEntity) {
        val objectId = item.cloudObjectId ?: return
        viewModelScope.launch { if (previews.request(objectId, retryFailureOnce = true)) scheduler.previews() }
    }

    fun brokenPreview(item: LocalMediaEntity) {
        val objectId = item.cloudObjectId ?: return
        viewModelScope.launch { previews.discard(objectId) }
    }

    /** Saves copies of cloud-only items back to this phone. Only after the user confirms. */
    fun restoreToDevice(keys: List<String>) {
        val ids = keys.filter(::isCloudKey).map(::cloudObjectIdOf)
        if (ids.isEmpty()) return
        viewModelScope.launch {
            val current = settings.current()
            restore.enqueueExport(ids, current.removeLocationOnExport, current.duplicatePolicy)
            clearSelection()
            val waits = restore.mobileConfirmationNeeded()
            // Without permission for this connection, the work waits for one the settings allow.
            scheduler.restore(allowMobile = false)
            say(
                if (waits) {
                    "Queued: it starts on Wi-Fi. To use this connection, open Backup, then Restore."
                } else {
                    "Restoring ${Formats.counted(ids.size, "item")} to this device"
                },
            )
        }
    }

    val state: StateFlow<GalleryUiState> = combine(library, local, selection, grouping) { base, ui, selected, group ->
        val known = base.timeline.mapTo(HashSet()) { it.mediaKey }
        base.copy(
            access = ui.access, refreshing = ui.refreshing, message = ui.message,
            selection = selected.filterTo(HashSet()) { it in known },
            grouping = TimelineGrouping.valueOf(group),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), GalleryUiState(access = media.access()))

    val personNames: StateFlow<List<String>> = names.map { map -> map.values.flatten().distinct().sorted() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setGrouping(value: TimelineGrouping) {
        saved[KEY_GROUPING] = value.name
    }

    fun setSort(scope: SortScope, sort: MediaSort) {
        viewModelScope.launch {
            settings.update {
                when (scope) {
                    SortScope.PHOTOS -> it.copy(photoSort = sort)
                    SortScope.VIDEOS -> it.copy(videoSort = sort)
                    SortScope.ALBUMS -> it.copy(albumSort = sort)
                }
            }
        }
    }

    fun toggle(key: String) {
        val current = selection.value
        saved[KEY_SELECTION] = ArrayList(if (key in current) current - key else current + key)
    }

    /** Selects every given item, or deselects them all if they are already selected. */
    fun toggleAll(keys: List<String>) {
        val current = selection.value.toHashSet()
        if (current.containsAll(keys)) current.removeAll(keys.toSet()) else current.addAll(keys)
        saved[KEY_SELECTION] = ArrayList(current)
    }

    fun clearSelection() {
        saved[KEY_SELECTION] = ArrayList<String>()
    }

    fun messageShown() = local.update { it.copy(message = null) }

    private fun say(message: String) = local.update { it.copy(message = message) }

    fun refresh() {
        viewModelScope.launch {
            local.update { it.copy(refreshing = true, access = media.access()) }
            try {
                coordinator.refreshLibrary()
            } finally {
                local.update { it.copy(refreshing = false, access = media.access()) }
            }
        }
    }

    /** Items from the system photo picker: add to the gallery and, if set up, back them up. */
    fun addPicked(uris: List<String>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val keys = scanner.addPicked(uris)
            if (settings.current().cloudBackupEnabled) {
                backup(keys)
            } else {
                say("Added ${Formats.counted(keys.size, "item")}. Set up encrypted backup to upload them.")
            }
        }
    }

    fun backupNow(keys: List<String>) {
        viewModelScope.launch {
            if (!settings.current().cloudBackupEnabled) {
                say("Set up encrypted backup first (Backup tab).")
                return@launch
            }
            backup(keys)
            clearSelection()
        }
    }

    private suspend fun backup(keys: List<String>) {
        val result = repository.enqueueDetailed(keys, userInitiated = true)
        if (result.queued > 0) scheduler.backupNow()
        say(
            when {
                result.skipped > 0 && result.queued > 0 ->
                    "Queued ${result.queued} for encrypted backup. ${result.skipped} skipped: over the size limit"

                result.skipped > 0 -> "${result.skipped} skipped: over the backup size limit"
                result.queued > 0 -> "Queued ${result.queued} for encrypted backup"
                else -> "Nothing new to back up (excluded items are skipped)"
            },
        )
    }

    fun setExcluded(keys: List<String>, excluded: Boolean) {
        viewModelScope.launch {
            repository.setExcluded(keys, excluded)
            clearSelection()
            say(if (excluded) "Excluded from backup" else "Included in backup again")
        }
    }

    fun setFavorite(keys: List<String>, favorite: Boolean) {
        viewModelScope.launch {
            keys.forEach { database.localMedia().setFavorite(it, favorite) }
            settings.update { it.copy(catalogDirty = it.catalogDirty || it.cloudBackupEnabled) }
        }
    }

    fun setAlbumAutoBackup(bucketId: String, enabled: Boolean, allBuckets: List<String>) {
        viewModelScope.launch {
            settings.update { current ->
                // An empty set means "all albums", so materialise it before removing one.
                val chosen = current.autoBackupBucketIds.ifEmpty { allBuckets.toSet() }
                val next = if (enabled) chosen + bucketId else chosen - bucketId
                current.copy(autoBackupBucketIds = if (next.containsAll(allBuckets)) emptySet() else next)
            }
        }
    }

    fun deleteFromBackup(keys: List<String>) {
        viewModelScope.launch {
            val (cloudKeys, localKeys) = keys.partition(::isCloudKey)
            val ids = database.localMedia().getAll(localKeys).mapNotNull { it.backupObjectId } +
                copiesOf(cloudKeys.map(::cloudObjectIdOf))
            if (ids.isEmpty()) {
                say("The selection has no backup to delete")
                return@launch
            }
            when (val result = maintenance.deleteFromBackup(ids)) {
                is Outcome.Success -> {
                    scheduler.upload(userInitiated = true)
                    clearSelection()
                    say("Deleted ${Formats.counted(result.value, "backup version")}. Device originals are unchanged.")
                }

                is Outcome.Failure -> say(ErrorText.message(result.error))
            }
        }
    }

    /** A cloud-only entry stands for every backup of that content, so all of them go with it. */
    private suspend fun copiesOf(objectIds: List<String>): List<String> {
        if (objectIds.isEmpty()) return emptyList()
        val all = database.backup().completeObjects()
        val chosen = all.filter { it.objectId in objectIds }.mapTo(HashSet()) { it.plaintextSha256 to it.plaintextSize }
        return all.filter { (it.plaintextSha256 to it.plaintextSize) in chosen }.map { it.objectId }
    }

    suspend fun deleteFromDevice(items: List<LocalMediaEntity>): DeleteStep =
        deleter.delete(items.filter { it.mediaStoreId != 0L }.map { it.uri })

    fun afterDeviceDelete(deleted: Boolean) {
        clearSelection()
        say(if (deleted) "Deleted from this device. Backups are unchanged." else "Nothing was deleted")
        refresh()
    }

    private companion object {
        const val KEY_SELECTION = "selection"
        const val KEY_GROUPING = "grouping"

        /** About the first dozen screens, fetched ahead even on mobile data if that's allowed. */
        const val PREFETCH = 200
    }
}
