package app.ptgallery.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert

@Database(
    version = 3,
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
        FaceReclusterEntity::class,
        BackupEventEntity::class,
        RestoreJobEntity::class,
        TombstoneEntity::class,
        RestoredPersonEntity::class,
        BackupAlbumEntity::class,
        BackupAlbumMediaCrossRef::class,
        RemoteTaskEntity::class,
        RemoteInventoryEntity::class,
        RecoveryItemEntity::class,
        PreviewJobEntity::class,
    ],
)
abstract class PtgDatabase : RoomDatabase() {
    abstract fun localMedia(): LocalMediaDao
    abstract fun albums(): AlbumDao
    abstract fun backup(): BackupDao
    abstract fun backupAlbums(): BackupAlbumDao
    abstract fun queue(): QueueDao
    abstract fun faces(): FaceDao
    abstract fun events(): EventDao
    abstract fun restore(): RestoreDao
    abstract fun tombstones(): TombstoneDao
    abstract fun restoredPeople(): RestoredPersonDao
    abstract fun remoteTasks(): RemoteTaskDao
    abstract fun previews(): PreviewDao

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

    @Query("SELECT COUNT(*) FROM tombstones WHERE objectId = :objectId")
    suspend fun count(objectId: String): Int
}
