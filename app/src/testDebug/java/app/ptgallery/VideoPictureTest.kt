package app.ptgallery

import android.app.Application
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import androidx.media3.common.text.Cue
import app.ptgallery.common.gallery.PictureSize
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.ui.viewer.pictureTransform
import app.ptgallery.ui.viewer.subtitleStyle
import app.ptgallery.ui.viewer.withoutBackground
import app.ptgallery.ui.viewer.subtitleTextSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Where the video ends up inside its view, which it would otherwise fill. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VideoPictureTest {
    private fun placed(picture: PictureSize, rotation: Int): RectF =
        RectF(0f, 0f, 1000f, 2000f).also { pictureTransform(1000f, 2000f, picture, rotation).mapRect(it) }

    private fun assertRect(left: Float, top: Float, right: Float, bottom: Float, actual: RectF) {
        assertEquals("left of $actual", left, actual.left, 0.5f)
        assertEquals("top of $actual", top, actual.top, 0.5f)
        assertEquals("right of $actual", right, actual.right, 0.5f)
        assertEquals("bottom of $actual", bottom, actual.bottom, 0.5f)
    }

    @Test fun `the picture is centred at its size`() {
        assertRect(0f, 750f, 1000f, 1250f, placed(PictureSize(1000f, 500f), 0))
        // Larger than the view: the sides hang over and are cut off.
        assertRect(-1500f, 0f, 2500f, 2000f, placed(PictureSize(4000f, 2000f), 0))
    }

    @Test fun `a turned picture has the same place on screen`() {
        for (rotation in listOf(90, 180, 270)) {
            assertRect(0f, 500f, 1000f, 1500f, placed(PictureSize(1000f, 1000f), rotation))
            assertRect(250f, 0f, 750f, 2000f, placed(PictureSize(500f, 2000f), rotation))
        }
    }

    @Test fun `subtitles are sized by the whole picture, not by the zoomed or stretched one`() {
        val fraction = 0.0533f
        // A wide video on an upright phone, and on a phone held sideways.
        assertEquals(405 * fraction, subtitleTextSize(720f, 1600f, 1920f, 1080f), 0.1f)
        assertEquals(720 * fraction, subtitleTextSize(1600f, 720f, 1920f, 1080f), 0.1f)
        // An upright video fills an upright phone, but its text stays moderate.
        assertEquals(720 * fraction, subtitleTextSize(720f, 1600f, 1080f, 1920f), 0.1f)
    }

    @Test fun `subtitles have nothing behind them and keep the rest of their styling`() {
        assertEquals(Color.TRANSPARENT, subtitleStyle.backgroundColor)
        assertEquals(Color.TRANSPARENT, subtitleStyle.windowColor)
        val text = SpannableString("Hallo").apply {
            setSpan(BackgroundColorSpan(Color.BLACK), 0, 5, 0)
            setSpan(StyleSpan(Typeface.ITALIC), 0, 5, 0)
        }

        val plain = withoutBackground(Cue.Builder().setText(text).setWindowColor(Color.BLACK).build())

        val shown = plain.text as Spanned
        assertEquals("Hallo", shown.toString())
        assertEquals(0, shown.getSpans(0, shown.length, BackgroundColorSpan::class.java).size)
        assertEquals(1, shown.getSpans(0, shown.length, StyleSpan::class.java).size)
        assertFalse(plain.windowColorSet)
        val simple = Cue.Builder().setText("Hallo").build()
        assertSame(simple, withoutBackground(simple))
    }

    @Test fun `videos start as best fit`() {
        assertEquals("Best fit", AppSettings().videoAspect.label)
    }
}
