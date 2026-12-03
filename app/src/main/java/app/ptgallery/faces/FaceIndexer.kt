package app.ptgallery.faces

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import androidx.room.withTransaction
import app.ptgallery.common.backup.ConditionEvaluator
import app.ptgallery.common.backup.ConditionSettings
import app.ptgallery.common.error.AppException
import app.ptgallery.common.faces.ClusterFace
import app.ptgallery.common.faces.FaceAlignment
import app.ptgallery.common.faces.FaceClusterer
import app.ptgallery.common.faces.FaceQualityInput
import app.ptgallery.common.faces.FaceQualityPolicy
import app.ptgallery.common.faces.FaceSourcePolicy
import app.ptgallery.common.faces.Sharpness
import app.ptgallery.common.model.WaitReason
import app.ptgallery.core.SafeLog
import app.ptgallery.data.db.FaceEmbeddingEntity
import app.ptgallery.data.db.FaceReclusterEntity
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.MediaFaceCrossRef
import app.ptgallery.data.db.PersonClusterEntity
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.network.DeviceConditionsProvider
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.SettingsStore
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

fun FloatArray.toBlob(): ByteArray =
    ByteBuffer.allocate(size * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asFloatBuffer().put(this) }.array()

fun ByteArray.toEmbedding(): FloatArray {
    val buffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    return FloatArray(buffer.remaining()).also(buffer::get)
}

data class IndexResult(
    val processed: Int,
    val facesFound: Int,
    val stoppedBy: WaitReason? = null,
    /** The detector or the model itself failed; nothing more was marked as analysed. */
    val engineFailed: Boolean = false,
)

/** What analysis is doing, for the People screen. */
data class FaceIndexStatus(
    val running: Boolean = false,
    val pausedBy: WaitReason? = null,
    val engineFailed: Boolean = false,
)

private class FaceEngineException(cause: Throwable) : Exception(cause)

/**
 * Detects, filters, embeds and clusters faces in still photos. Videos, video frames, video
 * thumbnails and animations are never analysed. Everything happens on this device.
 */
