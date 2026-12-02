package app.ptgallery.ui.gallery

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.core.net.toUri
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.media.DeleteStep
import app.ptgallery.data.media.MediaPermissions
import app.ptgallery.ui.LocalSystemScreens
import app.ptgallery.ui.common.ConfirmDialog
import kotlinx.coroutines.launch

object ShareIntents {
    /** Shares originals through their content URIs with a temporary read grant. */
    fun share(context: Context, items: List<LocalMediaEntity>) {
        if (items.isEmpty()) return
        val uris = ArrayList(items.map { it.uri.toUri() })
        val types = items.map { it.mimeType.substringBefore('/') }.distinct()
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]).setType(items[0].mimeType)
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                .setType(if (types.size == 1) "${types[0]}/*" else "*/*")
        }
        intent.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "Share"))
    }
}

/** Requests media access; location metadata is asked for in the same step but stays optional. */
@Composable
fun rememberMediaPermissionRequest(onResult: () -> Unit): () -> Unit {
    val systemScreens = LocalSystemScreens.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onResult() }
    return {
        systemScreens.expect()
        launcher.launch(MediaPermissions.required() + listOfNotNull(MediaPermissions.locationMetadata()))
    }
}

/** The system photo picker needs no media permission at all. */
@Composable
fun rememberPhotoPicker(onPicked: (List<String>) -> Unit): () -> Unit {
    val context = LocalContext.current
    val systemScreens = LocalSystemScreens.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PICKED)) { uris ->
        uris.forEach { uri ->
            // Keeps access across restarts so that a queued backup can still read the item.
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        onPicked(uris.map(Uri::toString))
    }
    return {
        systemScreens.expect()
        launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    }
}

