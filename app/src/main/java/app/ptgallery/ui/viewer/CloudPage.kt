package app.ptgallery.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.SecureScreen
import app.ptgallery.ui.restore.BackupItem
import app.ptgallery.ui.restore.ViewerPhase
import coil.compose.AsyncImage
import kotlinx.coroutines.delay

/** What a cloud-only page shows. */
data class CloudPageState(val item: BackupItem? = null, val phase: ViewerPhase = ViewerPhase.Loading)

class CloudPageActions(
    val retry: () -> Unit,
    val useThisConnection: () -> Unit,
)

/** Long enough that swiping past an item doesn't start downloading it. */
private const val SETTLE_MS = 200L

/**
 * A backup with no copy on this phone: its thumbnail at once, then the original, downloaded and
 * decrypted into private storage as soon as the page comes to rest. This happens without any
 * message; words appear only if something needs the user or has gone wrong.
 */
@Composable
fun CloudPage(
    viewModel: ViewerViewModel,
    media: LocalMediaEntity,
    objectId: String,
    active: Boolean,
    brightness: VideoBrightness,
    onTap: () -> Unit,
    onControlsVisible: (Boolean) -> Unit,
) {
    val flow = remember(objectId) { viewModel.cloudPage(objectId) }
    val page by flow.collectAsStateWithLifecycle(CloudPageState())
    LaunchedEffect(objectId, active) {
        if (active) {
            delay(SETTLE_MS)
            viewModel.openOriginal(objectId)
        }
    }
    // A long download mustn't be cut short by the screen switching off while the user waits.
    val view = LocalView.current
    val loading = active && page.phase is ViewerPhase.Working
    DisposableEffect(view, loading) {
        if (loading) view.keepScreenOn = true
        onDispose { if (loading) view.keepScreenOn = false }
    }
    // As on the backup screens, decrypted backup content isn't captured in screenshots.
    if (active) SecureScreen()
    val actions = CloudPageActions(
        retry = { viewModel.openOriginal(objectId) },
        useThisConnection = { viewModel.openOriginal(objectId, allowOnce = true) },
    )
    CloudPageContent(media, page.phase, active, actions, onTap) { video ->
        VideoPlayer(video.toUri(), brightness = brightness, onControlsVisible = onControlsVisible)
    }
}

@Composable
fun CloudPageContent(
    media: LocalMediaEntity,
    phase: ViewerPhase,
    active: Boolean,
    actions: CloudPageActions,
    onTap: () -> Unit,
    video: @Composable (String) -> Unit,
) {
    val shown = (phase as? ViewerPhase.Show)?.uri
    if (shown != null && media.kind == MediaKind.VIDEO && active) {
        video(shown)
        return
    }
    val tap by rememberUpdatedState(onTap)
    var sharp by remember(shown) { mutableStateOf(false) }
    Box(
        Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { tap() } }.testTag("cloud-page"),
        contentAlignment = Alignment.Center,
    ) {
        // The thumbnail stays until the original has been decoded.
        if (!sharp) {
            if (media.uri.isEmpty()) {
                Icon(
                    if (media.kind == MediaKind.VIDEO) Icons.Default.Movie else Icons.Default.Image,
                    contentDescription = null, Modifier.size(64.dp), tint = Color.White.copy(alpha = 0.4f),
                )
            } else {
                AsyncImage(media.uri, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
        }
        if (shown != null && media.kind == MediaKind.PHOTO) {
            ZoomableImage(
                shown.toUri(), "Photo taken ${Formats.dateTime(media.takenAtMs)}",
                onLoaded = { sharp = true }, onTap = onTap,
            )
        }
        if (media.kind == MediaKind.VIDEO) {
            if (shown != null) {
                Icon(Icons.Default.PlayCircle, "Video", Modifier.size(56.dp), tint = Color.White)
            } else if (active && (phase == ViewerPhase.Loading || phase is ViewerPhase.Working)) {
                // A video has nothing to show until it has all arrived, so a wordless spinner.
                CircularProgressIndicator(Modifier.size(48.dp).testTag("cloud-spinner"), color = Color.White)
            }
        }
        if (phase.needsWords) Status(phase, actions, Modifier.align(Alignment.BottomCenter))
    }
}

/** Only what the user must act on or know about; loading itself is silent. */
private val ViewerPhase.needsWords: Boolean
    get() = this == ViewerPhase.NotFound || this == ViewerPhase.NeedsConnection || this == ViewerPhase.Cancelled ||
        this is ViewerPhase.Failed || this is ViewerPhase.Unavailable

@Composable
private fun Status(phase: ViewerPhase, actions: CloudPageActions, modifier: Modifier) {
    Column(
        modifier.navigationBarsPadding().padding(16.dp).widthIn(max = 420.dp)
            .background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(16.dp)).padding(16.dp).testTag("cloud-status"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (phase) {
            ViewerPhase.Loading, is ViewerPhase.Working -> Unit
            ViewerPhase.NotFound -> Message("This item is no longer in the backup.")

            ViewerPhase.NeedsConnection -> {
                Message("Your network settings don't allow downloading on this connection.")
                Button(onClick = actions.useThisConnection, Modifier.testTag("cloud-once")) { Text("Use this connection once") }
            }

            ViewerPhase.Cancelled -> Button(onClick = actions.retry, Modifier.testTag("cloud-load")) { Text("Load original") }

            is ViewerPhase.Failed -> {
                Message(phase.message)
                Button(onClick = actions.retry, Modifier.testTag("cloud-retry")) { Text("Retry") }
            }

            is ViewerPhase.Unavailable -> Message(
                if (phase.corrupted) {
                    "Corrupted backup. The data in Telegram fails its integrity check."
                } else {
                    "The Telegram message holding this backup no longer exists."
                },
            )

            is ViewerPhase.Show -> Unit
        }
    }
}

@Composable
private fun Message(text: String) {
    Text(
        text, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = Color.White, textAlign = TextAlign.Center,
    )
}
