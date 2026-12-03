package app.ptgallery.faces

import androidx.room.withTransaction
import app.ptgallery.common.faces.FaceState
import app.ptgallery.common.faces.PeopleChange
import app.ptgallery.common.faces.PeopleEditor
import app.ptgallery.common.faces.PersonState
import app.ptgallery.data.db.FaceEmbeddingEntity
import app.ptgallery.data.db.FaceRejectionEntity
import app.ptgallery.data.db.PersonClusterEntity
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.settings.SettingsStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/** One face and where to find its picture; no face image is stored. */
data class FaceView(val face: FaceEmbeddingEntity, val personId: Long?)

data class PersonSummary(
    val personId: Long,
    val name: String?,
    val hidden: Boolean,
    val faces: List<FaceView>,
) {
    val cover: FaceView get() = faces.maxBy { it.face.quality }
    val mediaKeys: Set<String> get() = faces.map { it.face.mediaKey }.toSet()
}

/** User-controlled corrections: name, merge, split, remove, hide and delete. */
class PeopleRepository(
    private val database: PtgDatabase,
    private val settings: SettingsStore,
    private val clock: () -> Long,
) {
    private val faces get() = database.faces()

    fun observeFaces(): Flow<List<FaceView>> = combine(faces.observeFaceBoxes(), faces.observeRefs()) { boxes, refs ->
        val owner = refs.associate { it.faceId to it.personId }
        boxes.map { FaceView(it, owner[it.faceId]) }
    }

    fun observePeople(): Flow<List<PersonSummary>> = combine(faces.observePeople(), observeFaces()) { people, all ->
        val byPerson = all.groupBy { it.personId }
        people.mapNotNull { person ->
            val members = byPerson[person.personId].orEmpty()
            if (members.isEmpty()) null else PersonSummary(person.personId, person.name, person.hidden, members)
        }.sortedWith(compareByDescending<PersonSummary> { !it.name.isNullOrBlank() }.thenByDescending { it.mediaKeys.size })
    }

    private suspend fun person(id: Long): PersonClusterEntity = checkNotNull(faces.person(id)) { "Unknown person" }

    private fun PersonClusterEntity.state() = PersonState(personId, name, hidden)

    private suspend fun faceStates(): List<FaceState> =
        faces.refs().map { FaceState(it.faceId, it.personId, it.userAssigned) }

    private suspend fun apply(change: PeopleChange) {
        val refs = faces.refs().associateBy { it.faceId }
        change.faceUpdates.forEach { update ->
            refs[update.faceId]?.let {
                faces.upsertRef(it.copy(personId = update.personId, userAssigned = update.userAssigned))
            }
        }
        change.clearedRejections.forEach { faces.deleteRejection(it.faceId, it.personId) }
        faces.insertRejections(change.newRejections.map { FaceRejectionEntity(it.faceId, it.personId) })
        change.renamed.forEach { (id, name) -> faces.updatePerson(person(id).copy(name = name)) }
        if (change.deletedPersonIds.isNotEmpty()) faces.deletePeople(change.deletedPersonIds.toList())
        settings.update { it.copy(catalogDirty = it.catalogDirty || (it.includePeopleInCatalog && it.cloudBackupEnabled)) }
    }

    suspend fun rename(personId: Long, name: String) = database.withTransaction {
        val clean = name.trim().take(80).ifEmpty { null }
        faces.updatePerson(person(personId).copy(name = clean))
        apply(PeopleChange())
    }

    suspend fun setHidden(personId: Long, hidden: Boolean) = database.withTransaction {
        faces.updatePerson(person(personId).copy(hidden = hidden))
        apply(PeopleChange())
    }

    suspend fun merge(targetId: Long, sourceIds: List<Long>) = database.withTransaction {
        val change = PeopleEditor.merge(person(targetId).state(), sourceIds.map { person(it).state() }, faceStates())
        // Applying then clears this again for the faces that have just joined.
        faces.carryRejections(change.deletedPersonIds.toList(), targetId)
        apply(change)
    }

    /** @return the new group's id. */
    suspend fun split(personId: Long, faceIds: Set<Long>): Long = database.withTransaction {
        val states = faceStates()
        val newId = faces.insertPerson(PersonClusterEntity(createdAtMs = clock()))
        // A failed rule check rolls the new group back with the transaction.
        apply(PeopleEditor.split(personId, newId, faceIds, states))
        newId
    }

    /** The user says [faceIds] are not [personId] but [targetId]. */
    suspend fun move(personId: Long, targetId: Long, faceIds: Set<Long>) = database.withTransaction {
        person(targetId)
        apply(PeopleEditor.move(personId, targetId, faceIds, faceStates()))
    }

    suspend fun removeFaces(personId: Long, faceIds: Set<Long>) = database.withTransaction {
        apply(PeopleEditor.removeFaces(personId, faceIds, faceStates()))
    }

    suspend fun removeMediaFromPerson(personId: Long, mediaKey: String) = database.withTransaction {
        val ids = faces.refsForPerson(personId).filter { it.mediaKey == mediaKey }.map { it.faceId }.toSet()
        if (ids.isNotEmpty()) apply(PeopleEditor.removeFaces(personId, ids, faceStates()))
    }

    /**
     * Deletes the groups and their face data. The photos are untouched and are not analysed
     * again unless the whole index is rebuilt.
     */
    suspend fun delete(personIds: Collection<Long>) = database.withTransaction {
        for (personId in personIds) {
            faces.refsForPerson(personId).map { it.faceId }.chunked(500).forEach { faces.deleteEmbeddings(it) }
        }
        faces.deletePeople(personIds.toList())
        apply(PeopleChange())
    }

    suspend fun delete(personId: Long) = delete(listOf(personId))

    /** Erases all face data, names and corrections. Media is never touched. */
    suspend fun deleteAllFaceData() = database.withTransaction {
        faces.clearRefs()
        faces.clearEmbeddings()
        faces.clearRejections()
        faces.clearPeople()
        database.localMedia().clearFaceModels()
    }
}
