package app.ptgallery.ui.viewer

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MobileOff
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.ui.LocalSystemScreens
import app.ptgallery.ui.common.ConfirmDialog
import app.ptgallery.ui.common.EmptyState
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.LabelValue
import app.ptgallery.ui.common.LocalOpenSettings
import app.ptgallery.ui.common.MessageEffect
import app.ptgallery.ui.common.SectionTitle
import app.ptgallery.ui.gallery.GalleryViewModel
import app.ptgallery.ui.gallery.ShareIntents
import app.ptgallery.ui.gallery.cloudObjectId
import app.ptgallery.ui.gallery.isCloudOnly
import app.ptgallery.ui.gallery.rememberDeviceDelete
import coil.compose.AsyncImage

private enum class ViewerConfirm { NONE, DELETE_BACKUP, DELETE_DEVICE }

@Composable
fun ViewerScreen(
    viewModel: ViewerViewModel,
    state: ViewerUiState,
    gallery: GalleryViewModel,
    galleryMessage: String?,
    onBack: () -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, viewModel::messageShown)
    MessageEffect(galleryMessage, snackbar, gallery::messageShown)

    if (state.loading) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    if (state.items.isEmpty()) {
        EmptyState(Icons.Default.BrokenImage, "Nothing to show", "These items are no longer available.", actionLabel = "Back", onAction = onBack)
        return
    }

    // The page count and the page keys must always come from the same list. The pager is composed
    // later than this function (inside the Scaffold), so lambdas holding the list itself could pair
    // a new count with old keys, which crashed when a photo or video arrived while viewing.
    val pages by rememberUpdatedState(state.items)
    val initial = remember { state.items.indexOfFirst { it.mediaKey == viewModel.currentKey }.coerceAtLeast(0) }
    val pager = rememberPagerState(initialPage = initial) { pages.size }
    var shown by remember { mutableStateOf<LocalMediaEntity?>(null) }
    LaunchedEffect(pager.currentPage, state.items) {
        val last = shown
        if (last != null && state.items.none { it.mediaKey == last.mediaKey }) {
            // Restoring an item, or deleting it from the phone, gives it a new key and perhaps a
            // new place in the order: stay with it.
            val moved = state.items.indexOfFirst { it.isSameAs(last) }
            if (moved >= 0 && moved != pager.currentPage) {
                shown = state.items[moved]
                pager.scrollToPage(moved)
                return@LaunchedEffect
            }
        }
        state.items.getOrNull(pager.currentPage)?.let {
            shown = it
            viewModel.onPageChanged(it.mediaKey)
        }
    }
    var chrome by rememberSaveable { mutableStateOf(true) }
    var info by rememberSaveable { mutableStateOf(false) }
    val item = state.items.getOrNull(pager.currentPage)
    val brightness = rememberVideoBrightness()

    ImmersiveSystemBars(showBars = chrome || info)

    // No insets from the frame, so its padding is zero: the video controls and bars handle the
    // insets themselves.
    Scaffold(
        containerColor = Color.Black,
        snackbarHost = { SnackbarHost(snackbar, Modifier.navigationBarsPadding()) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { framePadding ->
        Box(Modifier.fillMaxSize().padding(framePadding)) {
            HorizontalPager(pager, Modifier.fillMaxSize(), key = { pages.getOrNull(it)?.mediaKey ?: it }) { page ->
                val media = pages.getOrNull(page) ?: return@HorizontalPager
                val backedUpOnly = media.cloudObjectId
                if (backedUpOnly != null) {
                    CloudPage(
                        viewModel, media, backedUpOnly, active = page == pager.settledPage, brightness,
                        onTap = { chrome = !chrome }, onControlsVisible = { chrome = it },
                    )
                } else if (media.kind == MediaKind.PHOTO) {
                    ZoomableImage(media.uri, "Photo taken ${Formats.dateTime(media.takenAtMs)}") { chrome = !chrome }
                } else if (page == pager.settledPage) {
                    // The viewer's top bar and the system bars follow the video controls.
                    VideoPlayer(media.uri.toUri(), brightness = brightness) { chrome = it }
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        AsyncImage(media.uri, contentDescription = null, Modifier.fillMaxSize())
                        Icon(Icons.Default.PlayCircle, "Video", tint = Color.White)
                    }
                }
            }
            if (item != null && chrome && item.isCloudOnly) {
                CloudViewerBar(gallery, item, onBack) { info = true }
            } else if (item != null && chrome) {
                ViewerBar(viewModel, state, gallery, item, onBack) { info = true }
                if (item.kind == MediaKind.PHOTO) {
                    val status = if (item.status.hasRemoteCopy) "Backed up, encrypted with AES-256-GCM" else ErrorText.status(item.status)
                    Text(
                        status, color = Color.White,
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.5f))
                            .navigationBarsPadding().padding(12.dp),
                    )
                }
            }
        }
    }
    if (info) {
        ModalBottomSheet(onDismissRequest = { info = false }) { InfoPanel(state.detail) }
    }
}

