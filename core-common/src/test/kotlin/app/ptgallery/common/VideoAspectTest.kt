package app.ptgallery.common

import app.ptgallery.common.gallery.PictureSize
import app.ptgallery.common.gallery.VideoAspect
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoAspectTest {
    /** A 1920 × 1080 video on a 1080 × 2400 phone held upright, and on its side. */
    private fun upright(aspect: VideoAspect, turned: Boolean = false) =
        aspect.pictureSize(1080f, 2400f, 1920f, 1080f, turned)

    private fun sideways(aspect: VideoAspect) = aspect.pictureSize(2400f, 1080f, 1920f, 1080f, false)

    private fun assertSize(width: Float, height: Float, actual: PictureSize) {
        assertEquals("width of $actual", width, actual.width, 0.5f)
        assertEquals("height of $actual", height, actual.height, 0.5f)
    }

    @Test fun `best fit shows the whole picture in its own shape`() {
        assertSize(1080f, 607.5f, upright(VideoAspect.BEST_FIT))
        assertSize(1920f, 1080f, sideways(VideoAspect.BEST_FIT))
    }

    @Test fun `fit screen covers the screen in the video's shape`() {
        assertSize(4266.7f, 2400f, upright(VideoAspect.FIT_SCREEN))
        assertSize(2400f, 1350f, sideways(VideoAspect.FIT_SCREEN))
    }

    @Test fun `fill stretches to the screen`() {
        assertSize(1080f, 2400f, upright(VideoAspect.FILL))
    }

    @Test fun `a chosen ratio is fitted inside the screen`() {
        assertSize(1080f, 810f, upright(VideoAspect.RATIO_4_3))
        assertSize(1440f, 1080f, sideways(VideoAspect.RATIO_4_3))
        assertSize(2400f, 1004.2f, sideways(VideoAspect.RATIO_239_1))
    }

    @Test fun `original keeps the video's own pixels, however large`() {
        assertSize(1920f, 1080f, upright(VideoAspect.ORIGINAL))
        assertSize(1080f, 1920f, upright(VideoAspect.ORIGINAL, turned = true))
    }

    @Test fun `a ratio belongs to the video, so it turns with it`() {
        assertSize(1080f, 1920f, upright(VideoAspect.BEST_FIT, turned = true))
        assertSize(1080f, 1440f, upright(VideoAspect.RATIO_4_3, turned = true))
    }

    @Test fun `an unknown video size leaves the screen filled`() {
        assertSize(1080f, 2400f, VideoAspect.RATIO_4_3.pictureSize(1080f, 2400f, 0f, 0f, false))
    }

    @Test fun `tapping goes through every choice and starts again`() {
        val seen = generateSequence(VideoAspect.BEST_FIT) { it.next() }.take(VideoAspect.entries.size + 1).toList()
        assertEquals(VideoAspect.entries + VideoAspect.BEST_FIT, seen)
    }
}
