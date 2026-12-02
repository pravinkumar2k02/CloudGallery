package app.ptgallery.ui.viewer

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import kotlin.math.roundToInt

/** Android's media volume, the same one the volume keys change. Levels run from 0 to 1. */
class MediaVolume(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)

    private val minimum: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            audio.getStreamMinVolume(AudioManager.STREAM_MUSIC)
        } else {
            0
        }

    private val maximum: Int get() = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    fun read(): Float {
        val range = maximum - minimum
        if (range <= 0) return 1f
        return ((audio.getStreamVolume(AudioManager.STREAM_MUSIC) - minimum).toFloat() / range).coerceIn(0f, 1f)
    }

    fun write(level: Float) {
        val index = minimum + (level.coerceIn(0f, 1f) * (maximum - minimum)).roundToInt()
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
        } catch (_: SecurityException) {
            // Do Not Disturb can forbid the change; the level simply stays.
        }
    }
}

/**
 * The brightness chosen by swiping over a video. Only this app's window is changed, so no
 * permission is needed; it applies while a video is on screen and the phone's own brightness
 * returns afterwards.
 */
class VideoBrightness(
    private val context: Context,
    private val window: Window?,
    private var chosen: Float?,
    private val remember: (Float) -> Unit,
) {
    private var players = 0
    private var original = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    fun read(): Float = chosen ?: window?.attributes?.screenBrightness?.takeIf { it >= 0 } ?: systemLevel()

    fun set(level: Float) {
        val value = level.coerceIn(0f, 1f)
        chosen = value
        remember(value)
        apply()
    }

    /** A video came on screen. */
    fun enter() {
        if (players++ == 0) {
            original = window?.attributes?.screenBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        apply()
    }

    /** A video left the screen. */
    fun leave() {
        if (--players == 0) show(original)
    }

    private fun apply() {
        // A level of exactly zero switches the screen off on some phones.
        chosen?.let { if (players > 0) show(it.coerceAtLeast(DIMMEST)) }
    }

    private fun show(level: Float) {
        val target = window ?: return
        target.attributes = target.attributes.also { it.screenBrightness = level }
    }

    private fun systemLevel(): Float = (
        Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, SYSTEM_MAX / 2).toFloat() /
            SYSTEM_MAX
        ).coerceIn(0f, 1f)

    private companion object {
        const val DIMMEST = 0.01f
        const val SYSTEM_MAX = 255
    }
}

private const val UNCHOSEN = -1f

@Composable
fun rememberVideoBrightness(): VideoBrightness {
    val view = LocalView.current
    var saved by rememberSaveable { mutableFloatStateOf(UNCHOSEN) }
    return remember(view) {
        VideoBrightness(view.context, view.context.findActivity()?.window, saved.takeIf { it >= 0 }) { saved = it }
    }
}
