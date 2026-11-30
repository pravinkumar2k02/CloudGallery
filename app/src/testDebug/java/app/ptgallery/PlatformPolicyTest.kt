package app.ptgallery

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.backup.work.WorkConstraints
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.security.LockTimeout
import app.ptgallery.core.SafeLog
import app.ptgallery.crypto.Argon2Settings
import app.ptgallery.crypto.KeySlots
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.data.media.MediaPermissions
import app.ptgallery.data.security.ProtectionMode
import app.ptgallery.data.security.SecretStore
import app.ptgallery.data.security.VaultRepository
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.lock.AppLockManager
import app.ptgallery.lock.LockState
import app.ptgallery.restore.MediaStoreExporter
import app.ptgallery.testing.FastKdf
import app.ptgallery.testing.InMemorySettings
import app.ptgallery.testing.SoftwareDeviceCipher
import app.ptgallery.ui.auth.PhoneNumbers
import androidx.work.NetworkType
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlatformPolicyTest {
    @get:Rule val folder = TemporaryFolder()

    private val kdf = Argon2Settings(19 * 1024, 2)

    private fun repository(cipher: SoftwareDeviceCipher = SoftwareDeviceCipher(), root: File = folder.newFolder()) =
        VaultRepository(SecretStore(File(root, "secrets"), cipher), File(root, "vault.json"), KeySlots(FastKdf))

    @Test fun `defaults are wifi only without roaming and with cloud backup off`() {
        val defaults = AppSettings()
        assertEquals(BackupMode.WIFI_ONLY, defaults.backupMode)
        assertFalse(defaults.allowRoaming)
        assertFalse(defaults.cloudBackupEnabled)
        assertFalse(defaults.faceGroupingEnabled)
        assertEquals(NetworkType.UNMETERED, WorkConstraints.forUpload(defaults, userInitiated = false).requiredNetworkType)
        assertEquals(NetworkType.UNMETERED, WorkConstraints.forUpload(defaults, userInitiated = true).requiredNetworkType)
    }

    @Test fun `work constraints follow the selected policy`() {
        val mobile = AppSettings(backupMode = BackupMode.WIFI_OR_MOBILE)
        assertEquals(NetworkType.NOT_ROAMING, WorkConstraints.forUpload(mobile, false).requiredNetworkType)
        assertEquals(
            NetworkType.CONNECTED, WorkConstraints.forUpload(mobile.copy(allowRoaming = true), false).requiredNetworkType,
        )
        assertTrue(WorkConstraints.forUpload(AppSettings(chargingOnly = true), false).requiresCharging())
    }

    @Test fun `secrets are bound to their names and to the device key`() {
        val directory = folder.newFolder()
        val cipher = SoftwareDeviceCipher()
        val store = SecretStore(directory, cipher)
        store.write("alpha", byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), store.read("alpha"))
        File(directory, "alpha.sealed").copyTo(File(directory, "beta.sealed"))
        for (attempt in listOf({ store.read("beta") }, { SecretStore(directory, SoftwareDeviceCipher()).read("alpha") })) {
            try {
                attempt()
                fail("opened with the wrong name or key")
            } catch (e: AppException) {
                assertEquals(AppError.KeystoreKeyInvalidated, e.error)
            }
        }
        assertFalse(File(directory, "alpha.sealed").readBytes().toList().windowed(3).contains(listOf<Byte>(1, 2, 3)))
    }

    @Test fun `device bound vault has no portable slots and upgrading keeps the same key`() {
        val vaults = repository()
        vaults.createDeviceBound()
        val before = vaults.activeVault()
        assertEquals(ProtectionMode.DEVICE_BOUND, vaults.status.value.mode)
        assertTrue(before.slots.isEmpty())

        vaults.setRecoverySecrets("lantern orbit pickle monsoon", ByteArray(20) { 7 }, kdf)

        val after = vaults.activeVault()
        assertEquals(ProtectionMode.RECOVERABLE, vaults.status.value.mode)
        assertTrue(vaults.status.value.hasRecoveryKey)
        assertEquals(2, after.slots.size)
        assertArrayEquals(before.key.id, after.key.id)
        assertArrayEquals(before.key.exportMasterKey(), after.key.exportMasterKey())
    }

    @Test fun `neither passphrase nor recovery key is ever written to disk`() {
        val root = folder.newFolder()
        val recovery = ByteArray(20) { (it * 7).toByte() }
        repository(root = root).setRecoverySecrets("lantern orbit pickle monsoon", recovery, kdf)
        val written = root.walkTopDown().filter { it.isFile }.joinToString { it.readBytes().toString(Charsets.ISO_8859_1) }
        assertFalse(written.contains("lantern orbit"))
        assertFalse(written.contains(recovery.toString(Charsets.ISO_8859_1)))
    }

    @Test fun `changing the passphrase invalidates the old one for the current slots`() {
        val vaults = repository()
        vaults.setRecoverySecrets("lantern orbit pickle monsoon", null, kdf)
        val id = vaults.activeVault().key.id
        vaults.setRecoverySecrets("a different long passphrase now", null, kdf)
        assertArrayEquals(id, vaults.activeVault().key.id)
        assertTrue(vaults.verifySecret(RecoverySecret.Passphrase("a different long passphrase now")))
        assertFalse(vaults.verifySecret(RecoverySecret.Passphrase("lantern orbit pickle monsoon")))
    }

    @Test fun `a lost device key surfaces as a typed error rather than a new vault`() {
        val root = folder.newFolder()
        repository(root = root).createDeviceBound()
        val afterKeyLoss = repository(SoftwareDeviceCipher(), root)
        try {
            afterKeyLoss.activeVault()
            fail("must not open")
        } catch (e: AppException) {
            assertEquals(AppError.KeystoreKeyInvalidated, e.error)
        }
    }

    @Test fun `media permission states are interpreted per android version`() {
        fun access(sdk: Int, vararg granted: String) = MediaPermissions.evaluate(sdk) { it in granted }
        assertEquals(MediaAccess.NONE, access(30))
        assertEquals(MediaAccess.FULL, access(32, Manifest.permission.READ_EXTERNAL_STORAGE))
        assertEquals(MediaAccess.NONE, access(33, Manifest.permission.READ_EXTERNAL_STORAGE))
        assertEquals(MediaAccess.PARTIAL, access(33, Manifest.permission.READ_MEDIA_IMAGES))
        assertEquals(
            MediaAccess.FULL,
            access(33, Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO),
        )
        assertEquals(MediaAccess.PARTIAL, access(34, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED))
        assertEquals(MediaAccess.NONE, access(34))
    }

    @Test fun `exports only go to folders android allows and cannot traverse`() {
        assertEquals("DCIM/Camera/", MediaStoreExporter.allowedFolder(MediaKind.PHOTO, "DCIM/Camera/"))
        assertEquals("Movies/Trips/", MediaStoreExporter.allowedFolder(MediaKind.VIDEO, "Movies/Trips"))
        val fallback = "Pictures/PrivateTelegramGallery/"
        for (path in listOf("", "Android/data/x/", "DCIM/../../etc", "Movies/clips", "WhatsApp/Media/")) {
            assertEquals(path, fallback, MediaStoreExporter.allowedFolder(MediaKind.PHOTO, path))
        }
    }

    @Test fun `phone numbers are validated per country`() {
        assertEquals("+14155552671", PhoneNumbers.toE164("US", "(415) 555-2671"))
        assertEquals("+919876543210", PhoneNumbers.toE164("IN", "98765 43210"))
        assertEquals("+4930123456", PhoneNumbers.toE164("US", "+49 30 123456"))
        assertNull(PhoneNumbers.toE164("US", "12345"))
        assertNull(PhoneNumbers.toE164("US", "hello"))
        assertNotNull(PhoneNumbers.countries().firstOrNull { it.region == "GB" && it.dialCode == 44 })
    }

    @Test fun `app lock locks on cold start and according to the timeout`() = runBlocking {
        var time = 1_000L
        val settings = InMemorySettings(AppSettings(appLockEnabled = true, lockTimeout = LockTimeout.AFTER_1_MINUTE))
        val lock = AppLockManager(settings) { time }
        assertEquals(LockState.UNKNOWN, lock.state.value)
        lock.onStart()
        assertEquals(LockState.LOCKED, lock.state.value)
        lock.unlock()

        lock.onStop(changingConfigurations = false)
        time += 30_000
        lock.onStart()
        assertEquals(LockState.UNLOCKED, lock.state.value)

        lock.onStop(changingConfigurations = false)
        time += 61_000
        lock.onStart()
        assertEquals(LockState.LOCKED, lock.state.value)
    }

    @Test fun `app lock ignores rotation and its own authentication prompt`() = runBlocking {
        var time = 0L
        val settings = InMemorySettings(AppSettings(appLockEnabled = true, lockTimeout = LockTimeout.IMMEDIATELY))
        val lock = AppLockManager(settings) { time }
        lock.onStart()
        lock.unlock()
        lock.onStop(changingConfigurations = true)
        time += 10
        lock.onStart()
        assertEquals(LockState.UNLOCKED, lock.state.value)
        lock.authenticating = true
        lock.onStop(changingConfigurations = false)
        lock.authenticating = false
        lock.onStart()
        assertEquals(LockState.UNLOCKED, lock.state.value)
        lock.onStop(changingConfigurations = false)
        lock.onStart()
        assertEquals(LockState.LOCKED, lock.state.value)
    }

    @Test fun `log messages are redacted and throwable messages are dropped`() {
        val formatted = SafeLog.format("sign in failed for +4915123456789", IllegalStateException("/storage/emulated/0/x.jpg"))
        assertFalse(formatted.contains("4915123456789"))
        assertFalse(formatted.contains("emulated"))
        assertTrue(formatted.endsWith("(IllegalStateException)"))
        assertNotNull(ApplicationProvider.getApplicationContext<Application>())
    }
}

