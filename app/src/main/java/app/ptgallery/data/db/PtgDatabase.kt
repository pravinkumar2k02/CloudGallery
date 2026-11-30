package app.ptgallery.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    version = 2,
    exportSchema = true,
    entities = [
        LocalMediaEntity::class,
        AlbumEntity::class,
        BackupObjectEntity::class,
        RemoteFileEntity::class,
        UploadQueueEntity::class,
        EncryptedCatalogEntity::class,
        PersonClusterEntity::class,
        FaceEmbeddingEntity::class,
        MediaFaceCrossRef::class,
        FaceRejectionEntity::class,
        BackupEventEntity::class,
        RestoreJobEntity::class,
        TombstoneEntity::class,
        RestoredPersonEntity::class,
    ],
)
abstract class PtgDatabase : RoomDatabase() {
    abstract fun localMedia(): LocalMediaDao
    abstract fun albums(): AlbumDao
    abstract fun backup(): BackupDao
    abstract fun queue(): QueueDao
    abstract fun faces(): FaceDao
    abstract fun events(): EventDao
    abstract fun restore(): RestoreDao
    abstract fun tombstones(): TombstoneDao
    abstract fun restoredPeople(): RestoredPersonDao

    companion object {
        const val FILE_NAME = "ptg.db"
    }
}

@Dao
interface TombstoneDao {
    @Upsert
    suspend fun upsert(items: List<TombstoneEntity>)

    @Query("SELECT * FROM tombstones")
    suspend fun all(): List<TombstoneEntity>
}

/**
 * Every schema change needs an entry here and an exported schema in app/schemas.
 * Destructive migration is intentionally never enabled.
 */
object Migrations {
    val V1_V2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `tombstones` (`objectId` TEXT NOT NULL, `deletedAtMs` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`objectId`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `restored_people` (`name` TEXT NOT NULL, `objectId` TEXT NOT NULL, " +
                    "PRIMARY KEY(`name`, `objectId`))",
            )
        }
    }

    val ALL: Array<Migration> = arrayOf(V1_V2)
}
