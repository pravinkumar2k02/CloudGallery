package app.ptgallery

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.crypto.Argon2Settings
import app.ptgallery.crypto.KdfLimits
import app.ptgallery.crypto.KeySlots
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.security.ProtectionMode
import app.ptgallery.data.security.SecretStore
import app.ptgallery.data.security.VaultRepository
import app.ptgallery.testing.FakeScheduler
import app.ptgallery.testing.FastKdf
import app.ptgallery.testing.Harness
import app.ptgallery.testing.PASSPHRASE
import app.ptgallery.testing.SoftwareDeviceCipher
import app.ptgallery.ui.encryption.EncryptionViewModel
import app.ptgallery.ui.encryption.KdfBenchmark
import app.ptgallery.ui.encryption.SetupStep
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EncryptionSetupTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(60, TimeUnit.SECONDS)

    private val floor = Argon2Settings(KdfLimits.MIN_MEMORY_KIB, KdfLimits.MIN_ITERATIONS)
    private lateinit var app: Harness
    private lateinit var scheduler: FakeScheduler

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        app = Harness(ApplicationProvider.getApplicationContext(), folder.root, createVault = false)
        scheduler = FakeScheduler { app }
    }

    @After fun tearDown() {
        app.close()
        Dispatchers.resetMain()
    }

    private fun viewModel() = EncryptionViewModel(
        app.vaults, app.settings, scheduler, KdfBenchmark { floor to 300L }, Dispatchers.Unconfined,
    )

    private fun cloudBackupEnabled() = runBlocking { app.settings.current().cloudBackupEnabled }

    @Test fun `cloud backup stays off until the recovery key is confirmed and acknowledged`() {
        val model = viewModel()
        model.chooseRecoverable()
        model.submitPassphrase("short", "short", withRecoveryKey = true)
        assertEquals(SetupStep.PASSPHRASE, model.state.value.step)
        model.submitPassphrase(PASSPHRASE, "$PASSPHRASE typo", withRecoveryKey = true)
        assertEquals(SetupStep.PASSPHRASE, model.state.value.step)

        model.submitPassphrase(PASSPHRASE, PASSPHRASE, withRecoveryKey = true)
        assertEquals(SetupStep.SHOW_RECOVERY_KEY, model.state.value.step)
        val groups = model.state.value.recoveryKeyGroups
        assertEquals(9, groups.size)
        model.finish(deviceBound = false) // cannot skip ahead
        assertFalse(cloudBackupEnabled())

        model.proceedToConfirmation(Random(4))
        val challenge = model.state.value.challenge
        assertEquals(3, challenge.size)
        model.confirmRecoveryKey(listOf("0000", "0000", "0000"))
        assertTrue(model.state.value.confirmationFailed)
        assertEquals(SetupStep.CONFIRM_RECOVERY_KEY, model.state.value.step)
        model.finish(deviceBound = false)
        assertFalse(cloudBackupEnabled())
        assertFalse(app.vaults.status.value.isConfigured)

        model.confirmRecoveryKey(challenge.map { groups[it].lowercase() })
        assertEquals(SetupStep.ACKNOWLEDGE, model.state.value.step)
        assertFalse("still off before the final acknowledgement", cloudBackupEnabled())

        model.finish(deviceBound = false)

        assertEquals(SetupStep.DONE, model.state.value.step)
        assertTrue(cloudBackupEnabled())
        assertEquals(ProtectionMode.RECOVERABLE, app.vaults.status.value.mode)
        assertTrue(app.vaults.status.value.hasRecoveryKey)
        assertTrue(model.state.value.recoveryKeyGroups.isEmpty())
        assertEquals("", model.recoveryKeyText())
        assertTrue("initialBackup" in scheduler.calls)
    }

    @Test fun `device bound mode is only created from its warning step`() {
        val model = viewModel()
        model.finish(deviceBound = true)
        assertFalse(app.vaults.status.value.isConfigured)
        model.chooseDeviceBound()
        model.finish(deviceBound = true)
        assertEquals(ProtectionMode.DEVICE_BOUND, app.vaults.status.value.mode)
        assertTrue(cloudBackupEnabled())
    }

    @Test fun `a vault recovered by restore can turn backup on without changing its secrets`() {
        val source = repository(File(folder.root, "other"), SoftwareDeviceCipher())
        source.setRecoverySecrets(PASSPHRASE, null, floor)
        val original = source.activeVault()
        app.vaults.unlockAndRemember(original.key.id, original.slots, RecoverySecret.Passphrase(PASSPHRASE))
        assertFalse(cloudBackupEnabled())

        viewModel().enableWithExistingVault()

        assertTrue(cloudBackupEnabled())
        assertArrayEquals(original.key.exportMasterKey(), app.vaults.activeVault().key.exportMasterKey())
    }

    private fun repository(root: File, cipher: SoftwareDeviceCipher) =
        VaultRepository(SecretStore(File(root, "secrets"), cipher), File(root, "vault.json"), KeySlots(FastKdf))

    @Test fun `after the device key is lost the passphrase restores access to the same vault`() {
        val root = folder.newFolder()
        val before = repository(root, SoftwareDeviceCipher())
        before.setRecoverySecrets(PASSPHRASE, null, floor)
        val original = before.activeVault()

        val after = repository(root, SoftwareDeviceCipher())
        assertNull("an unreadable copy counts as unknown, so restore asks for the secret",
            after.vaultFor(after.status.value.activeVaultId!!))
        // Changing secrets in this state must not silently replace the vault with a new one.
        try {
            after.setRecoverySecrets("another long passphrase entirely", null, floor)
            fail("should not create a new vault")
        } catch (e: AppException) {
            assertEquals(AppError.KeystoreKeyInvalidated, e.error)
        }
        assertEquals(before.status.value.activeVaultId, after.status.value.activeVaultId)

        after.unlockAndRemember(original.key.id, original.slots, RecoverySecret.Passphrase(PASSPHRASE))

        assertArrayEquals(original.key.exportMasterKey(), after.activeVault().key.exportMasterKey())
    }
}
