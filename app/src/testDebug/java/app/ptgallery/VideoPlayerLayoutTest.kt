package app.ptgallery

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.percentOffset
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import app.ptgallery.common.gallery.VideoAspect
import app.ptgallery.ui.viewer.AutoHideControls
import app.ptgallery.ui.viewer.CONTROLS_TIMEOUT_MS
import app.ptgallery.ui.viewer.VideoControlsActions
import app.ptgallery.ui.viewer.VideoControlsState
import app.ptgallery.ui.viewer.VideoLevel
import app.ptgallery.ui.viewer.VideoPlayerLayout
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The video controls on small and large phones, in landscape and on a tablet, with gesture
 * navigation, three-button navigation and a camera cutout: the video fills the screen, play and
 * pause sit in the middle, nothing overlaps anything, and double taps skip.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VideoPlayerLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val buttons = listOf(
        "video-rewind", "video-play", "video-forward", "video-aspect", "video-tracks", "video-rotate", "video-mute",
    )
    private val sliders = listOf("video-seek")
    private val labels = listOf("video-position", "video-duration")

    private class Calls {
        val seeks = ArrayList<Long>()
        val skips = ArrayList<Long>()
        val levels = HashMap<VideoLevel, Float>()
        val changed = ArrayList<VideoLevel>()
        val dragging = ArrayList<Boolean>()
        var taps = 0
        var onTap: () -> Unit = {}
        var nextAspects = 0
        var onNextAspect: () -> Unit = {}
        var aspectLists = 0
        val actions = VideoControlsActions(
            playPause = {}, seekTo = { seeks += it }, skip = { skips += it },
            level = { levels[it] ?: 0.5f },
            setLevel = { which, value ->
                levels[which] = value
                changed += which
            },
            toggleMute = {}, tracks = {},
            nextAspect = {
                nextAspects++
                onNextAspect()
            },
            chooseAspect = { aspectLists++ },
            rotate = {}, retry = {},
            tapVideo = {
                taps++
                onTap()
            },
            dragging = { dragging += it },
        )
    }

    private val state = VideoControlsState(
        positionMs = 3_600_000, durationMs = 5_400_000, playing = true,
    )

    private fun show(insets: WindowInsets, calls: Calls = Calls(), visible: () -> Boolean = { true }) {
        compose.setContent {
            VideoPlayerLayout(state, calls.actions, visible(), controlInsets = insets) { Box(it.testTag("surface")) }
        }
    }

    private fun bounds(tag: String): DpRect = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    /** The area a control is drawn in. Material 3 widens only the sliders' accessibility bounds. */
    private fun layoutBounds(tag: String): DpRect {
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        val rect = node.layoutInfo.coordinates.boundsInRoot()
        return with(node.layoutInfo.density) {
            DpRect(rect.left.toDp(), rect.top.toDp(), rect.right.toDp(), rect.bottom.toDp())
        }
    }

    /** Where touches land: Compose extends touch areas to at least 48 dp. */
    private fun touchBounds(tag: String): DpRect {
        if (tag !in sliders) return bounds(tag)
        val drawn = layoutBounds(tag)
        val x = maxOf(0.dp, (48.dp - drawn.width) / 2)
        val y = maxOf(0.dp, (48.dp - drawn.height) / 2)
        return DpRect(drawn.left - x, drawn.top - y, drawn.right + x, drawn.bottom + y)
    }

    private fun overlap(a: DpRect, b: DpRect) =
        a.left < b.right - SLACK && b.left < a.right - SLACK && a.top < b.bottom - SLACK && b.top < a.bottom - SLACK

    private fun gap(a: DpRect, b: DpRect): Dp = maxOf(b.left - a.right, a.left - b.right, b.top - a.bottom, a.top - b.bottom)

    private fun assertNear(message: String, expected: Dp, actual: Dp) =
        assertTrue("$message: expected $expected, was $actual", abs(expected.value - actual.value) <= 1f)

    /** Every rule that must hold whatever the screen and system bars look like. */
    private fun assertWellLaidOut(left: Dp = 0.dp, right: Dp = 0.dp, bottom: Dp = 0.dp) {
        val screen = compose.onRoot().getUnclippedBoundsInRoot()
        val controlTags = buttons + sliders + labels
        // Both what a screen reader outlines and where touches land must be clear.
        for (all in listOf(controlTags.associateWith(::bounds), controlTags.associateWith(::touchBounds))) {
            for ((tag, rect) in all) {
                assertTrue("$tag $rect left of the safe area", rect.left >= left - SLACK)
                assertTrue("$tag $rect right of the safe area", rect.right <= screen.right - right + SLACK)
                assertTrue("$tag $rect under the navigation bar", rect.bottom <= screen.bottom - bottom + SLACK)
            }
            for (i in controlTags.indices) {
                for (j in i + 1 until controlTags.size) {
                    val one = controlTags[i]
                    val other = controlTags[j]
                    assertTrue("$one overlaps $other", !overlap(all.getValue(one), all.getValue(other)))
                }
            }
        }
        val targets = (buttons + sliders).associateWith(::touchBounds)
        for ((tag, rect) in targets) {
            assertTrue("$tag is ${rect.width} × ${rect.height}", rect.height >= 48.dp - SLACK && rect.width >= 48.dp - SLACK)
        }
        val names = targets.keys.toList()
        for (i in names.indices) {
            for (j in i + 1 until names.size) {
                val space = gap(targets.getValue(names[i]), targets.getValue(names[j]))
                assertTrue("${names[i]} and ${names[j]} are $space apart", space >= 8.dp - SLACK)
            }
        }
        val picture = bounds("video-area")
        assertNear("the video fills the width", screen.width, picture.width)
        assertNear("the video fills the height", screen.height, picture.height)
        val play = bounds("video-play")
        assertNear("play is in the middle across", (screen.left + screen.right) / 2, (play.left + play.right) / 2)
        assertNear("play is in the middle down", (screen.top + screen.bottom) / 2, (play.top + play.bottom) / 2)
        assertTrue("10 seconds back is left of play", bounds("video-rewind").right < play.left)
        assertTrue("10 seconds forward is right of play", bounds("video-forward").left > play.right)
        assertTrue("seek bar below the middle buttons", bounds("video-seek").top > play.bottom)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-port-mdpi")
    fun `a small phone in portrait with gesture navigation`() {
        show(WindowInsets(0.dp, 0.dp, 0.dp, 24.dp))
        assertWellLaidOut(bottom = 24.dp)
        assertTrue("a wide seek bar", touchBounds("video-seek").width >= 360.dp * 0.5f)
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-port-mdpi")
    fun `a large phone in portrait with three-button navigation`() {
        show(WindowInsets(0.dp, 0.dp, 0.dp, 48.dp))
        assertWellLaidOut(bottom = 48.dp)
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    fun `a phone in landscape with a camera cutout and side navigation buttons`() {
        show(WindowInsets(32.dp, 0.dp, 48.dp, 0.dp))
        assertWellLaidOut(left = 32.dp, right = 48.dp)
    }

    @Test
    @Config(qualifiers = "w568dp-h320dp-land-mdpi")
    fun `a very short screen in landscape`() {
        show(WindowInsets(0.dp, 0.dp, 0.dp, 0.dp))
        assertWellLaidOut()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun `a tablet in landscape`() {
        show(WindowInsets(0.dp, 0.dp, 0.dp, 48.dp))
        assertWellLaidOut(bottom = 48.dp)
    }

    @Test
    @Config(qualifiers = "w800dp-h1280dp-port-mdpi")
    fun `a tablet in portrait with gesture navigation`() {
        show(WindowInsets(0.dp, 0.dp, 0.dp, 24.dp))
        assertWellLaidOut(bottom = 24.dp)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-port-mdpi")
    fun `the seek bar changes only the position`() {
        val calls = Calls()
        show(WindowInsets(0.dp, 0.dp, 0.dp, 24.dp), calls)

        compose.onNodeWithTag("video-seek").performTouchInput { click(percentOffset(0.75f, 0.5f)) }
        compose.waitForIdle()
        assertEquals(1, calls.seeks.size)
        assertTrue("sought to ${calls.seeks[0]}", calls.seeks[0] in 3_500_000L..4_600_000L)
        assertTrue(calls.changed.isEmpty())
        assertEquals("each drag is reported and ended", listOf(true, false), calls.dragging)
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals("touches there don't reach the video", 0, calls.taps)
        assertTrue(calls.skips.isEmpty())
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    fun `swiping up or down changes brightness on the left and volume on the right`() {
        val calls = Calls()
        show(WindowInsets(0.dp, 0.dp, 0.dp, 0.dp), calls) { false }
        val video = compose.onNodeWithTag("video-tap")

        video.performTouchInput { swipe(percentOffset(0.8f, 0.7f), percentOffset(0.8f, 0.3f), 300) }
        compose.mainClock.advanceTimeBy(100)
        assertTrue("volume rose to ${calls.levels}", calls.levels.getValue(VideoLevel.VOLUME) > 0.85f)
        assertTrue(calls.changed.all { it == VideoLevel.VOLUME })
        compose.onNodeWithTag("video-level").assertExists()
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onNodeWithTag("video-level").assertDoesNotExist()

        calls.changed.clear()
        video.performTouchInput { swipe(percentOffset(0.2f, 0.3f), percentOffset(0.2f, 0.7f), 300) }
        compose.waitForIdle()
        assertTrue("brightness fell to ${calls.levels}", calls.levels.getValue(VideoLevel.BRIGHTNESS) < 0.15f)
        assertTrue(calls.changed.all { it == VideoLevel.BRIGHTNESS })
        assertEquals(listOf(true, false, true, false), calls.dragging)
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals("a swipe is not a tap", 0, calls.taps)
        assertTrue(calls.skips.isEmpty())
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    fun `sideways swipes and swipes from the very edge change nothing`() {
        val calls = Calls()
        show(WindowInsets(0.dp, 0.dp, 0.dp, 0.dp), calls) { false }
        val video = compose.onNodeWithTag("video-tap")

        video.performTouchInput { swipe(percentOffset(0.8f, 0.5f), percentOffset(0.2f, 0.55f), 300) }
        video.performTouchInput { swipe(percentOffset(0.8f, 0.01f), percentOffset(0.8f, 0.6f), 300) }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertTrue("changed ${calls.levels}", calls.changed.isEmpty())
        assertTrue(calls.skips.isEmpty())
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-port-mdpi")
    fun `one tap on the video shows and hides the controls, once a second tap can't follow`() {
        var visible by mutableStateOf(true)
        val calls = Calls().apply { onTap = { visible = !visible } }
        show(WindowInsets(0.dp, 0.dp, 0.dp, 24.dp), calls) { visible }
        val picture = bounds("video-area")

        compose.onNodeWithTag("video-tap").performTouchInput { click(percentOffset(0.2f, 0.3f)) }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithTag("video-controls").assertDoesNotExist()
        assertEquals("the video doesn't move", picture, bounds("video-area"))

        compose.onNodeWithTag("video-tap").performTouchInput { click(percentOffset(0.2f, 0.3f)) }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithTag("video-controls").assertExists()
        assertEquals(2, calls.taps)
        assertTrue(calls.skips.isEmpty())
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-port-mdpi")
    fun `a double tap skips 10 seconds that way, and each further tap 10 more`() {
        val calls = Calls()
        show(WindowInsets(0.dp, 0.dp, 0.dp, 24.dp), calls) { false }
        val video = compose.onNodeWithTag("video-tap")

        video.performTouchInput { doubleClick(percentOffset(0.8f, 0.4f)) }
        compose.waitForIdle()
        assertEquals(listOf(10_000L), calls.skips)
        compose.onNodeWithText("10 seconds").assertExists()

        video.performTouchInput { click(percentOffset(0.8f, 0.4f)) }
        compose.waitForIdle()
        assertEquals(listOf(10_000L, 10_000L), calls.skips)
        compose.onNodeWithText("20 seconds").assertExists()

        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onNodeWithTag("video-skip-feedback").assertDoesNotExist()

        video.performTouchInput { doubleClick(percentOffset(0.2f, 0.4f)) }
        compose.waitForIdle()
        assertEquals(-10_000L, calls.skips.last())
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals("a double tap never shows or hides the controls", 0, calls.taps)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-port-mdpi")
    fun `tapping the aspect button moves on and names the choice, and holding it opens the list`() {
        var aspect by mutableStateOf(VideoAspect.BEST_FIT)
        val calls = Calls().apply { onNextAspect = { aspect = aspect.next() } }
        compose.setContent {
            VideoPlayerLayout(
                state.copy(aspect = aspect), calls.actions, true, controlInsets = WindowInsets(0.dp, 0.dp, 0.dp, 24.dp),
            ) { Box(it) }
        }
        val button = compose.onNodeWithTag("video-aspect")
        compose.onNodeWithTag("video-aspect-name").assertDoesNotExist()

        button.performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("video-aspect-name").assertTextEquals("Fit screen")
        button.assertContentDescriptionEquals("Aspect ratio: Fit screen")
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onNodeWithTag("video-aspect-name").assertDoesNotExist()

        button.performTouchInput { longClick() }
        compose.waitForIdle()
        assertEquals(1, calls.nextAspects)
        assertEquals(1, calls.aspectLists)
    }

    @Test fun `controls hide after a pause, but not while dragging and not right after use`() {
        var dragging by mutableStateOf(false)
        var interactions by mutableIntStateOf(0)
        var hidden = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            AutoHideControls(visible = true, playing = true, dragging, interactions, enabled = true) { hidden++ }
        }
        // A change is applied and recomposed on the next frame, as it would be on screen.
        fun change(block: () -> Unit) {
            compose.runOnUiThread {
                block()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeByFrame()
        }
        fun wait(ms: Long) = compose.mainClock.advanceTimeBy(ms)
        compose.mainClock.advanceTimeByFrame()

        wait(CONTROLS_TIMEOUT_MS - 500)
        assertEquals(0, hidden)
        change { interactions++ } // Used: the timer starts again.
        wait(CONTROLS_TIMEOUT_MS - 500)
        assertEquals(0, hidden)
        wait(700)
        assertEquals(1, hidden)

        change { dragging = true }
        wait(CONTROLS_TIMEOUT_MS * 3)
        assertEquals("never while dragging", 1, hidden)
        change { dragging = false }
        wait(CONTROLS_TIMEOUT_MS + 200)
        assertEquals(2, hidden)
    }

    private companion object {
        val SLACK = 0.5.dp
    }
}
