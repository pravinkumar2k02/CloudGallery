package app.ptgallery.common.faces

data class PersonState(val personId: Long, val name: String?, val hidden: Boolean)

data class FaceState(val faceId: Long, val personId: Long?, val userAssigned: Boolean)

/** A "this face is NOT that person" correction that automatic clustering must respect. */
data class FaceRejection(val faceId: Long, val personId: Long)

data class PeopleChange(
    val faceUpdates: List<FaceState> = emptyList(),
    val newRejections: Set<FaceRejection> = emptySet(),
    val deletedPersonIds: Set<Long> = emptySet(),
    val renamed: Map<Long, String?> = emptyMap(),
    /** Earlier "not that person" corrections the user has now overruled. */
    val clearedRejections: Set<FaceRejection> = emptySet(),
)

/** Pure user-correction rules. The repository applies the resulting change set atomically. */
object PeopleEditor {
    fun merge(target: PersonState, sources: List<PersonState>, faces: List<FaceState>): PeopleChange {
        val sourceIds = sources.map { it.personId }.toSet() - target.personId
        require(sourceIds.isNotEmpty()) { "Nothing to merge" }
        val moved = faces.filter { it.personId in sourceIds }
            .map { it.copy(personId = target.personId, userAssigned = true) }
        // An unnamed target inherits the first name found among the merged groups.
        val inherited = if (target.name.isNullOrBlank()) {
            sources.firstNotNullOfOrNull { it.name?.takeIf(String::isNotBlank) }
        } else {
            null
        }
        return PeopleChange(
            faceUpdates = moved,
            deletedPersonIds = sourceIds,
            renamed = if (inherited != null) mapOf(target.personId to inherited) else emptyMap(),
            clearedRejections = moved.map { FaceRejection(it.faceId, target.personId) }.toSet(),
        )
    }

    /** Moves [faceIds] out of [personId] into [newPersonId] and remembers that they differ. */
    fun split(personId: Long, newPersonId: Long, faceIds: Set<Long>, faces: List<FaceState>): PeopleChange {
        val members = faces.filter { it.personId == personId }
        val selected = members.filter { it.faceId in faceIds }
        require(selected.isNotEmpty()) { "No faces selected" }
        require(selected.size < members.size) { "Cannot split every face out of a group" }
        return PeopleChange(
            faceUpdates = selected.map { it.copy(personId = newPersonId, userAssigned = true) },
            newRejections = selected.map { FaceRejection(it.faceId, personId) }.toSet(),
        )
    }

    /**
     * Moves [faceIds] from [personId] to [targetId], a group that already exists, because the user
     * says that's who they are. A group left without faces is deleted.
     */
    fun move(personId: Long, targetId: Long, faceIds: Set<Long>, faces: List<FaceState>): PeopleChange {
        require(personId != targetId) { "The faces are already in that group" }
        val members = faces.filter { it.personId == personId }
        val selected = members.filter { it.faceId in faceIds }
        require(selected.isNotEmpty()) { "No faces selected" }
        return PeopleChange(
            faceUpdates = selected.map { it.copy(personId = targetId, userAssigned = true) },
            newRejections = selected.map { FaceRejection(it.faceId, personId) }.toSet(),
            clearedRejections = selected.map { FaceRejection(it.faceId, targetId) }.toSet(),
            deletedPersonIds = if (selected.size == members.size) setOf(personId) else emptySet(),
        )
    }

    fun removeFaces(personId: Long, faceIds: Set<Long>, faces: List<FaceState>): PeopleChange {
        val selected = faces.filter { it.personId == personId && it.faceId in faceIds }
        val remaining = faces.count { it.personId == personId } - selected.size
        return PeopleChange(
            faceUpdates = selected.map { it.copy(personId = null, userAssigned = false) },
            newRejections = selected.map { FaceRejection(it.faceId, personId) }.toSet(),
            deletedPersonIds = if (remaining == 0 && selected.isNotEmpty()) setOf(personId) else emptySet(),
        )
    }
}
