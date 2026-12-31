package app.ptgallery

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.data.security.SecretStore
import app.ptgallery.di.AppDirectories
import app.ptgallery.di.SystemAppClock
import app.ptgallery.testing.InMemorySettings
import app.ptgallery.testing.SoftwareDeviceCipher
import app.ptgallery.update.UpdateRepository
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UpdateRepositoryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `a GitHub key saved by an older version is erased when the app starts, and nothing else is`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val secrets = SecretStore(File(folder.root, "secrets"), SoftwareDeviceCipher())
        // The name versions 1.9.0 to 1.10.2 used.
        secrets.write("github_token", "ghp_example".toByteArray())
        secrets.write("something_else", byteArrayOf(1, 2, 3))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            UpdateRepository(context, InMemorySettings(), secrets, AppDirectories(context), SystemAppClock, scope)
            withTimeout(10_000) { while (secrets.exists("github_token")) delay(10) }
        } finally {
            scope.cancel()
        }
        assertFalse(secrets.exists("github_token"))
        assertArrayEquals(byteArrayOf(1, 2, 3), secrets.read("something_else"))
    }
}
