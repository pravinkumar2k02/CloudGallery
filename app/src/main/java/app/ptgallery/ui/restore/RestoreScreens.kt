package app.ptgallery.ui.restore

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ptgallery.common.error.RecoveryAction
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.RestoreStatus
import app.ptgallery.data.settings.DuplicatePolicy
import app.ptgallery.ui.common.CheckRow
import app.ptgallery.ui.common.ConfirmDialog
import app.ptgallery.ui.common.EmptyState
import app.ptgallery.ui.common.ErrorCard
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.MessageEffect
import app.ptgallery.ui.common.RadioRow
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SecureScreen
import app.ptgallery.ui.viewer.VideoPlayer
import app.ptgallery.ui.viewer.ZoomableImage
import coil.compose.AsyncImage
import java.io.File

class RestoreCallbacks(
    val loadBackup: (String) -> Unit,
    val recoveryScan: (String) -> Unit,
    val toggle: (String) -> Unit,
    val select: (List<String>) -> Unit,
    val restore: (Boolean) -> Unit,
    val dismissMobile: () -> Unit,
    val export: (List<String>, Boolean, DuplicatePolicy) -> Unit,
    val deleteFromBackup: (List<String>) -> Unit,
    val clearPreviews: () -> Unit,
    val openPreview: (String) -> Unit,
    val signIn: () -> Unit,
    val messageShown: () -> Unit,
)

private enum class RestoreTab(val title: String) {
    TIMELINE("Timeline"), PHOTOS("Photos"), VIDEOS("Videos"), ALBUMS("Albums"), PEOPLE("People")
}