/** Runs device deletion, including whatever system confirmation this Android version needs. */
@Composable
fun rememberDeviceDelete(
    delete: suspend (List<LocalMediaEntity>) -> DeleteStep,
    onFinished: (Boolean) -> Unit,
): (List<LocalMediaEntity>) -> Unit {
    val scope = rememberCoroutineScope()
    val systemScreens = LocalSystemScreens.current
    var pending by remember { mutableStateOf<Pair<List<LocalMediaEntity>, Boolean>?>(null) }
    lateinit var execute: (List<LocalMediaEntity>) -> Unit

    val confirmation = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val request = pending
        pending = null
        val approved = result.resultCode == Activity.RESULT_OK
        // Android 10 only grants access; the deletion itself is then repeated.
        if (approved && request?.second == true) execute(request.first) else onFinished(approved)
    }
    val writePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = pending
        pending = null
        if (granted && request != null) execute(request.first) else onFinished(false)
    }
    execute = { items ->
        scope.launch {
            when (val step = delete(items)) {
                is DeleteStep.Deleted -> onFinished(step.count > 0)
                DeleteStep.Failed -> onFinished(false)
                is DeleteStep.SystemConfirmation -> {
                    pending = items to step.retryAfter
                    systemScreens.expect()
                    confirmation.launch(IntentSenderRequest.Builder(step.intentSender).build())
                }

                DeleteStep.NeedsWritePermission -> {
                    pending = items to false
                    systemScreens.expect()
                    writePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
        }
    }
    return execute
}

private enum class PendingConfirm { NONE, DELETE_BACKUP, DELETE_DEVICE, RESTORE }

/**
 * Contextual actions for a selection. Deleting from the backup and deleting from the device
 * are separate commands with separate confirmations and are never combined.
 */
@Composable
fun SelectionTopBar(
    selected: List<LocalMediaEntity>,
    onClose: () -> Unit,
    onSelectAll: () -> Unit,
    onBackup: (List<String>) -> Unit,
    onFavorite: (List<String>, Boolean) -> Unit,
    onExclude: (List<String>, Boolean) -> Unit,
    onDeleteFromBackup: (List<String>) -> Unit,
    onDeleteFromDevice: (List<LocalMediaEntity>) -> Unit,
    onRestore: (List<String>) -> Unit = {},
) {
    val context = LocalContext.current
    val systemScreens = LocalSystemScreens.current
    var menu by remember { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf(PendingConfirm.NONE) }
    val keys = selected.map { it.mediaKey }
    // Most actions work on files on this phone; cloud-only items can be restored or deleted.
    val local = selected.filterNot { it.isCloudOnly }
    val localKeys = local.map { it.mediaKey }
    val cloudKeys = selected.filter { it.isCloudOnly }.map { it.mediaKey }
    TopAppBar(
        // Only the number is shown: with four actions there is no room for words on a narrow phone.
        title = {
            Text(
                "${selected.size}", maxLines = 1,
                modifier = Modifier.semantics { contentDescription = "${selected.size} selected" },
            )
        },
        navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Clear selection") } },
        actions = {
            IconButton(
                onClick = {
                    systemScreens.expect()
                    ShareIntents.share(context, local)
                },
                enabled = local.isNotEmpty(),
            ) { Icon(Icons.Default.Share, "Share") }
            IconButton(onClick = { onFavorite(localKeys, !local.all { it.favorite }) }, enabled = local.isNotEmpty()) {
                Icon(Icons.Default.Favorite, "Toggle favorite")
            }
            IconButton(
                onClick = { onBackup(localKeys) }, enabled = local.isNotEmpty(),
                modifier = Modifier.testTag("selection-backup"),
            ) { Icon(Icons.Default.CloudUpload, "Back up now") }
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More actions") }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Select all") }, onClick = { menu = false; onSelectAll() })
                if (cloudKeys.isNotEmpty()) {
                    DropdownMenuItem(
                        text = { Text("Restore to device…") },
                        onClick = { menu = false; confirm = PendingConfirm.RESTORE },
                    )
                }
                val allExcluded = local.isNotEmpty() && local.all { it.excluded }
                DropdownMenuItem(
                    text = { Text(if (allExcluded) "Include in backup" else "Exclude from backup") },
                    enabled = local.isNotEmpty(),
                    onClick = { menu = false; onExclude(localKeys, !allExcluded) },
                )
                DropdownMenuItem(
                    text = { Text("Delete only from backup…") },
                    enabled = selected.any { it.backupObjectId != null },
                    onClick = { menu = false; confirm = PendingConfirm.DELETE_BACKUP },
                )
                DropdownMenuItem(
                    text = { Text("Delete only from device…") },
                    enabled = selected.any { it.mediaStoreId != 0L },
                    onClick = { menu = false; confirm = PendingConfirm.DELETE_DEVICE },
                )
            }
        },
    )
    when (confirm) {
        PendingConfirm.NONE -> Unit
        PendingConfirm.DELETE_BACKUP -> ConfirmDialog(
            title = "Delete from Telegram backup?",
            text = "All backed-up versions of the selected items are permanently deleted from Telegram. " +
                "This can't be undone. The originals on this device are not touched.\n\n" +
                "Automatic backup uploads them again while it's on. To keep them out, exclude them from backup first." +
                if (cloudKeys.isNotEmpty()) {
                    "\n\nWarning: ${cloudKeys.size} of the selected items aren't on this device. " +
                        "Deleting them removes the only copy."
                } else {
                    ""
                },
            confirmLabel = "Delete from backup",
            onConfirm = { confirm = PendingConfirm.NONE; onDeleteFromBackup(keys) },
            onDismiss = { confirm = PendingConfirm.NONE },
        )

        PendingConfirm.RESTORE -> ConfirmDialog(
            title = "Restore to this device?",
            text = "Copies of ${cloudKeys.size} of the selected items are downloaded, decrypted and saved to " +
                "your gallery. Where other apps can see them, they are no longer encrypted.",
            confirmLabel = "Restore",
            onConfirm = { confirm = PendingConfirm.NONE; onRestore(cloudKeys) },
            onDismiss = { confirm = PendingConfirm.NONE },
        )

        PendingConfirm.DELETE_DEVICE -> {
            val unprotected = selected.count { !it.status.hasRemoteCopy }
            ConfirmDialog(
                title = "Delete from this device?",
                text = "The originals are removed from this device. Backups in Telegram are not touched." +
                    if (unprotected > 0) {
                        "\n\nWarning: $unprotected of the selected items have no backup and would be lost."
                    } else {
                        ""
                    },
                confirmLabel = "Delete from device",
                onConfirm = { confirm = PendingConfirm.NONE; onDeleteFromDevice(selected) },
                onDismiss = { confirm = PendingConfirm.NONE },
            )
        }
    }
}

private const val MAX_PICKED = 100