/** The same photo or video under another key: linked to the same backup, or the same file by name and size. */
private fun LocalMediaEntity.isSameAs(other: LocalMediaEntity): Boolean =
    (backupObjectId != null && backupObjectId == other.backupObjectId) ||
        ((isCloudOnly || other.isCloudOnly) && sizeBytes == other.sizeBytes && displayName == other.displayName)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ViewerBar(
    viewModel: ViewerViewModel,
    state: ViewerUiState,
    gallery: GalleryViewModel,
    item: LocalMediaEntity,
    onBack: () -> Unit,
    onInfo: () -> Unit,
) {
    val context = LocalContext.current
    val systemScreens = LocalSystemScreens.current
    val openSettings = LocalOpenSettings.current
    var menu by remember { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf(ViewerConfirm.NONE) }
    val deleteFromDevice = rememberDeviceDelete(gallery::deleteFromDevice, gallery::afterDeviceDelete)
    ViewerTopBar(
        onBack,
        actions = {
            IconButton(onClick = { gallery.setFavorite(listOf(item.mediaKey), !item.favorite) }) {
                Icon(
                    if (item.favorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    if (item.favorite) "Remove favorite" else "Add favorite",
                )
            }
            IconButton(
                onClick = {
                    systemScreens.expect()
                    ShareIntents.share(context, listOf(item))
                },
            ) { Icon(Icons.Default.Share, "Share") }
            IconButton(onClick = onInfo) { Icon(Icons.Default.Info, "Details") }
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More actions") }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Back up now") }, onClick = { menu = false; gallery.backupNow(listOf(item.mediaKey)) })
                DropdownMenuItem(
                    text = { Text(if (item.excluded) "Include in backup" else "Exclude from backup") },
                    onClick = { menu = false; gallery.setExcluded(listOf(item.mediaKey), !item.excluded) },
                )
                val backup = state.detail?.backup
                DropdownMenuItem(
                    text = { Text("Restore a copy") },
                    enabled = backup != null && item.status.hasRemoteCopy,
                    onClick = { menu = false; backup?.let { viewModel.restoreCopy(it.objectId) } },
                )
                DropdownMenuItem(
                    text = { Text("Delete only from backup…") },
                    enabled = item.backupObjectId != null,
                    onClick = { menu = false; confirm = ViewerConfirm.DELETE_BACKUP },
                )
                DropdownMenuItem(
                    text = { Text("Delete only from device…") },
                    enabled = item.mediaStoreId != 0L,
                    onClick = { menu = false; confirm = ViewerConfirm.DELETE_DEVICE },
                )
                if (openSettings != null) {
                    DropdownMenuItem(text = { Text("Settings") }, onClick = { menu = false; openSettings() })
                }
            }
        },
    )
    when (confirm) {
        ViewerConfirm.NONE -> Unit
        ViewerConfirm.DELETE_BACKUP -> ConfirmDialog(
            "Delete from Telegram backup?",
            "All backed-up versions of this item are permanently deleted from Telegram. The original on this " +
                "device is not touched.\n\nAutomatic backup uploads it again while it's on. To keep it out, " +
                "exclude it from backup first.",
            "Delete from backup",
            onConfirm = { confirm = ViewerConfirm.NONE; gallery.deleteFromBackup(listOf(item.mediaKey)) },
            onDismiss = { confirm = ViewerConfirm.NONE },
        )

        ViewerConfirm.DELETE_DEVICE -> ConfirmDialog(
            "Delete from this device?",
            "The original is removed from this device. Backups in Telegram are not touched." +
                if (!item.status.hasRemoteCopy) "\n\nWarning: this item has no backup and would be lost." else "",
            "Delete from device",
            onConfirm = { confirm = ViewerConfirm.NONE; deleteFromDevice(listOf(item)) },
            onDismiss = { confirm = ViewerConfirm.NONE },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ViewerTopBar(onBack: () -> Unit, title: @Composable () -> Unit = {}, actions: @Composable RowScope.() -> Unit) {
    TopAppBar(
        title = title,
        // A soft fade rather than a solid strip across the picture.
        modifier = Modifier.background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent))),
        // Room for the status bar even while it's hidden, so the bar doesn't jump when it returns.
        windowInsets = WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent, navigationIconContentColor = Color.White,
            titleContentColor = Color.White, actionIconContentColor = Color.White,
        ),
        navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        actions = actions,
    )
}