class FaceIndexer(
    private val database: PtgDatabase,
    private val frames: FrameDecoder,
    private val detector: FaceDetectorEngine,
    private val embedder: FaceEmbedder,
    private val conditions: DeviceConditionsProvider,
    private val settings: SettingsStore,
    private val compute: CoroutineDispatcher,
    private val clock: () -> Long,
    private val quality: FaceQualityPolicy = FaceQualityPolicy(),
    private val clusterer: FaceClusterer = FaceClusterer(),
    private val appOpen: () -> Boolean = { true },
) {
    private val mutex = Mutex()
    val modelId: String get() = embedder.model.id

    private val mutableStatus = MutableStateFlow(FaceIndexStatus())
    val status: StateFlow<FaceIndexStatus> = mutableStatus.asStateFlow()

    private class Candidate(
        val box: FloatArray,
        val score: Float,
        val embedding: FloatArray,
    )

    /**
     * Analyses every photo that hasn't been analysed yet.
     *
     * @param userStarted the user asked for it now, so it doesn't wait for a charger.
     */
    suspend fun indexPending(userStarted: Boolean = false, onProgress: suspend (Int) -> Unit = {}): IndexResult =
        mutex.withLock {
            withContext(compute) {
                repairLocked()
                removeNonStillFacesLocked()
                var processed = 0
                var found = 0
                var ungrouped = false
                var outcome = FaceIndexStatus()
                mutableStatus.value = FaceIndexStatus(running = true)
                try {
                    while (true) {
                        val batch = database.localMedia().needingFaceIndex(modelId, STILL_TYPES, BATCH)
                        if (batch.isEmpty()) break
                        for (item in batch) {
                            currentCoroutineContext().ensureActive()
                            val current = settings.current()
                            if (!current.faceGroupingEnabled) return@withContext IndexResult(processed, found)
                            val waiting = blockingReason(current, userStarted)
                            if (waiting != null) {
                                // Nobody sees a closed app's status, and opening it starts again.
                                if (waiting != WaitReason.APP_CLOSED) outcome = FaceIndexStatus(pausedBy = waiting)
                                return@withContext IndexResult(processed, found, waiting)
                            }
                            try {
                                found += indexOne(item)
                            } catch (e: FaceEngineException) {
                                if (!engineResponds()) {
                                    SafeLog.warn("Face analysis could not run", e.cause)
                                    outcome = FaceIndexStatus(engineFailed = true)
                                    return@withContext IndexResult(processed, found, engineFailed = true)
                                }
                                // The engines work, so this photo is the problem. It mustn't stall the queue.
                                store(item, emptyList())
                            }
                            ungrouped = true
                            processed++
                            onProgress(processed)
                        }
                        clusterLocked()
                        ungrouped = false
                    }
                } finally {
                    // Faces already found are grouped even when the run is paused or cancelled.
                    if (ungrouped) withContext(NonCancellable) { clusterLocked() }
                    detector.close()
                    embedder.close()
                    mutableStatus.value = outcome
                }
                IndexResult(processed, found)
            }
        }

    /**
     * Heat, battery saver and low battery pause analysis however it was started, and so does
     * closing the app when the user wants grouping only while it's open.
     */
    private fun blockingReason(current: AppSettings, userStarted: Boolean): WaitReason? {
        if (!current.faceGroupingWhileClosed && !appOpen()) return WaitReason.APP_CLOSED
        return ConditionEvaluator.blockingReason(
            conditions.current(),
            ConditionSettings(
                onlyWhileCharging = current.faceIndexChargingOnly && !userStarted,
                minimumBatteryPercent = if (userStarted) USER_BATTERY_PERCENT else AUTOMATIC_BATTERY_PERCENT,
            ),
        )
    }

    /** How many photos still have to be looked at. */
    suspend fun pendingCount(): Int {
        val media = database.localMedia()
        val all = media.observeFaceEligibleCount(STILL_TYPES).first()
        return (all - media.observeFaceIndexedCount(modelId, STILL_TYPES).first()).coerceAtLeast(0)
    }

    /**
     * Versions up to 1.2.0 closed the detector after the first run and then marked every later
     * photo as analysed without looking at it. Photos with no faces are analysed once more;
     * existing groups, names and corrections stay. Runs once.
     */
    suspend fun repair() = mutex.withLock { withContext(compute) { repairLocked() } }

    private suspend fun repairLocked() {
        if (settings.current().faceIndexRevision >= INDEX_REVISION) return
        database.localMedia().clearFaceModelsWithoutFaces()
        settings.update { it.copy(faceIndexRevision = INDEX_REVISION) }
    }

    /** @return the number of faces stored for [item]. */
    private suspend fun indexOne(item: LocalMediaEntity): Int {
        // Checked again here, so a video can't be decoded even if one were ever selected.
        val still = FaceSourcePolicy.isEligible(item.kind, item.mimeType) && !FaceSourcePolicy.isVideoUri(item.uri)
        // An undecodable photo is marked as analysed so that it cannot stall the queue.
        val bitmap = if (still) decode(item.uri) else null
        val candidates = try {
            bitmap?.let { analyse(it) }.orEmpty()
        } finally {
            bitmap?.recycle()
        }
        store(item, candidates)
        return candidates.size
    }

    private fun decode(uri: String): Bitmap? = try {
        frames.photo(uri)
    } catch (e: AppException) {
        SafeLog.warn("A photo could not be opened for face analysis", e)
        null
    }

    private suspend fun store(item: LocalMediaEntity, candidates: List<Candidate>) {
        database.withTransaction {
            // The user may have disabled grouping or erased face data while this ran.
            if (!settings.current().faceGroupingEnabled) return@withTransaction
            database.faces().deleteForMedia(listOf(item.mediaKey))
            for (candidate in candidates) {
                val faceId = database.faces().insertEmbedding(
                    FaceEmbeddingEntity(
                        mediaKey = item.mediaKey, frameTimeMs = STILL_FRAME, left = candidate.box[0],
                        top = candidate.box[1], right = candidate.box[2], bottom = candidate.box[3],
                        quality = candidate.score, embedding = candidate.embedding.toBlob(), modelId = modelId,
                    ),
                )
                database.faces().upsertRef(MediaFaceCrossRef(faceId, item.mediaKey, null))
            }
            database.localMedia().setFaceModel(item.mediaKey, modelId)
        }
    }

    /** A failure in here is the engine's, not yet known to be the photo's. */
    private inline fun <T> engine(block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw FaceEngineException(e)
    } catch (e: LinkageError) {
        throw FaceEngineException(e)
    }

    /** Runs both engines on a blank picture, to tell a broken engine from a troublesome photo. */
    private suspend fun engineResponds(): Boolean {
        val side = embedder.model.inputSize
        val blank = createBitmap(side, side)
        return try {
            engine {
                detector.detect(blank)
                embedder.embed(listOf(blank))
            }
            true
        } catch (_: FaceEngineException) {
            false
        } finally {
            blank.recycle()
        }
    }

    private suspend fun analyse(bitmap: Bitmap): List<Candidate> {
        val crops = ArrayList<Bitmap>()
        val accepted = ArrayList<Pair<FloatArray, Float>>()
        for (face in engine { detector.detect(bitmap) }) {
            val landmarks = face.landmarks ?: continue
            val crop = FaceCrops.align(bitmap, landmarks)
            val size = FaceAlignment.CROP_SIZE
            val input = FaceQualityInput(
                boxMinSidePx = minOf(face.bounds.width(), face.bounds.height()),
                yawDegrees = face.yawDegrees,
                pitchDegrees = face.pitchDegrees,
                hasBothEyes = true,
                hasNose = face.hasNose,
                hasMouth = face.hasMouth,
                sharpness = Sharpness.laplacianVariance(FaceCrops.luminance(crop), size, size),
            )
            if (quality.reject(input) != null) {
                crop.recycle()
                continue
            }
            val box = floatArrayOf(
                (face.bounds.left.toFloat() / bitmap.width).coerceIn(0f, 1f),
                (face.bounds.top.toFloat() / bitmap.height).coerceIn(0f, 1f),
                (face.bounds.right.toFloat() / bitmap.width).coerceIn(0f, 1f),
                (face.bounds.bottom.toFloat() / bitmap.height).coerceIn(0f, 1f),
            )
            crops += crop
            accepted += box to quality.score(input)
        }
        val embeddings = engine { embedder.embed(crops) }
        crops.forEach(Bitmap::recycle)
        return embeddings.mapIndexed { i, vector -> Candidate(accepted[i].first, accepted[i].second, vector) }
    }

    /**
     * Removes face data that didn't come from a still photo (older versions analysed video
     * frames) and recalculates the groups that lost faces. Safe to run any number of times.
     *
     * @return the number of faces removed.
     */
    suspend fun removeNonStillFaces(): Int = mutex.withLock { withContext(compute) { removeNonStillFacesLocked() } }

    private suspend fun removeNonStillFacesLocked(): Int {
        val faces = database.faces()
        val removed = database.withTransaction {
            val doomed = faces.ineligibleFaces(STILL_TYPES)
            for (chunk in doomed.chunked(500)) {
                faces.addReclusterPending(faces.peopleOfFaces(chunk).map(::FaceReclusterEntity))
                faces.deleteRejections(chunk)
                faces.deleteRefs(chunk)
                faces.deleteEmbeddings(chunk)
            }
            doomed.size
        }
        recalculatePendingLocked()
        return removed
    }

    /** Named, hidden and hand-corrected groups keep their photos; automatic ones are rebuilt. */
    private suspend fun recalculatePendingLocked() {
        val faces = database.faces()
        val pending = faces.reclusterPending()
        if (pending.isEmpty()) return
        database.withTransaction {
            val people = faces.people().associateBy { it.personId }
            for (id in pending) {
                val person = people[id] ?: continue
                val refs = faces.refsForPerson(id)
                val keep = refs.isNotEmpty() &&
                    (!person.name.isNullOrBlank() || person.hidden || refs.any { it.userAssigned })
                if (keep) continue
                refs.forEach { faces.upsertRef(it.copy(personId = null)) }
                faces.deletePeople(listOf(id))
            }
            pending.chunked(500).forEach { faces.removeReclusterPending(it) }
        }
        clusterLocked()
    }

    suspend fun cluster() = mutex.withLock { withContext(compute) { clusterLocked() } }

    /** Re-runs automatic grouping while keeping names and every manual correction. */
    suspend fun regroup() = mutex.withLock {
        withContext(compute) {
            database.withTransaction {
                val faces = database.faces()
                val refs = faces.refs()
                refs.filter { !it.userAssigned && it.personId != null }
                    .forEach { faces.upsertRef(it.copy(personId = null)) }
                val keep = refs.filter { it.userAssigned }.mapNotNull { it.personId }.toSet()
                val drop = faces.people().filter { it.personId !in keep && it.name.isNullOrBlank() && !it.hidden }
                faces.deletePeople(drop.map { it.personId })
            }
            clusterLocked()
        }
    }

    private suspend fun clusterLocked() = database.withTransaction {
        val faces = database.faces()
        val refs = faces.refs().associateBy { it.faceId }
        val rejections = faces.rejections().groupBy({ it.faceId }, { it.personId })
        val input = faces.embeddings(modelId).mapNotNull { row ->
            val ref = refs[row.faceId] ?: return@mapNotNull null
            ClusterFace(
                faceId = row.faceId,
                embedding = row.embedding.toEmbedding(),
                frameKey = "${row.mediaKey}@${row.frameTimeMs}",
                personId = ref.personId,
                rejectedPersonIds = rejections[row.faceId].orEmpty().toSet(),
                quality = row.quality,
            )
        }
        val result = clusterer.cluster(input)
        for ((faceId, personId) in result.assignments) {
            faces.upsertRef(refs.getValue(faceId).copy(personId = personId))
        }
        for (group in result.newGroups) {
            val personId = faces.insertPerson(PersonClusterEntity(createdAtMs = clock()))
            group.forEach { faces.upsertRef(refs.getValue(it).copy(personId = personId)) }
        }
    }

    companion object {
        private const val BATCH = 20
        private const val AUTOMATIC_BATTERY_PERCENT = 25
        private const val USER_BATTERY_PERCENT = 15

        /** Raised when stored results must be looked at again; see [repair]. */
        const val INDEX_REVISION = 1
        private const val STILL_FRAME = -1L

        /** The still-image types the database queries select. */
        val STILL_TYPES: List<String> = FaceSourcePolicy.STILL_IMAGE_TYPES.sorted()
    }
}
