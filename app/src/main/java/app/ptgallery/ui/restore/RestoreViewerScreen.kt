package app.ptgallery.ui.restore

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RestoreStatus
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.LocalOpenSettings
import app.ptgallery.ui.common.MessageEffect
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SecureScreen
import app.ptgallery.ui.viewer.VideoPlayer
import app.ptgallery.ui.viewer.ZoomableImage
import coil.compose.AsyncImage
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the backup viewer shows. A deleted or damaged backup is never presented as available. */
sealed interface ViewerPhase {
    data object Loading : ViewerPhase
    data object NotFound : ViewerPhase

    /** [fromDevice]: an identical file on this phone; otherwise a decrypted private copy. */
    data class Show(val uri: String, val fromDevice: Boolean) : ViewerPhase
    data class Working(val status: RestoreStatus, val percent: Int?) : ViewerPhase
    data object NeedsConnection : ViewerPhase
    data object Cancelled : ViewerPhase
    data class Failed(val message: String) : ViewerPhase
    data class Unavailable(val corrupted: Boolean) : ViewerPhase
}

fun viewerPhase(item: BackupItem?, needsConnection: Boolean, cancelled: Boolean): ViewerPhase {
    if (item == null) return ViewerPhase.NotFound
    item.localUri?.let { return ViewerPhase.Show(it, fromDevice = true) }
    val job = item.job
    if (item.isDownloaded) return ViewerPhase.Show(Uri.fromFile(File(job!!.previewPath!!)).toString(), fromDevice = false)
    if (!item.remote.isUsable) return ViewerPhase.Unavailable(item.remote == RemoteAvailability.CORRUPTED)
    return when {
        needsConnection -> ViewerPhase.NeedsConnection
        cancelled -> ViewerPhase.Cancelled
        job == null -> ViewerPhase.Working(RestoreStatus.QUEUED, null)
        job.status == RestoreStatus.FAILED -> ViewerPhase.Failed(ErrorText.message(job.errorCode) ?: "The download failed.")
        else -> ViewerPhase.Working(job.status, downloadPercent(job))
    }
}

data class RestoreViewerUiState(
    val item: BackupItem? = null,
    val phase: ViewerPhase = ViewerPhase.Loading,
    val browser: BrowserUiState = BrowserUiState(),
)

@HiltViewModel
class RestoreViewerViewModel @Inject constructor(
    saved: SavedStateHandle,
    services: BrowserServices,
    source: BackupItemSource,
    database: PtgDatabase,
) : BackupBrowserViewModel(saved, services) {

    val objectId: String = saved.get<String>(ARGUMENT).orEmpty()

    private data class Control(val needsConnection: Boolean = false, val cancelled: Boolean = false)

    private val control = MutableStateFlow(Control())

    private val item = source.observe(
        database.backup().observeObject(objectId).map { backup ->
            listOfNotNull(backup?.takeIf { it.state == ObjectState.COMPLETE })
        },
    ).map { it.firstOrNull() }.shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    val state: StateFlow<RestoreViewerUiState> = combine(
        item, control, browserState(item.map { setOfNotNull(it?.objectId) }),
    ) { current, ui, browser ->
        RestoreViewerUiState(current, viewerPhase(current, ui.needsConnection, ui.cancelled), browser)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RestoreViewerUiState())

    init {
        open()
    }

    /** Downloads if there's no usable copy yet; also "Retry". */
    fun open() {
        viewModelScope.launch { openWith(allowOnce = false) }
    }

    fun useThisConnection() {
        viewModelScope.launch { openWith(allowOnce = true) }
    }

    private suspend fun openWith(allowOnce: Boolean) {
        val current = item.first() ?: return
        if (current.localUri != null || current.isDownloaded || !current.remote.isUsable) return
        if (!allowOnce && services.engine.mobileConfirmationNeeded()) {
            control.update { it.copy(needsConnection = true) }
            return
        }
        control.value = Control()
        services.engine.enqueue(listOf(objectId))
        services.scheduler.openForViewing(objectId, allowOnce)
    }

    fun cancel() {
        viewModelScope.launch {
            control.value = Control(cancelled = true)
            services.scheduler.cancelOpen(objectId)
            services.engine.cancelAndDiscard(objectId)
        }
    }

    /** Deletes the decrypted private copy now instead of when it expires. */
    fun removeDownload() {
        viewModelScope.launch {
            control.value = Control(cancelled = true)
            services.engine.cancelAndDiscard(objectId)
            say("Downloaded copy removed")
        }
    }

    companion object {
        const val ARGUMENT = "objectId"
    }
}

private val NoInsets = WindowInsets(0, 0, 0, 0)

class RestoreViewerActions(
    val retry: () -> Unit,
    val useThisConnection: () -> Unit,
    val cancel: () -> Unit,
    val removeDownload: () -> Unit,
)

