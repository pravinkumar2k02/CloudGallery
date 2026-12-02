package app.ptgallery.ui.viewer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.ptgallery.R
import app.ptgallery.common.gallery.VideoAspect
import app.ptgallery.ui.LocalSystemScreens
import kotlinx.coroutines.delay

private const val POSITION_POLL_MS = 400L

/**
 * Plays a local or decrypted video. The position, track choices and rotation survive rotation
 * and leaving the screen, and the aspect ratio is kept for every video; the controls hide while
 * playing and a tap brings them back.
 *
 * @param brightness shared by the screen's videos, so a swiped level carries from one to the next.
 */
@OptIn(UnstableApi::class) // PlayerView's video and subtitle views, used to place the picture.
@Composable
fun VideoPlayer(
    uri: Uri,
    modifier: Modifier = Modifier,
    controlInsets: WindowInsets = videoControlInsets(),
    brightness: VideoBrightness = rememberVideoBrightness(),
    onControlsVisible: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val systemScreens = LocalSystemScreens.current
    val volume = remember { MediaVolume(context) }
    var position by rememberSaveable(uri.toString()) { mutableLongStateOf(0L) }
    var muted by rememberSaveable { mutableStateOf(false) }
    var audioChoice by rememberSaveable(uri.toString()) { mutableStateOf<String?>(null) }
    var subtitleChoice by rememberSaveable(uri.toString()) { mutableStateOf<String?>(null) }
    var addedSubtitles by rememberSaveable(uri.toString()) { mutableStateOf<String?>(null) }
    var choosingTracks by rememberSaveable { mutableStateOf(false) }
    var rotation by rememberSaveable(uri.toString()) { mutableIntStateOf(0) }
    val preferences = LocalVideoPreferences.current
    // A choice made here applies at once; saving it for other videos takes a moment longer.
    var chosenAspect by remember { mutableStateOf<VideoAspect?>(null) }
    val aspect = chosenAspect ?: preferences?.aspect ?: VideoAspect.BEST_FIT
    val setAspect: (VideoAspect) -> Unit = {
        chosenAspect = it
        preferences?.setAspect?.invoke(it)
    }
    var choosingAspect by rememberSaveable { mutableStateOf(false) }
    var area by remember { mutableStateOf(IntSize.Zero) }
    /** The video's size in square pixels, once known. */
    var video by remember(uri) { mutableStateOf(VideoSize.UNKNOWN) }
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
            setMediaItem(videoItem(context, uri, addedSubtitles))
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

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                video = videoSize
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
    SideEffect { player.volume = if (muted) 0f else 1f }
    DisposableEffect(brightness) {
        brightness.enter()
        onDispose { brightness.leave() }
    }
    LaunchedEffect(player, tracks, audioChoice, subtitleChoice) {
        val wanted = player.trackSelectionParameters
            .choose(tracks, C.TRACK_TYPE_AUDIO, audioChoice)
            .choose(tracks, C.TRACK_TYPE_TEXT, subtitleChoice)
        if (wanted != player.trackSelectionParameters) player.trackSelectionParameters = wanted
    }
    val subtitlePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) {
            if (subtitleType(displayName(context, picked)) == null) {
                Toast.makeText(context, "Choose an SRT, VTT, ASS or TTML subtitle file.", Toast.LENGTH_LONG).show()
            } else {
                addedSubtitles = picked.toString()
                subtitleChoice = TrackKeys.ADDED
                val at = player.currentPosition
                player.setMediaItem(videoItem(context, uri, addedSubtitles), at)
                player.prepare()
            }
        }
    }

    // With a screen reader, controls that vanish would be unusable, so they stay.
    val touchExploration = remember {
        context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
    }
    val choosing = choosingTracks || choosingAspect
    AutoHideControls(visible, playing, dragging, interactions, enabled = !touchExploration && !choosing) {
        visible = false
    }
    val report by rememberUpdatedState(onControlsVisible)
    LaunchedEffect(visible) { report(visible) }
    DisposableEffect(Unit) { onDispose { report(true) } }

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
        level = { which ->
            when (which) {
                VideoLevel.VOLUME -> if (muted) 0f else volume.read()
                VideoLevel.BRIGHTNESS -> brightness.read()
            }
        },
        setLevel = { which, value ->
            when (which) {
                VideoLevel.VOLUME -> {
                    muted = false
                    volume.write(value)
                }

                VideoLevel.BRIGHTNESS -> brightness.set(value)
            }
        },
        toggleMute = {
            muted = !muted
            used()
        },
        tracks = {
            choosingTracks = true
            used()
        },
        nextAspect = {
            setAspect(aspect.next())
            used()
        },
        chooseAspect = {
            choosingAspect = true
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
            muted = muted,
            aspect = aspect,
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
                view.showPicture(area, video.width * video.pixelWidthHeightRatio, video.height.toFloat(), aspect, rotation)
            },
            onRelease = { it.player = null },
            modifier = surfaceModifier.onSizeChanged { area = it }.semantics { contentDescription = "Video player" },
        )
    }
    if (choosingAspect) {
        AspectDialog(
            chosen = aspect,
            onChoose = {
                setAspect(it)
                choosingAspect = false
            },
            onDismiss = { choosingAspect = false },
        )
    }
    if (choosingTracks) {
        TrackDialog(
            audio = trackChoices(tracks, C.TRACK_TYPE_AUDIO),
            subtitles = trackChoices(tracks, C.TRACK_TYPE_TEXT),
            onAudio = { audioChoice = it },
            onSubtitles = { subtitleChoice = it },
            onAddFile = {
                choosingTracks = false
                systemScreens.expect()
                // Subtitle files have no reliable type, so every file is offered and the name checked.
                subtitlePicker.launch(arrayOf("*/*"))
            },
            onDismiss = { choosingTracks = false },
        )
    }
}

/** The video, with the subtitle file the user added, if any. */
private fun videoItem(context: Context, video: Uri, subtitles: String?): MediaItem {
    val item = MediaItem.Builder().setUri(video)
    if (subtitles != null) {
        val file = subtitles.toUri()
        val name = displayName(context, file)
        subtitleType(name)?.let { type ->
            item.setSubtitleConfigurations(
                listOf(
                    MediaItem.SubtitleConfiguration.Builder(file)
                        .setId(TrackKeys.ADDED_ID)
                        .setMimeType(type)
                        .setLabel(name)
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build(),
                ),
            )
        }
    }
    return item.build()
}

private fun displayName(context: Context, file: Uri): String = try {
    context.contentResolver.query(file, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
} catch (_: SecurityException) {
    // Access to a picked file doesn't outlive the app being closed.
    null
} ?: file.lastPathSegment.orEmpty()
