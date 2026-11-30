package app.ptgallery.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import app.ptgallery.common.model.BackupStatus
import kotlinx.coroutines.flow.Flow

data class StatusCount(val kind: String, val status: BackupStatus, val count: Int)

data class QueueItem(
    val mediaKey: String,
    val status: BackupStatus,
    val userInitiated: Boolean,
    val attemptCount: Int,
    val nextAttemptAtMs: Long,
    val waitReason: app.ptgallery.common.model.WaitReason?,
    val errorCode: String?,
    val bytesTotal: Long,
    val bytesDone: Long,
    val displayName: String?,
    val uri: String?,
    val kind: app.ptgallery.common.model.MediaKind?,
)

@Dao
interface LocalMediaDao {
    @Query("SELECT * FROM local_media WHERE availability = 'AVAILABLE' ORDER BY takenAtMs DESC, mediaKey")
    fun observeAvailable(): Flow<List<LocalMediaEntity>>

    @Query("SELECT * FROM local_media WHERE mediaKey = :key")
    suspend fun get(key: String): LocalMediaEntity?

    @Query("SELECT * FROM local_media WHERE mediaKey = :key")
    fun observe(key: String): Flow<LocalMediaEntity?>

    @Query("SELECT * FROM local_media WHERE mediaKey IN (:keys)")
    suspend fun getAll(keys: List<String>): List<LocalMediaEntity>

    @Query("SELECT * FROM local_media")
    suspend fun snapshot(): List<LocalMediaEntity>

    @Query("SELECT * FROM local_media WHERE availability = 'AVAILABLE' AND sizeBytes = :size")
    suspend fun withSize(size: Long): List<LocalMediaEntity>

    /** Candidates for automatic backup: never queued, or removed from backup state by a content change. */
    @Query(
        "SELECT * FROM local_media WHERE availability = 'AVAILABLE' AND excluded = 0 AND status = 'DISCOVERED' " +
            "AND mediaKey NOT IN (SELECT mediaKey FROM upload_queue) ORDER BY takenAtMs DESC",
    )
    suspend fun unqueued(): List<LocalMediaEntity>

    @Query(
        "SELECT * FROM local_media WHERE availability = 'AVAILABLE' AND (faceModelId IS NULL OR faceModelId != :modelId) " +
            "ORDER BY takenAtMs DESC LIMIT :limit",
    )
    suspend fun needingFaceIndex(modelId: String, limit: Int): List<LocalMediaEntity>

    @Query("SELECT COUNT(*) FROM local_media WHERE availability = 'AVAILABLE' AND faceModelId = :modelId")
    fun observeFaceIndexedCount(modelId: String): Flow<Int>

    @Query("UPDATE local_media SET faceModelId = :modelId WHERE mediaKey = :key")
    suspend fun setFaceModel(key: String, modelId: String?)

    @Query("UPDATE local_media SET faceModelId = NULL")
    suspend fun clearFaceModels()

    @Upsert
    suspend fun upsert(items: List<LocalMediaEntity>)

    @Update
    suspend fun update(item: LocalMediaEntity)

    @Query("UPDATE local_media SET status = :status, backupObjectId = :objectId WHERE mediaKey = :key")
    suspend fun setBackupState(key: String, status: BackupStatus, objectId: String?)

    @Query("UPDATE local_media SET appFavorite = :favorite WHERE mediaKey = :key")
    suspend fun setFavorite(key: String, favorite: Boolean)

    @Query("UPDATE local_media SET excluded = :excluded WHERE mediaKey IN (:keys)")
    suspend fun setExcluded(keys: List<String>, excluded: Boolean)

    @Query("UPDATE local_media SET contentSha256 = :sha, fingerprintStamp = :stamp WHERE mediaKey = :key")
    suspend fun setFingerprint(key: String, sha: String, stamp: String)

    @Query("UPDATE local_media SET availability = :availability WHERE mediaKey IN (:keys)")
    suspend fun setAvailability(keys: List<String>, availability: Availability)

