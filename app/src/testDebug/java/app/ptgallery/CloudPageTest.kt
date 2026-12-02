package app.ptgallery

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.MediaOrigin
import app.ptgallery.data.db.RestoreStatus
import app.ptgallery.ui.restore.ViewerPhase
import app.ptgallery.ui.viewer.CloudPageActions
import app.ptgallery.ui.viewer.CloudPageContent
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Opening a backup-only item says nothing while it loads, and speaks up only when it must. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CloudPageTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var phase by mutableStateOf<ViewerPhase>(ViewerPhase.Loading)

    private fun item(kind: MediaKind) = LocalMediaEntity(
        mediaKey = "cloud:" + "a".repeat(32), uri = "", mediaStoreId = 0, volumeName = "", origin = MediaOrigin.MEDIA_STORE,
        kind = kind, displayName = "a", mimeType = "image/jpeg", sizeBytes = 1, takenAtMs = 1, dateAddedSec = 0,
        dateModifiedSec = 0, generation = 0, width = 1, height = 1, durationMs = 0, bucketId = "", bucketName = "",
        relativePath = "", systemFavorite = false, status = BackupStatus.BACKED_UP,
    )

    private fun show(kind: MediaKind) {
        compose.setContent {
            CloudPageContent(item(kind), phase, active = true, CloudPageActions({}, {}), onTap = {}) { Box {} }
        }
    }

    private val loadingPhases = listOf(
        ViewerPhase.Loading,
        ViewerPhase.Working(RestoreStatus.QUEUED, null),
        ViewerPhase.Working(RestoreStatus.DOWNLOADING, 40),
        ViewerPhase.Working(RestoreStatus.VERIFYING, null),
        ViewerPhase.Working(RestoreStatus.DECRYPTING, null),
    )

    @Test fun `a photo loads without any message or progress`() {
        show(MediaKind.PHOTO)
        for (next in loadingPhases) {
            phase = next
            compose.waitForIdle()
            compose.onNodeWithTag("cloud-status").assertDoesNotExist()
            compose.onNodeWithTag("cloud-spinner").assertDoesNotExist()
        }
    }

    @Test fun `a video shows only a wordless spinner`() {
        show(MediaKind.VIDEO)
        phase = ViewerPhase.Working(RestoreStatus.DOWNLOADING, 40)
        compose.waitForIdle()
        compose.onNodeWithTag("cloud-spinner").assertExists()
        compose.onNodeWithTag("cloud-status").assertDoesNotExist()
    }

    @Test fun `problems and permission are still said`() {
        show(MediaKind.PHOTO)
        phase = ViewerPhase.NeedsConnection
        compose.onNodeWithText("Use this connection once").assertExists()
        phase = ViewerPhase.Failed("No internet connection.")
        compose.onNodeWithText("Retry").assertExists()
    }
}
