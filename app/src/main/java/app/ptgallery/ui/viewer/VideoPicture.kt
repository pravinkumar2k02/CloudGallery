package app.ptgallery.ui.viewer

import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.util.TypedValue
import android.view.TextureView
import android.view.accessibility.CaptioningManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import app.ptgallery.common.gallery.PictureSize
import app.ptgallery.common.gallery.VideoAspect
import kotlin.math.roundToInt

/** The player choices kept from one video to the next, and across restarts. */
class VideoPreferences(val aspect: VideoAspect, val setAspect: (VideoAspect) -> Unit)

/** Absent in previews and tests, where a choice lasts only as long as the player. */
val LocalVideoPreferences = compositionLocalOf<VideoPreferences?> { null }

/**
 * Subtitles are white letters with a dark outline and nothing behind them. The player's own
 * default is a black box.
 */
@OptIn(UnstableApi::class)
val subtitleStyle = CaptionStyleCompat(
    Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null,
)

/** [cue] without the box some subtitle formats paint behind their words; other styling stays. */
@OptIn(UnstableApi::class)
fun withoutBackground(cue: Cue): Cue {
    val text = cue.text
    val boxed = text is Spanned && text.getSpans(0, text.length, BackgroundColorSpan::class.java).isNotEmpty()
    if (!boxed && !cue.windowColorSet) return cue
    val plain = cue.buildUpon().clearWindowColor()
    if (boxed) {
        plain.setText(
            SpannableString(text).apply { getSpans(0, length, BackgroundColorSpan::class.java).forEach(::removeSpan) },
        )
    }
    return plain.build()
}

/**
 * Gives the player view [player], with transparent subtitles. The view shows each line itself
 * first, so this must listen after it.
 */
@OptIn(UnstableApi::class)
fun PlayerView.attach(player: Player) {
    if (this.player === player) return
    this.player = player
    subtitleView?.setStyle(subtitleStyle)
    fun show(cues: List<Cue>) {
        subtitleView?.setCues(cues.map(::withoutBackground))
    }
    show(player.currentCues.cues)
    player.addListener(
        object : Player.Listener {
            override fun onCues(cueGroup: CueGroup) {
                if (this@attach.player === player) show(cueGroup.cues)
            }
        },
    )
}

/**
 * Draws the video at its place on screen. The video view covers the whole player and only the
 * picture inside it is sized and turned, so subtitles stay upright and are never cut off.
 *
 * @param area the player's size in pixels.
 * @param videoWidth in square pixels, before turning.
 */
@OptIn(UnstableApi::class)
fun PlayerView.showPicture(area: IntSize, videoWidth: Float, videoHeight: Float, aspect: VideoAspect, rotation: Int) {
    val surface = videoSurfaceView as? TextureView ?: return
    if (area.width <= 0 || area.height <= 0) return
    val screenWidth = area.width.toFloat()
    val screenHeight = area.height.toFloat()
    val turned = rotation % 180 != 0
    val picture = aspect.pictureSize(screenWidth, screenHeight, videoWidth, videoHeight, turned)
    // Parts of the view the picture doesn't reach show the black behind it.
    surface.isOpaque = false
    surface.setTransform(pictureTransform(screenWidth, screenHeight, picture, rotation))
    surface.invalidate()
    // Subtitles go within the picture, or within the screen where the picture is larger.
    val sides = ((screenWidth - picture.width) / 2).coerceAtLeast(0f).roundToInt()
    val ends = ((screenHeight - picture.height) / 2).coerceAtLeast(0f).roundToInt()
    subtitleView?.setPadding(sides, ends, sides, ends)
    subtitleView?.setFixedTextSize(
        TypedValue.COMPLEX_UNIT_PX,
        subtitleTextSize(screenWidth, screenHeight, videoWidth, videoHeight) * captionScale(context),
    )
}

/**
 * The player library sizes subtitles from the room they have, which zooming or stretching
 * would blow up. They keep the size they'd have with the whole picture shown instead.
 */
@OptIn(UnstableApi::class)
fun subtitleTextSize(screenWidth: Float, screenHeight: Float, videoWidth: Float, videoHeight: Float): Float {
    val whole = VideoAspect.BEST_FIT.pictureSize(screenWidth, screenHeight, videoWidth, videoHeight, false)
    return minOf(whole.height, screenWidth, screenHeight) * SubtitleView.DEFAULT_TEXT_SIZE_FRACTION
}

/** Android's caption text size, for people who have captions turned on. */
private fun captionScale(context: Context): Float {
    val captions = context.getSystemService(CaptioningManager::class.java)
    return if (captions?.isEnabled == true) captions.fontScale else 1f
}

/** Maps the video, which otherwise fills the view, onto [picture] in the middle, turned by [rotation]. */
fun pictureTransform(viewWidth: Float, viewHeight: Float, picture: PictureSize, rotation: Int): Matrix {
    val turned = rotation % 180 != 0
    // The size before turning.
    val width = if (turned) picture.height else picture.width
    val height = if (turned) picture.width else picture.height
    return Matrix().apply {
        setScale(width / viewWidth, height / viewHeight, viewWidth / 2, viewHeight / 2)
        postRotate(rotation.toFloat(), viewWidth / 2, viewHeight / 2)
    }
}

@Composable
fun AspectDialog(chosen: VideoAspect, onChoose: (VideoAspect) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Aspect ratio") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).testTag("aspect-dialog")) {
                VideoAspect.entries.forEach { aspect ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(aspect == chosen, role = Role.RadioButton) { onChoose(aspect) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(aspect == chosen, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Text(aspect.label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