    @Query("DELETE FROM local_media WHERE mediaKey IN (:keys)")
    suspend fun delete(keys: List<String>)

    @Query(
        "SELECT kind, status, COUNT(*) AS count FROM local_media WHERE availability = 'AVAILABLE' GROUP BY kind, status",
    )
    fun observeStatusCounts(): Flow<List<StatusCount>>
}

@Dao
interface AlbumDao {
    @Query("SELECT * FROM albums ORDER BY latestTakenMs DESC")
    fun observe(): Flow<List<AlbumEntity>>

    @Query("DELETE FROM albums")
    suspend fun clear()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(albums: List<AlbumEntity>)
}

@Dao
interface BackupDao {
    @Upsert
    suspend fun upsertObject(entity: BackupObjectEntity)

    @Query("SELECT * FROM backup_objects WHERE objectId = :objectId")
    suspend fun getObject(objectId: String): BackupObjectEntity?

    @Query("SELECT * FROM backup_objects WHERE objectId = :objectId")
    fun observeObject(objectId: String): Flow<BackupObjectEntity?>

    @Query("SELECT * FROM backup_objects WHERE state = 'COMPLETE' ORDER BY createdAtMs DESC")
    fun observeComplete(): Flow<List<BackupObjectEntity>>

    @Query("SELECT * FROM backup_objects WHERE state = 'COMPLETE'")
    suspend fun completeObjects(): List<BackupObjectEntity>

    @Query("SELECT * FROM backup_objects WHERE state = :state")
    suspend fun objectsInState(state: ObjectState): List<BackupObjectEntity>

    @Query("SELECT * FROM backup_objects WHERE state = 'COMPLETE' AND plaintextSha256 = :sha AND vaultId = :vaultId LIMIT 1")
    suspend fun findCompleteByHash(sha: String, vaultId: String): BackupObjectEntity?

    @Query("SELECT * FROM backup_objects WHERE mediaKey = :mediaKey ORDER BY version DESC")
    suspend fun objectsForMedia(mediaKey: String): List<BackupObjectEntity>

    @Query("UPDATE backup_objects SET state = :state, completedAtMs = :completedAt WHERE objectId = :objectId")
    suspend fun setObjectState(objectId: String, state: ObjectState, completedAt: Long?)

    @Query("DELETE FROM backup_objects WHERE objectId = :objectId")
    suspend fun deleteObject(objectId: String)

    @Query("SELECT COALESCE(SUM(r.ciphertextSize), 0) FROM remote_files r JOIN backup_objects o USING(objectId) WHERE o.state = 'COMPLETE' AND r.state = 'CONFIRMED'")
    fun observeEncryptedBytes(): Flow<Long>

    @Query("SELECT COUNT(*) FROM backup_objects WHERE state = 'COMPLETE' AND kind = :kind")
    fun observeCompleteCount(kind: String): Flow<Int>

    @Upsert
    suspend fun upsertPart(part: RemoteFileEntity)

    @Query("SELECT * FROM remote_files WHERE objectId = :objectId ORDER BY partIndex")
    suspend fun parts(objectId: String): List<RemoteFileEntity>

    @Query("SELECT * FROM remote_files")
    suspend fun allParts(): List<RemoteFileEntity>

    @Query("SELECT * FROM remote_files WHERE chatId = :chatId AND messageId = :messageId LIMIT 1")
    suspend fun partByMessage(chatId: Long, messageId: Long): RemoteFileEntity?

    @Query("UPDATE remote_files SET state = :state WHERE objectId = :objectId AND partIndex = :partIndex")
    suspend fun setPartState(objectId: String, partIndex: Int, state: PartState)

    @Insert
    suspend fun insertCatalog(catalog: EncryptedCatalogEntity): Long

    @Query("SELECT * FROM encrypted_catalogs WHERE vaultId = :vaultId ORDER BY sequence DESC, id DESC")
    suspend fun catalogs(vaultId: String): List<EncryptedCatalogEntity>

    @Query("SELECT * FROM encrypted_catalogs ORDER BY createdAtMs DESC LIMIT 1")
    fun observeLatestCatalog(): Flow<EncryptedCatalogEntity?>

