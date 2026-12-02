package app.ptgallery

import android.app.Application
import android.graphics.Bitmap
import app.ptgallery.core.AppVisibility
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.common.backup.NetworkSnapshot
import app.ptgallery.common.telegram.GatewayNetwork
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.db.RemoteTaskStatus
import app.ptgallery.data.network.NetworkLeases
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.faces.DetectedFace
import app.ptgallery.faces.FaceDetectorEngine
import app.ptgallery.faces.FaceEmbedder
import app.ptgallery.faces.FaceIndexer
import app.ptgallery.faces.FaceModelSpec
import app.ptgallery.faces.FrameDecoder
import app.ptgallery.testing.FakeMediaSource
import app.ptgallery.testing.Harness
import app.ptgallery.testing.MOBILE
import app.ptgallery.testing.PASSPHRASE
import app.ptgallery.testing.WIFI
import app.ptgallery.testing.content
import dagger.Lazy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The recovery scan used to stop when the screen turned off: the app took Telegram offline in
 * the background while the scan was still using it. These run the real coordinator.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackgroundNetworkTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(120, TimeUnit.SECONDS)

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

    private fun coordinator(device: Harness, scope: CoroutineScope) = AppCoordinator(
        ApplicationProvider.getApplicationContext(), scope, device.settings, device.network, device.media,
        device.scheduler, Lazy { device.telegram }, Lazy { device.engine }, Lazy { device.database },
        Lazy { device.repository }, Lazy { device.scanner }, Lazy { device.maintenance }, Lazy { device.restore },
        device.leases,
        Lazy {
            FaceIndexer(
                device.database, NoFrames, NoDetector, NoEmbedder, device.conditions, device.settings,
                Dispatchers.Default, { 1L },
            )
        },
        Lazy { device.previews }, AppVisibility(),
    )

    private suspend fun awaitNetwork(device: Harness, expected: GatewayNetwork) = withTimeout(10_000) {
        while (device.telegram.networkHistory.lastOrNull() != expected) delay(20)
    }

    @Test fun `turning the screen off doesn't stop a load or a recovery scan in manual backup mode`() = runBlocking {
        val original = Harness(ApplicationProvider.getApplicationContext(), folder.root)
        original.media.add("IMG_0001.jpg", content(9_000, 61))
        original.backUpEverything()
        val device = Harness(
            ApplicationProvider.getApplicationContext(), folder.root, original.telegram, createVault = false,
            media = FakeMediaSource(),
        )
        // Manual mode allows no automatic uploads, so in the background the app goes offline.
        device.settings.update { it.copy(backupMode = BackupMode.MANUAL_ONLY, telegramWasAuthorized = true) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = coordinator(device, scope)
        try {
            app.start()
            for (kind in listOf(RemoteTaskKind.SYNC, RemoteTaskKind.RECOVERY)) {
                app.onForeground()
                awaitNetwork(device, GatewayNetwork.WIFI)
                var screenOff = false
                device.telegram.faults.beforeRequest = { request ->
                    if (request == "list" && !screenOff) {
                        screenOff = true
                        app.onBackground()
                        delay(500) // Time for the app to react to going into the background.
                    }
                }

                val secret = RecoverySecret.Passphrase(PASSPHRASE)
                val task = if (kind == RemoteTaskKind.SYNC) device.runSync(secret) else device.runRecovery(secret)

                assertEquals("$kind: ${task.errorCode}", true, screenOff)
                assertEquals("$kind: ${task.errorCode}", RemoteTaskStatus.COMPLETED, task.status)
                device.telegram.faults.beforeRequest = null
                // With nothing left to do, a background app goes offline again.
                awaitNetwork(device, GatewayNetwork.NONE)
            }
        } finally {
            scope.cancel()
            device.close()
            original.close()
        }
    }

    @Test fun `in the background telegram is online only for allowed uploads or work the user started`() {
        val manual = AppSettings(backupMode = BackupMode.MANUAL_ONLY)
        val wifiOnly = AppSettings()
        fun target(
            network: NetworkSnapshot,
            settings: AppSettings,
            visible: Boolean = false,
            vararg held: NetworkLeases.Lease,
        ) = AppCoordinator.targetNetwork(network, settings, visible, held.toList())
        val asked = NetworkLeases.Lease(1, allowOnce = false)
        val allowedOnce = NetworkLeases.Lease(2, allowOnce = true)

        assertEquals(GatewayNetwork.NONE, target(WIFI, manual))
        assertEquals(GatewayNetwork.WIFI, target(WIFI, manual, visible = true))
        assertEquals(GatewayNetwork.WIFI, target(WIFI, manual, held = arrayOf(asked)))
        assertEquals("uploads allowed", GatewayNetwork.WIFI, target(WIFI, wifiOnly))
        assertEquals("wifi only still applies", GatewayNetwork.NONE, target(MOBILE, wifiOnly, held = arrayOf(asked)))
        assertEquals(GatewayNetwork.MOBILE, target(MOBILE, wifiOnly, held = arrayOf(asked, allowedOnce)))
        assertEquals(GatewayNetwork.NONE, target(NetworkSnapshot.OFFLINE, manual, visible = true))
    }
}
