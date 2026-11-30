package app.ptgallery.ui.viewer

import android.net.Uri
import android.view.LayoutInflater
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.ptgallery.R
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlin.math.min

/** Pinch to zoom and pan. Single-finger swipes pass to the pager while not zoomed. */
@Composable
fun ZoomableImage(model: Any, description: String, modifier: Modifier = Modifier, onTap: () -> Unit = {}) {
    var scale by remember(model) { mutableFloatStateOf(1f) }
    var offset by remember(model) { mutableStateOf(Offset.Zero) }
    Box(
        modifier.fillMaxSize()
            .pointerInput(model) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        scale = if (scale > 1f) 1f else DOUBLE_TAP_SCALE
                        offset = Offset.Zero
                    },
                )
            }
            .pointerInput(model) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        if (event.changes.size > 1 || scale > 1f) {
                            scale = (scale * event.calculateZoom()).coerceIn(1f, MAX_SCALE)
                            val maxX = size.width * (scale - 1f) / 2f
                            val maxY = size.height * (scale - 1f) / 2f
                            val moved = offset + event.calculatePan()
                            offset = Offset(moved.x.coerceIn(-maxX, maxX), moved.y.coerceIn(-maxY, maxY))
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
    ) {
        val context = LocalContext.current
        AsyncImage(
            // Decoded larger than the screen so zooming stays sharp, but bounded to protect memory.
            model = remember(model) { ImageRequest.Builder(context).data(model).size(ZOOM_DECODE_PX).build() },
            contentDescription = description,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            },
        )
    }
}

/** Play, pause and seek come from the player controls; mute, volume and rotate are added. */
@OptIn(UnstableApi::class) // PlayerView.videoSurfaceView, used to rotate only the picture.
@Composable
fun VideoPlayer(uri: Uri, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var position by rememberSaveable(uri.toString()) { mutableLongStateOf(0L) }
    var volume by rememberSaveable { mutableFloatStateOf(1f) }
    var muted by rememberSaveable { mutableStateOf(false) }
    var rotation by rememberSaveable(uri.toString()) { mutableIntStateOf(0) }
    val player = remember(uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            seekTo(position)
            prepare()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        position = player.currentPosition
        player.pause()
    }
    DisposableEffect(player) {
        onDispose {
            position = player.currentPosition
            player.release()
        }
    }
    player.volume = if (muted) 0f else volume

    Column(modifier.fillMaxSize()) {
        AndroidView(
            factory = { viewContext ->
                LayoutInflater.from(viewContext)
                    .inflate(R.layout.view_player, FrameLayout(viewContext), false) as PlayerView
            },
            update = { view ->
                view.player = player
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
            modifier = Modifier.weight(1f).fillMaxWidth().semantics { contentDescription = "Video player" },
        )
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { muted = !muted }) {
                Icon(
                    if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = if (muted) "Unmute" else "Mute", tint = Color.White,
                )
            }
            Slider(
                value = if (muted) 0f else volume,
                onValueChange = { volume = it; muted = false },
                modifier = Modifier.weight(1f).semantics { contentDescription = "Volume" },
            )
            IconButton(onClick = { rotation = (rotation + 90) % 360 }) {
                Icon(Icons.Default.ScreenRotation, contentDescription = "Rotate video", tint = Color.White)
            }
        }
    }
}

private const val MAX_SCALE = 6f
private const val DOUBLE_TAP_SCALE = 2.5f
private const val ZOOM_DECODE_PX = 3072
