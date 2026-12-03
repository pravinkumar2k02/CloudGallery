package app.ptgallery.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.RemoteAvailability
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

    @Query("SELECT * FROM local_media")
    fun observeAll(): Flow<List<LocalMediaEntity>>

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

    @Query("SELECT * FROM local_media WHERE backupObjectId = :objectId")
    suspend fun linkedTo(objectId: String): List<LocalMediaEntity>

    /**
     * Candidates for automatic backup: files with no backup (new, changed, or removed from the
     * backup) that the user hasn't excluded or taken out of the queue.
     */
    @Query(
        "SELECT * FROM local_media WHERE availability = 'AVAILABLE' AND excluded = 0 " +
            "AND status IN ('DISCOVERED', 'REMOTE_DELETED') " +
            "AND mediaKey NOT IN (SELECT mediaKey FROM upload_queue) ORDER BY takenAtMs DESC",
    )
    suspend fun unqueued(): List<LocalMediaEntity>

    /**
     * Items skipped because of the size limit or an unknown size, and those whose skip has
     * since been lifted without queueing them.
     */
    @Query(
        "SELECT * FROM local_media WHERE availability = 'AVAILABLE' AND excluded = 0 AND (status IN " +
            "('SKIPPED_SIZE_LIMIT','SIZE_UNKNOWN') OR (status = 'DISCOVERED' AND sizeSkipLifted = 1)) " +
            "ORDER BY takenAtMs DESC",
    )
    suspend fun skipped(): List<LocalMediaEntity>

    @Query(
        "SELECT * FROM local_media WHERE availability = 'AVAILABLE' AND excluded = 0 AND (status IN " +
            "('SKIPPED_SIZE_LIMIT','SIZE_UNKNOWN') OR (status = 'DISCOVERED' AND sizeSkipLifted = 1)) " +
            "ORDER BY takenAtMs DESC",
    )
    fun observeSkipped(): Flow<List<LocalMediaEntity>>

    /**
     * Still images only: face grouping never looks at videos. The MIME list is applied here, again
     * before decoding and again before anything is stored.
     */
    @Query(
        "SELECT * FROM local_media WHERE availability = 'AVAILABLE' AND kind = 'PHOTO' AND LOWER(mimeType) IN (:types) " +
            "AND (faceModelId IS NULL OR faceModelId != :modelId) ORDER BY takenAtMs DESC LIMIT :limit",
    )
    suspend fun needingFaceIndex(modelId: String, types: List<String>, limit: Int): List<LocalMediaEntity>

    @Query(
        "SELECT COUNT(*) FROM local_media WHERE availability = 'AVAILABLE' AND kind = 'PHOTO' " +
            "AND LOWER(mimeType) IN (:types) AND faceModelId = :modelId",
    )
    fun observeFaceIndexedCount(modelId: String, types: List<String>): Flow<Int>

    @Query(
        "SELECT COUNT(*) FROM local_media WHERE availability = 'AVAILABLE' AND kind = 'PHOTO' " +
            "AND LOWER(mimeType) IN (:types)",
    )
    fun observeFaceEligibleCount(types: List<String>): Flow<Int>

    @Query("UPDATE local_media SET faceModelId = :modelId WHERE mediaKey = :key")
    suspend fun setFaceModel(key: String, modelId: String?)

    @Query("UPDATE local_media SET faceModelId = NULL")
    suspend fun clearFaceModels()

    /** Puts photos with no stored faces back in the analysis queue. */
    @Query("UPDATE local_media SET faceModelId = NULL WHERE mediaKey NOT IN (SELECT mediaKey FROM face_embeddings)")
    suspend fun clearFaceModelsWithoutFaces()

    @Upsert
    suspend fun upsert(items: List<LocalMediaEntity>)

    @Update
    suspend fun update(item: LocalMediaEntity)

    @Query("UPDATE local_media SET status = :status, backupObjectId = :objectId, sizeSkipLifted = 0 WHERE mediaKey = :key")
    suspend fun setBackupState(key: String, status: BackupStatus, objectId: String?)

    /** The item fits the size limit again but isn't queued yet. */
    @Query("UPDATE local_media SET status = 'DISCOVERED', sizeSkipLifted = 1 WHERE mediaKey = :key")
    suspend fun liftSizeSkip(key: String)

    @Query("UPDATE local_media SET appFavorite = :favorite WHERE mediaKey = :key")
    suspend fun setFavorite(key: String, favorite: Boolean)

    @Query("UPDATE local_media SET excluded = :excluded WHERE mediaKey IN (:keys)")
    suspend fun setExcluded(keys: List<String>, excluded: Boolean)

    @Query("UPDATE local_media SET contentSha256 = :sha, fingerprintStamp = :stamp WHERE mediaKey = :key")
    suspend fun setFingerprint(key: String, sha: String, stamp: String)

    @Query("UPDATE local_media SET availability = :availability WHERE mediaKey IN (:keys)")
    suspend fun setAvailability(keys: List<String>, availability: LocalAvailability)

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

    /** Every completed version, including ones whose Telegram copy is gone or damaged. */
    @Query("SELECT * FROM backup_objects WHERE state = 'COMPLETE' ORDER BY createdAtMs DESC")
    fun observeComplete(): Flow<List<BackupObjectEntity>>

    @Query("SELECT * FROM backup_objects WHERE state = 'COMPLETE'")
    suspend fun completeObjects(): List<BackupObjectEntity>

    @Query("SELECT * FROM backup_objects WHERE state = :state")
    suspend fun objectsInState(state: ObjectState): List<BackupObjectEntity>

    @Query("SELECT * FROM backup_objects")
    suspend fun allObjects(): List<BackupObjectEntity>

    /** Only a copy Telegram can still provide counts as an existing backup. */
    @Query(
        "SELECT * FROM backup_objects WHERE state = 'COMPLETE' AND remoteAvailability IN ('AVAILABLE','UNKNOWN') " +
            "AND plaintextSha256 = :sha AND vaultId = :vaultId LIMIT 1",
    )
    suspend fun findCompleteByHash(sha: String, vaultId: String): BackupObjectEntity?

    @Query("SELECT * FROM backup_objects WHERE mediaKey = :mediaKey ORDER BY version DESC")
    suspend fun objectsForMedia(mediaKey: String): List<BackupObjectEntity>

    @Query("UPDATE backup_objects SET state = :state, completedAtMs = :completedAt WHERE objectId = :objectId")
    suspend fun setObjectState(objectId: String, state: ObjectState, completedAt: Long?)

    @Query(
        "UPDATE backup_objects SET remoteAvailability = :availability, remoteCheckedAtMs = :checkedAt " +
            "WHERE objectId = :objectId",
    )
    suspend fun setRemoteAvailability(objectId: String, availability: RemoteAvailability, checkedAt: Long)

    @Query("UPDATE backup_objects SET mediaKey = :mediaKey WHERE objectId = :objectId")
    suspend fun setMediaKey(objectId: String, mediaKey: String?)

    @Query("UPDATE backup_objects SET metadataJson = :metadataJson WHERE objectId = :objectId")
    suspend fun setMetadata(objectId: String, metadataJson: String)

    @Query("DELETE FROM backup_objects WHERE objectId = :objectId")
    suspend fun deleteObject(objectId: String)

    @Query("SELECT COALESCE(SUM(r.ciphertextSize), 0) FROM remote_files r JOIN backup_objects o USING(objectId) WHERE o.state = 'COMPLETE' AND r.state = 'CONFIRMED'")
    fun observeEncryptedBytes(): Flow<Long>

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

    @Query(
        "SELECT chatId FROM remote_files WHERE chatId != 0 " +
            "UNION SELECT chatId FROM encrypted_catalogs WHERE chatId != 0",
    )
    suspend fun chatsWithBackups(): List<Long>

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

