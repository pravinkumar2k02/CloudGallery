package app.ptgallery.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.ptgallery.ui.common.Formats
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** What the video controls show. */
data class VideoControlsState(
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val playing: Boolean = false,
    val volume: Float = 1f,
    val muted: Boolean = false,
    val hasSubtitles: Boolean = false,
    val subtitlesOn: Boolean = false,
    val error: String? = null,
)

class VideoControlsActions(
    val playPause: () -> Unit,
    val seekTo: (Long) -> Unit,
    val skip: (Long) -> Unit,
    val setVolume: (Float) -> Unit,
    val toggleMute: () -> Unit,
    val toggleSubtitles: () -> Unit,
    val rotate: () -> Unit,
    val retry: () -> Unit,
    val tapVideo: () -> Unit,
    /** A slider is being dragged, so the controls mustn't hide meanwhile. */
    val dragging: (Boolean) -> Unit,
)

const val CONTROLS_TIMEOUT_MS = 3_500L
private const val SKIP_MS = 10_000L

/** Above this width in landscape there's room for every control in one row. */
private val SINGLE_ROW_WIDTH = 840.dp

/**
 * Material 3 sliders report accessibility bounds 10 dp wider than they're drawn on each side.
 * With the 8 dp between controls, this keeps those bounds off their neighbours too.
 */
private val SLIDER_SIDE_PADDING = 4.dp

/** Hides the controls after a pause in use, only while playing and never during a drag. */
@Composable
fun AutoHideControls(
    visible: Boolean,
    playing: Boolean,
    dragging: Boolean,
    interactions: Int,
    enabled: Boolean,
    onHide: () -> Unit,
) {
    val hide by rememberUpdatedState(onHide)
    LaunchedEffect(visible, playing, dragging, interactions, enabled) {
        if (enabled && visible && playing && !dragging) {
            delay(CONTROLS_TIMEOUT_MS)
            hide()
        }
    }
}

/**
 * The picture above, the controls below in their own space: no control overlaps another or the
 * picture, in any orientation. The controls keep clear of navigation bars, gesture areas and
 * cutouts.
 *
 * @param topBarHeight room kept above the picture in portrait for the viewer's top bar.
 * @param surface draws the video; taps on it are handled here.
 */
@Composable
fun VideoPlayerLayout(
    state: VideoControlsState,
    actions: VideoControlsActions,
    controlsVisible: Boolean,
    modifier: Modifier = Modifier,
    controlInsets: WindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
    topBarHeight: Dp = 0.dp,
    surface: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)) {
        val landscape = maxWidth > maxHeight
        val singleRow = landscape && maxWidth >= SINGLE_ROW_WIDTH
        val density = LocalDensity.current
        var controlsHeight by remember(landscape) { mutableIntStateOf(0) }
        Column(Modifier.fillMaxSize()) {
            // Portrait keeps room above the picture for the viewer's top bar. In landscape height
            // is scarce, so that translucent bar lies over the top of the picture while it shows.
            val top = if (landscape) 0.dp else topBarHeight
            Box(
                Modifier.weight(1f).fillMaxWidth().padding(top = top)
                    .windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal))
                    .clipToBounds().testTag("video-area"),
            ) {
                surface(Modifier.fillMaxSize())
                // Taken above the video view, which would otherwise swallow taps.
                Box(
                    Modifier.matchParentSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = if (controlsVisible) "Hide controls" else "Show controls",
                            onClick = actions.tapVideo,
                        )
                        .testTag("video-tap"),
                )
                state.error?.let { message ->
                    Column(
                        Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.7f)).padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(message, color = Color.White)
                        Button(onClick = actions.retry, Modifier.testTag("video-retry")) { Text("Retry") }
                    }
                }
            }
            if (controlsVisible) {
                VideoControls(
                    state, actions, landscape, singleRow,
                    Modifier.fillMaxWidth().onSizeChanged { controlsHeight = it.height }
                        .windowInsetsPadding(controlInsets),
                )
            } else if (!landscape && controlsHeight > 0) {
                // In portrait the space stays, so the picture doesn't jump when controls hide.
                Spacer(Modifier.height(with(density) { controlsHeight.toDp() }))
            }
        }
    }
}

