package app.ptgallery

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Launches the real application: the full dependency graph, Android Keystore, the
 * encrypted database, DataStore and WorkManager. Nothing is faked. Telegram is not
 * contacted because no sign-in is started.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AppLaunchTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun launchesThroughOnboardingAndEveryTopLevelScreen() {
        compose.waitUntil(30_000) {
            listOf("onboarding-title", "tab-photos").any {
                compose.onAllNodes(hasTestTag(it)).fetchSemanticsNodes().isNotEmpty()
            }
        }
        if (compose.onAllNodes(hasTestTag("onboarding-title")).fetchSemanticsNodes().isNotEmpty()) {
            repeat(3) { compose.onNodeWithTag("onboarding-next").performClick() }
            compose.onNodeWithTag("skip-access").performClick()
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("tab-backup"), 30_000)

        listOf("albums" to "Albums", "people" to "People", "videos" to "Videos", "photos" to "Photos").forEach { (tab, title) ->
            compose.onNodeWithTag("tab-$tab").performClick()
            compose.waitUntilAtLeastOneExists(hasText(title), 15_000)
            // Settings is on every tab, and Back returns to it.
            compose.waitUntilAtLeastOneExists(hasTestTag("open-settings"), 15_000)
            compose.onNodeWithTag("open-settings").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Diagnostics"), 15_000)
            Espresso.pressBack()
            compose.waitUntilAtLeastOneExists(hasText(title), 15_000)
            compose.onNodeWithText("Diagnostics").assertDoesNotExist()
        }
        compose.onNodeWithTag("tab-backup").performClick()
        // The status card reads the encrypted database through the real graph.
        compose.waitUntilAtLeastOneExists(hasTestTag("status-card"), 30_000)
        compose.onNodeWithTag("status-card").assertExists()
        compose.onNodeWithText("Network policy").assertExists()

        compose.onNodeWithTag("tab-photos").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("open-settings"), 15_000)
        compose.onNodeWithTag("open-settings").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Diagnostics"), 15_000)
        compose.onNodeWithText("Diagnostics").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasText("TDLib version"), 30_000)
        compose.onNodeWithText("TDLib version").assertIsDisplayed()
    }
}
