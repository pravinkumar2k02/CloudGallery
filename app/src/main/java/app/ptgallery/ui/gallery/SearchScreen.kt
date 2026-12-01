package app.ptgallery.ui.gallery

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.ptgallery.common.gallery.BackupFilter
import app.ptgallery.common.gallery.SearchCriteria
import app.ptgallery.common.gallery.SearchEngine
import app.ptgallery.common.gallery.SearchableMedia
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.ui.common.EmptyState
import app.ptgallery.ui.common.ScreenScaffold
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

private enum class DurationFilter(val label: String, val min: Long?, val max: Long?) {
    ANY("Any length", null, null),
    SHORT("Under 30 s", null, 30_000),
    MEDIUM("30 s to 5 min", 30_000, 5 * 60_000),
    LONG("Over 5 min", 5 * 60_000, null),
}

private val CriteriaSaver = Saver<SearchCriteria, ArrayList<String>>(
    save = {
        arrayListOf(
            it.text, it.person.orEmpty(), it.albumId.orEmpty(), it.folder.orEmpty(), it.kind?.name.orEmpty(),
            it.from?.toString().orEmpty(), it.to?.toString().orEmpty(), it.favoritesOnly.toString(), it.backup.name,
            it.minDurationMs?.toString().orEmpty(), it.maxDurationMs?.toString().orEmpty(),
        )
    },
    restore = { v ->
        fun text(i: Int) = v[i].ifEmpty { null }
        SearchCriteria(
            v[0], text(1), text(2), text(3), text(4)?.let(MediaKind::valueOf), text(5)?.let(LocalDate::parse),
            text(6)?.let(LocalDate::parse), v[7].toBoolean(), BackupFilter.valueOf(v[8]), text(9)?.toLong(),
            text(10)?.toLong(),
        )
    },
)

fun LocalMediaEntity.toSearchable(personNames: List<String>) = SearchableMedia(
    mediaKey, displayName, kind, takenAtMs, bucketId, bucketName, relativePath, favorite, status, durationMs, personNames,
)