/** Static checks over the production sources. */
class SourceHygieneTest {
    private fun sources(): List<File> {
        // Gradle runs module tests with the module directory as the working directory.
        val roots = listOf("src/main", "src/release", "../core-common/src/main", "../core-crypto/src/main")
        val files = roots.flatMap { File(it).walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
        assertTrue("source files were not found", files.size > 40)
        return files
    }

    @Test fun `only SafeLog writes to logcat or standard output`() {
        val forbidden = Regex("\\bLog\\.(v|d|i|w|e|wtf)\\(|\\bTimber\\.|\\bprintln\\(|\\bprint\\(|printStackTrace\\(")
        val offenders = sources().filter { it.name != "SafeLog.kt" }.flatMap { file ->
            file.readLines().filter { forbidden.containsMatchIn(it) }.map { "${file.name}: ${it.trim()}" }
        }
        assertEquals(emptyList<String>(), offenders)
    }

    @Test fun `the release variant cannot reference the fake telegram implementation`() {
        val offenders = sources().filter { it.readText().contains("FakeTelegramGateway") }.map { it.path }
        assertEquals(emptyList<String>(), offenders)
    }

    @Test fun `no api credentials are committed`() {
        // A Telegram API hash is 32 hex characters; none may appear in sources or build files.
        val hash = Regex("(?i)api[_ ]?hash\\W{0,12}\"?[0-9a-f]{32}\\b")
        val files = sources() + listOf(File("build.gradle.kts"), File("../gradle.properties"), File("../local.properties.example"))
        assertEquals(emptyList<String>(), files.filter { hash.containsMatchIn(it.readText()) }.map { it.path })
    }

    @Test fun `destructive database migration is never enabled`() {
        assertTrue(sources().none { it.readText().contains("fallbackToDestructiveMigration") })
    }
}
