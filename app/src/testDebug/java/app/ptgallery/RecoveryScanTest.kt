package app.ptgallery

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.backup.metadata
import app.ptgallery.common.error.AppError
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.recovery.RecoveryCategory
import app.ptgallery.common.recovery.RecoveryNote
import app.ptgallery.common.recovery.RepairAction
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.RecoveryItemEntity
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.db.RemoteTaskPhase
import app.ptgallery.data.db.RemoteTaskStatus
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.data.settings.DuplicatePolicy
import app.ptgallery.sync.RemovalResult
import app.ptgallery.sync.TaskResult
import app.ptgallery.sync.summaryData
import app.ptgallery.testing.FakeMediaSource
import app.ptgallery.testing.Harness
import app.ptgallery.testing.MOBILE
import app.ptgallery.testing.PASSPHRASE
import app.ptgallery.testing.content
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The recovery scan: its categories and actions, cancelling it at every stage, and resuming. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RecoveryScanTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(180, TimeUnit.SECONDS)

    private lateinit var app: Harness
    private val others = ArrayList<Harness>()
    private val keys = HashMap<String, String>()
    private val ids = HashMap<String, String>()
    private val bytes = listOf("kept", "deleted", "lost", "gone", "found")
        .withIndex().associate { (i, name) -> name to content(5_000 + i, 70 + i) }

    @Before fun backUpFiveItems() = runBlocking {
        app = Harness(ApplicationProvider.getApplicationContext(), folder.root)
        bytes.forEach { (name, data) -> keys[name] = app.media.add("$name.jpg", data) }
        app.backUpEverything()
        keys.forEach { (name, key) -> ids[name] = app.objectFor(key)!!.objectId }
    }

    @After fun tearDown() {
        app.close()
        others.forEach { it.close() }
    }

    private fun newDevice() = Harness(
        ApplicationProvider.getApplicationContext(), folder.root, app.telegram, createVault = false,
        media = FakeMediaSource(),
    ).also { others += it }

    private suspend fun deleteInTelegram(name: String) {
        app.telegram.deleteOutsideApp(app.database.backup().parts(ids.getValue(name)).first().messageId)
    }

    private fun deleteFromPhone(name: String) = app.media.remove(keys.getValue(name))

    /** One of each category; "new" is added after the backup. */
    private suspend fun mixedState() {
        deleteFromPhone("deleted")
        deleteFromPhone("gone")
        deleteInTelegram("lost")
        deleteInTelegram("gone")
        // This app's index never heard of "found", and the phone no longer has the file.
        app.database.backup().deleteObject(ids.getValue("found"))
        app.database.localMedia().delete(listOf(keys.getValue("found")))
        deleteFromPhone("found")
        keys["new"] = app.media.add("new.jpg", content(3_000, 99))
    }

    private val expected = mapOf(
        "kept" to RecoveryCategory.PROTECTED,
        "deleted" to RecoveryCategory.DELETED_LOCALLY,
        "lost" to RecoveryCategory.BACKUP_MISSING,
        "gone" to RecoveryCategory.UNRECOVERABLE,
        "found" to RecoveryCategory.DISCOVERED,
        "new" to RecoveryCategory.NOT_BACKED_UP,
    )

    private suspend fun results(device: Harness = app): Map<String, RecoveryItemEntity> =
        device.recoveryResults().associateBy { it.itemKey }

    private fun itemKey(name: String) = if (name == "new") "m:${keys.getValue(name)}" else "o:${ids.getValue(name)}"

    private suspend fun categories() = results().let { found ->
        expected.keys.associateWith { found[itemKey(it)]?.category }
    }

    private suspend fun allObjects(device: Harness = app) =
        device.database.backup().allObjects().map { it.objectId }.toSet()

    private suspend fun availability(name: String) =
        app.database.backup().getObject(ids.getValue(name))!!.remoteAvailability

    private suspend fun events(type: EventType) =
        app.database.events().observeRecent(500).first().count { it.type == type }

    // Categories and actions ----------------------------------------------------------------

    @Test fun `every item lands in the right category and offers only what can succeed`() = runBlocking {
        mixedState()

        val task = app.runRecovery()

        assertEquals(RemoteTaskStatus.COMPLETED, task.status)
        assertEquals(expected, categories())
        assertEquals(6, results().size)
        val actions = expected.keys.associateWith { app.recovery.actionsFor(results().getValue(itemKey(it))) }
        assertEquals(
            mapOf(
                "kept" to emptySet(),
                "deleted" to setOf(RepairAction.RESTORE),
                "lost" to setOf(RepairAction.BACK_UP_AGAIN),
                "gone" to setOf(RepairAction.REMOVE_ENTRY),
                "found" to setOf(RepairAction.RESTORE),
                "new" to setOf(RepairAction.BACK_UP),
            ),
            actions,
        )
        assertEquals("nothing is deleted by a scan", ids.values.toSet(), allObjects())
        assertEquals(1, events(EventType.RECOVERY_COMPLETED))
    }

    @Test fun `restore, back up again and remove act only on what each category allows`() = runBlocking {
        mixedState()
        app.runRecovery()
        val selection = results().keys // "Select all" across every category.

        assertEquals(2, app.recovery.restoreItems(selection, removeLocation = false, DuplicatePolicy.SKIP))
        app.restore.runPending(allowMobile = false)
        val exported = app.exporter.items.associate { it.name to it.bytes }
        assertEquals(setOf("deleted.jpg", "found.jpg"), exported.keys)
        assertArrayEquals(bytes.getValue("deleted"), exported.getValue("deleted.jpg"))

        assertEquals(2, app.recovery.backUpItems(selection).queued)
        app.engine.run()
        val replacement = app.objectFor(keys.getValue("lost"))!!
        assertNotEquals(ids.getValue("lost"), replacement.objectId)
        assertEquals(ids.getValue("lost"), replacement.previousObjectId)
        assertEquals(2, replacement.version)
        assertEquals(RemoteAvailability.AVAILABLE, replacement.remoteAvailability)
        assertEquals(BackupStatus.BACKED_UP, app.status(keys.getValue("new")))

        assertEquals(RemovalResult(1), app.recovery.removeItems(selection))
        assertNull(app.database.backup().getObject(ids.getValue("gone")))
        listOf("kept", "deleted", "found").forEach { assertNotNull(app.database.backup().getObject(ids.getValue(it))) }

        // Nothing already done is offered again.
        assertEquals(0, app.recovery.restoreItems(selection, false, DuplicatePolicy.SKIP))
        assertEquals(0, app.recovery.backUpItems(selection).queued)
        assertEquals(RemovalResult(0), app.recovery.removeItems(selection))
    }

    @Test fun `backing up again isn't offered when the size limit rules the file out`() = runBlocking {
        deleteInTelegram("lost")
        app.settings.update { it.copy(maxBackupFileBytes = 1_000) }

        app.runRecovery()

        val lost = results().getValue(itemKey("lost"))
        assertEquals(RecoveryCategory.BACKUP_MISSING, lost.category)
        assertEquals(RecoveryNote.EXCEEDS_SIZE_LIMIT, lost.note)
        assertTrue(app.recovery.actionsFor(lost).isEmpty())
        assertEquals(0, app.recovery.backUpItems(listOf(lost.itemKey)).queued)
    }

    @Test fun `with only some photos shared, a file that can't be seen isn't called deleted`() = runBlocking {
        app.media.accessLevel = MediaAccess.PARTIAL
        deleteFromPhone("deleted")

        app.runRecovery()

        val unseen = results().getValue(itemKey("deleted"))
        assertEquals(RecoveryCategory.PROTECTED, unseen.category)
        assertEquals(RecoveryNote.LOCAL_NOT_VISIBLE, unseen.note)
    }

    // Cancel and resume ---------------------------------------------------------------------

    /** The user taps Cancel while the [occurrence]th [request] to Telegram is still under way. */
    private fun cancelDuring(device: Harness, kind: RemoteTaskKind, request: String, occurrence: Int = 1) {
        var seen = 0
        device.telegram.faults.beforeRequest = { made ->
            if (made == request && ++seen == occurrence) {
                device.taskEngine(kind).cancel()
                awaitCancellation() // Only the cancellation can end this request.
            }
        }
    }

    private suspend fun assertNothingLost(device: Harness, objects: Set<String>, documents: Int) {
        assertEquals(objects, allObjects(device))
        assertTrue(device.database.tombstones().all().isEmpty())
        assertEquals(documents, device.telegram.allDocuments().size)
        assertTrue("no partial downloads stay", device.catalogDirectory.listFiles().orEmpty().isEmpty())
        assertTrue("no decrypted files stay", device.restoreFiles().isEmpty())
    }

    private suspend fun resumeToCompletion() {
        app.telegram.faults.beforeRequest = null
        assertEquals(TaskResult.Done(RemoteTaskStatus.COMPLETED), app.resume(RemoteTaskKind.RECOVERY))
        assertEquals(expected, categories())
    }

    @Test fun `cancelling while the index downloads keeps every record and the scan can resume`() = runBlocking {
        mixedState()
        val objects = allObjects()
        val documents = app.telegram.allDocuments().size
        cancelDuring(app, RemoteTaskKind.RECOVERY, "download")

        val task = app.runRecovery()

        assertEquals(RemoteTaskStatus.CANCELLED, task.status)
        assertEquals(RemoteTaskPhase.CATALOG, task.phase)
        assertTrue(app.recoveryResults().isEmpty())
        assertTrue(
            "unchecked backups are never called missing",
            app.database.backup().completeObjects().all { it.remoteAvailability == RemoteAvailability.AVAILABLE },
        )
        assertNothingLost(app, objects, documents)
        assertEquals(1, events(EventType.RECOVERY_CANCELLED))
        resumeToCompletion()
    }

    @Test fun `cancelling between pages keeps the checkpoint, and resuming doesn't list them again`() = runBlocking {
        mixedState()
        val objects = allObjects()
        val documents = app.telegram.allDocuments().size
        val pageCount = (documents + 2) / 3
        assertTrue(pageCount >= 2)
        cancelDuring(app, RemoteTaskKind.RECOVERY, "list", 2)

        val task = app.runRecovery()

        assertEquals(RemoteTaskStatus.CANCELLED, task.status)
        assertEquals(RemoteTaskPhase.LIST, task.phase)
        assertEquals(1, task.pagesRead)
        assertTrue(app.recoveryResults().isEmpty())
        assertNothingLost(app, objects, documents)

        var listed = 0
        app.telegram.faults.beforeRequest = { if (it == "list") listed++ }
        assertEquals(TaskResult.Done(RemoteTaskStatus.COMPLETED), app.resume(RemoteTaskKind.RECOVERY))
        assertEquals(pageCount - 1, listed)
        assertEquals(expected, categories())
    }

    @Test fun `cancelling during the checks keeps finished results and marks nothing unchecked as missing`() = runBlocking {
        mixedState()
        // Two backups have lost messages, so each needs a lookup of its own; stop at the second.
        cancelDuring(app, RemoteTaskKind.RECOVERY, "get", 2)

        val task = app.runRecovery()

        assertEquals(RemoteTaskStatus.CANCELLED, task.status)
        assertEquals(RemoteTaskPhase.VERIFY, task.phase)
        val checked = results().values.mapNotNull { it.objectId }.toSet()
        assertEquals(task.processed, checked.size)
        assertEquals("exactly one lost backup had been checked", 1, listOf("lost", "gone").count { ids[it] in checked })
        for (backup in app.database.backup().completeObjects()) {
            if (backup.objectId !in checked) {
                // One imported by this run is "unknown" until checked; neither state says missing.
                assertTrue("${backup.remoteAvailability}", backup.remoteAvailability.isUsable)
            }
        }
        assertEquals(1, listOf("lost", "gone").count { availability(it) == RemoteAvailability.MISSING })
        assertTrue(task.summaryData().checked >= checked.size)
        assertEquals(1, task.summaryData().missing)
        resumeToCompletion()
    }

    @Test fun `cancelling while the index is rebuilt keeps what was found, and resume finds the rest`() = runBlocking {
        for (document in app.catalogDocuments()) app.telegram.delete(app.chatId(), listOf(document.messageId))
        val device = newDevice()
        val documents = app.telegram.allDocuments().size
        cancelDuring(device, RemoteTaskKind.RECOVERY, "prefix", 2)

        val task = device.runRecovery(RecoverySecret.Passphrase(PASSPHRASE))

        assertEquals(RemoteTaskStatus.CANCELLED, task.status)
        assertEquals(RemoteTaskPhase.DISCOVER, task.phase)
        assertEquals(1, allObjects(device).size)
        assertNothingLost(device, allObjects(device), documents)
        device.telegram.faults.beforeRequest = null
        assertEquals(TaskResult.Done(RemoteTaskStatus.COMPLETED), device.resume(RemoteTaskKind.RECOVERY, RecoverySecret.Passphrase(PASSPHRASE)))
        assertEquals(ids.values.toSet(), allObjects(device))
        assertEquals(5, device.recoveryResults().size)
    }

    @Test fun `cancelling while previews are fetched keeps finished ones and leaves no temp files`() = runBlocking {
        val device = newDevice()
        val documents = app.telegram.allDocuments().size
        cancelDuring(device, RemoteTaskKind.SYNC, "prefix", 2)

        val task = device.runSync(RecoverySecret.Passphrase(PASSPHRASE))

        assertEquals(RemoteTaskStatus.CANCELLED, task.status)
        assertEquals(RemoteTaskPhase.PREVIEWS, task.phase)
        assertEquals(1, allObjects(device).count { device.thumbnails.get(it) != null })
        assertNothingLost(device, ids.values.toSet(), documents)
        device.telegram.faults.beforeRequest = null
        assertEquals(TaskResult.Done(RemoteTaskStatus.COMPLETED), device.resume(RemoteTaskKind.SYNC))
        assertEquals(5, allObjects(device).count { device.thumbnails.get(it) != null })
    }

    @Test fun `a scan that is waiting can be cancelled and resumed, and there is only ever one`() = runBlocking {
        app.network.state.value = MOBILE
        val waiting = app.runRecovery()
        assertEquals(RemoteTaskStatus.WAITING_NETWORK, waiting.status)
        assertEquals(AppError.WifiRequired.code, waiting.errorCode)
        assertEquals("starting again returns the same run", waiting.runId, app.recovery.start())

        app.taskControl.cancel(RemoteTaskKind.RECOVERY)

        assertEquals(RemoteTaskStatus.CANCELLED, app.recovery.current()!!.status)
        assertTrue("cancelTask:RECOVERY" in app.scheduler.calls)
        assertEquals(TaskResult.Done(RemoteTaskStatus.CANCELLED), app.recovery.run(waiting.runId))

        val fresh = app.recovery.start()
        assertNotEquals("start new scan", waiting.runId, fresh)
        assertEquals(TaskResult.Superseded, app.recovery.run(waiting.runId))
    }
}
