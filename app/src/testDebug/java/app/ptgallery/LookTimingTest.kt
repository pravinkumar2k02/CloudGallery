package app.ptgallery

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.LookTiming
import app.ptgallery.data.settings.TimingInput
import app.ptgallery.data.settings.TimingProblem
import app.ptgallery.data.settings.TimingUnit
import app.ptgallery.sync.NewUploadsFinder
import app.ptgallery.sync.NewUploadsScheduler
import app.ptgallery.sync.closedLookMinutes
import app.ptgallery.sync.openLookMs
import app.ptgallery.ui.settings.TimingEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The times the user can set for looking for files added from the PC. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LookTimingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun valid(text: String, unit: TimingUnit, range: app.ptgallery.data.settings.TimingRange) =
        (LookTiming.parse(text, unit, range) as? TimingInput.Valid)?.seconds

    private fun problem(text: String, unit: TimingUnit, range: app.ptgallery.data.settings.TimingRange) =
        (LookTiming.parse(text, unit, range) as? TimingInput.Invalid)?.problem

    @Test fun `the defaults are what the phone used before there was a choice`() {
        val settings = AppSettings()
        assertEquals(NewUploadsScheduler.WHILE_OPEN_MS, settings.openLookMs)
        assertEquals(15_000L, settings.openLookMs)
        assertEquals(60L, settings.closedLookMinutes)
    }

    @Test fun `numbers are read in the chosen unit, with a comma or a point for a fraction`() {
        assertEquals(30L, valid("30", TimingUnit.SECONDS, LookTiming.OPEN))
        assertEquals(120L, valid("2", TimingUnit.MINUTES, LookTiming.OPEN))
        assertEquals(90L, valid("1.5", TimingUnit.MINUTES, LookTiming.OPEN))
        assertEquals(90L, valid(" 1,5 ", TimingUnit.MINUTES, LookTiming.OPEN))
        assertEquals(5_400L, valid("1.5", TimingUnit.HOURS, LookTiming.CLOSED))
        assertEquals(3L * 3_600, valid("3", TimingUnit.HOURS, LookTiming.CLOSED))
    }

    @Test fun `values outside the allowed range or that are not numbers are refused`() {
        assertEquals(TimingProblem.EMPTY, problem("  ", TimingUnit.SECONDS, LookTiming.OPEN))
        for (bad in listOf("abc", "-5", "NaN", "Infinity", "1e3", "1e400", "5d", "0x10", "5 s", "--", "1.2.3")) {
            assertEquals(bad, TimingProblem.NOT_A_NUMBER, problem(bad, TimingUnit.SECONDS, LookTiming.OPEN))
        }
        assertEquals(TimingProblem.TOO_SMALL, problem("9", TimingUnit.SECONDS, LookTiming.OPEN))
        assertEquals(TimingProblem.TOO_SMALL, problem("0", TimingUnit.MINUTES, LookTiming.OPEN))
        assertEquals(10L, valid("10", TimingUnit.SECONDS, LookTiming.OPEN))
        assertEquals(TimingProblem.TOO_LARGE, problem("61", TimingUnit.MINUTES, LookTiming.OPEN))
        assertEquals(3_600L, valid("60", TimingUnit.MINUTES, LookTiming.OPEN))
        // Android never runs a repeating job more often than every 15 minutes.
        assertEquals(TimingProblem.TOO_SMALL, problem("14", TimingUnit.MINUTES, LookTiming.CLOSED))
        assertEquals(900L, valid("15", TimingUnit.MINUTES, LookTiming.CLOSED))
        assertEquals(TimingProblem.TOO_LARGE, problem("169", TimingUnit.HOURS, LookTiming.CLOSED))
        assertEquals(7L * 24 * 3_600, valid("168", TimingUnit.HOURS, LookTiming.CLOSED))
    }

    @Test fun `a damaged or old settings file can never make the look race or stall`() {
        assertEquals(10_000L, AppSettings(uploadsLookOpenSeconds = 1).openLookMs)
        assertEquals(10_000L, AppSettings(uploadsLookOpenSeconds = -50).openLookMs)
        assertEquals(3_600_000L, AppSettings(uploadsLookOpenSeconds = Long.MAX_VALUE / 2000).openLookMs)
        assertEquals(15L, AppSettings(uploadsLookClosedSeconds = 0).closedLookMinutes)
        assertEquals(7L * 24 * 60, AppSettings(uploadsLookClosedSeconds = Long.MAX_VALUE / 2).closedLookMinutes)
        assertEquals(90L, AppSettings(uploadsLookClosedSeconds = 90 * 60L).closedLookMinutes)
    }

    @Test fun `the shortest time that can be chosen is not swallowed by the finder's own pause`() {
        assertTrue(LookTiming.OPEN.minSeconds * 1_000 >= NewUploadsFinder.MINIMUM_GAP_MS)
        for (range in listOf(LookTiming.OPEN, LookTiming.CLOSED)) {
            assertTrue(range.defaultSeconds in range.minSeconds..range.maxSeconds)
            for (preset in range.presets) assertTrue(preset in range.minSeconds..range.maxSeconds)
        }
    }

    @Test fun `a saved value is shown in the largest unit that divides it and described in words`() {
        assertEquals("15" to TimingUnit.SECONDS, LookTiming.entryFor(15, LookTiming.OPEN))
        assertEquals("2" to TimingUnit.MINUTES, LookTiming.entryFor(120, LookTiming.OPEN))
        assertEquals("90" to TimingUnit.MINUTES, LookTiming.entryFor(5_400, LookTiming.CLOSED))
        assertEquals("1" to TimingUnit.HOURS, LookTiming.entryFor(3_600, LookTiming.CLOSED))
        assertEquals("1 second", LookTiming.describe(1))
        assertEquals("15 seconds", LookTiming.describe(15))
        assertEquals("1 minute", LookTiming.describe(60))
        assertEquals("90 minutes", LookTiming.describe(5_400))
        assertEquals("1 hour", LookTiming.describe(3_600))
        assertEquals("3 hours", LookTiming.describe(3 * 3_600))
    }

    @Test fun `only a valid time can be saved, and the quick choices and the default apply at once`() {
        var seconds by mutableLongStateOf(LookTiming.OPEN.defaultSeconds)
        val applied = ArrayList<Long>()
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TimingEditor("Open", "explanation", LookTiming.OPEN, seconds, "look-open") { applied += it; seconds = it }
            }
        }
        compose.onNodeWithTag("look-open-current").assertTextEquals("Now: every 15 seconds")
        // Unchanged is not something to apply.
        compose.onNodeWithTag("look-open-apply").assertIsNotEnabled()
        compose.onNodeWithTag("look-open-default").assertIsNotEnabled()

        for (bad in listOf("", "abc", "5", "-1", "0")) {
            compose.onNodeWithTag("look-open-input").performTextReplacement(bad)
            compose.onNodeWithTag("look-open-apply").assertIsNotEnabled()
        }
        compose.onNodeWithTag("look-open-input").performTextReplacement("2")
        compose.onNodeWithTag("look-open-unit-MINUTES").performClick()
        compose.onNodeWithTag("look-open-apply").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(listOf(120L), applied)
        compose.onNodeWithTag("look-open-current").assertTextEquals("Now: every 2 minutes")

        compose.onNodeWithTag("look-open-preset-30").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("look-open-current").assertTextEquals("Now: every 30 seconds")
        compose.onNodeWithTag("look-open-default").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(listOf(120L, 30L, 15L), applied)
        compose.onNodeWithTag("look-open-current").assertTextEquals("Now: every 15 seconds")
    }
}
