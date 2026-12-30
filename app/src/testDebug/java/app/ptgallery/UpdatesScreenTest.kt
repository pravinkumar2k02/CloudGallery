package app.ptgallery

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import app.ptgallery.common.update.AppVersion
import app.ptgallery.common.update.ReleaseAsset
import app.ptgallery.common.update.ReleaseInfo
import app.ptgallery.ui.settings.UpdatesActions
import app.ptgallery.ui.settings.UpdatesContent
import app.ptgallery.ui.settings.UpdatesUiState
import app.ptgallery.update.UpdateState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every state of the App updates screen, and what each of its buttons asks for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UpdatesScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val release = ReleaseInfo(
        tag = "v1.9.0", version = AppVersion.parse("1.9.0")!!, title = "Cloud Gallery 1.9.0",
        notes = "Faster thumbnails\nSeveral fixes", publishedAt = "2026-12-30",
        apk = ReleaseAsset("CloudGallery-1.9.0.apk", 95_000_000, "https://api.github.com/x", null),
    )

    private class Calls {
        val log = mutableListOf<String>()
        var metered = false
        var token = ""

        fun actions() = UpdatesActions(
            check = { log += "check" },
            install = { log += "install" },
            installDownloaded = { log += "installDownloaded" },
            cancel = { log += "cancel" },
            allowInstalls = { log += "allowInstalls" },
            setAutoCheck = { log += "auto=$it" },
            saveToken = {
                token = it
                log += "saveToken"
            },
            clearToken = { log += "clearToken" },
            messageShown = {},
            onMeteredNetwork = { metered },
        )
    }

    private fun show(update: UpdateState, calls: Calls = Calls(), configure: (UpdatesUiState) -> UpdatesUiState = { it }): Calls {
        val state = configure(UpdatesUiState(installedVersion = "1.8.0", update = update))
        compose.setContent { UpdatesContent(state, calls.actions(), {}) }
        return calls
    }

    @Test fun `before the first check only the check button asks for something`() {
        val calls = show(UpdateState.Idle)
        compose.onNodeWithText("Installed version").assertIsDisplayed()
        compose.onNodeWithText("1.8.0").assertIsDisplayed()
        compose.onNodeWithTag("check-update").assertIsEnabled().performClick()
        assertEquals(listOf("check"), calls.log)
    }

    @Test fun `a newer release shows its version, size and notes and downloads on a tap`() {
        val calls = show(UpdateState.Available(release))
        compose.onNodeWithText("Version 1.9.0 is available").assertIsDisplayed()
        compose.onNodeWithText("Faster thumbnails", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("download-update").performClick()
        assertEquals(listOf("install"), calls.log)
    }

    @Test fun `on a metered connection the download asks first`() {
        val calls = show(UpdateState.Available(release), Calls().apply { metered = true })
        compose.onNodeWithTag("download-update").performClick()
        compose.onNodeWithText("Download on this connection?").assertIsDisplayed()
        compose.onNodeWithText("The update is", substring = true).assertIsDisplayed()
        assertEquals(emptyList<String>(), calls.log)
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(emptyList<String>(), calls.log)
        compose.onNodeWithTag("download-update").performClick()
        compose.onNodeWithText("Download").performClick()
        assertEquals(listOf("install"), calls.log)
    }

    @Test fun `while downloading the progress shows and the check button is disabled`() {
        val calls = show(UpdateState.Downloading(release, 47_500_000, 95_000_000))
        compose.onNodeWithText("Downloading version 1.9.0…").assertIsDisplayed()
        compose.onNodeWithTag("check-update").assertIsNotEnabled()
        compose.onNodeWithTag("cancel-update").performClick()
        assertEquals(listOf("cancel"), calls.log)
    }

    @Test fun `a downloaded update waits for the install permission and offers the settings screen`() {
        val calls = show(UpdateState.NeedsPermission(release, File("x.apk")))
        compose.onNodeWithText("Android needs your permission", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("allow-installs").performClick()
        assertEquals(listOf("allowInstalls"), calls.log)
    }

    @Test fun `a downloaded and checked update can be installed or discarded`() {
        val calls = show(UpdateState.Ready(release, File("x.apk")))
        compose.onNodeWithTag("install-now").performClick()
        compose.onNodeWithText("Discard download").performClick()
        assertEquals(listOf("installDownloaded", "cancel"), calls.log)
    }

    @Test fun `a failure with a release can be retried and one without cannot`() {
        val calls = show(UpdateState.Failed("The download was interrupted.", release))
        compose.onNodeWithTag("update-error").assertIsDisplayed()
        compose.onNodeWithTag("retry-update").performClick()
        assertEquals(listOf("install"), calls.log)
    }

    @Test fun `a failed check has no retry button, only the check button`() {
        show(UpdateState.Failed("Couldn't reach GitHub.", null))
        compose.onNodeWithTag("update-error").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithTagCount("retry-update"))
        compose.onNodeWithTag("check-update").assertIsEnabled()
    }

    @Test fun `up to date and checking are shown`() {
        show(UpdateState.UpToDate(1L))
        compose.onNodeWithText("You have the newest version.").assertIsDisplayed()
    }

    @Test fun `the daily check switch and the debug note reach the callbacks`() {
        val calls = show(UpdateState.Idle) { it.copy(installsSupported = false, autoCheck = false) }
        compose.onNodeWithText("This is a debug build", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("auto-check").performScrollTo().performClick()
        assertEquals(listOf("auto=true"), calls.log)
    }

    @Test fun `an access token is saved only once something is typed and is then replaced by a remove button`() {
        val calls = show(UpdateState.Idle)
        compose.onNodeWithText("Save access token").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("token-field").performScrollTo().performTextInput("ghp_" + "a".repeat(36))
        compose.onNodeWithText("Save access token").assertIsEnabled().performClick()
        assertEquals(listOf("saveToken"), calls.log)
        assertEquals("ghp_" + "a".repeat(36), calls.token)
    }

    @Test fun `with a saved token the field is replaced by a remove button`() {
        val calls = show(UpdateState.Idle) { it.copy(hasToken = true) }
        compose.onNodeWithText("An access token is saved.").performScrollTo().assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithTagCount("token-field"))
        compose.onNodeWithText("Remove access token").performClick()
        assertEquals(listOf("clearToken"), calls.log)
    }

    private fun androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, *>.onAllNodesWithTagCount(tag: String): Int =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size
}
