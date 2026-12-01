package app.ptgallery

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.backup.metadata
import app.ptgallery.common.error.AppError
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.telegram.GatewayNetwork
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PreviewStatus
import app.ptgallery.data.db.RemoteTaskPhase
import app.ptgallery.data.db.RemoteTaskStatus
import app.ptgallery.sync.TaskResult
import app.ptgallery.sync.summaryData
import app.ptgallery.testing.FakeMediaSource
import app.ptgallery.testing.Harness
import app.ptgallery.testing.MOBILE
import app.ptgallery.testing.PART
import app.ptgallery.testing.PASSPHRASE
import app.ptgallery.testing.content
import app.ptgallery.ui.restore.BackupItem
import app.ptgallery.ui.restore.BackupItemSource
import app.ptgallery.ui.restore.backupStatusText
import app.ptgallery.ui.restore.previewStatusText
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** Backups after their originals are deleted, and "Load from Telegram". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CloudSyncTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(120, TimeUnit.SECONDS)

    private val photoBytes = content(20_000, 51)
    private val secret = RecoverySecret.Passphrase(PASSPHRASE)

    private lateinit var original: Harness
    private lateinit var photo: String
    private val others = ArrayList<Harness>()

    @Before fun backUpThreeItems() = runBlocking {
        original = Harness(ApplicationProvider.getApplicationContext(), folder.root)
        photo = original.media.add("IMG_0001.jpg", photoBytes)
        original.media.add("VID_0002.mp4", content((PART * 3 + 500).toInt(), 52), MediaKind.VIDEO, bucket = "Holiday")
        original.media.add("IMG_0003.jpg", content(12_000, 53), bucket = "Holiday")
        original.backUpEverything()
        Unit
    }

    @After fun tearDown() {
        original.close()
        others.forEach { it.close() }
    }

    /** A second installation: empty database, new device key, same Telegram account. */
    private fun newDevice() = Harness(
        ApplicationProvider.getApplicationContext(), folder.root, original.telegram, createVault = false,
        media = FakeMediaSource(),
    ).also { others += it }

    private suspend fun objectId(name: String, device: Harness = original) =
        device.database.backup().completeObjects().single { it.metadata().displayName == name }.objectId

    private suspend fun items(device: Harness): List<BackupItem> =
        BackupItemSource(device.database, device.thumbnails).observe(device.database.backup().observeComplete()).first()

    private suspend fun item(device: Harness, objectId: String) = items(device).single { it.objectId == objectId }

    private suspend fun albums(device: Harness): Map<String, Set<String>> {
        val names = device.database.backup().completeObjects().associate { it.objectId to it.metadata().displayName }
        return device.database.backupAlbums().all().associate { album ->
            album.displayName to device.database.backupAlbums().memberIds(album.backupAlbumId).mapNotNull(names::get).toSet()
        }
    }

    // Deleting the original -----------------------------------------------------------------

    @Test fun `deleting the original keeps its backup, album and a preview from the encrypted backup`() = runBlocking {
        val id = objectId("IMG_0001.jpg")
        val memberships = original.database.backupAlbums().membershipsOf(id)
        original.thumbnails.clear() // As when Android clears the app's cache.
        original.media.remove(photo)

        original.scanner.scan()

        val record = original.database.backup().getObject(id)!!
        assertEquals(ObjectState.COMPLETE, record.state)
        assertEquals(RemoteAvailability.AVAILABLE, record.remoteAvailability)
        assertEquals(LocalAvailability.DELETED, original.database.localMedia().get(photo)!!.availability)
        assertTrue(memberships.isNotEmpty())
        assertEquals(memberships, original.database.backupAlbums().membershipsOf(id))
        val shown = item(original, id)
        assertEquals("Backed up · Deleted from device", backupStatusText(shown))
        assertNull("nothing points at the deleted file", shown.localUri)

        val fullDownloads = original.telegram.downloads.size
        assertEquals(PreviewStatus.READY, original.previews.load(id))
        assertEquals("only the start of the first part was needed", fullDownloads, original.telegram.downloads.size)
        val cached = original.previews.cached(id)!!
        assertEquals(cached, item(original, id).thumbnail)
        assertArrayEquals(photoBytes, original.restore.restore(id, allowMobile = false).getOrThrow().readBytes())
    }

    @Test fun `a damaged cached preview is replaced, and a preview that keeps failing waits for retry`() = runBlocking {
        val id = objectId("IMG_0001.jpg")
        assertEquals(PreviewStatus.READY, original.previews.load(id))
        original.previews.cached(id)!!.writeBytes(content(300, 9))

        assertNull("a damaged file is never shown", original.previews.cached(id))
        assertTrue(original.previews.request(id))
        assertTrue(original.previews.processPending())
        assertNotNull(original.previews.cached(id))

        // The screen couldn't decode it: fetched once more, then the user is asked.
        original.previews.discard(id)
        assertTrue(original.previews.request(id))
        original.previews.processPending()
        original.previews.discard(id)
        assertEquals(PreviewStatus.FAILED, original.database.previews().get(id)!!.status)
        assertFalse(original.previews.request(id))
        assertEquals("Retry required", previewStatusText(PreviewStatus.FAILED))
        original.previews.retry(id)
        original.previews.processPending()
        assertNotNull(original.previews.cached(id))
    }

    @Test fun `a backup whose message is gone is never shown as available`() = runBlocking {
        val id = objectId("IMG_0001.jpg")
        original.thumbnails.clear()
        original.media.remove(photo)
        original.scanner.scan()
        original.telegram.deleteOutsideApp(original.database.backup().parts(id).first().messageId)

        assertEquals(PreviewStatus.UNAVAILABLE, original.previews.load(id))

        assertEquals(RemoteAvailability.MISSING, original.database.backup().getObject(id)!!.remoteAvailability)
        assertEquals("Remote file unavailable", backupStatusText(item(original, id)))
        assertNull(item(original, id).thumbnail)
    }

    @Test fun `older backups preview small photos by themselves and ask before downloading videos`() = runBlocking {
        // Backups made before thumbnails were embedded.
        original.thumbnailMaker.supported = false
        original.media.add("IMG_OLD.jpg", content(8_000, 31))
        original.media.add("VID_OLD.mp4", content(9_000, 32), MediaKind.VIDEO)
        original.backUpEverything()
        original.thumbnailMaker.supported = true
        original.thumbnails.clear()
        val smallPhoto = objectId("IMG_OLD.jpg")
        val clip = objectId("VID_OLD.mp4")
        val before = original.telegram.downloads.size

        assertEquals(PreviewStatus.READY, original.previews.load(smallPhoto))
        assertEquals(before + 1, original.telegram.downloads.size)
        assertEquals(PreviewStatus.NEEDS_DOWNLOAD, original.previews.load(clip))
        assertEquals("the video wasn't downloaded", before + 1, original.telegram.downloads.size)
        assertTrue("decrypted copies are removed straight away", original.restoreFiles().isEmpty())

        original.previews.retry(clip) // "Load preview"
        original.previews.processPending()
        assertNotNull(original.previews.cached(clip))
        assertEquals(before + 2, original.telegram.downloads.size)
        assertTrue(original.restoreFiles().isEmpty())
    }

    @Test fun `without the key a preview says so instead of staying blank`() = runBlocking {
        val device = newDevice()
        for (backup in original.database.backup().completeObjects()) {
            device.database.backup().upsertObject(backup.copy(mediaKey = null))
            original.database.backup().parts(backup.objectId).forEach { device.database.backup().upsertPart(it) }
        }

        assertEquals(PreviewStatus.WRONG_KEY, device.previews.load(objectId("IMG_0001.jpg")))
        assertEquals("Wrong recovery key", previewStatusText(PreviewStatus.WRONG_KEY))
    }

    // Load from Telegram --------------------------------------------------------------------

    @Test fun `loading from telegram brings every backup and album but only encrypted previews`() = runBlocking {
        val device = newDevice()

        val task = device.runSync(secret)

        assertEquals(RemoteTaskStatus.COMPLETED, task.status)
        val loaded = device.database.backup().completeObjects()
        assertEquals(3, loaded.size)
        assertTrue(loaded.all { it.remoteAvailability == RemoteAvailability.AVAILABLE })
        assertEquals(
            mapOf("Camera" to setOf("IMG_0001.jpg"), "Holiday" to setOf("VID_0002.mp4", "IMG_0003.jpg")),
            albums(device),
        )
        assertTrue(loaded.all { device.thumbnails.get(it.objectId) != null })
        assertEquals(3, task.summaryData().previews)
        assertTrue("no photo or video was downloaded", device.telegram.downloads.none { it.startsWith("ptg_") })
        assertTrue(device.restoreFiles().isEmpty())
        assertTrue(device.catalogDirectory.listFiles().orEmpty().isEmpty())
        // Remote-only items are shown, and say where they are.
        val shown = items(device)
        assertEquals(3, shown.size)
        assertTrue(shown.all { it.localUri == null && it.thumbnail != null && backupStatusText(it) == "In backup" })
    }

    @Test fun `loading again adds no duplicates`() = runBlocking {
        val device = newDevice()
        device.runSync(secret)
        val ids = device.database.backup().completeObjects().map { it.objectId }.sorted()
        val parts = device.database.backup().allParts().size
        val albumsBefore = albums(device)
        val vaultId = device.database.backup().completeObjects().first().vaultId

        val again = device.runSync() // The key is remembered from the first time.

        assertEquals(RemoteTaskStatus.COMPLETED, again.status)
        assertTrue(again.summaryData().discovered.isEmpty())
        assertEquals(ids, device.database.backup().completeObjects().map { it.objectId }.sorted())
        assertEquals(parts, device.database.backup().allParts().size)
        assertEquals(albumsBefore, albums(device))
        assertEquals(3, device.database.backupAlbums().all().sumOf { device.database.backupAlbums().memberIds(it.backupAlbumId).size })
        assertEquals(1, device.database.backup().catalogs(vaultId).size)
    }

    @Test fun `a load interrupted when the process dies continues from its saved page`() = runBlocking {
        val device = newDevice()
        // Three documents per page in the fake: five parts and one index make two pages... or more.
        val pageCount = (original.telegram.allDocuments().size + 2) / 3
        assertTrue(pageCount >= 2)
        val secondPage = CompletableDeferred<Unit>()
        var pages = 0
        device.telegram.faults.beforeRequest = { request ->
            if (request == "list" && ++pages == 2) {
                secondPage.complete(Unit)
                awaitCancellation()
            }
        }
        val runId = device.sync.start(secret)
        val work = launch(Dispatchers.Default) { device.sync.run(runId) }
        secondPage.await()
        work.cancelAndJoin() // Android stops the work, then the process dies.

        val saved = device.sync.current()!!
        assertEquals(RemoteTaskStatus.QUEUED, saved.status)
        assertEquals(RemoteTaskPhase.LIST, saved.phase)
        assertEquals(1, saved.pagesRead)
        assertTrue(saved.cursor > 0)

        pages = 0
        device.telegram.faults.beforeRequest = { request -> if (request == "list") pages++ }
        val restarted = device.newSyncEngine()
        // The passphrase was only ever held in memory, so it is asked for again.
        assertEquals(TaskResult.Done(RemoteTaskStatus.NEEDS_SECRET), restarted.run(runId))
        assertEquals("the first page isn't listed again", pageCount - 1, pages)
        assertEquals(runId, restarted.resume(secret))
        assertEquals(TaskResult.Done(RemoteTaskStatus.COMPLETED), restarted.run(runId))
        assertEquals(pageCount - 1, pages)
        assertEquals(3, device.database.backup().completeObjects().size)
    }

    @Test fun `backups missing from an older index or deleted in telegram are kept and marked`() = runBlocking {
        original.now.addAndGet(60_000)
        original.media.add("IMG_0004.jpg", content(7_000, 54))
        original.backUpEverything() // A second, newer index.
        val device = newDevice()
        device.runSync(secret)
        assertEquals(4, device.database.backup().completeObjects().size)
        // The newest index disappears, and a video part is deleted in another Telegram app.
        original.telegram.delete(original.chatId(), listOf(original.catalogDocuments().first().messageId))
        val video = objectId("VID_0002.mp4", device)
        original.telegram.deleteOutsideApp(device.database.backup().parts(video)[1].messageId)

        val task = device.runSync()

        assertEquals(RemoteTaskStatus.COMPLETED, task.status)
        assertEquals(1, task.summaryData().missing)
        val after = device.database.backup().completeObjects().associateBy { it.objectId }
        assertEquals(4, after.size)
        assertEquals(RemoteAvailability.MISSING, after.getValue(video).remoteAvailability)
        assertEquals(3, after.values.count { it.remoteAvailability == RemoteAvailability.AVAILABLE })
        assertEquals(RemoteAvailability.AVAILABLE, after.getValue(objectId("IMG_0004.jpg", device)).remoteAvailability)
    }

    @Test fun `a recovery scan starting during a load can't remove the index being read`() = runBlocking {
        val candidate = original.catalogs.findCandidates(original.chatId()).first()
        var other: Job? = null

        original.catalogs.withDownload(candidate) { file ->
            // Every run first removes downloads left behind by a killed process.
            other = this@runBlocking.launch(Dispatchers.Default) { original.catalogs.deleteLeftovers() }
            delay(200)
            assertTrue(file.length() > 0)
        }
        other!!.join()

        assertTrue(original.catalogDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test fun `loading follows the network settings unless mobile data is allowed for this run`() = runBlocking {
        val device = newDevice()
        device.network.state.value = MOBILE

        val waiting = device.runSync(secret)

        assertEquals(RemoteTaskStatus.WAITING_NETWORK, waiting.status)
        assertEquals(AppError.WifiRequired.code, waiting.errorCode)
        assertFalse(device.telegram.networkHistory.contains(GatewayNetwork.MOBILE))
        assertEquals(0, device.database.backup().completeObjects().size)

        val runId = device.sync.resume(secret, allowOnce = true)!!
        assertEquals(TaskResult.Done(RemoteTaskStatus.COMPLETED), device.sync.run(runId))
        assertTrue(device.telegram.networkHistory.contains(GatewayNetwork.MOBILE))
        assertEquals(3, device.database.backup().completeObjects().size)
    }
}
