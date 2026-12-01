package app.ptgallery

import android.util.Log
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.crypto.KdfLimits
import app.ptgallery.data.db.AlbumEntity
import app.ptgallery.data.db.DatabaseFactory
import app.ptgallery.data.db.Migrations
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.security.KeyStores
import app.ptgallery.data.security.KeystoreCipher
import app.ptgallery.data.security.SecretStore
import app.ptgallery.ui.encryption.DeviceKdfBenchmark
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Android Keystore, SQLCipher, Room migration and on-device key derivation. */
@RunWith(AndroidJUnit4::class)
class PlatformSecurityDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val aliases = listOf("ptg_test_a", "ptg_test_b")
    private val scratch = File(context.cacheDir, "security-test-${UUID.randomUUID()}")
    private val databaseName = "encrypted-test.db"

    @get:Rule
    val migrations = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), PtgDatabase::class.java)

    @After fun cleanUp() {
        aliases.forEach { KeyStores.android().deleteEntry(it) }
        context.deleteDatabase(databaseName)
        scratch.deleteRecursively()
    }

    private fun assertKeyInvalid(block: () -> Unit) {
        try {
            block()
            fail("should not open")
        } catch (e: AppException) {
            assertEquals(AppError.KeystoreKeyInvalidated, e.error)
        }
    }

    @Test fun keystoreSealsAndRejectsTamperingAndForeignKeys() {
        val cipher = KeystoreCipher(aliases[0])
        val secret = ByteArray(32) { it.toByte() }
        val sealed = cipher.seal(secret, "name".toByteArray())
        assertArrayEquals(secret, cipher.open(sealed, "name".toByteArray()))
        assertFalse(sealed.contentEquals(cipher.seal(secret, "name".toByteArray())))
        assertKeyInvalid { cipher.open(sealed.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() }, "name".toByteArray()) }
        assertKeyInvalid { cipher.open(sealed, "other".toByteArray()) }
        val other = KeystoreCipher(aliases[1]).also { it.seal(secret, ByteArray(0)) }
        assertKeyInvalid { other.open(sealed, "name".toByteArray()) }
        cipher.delete()
        assertKeyInvalid { cipher.open(sealed, "name".toByteArray()) }
        Log.i("PTG-TEST", "Keystore backing on this device: ${KeystoreCipher(aliases[1]).backing()}")
    }

    @Test fun databaseIsEncryptedOnDiskAndRecoversFromKeyLoss() = runBlocking {
        val marker = "PLAINTEXT-ALBUM-MARKER"
        val secrets = SecretStore(File(scratch, "secrets"), KeystoreCipher(aliases[0]))
        context.deleteDatabase(databaseName)
        DatabaseFactory.consumeResetNotice(context)

        val first = DatabaseFactory.create(context, secrets, databaseName)
        first.albums().insert(listOf(AlbumEntity("b", marker, "DCIM/", 1, "content://x", 1)))
        assertEquals(marker, first.albums().observe().first().single().name)
        first.close()

        val file = context.getDatabasePath(databaseName)
        val onDisk = listOf(file, File(file.path + "-wal")).filter { it.exists() }
            .joinToString("") { it.readBytes().toString(Charsets.ISO_8859_1) }
        assertTrue(onDisk.isNotEmpty())
        assertFalse("not a plain SQLite file", onDisk.startsWith("SQLite format 3"))
        assertFalse(onDisk.contains(marker))

        val reopened = DatabaseFactory.create(context, secrets, databaseName)
        assertEquals(marker, reopened.albums().observe().first().single().name)
        reopened.close()
        assertFalse(DatabaseFactory.consumeResetNotice(context))

        // Losing the device key: a fresh index is created and the user is told.
        val lost = SecretStore(File(scratch, "secrets"), KeystoreCipher(aliases[1]))
        val rebuilt = DatabaseFactory.create(context, lost, databaseName)
        assertTrue(rebuilt.albums().observe().first().isEmpty())
        rebuilt.close()
        assertTrue(DatabaseFactory.consumeResetNotice(context))
    }

    @Test fun migrationFromVersion1KeepsDataAndMatchesTheExportedSchema() {
        val name = "migration-test.db"
        migrations.createDatabase(name, 1).apply {
            execSQL(
                "INSERT INTO albums (bucketId,name,relativePath,itemCount,coverUri,latestTakenMs) " +
                    "VALUES ('b','Camera','DCIM/Camera/',3,'content://x',5)",
            )
            execSQL("INSERT INTO backup_events (atMs,type,bytes,onMobile) VALUES (1,'ITEM_BACKED_UP',9,0)")
            close()
        }
        // Validates every step up to the current schema on this device's SQLite.
        val migrated = migrations.runMigrationsAndValidate(name, 3, true, *Migrations.ALL)
        migrated.query("SELECT name, itemCount FROM albums").use {
            assertTrue(it.moveToFirst())
            assertEquals("Camera", it.getString(0))
            assertEquals(3, it.getInt(1))
        }
        migrated.query("SELECT COUNT(*) FROM tombstones").use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(0))
        }
        migrated.close()
        context.deleteDatabase(name)
    }

    @Test fun argon2CalibrationStaysWithinLimitsOnDevice() {
        val (settings, millis) = DeviceKdfBenchmark.calibrate()
        Log.i(
            "PTG-TEST",
            "Argon2id on this device: ${settings.memoryKiB} KiB, t=${settings.iterations}, ${millis} ms",
        )
        assertTrue(KdfLimits.isAcceptable(settings))
        assertTrue("calibration took $millis ms", millis in 1..5_000)
    }
}
