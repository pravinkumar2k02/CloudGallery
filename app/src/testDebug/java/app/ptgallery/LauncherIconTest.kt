package app.ptgallery

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The launcher icon, drawn from the real resources: the Cloud Gallery logo (a cloud holding a picture, with the
 * padlock of the encrypted backup), in colour and as one colour for themed icons.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LauncherIconTest {
    private val size = 432 // 108dp at 4 pixels per dp: the whole layer

    private fun icon(): AdaptiveIconDrawable {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return context.getDrawable(R.mipmap.ic_launcher) as AdaptiveIconDrawable
    }

    private fun render(layer: Drawable): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        layer.setBounds(0, 0, size, size)
        layer.draw(Canvas(bitmap))
        return bitmap
    }

    /** The pixel under a point of the logo's own 256-unit drawing (see ic_launcher_foreground.xml). */
    private fun Bitmap.atLogo(x: Int, y: Int): Int {
        val scale = 0.31f
        val px = ((x * scale + (54 - 135 * scale)) * 4).toInt()
        val py = ((y * scale + (54 - 144 * scale)) * 4).toInt()
        return getPixel(px, py)
    }

    private fun Int.rgb() = this and 0xFFFFFF

    @Test fun `the icon has a coloured layer, a plate and a themed layer`() {
        val icon = icon()
        assertNotNull(icon.foreground)
        assertNotNull(icon.background)
        assertNotNull("Android 13 themed icons need a monochrome layer", icon.monochrome)
    }

    @Test fun `the plate is the logo's blue, lighter at the top than at the bottom`() {
        val plate = render(icon().background)
        val top = plate.getPixel(size / 2, 4)
        val bottom = plate.getPixel(size / 2, size - 5)
        assertEquals(255, Color.alpha(top))
        assertTrue("blue dominates at the top", Color.blue(top) > Color.red(top) + 60)
        assertTrue("lighter above than below", Color.green(top) > Color.green(bottom) + 30)
        File("build/launcher-preview").mkdirs()
    }

    @Test fun `the logo is drawn in its colours`() {
        val logo = render(icon().foreground)
        assertEquals("the padlock is gold", 0xFFD166, logo.atLogo(212, 200).rgb())
        assertEquals("the sun", 0xFFB938, logo.atLogo(158, 102).rgb())
        assertEquals("the near mountain", 0x2C7BC9, logo.atLogo(92, 170).rgb())
        assertEquals("the cloud's rim is white", 0xFFFFFF, logo.atLogo(128, 71).rgb())
        assertEquals("nothing in the corners: the plate shows there", 0, Color.alpha(logo.getPixel(2, 2)))
    }

    @Test fun `everything stays inside the circle that every launcher mask leaves visible`() {
        val logo = render(icon().foreground)
        val visibleRadius = 36f * 4 // the 72dp circle in the middle of the 108dp layer
        var farthest = 0.0
        for (y in 0 until size) for (x in 0 until size) {
            if (Color.alpha(logo.getPixel(x, y)) > 16) farthest = maxOf(farthest, hypot(x + 0.5 - size / 2.0, y + 0.5 - size / 2.0))
        }
        assertTrue("the drawing reaches $farthest px from the centre; the limit is $visibleRadius", farthest <= visibleRadius)
        assertTrue("and it is not needlessly small ($farthest px)", farthest >= visibleRadius * 0.85)
    }

    @Test fun `the themed version is one colour with gaps where the logo has separate parts`() {
        val themed = render(icon().monochrome!!)
        for (y in 0 until size step 3) for (x in 0 until size step 3) {
            val pixel = themed.getPixel(x, y)
            if (Color.alpha(pixel) > 0) assertTrue("only one colour, tinted by the launcher", pixel.rgb() == 0)
        }
        assertTrue("the near mountain is drawn", Color.alpha(themed.atLogo(92, 170)) == 255)
        assertEquals("the sky inside the picture is open", 0, Color.alpha(themed.atLogo(128, 100)))
        assertEquals("a gap separates the padlock from the cloud", 0, Color.alpha(themed.atLogo(166, 175)))
        assertTrue("the padlock is drawn", Color.alpha(themed.atLogo(195, 205)) == 255)
        assertEquals("the keyhole is open", 0, Color.alpha(themed.atLogo(195, 188)))
        assertTrue("the cloud's rim is drawn", Color.alpha(themed.atLogo(128, 71)) == 255)
    }

    /** Pictures of the result for looking at: the full layer, a round mask, and a themed icon. */
    @Test fun `previews are written for a look`() {
        val icon = icon()
        val folder = File("build/launcher-preview").apply { mkdirs() }
        val plate = render(icon.background)
        val logo = render(icon.foreground)
        val themed = render(icon.monochrome!!)

        fun save(bitmap: Bitmap, name: String) = File(folder, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }

        val full = plate.copy(Bitmap.Config.ARGB_8888, true)
        Canvas(full).drawBitmap(logo, 0f, 0f, null)
        save(full, "full-layer.png")

        fun masked(content: Bitmap, background: Int, round: Boolean): Bitmap {
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val layer = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val layerCanvas = Canvas(layer)
            layerCanvas.drawColor(background)
            layerCanvas.drawBitmap(content, 0f, 0f, null)
            val mask = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = size / 2f
            val r = 36f * 4
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            if (round) Canvas(mask).drawCircle(c, c, r, paint) else Canvas(mask).drawRoundRect(c - r, c - r, c + r, c + r, r * 0.55f, r * 0.55f, paint)
            canvas.drawBitmap(layer, 0f, 0f, null)
            val clear = Paint().apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN) }
            canvas.drawBitmap(mask, 0f, 0f, clear)
            return out
        }

        val onPlate = full
        save(masked(onPlate, Color.TRANSPARENT, round = true), "round.png")
        save(masked(onPlate, Color.TRANSPARENT, round = false), "squircle.png")
        // Themed: the launcher paints the shape one colour over a tinted plate.
        val tinted = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val tintCanvas = Canvas(tinted)
        tintCanvas.drawColor(0xFF2B3A55.toInt())
        tintCanvas.drawBitmap(themed, 0f, 0f, Paint().apply { colorFilter = android.graphics.PorterDuffColorFilter(0xFFBFD7FF.toInt(), android.graphics.PorterDuff.Mode.SRC_IN) })
        save(masked(tinted, Color.TRANSPARENT, round = true), "themed.png")
        assertTrue(File(folder, "themed.png").length() > 0)
    }
}