@Composable
fun RestoreViewerScreen(
    state: RestoreViewerUiState,
    callbacks: BrowserCallbacks,
    actions: RestoreViewerActions,
    onBack: () -> Unit,
) {
    SecureScreen()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.browser.message, snackbar, callbacks.messageShown)
    var restoring by rememberSaveable(stateSaver = IdListSaver) { mutableStateOf(emptyList<String>()) }
    var menu by remember { mutableStateOf(false) }
    val item = state.item
    val openSettings = LocalOpenSettings.current

    ScreenScaffold(
        item?.name ?: "Backup", onBack, snackbar,
        actions = {
            // A full-screen viewer keeps Settings in its menu.
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More actions") }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Restore to device…") },
                    enabled = item != null && item.remote.isUsable,
                    onClick = {
                        menu = false
                        item?.let { restoring = listOf(it.objectId) }
                    },
                )
                DropdownMenuItem(
                    text = { Text("Remove downloaded copy") },
                    enabled = item?.isDownloaded == true,
                    onClick = {
                        menu = false
                        actions.removeDownload()
                    },
                )
                if (openSettings != null) {
                    DropdownMenuItem(
                        text = { Text("Settings") },
                        onClick = {
                            menu = false
                            openSettings()
                        },
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).background(Color.Black)) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when (val phase = state.phase) {
                    ViewerPhase.Loading -> CircularProgressIndicator(Modifier.testTag("viewer-loading"))
                    ViewerPhase.NotFound -> Notice(Icons.Default.BrokenImage, "This item is no longer in the backup.")
                    is ViewerPhase.Show -> if (item?.kind == MediaKind.VIDEO) {
                        // The screen frame already keeps clear of the system bars.
                        VideoPlayer(
                            phase.uri.toUri(), Modifier.fillMaxSize().testTag("viewer-video"), controlInsets = NoInsets,
                        )
                    } else {
                        Box(Modifier.fillMaxSize().testTag("viewer-photo")) {
                            ZoomableImage(phase.uri.toUri(), item?.name ?: "Photo")
                        }
                    }

                    is ViewerPhase.Working -> Progress(item, phase, callbacks, actions.cancel)
                    ViewerPhase.NeedsConnection -> Notice(
                        Icons.Default.CloudOff,
                        "Your network settings don't allow downloading on this connection.",
                        "Use this connection once", "open-once", actions.useThisConnection,
                    )

                    ViewerPhase.Cancelled -> Notice(
                        Icons.Default.CloudOff, "Download cancelled. Nothing unfinished was kept.",
                        "Download", "retry-open", actions.retry,
                    )

                    is ViewerPhase.Failed -> Notice(
                        Icons.Default.ErrorOutline, phase.message, "Retry", "retry-open", actions.retry,
                    )

                    is ViewerPhase.Unavailable -> Notice(
                        if (phase.corrupted) Icons.Default.BrokenImage else Icons.Default.CloudOff,
                        if (phase.corrupted) {
                            "Corrupted backup. The data in Telegram fails its integrity check, so it can't be shown."
                        } else {
                            "Remote file unavailable. The Telegram message holding this backup no longer exists."
                        },
                    )
                }
            }
            // The two states a deleted original can be in, said plainly. Until the library is
            // scanned and the new copy is matched, a restored one is still listed as deleted.
            if (item != null && item.isDeletedFromDevice && item.remote.isUsable) {
                val restored = item.job?.status == RestoreStatus.EXPORTED
                Column(
                    Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.7f)).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        if (restored) "Backed up · Restored to this device" else "Backed up · Deleted from device",
                        Modifier.testTag("viewer-state"), color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        if (restored) "A copy was saved to your gallery." else "Shown from your encrypted backup.",
                        color = Color.White,
                    )
                    OnBlackButton(
                        if (restored) "Restore again" else "Restore to device", Modifier.testTag("restore-to-device"),
                    ) { restoring = listOf(item.objectId) }
                }
            }
        }
    }
    BrowserDialogs(state.browser, restoring, emptyList(), callbacks) { restoring = emptyList() }
}

@Composable
private fun Progress(item: BackupItem?, phase: ViewerPhase.Working, callbacks: BrowserCallbacks, onCancel: () -> Unit) {
    Column(
        Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // The cached thumbnail, if there is one, while the full copy arrives.
        if (item?.thumbnail != null) {
            AsyncImage(item.thumbnail, null, Modifier.size(160.dp), onError = { callbacks.brokenPreview(item.objectId) })
        }
        val text = when (phase.status) {
            RestoreStatus.QUEUED -> "Waiting to download"
            RestoreStatus.DOWNLOADING -> "Downloading" + (phase.percent?.let { " $it%" } ?: "")
            RestoreStatus.VERIFYING -> "Verifying"
            RestoreStatus.DECRYPTING -> "Decrypting"
            else -> "Preparing"
        }
        Text(text, color = Color.White, modifier = Modifier.testTag("viewer-progress").semantics { liveRegion = LiveRegionMode.Polite })
        val percent = phase.percent
        if (percent != null && phase.status == RestoreStatus.DOWNLOADING) {
            LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        OnBlackButton("Cancel", Modifier.testTag("cancel-open"), onCancel)
    }
}

/** The viewer is black in both themes, where the default outlined button is barely visible. */
@Composable
private fun OnBlackButton(label: String, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.7f)),
    ) { Text(label) }
}

@Composable
private fun Notice(icon: ImageVector, text: String, action: String? = null, tag: String = "", onAction: () -> Unit = {}) {
    Column(
        Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, Modifier.size(48.dp), tint = Color.White)
        Text(text, color = Color.White, textAlign = TextAlign.Center, modifier = Modifier.testTag("viewer-notice"))
        if (action != null) Button(onClick = onAction, Modifier.testTag(tag)) { Text(action) }
    }
}