/** For an item that is only in the backup: it can be saved back to the phone or deleted for good. */
@Composable
private fun CloudViewerBar(gallery: GalleryViewModel, item: LocalMediaEntity, onBack: () -> Unit, onInfo: () -> Unit) {
    val openSettings = LocalOpenSettings.current
    var menu by remember { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf(ViewerConfirm.NONE) }
    var restoring by rememberSaveable { mutableStateOf(false) }
    ViewerTopBar(
        onBack,
        title = {
            val deleted = item.availability == LocalAvailability.DELETED
            Icon(
                if (deleted) Icons.Default.MobileOff else Icons.Default.Cloud,
                if (deleted) "Deleted from this device, kept in backup" else "In backup, not on this device",
            )
        },
        actions = {
            IconButton(onClick = { restoring = true }) { Icon(Icons.Default.Download, "Restore to device") }
            IconButton(onClick = onInfo) { Icon(Icons.Default.Info, "Details") }
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More actions") }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Delete from backup…") },
                    onClick = { menu = false; confirm = ViewerConfirm.DELETE_BACKUP },
                )
                if (openSettings != null) {
                    DropdownMenuItem(text = { Text("Settings") }, onClick = { menu = false; openSettings() })
                }
            }
        },
    )
    if (restoring) {
        ConfirmDialog(
            "Restore to this device?",
            "A copy is downloaded, decrypted and saved to your gallery. Where other apps can see it, it is no " +
                "longer encrypted.",
            "Restore",
            onConfirm = { restoring = false; gallery.restoreToDevice(listOf(item.mediaKey)) },
            onDismiss = { restoring = false },
        )
    }
    if (confirm == ViewerConfirm.DELETE_BACKUP) {
        ConfirmDialog(
            "Delete the only copy?",
            "This item isn't on this device. Deleting its backup from Telegram removes it permanently.",
            "Delete permanently",
            onConfirm = { confirm = ViewerConfirm.NONE; gallery.deleteFromBackup(listOf(item.mediaKey)) },
            onDismiss = { confirm = ViewerConfirm.NONE },
        )
    }
}

@Composable
private fun InfoPanel(detail: MediaDetail?) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
        if (detail == null) {
            Text("No details available")
            return@Column
        }
        val item = detail.item
        SectionTitle("Details")
        LabelValue("Name", item.displayName)
        LabelValue("Taken", Formats.dateTime(item.takenAtMs))
        LabelValue("Type", item.mimeType)
        LabelValue("Size", Formats.bytes(item.sizeBytes))
        if (item.width > 0) LabelValue("Dimensions", "${item.width} × ${item.height}")
        if (item.kind == MediaKind.VIDEO) LabelValue("Duration", Formats.duration(item.durationMs))
        LabelValue("Folder", item.relativePath.ifBlank { item.bucketName })
        if (item.isCloudOnly) LabelValue("On this device", "No, shown from the backup")
        SectionTitle("Backup and encryption")
        LabelValue("Status", if (item.excluded) "Excluded from backup" else ErrorText.status(item.status))
        val backup = detail.backup
        if (backup != null) {
            LabelValue("Version", backup.version.toString())
            LabelValue("Encryption", "AES-256-GCM, .ptg format 1")
            LabelValue("Parts", backup.partCount.toString())
            LabelValue("Encrypted size", Formats.bytes(detail.encryptedBytes))
            LabelValue("Backed up", Formats.dateTime(backup.completedAtMs ?: 0))
        } else {
            Text("No backup copy exists yet.")
        }
        SectionTitle("People")
        Text(
            when {
                detail.peopleNames.isNotEmpty() -> detail.peopleNames.distinct().joinToString()
                detail.faceCount > 0 -> "${detail.faceCount} ungrouped faces"
                else -> "No face groups for this item"
            },
            Modifier.padding(bottom = 24.dp),
        )
    }
}
