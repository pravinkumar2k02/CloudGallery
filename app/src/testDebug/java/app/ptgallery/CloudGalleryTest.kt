package app.ptgallery

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.crypto.MediaMetadata
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.MediaOrigin
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PreviewStatus
import app.ptgallery.testing.Harness
import app.ptgallery.testing.content
import app.ptgallery.ui.gallery.CloudLibrary
import app.ptgallery.ui.gallery.cloudObjectId
import app.ptgallery.ui.gallery.cloudOnlyItems
import app.ptgallery.ui.gallery.isCloudOnly
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Which backups the Photos and Videos tabs add to the phone's own files, never showing one twice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CloudGalleryTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(180, TimeUnit.SECONDS)

    private lateinit var app: Harness
    private lateinit var library: CloudLibrary

    @Before fun setUp() {
        app = Harness(ApplicationProvider.getApplicationContext(), folder.root)
        library = CloudLibrary(app.database, app.thumbnails, app.settings)
    }

    @After fun tearDown() = app.close()

    private suspend fun cloud(): List<LocalMediaEntity> = library.observe().first()

    @Test fun `a file deleted from the phone stays visible, and nothing is shown twice`() = runBlocking {
        val bytes = content(5_000, 1)
        val gone = app.media.add("gone.jpg", bytes)
        app.media.add("kept.jpg", content(5_000, 2))
        app.backUpEverything()
        assertTrue("files on the phone aren't repeated from the backup", cloud().isEmpty())
        val backup = app.objectFor(gone)!!.objectId

        app.media.remove(gone)
        app.scanner.scan()

        val shown = cloud().single()
        assertTrue(shown.isCloudOnly)
        assertEquals(backup, shown.cloudObjectId)
        assertEquals("gone.jpg", shown.displayName)
        assertEquals(LocalAvailability.DELETED, shown.availability)
        assertTrue("the thumbnail made at upload is used", shown.uri.startsWith("file:"))

        // The same content comes back, not yet hashed: it replaces the backup entry at once.
        app.media.add("gone.jpg", bytes)
        app.scanner.scan()
        assertTrue(cloud().isEmpty())
        app.backUpEverything()
        assertTrue(cloud().isEmpty())
        assertEquals("nothing was uploaded twice", 2, app.mediaDocuments().size)
    }

    @Test fun `backup entries stay hidden while restoring requires authentication`() = runBlocking {
        val key = app.media.add("a.jpg", content(5_000, 3))
        app.backUpEverything()
        app.media.remove(key)
        app.scanner.scan()
        app.settings.update { it.copy(requireAuthForRestore = true) }
        assertTrue(cloud().isEmpty())
    }

    @Test fun `thumbnails are asked for ahead, behind the ones on screen`() = runBlocking {
        val ids = listOf("a".repeat(32), "b".repeat(32), "c".repeat(32))
        assertTrue(app.previews.prefetch(ids))
        assertEquals("nothing is queued twice", 3, app.database.previews().pendingCount().also { app.previews.prefetch(ids) })
        assertTrue(app.previews.request(ids[2]))
        assertEquals(listOf(ids[2], ids[0], ids[1]), app.database.previews().pending(3).map { it.objectId })

        app.database.previews().upsert(app.database.previews().get(ids[0])!!.copy(status = PreviewStatus.FAILED))
        assertFalse(app.previews.request(ids[0]))
        assertTrue(app.previews.request(ids[0], retryFailureOnce = true))
        app.database.previews().upsert(app.database.previews().get(ids[0])!!.copy(status = PreviewStatus.FAILED))
        assertFalse("only once", app.previews.request(ids[0], retryFailureOnce = true))
    }

    // ---- the merge rules on their own ----

    private fun backup(
        id: String,
        sha: String = id,
        size: Long = 100,
        name: String = "$id.jpg",
        takenAt: Long = 1_000_000,
        mediaKey: String? = null,
        previous: String? = null,
        remote: RemoteAvailability = RemoteAvailability.AVAILABLE,
        createdAt: Long = 1,
    ) = BackupObjectEntity(
        objectId = id, vaultId = "v", mediaKey = mediaKey, version = 1, previousObjectId = previous,
        kind = MediaKind.PHOTO, plaintextSize = size, plaintextSha256 = sha, chunkSize = 1, partPlaintextSize = size,
        partCount = 1, segmentSha256 = "", chatId = 1, metadataJson = "$name|$takenAt", state = ObjectState.COMPLETE,
        createdAtMs = createdAt, completedAtMs = createdAt, remoteAvailability = remote,
    )

    private fun file(
        key: String,
        name: String = "$key.jpg",
        size: Long = 100,
        sha: String? = null,
        takenAt: Long = 5_000_000,
        linkedTo: String? = null,
        availability: LocalAvailability = LocalAvailability.AVAILABLE,
    ) = LocalMediaEntity(
        mediaKey = key, uri = "content://$key", mediaStoreId = 1, volumeName = "external", origin = MediaOrigin.MEDIA_STORE,
        kind = MediaKind.PHOTO, displayName = name, mimeType = "image/jpeg", sizeBytes = size, takenAtMs = takenAt,
        dateAddedSec = 0, dateModifiedSec = 0, generation = 0, width = 1, height = 1, durationMs = 0, bucketId = "b",
        bucketName = "Camera", relativePath = "", systemFavorite = false, availability = availability, contentSha256 = sha,
        backupObjectId = linkedTo, status = if (linkedTo == null) BackupStatus.DISCOVERED else BackupStatus.BACKED_UP,
    )

    private fun merged(backups: List<BackupObjectEntity>, files: List<LocalMediaEntity> = emptyList()) =
        cloudOnlyItems(backups, files, { null }) {
            val (name, takenAt) = it.metadataJson.split('|')
            MediaMetadata(name, "image/jpeg", dateTakenMs = takenAt.toLong())
        }.map { it.cloudObjectId }

    @Test fun `one entry for each distinct content, newest version only, and only if Telegram has it`() {
        assertEquals(listOf("new"), merged(listOf(backup("old", sha = "x"), backup("new", sha = "x", createdAt = 2))))
        assertEquals(listOf("v2"), merged(listOf(backup("v1"), backup("v2", previous = "v1"))))
        assertTrue(merged(listOf(backup("lost", remote = RemoteAvailability.MISSING))).isEmpty())
        assertTrue(merged(listOf(backup("bad", remote = RemoteAvailability.CORRUPTED))).isEmpty())
    }

    @Test fun `anything the phone already has is left to the phone's own entry`() {
        // Identical content, whatever the name.
        assertTrue(merged(listOf(backup("a", sha = "s")), listOf(file("k", sha = "s"))).isEmpty())
        // Linked to a file on the phone that has been edited since.
        assertTrue(merged(listOf(backup("a")), listOf(file("k", size = 7, linkedTo = "a"))).isEmpty())
        assertTrue(merged(listOf(backup("a", mediaKey = "k", name = "k.jpg")), listOf(file("k", size = 7, sha = "t"))).isEmpty())
        // Not hashed yet, with the same size and the same name or time.
        assertTrue(merged(listOf(backup("a", name = "p.jpg")), listOf(file("k", name = "p.jpg"))).isEmpty())
        assertTrue(merged(listOf(backup("a", takenAt = 5_000_000)), listOf(file("k", takenAt = 5_001_000))).isEmpty())
    }

    @Test fun `different files are not mistaken for each other`() {
        assertEquals(listOf("a"), merged(listOf(backup("a")), listOf(file("k"))))
        assertEquals(listOf("a"), merged(listOf(backup("a", name = "p.jpg")), listOf(file("k", name = "p.jpg", sha = "other"))))
        // Android handed an old file's key to a new file.
        assertEquals(listOf("a"), merged(listOf(backup("a", mediaKey = "k")), listOf(file("k", size = 7, sha = "t"))))
        // A deleted file's record doesn't stand for anything.
        val deleted = file("k", sha = "s", linkedTo = "a", availability = LocalAvailability.DELETED)
        val entry = cloudOnlyItems(listOf(backup("a", sha = "s")), listOf(deleted), { null }) { MediaMetadata("a.jpg", "image/jpeg") }
        assertEquals(LocalAvailability.DELETED, entry.single().availability)
        assertEquals("", entry.single().uri)
    }

    @Test fun `a backup from elsewhere isn't marked as deleted from this phone`() {
        val entry = cloudOnlyItems(listOf(backup("a")), emptyList(), { "file:/thumb" }) { MediaMetadata("a.jpg", "image/jpeg") }
        assertEquals(LocalAvailability.UNKNOWN, entry.single().availability)
        assertEquals("file:/thumb", entry.single().uri)
    }
}
