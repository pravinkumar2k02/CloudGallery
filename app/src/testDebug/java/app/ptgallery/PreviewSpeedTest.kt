package app.ptgallery

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.WorkInfo
import app.ptgallery.backup.work.ScheduledRun
import app.ptgallery.backup.work.previewPolicy
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.telegram.GatewayNetwork
import app.ptgallery.data.db.PreviewStatus
import app.ptgallery.data.telegram.NetworkAnnouncer
import app.ptgallery.preview.PreviewLoader
import app.ptgallery.preview.ThumbnailStore
import app.ptgallery.testing.Harness
import app.ptgallery.testing.content
import app.ptgallery.testing.fakeJpeg
import app.ptgallery.ui.gallery.CloudLibrary
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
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
import org.robolectric.annotation.GraphicsMode

/** What makes backup thumbnails appear quickly: kept ahead of time, and fetched side by side. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PreviewSpeedTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(180, TimeUnit.SECONDS)

    private lateinit var app: Harness

    @Before fun setUp() {
        app = Harness(ApplicationProvider.getApplicationContext(), folder.root)
    }

    @After fun tearDown() = app.close()

    /** Backs up [count] photos, deletes them from the phone and drops their stored thumbnails. */
    private suspend fun deletedBackups(count: Int): List<String> {
        val keys = (1..count).map { app.media.add("IMG_$it.jpg", content(4_000 + it, it)) }
        app.backUpEverything()
        val ids = keys.map { app.objectFor(it)!!.objectId }
        keys.forEach(app.media::remove)
        app.scanner.scan()
        app.thumbnails.clear()
        return ids
    }

    @Test fun `thumbnails load side by side, including ones asked for while others are loading`() = runBlocking {
        val ids = deletedBackups(9)
        val loading = AtomicInteger()
        val most = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        app.telegram.faults.beforeRequest = { request ->
            if (request == "prefix") {
                most.accumulateAndGet(loading.incrementAndGet(), ::maxOf)
                release.await()
                loading.decrementAndGet()
            }
        }
        app.previews.request(ids[0])
        val drain = async(Dispatchers.IO) { app.previews.processPending() }
        withTimeout(20_000) { while (loading.get() < 1) delay(10) }
        // Scrolled into view while the first is still on its way.
        ids.drop(1).forEach { app.previews.request(it) }
        withTimeout(20_000) { while (loading.get() < PreviewLoader.PARALLEL) delay(10) }
        release.complete(Unit)

        assertTrue(drain.await())

        assertEquals(PreviewLoader.PARALLEL, most.get())
        ids.forEach { assertNotNull(app.previews.cached(it)) }
    }

    @Test fun `while the original is on the phone its thumbnail is made there, so deleting it shows the backup at once`() =
        runBlocking {
            val key = app.media.add("IMG_1.jpg", content(5_000, 40))
            app.backUpEverything()
            val id = app.objectFor(key)!!.objectId
            app.thumbnails.clear() // As for backups made before thumbnails were kept.

            assertEquals(1, app.previews.keepFromDevice())
            assertEquals("already there", 0, app.previews.keepFromDevice())
            app.media.remove(key)
            app.scanner.scan()

            val shown = CloudLibrary(app.database, app.thumbnails, app.settings).observe().first().single()
            assertTrue(shown.uri.isNotEmpty())
            assertTrue("nothing was fetched from Telegram", app.telegram.prefixDownloads.isEmpty())
            assertEquals(Uri.fromFile(app.previews.cached(id)).toString(), shown.uri)
        }

    @Test fun `fetching ahead never downloads a whole file, but showing the item may`() = runBlocking {
        app.thumbnailMaker.supported = false // A backup without an embedded thumbnail.
        val key = app.media.add("OLD.jpg", content(6_000, 41))
        app.backUpEverything()
        app.thumbnailMaker.supported = true
        val id = app.objectFor(key)!!.objectId
        app.media.remove(key)
        app.scanner.scan()
        val before = app.telegram.downloads.size

        assertTrue(app.previews.prefetch(listOf(id)))
        assertTrue(app.previews.processPending())
        assertEquals(PreviewStatus.NEEDS_DOWNLOAD, app.database.previews().get(id)!!.status)
        assertEquals(before, app.telegram.downloads.size)

        assertTrue(app.previews.request(id))
        assertTrue(app.previews.processPending())
        assertNotNull(app.previews.cached(id))
        assertEquals(before + 1, app.telegram.downloads.size)
    }

    @Test fun `the rest of the library is fetched only on unmetered wifi`() = runBlocking {
        val ids = deletedBackups(2)
        val wifi = app.network.state.value
        app.network.state.value = wifi.copy(metered = true)
        assertFalse(app.previews.prefetch(emptyList(), ids))

        app.network.state.value = wifi
        assertTrue(app.previews.prefetch(emptyList(), ids))
        app.network.state.value = wifi.copy(metered = true)
        app.previews.processPending()
        assertTrue(app.telegram.prefixDownloads.isEmpty())
        assertEquals(0, app.database.previews().pendingCount())
    }

    @Test fun `a pause telegram asks for stops loading without marking anything failed`() = runBlocking {
        val ids = deletedBackups(3)
        val requests = AtomicInteger()
        app.telegram.faults.beforeRequest = {
            requests.incrementAndGet()
            throw AppException(AppError.FloodWait(60))
        }
        ids.forEach { app.previews.request(it) }

        assertFalse(app.previews.processPending())

        val asked = requests.get()
        assertFalse("still paused", app.previews.processPending())
        assertEquals(asked, requests.get())
        assertTrue(ids.none { app.database.previews().get(it)!!.status == PreviewStatus.FAILED })
        app.telegram.faults.beforeRequest = null
        app.now.addAndGet(61_000)
        assertTrue(app.previews.processPending())
        ids.forEach { assertNotNull(app.previews.cached(it)) }
    }

    @Test fun `opening an original leaves a thumbnail behind if there was none`() = runBlocking {
        val id = deletedBackups(1).single()
        assertNull(app.previews.cached(id))
        app.restore.restore(id, allowMobile = false).getOrThrow()

        app.previews.adopt(id)

        assertNotNull(app.previews.cached(id))
        assertEquals(PreviewStatus.READY, app.database.previews().get(id)!!.status)
    }

    @Test fun `thumbnails kept by earlier versions are moved, not fetched again`() {
        val old = folder.newFolder("cache-thumbnails")
        val id = "d".repeat(32)
        File(old, "$id.jpg").writeBytes(fakeJpeg("kept"))
        val store = ThumbnailStore(File(folder.root, "kept-thumbnails"), movedFrom = old)

        assertNotNull(store.get(id))
        assertFalse(old.exists())
    }

    @Test fun `telegram's library hears about the network only when it changes`() = runBlocking {
        val sent = ArrayList<GatewayNetwork>()
        var accept = true
        var now = GatewayNetwork.WIFI
        val announcer = NetworkAnnouncer { sent += it; accept }

        repeat(3) { announcer.announce({ now }) }
        assertEquals(listOf(GatewayNetwork.WIFI), sent)
        announcer.announce({ now }, again = true) // Another Wi-Fi network.
        now = GatewayNetwork.NONE
        accept = false
        announcer.announce({ now })
        accept = true
        announcer.announce({ now }) // The unanswered one is repeated.
        announcer.announce({ now })

        val expected = listOf(GatewayNetwork.WIFI, GatewayNetwork.WIFI, GatewayNetwork.NONE, GatewayNetwork.NONE)
        assertEquals(expected, sent)
    }

    @Test fun `a preview run about to start isn't replaced by each new tile`() {
        val wifi = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()
        val any = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        fun run(state: WorkInfo.State, attempts: Int = 0, constraints: Constraints = wifi) =
            ScheduledRun(state, attempts, constraints)

        assertEquals(ExistingWorkPolicy.REPLACE, previewPolicy(emptyList(), wifi))
        assertNull(previewPolicy(listOf(run(WorkInfo.State.ENQUEUED)), wifi))
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, previewPolicy(listOf(run(WorkInfo.State.RUNNING)), wifi))
        assertNull(previewPolicy(listOf(run(WorkInfo.State.RUNNING), run(WorkInfo.State.BLOCKED)), wifi))
        assertEquals(ExistingWorkPolicy.REPLACE, previewPolicy(listOf(run(WorkInfo.State.ENQUEUED, attempts = 2)), wifi))
        assertEquals(ExistingWorkPolicy.REPLACE, previewPolicy(listOf(run(WorkInfo.State.ENQUEUED)), any))
        assertEquals(ExistingWorkPolicy.REPLACE, previewPolicy(listOf(run(WorkInfo.State.SUCCEEDED)), wifi))
    }
}
