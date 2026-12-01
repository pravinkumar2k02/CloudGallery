package app.ptgallery

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.backup.RunResult
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.common.backup.Transport
import app.ptgallery.common.error.AppError
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.WaitReason
import app.ptgallery.common.telegram.GatewayNetwork
import app.ptgallery.common.telegram.RemoteNaming
import app.ptgallery.common.telegram.UploadRequest
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.testing.CHUNK
import app.ptgallery.testing.Harness
import app.ptgallery.testing.MOBILE
import app.ptgallery.testing.PART
import app.ptgallery.testing.WIFI
import app.ptgallery.testing.content
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupPipelineTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(120, TimeUnit.SECONDS)

    private lateinit var app: Harness

    @Before fun setUp() {
        app = Harness(ApplicationProvider.getApplicationContext(), folder.root)
    }

    @After fun tearDown() = app.close()

    private val photoBytes = content(10_000, 1)
    private val videoBytes = content((PART * 4 + 1_234).toInt(), 2) // five parts

    /** Runs the engine in the background and pauses it halfway through an upload. */
    private suspend fun CoroutineScope.runUntilHalfway(hold: CompletableDeferred<Unit>) =
        async(Dispatchers.Default) { app.engine.run() }.also {
            app.telegram.faults.holdUploads = hold
            withTimeout(30_000) { app.telegram.uploadHalfway.first { halfway -> halfway } }
        }

    @Test fun `photo and multi part video are encrypted uploaded verified and marked backed up`() = runBlocking {
        val photo = app.media.add("IMG_family_secret.jpg", photoBytes)
        val video = app.media.add("VID_wedding_secret.mp4", videoBytes, MediaKind.VIDEO, bucket = "Holiday")

        val result = app.backUpEverything()

        assertEquals(2, (result as RunResult.Drained).uploaded)
        assertEquals(BackupStatus.BACKED_UP, app.status(photo))
        assertEquals(BackupStatus.BACKED_UP, app.status(video))
        val videoObject = app.objectFor(video)!!
        assertEquals(5, videoObject.partCount)
        assertEquals(5, app.database.backup().parts(videoObject.objectId).size)
        assertTrue(app.database.backup().parts(videoObject.objectId).all { it.messageId > 0 })
        assertEquals(6, app.mediaDocuments().size)
        assertEquals(1, app.catalogDocuments().size)
        assertEquals("no ciphertext is left on disk", 0, app.outgoing.listFiles().orEmpty().size)
        assertEquals(0, app.database.queue().all().size)
    }

    @Test fun `nothing sent to telegram contains plaintext content or sensitive metadata`() = runBlocking {
        val marker = "PLAINTEXT-PIXELS-".repeat(2_000).toByteArray()
        app.media.add("IMG_beach_2024.jpg", marker, bucket = "SecretAlbumName")
        app.backUpEverything()

        val forbidden = listOf("PLAINTEXT-PIXELS", "IMG_beach", "SecretAlbumName", "DCIM", "image/jpeg", "displayName")
        for (document in app.telegram.allDocuments()) {
            val bytes = app.telegram.fileFor(document.messageId)!!.readBytes().toString(Charsets.ISO_8859_1)
            forbidden.forEach {
                assertFalse("$it leaked in ${document.fileName}", bytes.contains(it) || document.fileName.contains(it))
            }
            assertNotNull(RemoteNaming.parse(document.fileName))
        }
        assertEquals(
            setOf(RemoteNaming.MEDIA_CAPTION, RemoteNaming.CATALOG_CAPTION), app.telegram.captions.toSet(),
        )
    }

    @Test fun `wifi only never uploads over mobile data and never lets telegram use it`() = runBlocking {
        app.network.state.value = MOBILE
        val photo = app.media.add("a.jpg", photoBytes)

        val result = app.backUpEverything()

        assertEquals(RunResult.Waiting(WaitReason.WIFI_REQUIRED), result)
        assertEquals(0, app.telegram.completedUploads)
        assertEquals(BackupStatus.WAITING_FOR_WIFI, app.status(photo))
        assertFalse(app.telegram.networkHistory.contains(GatewayNetwork.MOBILE))

        // "Back up now" does not override the policy either.
        app.repository.enqueue(listOf(photo), userInitiated = true)
        assertEquals(RunResult.Waiting(WaitReason.WIFI_REQUIRED), app.engine.run(userRequested = true))
        assertEquals(0, app.telegram.completedUploads)

        app.network.state.value = WIFI
        assertEquals(1, (app.engine.run() as RunResult.Drained).uploaded)
    }

    @Test fun `an upload is aborted the moment the network stops being wifi and resumes later`() = runBlocking {
        val video = app.media.add("v.mp4", videoBytes, MediaKind.VIDEO)
        app.scanAndQueue()
        val hold = CompletableDeferred<Unit>()
        val run = runUntilHalfway(hold)

        app.network.state.value = MOBILE

        assertEquals(RunResult.Waiting(WaitReason.WIFI_REQUIRED), withTimeout(30_000) { run.await() })
        assertEquals(1, app.telegram.cancelledUploads)
        assertEquals(0, app.telegram.completedUploads)
        assertEquals(BackupStatus.WAITING_FOR_WIFI, app.status(video))
        // The client was taken offline before the transfer was cancelled.
        assertTrue(app.telegram.networkHistory.contains(GatewayNetwork.NONE))

        app.telegram.faults.holdUploads = null
        app.network.state.value = WIFI
        assertEquals(1, (app.newEngine().run() as RunResult.Drained).uploaded)
        assertEquals(5, app.mediaDocuments().size)
    }

    @Test fun `changing the setting during an upload also stops it`() = runBlocking {
        app.settings.update { it.copy(backupMode = BackupMode.WIFI_OR_MOBILE) }
        app.network.state.value = MOBILE
        app.media.add("v.mp4", videoBytes, MediaKind.VIDEO)
        app.scanAndQueue()
        val run = runUntilHalfway(CompletableDeferred())

        app.settings.update { it.copy(backupMode = BackupMode.WIFI_ONLY) }

        assertEquals(RunResult.Waiting(WaitReason.WIFI_REQUIRED), withTimeout(30_000) { run.await() })
        assertEquals(0, app.telegram.completedUploads)
    }

    @Test fun `wifi or mobile works over either network and counts mobile bytes`() = runBlocking {
        app.settings.update { it.copy(backupMode = BackupMode.WIFI_OR_MOBILE) }
        app.network.state.value = MOBILE
        app.media.add("a.jpg", photoBytes)

        assertEquals(1, (app.backUpEverything() as RunResult.Drained).uploaded)
        val used = app.settings.current().mobileUsageBytes
        assertTrue("counted $used", used >= photoBytes.size)

        app.network.state.value = WIFI
        app.media.add("b.jpg", content(9_000, 7))
        assertEquals(1, (app.backUpEverything() as RunResult.Drained).uploaded)
        assertEquals("wifi traffic is not counted", used, app.settings.current().mobileUsageBytes)
    }

    @Test fun `mobile limits keep large items waiting while small ones go through`() = runBlocking {
        app.settings.update { it.copy(backupMode = BackupMode.WIFI_OR_MOBILE, mobileItemLimitMb = 1) }
        app.network.state.value = MOBILE
        val large = app.media.add("big.mp4", content(1_100_000, 3), MediaKind.VIDEO)
        val small = app.media.add("small.jpg", photoBytes)

        assertEquals(RunResult.Waiting(WaitReason.MOBILE_FILE_TOO_LARGE), app.backUpEverything())
        assertEquals(BackupStatus.BACKED_UP, app.status(small))
        assertEquals(BackupStatus.WAITING_FOR_WIFI, app.status(large))
    }

    @Test fun `charging and thermal conditions hold the queue`() = runBlocking {
        app.settings.update { it.copy(chargingOnly = true) }
        app.conditions.value = app.conditions.value.copy(charging = false)
        val key = app.media.add("a.jpg", photoBytes)
        assertEquals(RunResult.Waiting(WaitReason.NOT_CHARGING), app.backUpEverything())
        assertEquals(BackupStatus.WAITING_FOR_CHARGING, app.status(key))

        app.conditions.value = app.conditions.value.copy(charging = true, thermallyThrottled = true)
        assertEquals(RunResult.Waiting(WaitReason.DEVICE_HOT), app.engine.run())
        assertEquals(0, app.telegram.completedUploads)
    }

    @Test fun `a failed part retries later without resending confirmed parts`() = runBlocking {
        val video = app.media.add("v.mp4", videoBytes, MediaKind.VIDEO)
        // Parts one and two succeed; the third hits a network error.
        app.telegram.faults.uploadErrors.addAll(listOf(null, null, AppError.NoInternet))

        val first = app.backUpEverything() as RunResult.Drained

        assertEquals(BackupStatus.FAILED_RETRYABLE, app.status(video))
        assertNotNull(first.nextRetryAtMs)
        val objectId = app.database.queue().get(video)!!.objectId!!
        val confirmed = app.database.backup().parts(objectId).filter { it.messageId > 0 }
        assertEquals(2, confirmed.size)
        assertEquals(2, app.mediaDocuments().size)

        app.now.addAndGet(3_600_000)
        assertEquals(1, (app.newEngine().run() as RunResult.Drained).uploaded)

        val after = app.database.backup().parts(objectId)
        confirmed.forEach { old -> assertEquals(old.messageId, after[old.partIndex].messageId) }
        assertEquals("exactly one remote copy of each part", 5, app.mediaDocuments().size)
        assertEquals(BackupStatus.BACKED_UP, app.status(video))
    }

    @Test fun `an upload whose confirmation was lost is adopted instead of duplicated`() = runBlocking {
        val photo = app.media.add("a.jpg", photoBytes)
        app.telegram.faults.loseNextConfirmation = true

        app.backUpEverything()
        assertEquals(BackupStatus.FAILED_RETRYABLE, app.status(photo))
        assertEquals(1, app.mediaDocuments().size)

        app.now.addAndGet(3_600_000)
        app.newEngine().run()

        assertEquals(BackupStatus.BACKED_UP, app.status(photo))
        assertEquals("the server copy was reused", 1, app.mediaDocuments().size)
    }

    @Test fun `process death during upload resumes safely with a new engine`() = runBlocking {
        val video = app.media.add("v.mp4", videoBytes, MediaKind.VIDEO)
        app.scanAndQueue()
        val run = runUntilHalfway(CompletableDeferred())
        run.cancelAndJoin() // the process goes away mid-transfer
        app.telegram.faults.holdUploads = null
        assertEquals("state survives as it was", BackupStatus.UPLOADING, app.status(video))

        val result = app.newEngine().run()

        assertEquals(1, (result as RunResult.Drained).uploaded)
        assertEquals(BackupStatus.BACKED_UP, app.status(video))
        assertEquals(5, app.mediaDocuments().size)
        val restored = app.restore.restore(app.objectFor(video)!!.objectId, allowMobile = false).getOrThrow()
        assertArrayEquals(videoBytes, restored.readBytes())
    }

    @Test fun `nothing is marked backed up until the server confirms`() = runBlocking {
        val photo = app.media.add("a.jpg", photoBytes)
        app.scanAndQueue()
        val hold = CompletableDeferred<Unit>()
        val run = runUntilHalfway(hold)

        assertEquals(BackupStatus.UPLOADING, app.status(photo))
        assertEquals(ObjectState.PENDING, app.database.backup().objectsForMedia(photo).single().state)
        hold.complete(Unit)
        run.await()
        assertEquals(BackupStatus.BACKED_UP, app.status(photo))
    }

    @Test fun `flood wait is obeyed exactly and blocks every upload until it passes`() = runBlocking {
        val photo = app.media.add("a.jpg", photoBytes)
        app.telegram.faults.uploadErrors.add(AppError.FloodWait(120))
        val start = app.now.get()

        val first = app.backUpEverything()

        assertEquals(RunResult.Waiting(WaitReason.FLOOD_WAIT, start + 121_000), first)
        val attempts = app.telegram.captions.size
        app.now.addAndGet(60_000)
        app.media.add("b.jpg", content(5_000, 4))
        app.scanAndQueue()
        assertEquals(WaitReason.FLOOD_WAIT, (app.engine.run(userRequested = true) as RunResult.Waiting).reason)
        assertEquals("no request while waiting", attempts, app.telegram.captions.size)

        app.now.addAndGet(62_000)
        assertEquals(2, (app.engine.run() as RunResult.Drained).uploaded)
        assertEquals(BackupStatus.BACKED_UP, app.status(photo))
    }

    @Test fun `unchanged identical renamed and modified media are handled without needless uploads`() = runBlocking {
        val original = app.media.add("a.jpg", photoBytes)
        app.backUpEverything()
        val copy = app.media.add("copy of a.jpg", photoBytes.copyOf(), bucket = "Downloads")
        app.backUpEverything()
        assertEquals(BackupStatus.BACKED_UP, app.status(copy))
        assertEquals(app.objectFor(original)!!.objectId, app.objectFor(copy)!!.objectId)
        assertEquals(1, app.mediaDocuments().size)

        app.media.rename(original, "renamed.jpg")
        app.backUpEverything()
        assertEquals(1, app.mediaDocuments().size)

        val firstVersion = app.objectFor(original)!!
        app.media.modify(original, content(12_000, 9))
        app.backUpEverything()
        val second = app.objectFor(original)!!
        assertEquals(2, second.version)
        assertEquals(firstVersion.objectId, second.previousObjectId)
        assertEquals(2, app.mediaDocuments().size)
    }

    @Test fun `media modified during encryption is detected and retried`() = runBlocking {
        val video = app.media.add("v.mp4", videoBytes, MediaKind.VIDEO)
        app.scanAndQueue()
        val hold = CompletableDeferred<Unit>()
        val run = runUntilHalfway(hold)
        // Same length, different bytes, same timestamps: only the segment hash can notice.
        app.media.entries.getValue(video).bytes = content(videoBytes.size, 77)
        hold.complete(Unit)
        run.await()
        assertEquals(BackupStatus.FAILED_RETRYABLE, app.status(video))

        app.now.addAndGet(3_600_000)
        app.newEngine().run()
        assertEquals(BackupStatus.BACKED_UP, app.status(video))
    }

    @Test fun `removed media and revoked permission fail with typed errors`() = runBlocking {
        val key = app.media.add("a.jpg", photoBytes)
        app.scanAndQueue()
        app.media.remove(key)
        app.engine.run()
        assertEquals(AppError.MediaRemoved.code, app.database.queue().get(key)!!.errorCode)
        assertEquals(BackupStatus.FAILED_PERMANENTLY, app.status(key))
    }

    @Test fun `insufficient storage leaves no partial ciphertext`() = runBlocking {
        val key = app.media.add("a.jpg", photoBytes)
        app.scanAndQueue()
        app.freeSpace = 100
        app.engine.run()
        assertEquals("NO_SPACE", app.database.queue().get(key)!!.errorCode)
        assertEquals(0, app.outgoing.listFiles().orEmpty().size)
        assertEquals(0, app.telegram.completedUploads)
    }

    @Test fun `parts shrink when the server rejects the size`() = runBlocking {
        // Start with 16-chunk parts; the "server" accepts at most about 8 chunks, plus the header
        // of the first part, whose encrypted thumbnail is padded to a fixed 40 KiB.
        app.telegram.faults.rejectAboveBytes = PART * 2 + 3_000 + 44_000
        val bytes = content((PART * 6).toInt(), 6)
        val video = app.media.add("v.mp4", bytes, MediaKind.VIDEO)
        app.scanAndQueue()
        app.newEngine(preferredPartBytes = PART * 4).run()
        assertEquals(BackupStatus.FAILED_RETRYABLE, app.status(video))

        app.now.addAndGet(3_600_000)
        app.newEngine(preferredPartBytes = PART * 4).run()

        assertEquals(BackupStatus.BACKED_UP, app.status(video))
        assertEquals(PART * 2, app.objectFor(video)!!.partPlaintextSize)
        val restored = app.restore.restore(app.objectFor(video)!!.objectId, allowMobile = false).getOrThrow()
        assertArrayEquals(bytes, restored.readBytes())
    }

    @Test fun `a file the server will never accept fails permanently instead of looping`() = runBlocking {
        app.telegram.faults.rejectAboveBytes = 100
        val key = app.media.add("a.jpg", photoBytes)
        app.backUpEverything()
        assertEquals(BackupStatus.FAILED_PERMANENTLY, app.status(key))
        assertEquals("FILE_TOO_LARGE", app.database.queue().get(key)!!.errorCode)
    }

    @Test fun `pause and remove from queue stop an active upload and stay in effect`() = runBlocking {
        val video = app.media.add("v.mp4", videoBytes, MediaKind.VIDEO)
        app.scanAndQueue()
        val run = runUntilHalfway(CompletableDeferred())
        app.repository.pause(video)
        withTimeout(30_000) { run.await() }
        app.telegram.faults.holdUploads = null
        assertEquals(BackupStatus.PAUSED, app.status(video))
        assertEquals(0, app.telegram.completedUploads)

        app.repository.removeFromQueue(video)
        assertEquals(BackupStatus.DISCOVERED, app.status(video))
        assertEquals("automatic backup does not re-add it", 0, app.scanAndQueue())
        assertEquals("backup now does", 1, app.repository.enqueue(listOf(video), userInitiated = true))
        app.engine.run(userRequested = true)
        assertEquals(BackupStatus.BACKED_UP, app.status(video))
    }

    @Test fun `global pause and exclusion are respected`() = runBlocking {
        val kept = app.media.add("keep.jpg", photoBytes)
        val excluded = app.media.add("exclude.jpg", content(3_000, 8))
        app.scanner.scan()
        app.repository.setExcluded(listOf(excluded), true)
        app.repository.enqueueEligible()
        app.repository.setPaused(true)
        assertEquals(RunResult.Waiting(WaitReason.USER_PAUSED), app.engine.run())
        assertEquals(0, app.telegram.completedUploads)
        assertEquals("a global pause does not pause items one by one", BackupStatus.QUEUED, app.status(kept))
        app.repository.setPaused(false)
        app.engine.run()
        assertEquals(BackupStatus.BACKED_UP, app.status(kept))
        assertEquals(BackupStatus.DISCOVERED, app.status(excluded))
    }

    @Test fun `pausing everything during an upload stops it and resuming finishes it`() = runBlocking {
        val video = app.media.add("v.mp4", videoBytes, MediaKind.VIDEO)
        app.scanAndQueue()
        val run = runUntilHalfway(CompletableDeferred())

        app.repository.setPaused(true)

        assertEquals(RunResult.Waiting(WaitReason.USER_PAUSED), withTimeout(30_000) { run.await() })
        assertEquals(0, app.telegram.completedUploads)
        app.telegram.faults.holdUploads = null
        app.repository.setPaused(false)
        app.newEngine().run()
        assertEquals(BackupStatus.BACKED_UP, app.status(video))
    }

    @Test fun `manual mode uploads only what the user asked for`() = runBlocking {
        app.settings.update { it.copy(backupMode = BackupMode.MANUAL_ONLY) }
        val key = app.media.add("a.jpg", photoBytes)
        assertEquals(RunResult.Waiting(WaitReason.MANUAL_MODE), app.backUpEverything())
        assertEquals(0, app.telegram.completedUploads)
        app.repository.enqueue(listOf(key), userInitiated = true)
        app.engine.run(userRequested = true)
        assertEquals(BackupStatus.BACKED_UP, app.status(key))
    }

    @Test fun `an expired session stops the queue and asks for sign in`() = runBlocking {
        app.media.add("a.jpg", photoBytes)
        app.scanAndQueue()
        app.telegram.expireSession()
        // start() reconnects to a signed-out client.
        val result = app.engine.run()
        assertEquals(RunResult.NeedsAttention(AppError.TelegramAuthExpired), result)
        assertEquals(0, app.telegram.completedUploads)
    }

    @Test fun `a destination that is no longer private receives nothing`() = runBlocking {
        app.settings.update { it.copy(destinationChatId = -42) }
        app.telegram.faults.unsafeChats += -42L
        app.media.add("a.jpg", photoBytes)
        assertEquals(RunResult.NeedsAttention(AppError.UnsafeDestination), app.backUpEverything())
        assertEquals(0, app.telegram.completedUploads)
    }

    @Test fun `deleting from backup keeps originals, which automatic backup uploads again unless excluded`() = runBlocking {
        val key = app.media.add("a.jpg", photoBytes)
        app.backUpEverything()
        val objectId = app.objectFor(key)!!.objectId

        assertEquals(1, app.maintenance.deleteFromBackup(listOf(objectId)).getOrThrow())

        assertEquals(0, app.mediaDocuments().size)
        assertEquals(BackupStatus.REMOTE_DELETED, app.status(key))
        assertTrue(app.media.entries.containsKey(key))
        // The upload run that follows a deletion, for the index, queues nothing by itself.
        app.engine.run()
        assertEquals(0, app.mediaDocuments().size)
        assertTrue(app.database.tombstones().all().any { it.objectId == objectId })

        app.repository.setExcluded(listOf(key), true)
        app.backUpEverything()
        assertEquals(0, app.mediaDocuments().size)

        app.repository.setExcluded(listOf(key), false)
        app.backUpEverything()
        assertEquals(1, app.mediaDocuments().size)
        assertEquals(BackupStatus.BACKED_UP, app.status(key))
        assertTrue(app.objectFor(key)!!.objectId != objectId)
    }

    @Test fun `deleting all backups removes only files this app created`() = runBlocking {
        app.media.add("a.jpg", photoBytes)
        app.media.add("v.mp4", videoBytes, MediaKind.VIDEO)
        app.backUpEverything()
        val unrelated = folder.newFile("holiday-notes.pdf").apply { writeText("keep me") }
        app.telegram.upload(
            UploadRequest(app.chatId(), unrelated, "mine"),
        ) {}.getOrThrow()

        app.maintenance.deleteAllRemoteBackups().getOrThrow()

        assertEquals(listOf("holiday-notes.pdf"), app.telegram.allDocuments().map { it.fileName })
        assertEquals(0, app.database.backup().completeObjects().size)
        assertTrue("automatic backup would undo it", !app.settings.current().autoBackupNewMedia)
    }

    @Test fun `messages deleted in telegram are detected by verification`() = runBlocking {
        val key = app.media.add("a.jpg", photoBytes)
        app.backUpEverything()
        app.telegram.deleteOutsideApp(app.mediaDocuments().single().messageId)

        assertEquals(1, app.maintenance.verifyRecent())

        assertEquals(BackupStatus.REMOTE_DELETED, app.status(key))
    }

    @Test fun `each upload run requires a configured vault`() = runBlocking {
        app.media.add("a.jpg", photoBytes)
        app.scanAndQueue()
        app.vaults.eraseAll()
        assertEquals(RunResult.NeedsAttention(AppError.VaultLocked), app.engine.run())
        assertEquals(0, app.telegram.completedUploads)
    }

    @Test fun `limited media access never treats unseen items as deleted`() = runBlocking {
        val key = app.media.add("a.jpg", photoBytes)
        app.backUpEverything()
        app.media.accessLevel = MediaAccess.PARTIAL
        val entry = app.media.entries.remove(key)!!
        app.scanner.scan()
        assertEquals(
            LocalAvailability.PERMISSION_LOST, app.database.localMedia().get(key)!!.availability,
        )
        app.media.accessLevel = MediaAccess.FULL
        app.media.entries[key] = entry
        app.scanner.scan()
        assertEquals(LocalAvailability.AVAILABLE, app.database.localMedia().get(key)!!.availability)
        assertEquals(BackupStatus.BACKED_UP, app.status(key))
        assertEquals(Transport.WIFI, app.network.current().transport)
        assertEquals(CHUNK, app.objectFor(key)!!.chunkSize)
    }
}
