package app.ptgallery

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.backup.RunResult
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.common.backup.BackupSizeLimit
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.EventType
import app.ptgallery.testing.Harness
import app.ptgallery.testing.MOBILE
import app.ptgallery.testing.PART
import app.ptgallery.testing.content
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The maximum size of a file that may be backed up, through the real queue and upload engine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SizeLimitTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(120, TimeUnit.SECONDS)

    private lateinit var app: Harness

    @Before fun setUp() {
        app = Harness(ApplicationProvider.getApplicationContext(), folder.root)
    }

    @After fun tearDown() = app.close()

    private suspend fun limit(bytes: Long) = app.settings.update { it.copy(maxBackupFileBytes = bytes) }

    private suspend fun events(type: EventType) =
        app.database.events().observeRecent(500).first().count { it.type == type }

    private suspend fun queued() = app.database.queue().all().map { it.mediaKey }.toSet()

    @Test fun `one byte under and exactly at the limit are backed up and one byte over is skipped`() = runBlocking {
        limit(10_000)
        val under = app.media.add("under.jpg", content(9_999, 1))
        val exact = app.media.add("exact.jpg", content(10_000, 2))
        val over = app.media.add("over.mp4", content(10_001, 3), MediaKind.VIDEO)

        app.backUpEverything()

        assertEquals(BackupStatus.BACKED_UP, app.status(under))
        assertEquals(BackupStatus.BACKED_UP, app.status(exact))
        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(over))
        assertFalse("a skip is not a failure", app.status(over).isFailed)
        assertNull("nothing was prepared for it", app.objectFor(over))
        assertNull("it isn't waiting in the queue", app.database.queue().get(over))
        assertEquals(2, app.mediaDocuments().size)
        assertEquals(1, events(EventType.ITEM_SKIPPED_SIZE))
        assertEquals(0, events(EventType.ITEM_FAILED))
    }

    @Test fun `with no limit, the default, files of every size are backed up`() = runBlocking {
        assertEquals(BackupSizeLimit.NO_LIMIT, app.settings.current().maxBackupFileBytes)
        val large = app.media.add("large.mp4", content((PART * 3 + 1).toInt(), 4), MediaKind.VIDEO)

        app.backUpEverything()

        assertEquals(BackupStatus.BACKED_UP, app.status(large))
    }

    @Test fun `an invalid limit is never saved`() = runBlocking {
        for (bytes in listOf(-1L, BackupSizeLimit.MAX_BYTES + 1, Long.MAX_VALUE, Long.MIN_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { app.sizeLimits.setLimit(bytes) } }
        }
        assertEquals(BackupSizeLimit.NO_LIMIT, app.settings.current().maxBackupFileBytes)
    }

    @Test fun `a file whose size can't be determined is never uploaded, limit or not`() = runBlocking {
        val unknown = app.media.add("unknown.jpg", content(5_000, 5), reportedSize = BackupSizeLimit.UNKNOWN_SIZE)

        app.backUpEverything()

        assertEquals(BackupStatus.SIZE_UNKNOWN, app.status(unknown))
        // Asking for it by hand doesn't change that.
        val asked = app.repository.enqueueDetailed(listOf(unknown), userInitiated = true)
        assertEquals(1, asked.unknownSize)
        assertEquals(0, asked.queued)
        app.engine.run(userRequested = true)
        assertTrue(app.mediaDocuments().isEmpty())
        assertEquals(BackupStatus.SIZE_UNKNOWN, app.status(unknown))
    }

    @Test fun `the real size is checked again just before anything is encrypted`() = runBlocking {
        // MediaStore under-reports one file; the other was queued before the limit was lowered.
        val grown = app.media.add("grown.jpg", content(20_000, 6), reportedSize = 8_000)
        val earlier = app.media.add("earlier.jpg", content(12_000, 7))
        app.scanAndQueue()
        assertEquals(setOf(grown, earlier), queued())
        limit(10_000)

        app.engine.run()

        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(grown))
        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(earlier))
        assertTrue(app.mediaDocuments().isEmpty())
        assertTrue("nothing was encrypted", app.outgoing.listFiles().orEmpty().isEmpty())
    }

    @Test fun `lowering the limit cancels waiting uploads but lets the one in progress finish`() = runBlocking {
        val video = app.media.add("first.mp4", content((PART * 2 + 10).toInt(), 8), MediaKind.VIDEO)
        val photo = app.media.add("second.jpg", content(9_000, 9))
        app.scanner.scan()
        app.repository.enqueue(listOf(video), userInitiated = true) // User-initiated goes first.
        app.repository.enqueue(listOf(photo), userInitiated = false)
        val hold = CompletableDeferred<Unit>()
        app.telegram.faults.holdUploads = hold
        val run = async(Dispatchers.Default) { app.engine.run() }
        withTimeout(30_000) { app.telegram.uploadHalfway.first { it } }

        val change = app.sizeLimits.setLimit(5_000)

        assertEquals(1, change.newlySkipped)
        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(photo))
        assertTrue("the upload in progress isn't interrupted", app.status(video).isActive)
        hold.complete(Unit)
        withTimeout(60_000) { run.await() }
        assertEquals(BackupStatus.BACKED_UP, app.status(video))
        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(photo))
        assertEquals(0, app.telegram.cancelledUploads)
    }

    @Test fun `paused uploads that no longer fit are skipped and the others stay paused`() = runBlocking {
        val big = app.media.add("big.jpg", content(9_000, 10))
        val small = app.media.add("small.jpg", content(1_000, 11))
        app.scanAndQueue()
        app.repository.pause(big)
        app.repository.pause(small)

        app.sizeLimits.setLimit(5_000)

        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(big))
        assertEquals(BackupStatus.PAUSED, app.status(small))
    }

    @Test fun `with automatic backup on, raising the limit queues skipped files once each`() = runBlocking {
        limit(5_000)
        val first = app.media.add("a.jpg", content(6_000, 12))
        val second = app.media.add("b.jpg", content(7_000, 13))
        app.backUpEverything()
        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(first))
        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(second))

        val change = app.sizeLimits.setLimit(BackupSizeLimit.NO_LIMIT)

        assertEquals(2, change.requeued)
        assertEquals(0, change.awaitingReevaluation)
        assertTrue("upload" in app.scheduler.calls)
        assertEquals(0, app.sizeLimits.reevaluate().queued)
        assertEquals(2, app.database.queue().all().size)
        app.engine.run()
        assertEquals(BackupStatus.BACKED_UP, app.status(first))
        assertEquals(2, app.mediaDocuments().size)
        assertEquals(0, app.database.localMedia().skipped().size)
    }

    @Test fun `with automatic backup off, the re-evaluate button queues the files that now fit`() = runBlocking {
        app.settings.update { it.copy(autoBackupNewMedia = false, maxBackupFileBytes = 5_000) }
        val big = app.media.add("big.jpg", content(6_000, 14))
        val huge = app.media.add("huge.jpg", content(50_000, 15))
        app.scanner.scan()
        assertEquals(2, app.repository.enqueueDetailed(listOf(big, huge), userInitiated = true).tooLarge)

        val change = app.sizeLimits.setLimit(10_000)

        assertEquals(0, change.requeued)
        assertEquals(1, change.awaitingReevaluation)
        assertEquals("no longer shown as over the limit", BackupStatus.DISCOVERED, app.status(big))
        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(huge))
        assertTrue(queued().isEmpty())

        assertEquals(1, app.sizeLimits.reevaluate().queued)

        assertEquals(setOf(big), queued())
        assertEquals(0, app.sizeLimits.reevaluate().queued)
        assertEquals(setOf(big), queued())
        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(huge))
    }

    @Test fun `a lifted skip is forgotten once the limit rules the file out again`() = runBlocking {
        app.settings.update { it.copy(autoBackupNewMedia = false, maxBackupFileBytes = 5_000) }
        val key = app.media.add("a.jpg", content(6_000, 16))
        app.scanner.scan()
        app.repository.enqueue(listOf(key), userInitiated = true)
        app.sizeLimits.setLimit(BackupSizeLimit.NO_LIMIT)

        app.sizeLimits.setLimit(2_000)

        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(key))
        assertEquals(0, app.repository.liftedSkipCount())
    }

    @Test fun `re-evaluating measures files again and queues those whose size is now known`() = runBlocking {
        val bytes = content(3_000, 17)
        val key = app.media.add("late.jpg", bytes, reportedSize = BackupSizeLimit.UNKNOWN_SIZE)
        app.backUpEverything()
        assertEquals(BackupStatus.SIZE_UNKNOWN, app.status(key))
        app.media.modify(key, bytes) // MediaStore reports the size now.

        assertEquals(1, app.sizeLimits.reevaluate().queued)

        app.engine.run()
        assertEquals(BackupStatus.BACKED_UP, app.status(key))
    }

    @Test fun `the limit applies the same over mobile data and in manual mode`() = runBlocking {
        app.settings.update { it.copy(backupMode = BackupMode.WIFI_OR_MOBILE, maxBackupFileBytes = 4_000) }
        app.network.state.value = MOBILE
        val key = app.media.add("a.jpg", content(4_001, 18))

        app.backUpEverything()
        assertEquals(BackupStatus.SKIPPED_SIZE_LIMIT, app.status(key))

        app.settings.update { it.copy(backupMode = BackupMode.MANUAL_ONLY) }
        assertEquals(1, app.repository.enqueueDetailed(listOf(key), userInitiated = true).tooLarge)
        assertEquals(RunResult.Drained(0, null), app.engine.run(userRequested = true))
        assertTrue(app.mediaDocuments().isEmpty())
    }
}
