package app.ptgallery.ui.viewer

import android.net.Uri
import android.view.LayoutInflater
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.ptgallery.R
import kotlin.math.min
import kotlinx.coroutines.delay

private const val POSITION_POLL_MS = 400L

/**
 * Plays a local or decrypted video. The position, volume and rotation survive rotation and
 * leaving the screen; the controls hide while playing and a tap brings them back.
 */
@OptIn(UnstableApi::class) // PlayerView.videoSurfaceView, used to rotate only the picture.
@Composable
fun VideoPlayer(
    uri: Uri,
    modifier: Modifier = Modifier,
    controlInsets: WindowInsets = videoControlInsets(),
    onControlsVisible: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    var position by rememberSaveable(uri.toString()) { mutableLongStateOf(0L) }
    var volume by rememberSaveable { mutableFloatStateOf(1f) }
    var muted by rememberSaveable { mutableStateOf(false) }
    var rotation by rememberSaveable(uri.toString()) { mutableIntStateOf(0) }
    var visible by rememberSaveable(uri.toString()) { mutableStateOf(true) }
    var duration by remember(uri) { mutableLongStateOf(0L) }
    var playing by remember(uri) { mutableStateOf(false) }
    var wantsPlay by remember(uri) { mutableStateOf(false) }
    var playback by remember(uri) { mutableIntStateOf(Player.STATE_IDLE) }
    var tracks by remember(uri) { mutableStateOf(Tracks.EMPTY) }
    var failed by remember(uri) { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var interactions by remember { mutableIntStateOf(0) }

    val player = remember(uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            seekTo(position)
            prepare()
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                playback = playbackState
                if (player.duration != C.TIME_UNSET) duration = player.duration
                if (playbackState == Player.STATE_ENDED) {
                    position = player.currentPosition
                    visible = true
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                wantsPlay = playWhenReady
            }

            override fun onTracksChanged(current: Tracks) {
                tracks = current
            }

            override fun onPlayerError(error: PlaybackException) {
                failed = true
                visible = true
            }
        }
        player.addListener(listener)
        onDispose {
            position = player.currentPosition
            player.removeListener(listener)
            player.release()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        position = player.currentPosition
        player.pause()
    }
    LaunchedEffect(player, playing) {
        while (playing) {
            position = player.currentPosition
            delay(POSITION_POLL_MS)
        }
    }
    SideEffect { player.volume = if (muted) 0f else volume }

    // With a screen reader, controls that vanish would be unusable, so they stay.
    val touchExploration = remember {
        context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
    }
    AutoHideControls(visible, playing, dragging, interactions, enabled = !touchExploration) { visible = false }
    val report by rememberUpdatedState(onControlsVisible)
    LaunchedEffect(visible) { report(visible) }
    DisposableEffect(Unit) { onDispose { report(true) } }

    val textTracks = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }

    fun used() {
        interactions++
    }

    fun seek(to: Long) {
        val target = if (duration > 0) to.coerceIn(0, duration) else to.coerceAtLeast(0)
        player.seekTo(target)
        position = target
        used()
    }

    val actions = VideoControlsActions(
        playPause = {
            if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) {
                player.pause()
                position = player.currentPosition
            } else {
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                player.play()
            }
            used()
        },
        seekTo = ::seek,
        skip = { delta -> seek(player.currentPosition + delta) },
        setVolume = {
            volume = it
            muted = false
            used()
        },
        toggleMute = {
            muted = !muted
            used()
        },
        toggleSubtitles = {
            val parameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
            player.trackSelectionParameters = if (textTracks.any { it.isSelected }) {
                parameters.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            } else {
                val first = textTracks.firstOrNull()
                parameters.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).apply {
                    if (first != null) setOverrideForType(TrackSelectionOverride(first.mediaTrackGroup, 0))
                }.build()
            }
            used()
        },
        rotate = {
            rotation = (rotation + 90) % 360
            used()
        },
        retry = {
            failed = false
            player.prepare()
            used()
        },
        tapVideo = {
            visible = !visible
            used()
        },
        dragging = {
            dragging = it
            if (!it) used()
        },
    )

    VideoPlayerLayout(
        state = VideoControlsState(
            positionMs = position,
            durationMs = duration,
            playing = wantsPlay && playback != Player.STATE_ENDED,
            buffering = playback == Player.STATE_BUFFERING,
            ended = playback == Player.STATE_ENDED,
            volume = volume,
            muted = muted,
            hasSubtitles = textTracks.isNotEmpty(),
            subtitlesOn = textTracks.any { it.isSelected },
            error = if (failed) "This video can't be played." else null,
        ),
        actions = actions,
        controlsVisible = visible,
        modifier = modifier,
        controlInsets = controlInsets,
    ) { surfaceModifier ->
        AndroidView(
            factory = { viewContext ->
                LayoutInflater.from(viewContext)
                    .inflate(R.layout.view_player, FrameLayout(viewContext), false) as PlayerView
            },
            update = { view ->
                view.player = player
                // The screen mustn't dim or lock in the middle of a video.
                view.keepScreenOn = playing
                view.videoSurfaceView?.let { surface ->
                    surface.rotation = rotation.toFloat()
                    val sideways = rotation % 180 != 0
                    val fit = if (sideways && surface.width > 0 && surface.height > 0) {
                        min(surface.width.toFloat() / surface.height, surface.height.toFloat() / surface.width)
                    } else {
                        1f
                    }
                    surface.scaleX = fit
                    surface.scaleY = fit
                }
            },
            onRelease = { it.player = null },
            modifier = surfaceModifier.semantics { contentDescription = "Video player" },
        )
    }
}
