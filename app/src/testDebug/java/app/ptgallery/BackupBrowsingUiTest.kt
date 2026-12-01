package app.ptgallery

import android.app.Application
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import app.ptgallery.common.gallery.BrowserSelection
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.recovery.RecoveryCategory
import app.ptgallery.common.recovery.RecoveryNote
import app.ptgallery.common.recovery.RepairAction
import app.ptgallery.data.db.PreviewStatus
import app.ptgallery.data.db.RecoveryItemEntity
import app.ptgallery.data.db.RemoteTaskEntity
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.db.RemoteTaskPhase
import app.ptgallery.data.db.RemoteTaskStatus
import app.ptgallery.data.db.RestoreJobEntity
import app.ptgallery.data.db.RestoreStatus
import app.ptgallery.data.settings.DuplicatePolicy
import app.ptgallery.ui.restore.AlbumContent
import app.ptgallery.ui.restore.BackupItem
import app.ptgallery.ui.restore.BrowserCallbacks
import app.ptgallery.ui.restore.BrowserUiState
import app.ptgallery.ui.restore.RecoveryCallbacks
import app.ptgallery.ui.restore.RecoveryRow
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
import app.ptgallery.ui.restore.scanOutcomeText
import app.ptgallery.ui.restore.ViewerPhase
import app.ptgallery.ui.restore.viewerPhase
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Opening and selecting backed-up items, and what the restore screens show. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h2000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupBrowsingUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val folder = TemporaryFolder()

    private val first = "1".repeat(32)
    private val second = "2".repeat(32)

    private fun item(
        id: String,
        name: String = "IMG_$id.jpg",
        remote: RemoteAvailability = RemoteAvailability.AVAILABLE,
        local: LocalAvailability = LocalAvailability.DELETED,
        localUri: String? = null,
        job: RestoreJobEntity? = null,
    ) = BackupItem(
        id, MediaKind.PHOTO, name, 1_700_000_000_000, 1_000, "Holiday", local, remote, localUri, job,
        PreviewStatus.UNAVAILABLE, null,
    )

    private fun job(status: RestoreStatus, done: Long = 0, total: Long = 0, path: String? = null, error: String? = null) =
        RestoreJobEntity(first, status, done, total, error, path, createdAtMs = 1, updatedAtMs = 1)

    /** Plays the view model: keeps the selection and records what the screen asked for. */
    private class Browser {
        var selection by mutableStateOf(emptySet<String>())
        val opened = ArrayList<String>()
        val exported = ArrayList<List<String>>()
        var backs = 0
        val callbacks = BrowserCallbacks(
            open = { opened += it },
            toggle = { selection = BrowserSelection.toggle(selection, it) },
            select = { selection = it.toSet() },
            download = {},
            restoreToDevice = { ids, _, _: DuplicatePolicy -> exported += ids },
            deleteFromBackup = {},
            confirmMobile = {},
            dismissMobile = {},
            needPreview = {},
            retryPreview = {},
            brokenPreview = {},
            messageShown = {},
        )

        fun state() = BrowserUiState(selection = selection)
    }

    private fun config(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config

    private fun pressBack() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun showAlbum(browser: Browser, content: AlbumContent) {
        compose.setContent {
            RestoreAlbumScreen(
                RestoreAlbumUiState(content, browser.state()), browser.callbacks,
                onClearSelection = { browser.selection = emptySet() }, onBack = { browser.backs++ },
            )
        }
    }

    @Test fun `a tap opens, a long press starts selecting, then taps and checkboxes toggle`() {
        val browser = Browser()
        showAlbum(browser, AlbumContent.Loaded("Holiday", listOf(item(first), item(second))))
        compose.onNodeWithTag("check-$first").assertDoesNotExist()

        compose.onNodeWithTag("restore-$first").performClick()
        assertEquals(listOf(first), browser.opened)
        assertTrue(browser.selection.isEmpty())

        compose.onNodeWithTag("restore-$first").performTouchInput { longClick() }
        assertEquals(setOf(first), browser.selection)
        compose.onNodeWithTag("check-$first").assertIsDisplayed().assertIsOn()
        compose.onNodeWithTag("check-$second").assertIsOff()

        compose.onNodeWithTag("restore-$second").performClick() // A tap toggles while selecting.
        assertEquals(setOf(first, second), browser.selection)
        compose.onNodeWithTag("check-$second").performClick()
        assertEquals(setOf(first), browser.selection)
        assertEquals("selecting never opens", listOf(first), browser.opened)

        pressBack()
        assertTrue("Back leaves selection first", browser.selection.isEmpty())
        assertEquals(0, browser.backs)
        compose.onNodeWithTag("check-$first").assertDoesNotExist()
    }

    @Test fun `screen readers get open and select as separate actions`() {
        val browser = Browser()
        showAlbum(browser, AlbumContent.Loaded("Holiday", listOf(item(first))))

        val resting = config("restore-$first")
        assertEquals("Open", resting[SemanticsActions.OnClick].label)
        assertEquals("Select", resting[SemanticsActions.OnLongClick].label)
        assertEquals(listOf("Select"), resting[SemanticsActions.CustomActions].map { it.label })
        assertFalse(resting.contains(SemanticsProperties.Selected))
        compose.runOnUiThread { resting[SemanticsActions.CustomActions].single().action() }
        compose.waitForIdle()

        assertEquals(setOf(first), browser.selection)
        assertTrue(browser.opened.isEmpty())
        val selecting = config("restore-$first")
        assertEquals("Toggle selection", selecting[SemanticsActions.OnClick].label)
        assertEquals(true, selecting[SemanticsProperties.Selected])
    }

    @Test fun `a missing backup says so, and a tap opens it rather than selecting it`() {
        val browser = Browser()
        showAlbum(browser, AlbumContent.Loaded("Holiday", listOf(item(first, remote = RemoteAvailability.MISSING))))

        // Under the tile, and in place of its picture.
        compose.onAllNodesWithText("Remote file unavailable", useUnmergedTree = true)
            .assertCountEquals(2)[0].assertIsDisplayed()
        compose.onNodeWithTag("restore-$first").performClick()

        assertEquals(listOf(first), browser.opened)
        assertTrue(browser.selection.isEmpty())
    }

    @Test fun `a missing album says so and goes back without showing anything else`() {
        val browser = Browser()
        showAlbum(browser, AlbumContent.Missing)

        compose.onNodeWithText("Album not found").assertIsDisplayed()
        compose.onNodeWithTag("album-grid").assertDoesNotExist()
        compose.onNodeWithTag("album-missing-back").performClick()

        assertEquals(1, browser.backs)
    }

    @Test fun `the restore timeline and its search open on a tap and select on a long press`() {
        val browser = Browser()
        val items = listOf(item(first, name = "beach.jpg"), item(second, name = "city.jpg"))
        compose.setContent {
            RestoreScreen(
                RestoreUiState(loading = false, signedIn = true, items = items, browser = browser.state()),
                RestoreCallbacks(
                    browser.callbacks, TaskCardActions({}, {}, {}, {}, {}, {}), {}, {}, {}, {},
                    clearSelection = { browser.selection = emptySet() }, clearPreviews = {},
                ),
                onBack = { browser.backs++ },
            )
        }

        compose.onNodeWithTag("restore-$first").performClick()
        compose.onNodeWithTag("restore-$second").performTouchInput { longClick() }
        assertEquals(listOf(first), browser.opened)
        assertEquals(setOf(second), browser.selection)
        pressBack()
        assertTrue(browser.selection.isEmpty())

        compose.onNodeWithTag("backup-search").performTextInput("city")
        compose.onNodeWithTag("search-count").assertTextEquals("1 result")
        compose.onNodeWithTag("restore-$first").assertDoesNotExist()
        compose.onNodeWithTag("restore-$second").performClick()
        assertEquals(listOf(first, second), browser.opened)
        assertEquals(0, browser.backs)
    }

    // Recovery scan -------------------------------------------------------------------------

    private fun row(id: String, category: RecoveryCategory, vararg actions: RepairAction) = RecoveryRow(
        RecoveryItemEntity("run", "o:$id", category, RecoveryNote.NONE, id, null, 1_000, 1, 1),
        "IMG_$id.jpg", null, item(id), actions.toSet(),
    )

    private fun task(status: RemoteTaskStatus, summary: String = "") = RemoteTaskEntity(
        RemoteTaskKind.RECOVERY, "run", status, RemoteTaskPhase.VERIFY, summary = summary, startedAtMs = 1,
        updatedAtMs = 1,
    )

    private class Recovery(val browser: Browser = Browser()) {
        val calls = ArrayList<String>()
        val callbacks = RecoveryCallbacks(
            browser.callbacks,
            TaskCardActions(
                { calls += "start" }, {}, { calls += "resume" }, {}, { calls += "cancel" }, {},
            ),
            confirmStart = {}, dismissStart = {}, openLocal = {},
            backUp = { calls += "backUp:$it" }, removeEntries = {},
            clearSelection = { browser.selection = emptySet() },
        )
    }

    @Test fun `recovery results open, select and only offer actions that can succeed`() {
        val recovery = Recovery()
        val protectedId = "3".repeat(32)
        val rows = listOf(
            row(first, RecoveryCategory.DELETED_LOCALLY, RepairAction.RESTORE),
            row(second, RecoveryCategory.DELETED_LOCALLY, RepairAction.RESTORE),
            row(protectedId, RecoveryCategory.PROTECTED),
        )
        compose.setContent {
            RecoveryScreen(
                RecoveryUiState(
                    loading = false, signedIn = true, task = task(RemoteTaskStatus.COMPLETED), rows = rows,
                    browser = recovery.browser.state(),
                ),
                recovery.callbacks,
            ) {}
        }

        compose.onNodeWithTag("category-DELETED_LOCALLY").assertTextContains("Deleted from device (2)")
        compose.onNodeWithTag("category-PROTECTED").assertTextContains("Protected (1)")
        compose.onNodeWithTag("recovery-o:$first").performClick()
        assertEquals(listOf(first), recovery.browser.opened)

        compose.onNodeWithTag("recovery-o:$first").performTouchInput { longClick() }
        compose.onNodeWithTag("recovery-check-o:$first").assertIsOn()
        compose.onNodeWithTag("select-category").performClick()
        assertEquals(setOf("o:$first", "o:$second"), recovery.browser.selection)
        compose.onNodeWithTag("restore-results").assertTextContains("Restore selected (2)")
        compose.onNodeWithTag("back-up-results").assertDoesNotExist()
        compose.onNodeWithTag("remove-results").assertDoesNotExist()
        pressBack()

        compose.onNodeWithTag("category-PROTECTED").performClick()
        compose.onNodeWithTag("action-o:$protectedId").assertDoesNotExist()
    }

    @Test fun `a cancelled recovery scan says so, with counts, and offers to resume or start again`() {
        val recovery = Recovery()
        compose.setContent {
            RecoveryScreen(
                RecoveryUiState(
                    loading = false, signedIn = true,
                    task = task(RemoteTaskStatus.CANCELLED, """{"checked":7,"unreadable":1,"localScanned":true}"""),
                    rows = listOf(row(first, RecoveryCategory.DELETED_LOCALLY, RepairAction.RESTORE)),
                ),
                recovery.callbacks,
            ) {}
        }

        compose.onNodeWithTag("scan-cancelled").assertTextEquals("Recovery scan cancelled.")
        compose.onNodeWithTag("scan-outcome").assertTextContains("Checked 7 items; 2 need attention.", substring = true)
        compose.onNodeWithTag("resume-recovery").performClick()
        compose.onNodeWithTag("start-recovery").performClick()

        assertEquals(listOf("resume", "start"), recovery.calls)
    }

    @Test fun `media access is only blamed once the scan actually looked at the phone`() {
        fun outcome(phase: RemoteTaskPhase) = scanOutcomeText(
            RecoveryUiState(task = task(RemoteTaskStatus.CANCELLED, """{"checked":1}""").copy(phase = phase)),
        )

        assertEquals("Checked 1 item; 0 need attention.", outcome(RemoteTaskPhase.CONNECT))
        assertEquals("Checked 1 item; 0 need attention.", outcome(RemoteTaskPhase.LOCAL_SCAN))
        assertTrue("media access" in outcome(RemoteTaskPhase.LIST))
    }

    @Test fun `a running recovery scan can be cancelled`() {
        val recovery = Recovery()
        compose.setContent {
            RecoveryScreen(
                RecoveryUiState(loading = false, signedIn = true, task = task(RemoteTaskStatus.RUNNING)),
                recovery.callbacks,
            ) {}
        }

        compose.onNodeWithTag("cancel-recovery").performClick()

        assertEquals(listOf("cancel"), recovery.calls)
    }

    // Viewer --------------------------------------------------------------------------------

    @Test fun `the viewer never presents a missing or damaged backup as available`() {
        assertEquals(ViewerPhase.NotFound, viewerPhase(null, needsConnection = false, cancelled = false))
        assertEquals(
            ViewerPhase.Show("content://media/1", fromDevice = true),
            viewerPhase(item(first, remote = RemoteAvailability.MISSING, localUri = "content://media/1"), false, false),
        )
        assertEquals(ViewerPhase.Unavailable(false), viewerPhase(item(first, remote = RemoteAvailability.MISSING), false, false))
        assertEquals(ViewerPhase.Unavailable(true), viewerPhase(item(first, remote = RemoteAvailability.CORRUPTED), true, false))
        assertEquals(ViewerPhase.NeedsConnection, viewerPhase(item(first), true, false))
        assertEquals(ViewerPhase.Cancelled, viewerPhase(item(first), false, true))
        assertEquals(ViewerPhase.Working(RestoreStatus.QUEUED, null), viewerPhase(item(first), false, false))
        assertEquals(
            ViewerPhase.Working(RestoreStatus.DOWNLOADING, 25),
            viewerPhase(item(first, job = job(RestoreStatus.DOWNLOADING, 1, 4)), false, false),
        )
        assertTrue(viewerPhase(item(first, job = job(RestoreStatus.FAILED, error = "x")), false, false) is ViewerPhase.Failed)
        val copy = File(folder.root, "copy.jpg").apply { writeText("x") }
        assertEquals(
            ViewerPhase.Show(Uri.fromFile(copy).toString(), fromDevice = false),
            viewerPhase(item(first, job = job(RestoreStatus.READY, path = copy.absolutePath)), false, false),
        )
    }

    @Test fun `the viewer offers cancel, retry or this connection and restores deleted originals`() {
        val browser = Browser()
        val calls = ArrayList<String>()
        var phase by mutableStateOf<ViewerPhase>(ViewerPhase.Working(RestoreStatus.DOWNLOADING, 40))
        var shown by mutableStateOf(item(first))
        compose.setContent {
            RestoreViewerScreen(
                RestoreViewerUiState(shown, phase),
                browser.callbacks,
                RestoreViewerActions({ calls += "retry" }, { calls += "once" }, { calls += "cancel" }, {}),
            ) {}
        }

        compose.onNodeWithTag("viewer-progress").assertTextEquals("Downloading 40%")
        compose.onNodeWithTag("cancel-open").performClick()
        phase = ViewerPhase.Failed("The download failed.")
        compose.onNodeWithTag("retry-open").performClick()
        phase = ViewerPhase.NeedsConnection
        compose.onNodeWithTag("open-once").performClick()
        phase = ViewerPhase.Unavailable(corrupted = false)
        compose.onNodeWithTag("viewer-notice").assertTextContains("Remote file unavailable", substring = true)
        assertEquals(listOf("cancel", "retry", "once"), calls)

        compose.onNodeWithTag("viewer-state").assertTextEquals("Backed up · Deleted from device")
        compose.onNodeWithTag("restore-to-device").performClick()
        assertTrue("nothing is exported before confirming", browser.exported.isEmpty())
        compose.onNodeWithTag("confirm-export").performClick()
        assertEquals(listOf(listOf(first)), browser.exported)
        assertNull(browser.opened.firstOrNull())

        shown = item(first, job = job(RestoreStatus.EXPORTED))
        compose.onNodeWithTag("viewer-state").assertTextEquals("Backed up · Restored to this device")
        compose.onNodeWithText("Restore again").assertIsDisplayed()
    }
}
