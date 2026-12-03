package app.ptgallery

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.faces.Embeddings
import app.ptgallery.common.faces.FaceLandmarks
import app.ptgallery.common.faces.FaceQualityPolicy
import app.ptgallery.common.faces.Point
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.WaitReason
import app.ptgallery.data.db.FaceEmbeddingEntity
import app.ptgallery.data.db.FaceRejectionEntity
import app.ptgallery.data.db.MediaFaceCrossRef
import app.ptgallery.data.db.PersonClusterEntity
import app.ptgallery.faces.DetectedFace
import app.ptgallery.faces.FaceDetectorEngine
import app.ptgallery.faces.FaceEmbedder
import app.ptgallery.faces.FaceIndexer
import app.ptgallery.faces.FaceModelSpec
import app.ptgallery.faces.FrameDecoder
import app.ptgallery.faces.PeopleRepository
import app.ptgallery.faces.PersonSummary
import app.ptgallery.faces.toBlob
import app.ptgallery.faces.toEmbedding
import app.ptgallery.testing.Harness
import app.ptgallery.testing.content
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Indexing, grouping and corrections with deterministic detector and embedder fakes.
 * The real ML Kit detector and model are exercised by an instrumented test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FacePipelineTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(120, TimeUnit.SECONDS)

    private lateinit var app: Harness

    /** Each media URI lists which synthetic identities appear in it. */
    private val appearances = HashMap<String, List<Int>>()
    private var currentUri = ""

    /** Every URI that reached the decoder. */
    private val decoded = ArrayList<String>()

    private val frames = object : FrameDecoder {
        override fun photo(uri: String): Bitmap {
            currentUri = uri
            decoded += uri
            return picture()
        }
    }

    /** The whole detector is unusable, as ML Kit is after being closed. */
    private var detectorBroken = false

    /** One photo the detector chokes on. */
    private var troublesome: String? = null

    private val detector = object : FaceDetectorEngine {
        override suspend fun detect(upright: Bitmap): List<DetectedFace> {
            if (detectorBroken) throw AppException(AppError.Unexpected("FaceDetector"))
            // The indexer probes a broken engine with a small blank picture.
            if (upright.width != 800) return emptyList()
            if (currentUri == troublesome) throw AppException(AppError.Unexpected("FaceDetector"))
            return appearances[currentUri].orEmpty().map { identity ->
                identities += identity
                val x = 100f + identity * 200
                DetectedFace(
                    Rect(x.toInt() - 60, 40, x.toInt() + 60, 200),
                    FaceLandmarks(Point(x - 25, 90f), Point(x + 25, 90f), Point(x, 120f), Point(x - 20, 150f), Point(x + 20, 150f)),
                    0f, 0f, hasNose = true, hasMouth = true,
                )
            }
        }

        override fun close() = Unit
    }

    private val identities = ArrayDeque<Int>()

    private val embedder = object : FaceEmbedder {
        override val model = FaceModelSpec("fake-model", "none", "", 112, 8)
        override fun embed(alignedFaces: List<Bitmap>): List<FloatArray> = alignedFaces.map {
            val identity = identities.removeFirstOrNull() ?: 7
            Embeddings.l2Normalize(FloatArray(8) { i -> if (i == identity) 1f else 0.02f * identity })
        }

        override fun close() = Unit
    }

    /** A checkerboard, so the sharpness check passes. */
    private fun picture(): Bitmap = Bitmap.createBitmap(800, 300, Bitmap.Config.ARGB_8888).also { bitmap ->
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply { color = Color.BLACK }
        for (x in 0 until 800 step 8) {
            for (y in 0 until 300 step 8) {
                if ((x + y) / 8 % 2 == 0) canvas.drawRect(x.toFloat(), y.toFloat(), x + 8f, y + 8f, paint)
            }
        }
    }

    private lateinit var indexer: FaceIndexer
    private lateinit var people: PeopleRepository
    private val keys = ArrayList<String>()

    @Before fun setUp() = runBlocking {
        app = Harness(ApplicationProvider.getApplicationContext(), folder.root)
        app.settings.update { it.copy(faceGroupingEnabled = true, faceDisclosureAccepted = true) }
        // Photos: identities 0 and 1 appear three times each; identity 2 only once.
        listOf(listOf(0), listOf(0, 1), listOf(1), listOf(0), listOf(1), listOf(2)).forEachIndexed { i, who ->
            val key = app.media.add("p$i.jpg", content(100 + i, i))
            appearances[app.media.uri(key)] = who
            keys += key
        }
        app.scanner.scan()
        indexer = FaceIndexer(
            app.database, frames, detector, embedder, app.conditions, app.settings, Dispatchers.Unconfined,
            { 1L }, FaceQualityPolicy(),
        )
        people = PeopleRepository(app.database, app.settings) { 1L }
    }

    @After fun tearDown() = app.close()

    private suspend fun groups(): List<PersonSummary> = people.observePeople().first()

    @Test fun `photos are grouped by identity and singletons stay ungrouped`() = runBlocking {
        val result = indexer.indexPending()
        assertEquals(6, result.processed)
        assertEquals(7, result.facesFound)
        val found = groups()
        assertEquals(2, found.size)
        assertTrue(found.all { it.mediaKeys.size == 3 })
        // Already analysed media is not analysed again.
        assertEquals(0, indexer.indexPending().processed)
    }

    @Test fun `merge split rename and removal persist and survive regrouping`() = runBlocking {
        indexer.indexPending()
        val (a, b) = groups()
        people.rename(a.personId, "  Ana  ")
        people.merge(a.personId, listOf(b.personId))
        var merged = groups().single()
        assertEquals("Ana", merged.name)
        assertEquals(6, merged.faces.size)

        val toSplit = merged.faces.take(2).map { it.face.faceId }.toSet()
        val newId = people.split(merged.personId, toSplit)
        assertEquals(2, groups().first { it.personId == newId }.faces.size)

        merged = groups().first { it.personId == a.personId }
        val removed = merged.faces.first().face
        people.removeMediaFromPerson(a.personId, removed.mediaKey)
        indexer.regroup()
        val after = groups().first { it.personId == a.personId }
        assertTrue("a removed face is not re-added", after.faces.none { it.face.faceId == removed.faceId })
        assertEquals("Ana", after.name)
        assertEquals(2, groups().first { it.personId == newId }.faces.size)
    }

    @Test fun `an invalid split changes nothing`() = runBlocking {
        indexer.indexPending()
        val group = groups().first()
        val everything = group.faces.map { it.face.faceId }.toSet()
        assertTrue(runCatching { people.split(group.personId, everything) }.isFailure)
        assertEquals(2, app.database.faces().people().size)
    }

    @Test fun `hide delete and erase remove only face data`() = runBlocking {
        indexer.indexPending()
        val (a, b) = groups()
        people.setHidden(a.personId, true)
        assertTrue(groups().first { it.personId == a.personId }.hidden)
        people.delete(b.personId)
        assertEquals(1, groups().size)
        assertEquals(6, app.database.localMedia().snapshot().size)
        people.deleteAllFaceData()
        assertEquals(0, groups().size)
        assertEquals(0, app.database.faces().embeddings("fake-model").size)
        assertEquals(6, indexer.indexPending().processed)
    }

    @Test fun `disabled grouping and heat stop analysis`() = runBlocking {
        app.conditions.value = app.conditions.value.copy(thermallyThrottled = true)
        assertEquals(0, indexer.indexPending().processed)
        app.conditions.value = app.conditions.value.copy(thermallyThrottled = false)
        app.settings.update { it.copy(faceGroupingEnabled = false) }
        assertEquals(0, indexer.indexPending().processed)
        assertEquals(0, app.database.faces().embeddings("fake-model").size)
    }

    @Test fun `every still image format is analysed and no video ever is`() = runBlocking {
        val stills = listOf("image/jpeg", "image/png", "image/webp", "image/heic", "image/heif")
            .mapIndexed { i, type -> app.media.add("still$i", content(300 + i, 60 + i), mimeType = type) }
        val videos = listOf(
            "video/mp4", "video/x-matroska", "video/avi", "video/x-msvideo", "video/quicktime", "video/webm", "video/3gpp",
        ).mapIndexed { i, type ->
            app.media.add("video$i", content(400 + i, 80 + i), MediaKind.VIDEO, bucket = "Screen recordings", mimeType = type)
        }
        (stills + videos).forEach { appearances[app.media.uri(it)] = listOf(0) }
        app.scanner.scan()

        indexer.indexPending()

        stills.forEach { assertTrue("$it was not analysed", app.media.uri(it) in decoded) }
        videos.forEach { assertFalse("$it reached the decoder", app.media.uri(it) in decoded) }
        val faces = app.database.faces().refs().map { it.mediaKey }.toSet()
        assertTrue(faces.containsAll(stills))
        assertTrue(faces.none { it in videos })
    }

    @Test fun `a video address is never decoded even if it is listed as a photo`() = runBlocking {
        val odd = app.media.add("odd.jpg", content(500, 90))
        val entry = app.media.entries.getValue(odd)
        entry.media = entry.media.copy(uri = "content://media/external/video/media/4242")
        appearances[app.media.uri(odd)] = listOf(0)
        app.scanner.scan()

        indexer.indexPending()

        assertFalse(app.media.uri(odd) in decoded)
        assertTrue(app.database.faces().refs().none { it.mediaKey == odd })
    }

    @Test fun `faces taken from videos by older versions are removed and photo groups stay`() = runBlocking {
        indexer.indexPending()
        val (a, b) = groups()
        people.rename(a.personId, "Ana")
        val video = app.media.add("clip.mp4", content(900, 50), MediaKind.VIDEO)
        app.scanner.scan()
        val faces = app.database.faces()
        suspend fun videoFace(personId: Long, time: Long): Long {
            val id = faces.insertEmbedding(
                FaceEmbeddingEntity(
                    mediaKey = video, frameTimeMs = time, left = 0f, top = 0f, right = 1f, bottom = 1f, quality = 1f,
                    embedding = FloatArray(8) { 0.35f }.toBlob(), modelId = "fake-model",
                ),
            )
            faces.upsertRef(MediaFaceCrossRef(id, video, personId))
            return id
        }
        val inA = videoFace(a.personId, 0)
        videoFace(b.personId, 1_000)
        val videoOnly = faces.insertPerson(PersonClusterEntity(createdAtMs = 1))
        videoFace(videoOnly, 2_000)
        videoFace(videoOnly, 3_000)
        faces.insertRejections(listOf(FaceRejectionEntity(inA, b.personId)))

        assertEquals(4, indexer.removeNonStillFaces())

        assertTrue(faces.refs().none { it.mediaKey == video })
        assertTrue(faces.embeddings("fake-model").none { it.mediaKey == video })
        assertTrue(faces.rejections().isEmpty())
        val after = groups()
        assertEquals("the video-only group is gone and the photo groups remain", 2, after.size)
        assertTrue(after.all { it.mediaKeys.size == 3 && video !in it.mediaKeys })
        assertEquals("Ana", after.first { it.personId == a.personId }.name)
        assertTrue(faces.reclusterPending().isEmpty())
        assertEquals("running it again changes nothing", 0, indexer.removeNonStillFaces())
        assertEquals(after.map { it.mediaKeys }.toSet(), groups().map { it.mediaKeys }.toSet())
    }

    @Test fun `a broken detector leaves photos to be analysed later`() = runBlocking {
        detectorBroken = true
        val failed = indexer.indexPending()
        assertTrue(failed.engineFailed)
        assertEquals(0, failed.processed)
        assertTrue(indexer.status.value.engineFailed)
        assertEquals(6, app.database.localMedia().needingFaceIndex("fake-model", FaceIndexer.STILL_TYPES, 100).size)

        detectorBroken = false
        val result = indexer.indexPending()
        assertFalse(result.engineFailed)
        assertEquals(6, result.processed)
        assertEquals(2, groups().size)
    }

    @Test fun `one troublesome photo does not stall the others`() = runBlocking {
        troublesome = app.media.uri(keys.last())
        val result = indexer.indexPending()
        assertFalse(result.engineFailed)
        assertEquals(6, result.processed)
        assertEquals(2, groups().size)
        assertEquals(0, indexer.indexPending().processed)
    }

    @Test fun `photos wrongly marked as analysed by older versions are analysed again once`() = runBlocking {
        // Two photos were analysed properly; the rest were marked without being looked at.
        val unseen = keys.drop(2)
        val hidden = unseen.associate { app.media.uri(it) to appearances.remove(app.media.uri(it)).orEmpty() }
        indexer.indexPending()
        app.settings.update { it.copy(faceIndexRevision = 0) }
        appearances.putAll(hidden)
        assertTrue(app.database.localMedia().needingFaceIndex("fake-model", FaceIndexer.STILL_TYPES, 100).isEmpty())
        val kept = app.database.faces().refs().map { it.faceId }

        val result = indexer.indexPending()

        assertEquals(unseen.size, result.processed)
        assertEquals(2, groups().size)
        assertTrue("faces found before stay", app.database.faces().refs().map { it.faceId }.containsAll(kept))
        assertEquals(FaceIndexer.INDEX_REVISION, app.settings.current().faceIndexRevision)
        assertEquals(0, indexer.indexPending().processed)
    }

    @Test fun `waiting for a charger is reported and the user can start anyway`() = runBlocking {
        app.settings.update { it.copy(faceIndexChargingOnly = true) }
        app.conditions.value = app.conditions.value.copy(charging = false, batteryPercent = 80)
        assertEquals(WaitReason.NOT_CHARGING, indexer.indexPending().stoppedBy)
        assertEquals(WaitReason.NOT_CHARGING, indexer.status.value.pausedBy)
        assertEquals(6, indexer.indexPending(userStarted = true).processed)
        assertEquals(null, indexer.status.value.pausedBy)
    }

    @Test fun `a face moved to another person stays there through regrouping`() = runBlocking {
        indexer.indexPending()
        val (a, b) = groups()
        val face = a.faces.first().face.faceId
        // Taken out by mistake, then put back where it was.
        val wrong = people.split(a.personId, setOf(face))
        people.move(wrong, a.personId, setOf(face))
        assertTrue(groups().none { it.personId == wrong })
        assertTrue(app.database.faces().rejections().none { it.faceId == face && it.personId == a.personId })

        people.move(a.personId, b.personId, setOf(face))
        indexer.regroup()

        assertTrue(groups().first { it.personId == b.personId }.faces.any { it.face.faceId == face })
        assertTrue(groups().none { group -> group.personId != b.personId && group.faces.any { it.face.faceId == face } })
    }

    @Test fun `merging keeps what a face was said not to be`() = runBlocking {
        indexer.indexPending()
        val (a, b) = groups()
        val face = a.faces.first().face.faceId
        // Taken out of one group, which then becomes part of the other.
        people.removeFaces(a.personId, setOf(face))
        people.merge(b.personId, listOf(a.personId))
        assertTrue(app.database.faces().rejections().any { it.faceId == face && it.personId == b.personId })

        // Split off by mistake and merged straight back: that "not them" is withdrawn.
        val member = groups().first { it.personId == b.personId }.faces.first().face.faceId
        val wrong = people.split(b.personId, setOf(member))
        people.merge(b.personId, listOf(wrong))
        assertTrue(app.database.faces().rejections().none { it.faceId == member && it.personId == b.personId })
    }

    @Test fun `several groups are deleted at once`() = runBlocking {
        indexer.indexPending()

        people.delete(groups().map { it.personId })

        assertTrue(groups().isEmpty())
        assertEquals(6, app.database.localMedia().snapshot().size)
    }

    private fun indexerWhenOpen(open: () -> Boolean) = FaceIndexer(
        app.database, frames, detector, embedder, app.conditions, app.settings, Dispatchers.Unconfined, { 1L },
        FaceQualityPolicy(), appOpen = open,
    )

    @Test fun `grouping carries on with the app closed unless that is turned off`() = runBlocking {
        var open = false
        val gated = indexerWhenOpen { open }
        app.settings.update { it.copy(faceGroupingWhileClosed = false) }

        val closed = gated.indexPending(userStarted = true)

        assertEquals(WaitReason.APP_CLOSED, closed.stoppedBy)
        assertEquals(0, closed.processed)
        assertEquals(null, gated.status.value.pausedBy)
        assertEquals(6, gated.pendingCount())
        // Closing the app part way stops it, and opening it carries on.
        open = true
        val part = gated.indexPending { done -> if (done == 2) open = false }
        assertEquals(2, part.processed)
        assertEquals(WaitReason.APP_CLOSED, part.stoppedBy)
        open = true
        assertEquals(4, gated.indexPending().processed)
        assertEquals(0, gated.pendingCount())

        open = false
        app.settings.update { it.copy(faceGroupingWhileClosed = true) }
        app.database.localMedia().clearFaceModels()
        assertEquals(6, gated.indexPending().processed)
    }

    @Test fun `embeddings round trip through storage bytes`() {
        val vector = FloatArray(192) { it / 192f - 0.5f }
        assertArrayEquals(vector, vector.toBlob().toEmbedding(), 0f)
    }
}
