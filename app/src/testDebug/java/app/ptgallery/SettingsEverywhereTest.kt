package app.ptgallery

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.common.backup.BackupSizeLimit
import app.ptgallery.common.gallery.TimelineGrouping
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.MediaOrigin
import app.ptgallery.faces.DetectedFace
import app.ptgallery.faces.FaceDetectorEngine
import app.ptgallery.faces.FaceEmbedder
import app.ptgallery.faces.FaceIndexer
import app.ptgallery.faces.FaceModelSpec
import app.ptgallery.faces.FrameDecoder
import app.ptgallery.faces.PeopleRepository
import app.ptgallery.testing.Harness
import app.ptgallery.ui.backup.BackupUiState
import app.ptgallery.ui.backup.DashboardNavigation
import app.ptgallery.ui.backup.DashboardScreen
import app.ptgallery.ui.backup.HistoryScreen
import app.ptgallery.ui.backup.QueueScreen
import app.ptgallery.ui.common.AppTopBar
import app.ptgallery.ui.common.LocalOpenSettings
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.gallery.AlbumsScreen
import app.ptgallery.ui.gallery.GalleryCallbacks
import app.ptgallery.ui.gallery.GalleryUiState
import app.ptgallery.ui.gallery.MediaCollectionScreen
import app.ptgallery.ui.gallery.SearchScreen
import app.ptgallery.ui.gallery.TimelineScreen
import app.ptgallery.ui.nav.Routes
import app.ptgallery.ui.nav.openSettings
import app.ptgallery.ui.people.PeopleScreen
import app.ptgallery.ui.people.PeopleUiState
import app.ptgallery.ui.people.PeopleViewModel
import app.ptgallery.ui.people.PersonScreen
import app.ptgallery.ui.restore.AlbumContent
import app.ptgallery.ui.restore.BrowserCallbacks
import app.ptgallery.ui.restore.RecoveryCallbacks
import app.ptgallery.ui.restore.RecoveryScreen
import app.ptgallery.ui.restore.RecoveryUiState
import app.ptgallery.ui.restore.RestoreAlbumScreen
import app.ptgallery.ui.restore.RestoreAlbumUiState
import app.ptgallery.ui.restore.RestoreCallbacks
import app.ptgallery.ui.restore.RestoreScreen
import app.ptgallery.ui.restore.RestoreUiState
import app.ptgallery.ui.restore.RestoreViewerActions
import app.ptgallery.ui.restore.RestoreViewerScreen
import app.ptgallery.ui.restore.RestoreViewerUiState
import app.ptgallery.ui.restore.TaskCardActions
import app.ptgallery.ui.restore.ViewerPhase
import app.ptgallery.ui.settings.SizeLimitSection
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Settings from every screen, Back to exactly where you were, and the size-limit editor. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsEverywhereTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val folder = TemporaryFolder()

    private val browser = BrowserCallbacks({}, {}, {}, {}, { _, _, _ -> }, {}, {}, {}, {}, {}, {}, {})
    private val tasks = TaskCardActions({}, {}, {}, {}, {}, {})
    private val gallery = GalleryCallbacks({}, {}, {}, {}, {}, { _, _ -> }, { _, _ -> }, {}, {}, {}, {}, {}, {})

    private object NoFrames : FrameDecoder {
        override fun photo(uri: String): Bitmap? = null
    }

    private object NoDetector : FaceDetectorEngine {
        override suspend fun detect(upright: Bitmap) = emptyList<DetectedFace>()
        override fun close() = Unit
    }

    private object NoEmbedder : FaceEmbedder {
        override val model = FaceModelSpec("none", "none", "", 112, 8)
        override fun embed(alignedFaces: List<Bitmap>) = emptyList<FloatArray>()
        override fun close() = Unit
    }

    private fun pages(people: PeopleViewModel): List<Pair<String, @Composable () -> Unit>> {
        val idle = GalleryUiState(loading = false)
        return listOf(
            "Photos" to { TimelineScreen(idle, gallery, {}, {}) },
            "Videos and device albums" to {
                MediaCollectionScreen("Videos", idle, emptyList(), TimelineGrouping.DAY, gallery, "No videos", "None")
            },
            "Albums" to { AlbumsScreen(idle) {} },
            "Search" to { SearchScreen(idle, emptyList(), gallery, {}, {}) },
            "People" to { PeopleScreen(people, PeopleUiState(loading = false), {}, {}) },
            "Person" to { PersonScreen(people, PeopleUiState(loading = false), 1, {}, {}) },
            "Backup" to {
                DashboardScreen(
                    BackupUiState(loading = false), DashboardNavigation({}, {}, {}, {}, {}, {}, {}), {}, {}, {}, {},
                )
            },
            "Backup queue" to { QueueScreen(BackupUiState(loading = false), {}, {}, {}, {}, {}, {}, {}) },
            "Backup history" to { HistoryScreen(emptyList()) {} },
            "Restore" to {
                RestoreScreen(
                    RestoreUiState(loading = false, signedIn = true),
                    RestoreCallbacks(browser, tasks, {}, {}, {}, {}, {}, {}),
                ) {}
            },
            "Restore album" to {
                RestoreAlbumScreen(RestoreAlbumUiState(AlbumContent.Loaded("Trips", emptyList())), browser, {}, {})
            },
            "Recovery scan" to {
                RecoveryScreen(
                    RecoveryUiState(loading = false, signedIn = true),
                    RecoveryCallbacks(browser, tasks, {}, {}, {}, {}, {}, {}),
                ) {}
            },
        )
    }

    /** The area that responds to touch, which can be larger than what's drawn. */
    private fun SemanticsNodeInteraction.assertTouchTargetAtLeast(size: Dp): SemanticsNodeInteraction {
        val node = fetchSemanticsNode()
        val minimum = with(node.layoutInfo.density) { size.toPx() } - 0.5f
        val area = node.touchBoundsInRoot
        assertTrue("touch target ${area.width} × ${area.height} px", area.width >= minimum && area.height >= minimum)
        return this
    }

    @Test fun `every main screen has exactly one settings button that opens settings`() {
        val app = Harness(ApplicationProvider.getApplicationContext(), folder.root)
        val people = PeopleViewModel(
            PeopleRepository(app.database, app.settings) { 1L },
            FaceIndexer(
                app.database, NoFrames, NoDetector, NoEmbedder, app.conditions, app.settings, Dispatchers.Default,
                { 1L },
            ),
            app.settings, app.scheduler, app.database,
        )
        val pages = pages(people)
        var opened = 0
        var page by mutableIntStateOf(0)
        compose.setContent {
            CompositionLocalProvider(LocalOpenSettings provides { opened++ }) {
                key(page) { pages[page].second() }
            }
        }

        pages.forEachIndexed { index, (name, _) ->
            page = index
            compose.waitForIdle()
            assertEquals(name, 1, compose.onAllNodesWithContentDescription("Settings").fetchSemanticsNodes().size)
            compose.onNodeWithContentDescription("Settings").assertTouchTargetAtLeast(48.dp).performClick()
            compose.waitForIdle()
            assertEquals(name, index + 1, opened)
        }
        app.close()
    }

    @Test fun `the full-screen restore viewer keeps settings in its menu`() {
        var opened = 0
        compose.setContent {
            CompositionLocalProvider(LocalOpenSettings provides { opened++ }) {
                RestoreViewerScreen(
                    RestoreViewerUiState(null, ViewerPhase.NotFound), browser, RestoreViewerActions({}, {}, {}, {}),
                ) {}
            }
        }

        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Settings").performClick()

        assertEquals(1, opened)
    }

    // Navigation ----------------------------------------------------------------------------

    private lateinit var navigation: NavHostController
    private lateinit var inputMode: InputModeManager

    private fun showApp() {
        compose.setContent {
            navigation = rememberNavController()
            inputMode = LocalInputModeManager.current
            CompositionLocalProvider(LocalOpenSettings provides { openSettings(navigation) }) {
                NavHost(navigation, startDestination = "photos") {
                    composable("photos") { Origin("Photos") }
                    composable("videos") { Origin("Videos") }
                    composable(Routes.SETTINGS) {
                        ScreenScaffold("Settings page", { navigation.popBackStack() }) {
                            Button(onClick = { navigation.navigate("sub") }, Modifier.testTag("open-sub")) { Text("Sub") }
                        }
                    }
                    composable("sub") { ScreenScaffold("Sub page", { navigation.popBackStack() }, showSettings = true) {} }
                }
            }
        }
    }

    @Composable
    private fun Origin(title: String) {
        androidx.compose.material3.Scaffold(topBar = { AppTopBar(title, showSettings = true) }) { padding ->
            LazyColumn(Modifier.testTag("list"), contentPadding = padding) {
                items(100) { Text("$title row $it", Modifier.height(48.dp)) }
            }
        }
    }

    private fun route() = navigation.currentDestination?.route

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    @Test fun `back from settings returns to the same screen with its scroll position`() {
        showApp()
        compose.runOnUiThread { navigation.navigate("videos") }
        compose.waitForIdle()
        compose.onNodeWithTag("list").performScrollToIndex(60)
        compose.onNodeWithText("Videos row 60").assertIsDisplayed()

        compose.onNodeWithContentDescription("Settings").performClick()
        compose.waitForIdle()
        assertEquals(Routes.SETTINGS, route())
        back()

        assertEquals("videos", route())
        compose.onNodeWithText("Videos row 60").assertIsDisplayed()
    }

    @Test fun `settings is never stacked twice`() {
        showApp()
        compose.runOnUiThread {
            openSettings(navigation)
            openSettings(navigation) // A double tap.
        }
        compose.waitForIdle()
        compose.onNodeWithTag("open-sub").performClick()
        compose.waitForIdle()
        // From a screen under Settings, the button goes back to it instead of adding another.
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.waitForIdle()
        assertEquals(Routes.SETTINGS, route())

        back()

        assertEquals("photos", route())
    }

    @Test fun `the settings button works from a keyboard`() {
        showApp()
        // As when a key is pressed on a real keyboard: buttons take focus outside touch mode.
        compose.runOnUiThread { inputMode.requestInputMode(InputMode.Keyboard) }
        compose.waitForIdle()
        val button = compose.onNodeWithContentDescription("Settings")
        button.performSemanticsAction(SemanticsActions.RequestFocus)
        button.assertIsFocused()
        button.performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()

        assertEquals(Routes.SETTINGS, route())
    }

    // Backup file-size limit ----------------------------------------------------------------

    private fun skippedVideo(sizeBytes: Long) = LocalMediaEntity(
        mediaKey = "ms:external:7", uri = "content://media/external/video/media/7", mediaStoreId = 7,
        volumeName = "external", origin = MediaOrigin.MEDIA_STORE, kind = MediaKind.VIDEO,
        displayName = "wedding.mp4", mimeType = "video/mp4", sizeBytes = sizeBytes, takenAtMs = 1,
        dateAddedSec = 1, dateModifiedSec = 1, generation = 1, width = 1, height = 1, durationMs = 1,
        bucketId = "b", bucketName = "Camera", relativePath = "DCIM/Camera/", systemFavorite = false,
        status = BackupStatus.SKIPPED_SIZE_LIMIT,
    )

    @Test fun `the queue lists files skipped for their size with the limit, apart from failures`() {
        var reevaluated = 0
        val state = BackupUiState(
            loading = false, skipped = listOf(skippedVideo(200L * 1024 * 1024)), sizeLimitBytes = 100L * 1024 * 1024,
        )
        compose.setContent { QueueScreen(state, {}, {}, {}, {}, {}, { reevaluated++ }, {}) }

        compose.onNodeWithText("The queue is empty").assertIsDisplayed()
        compose.onNodeWithTag("queue-filter-SKIPPED").assertTextContains("(1)", substring = true).performClick()
        val row = compose.onNodeWithTag("skipped-ms:external:7")
        row.assertTextContains("wedding.mp4", substring = true)
        row.assertTextContains("Skipped: exceeds backup size limit", substring = true)
        row.assertTextContains("200 MB, over the 100 MB backup size limit", substring = true)
        compose.onNodeWithTag("queue-reevaluate").performClick()
        assertEquals(1, reevaluated)
    }

    @Test fun `only a valid size limit can be saved, and presets and no limit apply at once`() {
        var limit by mutableLongStateOf(BackupSizeLimit.NO_LIMIT)
        val applied = ArrayList<Long>()
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SizeLimitSection(limit, 0, { applied += it; limit = it }, {})
            }
        }
        compose.onNodeWithTag("size-limit-current").assertTextContains("none", substring = true)
        compose.onNodeWithTag("size-limit-input").assertDoesNotExist()
        compose.onNodeWithTag("size-limit-switch").performClick()

        for (bad in listOf("", "0", "-5", "abc", "NaN", "1e3", "99999999999999999999")) {
            compose.onNodeWithTag("size-limit-input").performTextReplacement(bad)
            compose.onNodeWithTag("size-limit-apply").assertIsNotEnabled()
        }
        compose.onNodeWithTag("size-limit-input").performTextReplacement("1.5")
        compose.onNodeWithTag("size-unit-GB").performClick()
        compose.onNodeWithTag("size-limit-apply").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(listOf(1_610_612_736L), applied)
        compose.onNodeWithTag("size-limit-current")
            .assertTextEquals("Current limit: 1.5 GB. Larger photos and videos are skipped.")

        val preset = BackupSizeLimit.PRESETS.first()
        compose.onNodeWithTag("size-preset-$preset").performScrollTo().performClick()
        compose.onNodeWithTag("size-preset-none").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf(1_610_612_736L, preset, BackupSizeLimit.NO_LIMIT), applied)
    }
}
