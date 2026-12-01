package app.ptgallery.ui.viewer

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.ptgallery.ui.common.Formats
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the video controls show. */
data class VideoControlsState(
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    /** Playback was asked for, so the middle button pauses, even while still buffering. */
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val ended: Boolean = false,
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

/** After skipping, each further tap on the same side within this time skips again. */
private const val KEEP_SKIPPING_MS = 700L

/**
 * Material 3 sliders report accessibility bounds 10 dp wider than they're drawn on each side.
 * With the 8 dp between controls, this keeps those bounds off their neighbours too.
 */
private val SLIDER_SIDE_PADDING = 4.dp

/** Clear of the navigation bar and cutouts, even while the bars are hidden, so nothing jumps. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun videoControlInsets(): WindowInsets = WindowInsets.systemBarsIgnoringVisibility
    .union(WindowInsets.displayCutout)
    .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)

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

/** Tells a single tap apart from a double tap, and from further taps that keep skipping. */
private class TapSkips(private val doubleTapMs: Long) {
    private var lastTapAt: Long? = null
    private var lastForward = false
    private var keepSkippingUntil = Long.MIN_VALUE
    private var steps = 0

    /** @return the 10-second steps skipped in this run so far, or 0 for a plain tap. */
    fun tap(at: Long, forward: Boolean): Int {
        val sameSide = lastTapAt != null && forward == lastForward
        val doubleTap = sameSide && at - lastTapAt!! <= doubleTapMs
        val another = sameSide && at <= keepSkippingUntil
        lastTapAt = at
        lastForward = forward
        if (!doubleTap && !another) {
            steps = 0
            keepSkippingUntil = Long.MIN_VALUE
            return 0
        }
        steps++
        keepSkippingUntil = at + KEEP_SKIPPING_MS
        return steps
    }
}

private data class SkipNotice(val forward: Boolean, val seconds: Int, val at: Long)

/**
 * The video fills the screen and the controls lie over it: play and pause in the middle with a
 * 10-second button on each side, the seek bar and sound along the bottom. A double tap on
 * either half skips 10 seconds that way, and each further tap 10 more; a single tap shows or
 * hides the controls. No control overlaps another, and all stay clear of the system bars.
 */
@Composable
fun VideoPlayerLayout(
    state: VideoControlsState,
    actions: VideoControlsActions,
    controlsVisible: Boolean,
    modifier: Modifier = Modifier,
    controlInsets: WindowInsets = videoControlInsets(),
    surface: @Composable (Modifier) -> Unit,
) {
    var skipped by remember { mutableStateOf<SkipNotice?>(null) }
    BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)) {
        val wide = maxWidth > maxHeight
        Box(Modifier.fillMaxSize().clipToBounds().testTag("video-area")) {
            surface(Modifier.fillMaxSize())
        }
        // Above the video view, which would otherwise swallow touches.
        VideoGestures(controlsVisible, actions) { skipped = it }
        SkipFeedback(skipped) { skipped = null }
        if (!controlsVisible && state.buffering && state.error == null) {
            CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
        }
        AnimatedVisibility(controlsVisible, enter = fadeIn(), exit = fadeOut()) {
            // A light shade keeps white controls readable over bright pictures. It takes no
            // touches, so taps beside the controls still reach the video.
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f))) {
                if (state.error == null) CenterControls(state, actions, Modifier.align(Alignment.Center))
                BottomControls(state, actions, wide, controlInsets, Modifier.align(Alignment.BottomCenter))
            }
        }
        state.error?.let { message ->
            Column(
                Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(16.dp))
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(message, color = Color.White)
                Button(onClick = actions.retry, Modifier.testTag("video-retry")) { Text("Retry") }
            }
        }
    }
}

@Composable
private fun BoxScope.VideoGestures(
    controlsVisible: Boolean,
    actions: VideoControlsActions,
    onSkip: (SkipNotice) -> Unit,
) {
    val doubleTapMs = LocalViewConfiguration.current.doubleTapTimeoutMillis
    val scope = rememberCoroutineScope()
    val taps = remember(doubleTapMs) { TapSkips(doubleTapMs) }
    val pendingToggle = remember { arrayOfNulls<Job>(1) }
    val current by rememberUpdatedState(actions)
    val skip by rememberUpdatedState(onSkip)
    Box(
        Modifier
            .matchParentSize()
            .pointerInput(taps) {
                awaitEachGesture {
                    awaitFirstDown()
                    // Null when it turns into a swipe, which belongs to the pager.
                    val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                    up.consume()
                    val forward = up.position.x >= size.width / 2f
                    pendingToggle[0]?.cancel()
                    val steps = taps.tap(up.uptimeMillis, forward)
                    if (steps > 0) {
                        current.skip(if (forward) SKIP_MS else -SKIP_MS)
                        skip(SkipNotice(forward, (steps * SKIP_MS / 1000).toInt(), up.uptimeMillis))
                    } else {
                        // Waits in case this is the first tap of a double tap.
                        pendingToggle[0] = scope.launch {
                            delay(doubleTapMs)
                            current.tapVideo()
                        }
                    }
                }
            }
            .semantics {
                onClick(if (controlsVisible) "Hide controls" else "Show controls") {
                    current.tapVideo()
                    true
                }
            }
            .testTag("video-tap"),
    )
}

