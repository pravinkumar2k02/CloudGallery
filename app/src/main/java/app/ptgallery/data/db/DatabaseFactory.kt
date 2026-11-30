package app.ptgallery.data.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.toHex
import app.ptgallery.data.security.SecretStore
import java.io.File
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/** The Room database encrypted at rest with SQLCipher under a Keystore-sealed random key. */
object DatabaseFactory {
    private const val KEY_NAME = "database_key"
    private const val RESET_MARKER = "index_was_reset"

    fun create(context: Context, secrets: SecretStore, name: String = PtgDatabase.FILE_NAME): PtgDatabase =
        Room.databaseBuilder(context, PtgDatabase::class.java, name)
            .openHelperFactory(EncryptedOpenHelperFactory { passphrase(context, secrets, name) })
            .addMigrations(*Migrations.ALL)
            .build()

    /** True once, after the local index had to be recreated because its key was lost. */
    fun consumeResetNotice(context: Context): Boolean = File(context.noBackupFilesDir, RESET_MARKER).delete()

    private fun passphrase(context: Context, secrets: SecretStore, name: String): ByteArray {
        System.loadLibrary("sqlcipher")
        val database = context.getDatabasePath(name)
        val existing = try {
            secrets.read(KEY_NAME)
        } catch (_: AppException) {
            null
        }
        val key = existing ?: run {
            // Without its key the old file can never be opened again. It only holds an index
            // that can be rebuilt from the device and from the encrypted remote catalog.
            if (database.exists()) {
                context.deleteDatabase(name)
                File(context.noBackupFilesDir, RESET_MARKER).writeText("1")
            }
            secrets.delete(KEY_NAME)
            secrets.getOrCreate(KEY_NAME, 32)
        }
        // SQLCipher's raw-key syntax: the key is already random, so no passphrase KDF is needed.
        return "x'${key.toHex()}'".toByteArray(Charsets.US_ASCII).also { key.fill(0) }
    }

    /** Defers key access to the first query, which Room runs off the main thread. */
    private class EncryptedOpenHelperFactory(private val passphrase: () -> ByteArray) : SupportSQLiteOpenHelper.Factory {
        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
            object : SupportSQLiteOpenHelper {
                private var writeAheadLogging: Boolean? = null
                private val delegate = lazy {
                    SupportOpenHelperFactory(passphrase()).create(configuration).also { helper ->
                        writeAheadLogging?.let(helper::setWriteAheadLoggingEnabled)
                    }
                }

                override val databaseName: String? get() = configuration.name
                override val writableDatabase: SupportSQLiteDatabase get() = delegate.value.writableDatabase
                override val readableDatabase: SupportSQLiteDatabase get() = delegate.value.readableDatabase

                override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
                    if (delegate.isInitialized()) delegate.value.setWriteAheadLoggingEnabled(enabled)
                    else writeAheadLogging = enabled
                }

                override fun close() {
                    if (delegate.isInitialized()) delegate.value.close()
                }
            }
    }
}
