package app.ptgallery

import android.app.Application
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import app.ptgallery.backup.RunResult
import app.ptgallery.backup.work.ScheduledRun
import app.ptgallery.backup.work.facePolicy
import app.ptgallery.common.backup.NetworkSnapshot
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.WaitReason
import app.ptgallery.common.telegram.GatewayNetwork
import app.ptgallery.core.AppVisibility
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.CheckInterval
import app.ptgallery.faces.DetectedFace
import app.ptgallery.faces.FaceDetectorEngine
import app.ptgallery.faces.FaceEmbedder
import app.ptgallery.faces.FaceIndexer
import app.ptgallery.faces.FaceModelSpec
import app.ptgallery.faces.FrameDecoder
import app.ptgallery.testing.Harness
import app.ptgallery.testing.PART
import app.ptgallery.testing.content
import dagger.Lazy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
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
import org.robolectric.annotation.GraphicsMode

/** "Back up while the app is closed": on, closing the app changes nothing; off, backup waits for it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupWhileClosedTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(180, TimeUnit.SECONDS)

    private lateinit var app: Harness

    @Before fun setUp() {
        app = Harness(ApplicationProvider.getApplicationContext(), folder.root)
    }

    @After fun tearDown() = app.close()

    @Test fun `turned on, new files are backed up with the app closed`() = runBlocking {
        app.appOpen = false
        val key = app.media.add("new.jpg", content(5_000, 1))

        app.backUpEverything()

        assertEquals(BackupStatus.BACKED_UP, app.status(key))
    }

    @Test fun `turned off, nothing is sent while the app is closed, and opening it carries on`() = runBlocking {
        app.settings.update { it.copy(backupWhileClosed = false) }
        app.appOpen = false
        val key = app.media.add("new.jpg", content(5_000, 2))

        val closed = app.backUpEverything()

        assertEquals(WaitReason.APP_CLOSED, (closed as RunResult.Waiting).reason)
        assertTrue(app.mediaDocuments().isEmpty())
        app.appOpen = true
        app.engine.run()
        assertEquals(BackupStatus.BACKED_UP, app.status(key))
    }

    @Test fun `turned off, closing the app stops an upload part way`() = runBlocking {
        app.settings.update { it.copy(backupWhileClosed = false) }
        val key = app.media.add("clip.mp4", content((PART * 3).toInt(), 3), MediaKind.VIDEO)
        app.scanAndQueue()
        val hold = CompletableDeferred<Unit>()
        app.telegram.faults.holdUploads = hold
        val run = async(Dispatchers.Default) { app.engine.run() }
        withTimeout(30_000) { app.telegram.uploadHalfway.first { halfway -> halfway } }

        app.appOpen = false

        assertEquals(WaitReason.APP_CLOSED, (withTimeout(30_000) { run.await() } as RunResult.Waiting).reason)
        assertTrue(app.mediaDocuments().isEmpty())
        app.telegram.faults.holdUploads = null
        app.appOpen = true
        app.engine.run()
        assertEquals(BackupStatus.BACKED_UP, app.status(key))
    }

    private object NoFrames : FrameDecoder {
        override fun photo(uri: String): Bitmap? = null
    }

    private object NoDetector : FaceDetectorEngine {
        override suspend fun detect(upright: Bitmap) = emptyList<DetectedFace>()
        override fun close() = Unit
    }

    private object NoEmbedder : FaceEmbedder {
        override val model = FaceModelSpec("none", "none", "", 112, 8)
        override fun embed(alignedFaces: List<Bitmap>) = emptyList<FloatArray>()
        override fun close() = Unit
    }

    private fun coordinator(scope: CoroutineScope) = AppCoordinator(
        ApplicationProvider.getApplicationContext(), scope, app.settings, app.network, app.media, app.scheduler,
        Lazy { app.telegram }, Lazy { app.engine }, Lazy { app.database }, Lazy { app.repository }, Lazy { app.scanner },
        Lazy { app.maintenance }, Lazy { app.restore }, app.leases,
        Lazy {
            FaceIndexer(app.database, NoFrames, NoDetector, NoEmbedder, app.conditions, app.settings, Dispatchers.Default, { 1L })
        },
        Lazy { app.previews }, AppVisibility(),
    )

    private suspend fun awaitCall(name: String) = withTimeout(10_000) {
        while (name !in app.scheduler.calls) delay(20)
    }

    @Test fun `every start looks for new files, and the setting decides what waits in the background`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            coordinator(scope).start()
            // The job that woke the process may have been dropped, so the start itself scans.
            awaitCall("scan")
            awaitCall("watch")
            awaitCall("periodic=360")

            app.scheduler.calls.clear()
            app.settings.update { it.copy(backupWhileClosed = false) }
            awaitCall("stopWatching")
            awaitCall("periodic=off")
        } finally {
            scope.cancel()
        }
    }

    @Test fun `a chosen interval replaces the wait for each new photo`() = runBlocking {
        app.settings.update { it.copy(checkInterval = CheckInterval.EVERY_HOUR) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            coordinator(scope).start()
            awaitCall("periodic=60")
            awaitCall("stopWatching")
            assertFalse("watch" in app.scheduler.calls)

            app.scheduler.calls.clear()
            app.settings.update { it.copy(checkInterval = CheckInterval.EVERY_6_HOURS) }
            awaitCall("periodic=360")

            app.scheduler.calls.clear()
            app.settings.update { it.copy(checkInterval = CheckInterval.IMMEDIATE) }
            awaitCall("watch")
            awaitCall("periodic=360")
        } finally {
            scope.cancel()
        }
    }

    @Test fun `every choice of interval is allowed by Android, and a timer needs something to look for`() {
        CheckInterval.entries.forEach { choice -> assertTrue(choice.minutes == null || choice.minutes >= 15) }

        val idle = AppSettings(cloudBackupEnabled = true, backupWhileClosed = true)
        assertTrue(idle.wakesOnChange)
        assertEquals(AppSettings.SAFETY_NET_MINUTES, idle.timedCheckMinutes)

        val hourly = idle.copy(checkInterval = CheckInterval.EVERY_HOUR)
        assertFalse(hourly.wakesOnChange)
        assertEquals(60L, hourly.timedCheckMinutes)

        // Nothing to back up or group while closed: no timer, whatever was chosen.
        assertNull(hourly.copy(backupWhileClosed = false).timedCheckMinutes)
        assertNull(hourly.copy(cloudBackupEnabled = false).timedCheckMinutes)
        assertFalse(hourly.copy(backupWhileClosed = false).wakesOnChange)
        // Grouping faces with the app closed still looks on the chosen timer.
        assertEquals(
            15L,
            AppSettings(
                faceGroupingEnabled = true, backupWhileClosed = false, checkInterval = CheckInterval.EVERY_15_MINUTES,
            ).timedCheckMinutes,
        )
    }

    @Test fun `face grouping watches for new photos even when backup waits for the app`() = runBlocking {
        app.settings.update { it.copy(backupWhileClosed = false, faceGroupingEnabled = true) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            coordinator(scope).start()
            awaitCall("scan")
            awaitCall("watch")
            awaitCall("periodic=360")

            app.scheduler.calls.clear()
            app.settings.update { it.copy(faceGroupingWhileClosed = false) }
            awaitCall("stopWatching")
            awaitCall("periodic=off")
        } finally {
            scope.cancel()
        }
    }

    @Test fun `waiting for an idle phone only applies to grouping with the app closed`() {
        val idle = AppSettings(faceGroupingEnabled = true, faceIndexIdleOnly = true)
        assertTrue(idle.faceIndexNeedsIdle)
        assertFalse(idle.copy(faceGroupingWhileClosed = false).faceIndexNeedsIdle)
    }

    @Test fun `new photos aren't held back by an analysis that is waiting after interruptions`() {
        fun run(state: WorkInfo.State, attempts: Int = 0) = ScheduledRun(state, attempts, Constraints.NONE)
        assertEquals(ExistingWorkPolicy.REPLACE, facePolicy(emptyList(), replace = false))
        assertNull(facePolicy(listOf(run(WorkInfo.State.RUNNING, 3)), replace = false))
        assertNull(facePolicy(listOf(run(WorkInfo.State.ENQUEUED)), replace = false))
        assertEquals(ExistingWorkPolicy.REPLACE, facePolicy(listOf(run(WorkInfo.State.ENQUEUED, 2)), replace = false))
        assertEquals(ExistingWorkPolicy.REPLACE, facePolicy(listOf(run(WorkInfo.State.SUCCEEDED)), replace = false))
        assertEquals(ExistingWorkPolicy.REPLACE, facePolicy(listOf(run(WorkInfo.State.RUNNING)), replace = true))
    }

    @Test fun `turned off, a closed app doesn't keep telegram online`() {
        val wifi: NetworkSnapshot = app.network.state.value
        fun target(settings: AppSettings, visible: Boolean) = AppCoordinator.targetNetwork(wifi, settings, visible, emptyList())

        assertEquals(GatewayNetwork.WIFI, target(AppSettings(), visible = false))
        assertEquals(GatewayNetwork.NONE, target(AppSettings(backupWhileClosed = false), visible = false))
        assertEquals(GatewayNetwork.WIFI, target(AppSettings(backupWhileClosed = false), visible = true))
    }
}