@Composable
fun RestoreScreen(state: RestoreUiState, callbacks: RestoreCallbacks, onBack: () -> Unit) {
    SecureScreen()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, callbacks.messageShown)
    var tab by rememberSaveable { mutableStateOf(RestoreTab.TIMELINE) }
    var group by rememberSaveable { mutableStateOf<String?>(null) }
    var exporting by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    // Deliberately not saveable: recovery secrets never go into saved instance state.
    var secret by remember { mutableStateOf("") }
    BackHandler(enabled = group != null) { group = null }

    val visible = when (tab) {
        RestoreTab.TIMELINE -> state.items
        RestoreTab.PHOTOS -> state.items.filter { it.kind == MediaKind.PHOTO }
        RestoreTab.VIDEOS -> state.items.filter { it.kind == MediaKind.VIDEO }
        RestoreTab.ALBUMS -> state.items.filter { it.album == group }
        RestoreTab.PEOPLE -> state.items.filter { it.objectId in state.people[group].orEmpty() }
    }
    val groups: List<Pair<String, Int>>? = when {
        group != null -> null
        tab == RestoreTab.ALBUMS -> state.items.groupingBy { it.album }.eachCount().toList().sortedBy { it.first }
        tab == RestoreTab.PEOPLE -> state.people.map { it.key to it.value.size }.sortedBy { it.first }
        else -> null
    }

    ScreenScaffold("Restore", onBack, snackbar) { padding ->
        if (!state.signedIn && !state.loading) {
            Box(Modifier.padding(padding)) {
                EmptyState(
                    Icons.Default.Lock, "Sign in to Telegram", "Sign in to find and download your encrypted backup.",
                    actionLabel = "Sign in", onAction = callbacks.signIn,
                )
            }
            return@ScreenScaffold
        }
        // One list for the whole screen: in landscape or with large text the controls are taller
        // than the window, so they must scroll away to reach the items below.
        LazyVerticalGrid(
            GridCells.Adaptive(112.dp),
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().testTag("restore-grid"),
            contentPadding = PaddingValues(start = 4.dp, end = 4.dp, bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            fullWidth("controls") {
                Column(Modifier.padding(horizontal = 12.dp)) {
                    state.busy?.let {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(it)
                    }
                    state.error?.let { error ->
                        // A damaged or missing index needs a recovery scan, which has its own button below.
                        val recover: (() -> Unit)? = when (error.action) {
                            RecoveryAction.SIGN_IN -> callbacks.signIn
                            RecoveryAction.RETRY -> ({ callbacks.loadBackup(secret) })
                            else -> null
                        }
                        ErrorCard(error, Modifier.padding(vertical = 4.dp).testTag("restore-error"), recover)
                    }
                    if (state.needsSecret) {
                        OutlinedTextField(
                            secret, { secret = it }, label = { Text("Backup passphrase or recovery key") },
                            singleLine = true, visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            modifier = Modifier.fillMaxWidth().testTag("restore-secret"),
                        )
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { callbacks.loadBackup(secret) }, enabled = state.busy == null,
                            modifier = Modifier.testTag("load-backup"),
                        ) { Text(if (state.needsSecret) "Unlock backup" else "Load from Telegram") }
                        OutlinedButton(onClick = { callbacks.recoveryScan(secret) }, enabled = state.busy == null) {
                            Text("Recovery scan")
                        }
                    }
                }
            }
            fullWidth("tabs") {
                SecondaryScrollableTabRow(selectedTabIndex = tab.ordinal, edgePadding = 8.dp) {
                    RestoreTab.entries.forEach {
                        Tab(it == tab, onClick = { tab = it; group = null }, text = { Text(it.title) })
                    }
                }
            }
            if (state.selection.isNotEmpty()) {
                fullWidth("selection") {
                    val chosen = state.items.filter { it.objectId in state.selection }
                    FlowRow(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { callbacks.restore(false) }, Modifier.testTag("restore-selected")) {
                            Text("Download (${state.selection.size})")
                        }
                        TextButton(
                            onClick = { exporting = true }, enabled = chosen.all { it.isReady },
                            modifier = Modifier.testTag("export-selected"),
                        ) { Text("Export…") }
                        TextButton(onClick = { deleting = true }) { Text("Delete backup…") }
                        TextButton(onClick = { callbacks.select(emptyList()) }) { Text("Clear") }
                    }
                }
            } else if (visible.isNotEmpty() && groups == null) {
                fullWidth("select-all") {
                    FlowRow(Modifier.padding(horizontal = 8.dp)) {
                        TextButton(onClick = { callbacks.select(visible.map { it.objectId }) }) { Text("Select all") }
                        if (state.items.any { it.isReady }) {
                            TextButton(onClick = callbacks.clearPreviews) { Text("Clear decrypted previews") }
                        }
                    }
                }
            }
            when {
                state.loading -> fullWidth("loading") {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }

                state.items.isEmpty() -> fullWidth("no-index") {
                    EmptyState(
                        Icons.Default.CloudDownload, "No backup index loaded",
                        "Load it from Telegram. On a new device you'll need your passphrase or recovery key.",
                        fillAndScroll = false,
                    )
                }

                groups != null -> if (groups.isEmpty()) {
                    fullWidth("no-groups") {
                        EmptyState(
                            Icons.Default.Image, "Nothing here", "This backup index has no entries in this view.",
                            fillAndScroll = false,
                        )
                    }
                } else {
                    items(groups, key = { "group:${it.first}" }, span = { GridItemSpan(maxLineSpan) }) { (name, count) ->
                        Column {
                            ListItem(
                                headlineContent = { Text(name) }, supportingContent = { Text("$count items") },
                                modifier = Modifier.combinedClickable(onClick = { group = name }),
                            )
                            HorizontalDivider()
                        }
                    }
                }

                else -> items(visible, key = { "item:${it.objectId}" }) { item ->
                    RestoreTile(
                        item, item.objectId in state.selection,
                        onClick = {
                            if (state.selection.isEmpty() && item.isReady) callbacks.openPreview(item.objectId)
                            else callbacks.toggle(item.objectId)
                        },
                        onLongClick = { callbacks.toggle(item.objectId) },
                    )
                }
            }
        }
    }

    if (state.confirmMobile) {
        ConfirmDialog(
            "Use this connection for the restore?",
            "Your network settings don't allow downloads on this connection. Downloading ${state.selection.size} " +
                "items may use a lot of mobile data, and can cost more while roaming. This applies to this restore only.",
            "Download anyway",
            onConfirm = { callbacks.restore(true) },
            onDismiss = callbacks.dismissMobile,
        )
    }
    if (exporting) {
        ExportDialog(
            count = state.selection.size,
            initialPolicy = state.duplicatePolicy,
            initialRemoveLocation = state.removeLocationDefault,
            onExport = { remove, policy -> exporting = false; callbacks.export(state.selection.toList(), remove, policy) },
            onDismiss = { exporting = false },
        )
    }
    if (deleting) {
        ConfirmDialog(
            "Delete from Telegram backup?",
            "The selected items, including their older versions, are permanently deleted from Telegram. If no copy " +
                "remains on a device, they can never be recovered.",
            "Delete permanently",
            onConfirm = { deleting = false; callbacks.deleteFromBackup(state.selection.toList()) },
            onDismiss = { deleting = false },
        )
    }
}

