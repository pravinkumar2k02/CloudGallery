package app.ptgallery

import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.telegram.FakeTelegramGateway
import app.ptgallery.di.AppDirectories
import app.ptgallery.di.Clock
import app.ptgallery.faces.PeopleRepository
import app.ptgallery.lock.AppLockManager
import app.ptgallery.lock.AuthResult
import app.ptgallery.testing.FakeAuthenticator
import app.ptgallery.testing.FakeMediaSource
import app.ptgallery.testing.Harness
import app.ptgallery.testing.InMemoryCredentials
import app.ptgallery.testing.InMemorySettings
import app.ptgallery.testing.MOBILE
import app.ptgallery.testing.PASSPHRASE
import app.ptgallery.testing.WIFI
import app.ptgallery.testing.content
import app.ptgallery.ui.PtgApp
import app.ptgallery.ui.RootViewModel
import app.ptgallery.ui.auth.AuthViewModel
import app.ptgallery.ui.auth.LoginActions
import app.ptgallery.ui.auth.LoginScreen
import app.ptgallery.ui.backup.BackupViewModel
import app.ptgallery.ui.backup.DashboardNavigation
import app.ptgallery.ui.backup.DashboardScreen
import app.ptgallery.ui.backup.QueueScreen
import app.ptgallery.ui.gallery.GalleryCallbacks
import app.ptgallery.ui.gallery.GalleryUiState
import app.ptgallery.ui.gallery.TimelineScreen
import app.ptgallery.ui.onboarding.OnboardingScreen
import app.ptgallery.sync.RemoteTaskStarter
import app.ptgallery.ui.nav.restoreCallbacks
import app.ptgallery.ui.restore.BackupItemSource
import app.ptgallery.ui.restore.BrowserServices
import app.ptgallery.ui.restore.RestoreScreen
import app.ptgallery.ui.restore.RestoreViewModel
import app.ptgallery.ui.settings.NetworkSettingsScreen
import app.ptgallery.ui.settings.SettingsViewModel
import dagger.Lazy
import java.io.File
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Compose UI driving the real view models; only platform and Telegram boundaries are fakes. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class UiFlowTest {
    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "ui-test-${UUID.randomUUID()}").apply { mkdirs() }
    private val harnesses = ArrayList<Harness>()
    private val models = ArrayList<ViewModel>()

    // Runs before the screen is torn down, so everything using the databases stops first.
    @After fun cleanUp() {
        models.forEach { it.viewModelScope.cancel() }
        harnesses.forEach { it.close() }
        root.deleteRecursively()
    }

    private fun harness(
        telegram: FakeTelegramGateway? = null,
        createVault: Boolean = true,
        media: FakeMediaSource = FakeMediaSource(),
    ) = Harness(context, root, telegram, createVault, media).also { harnesses += it }

    private fun <T : ViewModel> tracked(model: T) = model.also { models += it }

    private fun waitFor(text: String, timeoutMs: Long = 15_000) =
        compose.waitUntilAtLeastOneExists(hasText(text, substring = true), timeoutMs)

    private fun waitForTag(tag: String, timeoutMs: Long = 15_000) =
        compose.waitUntilAtLeastOneExists(hasTestTag(tag), timeoutMs)

    @Test fun onboardingExplainsPrivacyBeforeAskingForAccess() {
        var asked = false
        var finished = false
        compose.setContent { OnboardingScreen(onAllowAccess = { asked = true }, onFinish = { finished = true }) }
        compose.onNodeWithText("Encrypted before it leaves").assertIsDisplayed()
        compose.onNodeWithTag("onboarding-next").performClick()
        compose.onNodeWithText("What Telegram can see").assertIsDisplayed()
        compose.onNodeWithTag("onboarding-next").performClick()
        compose.onNodeWithText("You hold the keys").assertIsDisplayed()
        compose.onNodeWithTag("onboarding-next").performClick()
        assertTrue(!asked && !finished)
        compose.onNodeWithTag("skip-access").performClick()
        assertTrue(finished && !asked)
    }

    @Test fun loginWalksThroughPhoneCodeAndTwoStepPassword() {
        val gateway = FakeTelegramGateway(File(root, "login"))
        val viewModel = tracked(AuthViewModel(gateway, InMemoryCredentials()))
        val noop = {}
        compose.setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            LoginScreen(
                state,
                LoginActions(
                    viewModel::submitPhone, viewModel::submitCode, viewModel::resendCode, viewModel::submitPassword,
                    viewModel::submitEmail, viewModel::submitEmailCode, viewModel::connect, noop, viewModel::logOut, noop,
                ),
                noop,
            )
        }
        waitForTag("phone-field")
        compose.onNodeWithTag("phone-field").performTextInput("123")
        compose.onNodeWithTag("send-code").performScrollTo().performClick()
        waitFor("doesn't accept that phone number")

        compose.onNodeWithTag("phone-field").performTextClearance()
        compose.onNodeWithTag("phone-field").performTextInput("+14155552672")
        compose.onNodeWithTag("send-code").performScrollTo().performClick()
        waitForTag("code-field")
        compose.onNodeWithTag("resend-code").assertIsNotEnabled()

        compose.onNodeWithTag("code-field").performTextInput("99999")
        compose.onNodeWithTag("submit-code").performClick()
        waitFor("That code isn't right")
        compose.onNodeWithTag("code-field").performTextClearance()
        compose.onNodeWithTag("code-field").performTextInput("00000")
        compose.onNodeWithTag("submit-code").performClick()
        waitFor("That code has expired")
        compose.onNodeWithTag("code-field").performTextClearance()
        compose.onNodeWithTag("code-field").performTextInput("12345")
        compose.onNodeWithTag("submit-code").performClick()

        waitForTag("password-field")
        compose.onNodeWithTag("password-field").performTextInput("wrong")
        compose.onNodeWithTag("submit-password").performClick()
        waitFor("two-step verification password isn't right")
        compose.onNodeWithTag("password-field").performTextClearance()
        compose.onNodeWithTag("password-field").performTextInput("fake-password")
        compose.onNodeWithTag("submit-password").performClick()
        waitFor("You're signed in.")
        assertTrue(gateway.authState.value is TelegramAuthState.Authorized)
    }

    @Test fun floodWaitDisablesSubmittingAndAnExpiredSessionIsExplained() {
        val gateway = FakeTelegramGateway(File(root, "flood"))
        val viewModel = tracked(AuthViewModel(gateway, InMemoryCredentials()))
        compose.setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            LoginScreen(
                state,
                LoginActions(
                    viewModel::submitPhone, viewModel::submitCode, viewModel::resendCode, viewModel::submitPassword,
                    viewModel::submitEmail, viewModel::submitEmailCode, viewModel::connect, {}, viewModel::logOut, {},
                ),
                {},
            )
        }
        waitForTag("phone-field")
        compose.onNodeWithTag("phone-field").performTextInput("+14155552429")
        compose.onNodeWithTag("send-code").performScrollTo().performClick()
        waitFor("Telegram asks you to wait")
        compose.onNodeWithTag("send-code").assertIsNotEnabled()

        gateway.expireSession()
        waitFor("Your previous session ended")
    }

    @Test fun wifiOnlyBlocksBackupOverMobileDataAndResumesOnWifi() {
        val app = harness()
        app.network.state.value = MOBILE
        val key = app.media.add("a.jpg", content(8_000, 1))
        runBlocking { app.scanner.scan() }
        val viewModel = tracked(
            BackupViewModel(
                app.database, app.repository, app.scheduler, app.supervisor, app.settings, app.network, app.telegram,
                app.vaults, InMemoryCredentials(), app.sizeLimits, app.manualBackup,
            ),
        )
        compose.setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            DashboardScreen(
                state, DashboardNavigation({}, {}, {}, {}, {}, {}, {}), viewModel::backupNow, viewModel::setPaused,
                viewModel::retryFailed, viewModel::messageShown,
            )
        }
        waitFor("Waiting for Wi-Fi")
        compose.onNodeWithTag("backup-now").performScrollTo().performClick()
        compose.waitUntil(15_000) { runBlocking { app.status(key) } == BackupStatus.WAITING_FOR_WIFI }
        assertEquals(0, app.telegram.completedUploads)

        app.network.state.value = WIFI
        waitFor("Ready: pending items can upload now")
        compose.onNodeWithTag("backup-now").performScrollTo().performClick()
        compose.waitUntil(30_000) { runBlocking { app.status(key) } == BackupStatus.BACKED_UP }
        waitFor("Up to date")
    }

    @Test fun mobileDataNeedsAOneTimeWarning() {
        val app = harness()
        val viewModel = tracked(
            SettingsViewModel(
                context, app.settings, app.telegram, app.maintenance, app.restore, app.scheduler, FakeAuthenticator(),
                AppDirectories(context), PeopleRepository(app.database, app.settings) { 1 }, app.sizeLimits,
                app.taskControl, app.database, app.vaults, InMemoryCredentials(),
            ),
        )
        compose.setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            NetworkSettingsScreen(viewModel, state) {}
        }
        waitForTag("mode-wifi-mobile")
        compose.onNodeWithTag("mode-wifi-mobile").performClick()
        waitFor("Use mobile data for backup?")
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(BackupMode.WIFI_ONLY, runBlocking { app.settings.current() }.backupMode)

        compose.onNodeWithTag("mode-wifi-mobile").performClick()
        compose.onNodeWithText("Allow mobile data").performClick()
        compose.waitUntil(10_000) { runBlocking { app.settings.current() }.backupMode == BackupMode.WIFI_OR_MOBILE }

        compose.onNodeWithTag("mode-wifi-only").performScrollTo().performClick()
        compose.onNodeWithTag("mode-wifi-mobile").performClick()
        compose.waitUntil(10_000) { runBlocking { app.settings.current() }.backupMode == BackupMode.WIFI_OR_MOBILE }
        compose.onNodeWithText("Use mobile data for backup?").assertDoesNotExist()
    }

    @Test fun queueItemsCanBePausedResumedAndRemoved() {
        val app = harness()
        val key = app.media.add("holiday.jpg", content(4_000, 2))
        runBlocking { app.scanAndQueue() }
        val viewModel = tracked(
            BackupViewModel(
                app.database, app.repository, app.scheduler, app.supervisor, app.settings, app.network, app.telegram,
                app.vaults, InMemoryCredentials(), app.sizeLimits, app.manualBackup,
            ),
        )
        compose.setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            QueueScreen(
                state, viewModel::setPaused, viewModel::pause, viewModel::resume, viewModel::remove,
                viewModel::messageShown, viewModel::reevaluateSkipped,
            ) {}
        }
        waitForTag("queue-$key")
        fun menu(item: String) {
            compose.onAllNodesWithContentDescription("Queue item actions")[0].performClick()
            compose.onNodeWithText(item).performClick()
        }
        menu("Pause")
        compose.waitUntil(10_000) { runBlocking { app.status(key) } == BackupStatus.PAUSED }
        waitFor("Paused by you")
        menu("Resume")
        compose.waitUntil(10_000) { runBlocking { app.status(key) } == BackupStatus.QUEUED }

        compose.onNodeWithTag("queue-pause-all").performClick()
        waitFor("All uploads are paused.")
        compose.onNodeWithTag("queue-pause-all").performClick()

        menu("Cancel and remove")
        waitFor("The queue is empty")
        assertEquals(BackupStatus.DISCOVERED, runBlocking { app.status(key) })
    }

    @Test fun restoreOnANewDeviceUnlocksDownloadsAndExportsOnlyAfterConfirmation() {
        val original = harness()
        original.media.add("IMG_restore.jpg", content(6_000, 3))
        original.media.add("VID_restore.mp4", content(50_000, 4), MediaKind.VIDEO)
        runBlocking { original.backUpEverything() }
        val device = harness(original.telegram, createVault = false)
        val viewModel = tracked(
            RestoreViewModel(
                SavedStateHandle(),
                BrowserServices(device.restore, device.maintenance, device.scheduler, device.settings, device.previews),
                BackupItemSource(device.database, device.thumbnails), device.database,
                RemoteTaskStarter(device.taskControl, device.network, device.restore), device.sync, device.telegram,
            ),
        )
        compose.setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            RestoreScreen(state, remember { restoreCallbacks(viewModel, {}, {}) }) {}
        }
        waitForTag("load-backup")
        compose.onNodeWithTag("load-backup").performClick()
        waitForTag("restore-secret")
        compose.onNodeWithTag("restore-secret").performTextInput("this is not the passphrase")
        compose.onNodeWithTag("load-backup").performClick()
        waitFor("doesn't open this backup", 30_000)
        compose.onNodeWithTag("restore-secret").performTextClearance()
        compose.onNodeWithTag("restore-secret").performTextInput(PASSPHRASE)
        compose.onNodeWithTag("load-backup").performClick()
        waitFor("IMG_restore.jpg", 30_000)
        waitFor("VID_restore.mp4")

        compose.onNodeWithText("Select all").performClick()
        compose.onNodeWithTag("restore-selected").performClick()
        compose.waitUntil(60_000) {
            compose.onAllNodes(hasText("Ready to view")).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 2
        }
        assertEquals("downloading never exports", 0, device.exporter.items.size)

        compose.onNodeWithText("Select all").performClick()
        compose.onNodeWithTag("export-selected").assertIsEnabled().performClick()
        assertEquals(0, device.exporter.items.size)
        compose.onNodeWithTag("confirm-export").performClick()
        compose.waitUntil(30_000) { device.exporter.items.size == 2 }
    }

    @Test fun appLockHidesContentUntilAuthenticationSucceeds() {
        val settings = InMemorySettings(AppSettings(appLockEnabled = true, onboardingComplete = false))
        val authenticator = FakeAuthenticator()
        val clock = object : Clock {
            override fun now() = System.currentTimeMillis()
            override fun elapsed() = android.os.SystemClock.elapsedRealtime()
        }
        val lock = AppLockManager(settings, clock::elapsed)
        val telegram = FakeTelegramGateway(File(root, "lock"))
        val viewModel = tracked(
            RootViewModel(
                context, settings, lock, authenticator, clock,
                Lazy { error("not needed while locked") }, Lazy { telegram },
            ),
        )
        runBlocking { lock.onStart() }
        authenticator.results.add(AuthResult.CANCELLED)
        compose.setContent { PtgApp(viewModel) }

        waitForTag("lock-screen")
        compose.waitUntil(10_000) { authenticator.requests.isNotEmpty() }
        compose.onNodeWithTag("onboarding-title").assertDoesNotExist()

        authenticator.results.add(AuthResult.FAILED)
        compose.onNodeWithText("Unlock").performClick()
        waitFor("Authentication failed")
        compose.onNodeWithTag("onboarding-title").assertDoesNotExist()

        authenticator.results.add(AuthResult.SUCCESS)
        compose.onNodeWithText("Unlock").performClick()
        waitForTag("onboarding-title")
        compose.onNodeWithTag("lock-screen").assertDoesNotExist()
    }

    @Test fun deniedPermissionExplainsAndOffersThePhotoPicker() {
        var requested = 0
        var picked = 0
        val callbacks = GalleryCallbacks(
            {}, {}, {}, {}, {}, { _, _ -> }, { _, _ -> }, {}, {}, {},
            requestAccess = { requested++ }, pick = { picked++ }, messageShown = {},
        )
        compose.setContent {
            TimelineScreen(GalleryUiState(loading = false, access = MediaAccess.NONE), callbacks, {}, {})
        }
        compose.onNodeWithText("Photo access is off").assertIsDisplayed()
        compose.onNodeWithText("Allow access").performClick()
        compose.onNodeWithText("Choose specific photos instead").performClick()
        assertEquals(1, requested)
        assertEquals(1, picked)
    }
}
