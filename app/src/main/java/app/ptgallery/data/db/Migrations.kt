package app.ptgallery.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import app.ptgallery.crypto.CatalogAlbum
import app.ptgallery.crypto.MediaMetadata
import kotlinx.serialization.json.Json

/**
 * Every schema change needs an entry here and an exported schema in app/schemas.
 * Destructive migration is intentionally never enabled. Room runs each one in a transaction.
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

    /**
     * 1.1.0: device and Telegram availability become separate, albums get stable ids, sync,
     * recovery-scan and preview state is added, and face data taken from videos is removed.
     * No backup record, remote reference or photo face group is deleted.
     */
    val V2_V3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            separateAvailability(db)
            addRestoreColumns(db)
            createTables(db)
            backfillAlbums(db)
            removeNonStillFaces(db)
        }
    }

    val ALL: Array<Migration> = arrayOf(V1_V2, V2_V3)

    private fun separateAvailability(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `backup_objects` ADD COLUMN `remoteAvailability` TEXT NOT NULL DEFAULT 'UNKNOWN'")
        db.execSQL("ALTER TABLE `backup_objects` ADD COLUMN `remoteCheckedAtMs` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE `backup_objects` SET `remoteAvailability` = 'AVAILABLE' WHERE `state` = 'COMPLETE'")
        // "Missing in Telegram" was a lifecycle state; it is now a property of a finished backup.
        db.execSQL(
            "UPDATE `backup_objects` SET `remoteAvailability` = 'MISSING', `state` = 'COMPLETE', " +
                "`completedAtMs` = COALESCE(`completedAtMs`, `createdAtMs`) WHERE `state` = 'REMOTE_MISSING'",
        )
        db.execSQL("UPDATE `local_media` SET `availability` = 'DELETED' WHERE `availability` = 'REMOVED'")
        db.execSQL("UPDATE `local_media` SET `availability` = 'PERMISSION_LOST' WHERE `availability` = 'INACCESSIBLE'")
        db.execSQL("ALTER TABLE `local_media` ADD COLUMN `sizeSkipLifted` INTEGER NOT NULL DEFAULT 0")
    }

    private fun addRestoreColumns(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `restore_jobs` ADD COLUMN `exportPolicy` TEXT")
        db.execSQL("ALTER TABLE `restore_jobs` ADD COLUMN `removeLocation` INTEGER NOT NULL DEFAULT 0")
    }

    private fun createTables(db: SupportSQLiteDatabase) {
        listOf(
            "CREATE TABLE IF NOT EXISTS `backup_albums` (`backupAlbumId` TEXT NOT NULL, `displayName` TEXT NOT NULL, " +
                "`relativePath` TEXT NOT NULL, `originalLocalBucketId` TEXT, `createdAtMs` INTEGER NOT NULL, " +
                "`updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`backupAlbumId`))",
            "CREATE INDEX IF NOT EXISTS `index_backup_albums_originalLocalBucketId` ON `backup_albums` (`originalLocalBucketId`)",
            "CREATE TABLE IF NOT EXISTS `backup_album_media` (`backupAlbumId` TEXT NOT NULL, `backupObjectId` TEXT NOT NULL, " +
                "PRIMARY KEY(`backupAlbumId`, `backupObjectId`), FOREIGN KEY(`backupAlbumId`) REFERENCES " +
                "`backup_albums`(`backupAlbumId`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`backupObjectId`) " +
                "REFERENCES `backup_objects`(`objectId`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE INDEX IF NOT EXISTS `index_backup_album_media_backupObjectId` ON `backup_album_media` (`backupObjectId`)",
            "CREATE TABLE IF NOT EXISTS `face_recluster_pending` (`personId` INTEGER NOT NULL, PRIMARY KEY(`personId`))",
            "CREATE TABLE IF NOT EXISTS `preview_jobs` (`objectId` TEXT NOT NULL, `status` TEXT NOT NULL, `errorCode` TEXT, " +
                "`explicit` INTEGER NOT NULL, `attempts` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`objectId`))",
            "CREATE INDEX IF NOT EXISTS `index_preview_jobs_status` ON `preview_jobs` (`status`)",
            "CREATE TABLE IF NOT EXISTS `recovery_items` (`runId` TEXT NOT NULL, `itemKey` TEXT NOT NULL, " +
                "`category` TEXT NOT NULL, `note` TEXT NOT NULL, `objectId` TEXT, `mediaKey` TEXT, " +
                "`sizeBytes` INTEGER NOT NULL, `takenAtMs` INTEGER NOT NULL, `createdAtMs` INTEGER NOT NULL, " +
                "`actionState` TEXT, PRIMARY KEY(`runId`, `itemKey`))",
            "CREATE INDEX IF NOT EXISTS `index_recovery_items_runId_category` ON `recovery_items` (`runId`, `category`)",
            "CREATE TABLE IF NOT EXISTS `remote_inventory` (`runId` TEXT NOT NULL, `chatId` INTEGER NOT NULL, " +
                "`messageId` INTEGER NOT NULL, `remoteFileId` TEXT NOT NULL, `uniqueId` TEXT NOT NULL, " +
                "`fileName` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL, `dateSeconds` INTEGER NOT NULL, " +
                "PRIMARY KEY(`runId`, `chatId`, `messageId`))",
            "CREATE TABLE IF NOT EXISTS `remote_tasks` (`kind` TEXT NOT NULL, `runId` TEXT NOT NULL, " +
                "`status` TEXT NOT NULL, `phase` TEXT NOT NULL, `chatIds` TEXT NOT NULL, `chatIndex` INTEGER NOT NULL, " +
                "`cursor` INTEGER NOT NULL, `pagesRead` INTEGER NOT NULL, `lastKey` TEXT NOT NULL, " +
                "`processed` INTEGER NOT NULL, `total` INTEGER NOT NULL, `failures` INTEGER NOT NULL, `errorCode` TEXT, " +
                "`allowOnce` INTEGER NOT NULL, `cancelRequested` INTEGER NOT NULL, `summary` TEXT NOT NULL, " +
                "`startedAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, `finishedAtMs` INTEGER, " +
                "PRIMARY KEY(`kind`))",
        ).forEach(db::execSQL)
    }

    /**
     * Gives each backup the album it was made from, using the folder and album names kept in
     * its (database-encrypted) metadata. The ids match those a catalog import derives, so a later
     * sync joins these albums instead of duplicating them.
     */
    private fun backfillAlbums(db: SupportSQLiteDatabase) {
        val json = Json { ignoreUnknownKeys = true }
        val rows = db.query(
            "SELECT o.`objectId`, o.`metadataJson`, o.`createdAtMs`, m.`bucketId`, m.`bucketName`, m.`relativePath` " +
                "FROM `backup_objects` o LEFT JOIN `local_media` m ON m.`mediaKey` = o.`mediaKey` " +
                "WHERE o.`state` != 'DELETE_PENDING' ORDER BY o.`createdAtMs`, o.`objectId`",
        )
        rows.use { cursor ->
            while (cursor.moveToNext()) {
                val metadata = runCatching { json.decodeFromString(MediaMetadata.serializer(), cursor.getString(1)) }
                    .getOrNull() ?: continue
                val path = metadata.relativePath
                val name = metadata.albumName.ifBlank { path.trimEnd('/').substringAfterLast('/') }
                if (name.isBlank()) continue
                val albumId = CatalogAlbum.legacyId(path, metadata.albumName)
                val createdAt = cursor.getLong(2)
                // Only a local folder that matches the recorded one feeds this album.
                val bucket = if (!cursor.isNull(3) && cursor.getString(4) == metadata.albumName && cursor.getString(5) == path) {
                    cursor.getString(3)
                } else {
                    null
                }
                db.execSQL(
                    "INSERT OR IGNORE INTO `backup_albums` (`backupAlbumId`, `displayName`, `relativePath`, " +
                        "`originalLocalBucketId`, `createdAtMs`, `updatedAtMs`) VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>(albumId, name, path, bucket, createdAt, createdAt),
                )
                if (bucket != null) {
                    db.execSQL(
                        "UPDATE `backup_albums` SET `originalLocalBucketId` = ? WHERE `backupAlbumId` = ? " +
                            "AND `originalLocalBucketId` IS NULL",
                        arrayOf<Any?>(bucket, albumId),
                    )
                }
                db.execSQL(
                    "INSERT OR IGNORE INTO `backup_album_media` (`backupAlbumId`, `backupObjectId`) VALUES (?, ?)",
                    arrayOf<Any?>(albumId, cursor.getString(0)),
                )
            }
        }
    }

    /**
     * 1.0.0 also analysed video frames. Those faces, and anything not from a still photo, are
     * removed; GIFs are analysed again so that only still ones keep faces. Groups that lost
     * faces are recorded to be recalculated; photo faces and their groups are untouched.
     */
    private fun removeNonStillFaces(db: SupportSQLiteDatabase) {
        val doomed = "SELECT e.`faceId` FROM `face_embeddings` e LEFT JOIN `local_media` m ON m.`mediaKey` = e.`mediaKey` " +
            "WHERE e.`frameTimeMs` >= 0 OR m.`mediaKey` IS NULL OR m.`kind` != 'PHOTO' " +
            "OR LOWER(m.`mimeType`) LIKE 'video/%' OR LOWER(m.`mimeType`) = 'image/gif'"
        db.execSQL(
            "INSERT OR IGNORE INTO `face_recluster_pending` (`personId`) SELECT DISTINCT `personId` " +
                "FROM `media_face_cross_ref` WHERE `personId` IS NOT NULL AND `faceId` IN ($doomed)",
        )
        db.execSQL("DELETE FROM `face_rejections` WHERE `faceId` IN ($doomed)")
        db.execSQL("DELETE FROM `media_face_cross_ref` WHERE `faceId` IN ($doomed)")
        db.execSQL("DELETE FROM `face_embeddings` WHERE `faceId` IN ($doomed)")
        db.execSQL("UPDATE `local_media` SET `faceModelId` = NULL WHERE LOWER(`mimeType`) = 'image/gif'")
        // Backup person lists never include videos any more.
        db.execSQL(
            "DELETE FROM `restored_people` WHERE `objectId` IN " +
                "(SELECT `objectId` FROM `backup_objects` WHERE `kind` != 'PHOTO')",
        )
    }
}