/** Local metadata search. The filters below are the complete list of what can be searched. */
@Composable
fun SearchScreen(
    state: GalleryUiState,
    personNames: List<String>,
    callbacks: GalleryCallbacks,
    onResults: (List<String>) -> Unit,
    onBack: () -> Unit,
) {
    var criteria by rememberSaveable(stateSaver = CriteriaSaver) { mutableStateOf(SearchCriteria()) }
    var pickingDates by rememberSaveable { mutableStateOf(false) }
    val results = remember(state.items, state.people, criteria) {
        if (criteria.isEmpty) {
            emptyList()
        } else {
            val zone = ZoneId.systemDefault()
            state.items.filter {
                SearchEngine.matches(it.toSearchable(state.people[it.mediaKey].orEmpty()), criteria, zone)
            }
        }
    }
    ScreenScaffold("Search", onBack, showSettings = true) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            OutlinedTextField(
                criteria.text, { criteria = criteria.copy(text = it) },
                label = { Text("File name, album, folder or person") }, singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, null) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("search-field"),
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    criteria.kind == MediaKind.PHOTO,
                    { criteria = criteria.copy(kind = if (criteria.kind == MediaKind.PHOTO) null else MediaKind.PHOTO) },
                    { Text("Photos") },
                )
                FilterChip(
                    criteria.kind == MediaKind.VIDEO,
                    { criteria = criteria.copy(kind = if (criteria.kind == MediaKind.VIDEO) null else MediaKind.VIDEO) },
                    { Text("Videos") },
                )
                FilterChip(
                    criteria.favoritesOnly, { criteria = criteria.copy(favoritesOnly = !criteria.favoritesOnly) },
                    { Text("Favorites") },
                )
                MenuChip(
                    if (criteria.backup == BackupFilter.ANY) "Backup status" else criteria.backup.label(),
                    criteria.backup != BackupFilter.ANY,
                    BackupFilter.entries.map { it.label() to { criteria = criteria.copy(backup = it) } },
                )
                MenuChip(
                    criteria.person ?: "Person", criteria.person != null,
                    listOf<Pair<String, () -> Unit>>("Anyone" to { criteria = criteria.copy(person = null) }) +
                        personNames.map { name -> name to { criteria = criteria.copy(person = name) } },
                )
                MenuChip(
                    state.albums.firstOrNull { it.bucketId == criteria.albumId }?.name ?: "Album", criteria.albumId != null,
                    listOf<Pair<String, () -> Unit>>("Any album" to { criteria = criteria.copy(albumId = null) }) +
                        state.albums.map { album -> album.name to { criteria = criteria.copy(albumId = album.bucketId) } },
                )
                MenuChip(
                    criteria.folder ?: "Folder", criteria.folder != null,
                    listOf<Pair<String, () -> Unit>>("Any folder" to { criteria = criteria.copy(folder = null) }) +
                        state.albums.map { it.relativePath }.distinct().sorted()
                            .map { path -> path to { criteria = criteria.copy(folder = path) } },
                )
                FilterChip(
                    criteria.from != null || criteria.to != null, { pickingDates = true },
                    {
                        Text(
                            if (criteria.from == null && criteria.to == null) {
                                "Date range"
                            } else {
                                "${criteria.from ?: "…"} to ${criteria.to ?: "…"}"
                            },
                        )
                    },
                )
                val duration = DurationFilter.entries.firstOrNull {
                    it.min == criteria.minDurationMs && it.max == criteria.maxDurationMs
                } ?: DurationFilter.ANY
                MenuChip(
                    if (duration == DurationFilter.ANY) "Video length" else duration.label, duration != DurationFilter.ANY,
                    DurationFilter.entries.map {
                        it.label to { criteria = criteria.copy(minDurationMs = it.min, maxDurationMs = it.max) }
                    },
                )
                if (!criteria.isEmpty) TextButton(onClick = { criteria = SearchCriteria() }) { Text("Clear") }
            }
            Box(Modifier.fillMaxSize()) {
                when {
                    criteria.isEmpty -> EmptyState(
                        Icons.Default.Search, "Search your library",
                        "Search by person name, album, folder, media type, date, favorite, backup status or video length.",
                    )

                    results.isEmpty() -> EmptyState(Icons.Default.Search, "No matches", "Try fewer filters.")
                    else -> MediaGrid(
                        results, null, state.selection,
                        onOpen = { onResults(results.map { r -> r.mediaKey }); callbacks.open(it) },
                        onToggle = callbacks.toggle, onToggleAll = callbacks.toggleAll,
                    )
                }
            }
        }
    }
    if (pickingDates) {
        val picker = rememberDateRangePickerState()
        fun date(ms: Long?) = ms?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }
        DatePickerDialog(
            onDismissRequest = { pickingDates = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        val from = date(picker.selectedStartDateMillis)
                        criteria = criteria.copy(from = from, to = date(picker.selectedEndDateMillis) ?: from)
                        pickingDates = false
                    },
                ) { Text("Apply") }
            },
            dismissButton = {
                TextButton(onClick = { criteria = criteria.copy(from = null, to = null); pickingDates = false }) {
                    Text("Any date")
                }
            },
        ) { DateRangePicker(picker, Modifier.weight(1f, fill = false)) }
    }
}

private fun BackupFilter.label() = when (this) {
    BackupFilter.ANY -> "Any status"
    BackupFilter.BACKED_UP -> "Backed up"
    BackupFilter.NOT_BACKED_UP -> "Not backed up"
    BackupFilter.PENDING -> "Pending"
    BackupFilter.FAILED -> "Failed"
}

@Composable
private fun MenuChip(label: String, active: Boolean, options: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(active, { open = true }, { Text(label) }, trailingIcon = { Icon(Icons.Default.ArrowDropDown, null) })
        DropdownMenu(open, onDismissRequest = { open = false }) {
            options.forEach { (text, select) -> DropdownMenuItem(text = { Text(text) }, onClick = { open = false; select() }) }
        }
    }
}
