package app.ptgallery

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.common.backup.NetworkSnapshot
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.MediaKind
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.db.RemoteTaskStatus
import app.ptgallery.data.db.RestoreStatus
import app.ptgallery.data.settings.DuplicatePolicy
import app.ptgallery.restore.ExistingMedia
import app.ptgallery.restore.ExportResult
import app.ptgallery.sync.TaskResult
import app.ptgallery.sync.summaryData
import app.ptgallery.testing.FakeMediaSource
import app.ptgallery.testing.Harness
import app.ptgallery.testing.MOBILE
import app.ptgallery.testing.PART
import app.ptgallery.testing.PASSPHRASE
import app.ptgallery.testing.WIFI
import app.ptgallery.testing.content
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RestoreFlowTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(120, TimeUnit.SECONDS)

    private val photoBytes = content(20_000, 21)
    private val videoBytes = content((PART * 3 + 500).toInt(), 22)

    private lateinit var original: Harness
    private val others = ArrayList<Harness>()

    @Before fun backUpAPhotoAndAVideo() = runBlocking {
        original = Harness(ApplicationProvider.getApplicationContext(), folder.root)
        original.media.add("IMG_0001.jpg", photoBytes)
        original.media.add("VID_0002.mp4", videoBytes, MediaKind.VIDEO, bucket = "Holiday")
        original.backUpEverything()
        Unit
    }

    @After fun tearDown() {
        original.close()
        others.forEach { it.close() }
    }

    /** A second installation: empty database, new device key, no vault, same Telegram account. */
    private fun newDevice() = Harness(
        ApplicationProvider.getApplicationContext(), folder.root, original.telegram, createVault = false,
        media = FakeMediaSource(),
    ).also { others += it }

    private suspend fun Harness.restoreAll(): Map<String, File> = database.backup().completeObjects().associate { entity ->
        val file = restore.restore(entity.objectId, allowMobile = false).getOrThrow()
        entity.kind.name to file
    }

    @Test fun `a new device restores a photo and a video with only the passphrase`() = runBlocking {
        val device = newDevice()

        val task = device.runSync(RecoverySecret.Passphrase(PASSPHRASE))
        assertEquals(RemoteTaskStatus.COMPLETED, task.status)
        assertEquals(2, task.summaryData().backups)
        val files = device.restoreAll()

        assertArrayEquals(photoBytes, files.getValue("PHOTO").readBytes())
        assertArrayEquals(videoBytes, files.getValue("VIDEO").readBytes())
        assertTrue(files.values.all { it.absolutePath.startsWith(device.previewDirectory.absolutePath) })
        assertEquals("nothing is exported without being asked", 0, device.exporter.items.size)
        assertEquals("ciphertext downloads are removed", 2, device.restoreFiles().size)
    }

    @Test fun `the recovery key works and wrong or missing secrets are rejected`() = runBlocking {
        val device = newDevice()
        assertEquals(RemoteTaskStatus.NEEDS_SECRET, device.runSync(null).status)
        val wrong = device.runSync(RecoverySecret.Passphrase("not the right passphrase at all"))
        assertEquals(RemoteTaskStatus.WRONG_SECRET, wrong.status)
        assertEquals(AppError.WrongRecoverySecret.code, wrong.errorCode)
        assertEquals(0, device.database.backup().completeObjects().size)
        // The same run continues from its checkpoint with the right key.
        assertEquals(
            TaskResult.Done(RemoteTaskStatus.COMPLETED),
            device.resume(RemoteTaskKind.SYNC, RecoverySecret.Key(original.recoveryKey)),
        )
        assertEquals(2, device.database.backup().completeObjects().size)
        assertArrayEquals(photoBytes, device.restoreAll().getValue("PHOTO").readBytes())
    }

    @Test fun `a device bound backup cannot be opened elsewhere`() = runBlocking {
        original.close()
        original.telegram.allDocuments().forEach { original.telegram.fileFor(it.messageId)!!.delete() }
        original = Harness(ApplicationProvider.getApplicationContext(), folder.root, original.telegram, createVault = false)
        original.vaults.createDeviceBound()
        original.settings.update { it.copy(cloudBackupEnabled = true) }
        original.media.add("a.jpg", photoBytes)
        original.backUpEverything()
        // Restorable on the same installation...
        assertArrayEquals(photoBytes, original.restoreAll().getValue("PHOTO").readBytes())
        // ...and not on another one, whatever is typed.
        val device = newDevice()
        val task = device.runSync(RecoverySecret.Passphrase(PASSPHRASE))
        assertEquals(RemoteTaskStatus.NEEDS_SECRET, task.status)
        assertEquals(AppError.VaultLocked.code, task.errorCode)
        assertEquals(1, task.summaryData().deviceBound)
    }

    @Test fun `restored entries for identical local files are linked and not uploaded again`() = runBlocking {
        val device = newDevice()
        val local = device.media.add("IMG_0001.jpg", photoBytes)
        device.scanner.scan()
        // Fingerprint known from an earlier scan on this device.
        val item = device.database.localMedia().get(local)!!
        device.database.localMedia().setFingerprint(local, app.ptgallery.common.io.Hashing.sha256Hex(photoBytes), "x")
        assertEquals(BackupStatus.DISCOVERED, item.status)

        device.runSync(RecoverySecret.Passphrase(PASSPHRASE))

        assertEquals(BackupStatus.BACKED_UP, device.status(local))
    }

    @Test fun `modified remote ciphertext is rejected and leaves no plaintext`() = runBlocking {
        val device = newDevice()
        device.runSync(RecoverySecret.Passphrase(PASSPHRASE))
        val video = device.database.backup().completeObjects().first { it.kind == MediaKind.VIDEO }
        val lastPart = device.database.backup().parts(video.objectId).last()
        val remote = device.telegram.fileFor(lastPart.messageId)!!
        val bytes = remote.readBytes()
        bytes[bytes.size - 100] = (bytes[bytes.size - 100] + 1).toByte()
        remote.writeBytes(bytes)

        val result = device.restore.restore(video.objectId, allowMobile = false)

        assertEquals(Outcome.Failure(AppError.CorruptedData), result)
        assertEquals(RestoreStatus.FAILED, device.database.restore().get(video.objectId)!!.status)
        assertTrue(device.restoreFiles().none { it.endsWith(".mp4") || it.endsWith(".partial") })
    }

    @Test fun `content tampering is caught even without a stored ciphertext hash`() = runBlocking {
        deleteIndexes()
        val device = newDevice()
        device.runRecovery(RecoverySecret.Passphrase(PASSPHRASE))
        val photo = device.database.backup().completeObjects().first { it.kind == MediaKind.PHOTO }
        val part = device.database.backup().parts(photo.objectId).last()
        assertEquals("", part.ciphertextSha256)
        val remote = device.telegram.fileFor(part.messageId)!!
        remote.writeBytes(remote.readBytes().also { it[it.size - 50] = (it[it.size - 50] + 1).toByte() })

        assertEquals(Outcome.Failure(AppError.CorruptedData), device.restore.restore(photo.objectId, false))
        assertTrue(device.restoreFiles().none { it.endsWith(".jpg") || it.endsWith(".partial") })
    }

    @Test fun `a part deleted from telegram is reported as removed`() = runBlocking {
        val device = newDevice()
        device.runSync(RecoverySecret.Passphrase(PASSPHRASE))
        val video = device.database.backup().completeObjects().first { it.kind == MediaKind.VIDEO }
        device.telegram.deleteOutsideApp(device.database.backup().parts(video.objectId)[1].messageId)

        assertEquals(Outcome.Failure(AppError.RemoteMessageDeleted), device.restore.restore(video.objectId, false))
        assertTrue(device.restoreFiles().none { it.endsWith(".mp4") })
    }

    @Test fun `a cancelled restore publishes nothing and can be resumed`() = runBlocking {
        val video = original.database.backup().completeObjects().first { it.kind == MediaKind.VIDEO }
        original.telegram.faults.chunkDelayMs = 200
        original.restore.enqueue(listOf(video.objectId))
        val job = async(Dispatchers.Default) { original.restore.restore(video.objectId, false) }
        delay(350)
        job.cancelAndJoin()

        assertTrue(original.restoreFiles().none { it.endsWith(".mp4") || it.endsWith(".partial") })
        assertEquals(RestoreStatus.QUEUED, original.database.restore().get(video.objectId)!!.status)

        original.telegram.faults.chunkDelayMs = 0
        assertEquals(1, original.restore.runPending(allowMobile = false))
        assertArrayEquals(videoBytes, File(original.database.restore().get(video.objectId)!!.previewPath!!).readBytes())
    }

    @Test fun `restores honour wifi only unless mobile data is confirmed`() = runBlocking {
        val device = newDevice()
        device.runSync(RecoverySecret.Passphrase(PASSPHRASE))
        val photo = device.database.backup().completeObjects().first { it.kind == MediaKind.PHOTO }
        device.network.state.value = MOBILE
        assertTrue(device.restore.mobileConfirmationNeeded())
        assertEquals(Outcome.Failure(AppError.WifiRequired), device.restore.restore(photo.objectId, false))
        assertTrue(device.restore.restore(photo.objectId, allowMobile = true) is Outcome.Success)
        device.network.state.value = WIFI
    }

    @Test fun `with wifi or mobile chosen a restore runs over mobile data without asking`() = runBlocking {
        val device = newDevice()
        device.runSync(RecoverySecret.Passphrase(PASSPHRASE))
        device.settings.update { it.copy(backupMode = BackupMode.WIFI_OR_MOBILE) }
        device.network.state.value = MOBILE

        assertFalse(device.restore.mobileConfirmationNeeded())
        val photo = device.database.backup().completeObjects().first { it.kind == MediaKind.PHOTO }
        assertTrue(device.restore.restore(photo.objectId, allowMobile = false) is Outcome.Success)
    }

    @Test fun `roaming and pause on mobile still apply to restores until allowed once`() = runBlocking {
        val device = newDevice()
        device.runSync(RecoverySecret.Passphrase(PASSPHRASE))
        val photo = device.database.backup().completeObjects().first { it.kind == MediaKind.PHOTO }
        device.settings.update { it.copy(backupMode = BackupMode.WIFI_OR_MOBILE) }

        device.network.state.value = MOBILE.copy(roaming = true)
        assertTrue(device.restore.mobileConfirmationNeeded())
        assertEquals(Outcome.Failure(AppError.RoamingProhibited), device.restore.restore(photo.objectId, false))

        device.network.state.value = MOBILE
        device.settings.update { it.copy(pauseOnMobile = true) }
        assertTrue(device.restore.mobileConfirmationNeeded())
        assertEquals(Outcome.Failure(AppError.MobileDataProhibited), device.restore.restore(photo.objectId, false))

        assertTrue(device.restore.restore(photo.objectId, allowMobile = true) is Outcome.Success)
    }

    @Test fun `being offline is reported as such and is not something the user can allow`() = runBlocking {
        val device = newDevice()
        device.network.state.value = NetworkSnapshot.OFFLINE

        assertEquals(AppError.NoInternet, device.restore.requireNetwork(allowMobile = true))
        assertFalse(device.restore.mobileConfirmationNeeded())
    }

    @Test fun `insufficient storage is reported before downloading`() = runBlocking {
        val photo = original.database.backup().completeObjects().first { it.kind == MediaKind.PHOTO }
        original.freeSpace = 10
        val result = original.restore.restore(photo.objectId, false)
        assertTrue((result as Outcome.Failure).error is AppError.InsufficientStorage)
        assertTrue(original.restoreFiles().isEmpty())
    }

    @Test fun `a damaged newest index falls back to the previous one`() = runBlocking {
        original.media.add("IMG_0003.jpg", content(5_000, 23))
        original.now.addAndGet(5_000)
        original.backUpEverything()
        val newest = original.catalogDocuments().first()
        original.telegram.fileFor(newest.messageId)!!.let { file ->
            file.writeBytes(file.readBytes().also { it[it.size - 60] = (it[it.size - 60] + 1).toByte() })
        }
        val device = newDevice()

        val task = device.runSync(RecoverySecret.Passphrase(PASSPHRASE))

        assertEquals(1, task.summaryData().corruptedCatalogs)
        assertEquals(2, task.summaryData().backups)
    }

    private suspend fun deleteIndexes() {
        val chat = original.chatId()
        original.catalogDocuments().forEach { original.telegram.delete(chat, listOf(it.messageId)) }
    }

    @Test fun `if every index is damaged or gone the recovery scan rebuilds the backup`() = runBlocking {
        for (document in original.catalogDocuments()) {
            original.telegram.fileFor(document.messageId)!!.writeBytes(content(400, 5))
        }
        val device = newDevice()
        val damaged = device.runSync(RecoverySecret.Passphrase(PASSPHRASE))
        assertEquals(RemoteTaskStatus.FAILED, damaged.status)
        assertEquals(AppError.CatalogCorrupted.code, damaged.errorCode)
        deleteIndexes()
        assertEquals(AppError.CatalogNotFound.code, device.runSync(RecoverySecret.Passphrase(PASSPHRASE)).errorCode)
        assertEquals(
            RemoteTaskStatus.WRONG_SECRET,
            newDevice().runRecovery(RecoverySecret.Passphrase("wrong words entirely here")).status,
        )

        val task = device.runRecovery(RecoverySecret.Passphrase(PASSPHRASE))

        assertEquals(RemoteTaskStatus.COMPLETED, task.status)
        assertEquals(2, task.summaryData().discovered.size)
        assertEquals(0, task.summaryData().incomplete)
        val files = device.restoreAll()
        assertArrayEquals(videoBytes, files.getValue("VIDEO").readBytes())
        val names = device.database.backup().completeObjects().map { it.metadataJson }
        assertTrue(names.any { it.contains("VID_0002.mp4") })
    }

    @Test fun `the recovery scan reports objects with missing parts as incomplete`() = runBlocking {
        val video = original.database.backup().completeObjects().first { it.kind == MediaKind.VIDEO }
        original.telegram.deleteOutsideApp(original.database.backup().parts(video.objectId)[0].messageId)
        deleteIndexes()
        val device = newDevice()
        val task = device.runRecovery(RecoverySecret.Passphrase(PASSPHRASE))
        assertEquals(1, task.summaryData().discovered.size)
        assertEquals(1, task.summaryData().incomplete)
    }

    @Test fun `export follows the duplicate policy and never replaces other apps files`() = runBlocking {
        val photo = original.database.backup().completeObjects().first { it.kind == MediaKind.PHOTO }
        original.restore.enqueue(listOf(photo.objectId))
        original.restore.restore(photo.objectId, false).getOrThrow()

        // The identical original is still on the device.
        assertEquals(ExportResult.SkippedDuplicate, original.restore.export(photo.objectId, false, DuplicatePolicy.SKIP))
        assertEquals(0, original.exporter.items.size)
        val both = original.restore.export(photo.objectId, false, DuplicatePolicy.KEEP_BOTH)
        assertTrue(both is ExportResult.Exported)
        assertArrayEquals(photoBytes, original.exporter.items.single().bytes)

        // Remove the original: replace now swaps only the copy this app exported.
        original.media.entries.clear()
        original.scanner.scan()
        original.exporter.items += app.ptgallery.testing.FakeExporter.Item(
            "content://someone-else", "DCIM/Camera/", "IMG_0001.jpg", ByteArray(1), mine = false,
        )
        val replaced = original.restore.export(photo.objectId, false, DuplicatePolicy.REPLACE) as ExportResult.Exported
        assertEquals(1, replaced.replaced)
        assertTrue(replaced.replaceImpossible)
        assertTrue(original.exporter.items.any { it.uri == "content://someone-else" })
        assertEquals(ExistingMedia("content://x", true).uri, "content://x")
    }

    @Test fun `location removal applies only to the exported copy and never silently fails open`() = runBlocking {
        val photo = original.database.backup().completeObjects().first { it.kind == MediaKind.PHOTO }
        val preview = original.restore.restore(photo.objectId, false).getOrThrow()
        original.restore.enqueue(listOf(photo.objectId))
        original.restore.restore(photo.objectId, false)
        original.stripper.supported = false
        assertEquals(
            ExportResult.Failed(AppError.LocationRemovalUnsupported),
            original.restore.export(photo.objectId, true, DuplicatePolicy.KEEP_BOTH),
        )
        assertEquals("nothing was exported with location", 0, original.exporter.items.size)

        original.stripper.supported = true
        original.restore.export(photo.objectId, true, DuplicatePolicy.KEEP_BOTH)
        assertTrue(original.exporter.items.single().bytes.decodeToString().startsWith("stripped:"))
        assertArrayEquals("the decrypted original is unchanged", photoBytes, preview.readBytes())
    }

    @Test fun `clearing previews removes every decrypted file`() = runBlocking {
        original.restoreAll()
        original.restore.enqueue(original.database.backup().completeObjects().map { it.objectId })
        original.restore.clearPreviews()
        assertTrue(original.restoreFiles().isEmpty())
        val first = original.database.backup().completeObjects().first()
        assertNull(original.database.restore().get(first.objectId)?.previewPath?.takeIf { File(it).exists() })
    }

    @Test fun `startup removes plaintext left by a killed process`() = runBlocking {
        val previews = File(original.restoreDirectory, "preview").apply { mkdirs() }
        File(previews, "abc.mp4.partial").writeText("half decrypted")
        assertEquals(1, original.restore.removeStalePlaintext())
        assertTrue(original.restoreFiles().isEmpty())
    }
}
