package app.ptgallery.ui.restore

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ptgallery.common.gallery.BrowserSelection
import app.ptgallery.common.gallery.ItemAction
import app.ptgallery.common.gallery.ItemGesture
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.data.db.PreviewStatus
import app.ptgallery.data.settings.DuplicatePolicy
import app.ptgallery.ui.common.CheckRow
import app.ptgallery.ui.common.ConfirmDialog
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.RadioRow
import coil.compose.AsyncImage

/** What a backup grid can ask for. */
class BrowserCallbacks(
    val open: (String) -> Unit,
    val toggle: (String) -> Unit,
    val select: (List<String>) -> Unit,
    val download: (List<String>) -> Unit,
    val restoreToDevice: (List<String>, Boolean, DuplicatePolicy) -> Unit,
    val deleteFromBackup: (List<String>) -> Unit,
    val confirmMobile: () -> Unit,
    val dismissMobile: () -> Unit,
    val needPreview: (String) -> Unit,
    val retryPreview: (String) -> Unit,
    val brokenPreview: (String) -> Unit,
    val messageShown: () -> Unit,
)

fun BackupBrowserViewModel.browserCallbacks(open: (String) -> Unit) = BrowserCallbacks(
    open = open,
    toggle = ::toggle,
    select = ::select,
    download = ::download,
    restoreToDevice = ::restoreToDevice,
    deleteFromBackup = ::deleteFromBackup,
    confirmMobile = ::confirmMobile,
    dismissMobile = ::dismissMobile,
    needPreview = ::needPreview,
    retryPreview = ::retryPreview,
    brokenPreview = ::brokenPreview,
    messageShown = ::messageShown,
)

/** The tiles of a list of backed-up items, keyed so that scrolling positions are kept. */
fun LazyGridScope.backupTiles(items: List<BackupItem>, selection: Set<String>, callbacks: BrowserCallbacks) {
    items(items, key = { "item:${it.objectId}" }) { item ->
        BackupTile(item, item.objectId in selection, selection.isNotEmpty(), callbacks)
    }
}

/**
 * A tap opens the item; a long press starts selecting; while selecting, a tap or the checkbox
 * toggles. Screen readers get "Open" and "Select" as separate actions.
 */
@Composable
fun BackupTile(item: BackupItem, selected: Boolean, selecting: Boolean, callbacks: BrowserCallbacks) {
    fun act(gesture: ItemGesture) = when (BrowserSelection.resolve(gesture, selecting)) {
        ItemAction.OPEN -> callbacks.open(item.objectId)
        ItemAction.TOGGLE -> callbacks.toggle(item.objectId)
    }
    val status = backupStatusText(item)
    val kind = if (item.kind == MediaKind.VIDEO) "Video" else "Photo"
    Column(
        Modifier
            .testTag("restore-${item.objectId}")
            .combinedClickable(
                onClickLabel = if (selecting) "Toggle selection" else "Open",
                onLongClickLabel = "Select",
                onLongClick = { act(ItemGesture.LONG_PRESS) },
                onClick = { act(ItemGesture.TAP) },
            )
            .semantics(mergeDescendants = true) {
                contentDescription = "$kind, ${item.name}, ${Formats.dateTime(item.takenAtMs)}, $status"
                if (selecting) {
                    this.selected = selected
                } else {
                    customActions = listOf(
                        CustomAccessibilityAction("Select") {
                            act(ItemGesture.LONG_PRESS)
                            true
                        },
                    )
                }
            },
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            BackupImage(item, callbacks)
            if (item.kind == MediaKind.VIDEO) {
                Icon(Icons.Default.Movie, null, Modifier.align(Alignment.TopEnd).padding(4.dp), tint = Color.White)
            }
            if (selecting) {
                Checkbox(
                    checked = selected,
                    onCheckedChange = { act(ItemGesture.CHECKBOX) },
                    modifier = Modifier.align(Alignment.TopStart).testTag("check-${item.objectId}")
                        .semantics { contentDescription = "Select ${item.name}" },
                )
            }
        }
        Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        Text(
            status, maxLines = 3, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The picture of a backed-up item: from this phone, from the backup's thumbnail, or a state. */
@Composable
fun BoxScope.BackupImage(item: BackupItem, callbacks: BrowserCallbacks, showCaption: Boolean = true) {
    var localFailed by remember(item.localUri) { mutableStateOf(false) }
    when {
        item.localUri != null && !localFailed -> AsyncImage(
            item.localUri, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
            onError = { localFailed = true },
        )

        item.thumbnail != null -> {
            AsyncImage(
                item.thumbnail, null, Modifier.fillMaxSize().testTag("backup-thumbnail-${item.objectId}"),
                contentScale = ContentScale.Crop, onError = { callbacks.brokenPreview(item.objectId) },
            )
            if (showCaption && item.localUri == null) {
                Text(
                    "Preview from encrypted backup",
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.6f))
                        .padding(2.dp),
                    color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall,
                )
            }
        }

        item.remote == RemoteAvailability.MISSING -> PreviewState(Icons.Default.CloudOff, "Remote file unavailable")
        item.remote == RemoteAvailability.CORRUPTED -> PreviewState(Icons.Default.BrokenImage, "Corrupted backup")
        else -> MissingPreview(item, callbacks)
    }
}

