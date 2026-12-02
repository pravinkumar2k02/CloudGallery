package app.ptgallery.ui.gallery

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.ptgallery.common.gallery.MediaSort
import app.ptgallery.common.gallery.TimelineGrouping
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.ui.common.Formats

fun MediaSort.apply(items: List<LocalMediaEntity>): List<LocalMediaEntity> =
    sort(items, { it.takenAtMs }, { it.sizeBytes }, { it.displayName }, { it.durationMs }, { it.mediaKey })

/** An order by video length falls back to newest first where there are photos too. */
fun MediaSort.forItems(items: List<LocalMediaEntity>): MediaSort =
    if (videosOnly && items.any { it.kind != MediaKind.VIDEO }) MediaSort.NEWEST else this

/** Where an item is in a grid sorted this way, for the scroll handle. */
fun MediaSort.placeOf(item: LocalMediaEntity): String = when (this) {
    MediaSort.NEWEST, MediaSort.OLDEST -> Formats.monthOf(item.takenAtMs)
    MediaSort.LARGEST, MediaSort.SMALLEST -> Formats.bytes(item.sizeBytes)
    MediaSort.NAME_A_TO_Z, MediaSort.NAME_Z_TO_A -> item.displayName.take(1).uppercase()
    MediaSort.LONGEST, MediaSort.SHORTEST -> Formats.duration(item.durationMs)
}

val MediaSort.label: String
    get() = when (this) {
        MediaSort.NEWEST -> "Newest first"
        MediaSort.OLDEST -> "Oldest first"
        MediaSort.LARGEST -> "Largest first"
        MediaSort.SMALLEST -> "Smallest first"
        MediaSort.NAME_A_TO_Z -> "Name, A to Z"
        MediaSort.NAME_Z_TO_A -> "Name, Z to A"
        MediaSort.LONGEST -> "Longest first"
        MediaSort.SHORTEST -> "Shortest first"
    }

/** The sort button: the orders to choose from and, while sorted by date, how to group. */
@Composable
fun SortMenu(
    sort: MediaSort,
    videoOrders: Boolean,
    onSort: (MediaSort) -> Unit,
    grouping: TimelineGrouping?,
    onGrouping: ((TimelineGrouping) -> Unit)?,
) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }, modifier = Modifier.testTag("sort-button")) {
        Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = "Sort")
    }
    DropdownMenu(open, onDismissRequest = { open = false }) {
        MenuHeading("Sort by")
        MediaSort.entries.filter { videoOrders || !it.videosOnly }.forEach { option ->
            Choice(option.label, option == sort, "sort-${option.name}") {
                open = false
                onSort(option)
            }
        }
        if (sort.byDate && grouping != null && onGrouping != null) {
            HorizontalDivider()
            MenuHeading("Group by")
            TimelineGrouping.entries.forEach { option ->
                Choice(option.name.lowercase().replaceFirstChar(Char::uppercase), option == grouping, "group-${option.name}") {
                    open = false
                    onGrouping(option)
                }
            }
        }
    }
}

@Composable
private fun MenuHeading(text: String) {
    Text(
        text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun Choice(label: String, chosen: Boolean, tag: String, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label) },
        onClick = onClick,
        leadingIcon = { if (chosen) Icon(Icons.Default.Check, null) else Spacer(Modifier.size(24.dp)) },
        modifier = Modifier.testTag(tag).semantics { selected = chosen },
    )
}