/** Shows how far a double tap has skipped, on the side that was tapped. */
@Composable
private fun BoxScope.SkipFeedback(notice: SkipNotice?, onDone: () -> Unit) {
    if (notice == null) return
    val done by rememberUpdatedState(onDone)
    LaunchedEffect(notice) {
        delay(KEEP_SKIPPING_MS)
        done()
    }
    val shape = if (notice.forward) {
        RoundedCornerShape(topStartPercent = 50, bottomStartPercent = 50)
    } else {
        RoundedCornerShape(topEndPercent = 50, bottomEndPercent = 50)
    }
    Box(
        Modifier
            .align(if (notice.forward) Alignment.CenterEnd else Alignment.CenterStart)
            .fillMaxHeight()
            .fillMaxWidth(0.4f)
            .background(Color.White.copy(alpha = 0.14f), shape)
            .testTag("video-skip-feedback"),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                if (notice.forward) Icons.Default.FastForward else Icons.Default.FastRewind,
                contentDescription = null, Modifier.size(40.dp), tint = Color.White,
            )
            Text(
                "${notice.seconds} seconds", Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = Color.White, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun CenterControls(state: VideoControlsState, actions: VideoControlsActions, modifier: Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(40.dp), verticalAlignment = Alignment.CenterVertically) {
        RoundButton(Icons.Default.Replay10, "Back 10 seconds", "video-rewind", 56.dp, 32.dp) {
            actions.skip(-SKIP_MS)
        }
        Box(contentAlignment = Alignment.Center) {
            RoundButton(
                when {
                    state.ended -> Icons.Default.Replay
                    state.playing -> Icons.Default.Pause
                    else -> Icons.Default.PlayArrow
                },
                when {
                    state.ended -> "Play again"
                    state.playing -> "Pause"
                    else -> "Play"
                },
                "video-play", 76.dp, 44.dp, actions.playPause,
            )
            if (state.buffering) CircularProgressIndicator(Modifier.size(76.dp), color = Color.White, strokeWidth = 3.dp)
        }
        RoundButton(Icons.Default.Forward10, "Forward 10 seconds", "video-forward", 56.dp, 32.dp) {
            actions.skip(SKIP_MS)
        }
    }
}

@Composable
private fun RoundButton(icon: ImageVector, label: String, tag: String, size: Dp, iconSize: Dp, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(size).background(Color.Black.copy(alpha = 0.45f), CircleShape).testTag(tag),
    ) {
        Icon(icon, contentDescription = label, Modifier.size(iconSize), tint = Color.White)
    }
}

@Composable
private fun BottomControls(
    state: VideoControlsState,
    actions: VideoControlsActions,
    wide: Boolean,
    insets: WindowInsets,
    modifier: Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f))))
            .windowInsetsPadding(insets)
            .padding(start = 12.dp, end = 12.dp, top = 24.dp, bottom = 4.dp)
            .testTag("video-controls"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SeekBar(state, actions, Modifier.fillMaxWidth())
        Row(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VolumeControl(state, actions, Modifier.width(if (wide) 232.dp else 176.dp))
            Spacer(Modifier.weight(1f))
            if (state.hasSubtitles) {
                SmallButton(
                    Icons.Default.ClosedCaption,
                    if (state.subtitlesOn) "Turn subtitles off" else "Turn subtitles on",
                    "video-subtitles", actions.toggleSubtitles,
                    tint = if (state.subtitlesOn) Color.White else Color.White.copy(alpha = 0.5f),
                )
            }
            SmallButton(Icons.Default.ScreenRotation, "Rotate video", "video-rotate", actions.rotate)
        }
    }
}

@Composable
private fun SmallButton(icon: ImageVector, label: String, tag: String, onClick: () -> Unit, tint: Color = Color.White) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp).testTag(tag)) {
        Icon(icon, contentDescription = label, tint = tint)
    }
}

/** Changes only the position. */
@Composable
private fun SeekBar(state: VideoControlsState, actions: VideoControlsActions, modifier: Modifier) {
    var scrub by remember { mutableStateOf<Float?>(null) }
    val duration = state.durationMs.coerceAtLeast(0)
    val fraction = if (duration > 0) (state.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val shown = scrub?.let { (it * duration).toLong() } ?: state.positionMs
    // Digits of equal width, so the times don't shift about while playing.
    val times = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(Formats.duration(shown), Modifier.testTag("video-position"), Color.White, style = times, maxLines = 1)
        SlimSlider(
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
        Text(
            Formats.duration(duration), Modifier.testTag("video-duration"), Color.White.copy(alpha = 0.75f),
            style = times, maxLines = 1,
        )
    }
}

/** Changes only the volume. */
@Composable
private fun VolumeControl(state: VideoControlsState, actions: VideoControlsActions, modifier: Modifier) {
    var dragged by remember { mutableStateOf(false) }
    val level = if (state.muted) 0f else state.volume
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        SmallButton(
            if (state.muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
            if (state.muted) "Unmute" else "Mute",
            "video-mute", actions.toggleMute,
        )
        SlimSlider(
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

/** A thin white line with a small round handle, instead of the chunky default slider. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SlimSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier,
    enabled: Boolean = true,
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        onValueChangeFinished = onValueChangeFinished,
        thumb = { Box(Modifier.size(14.dp).background(Color.White, CircleShape)) },
        track = {
            Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                val radius = CornerRadius(size.height / 2)
                drawRoundRect(Color.White.copy(alpha = 0.3f), cornerRadius = radius)
                val filled = size.width * value.coerceIn(0f, 1f)
                val left = if (layoutDirection == LayoutDirection.Rtl) size.width - filled else 0f
                drawRoundRect(Color.White, Offset(left, 0f), Size(filled, size.height), radius)
            }
        },
    )
}
