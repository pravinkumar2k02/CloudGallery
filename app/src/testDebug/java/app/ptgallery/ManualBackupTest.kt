package app.ptgallery

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.backup.ManualBackupResult
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.testing.Harness
import app.ptgallery.testing.content
import app.ptgallery.ui.backup.summary
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** "Back up now" on the Backup tab: every file without a backup, and nothing the user holds back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ManualBackupTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(120, TimeUnit.SECONDS)

    private lateinit var app: Harness

    @Before fun setUp() {
        app = Harness(ApplicationProvider.getApplicationContext(), folder.root)
    }

    @After fun tearDown() = app.close()

    @Test fun `back up now uploads files removed from the backup again, even with automatic backup off`() = runBlocking {
        val removed = app.media.add("removed.jpg", content(5_000, 1))
        app.media.add("kept.jpg", content(5_000, 2))
        app.backUpEverything()
        val oldObject = app.objectFor(removed)!!.objectId
        app.maintenance.deleteFromBackup(listOf(oldObject)).getOrThrow()
        app.settings.update { it.copy(autoBackupNewMedia = false) }
        assertEquals(BackupStatus.REMOTE_DELETED, app.status(removed))
        assertEquals(1, app.mediaDocuments().size)

        val result = app.manualBackup.queueMissing()

        assertEquals(ManualBackupResult(queued = 1, removedBefore = 1), result)
        assertEquals("Backing up 1 item, including 1 removed from backup earlier", result.summary())
        app.engine.run(userRequested = true)
        assertEquals(BackupStatus.BACKED_UP, app.status(removed))
        assertNotEquals(oldObject, app.objectFor(removed)!!.objectId)
        assertEquals(2, app.mediaDocuments().size)
        val again = app.manualBackup.queueMissing()
        assertEquals(ManualBackupResult(), again)
        assertEquals("Everything on this phone is already backed up", again.summary())
    }

    @Test fun `automatic backup re-uploads a file deleted inside Telegram once a check has noticed`() = runBlocking {
        val key = app.media.add("a.jpg", content(5_000, 3))
        app.backUpEverything()
        app.telegram.deleteOutsideApp(app.mediaDocuments().single().messageId)
        // Nothing asks Telegram, so until a check the file still counts as backed up.
        app.backUpEverything()
        assertEquals(ManualBackupResult(), app.manualBackup.queueMissing())
        assertTrue(app.mediaDocuments().isEmpty())

        app.maintenance.verifyRecent()
        app.backUpEverything()

        assertEquals(BackupStatus.BACKED_UP, app.status(key))
        assertEquals(1, app.mediaDocuments().size)
    }

    @Test fun `new files and ones taken out of the queue are picked up`() = runBlocking {
        val dismissed = app.media.add("dismissed.jpg", content(5_000, 4))
        app.scanAndQueue()
        app.repository.removeFromQueue(dismissed)
        // Added after the last look at the phone.
        val fresh = app.media.add("fresh.jpg", content(5_000, 5))

        val result = app.manualBackup.queueMissing()

        assertEquals(ManualBackupResult(queued = 2), result)
        assertEquals("Backing up 2 items", result.summary())
        app.engine.run(userRequested = true)
        assertEquals(BackupStatus.BACKED_UP, app.status(dismissed))
        assertEquals(BackupStatus.BACKED_UP, app.status(fresh))
    }

    @Test fun `files the user holds back stay as they are, and the message says why`() = runBlocking {
        val excluded = app.media.add("excluded.jpg", content(5_000, 6))
        val paused = app.media.add("paused.jpg", content(5_000, 7))
        app.media.add("elsewhere.jpg", content(5_000, 8), bucket = "Chats")
        app.media.add("large.jpg", content(20_000, 9))
        app.scanner.scan()
        app.repository.setExcluded(listOf(excluded), true)
        app.repository.enqueue(listOf(paused), userInitiated = true)
        app.repository.pause(paused)
        app.settings.update { it.copy(maxBackupFileBytes = 10_000, autoBackupBucketIds = setOf("external:Camera")) }

        val result = app.manualBackup.queueMissing()

        val expected = ManualBackupResult(newlySkipped = 1, sizeSkipped = 1, excluded = 1, paused = 1, otherFolders = 1)
        assertEquals(expected, result)
        assertEquals(
            "Nothing to back up. Left out: 1 excluded, 1 paused, 1 in folders not chosen for backup, " +
                "1 over the size limit or of unknown size",
            result.summary(),
        )
        // The large file is still counted next time, but it isn't newly skipped.
        assertEquals(expected.copy(newlySkipped = 0), app.manualBackup.queueMissing())
        app.engine.run(userRequested = true)
        assertEquals(BackupStatus.PAUSED, app.status(paused))
        assertTrue(app.mediaDocuments().isEmpty())
    }
}