@Composable
private fun MissingPreview(item: BackupItem, callbacks: BrowserCallbacks) {
    // Asked for once while on screen; failures wait for the user to retry.
    LaunchedEffect(item.objectId, item.preview) {
        if (item.preview == null || item.preview == PreviewStatus.READY) callbacks.needPreview(item.objectId)
    }
    val text = previewStatusText(item.preview)
    when (item.preview) {
        null, PreviewStatus.QUEUED, PreviewStatus.DOWNLOADING, PreviewStatus.DECRYPTING, PreviewStatus.READY ->
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(4.dp)) {
                CircularProgressIndicator(Modifier.size(24.dp))
                Text(text, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall)
            }

        PreviewStatus.UNAVAILABLE -> PreviewState(Icons.Default.CloudOff, text)
        PreviewStatus.CORRUPTED -> PreviewState(Icons.Default.BrokenImage, text)
        PreviewStatus.WRONG_KEY -> PreviewState(Icons.Default.Key, text)
        PreviewStatus.WAITING_NETWORK -> PreviewState(Icons.Default.WifiOff, text, "Retry") {
            callbacks.retryPreview(item.objectId)
        }

        PreviewStatus.FAILED -> PreviewState(Icons.Default.ErrorOutline, text, "Retry") {
            callbacks.retryPreview(item.objectId)
        }

        PreviewStatus.NEEDS_DOWNLOAD -> PreviewState(
            if (item.kind == MediaKind.VIDEO) Icons.Default.Movie else Icons.Default.Image, text, "Load preview",
        ) { callbacks.retryPreview(item.objectId) }
    }
}

@Composable
private fun PreviewState(icon: ImageVector, text: String, action: String? = null, onAction: () -> Unit = {}) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(4.dp)) {
        Icon(icon, contentDescription = null)
        Text(text, textAlign = TextAlign.Center, maxLines = 2, style = MaterialTheme.typography.labelSmall)
        if (action != null) TextButton(onClick = onAction) { Text(action) }
    }
}

/** Actions for the selected backups. Restoring to the device and deleting are confirmed. */
@Composable
fun BrowserSelectionBar(
    selection: Set<String>,
    onDownload: () -> Unit,
    onRestoreToDevice: () -> Unit,
    onDelete: () -> Unit,
    onClear: () -> Unit,
) {
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("selection-bar")) {
        Text("${selection.size} selected", Modifier.align(Alignment.CenterVertically).padding(horizontal = 8.dp))
        TextButton(onClick = onDownload, Modifier.testTag("restore-selected")) { Text("Download") }
        TextButton(onClick = onRestoreToDevice, Modifier.testTag("export-selected")) { Text("Restore to device…") }
        TextButton(onClick = onDelete) { Text("Delete backup…") }
        TextButton(onClick = onClear, Modifier.testTag("clear-selection")) { Text("Clear") }
    }
}

/** The confirmations every backup browser uses. */
@Composable
fun BrowserDialogs(
    state: BrowserUiState,
    restoring: List<String>,
    deleting: List<String>,
    callbacks: BrowserCallbacks,
    onDone: () -> Unit,
) {
    if (state.confirmMobile) {
        ConfirmDialog(
            "Use this connection for the restore?",
            "Your network settings don't allow downloads on this connection. This may use a lot of mobile data, and " +
                "can cost more while roaming. It applies to this download only.",
            "Download anyway",
            onConfirm = callbacks.confirmMobile,
            onDismiss = callbacks.dismissMobile,
        )
    }
    if (restoring.isNotEmpty()) {
        ExportDialog(
            count = restoring.size,
            initialPolicy = state.duplicatePolicy,
            initialRemoveLocation = state.removeLocationDefault,
            onExport = { remove, policy ->
                onDone()
                callbacks.restoreToDevice(restoring, remove, policy)
            },
            onDismiss = onDone,
        )
    }
    if (deleting.isNotEmpty()) {
        ConfirmDialog(
            "Delete from Telegram backup?",
            "The selected items, including their older versions, are permanently deleted from Telegram. If no copy " +
                "remains on a device, they can never be recovered.\n\nWhile automatic backup is on, it uploads any " +
                "still on this phone again. To keep them out, exclude them from backup first.",
            "Delete permanently",
            onConfirm = {
                onDone()
                callbacks.deleteFromBackup(deleting)
            },
            onDismiss = onDone,
        )
    }
}

/** "Restore to device": the only way decrypted copies leave private storage. */
@Composable
fun ExportDialog(
    count: Int,
    initialPolicy: DuplicatePolicy,
    initialRemoveLocation: Boolean,
    onExport: (Boolean, DuplicatePolicy) -> Unit,
    onDismiss: () -> Unit,
) {
    var policy by rememberSaveable { mutableStateOf(initialPolicy) }
    var removeLocation by rememberSaveable { mutableStateOf(initialRemoveLocation) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Restore $count to this device?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Restored copies are saved to your gallery without encryption, where other apps with media access can see them.")
                Text("If an item is already on this device:", Modifier.padding(top = 8.dp))
                RadioRow("Skip it", policy == DuplicatePolicy.SKIP, { policy = DuplicatePolicy.SKIP })
                RadioRow("Keep both", policy == DuplicatePolicy.KEEP_BOTH, { policy = DuplicatePolicy.KEEP_BOTH })
                RadioRow(
                    "Replace", policy == DuplicatePolicy.REPLACE, { policy = DuplicatePolicy.REPLACE },
                    description = "Only same-named files this app exported earlier; identical copies are skipped",
                )
                CheckRow("Remove location from restored copies", removeLocation, { removeLocation = it })
            }
        },
        confirmButton = {
            TextButton(onClick = { onExport(removeLocation, policy) }, Modifier.testTag("confirm-export")) {
                Text("Restore")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