/** An album with the number of completed backups in it. */
data class BackupAlbumSummary(
    val backupAlbumId: String,
    val displayName: String,
    val relativePath: String,
    val itemCount: Int,
    /** The most recently backed-up member, used for the cover. */
    val coverObjectId: String?,
)

@Dao
interface BackupAlbumDao {
    @Upsert
    suspend fun upsert(album: BackupAlbumEntity)

    @Query("SELECT * FROM backup_albums WHERE backupAlbumId = :id")
    suspend fun get(id: String): BackupAlbumEntity?

    @Query("SELECT * FROM backup_albums WHERE backupAlbumId = :id")
    fun observe(id: String): Flow<BackupAlbumEntity?>

    @Query("SELECT * FROM backup_albums")
    suspend fun all(): List<BackupAlbumEntity>

    @Query("SELECT * FROM backup_albums WHERE originalLocalBucketId = :bucketId ORDER BY createdAtMs, backupAlbumId LIMIT 1")
    suspend fun forBucket(bucketId: String): BackupAlbumEntity?

    @Query(
        "SELECT * FROM backup_albums WHERE originalLocalBucketId IS NULL AND relativePath = :relativePath " +
            "AND displayName = :displayName ORDER BY createdAtMs, backupAlbumId LIMIT 1",
    )
    suspend fun importedMatching(relativePath: String, displayName: String): BackupAlbumEntity?