    @Query("DELETE FROM encrypted_catalogs WHERE id = :id")
    suspend fun deleteCatalog(id: Long)

    @Query("DELETE FROM encrypted_catalogs")
    suspend fun clearCatalogs()
}

@Dao
interface QueueDao {
    @Upsert
    suspend fun upsert(entry: UploadQueueEntity)

    @Query("SELECT * FROM upload_queue WHERE mediaKey = :key")
    suspend fun get(key: String): UploadQueueEntity?

    @Query("DELETE FROM upload_queue WHERE mediaKey = :key")
    suspend fun delete(key: String)

    @Query("SELECT status FROM upload_queue WHERE mediaKey = :key")
    fun observeStatus(key: String): Flow<BackupStatus?>

    @Query("DELETE FROM upload_queue")
    suspend fun clear()

    @Query("SELECT * FROM upload_queue")
    suspend fun all(): List<UploadQueueEntity>

    /**
     * The next entry that is due: user-initiated first, then oldest. Paused, permanently
     * failed and backed-off entries are not eligible.
     */
    @Query(
        "SELECT * FROM upload_queue WHERE status NOT IN ('PAUSED','FAILED_PERMANENTLY','DISCOVERED') AND nextAttemptAtMs <= :now " +
            "AND mediaKey NOT IN (:skip) ORDER BY userInitiated DESC, enqueuedAtMs, mediaKey LIMIT 1",
    )
    suspend fun nextEligible(now: Long, skip: List<String>): UploadQueueEntity?

    @Query("SELECT MIN(nextAttemptAtMs) FROM upload_queue WHERE status = 'FAILED_RETRYABLE' AND nextAttemptAtMs > :now")
    suspend fun nextRetryAt(now: Long): Long?

    @Query("SELECT COUNT(*) FROM upload_queue WHERE status NOT IN ('PAUSED','FAILED_PERMANENTLY','DISCOVERED')")
    suspend fun runnableCount(): Int

    @Query(
        "SELECT q.mediaKey, q.status, q.userInitiated, q.attemptCount, q.nextAttemptAtMs, q.waitReason, q.errorCode, " +
            "q.bytesTotal, q.bytesDone, m.displayName, m.uri, m.kind FROM upload_queue q " +
            "LEFT JOIN local_media m ON m.mediaKey = q.mediaKey WHERE q.status != 'DISCOVERED' ORDER BY " +
            "CASE WHEN q.status IN ('ENCRYPTING','UPLOADING','VERIFYING') THEN 0 ELSE 1 END, q.userInitiated DESC, q.enqueuedAtMs",
    )
    fun observeItems(): Flow<List<QueueItem>>

    /** Content changed, so an earlier "remove from queue" no longer applies. */
    @Query("DELETE FROM upload_queue WHERE status = 'DISCOVERED' AND mediaKey IN (:keys)")
    suspend fun forgetDismissals(keys: List<String>)

    @Query("UPDATE upload_queue SET bytesDone = :done, bytesTotal = :total, updatedAtMs = :now WHERE mediaKey = :key")
    suspend fun setProgress(key: String, done: Long, total: Long, now: Long)
}

@Dao
interface FaceDao {
    @Insert
    suspend fun insertEmbedding(face: FaceEmbeddingEntity): Long

    @Upsert
    suspend fun upsertRef(ref: MediaFaceCrossRef)

    @Insert
    suspend fun insertPerson(person: PersonClusterEntity): Long

    @Update
    suspend fun updatePerson(person: PersonClusterEntity)

    @Query("SELECT * FROM person_clusters")
    fun observePeople(): Flow<List<PersonClusterEntity>>

    @Query("SELECT * FROM person_clusters")
    suspend fun people(): List<PersonClusterEntity>

    @Query("SELECT * FROM person_clusters WHERE personId = :id")
    suspend fun person(id: Long): PersonClusterEntity?

