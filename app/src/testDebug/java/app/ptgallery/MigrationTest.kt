package app.ptgallery

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.backup.metadata
import app.ptgallery.backup.toJson
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.crypto.CatalogAlbum
import app.ptgallery.crypto.MediaMetadata
import app.ptgallery.data.db.Migrations
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RestoreStatus
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Upgrades databases built from the exported schemas of released versions. Room itself
 * verifies that the migrated schema matches version 3 exactly when it opens the database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MigrationTest {
    @get:Rule val timeout: Timeout = Timeout(120, TimeUnit.SECONDS)

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** A database exactly as [version] created it, from its exported schema. */
    private fun released(version: Int, name: String, fill: (SupportSQLiteDatabase) -> Unit) {
        val schema = JSONObject(File("schemas/app.ptgallery.data.db.PtgDatabase/$version.json").readText())
            .getJSONObject("database")
        val callback = object : SupportSQLiteOpenHelper.Callback(version) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                val entities = schema.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val entity = entities.getJSONObject(i)
                    val table = entity.getString("tableName")
                    db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                    val indices = entity.optJSONArray("indices") ?: continue
                    for (j in 0 until indices.length()) {
                        db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(callback).build(),
        )
        fill(helper.writableDatabase)
        helper.close()
    }

    private fun upgraded(name: String): PtgDatabase =
        Room.databaseBuilder(context, PtgDatabase::class.java, name)
            .addMigrations(*Migrations.ALL)
            .allowMainThreadQueries()
            .build()
            .also { it.openHelper.writableDatabase }

    private fun SupportSQLiteDatabase.insert(table: String, values: Map<String, Any?>) {
        val columns = values.keys.joinToString { "`$it`" }
        val marks = values.keys.joinToString { "?" }
        execSQL("INSERT INTO `$table` ($columns) VALUES ($marks)", values.values.toTypedArray())
    }

    private fun SupportSQLiteDatabase.media(
        key: String,
        kind: String = "PHOTO",
        mime: String = "image/jpeg",
        availability: String = "AVAILABLE",
        status: String = "BACKED_UP",
        objectId: String? = null,
        bucket: String = "Camera",
    ) = insert(
        "local_media",
        mapOf(
            "mediaKey" to key, "uri" to "content://media/external/images/media/$key", "mediaStoreId" to 1,
            "volumeName" to "external", "origin" to "MEDIA_STORE", "kind" to kind, "displayName" to "$key.jpg",
            "mimeType" to mime, "sizeBytes" to 100, "takenAtMs" to 1, "dateAddedSec" to 1, "dateModifiedSec" to 1,
            "generation" to 1, "width" to 1, "height" to 1, "durationMs" to 0, "bucketId" to "external:$bucket",
            "bucketName" to bucket, "relativePath" to "DCIM/$bucket/", "systemFavorite" to 0, "appFavorite" to 1,
            "excluded" to 0, "availability" to availability, "contentSha256" to null, "fingerprintStamp" to null,
            "status" to status, "backupObjectId" to objectId, "faceModelId" to "m", "seenInScan" to 0,
        ),
    )

    private fun SupportSQLiteDatabase.backup(
        id: String,
        mediaKey: String?,
        state: String,
        kind: String = "PHOTO",
        albumName: String = "Camera",
        completedAt: Long? = 5,
    ) = insert(
        "backup_objects",
        mapOf(
            "objectId" to id, "vaultId" to "v", "mediaKey" to mediaKey, "version" to 1, "previousObjectId" to null,
            "kind" to kind, "plaintextSize" to 100, "plaintextSha256" to "sha-$id", "chunkSize" to 4096,
            "partPlaintextSize" to 4096, "partCount" to 1, "segmentSha256" to "", "chatId" to 7,
            "metadataJson" to MediaMetadata(
                "$id.jpg", "image/jpeg", relativePath = if (albumName.isEmpty()) "" else "DCIM/$albumName/",
                albumName = albumName,
            ).toJson(),
            "state" to state, "createdAtMs" to 3, "completedAtMs" to completedAt,
        ),
    )

    private fun SupportSQLiteDatabase.face(id: Long, mediaKey: String, frameTime: Long, person: Long?) {
        insert(
            "face_embeddings",
            mapOf(
                "faceId" to id, "mediaKey" to mediaKey, "frameTimeMs" to frameTime, "left" to 0f, "top" to 0f,
                "right" to 1f, "bottom" to 1f, "quality" to 1f, "embedding" to ByteArray(8), "modelId" to "m",
            ),
        )
        insert(
            "media_face_cross_ref",
            mapOf("faceId" to id, "mediaKey" to mediaKey, "personId" to person, "userAssigned" to 0),
        )
    }

    private val a = "a".repeat(32)
    private val b = "b".repeat(32)
    private val c = "c".repeat(32)
    private val d = "d".repeat(32)

    @Test fun `upgrading a 1_0_0 database keeps every backup and separates device and telegram state`() = runBlocking {
        released(2, "migrate-2.db") { db ->
            db.media("kept", objectId = a)
            db.media("removed", availability = "REMOVED", objectId = b)
            db.media("hidden", availability = "INACCESSIBLE", objectId = null, status = "DISCOVERED")
            db.media("clip", kind = "VIDEO", mime = "video/mp4", objectId = c, bucket = "Holiday")
            db.media("anim", mime = "image/gif", status = "DISCOVERED")
            db.backup(a, "kept", "COMPLETE")
            db.backup(b, "removed", "REMOTE_MISSING", completedAt = null)
            db.backup(c, "clip", "COMPLETE", kind = "VIDEO", albumName = "Holiday")
            db.backup(d, null, "DELETE_PENDING")
            db.insert(
                "remote_files",
                mapOf(
                    "objectId" to a, "partIndex" to 0, "chatId" to 7, "messageId" to 11, "remoteFileId" to "r",
                    "uniqueId" to "u", "fileName" to "f.ptg", "ciphertextSize" to 200, "ciphertextSha256" to "h",
                    "state" to "CONFIRMED", "uploadedAtMs" to 4,
                ),
            )
            db.insert(
                "restore_jobs",
                mapOf(
                    "objectId" to a, "status" to "READY", "bytesDone" to 1, "bytesTotal" to 1, "errorCode" to null,
                    "previewPath" to "/x", "exportedUri" to null, "createdAtMs" to 1, "updatedAtMs" to 1,
                ),
            )
            db.insert("person_clusters", mapOf("personId" to 1, "name" to "Ana", "hidden" to 0, "createdAtMs" to 1))
            db.insert("person_clusters", mapOf("personId" to 2, "name" to null, "hidden" to 0, "createdAtMs" to 1))
            db.face(10, "kept", -1, 1)
            db.face(11, "clip", 0, 1)
            db.face(12, "clip", 2_000, 2)
            db.face(13, "anim", -1, 2)
            db.insert("face_rejections", mapOf("faceId" to 11, "personId" to 2))
            db.insert("face_rejections", mapOf("faceId" to 10, "personId" to 2))
            db.insert("restored_people", mapOf("name" to "Ana", "objectId" to a))
            db.insert("restored_people", mapOf("name" to "Ana", "objectId" to c))
            db.insert("tombstones", mapOf("objectId" to "old", "deletedAtMs" to 1))
        }

        val database = upgraded("migrate-2.db")

        // No backup record or remote reference is lost.
        val objects = database.backup().allObjects().associateBy { it.objectId }
        assertEquals(setOf(a, b, c, d), objects.keys)
        assertEquals(RemoteAvailability.AVAILABLE, objects.getValue(a).remoteAvailability)
        assertEquals(ObjectState.COMPLETE, objects.getValue(b).state)
        assertEquals(RemoteAvailability.MISSING, objects.getValue(b).remoteAvailability)
        assertEquals(3L, objects.getValue(b).completedAtMs)
        assertEquals(RemoteAvailability.UNKNOWN, objects.getValue(d).remoteAvailability)
        assertEquals("$a.jpg", objects.getValue(a).metadata().displayName)
        assertEquals(PartState.CONFIRMED, database.backup().parts(a).single().state)
        assertEquals(11L, database.backup().parts(a).single().messageId)
        assertEquals(listOf("old"), database.tombstones().all().map { it.objectId })
        // Device availability uses the new, clearer states.
        val media = database.localMedia().snapshot().associateBy { it.mediaKey }
        assertEquals(LocalAvailability.AVAILABLE, media.getValue("kept").availability)
        assertEquals(LocalAvailability.DELETED, media.getValue("removed").availability)
        assertEquals(LocalAvailability.PERMISSION_LOST, media.getValue("hidden").availability)
        assertTrue(media.getValue("kept").appFavorite)
        assertEquals(RestoreStatus.READY, database.restore().get(a)!!.status)
        assertNull(database.restore().get(a)!!.exportPolicy)
        // Albums are rebuilt from each backup's own metadata, with the ids a sync derives.
        val camera = CatalogAlbum.legacyId("DCIM/Camera/", "Camera")
        val holiday = CatalogAlbum.legacyId("DCIM/Holiday/", "Holiday")
        val albums = database.backupAlbums().all().associateBy { it.backupAlbumId }
        assertEquals(setOf(camera, holiday), albums.keys)
        assertEquals("external:Camera", albums.getValue(camera).originalLocalBucketId)
        assertEquals(setOf(a, b), database.backupAlbums().memberIds(camera).toSet())
        assertEquals(listOf(c), database.backupAlbums().memberIds(holiday))
        // Only the face from a still photo survives; its group and its other rejection stay.
        assertEquals(listOf(10L), database.faces().refs().map { it.faceId })
        assertEquals(listOf(10L), database.faces().embeddings("m").map { it.faceId })
        assertEquals(listOf(10L), database.faces().rejections().map { it.faceId })
        assertEquals(setOf(1L, 2L), database.faces().reclusterPending().toSet())
        assertEquals("Ana", database.faces().person(1)!!.name)
        assertNull("GIFs are analysed again, to leave animations out", media.getValue("anim").faceModelId)
        assertEquals("m", media.getValue("kept").faceModelId)
        assertEquals(listOf(a), database.restoredPeople().all().map { it.objectId })
        // New tables are usable and foreign keys are consistent.
        assertEquals(0, database.openHelper.writableDatabase.query("PRAGMA foreign_key_check").use { it.count })
        assertNull(database.previews().get(a))
        database.close()
    }

    @Test fun `upgrading from the first released schema works too`() = runBlocking {
        released(1, "migrate-1.db") { db ->
            db.media("kept", objectId = a)
            db.backup(a, "kept", "COMPLETE", albumName = "")
        }

        val database = upgraded("migrate-1.db")

        assertNotNull(database.backup().getObject(a))
        assertEquals(RemoteAvailability.AVAILABLE, database.backup().getObject(a)!!.remoteAvailability)
        assertTrue("no album is invented for a backup that never had one", database.backupAlbums().all().isEmpty())
        database.close()
    }

    @Test fun `deleting a backup removes only its own album links and parts`() = runBlocking {
        released(2, "migrate-fk.db") { db ->
            db.media("one", objectId = a)
            db.backup(a, "one", "COMPLETE")
            db.backup(b, null, "COMPLETE")
        }
        val database = upgraded("migrate-fk.db")
        val camera = CatalogAlbum.legacyId("DCIM/Camera/", "Camera")

        database.backup().deleteObject(a)

        assertEquals(listOf(b), database.backupAlbums().memberIds(camera))
        assertNotNull("the album itself stays", database.backupAlbums().get(camera))
        assertNotNull("local media is never removed with a backup", database.localMedia().get("one"))
        database.close()
    }
}