    /** Counts completed backups only; an album with none is still listed, as empty. */
    @Query(
        "SELECT a.backupAlbumId AS backupAlbumId, a.displayName AS displayName, a.relativePath AS relativePath, " +
            "COUNT(o.objectId) AS itemCount, " +
            "(SELECT o2.objectId FROM backup_album_media m2 JOIN backup_objects o2 ON o2.objectId = m2.backupObjectId " +
            "WHERE m2.backupAlbumId = a.backupAlbumId AND o2.state = 'COMPLETE' ORDER BY o2.createdAtMs DESC, o2.objectId LIMIT 1) " +
            "AS coverObjectId " +
            "FROM backup_albums a LEFT JOIN backup_album_media m ON m.backupAlbumId = a.backupAlbumId " +
            "LEFT JOIN backup_objects o ON o.objectId = m.backupObjectId AND o.state = 'COMPLETE' " +
            "GROUP BY a.backupAlbumId ORDER BY a.displayName COLLATE NOCASE, a.backupAlbumId",
    )
    fun observeSummaries(): Flow<List<BackupAlbumSummary>>

    /** Exactly the completed backups that belong to one album; never anything else. */
    @Query(
        "SELECT o.* FROM backup_album_media m JOIN backup_objects o ON o.objectId = m.backupObjectId " +
            "WHERE m.backupAlbumId = :albumId AND o.state = 'COMPLETE' ORDER BY o.createdAtMs DESC, o.objectId",
    )
    fun observeMembers(albumId: String): Flow<List<BackupObjectEntity>>

    /** @return the row ids, -1 for memberships that already existed. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun link(refs: List<BackupAlbumMediaCrossRef>): List<Long>

    @Query("SELECT backupObjectId FROM backup_album_media WHERE backupAlbumId = :albumId")
    suspend fun memberIds(albumId: String): List<String>

    @Query("SELECT * FROM backup_album_media WHERE backupObjectId = :objectId")
    suspend fun membershipsOf(objectId: String): List<BackupAlbumMediaCrossRef>

    @Query("SELECT * FROM backup_album_media")
    suspend fun memberships(): List<BackupAlbumMediaCrossRef>

    @Query("DELETE FROM backup_album_media WHERE backupAlbumId = :albumId AND backupObjectId IN (:objectIds)")
    suspend fun unlink(albumId: String, objectIds: List<String>)

    @Query("DELETE FROM backup_albums")
    suspend fun clear()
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

    /**
     * Faces that must not exist: from video frames, videos, GIFs (re-analysed so that only still
     * ones are kept) or media that is no longer indexed.
     */
    @Query(
        "SELECT e.faceId FROM face_embeddings e LEFT JOIN local_media m ON m.mediaKey = e.mediaKey " +
            "WHERE e.frameTimeMs >= 0 OR m.mediaKey IS NULL OR m.kind != 'PHOTO' OR LOWER(m.mimeType) NOT IN (:types)",
    )
    suspend fun ineligibleFaces(types: List<String>): List<Long>

