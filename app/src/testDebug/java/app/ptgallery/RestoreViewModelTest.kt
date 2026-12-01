package app.ptgallery

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.db.BackupAlbumEntity
import app.ptgallery.data.db.RestoreStatus
import app.ptgallery.data.telegram.FakeTelegramGateway
import app.ptgallery.testing.FakeMediaSource
import app.ptgallery.testing.Harness
import app.ptgallery.testing.MOBILE
import app.ptgallery.testing.PASSPHRASE
import app.ptgallery.testing.content
import app.ptgallery.ui.restore.AlbumContent
import app.ptgallery.ui.restore.BackupItemSource
import app.ptgallery.ui.restore.BrowserServices
import app.ptgallery.ui.restore.RestoreAlbumViewModel
import app.ptgallery.ui.restore.RestoreViewerViewModel
import app.ptgallery.ui.restore.ViewerPhase
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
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

/** The restore viewer and backup albums, driven by their real view models. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RestoreViewModelTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(120, TimeUnit.SECONDS)

    private val secret = RecoverySecret.Passphrase(PASSPHRASE)
    private val harnesses = ArrayList<Harness>()
    private val models = ArrayList<ViewModel>()

    // View models run on the main thread; the test blocks it, so Main runs wherever it's called.
    @Before fun useAnyThreadAsMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun tearDown() {
        models.forEach { it.viewModelScope.cancel() }
        harnesses.forEach { it.close() }
        Dispatchers.resetMain()
    }

    private fun harness(telegram: FakeTelegramGateway? = null) = Harness(
        ApplicationProvider.getApplicationContext(), folder.root, telegram, createVault = telegram == null,
        media = FakeMediaSource(),
    ).also { harnesses += it }

    private fun services(device: Harness) =
        BrowserServices(device.restore, device.maintenance, device.scheduler, device.settings, device.previews)

    private fun viewer(device: Harness, objectId: String) = RestoreViewerViewModel(
        SavedStateHandle(mapOf(RestoreViewerViewModel.ARGUMENT to objectId)), services(device),
        BackupItemSource(device.database, device.thumbnails), device.database,
    ).also { models += it }

    private fun album(
        device: Harness,
        albumId: String,
        saved: SavedStateHandle = SavedStateHandle(mapOf(RestoreAlbumViewModel.ARGUMENT to albumId)),
    ) = RestoreAlbumViewModel(saved, services(device), BackupItemSource(device.database, device.thumbnails), device.database)
        .also { models += it }

    private suspend fun content(model: RestoreAlbumViewModel) =
        model.state.first { it.content != AlbumContent.Loading }.content

    private suspend fun members(model: RestoreAlbumViewModel) =
        (content(model) as AlbumContent.Loaded).items.map { it.objectId }.toSet()

    private suspend fun eventually(check: suspend () -> Boolean) = withTimeout(20_000) {
        while (!check()) delay(25)
    }

    private suspend fun backedUpOnAnotherDevice(bytes: ByteArray): Pair<Harness, String> {
        val original = harness()
        original.media.add("a.jpg", bytes)
        original.backUpEverything()
        val device = harness(original.telegram)
        device.runSync(secret)
        return device to device.database.backup().completeObjects().single().objectId
    }

    @Test fun `opening downloads and verifies, cancel keeps nothing unfinished and retry works`() = runBlocking {
        val bytes = content(30_000, 80)
        val (device, id) = backedUpOnAnotherDevice(bytes)
        device.telegram.faults.chunkDelayMs = 5_000

        val model = viewer(device, id)
        model.state.first { (it.phase as? ViewerPhase.Working)?.status == RestoreStatus.DOWNLOADING }
        model.cancel()
        model.state.first { it.phase == ViewerPhase.Cancelled }
        eventually { device.database.restore().get(id) == null && device.restoreFiles().isEmpty() }

        device.telegram.faults.chunkDelayMs = 0
        model.open() // Retry.
        val shown = model.state.first { it.phase is ViewerPhase.Show }.phase as ViewerPhase.Show
        assertFalse(shown.fromDevice)
        assertTrue(shown.uri.startsWith("file:"))
        assertArrayEquals(bytes, File(Uri.parse(shown.uri).path!!).readBytes())
        assertEquals(0, device.exporter.items.size)

        model.removeDownload()
        eventually { device.restoreFiles().isEmpty() }
    }

    @Test fun `on a connection the settings rule out, the viewer asks before downloading`() = runBlocking {
        val (device, id) = backedUpOnAnotherDevice(content(3_000, 84))
        device.network.state.value = MOBILE

        val model = viewer(device, id)
        model.state.first { it.phase == ViewerPhase.NeedsConnection }
        assertTrue(device.telegram.downloads.none { it.startsWith("ptg_") })

        model.useThisConnection()
        model.state.first { it.phase is ViewerPhase.Show }
        Unit
    }

    @Test fun `a backup album shows exactly its own items, here and after loading elsewhere`() = runBlocking {
        val original = harness()
        val a = original.media.add("a.jpg", content(5_000, 81), bucket = "A")
        val b = original.media.add("b.jpg", content(5_001, 82), bucket = "B")
        val shared = original.media.add("shared.jpg", content(5_002, 83), bucket = "A")
        original.backUpEverything()
        // The same picture saved into B later: linked there, not uploaded again.
        original.media.add("shared-copy.jpg", content(5_002, 83), bucket = "B")
        original.backUpEverything()
        assertEquals(3, original.mediaDocuments().size)
        val idOf = listOf(a, b, shared).associateWith { original.objectFor(it)!!.objectId }
        val albums = original.database.backupAlbums().all().associate { it.displayName to it.backupAlbumId }
        val inA = setOf(idOf.getValue(a), idOf.getValue(shared))
        val inB = setOf(idOf.getValue(b), idOf.getValue(shared))

        assertEquals(inA, members(album(original, albums.getValue("A"))))
        assertEquals(inB, members(album(original, albums.getValue("B"))))

        // Rebuilt from the encrypted index on another device, under the same ids.
        val device = harness(original.telegram)
        device.runSync(secret)
        assertEquals(inA, members(album(device, albums.getValue("A"))))
        assertEquals(inB, members(album(device, albums.getValue("B"))))

        // Deleting a file from the phone doesn't take its backup out of the album.
        original.media.remove(a)
        original.scanner.scan()
        assertEquals(inA, members(album(original, albums.getValue("A"))))
    }

    @Test fun `an empty album is empty and an unknown album never shows everything`() = runBlocking {
        val original = harness()
        original.media.add("a.jpg", content(5_000, 85))
        original.backUpEverything()
        val empty = "e".repeat(32)
        original.database.backupAlbums().upsert(BackupAlbumEntity(empty, "Empty", "", null, 1, 1))

        assertEquals(AlbumContent.Loaded("Empty", emptyList()), content(album(original, empty)))
        for (id in listOf("", "all", "../albums", "e".repeat(31), "f".repeat(32))) {
            assertEquals(id, AlbumContent.Missing, content(album(original, id)))
        }
        assertEquals(AlbumContent.Missing, content(album(original, "", SavedStateHandle())))
    }

    @Test fun `an album keeps its selection when Android recreates the app`() = runBlocking {
        val original = harness()
        original.media.add("a.jpg", content(5_000, 86))
        original.media.add("b.jpg", content(5_001, 87))
        original.backUpEverything()
        val albumId = original.database.backupAlbums().all().single().backupAlbumId
        val saved = SavedStateHandle(mapOf(RestoreAlbumViewModel.ARGUMENT to albumId))
        val before = album(original, albumId, saved)
        val chosen = members(before).first()
        before.toggle(chosen)
        before.state.first { it.browser.selection == setOf(chosen) }

        // What Android keeps and hands back after killing the process.
        val restored = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        val after = album(original, albumId, restored)

        val state = after.state.first { it.browser.selection.isNotEmpty() }
        assertEquals(setOf(chosen), state.browser.selection)
        assertEquals(2, (state.content as AlbumContent.Loaded).items.size)
    }
}