@Composable
private fun VideoControls(
    state: VideoControlsState,
    actions: VideoControlsActions,
    landscape: Boolean,
    singleRow: Boolean,
    modifier: Modifier,
) {
    Column(
        modifier.padding(horizontal = 8.dp, vertical = 8.dp).testTag("video-controls"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (singleRow) {
            ControlRow {
                PlaybackButtons(state, actions)
                SeekBar(state, actions, Modifier.weight(2f))
                VolumeControl(state, actions, Modifier.weight(1f))
                RotateButton(actions)
            }
        } else if (landscape) {
            SeekBar(state, actions, Modifier.fillMaxWidth())
            ControlRow {
                PlaybackButtons(state, actions)
                // At the side of the playback buttons, never over them.
                VolumeControl(state, actions, Modifier.weight(1f))
                RotateButton(actions)
            }
        } else {
            SeekBar(state, actions, Modifier.fillMaxWidth())
            ControlRow {
                PlaybackButtons(state, actions)
                Spacer(Modifier.weight(1f))
                RotateButton(actions)
            }
            VolumeControl(state, actions, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ControlRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically, content = content,
    )
}

@Composable
private fun ControlButton(icon: ImageVector, label: String, tag: String, onClick: () -> Unit, tint: Color = Color.White) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp).testTag(tag)) {
        Icon(icon, contentDescription = label, tint = tint)
    }
}

@Composable
private fun PlaybackButtons(state: VideoControlsState, actions: VideoControlsActions) {
    ControlButton(Icons.Default.Replay10, "Back 10 seconds", "video-rewind", { actions.skip(-SKIP_MS) })
    ControlButton(
        if (state.playing) Icons.Default.Pause else Icons.Default.PlayArrow,
        if (state.playing) "Pause" else "Play",
        "video-play", actions.playPause,
    )
    ControlButton(Icons.Default.Forward10, "Forward 10 seconds", "video-forward", { actions.skip(SKIP_MS) })
    if (state.hasSubtitles) {
        ControlButton(
            Icons.Default.ClosedCaption,
            if (state.subtitlesOn) "Turn subtitles off" else "Turn subtitles on",
            "video-subtitles", actions.toggleSubtitles,
            tint = if (state.subtitlesOn) Color.White else Color.White.copy(alpha = 0.5f),
        )
    }
}

@Composable
private fun RotateButton(actions: VideoControlsActions) {
    ControlButton(Icons.Default.ScreenRotation, "Rotate video", "video-rotate", actions.rotate)
}

/** Changes only the position. */
@Composable
private fun SeekBar(state: VideoControlsState, actions: VideoControlsActions, modifier: Modifier) {
    var scrub by remember { mutableStateOf<Float?>(null) }
    val duration = state.durationMs.coerceAtLeast(0)
    val fraction = if (duration > 0) (state.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val shown = scrub?.let { (it * duration).toLong() } ?: state.positionMs
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(Formats.duration(shown), Modifier.testTag("video-position"), color = Color.White, maxLines = 1)
        Slider(
            value = scrub ?: fraction,
            onValueChange = {
                if (scrub == null) actions.dragging(true)
                scrub = it
            },
            onValueChangeFinished = {
                scrub?.let { actions.seekTo((it * duration).toLong()) }
                scrub = null
                actions.dragging(false)
            },
            enabled = duration > 0,
            modifier = Modifier.weight(1f).padding(horizontal = SLIDER_SIDE_PADDING).heightIn(min = 48.dp)
                .testTag("video-seek").semantics { contentDescription = "Seek position" },
        )
        Text(Formats.duration(duration), Modifier.testTag("video-duration"), color = Color.White, maxLines = 1)
    }
}

/** Changes only the volume. */
@Composable
private fun VolumeControl(state: VideoControlsState, actions: VideoControlsActions, modifier: Modifier) {
    var dragged by remember { mutableStateOf(false) }
    val level = if (state.muted) 0f else state.volume
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        ControlButton(
            if (state.muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
            if (state.muted) "Unmute" else "Mute",
            "video-mute", actions.toggleMute,
        )
        Slider(
            value = level,
            onValueChange = {
                if (!dragged) {
                    dragged = true
                    actions.dragging(true)
                }
                actions.setVolume(it)
            },
            onValueChangeFinished = {
                dragged = false
                actions.dragging(false)
            },
            modifier = Modifier.weight(1f).padding(horizontal = SLIDER_SIDE_PADDING).heightIn(min = 48.dp)
                .testTag("video-volume").semantics {
                    contentDescription = "Volume"
                    stateDescription = "${(level * 100).roundToInt()} percent"
                },
        )
    }
}