    @Query("SELECT DISTINCT personId FROM media_face_cross_ref WHERE faceId IN (:faceIds) AND personId IS NOT NULL")
    suspend fun peopleOfFaces(faceIds: List<Long>): List<Long>

    @Query("DELETE FROM media_face_cross_ref WHERE faceId IN (:faceIds)")
    suspend fun deleteRefs(faceIds: List<Long>)

    @Query("DELETE FROM face_rejections WHERE faceId IN (:faceIds)")
    suspend fun deleteRejections(faceIds: List<Long>)

    @Query("DELETE FROM face_rejections WHERE faceId = :faceId AND personId = :personId")
    suspend fun deleteRejection(faceId: Long, personId: Long)

    /** Whatever was "not one of [from]" is also "not [to]", once those groups are one. */
    @Query("INSERT OR IGNORE INTO face_rejections (faceId, personId) SELECT faceId, :to FROM face_rejections WHERE personId IN (:from)")
    suspend fun carryRejections(from: List<Long>, to: Long)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addReclusterPending(items: List<FaceReclusterEntity>)

    @Query("SELECT personId FROM face_recluster_pending")
    suspend fun reclusterPending(): List<Long>

    @Query("DELETE FROM face_recluster_pending WHERE personId IN (:ids)")
    suspend fun removeReclusterPending(ids: List<Long>)

    @Query("DELETE FROM face_recluster_pending")
    suspend fun clearReclusterPending()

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

    @Query("SELECT * FROM restore_jobs WHERE objectId = :objectId")
    fun observeJob(objectId: String): Flow<RestoreJobEntity?>

    @Query("SELECT * FROM restore_jobs ORDER BY createdAtMs DESC")
    fun observe(): Flow<List<RestoreJobEntity>>

    @Query("SELECT * FROM restore_jobs WHERE status IN ('QUEUED','DOWNLOADING','VERIFYING','DECRYPTING') ORDER BY createdAtMs")
    suspend fun unfinished(): List<RestoreJobEntity>

    @Query("SELECT * FROM restore_jobs WHERE exportPolicy IS NOT NULL AND status = 'READY' ORDER BY createdAtMs")
    suspend fun awaitingExport(): List<RestoreJobEntity>

    @Query("SELECT * FROM restore_jobs WHERE previewPath IS NOT NULL")
    suspend fun withPreviews(): List<RestoreJobEntity>

    @Query("UPDATE restore_jobs SET bytesDone = :done, bytesTotal = :total WHERE objectId = :objectId")
    suspend fun setProgress(objectId: String, done: Long, total: Long)

    @Query("DELETE FROM restore_jobs WHERE objectId = :objectId")
    suspend fun delete(objectId: String)

    @Query("DELETE FROM restore_jobs WHERE status = 'READY'")
    suspend fun deleteReadyJobs()
}

@Dao
interface RemoteTaskDao {
    @Upsert
    suspend fun upsert(task: RemoteTaskEntity)

    @Query("SELECT * FROM remote_tasks WHERE kind = :kind")
    suspend fun get(kind: RemoteTaskKind): RemoteTaskEntity?

    @Query("SELECT * FROM remote_tasks WHERE kind = :kind")
    fun observe(kind: RemoteTaskKind): Flow<RemoteTaskEntity?>

    /** Asks a running task to stop; it checks this between every step. */
    @Query("UPDATE remote_tasks SET cancelRequested = 1, updatedAtMs = :now WHERE kind = :kind AND runId = :runId")
    suspend fun requestCancel(kind: RemoteTaskKind, runId: String, now: Long)

    @Query("SELECT cancelRequested FROM remote_tasks WHERE kind = :kind AND runId = :runId")
    suspend fun cancelRequested(kind: RemoteTaskKind, runId: String): Boolean?

    @Query("DELETE FROM remote_tasks")
    suspend fun clear()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addInventory(items: List<RemoteInventoryEntity>)

    @Query("SELECT * FROM remote_inventory WHERE runId = :runId")
    suspend fun inventory(runId: String): List<RemoteInventoryEntity>