private fun LazyGridScope.fullWidth(key: String, content: @Composable () -> Unit) {
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }
}

@Composable
private fun RestoreTile(item: RestoreItem, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val status = when (item.job?.status) {
        null -> "In backup"
        RestoreStatus.QUEUED -> "Queued"
        RestoreStatus.DOWNLOADING -> "Downloading " + percent(item)
        RestoreStatus.VERIFYING -> "Verifying"
        RestoreStatus.DECRYPTING -> "Decrypting"
        RestoreStatus.READY -> "Ready to view"
        RestoreStatus.EXPORTED -> "Exported"
        RestoreStatus.SKIPPED_DUPLICATE -> "Already on device"
        RestoreStatus.FAILED -> ErrorText.message(item.job.errorCode) ?: "Failed"
    }
    Column(
        Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .testTag("restore-${item.objectId}")
            .semantics(mergeDescendants = true) {
                contentDescription = "${item.name}, ${Formats.dateTime(item.takenAtMs)}, $status" +
                    if (selected) ", selected" else ""
            },
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            val preview = item.job?.previewPath?.takeIf { item.isReady }?.let(::File)
            val source: Any? = preview ?: item.localUri
            if (source != null) {
                AsyncImage(source, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Icon(if (item.kind == MediaKind.VIDEO) Icons.Default.Movie else Icons.Default.Image, null)
            }
            if (item.isReady) Icon(Icons.Default.Visibility, null, Modifier.align(Alignment.BottomEnd).padding(4.dp))
            if (item.job?.status == RestoreStatus.FAILED) {
                Icon(Icons.Default.ErrorOutline, null, Modifier.align(Alignment.TopEnd).padding(4.dp), tint = MaterialTheme.colorScheme.error)
            }
            if (selected) {
                Icon(Icons.Default.CheckCircle, null, Modifier.align(Alignment.TopStart).padding(4.dp), tint = MaterialTheme.colorScheme.primary)
            }
        }
        Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        Text(status, maxLines = 2, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun percent(item: RestoreItem): String {
    val job = item.job ?: return ""
    return if (job.bytesTotal > 0) "${job.bytesDone * 100 / job.bytesTotal}%" else ""
}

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
        title = { Text("Export $count to your gallery?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Exported copies are not encrypted and other apps with media access can see them.")
                Text("If an item is already on this device:", Modifier.padding(top = 8.dp))
                RadioRow("Skip it", policy == DuplicatePolicy.SKIP, { policy = DuplicatePolicy.SKIP })
                RadioRow("Keep both", policy == DuplicatePolicy.KEEP_BOTH, { policy = DuplicatePolicy.KEEP_BOTH })
                RadioRow(
                    "Replace", policy == DuplicatePolicy.REPLACE, { policy = DuplicatePolicy.REPLACE },
                    description = "Only same-named files this app exported earlier; identical copies are skipped",
                )
                CheckRow("Remove location from exported copies", removeLocation, { removeLocation = it })
            }
        },
        confirmButton = {
            TextButton(onClick = { onExport(removeLocation, policy) }, Modifier.testTag("confirm-export")) { Text("Export") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Shows a decrypted item straight from app-private storage; nothing is published. */
@Composable
fun PreviewScreen(item: RestoreItem?, state: RestoreUiState, callbacks: RestoreCallbacks, onBack: () -> Unit) {
    SecureScreen()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, callbacks.messageShown)
    var exporting by rememberSaveable { mutableStateOf(false) }
    ScreenScaffold(
        item?.name ?: "Preview", onBack, snackbar,
        actions = { if (item?.isReady == true) TextButton(onClick = { exporting = true }) { Text("Export…") } },
    ) { padding ->
        val file = item?.job?.previewPath?.let(::File)
        if (item == null || file == null || !file.isFile) {
            Box(Modifier.padding(padding)) {
                EmptyState(Icons.Default.Image, "Preview not available", "Download the item again to preview it.")
            }
        } else {
            Box(Modifier.fillMaxSize().padding(padding).background(androidx.compose.ui.graphics.Color.Black)) {
                if (item.kind == MediaKind.PHOTO) ZoomableImage(file, item.name) else VideoPlayer(Uri.fromFile(file))
            }
        }
    }
    if (exporting && item != null) {
        ExportDialog(
            1, state.duplicatePolicy, state.removeLocationDefault,
            onExport = { remove, policy -> exporting = false; callbacks.export(listOf(item.objectId), remove, policy) },
            onDismiss = { exporting = false },
        )
    }
}
