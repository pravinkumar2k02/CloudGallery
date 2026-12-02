package app.ptgallery.ui.gallery

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DoNotDisturbOn
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MobileOff
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.ptgallery.common.gallery.TimelineGrouper
import app.ptgallery.common.gallery.TimelineGrouping
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.Formats
import coil.compose.AsyncImage
import coil.request.ImageRequest
import java.time.ZoneId

/**
 * A lazy, adaptive grid with optional date sections. Columns follow the window width, so
 * the same layout works on phones, foldables and tablets.
 */
@Composable
fun MediaGrid(
    items: List<LocalMediaEntity>,
    grouping: TimelineGrouping?,
    selection: Set<String>,
    onOpen: (LocalMediaEntity) -> Unit,
    onToggle: (String) -> Unit,
    onToggleAll: (List<String>) -> Unit,
    modifier: Modifier = Modifier,
    state: LazyGridState = rememberLazyGridState(),
    contentPadding: PaddingValues = PaddingValues(),
    header: (@Composable () -> Unit)? = null,
    /** Shows each file's size on its tile, for grids sorted by size. */
    showSize: Boolean = false,
    onNeedPreview: (LocalMediaEntity) -> Unit = {},
    onBrokenPreview: (LocalMediaEntity) -> Unit = {},
    /** What the fast scroll handle shows for an item; by default its month. */
    scrollLabel: (LocalMediaEntity) -> String = { Formats.monthOf(it.takenAtMs) },
) {
    val sections = remember(items, grouping) {
        grouping?.let { TimelineGrouper.group(items, it, ZoneId.systemDefault()) { item -> item.takenAtMs } }
    }
    val selecting = selection.isNotEmpty()
    val tile: @Composable (LocalMediaEntity) -> Unit = {
        MediaTile(it, it.mediaKey in selection, selecting, showSize, onOpen, onToggle, onNeedPreview, onBrokenPreview)
    }
    // The item behind each grid position, headings included, so the scroll handle can name it.
    val positions = remember(items, sections, header != null) {
        buildList {
            if (header != null) add(items.firstOrNull())
            if (sections == null) {
                addAll(items)
            } else {
                sections.forEach {
                    add(it.items.firstOrNull())
                    addAll(it.items)
                }
            }
        }
    }
    Box(modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 104.dp),
            state = state,
            modifier = Modifier.fillMaxSize().testTag("media-grid"),
            contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (header != null) item(key = "header", span = { GridItemSpan(maxLineSpan) }) { header() }
            if (sections == null) {
                items(items, key = { it.mediaKey }) { tile(it) }
            } else {
                sections.forEach { section ->
                    item(key = "s:${section.start}", span = { GridItemSpan(maxLineSpan) }) {
                        val title = Formats.sectionTitle(section.start, grouping!!)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                            if (selecting) {
                                TextButton(onClick = { onToggleAll(section.items.map { it.mediaKey }) }) {
                                    val all = section.items.all { it.mediaKey in selection }
                                    Text(if (all) "Deselect all" else "Select all")
                                }
                            }
                        }
                    }
                    items(section.items, key = { it.mediaKey }) { tile(it) }
                }
            }
        }
        FastScroller(
            state, { index -> positions.getOrNull(index)?.let(scrollLabel) },
            Modifier.matchParentSize().padding(vertical = 8.dp),
        )
    }
}

private data class Badge(val icon: ImageVector, val label: String)

/** Cloud-only items carry a symbol and no words: a crossed-out phone if deleted from this one. */
private fun badgeFor(item: LocalMediaEntity): Badge? = when {
    item.isCloudOnly && item.availability == LocalAvailability.DELETED ->
        Badge(Icons.Default.MobileOff, "Deleted from this device, kept in backup")

    item.isCloudOnly -> Badge(Icons.Default.Cloud, "In backup, not on this device")
    item.excluded -> Badge(Icons.Default.Block, "Excluded from backup")
    item.status == BackupStatus.SKIPPED_SIZE_LIMIT -> Badge(Icons.Default.DoNotDisturbOn, ErrorText.status(item.status))
    item.status == BackupStatus.SIZE_UNKNOWN -> Badge(Icons.Default.Warning, ErrorText.status(item.status))
    item.status.hasRemoteCopy -> Badge(Icons.Default.CloudDone, ErrorText.status(item.status))
    item.status.isActive -> Badge(Icons.Default.CloudUpload, ErrorText.status(item.status))
    item.status.isFailed -> Badge(Icons.Default.ErrorOutline, ErrorText.status(item.status))
    item.status == BackupStatus.PAUSED -> Badge(Icons.Default.Pause, ErrorText.status(item.status))
    item.status == BackupStatus.QUEUED || item.status.isWaiting -> Badge(Icons.Default.Schedule, ErrorText.status(item.status))
    item.status == BackupStatus.REMOTE_DELETED -> Badge(Icons.Default.CloudOff, ErrorText.status(item.status))
    else -> null
}