    @Query("DELETE FROM remote_inventory WHERE runId = :runId")
    suspend fun deleteInventory(runId: String)

    @Query("DELETE FROM remote_inventory WHERE runId NOT IN (SELECT runId FROM remote_tasks)")
    suspend fun deleteOrphanedInventory()

    @Upsert
    suspend fun upsertResults(items: List<RecoveryItemEntity>)

    @Query("SELECT * FROM recovery_items WHERE runId = :runId ORDER BY takenAtMs DESC, itemKey")
    fun observeResults(runId: String): Flow<List<RecoveryItemEntity>>

    @Query("SELECT * FROM recovery_items WHERE runId = :runId ORDER BY takenAtMs DESC, itemKey")
    suspend fun results(runId: String): List<RecoveryItemEntity>

    @Query("SELECT * FROM recovery_items WHERE runId = :runId AND itemKey IN (:keys)")
    suspend fun resultsByKey(runId: String, keys: List<String>): List<RecoveryItemEntity>

    @Query("UPDATE recovery_items SET actionState = :state WHERE runId = :runId AND itemKey IN (:keys)")
    suspend fun setActionState(runId: String, keys: List<String>, state: String?)

    @Query("DELETE FROM recovery_items WHERE runId NOT IN (SELECT runId FROM remote_tasks)")
    suspend fun deleteOrphanedResults()
}

@Dao
interface PreviewDao {
    @Upsert
    suspend fun upsert(job: PreviewJobEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(job: PreviewJobEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIfAbsent(jobs: List<PreviewJobEntity>)

    @Query("SELECT objectId FROM preview_jobs")
    suspend fun objectIds(): List<String>

    @Query("SELECT * FROM preview_jobs WHERE objectId = :objectId")
    suspend fun get(objectId: String): PreviewJobEntity?

    @Query("SELECT * FROM preview_jobs")
    fun observeAll(): Flow<List<PreviewJobEntity>>

    @Query("SELECT * FROM preview_jobs WHERE objectId = :objectId")
    fun observe(objectId: String): Flow<PreviewJobEntity?>

    /** Newest requests first: they're the ones on screen. */
    @Query(
        "SELECT * FROM preview_jobs WHERE status IN ('QUEUED','DOWNLOADING','DECRYPTING') " +
            "ORDER BY explicit DESC, updatedAtMs DESC, objectId LIMIT :limit",
    )
    suspend fun pending(limit: Int): List<PreviewJobEntity>

    @Query("SELECT COUNT(*) FROM preview_jobs WHERE status IN ('QUEUED','DOWNLOADING','DECRYPTING')")
    suspend fun pendingCount(): Int

    @Query("UPDATE preview_jobs SET status = 'QUEUED' WHERE status IN ('WAITING_NETWORK','DOWNLOADING','DECRYPTING')")
    suspend fun requeueInterrupted()

    @Query("UPDATE preview_jobs SET status = 'WAITING_NETWORK' WHERE status = 'QUEUED'")
    suspend fun markQueuedWaiting()

    @Query("DELETE FROM preview_jobs WHERE objectId = :objectId")
    suspend fun delete(objectId: String)

    @Query("DELETE FROM preview_jobs WHERE status IN ('WRONG_KEY','NEEDS_DOWNLOAD','FAILED','WAITING_NETWORK')")
    suspend fun forgetRetriable()

    @Query("DELETE FROM preview_jobs")
    suspend fun clear()
}

@Dao
interface RestoredPersonDao {
    @Upsert
    suspend fun upsert(items: List<RestoredPersonEntity>)

    @Query("SELECT * FROM restored_people ORDER BY name")
    fun observe(): Flow<List<RestoredPersonEntity>>

    @Query("SELECT * FROM restored_people")
    suspend fun all(): List<RestoredPersonEntity>

    /** Replaced per index, so importing one backup keeps the names from others. */
    @Query("DELETE FROM restored_people WHERE objectId IN (:objectIds)")
    suspend fun deleteFor(objectIds: List<String>)

    @Query("DELETE FROM restored_people")
    suspend fun clear()
}