    @Query("DELETE FROM person_clusters WHERE personId IN (:ids)")
    suspend fun deletePeople(ids: List<Long>)

    @Query("SELECT * FROM media_face_cross_ref")
    fun observeRefs(): Flow<List<MediaFaceCrossRef>>

    @Query("SELECT * FROM media_face_cross_ref")
    suspend fun refs(): List<MediaFaceCrossRef>

    @Query("SELECT * FROM media_face_cross_ref WHERE personId = :personId")
    suspend fun refsForPerson(personId: Long): List<MediaFaceCrossRef>

    @Query("SELECT * FROM face_embeddings WHERE modelId = :modelId")
    suspend fun embeddings(modelId: String): List<FaceEmbeddingEntity>

    @Query(
        "SELECT faceId, mediaKey, frameTimeMs, `left`, top, `right`, bottom, quality, X'' AS embedding, modelId " +
            "FROM face_embeddings",
    )
    fun observeFaceBoxes(): Flow<List<FaceEmbeddingEntity>>

    @Query("DELETE FROM face_embeddings WHERE faceId IN (:faceIds)")
    suspend fun deleteEmbeddings(faceIds: List<Long>)

    @Query("DELETE FROM face_embeddings WHERE mediaKey IN (:mediaKeys)")
    suspend fun deleteForMedia(mediaKeys: List<String>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRejections(items: List<FaceRejectionEntity>)

    @Query("SELECT * FROM face_rejections")
    suspend fun rejections(): List<FaceRejectionEntity>

    @Query("DELETE FROM face_embeddings")
    suspend fun clearEmbeddings()

    @Query("DELETE FROM media_face_cross_ref")
    suspend fun clearRefs()

    @Query("DELETE FROM person_clusters")
    suspend fun clearPeople()

    @Query("DELETE FROM face_rejections")
    suspend fun clearRejections()

    @Query("SELECT COUNT(*) FROM face_embeddings")
    fun observeFaceCount(): Flow<Int>
}

@Dao
interface EventDao {
    @Insert
    suspend fun insert(event: BackupEventEntity)

    @Query("SELECT * FROM backup_events ORDER BY atMs DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<BackupEventEntity>>

    @Query("DELETE FROM backup_events WHERE id NOT IN (SELECT id FROM backup_events ORDER BY atMs DESC LIMIT :keep)")
    suspend fun trim(keep: Int)
}

@Dao
interface RestoreDao {
    @Upsert
    suspend fun upsert(job: RestoreJobEntity)

    @Query("SELECT * FROM restore_jobs WHERE objectId = :objectId")
    suspend fun get(objectId: String): RestoreJobEntity?

    @Query("SELECT * FROM restore_jobs ORDER BY createdAtMs DESC")
    fun observe(): Flow<List<RestoreJobEntity>>

    @Query("SELECT * FROM restore_jobs WHERE status IN ('QUEUED','DOWNLOADING','VERIFYING','DECRYPTING') ORDER BY createdAtMs")
    suspend fun unfinished(): List<RestoreJobEntity>

    @Query("UPDATE restore_jobs SET bytesDone = :done, bytesTotal = :total WHERE objectId = :objectId")
    suspend fun setProgress(objectId: String, done: Long, total: Long)

    @Query("DELETE FROM restore_jobs WHERE objectId = :objectId")
    suspend fun delete(objectId: String)

    @Query("UPDATE restore_jobs SET previewPath = NULL, status = 'QUEUED' WHERE status = 'READY'")
    suspend fun forgetPreviews()

    @Query("DELETE FROM restore_jobs WHERE status = 'READY'")
    suspend fun deleteReadyJobs()
}

@Dao
interface RestoredPersonDao {
    @Upsert
    suspend fun upsert(items: List<RestoredPersonEntity>)

    @Query("SELECT * FROM restored_people ORDER BY name")
    fun observe(): Flow<List<RestoredPersonEntity>>

    @Query("SELECT * FROM restored_people")
    suspend fun all(): List<RestoredPersonEntity>

    @Query("DELETE FROM restored_people")
    suspend fun clear()
}