@Composable
private fun MediaTile(
    item: LocalMediaEntity,
    selected: Boolean,
    selecting: Boolean,
    showSize: Boolean,
    onOpen: (LocalMediaEntity) -> Unit,
    onToggle: (String) -> Unit,
    onNeedPreview: (LocalMediaEntity) -> Unit,
    onBrokenPreview: (LocalMediaEntity) -> Unit,
) {
    val badge = badgeFor(item)
    val description = buildString {
        append(if (item.kind == MediaKind.VIDEO) "Video, ${Formats.duration(item.durationMs)}, " else "Photo, ")
        append(Formats.dateTime(item.takenAtMs))
        if (showSize) append(", ${Formats.bytes(item.sizeBytes)}")
        if (item.favorite) append(", favorite")
        append(", ")
        append(badge?.label ?: "Not backed up")
    }
    Box(
        Modifier
            .aspectRatio(1f)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .testTag("tile-${item.mediaKey}")
            .combinedClickable(
                onClickLabel = if (selecting) "Toggle selection" else "Open",
                onLongClickLabel = "Select",
                onLongClick = { onToggle(item.mediaKey) },
                onClick = { if (selecting) onToggle(item.mediaKey) else onOpen(item) },
            )
            .semantics(mergeDescendants = true) {
                contentDescription = description
                if (selecting) this.selected = selected
            },
    ) {
        val context = LocalContext.current
        if (item.isCloudOnly && item.uri.isEmpty()) {
            // The thumbnail is still on its way from the encrypted backup.
            LaunchedEffect(item.mediaKey) { onNeedPreview(item) }
            Icon(
                if (item.kind == MediaKind.VIDEO) Icons.Default.Movie else Icons.Default.Image,
                contentDescription = null, Modifier.align(Alignment.Center).size(32.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            )
        } else {
            AsyncImage(
                model = remember(item.uri, item.dateModifiedSec) {
                    ImageRequest.Builder(context).data(item.uri)
                        .memoryCacheKey("${item.uri}@${item.dateModifiedSec}").size(THUMBNAIL_PX).build()
                },
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onError = { if (item.isCloudOnly) onBrokenPreview(item) },
                modifier = Modifier.fillMaxSize().padding(if (selected) 10.dp else 0.dp)
                    .clip(RoundedCornerShape(if (selected) 12.dp else 0.dp)),
            )
        }
        if (item.kind == MediaKind.VIDEO) {
            Row(
                Modifier.align(Alignment.TopEnd).padding(4.dp).clip(RoundedCornerShape(8.dp)).background(Scrim)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.PlayArrow, null, Modifier.size(14.dp), tint = Color.White)
                Text(Formats.duration(item.durationMs), color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
        }
        // Between the corner icons, so neither covers it.
        if (showSize && item.sizeBytes >= 0) {
            Text(
                Formats.bytes(item.sizeBytes), color = Color.White, style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp)
                    .background(Scrim, RoundedCornerShape(8.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        if (item.favorite) TileIcon(Icons.Default.Favorite, Modifier.align(Alignment.BottomStart))
        if (badge != null) TileIcon(badge.icon, Modifier.align(Alignment.BottomEnd))
        if (selecting) {
            Icon(
                if (selected) Icons.Default.CheckCircle else Icons.Outlined.Circle,
                contentDescription = null,
                modifier = Modifier.align(Alignment.TopStart).padding(4.dp).size(24.dp)
                    .background(if (selected) Color.White else Color.Transparent, CircleShape),
                tint = if (selected) MaterialTheme.colorScheme.primary else Color.White,
            )
        }
    }
}

@Composable
private fun TileIcon(icon: ImageVector, modifier: Modifier) {
    Box(modifier.padding(4.dp).background(Scrim, CircleShape).padding(3.dp)) {
        Icon(icon, contentDescription = null, Modifier.size(14.dp), tint = Color.White)
    }
}

private val Scrim = Color.Black.copy(alpha = 0.55f)
private const val THUMBNAIL_PX = 320
