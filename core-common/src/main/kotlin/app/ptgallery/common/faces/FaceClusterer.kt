package app.ptgallery.common.faces

/**
 * @param frameKey identifies one still image or video frame: two faces in the same frame are
 *   different people by definition.
 */
class ClusterFace(
    val faceId: Long,
    val embedding: FloatArray,
    val frameKey: String,
    val personId: Long? = null,
    val rejectedPersonIds: Set<Long> = emptySet(),
    val quality: Float = 0f,
)

data class ClusterResult(
    /** faceId to an existing person. */
    val assignments: Map<Long, Long>,
    /** Groups of face ids that should become new people. */
    val newGroups: List<List<Long>>,
)

/**
 * Incremental average-linkage clustering on cosine similarity. Faces that already have a
 * person are never moved, which preserves the user's merges, splits and removals.
 *
 * Average linkage over unit vectors is dot(sumA, sumB) / (|A| * |B|), so linkage updates stay
 * cheap, and it avoids the "chaining" that merges different people under single linkage.
 */
class FaceClusterer(
    private val threshold: Float = DEFAULT_SIMILARITY_THRESHOLD,
    private val minGroupSize: Int = DEFAULT_MIN_GROUP_SIZE,
) {
    private class Group(var sum: FloatArray) {
        val faces = ArrayList<ClusterFace>()
        val frames = HashSet<String>()
        var count = 0
        var personId: Long? = null

        fun add(face: ClusterFace, unit: FloatArray) {
            for (i in sum.indices) sum[i] += unit[i]
            frames += face.frameKey
            count++
        }
    }

    fun cluster(faces: List<ClusterFace>): ClusterResult {
        if (faces.isEmpty()) return ClusterResult(emptyMap(), emptyList())
        val dimension = faces.first().embedding.size
        val unit = faces.associate { it.faceId to Embeddings.l2Normalize(it.embedding) }

        val people = LinkedHashMap<Long, Group>()
        for (face in faces) {
            val person = face.personId ?: continue
            val group = people.getOrPut(person) { Group(FloatArray(dimension)).also { it.personId = person } }
            group.add(face, unit.getValue(face.faceId))
        }

        val assignments = LinkedHashMap<Long, Long>()
        val leftovers = ArrayList<ClusterFace>()
        val unassigned = faces.filter { it.personId == null }.sortedByDescending { it.quality }
        for (face in unassigned) {
            val vector = unit.getValue(face.faceId)
            var best: Group? = null
            var bestScore = threshold
            for (group in people.values) {
                if (group.personId in face.rejectedPersonIds || face.frameKey in group.frames) continue
                val score = Embeddings.dot(group.sum, vector) / group.count
                if (score >= bestScore) {
                    bestScore = score
                    best = group
                }
            }
            if (best != null) {
                best.add(face, vector)
                assignments[face.faceId] = best.personId!!
            } else {
                leftovers += face
            }
        }

        val groups = agglomerate(leftovers, unit, dimension)
        return ClusterResult(
            assignments = assignments,
            newGroups = groups.filter { it.faces.size >= minGroupSize }.map { g -> g.faces.map { it.faceId } },
        )
    }

    private fun agglomerate(
        faces: List<ClusterFace>,
        unit: Map<Long, FloatArray>,
        dimension: Int,
    ): List<Group> {
        // Seed pass keeps the quadratic merge phase small.
        val groups = ArrayList<Group>()
        for (face in faces) {
            val vector = unit.getValue(face.faceId)
            var best: Group? = null
            var bestScore = (threshold + SEED_MARGIN).coerceAtMost(0.99f)
            for (group in groups) {
                if (face.frameKey in group.frames) continue
                val score = Embeddings.dot(group.sum, vector) / group.count
                if (score >= bestScore) {
                    bestScore = score
                    best = group
                }
            }
            val target = best ?: Group(FloatArray(dimension)).also { groups += it }
            target.add(face, vector)
            target.faces += face
        }
        while (true) {
            var first = -1
            var second = -1
            var bestScore = threshold
            for (i in groups.indices) {
                for (j in i + 1 until groups.size) {
                    val a = groups[i]
                    val b = groups[j]
                    val score = Embeddings.dot(a.sum, b.sum) / (a.count.toFloat() * b.count)
                    if (score >= bestScore && a.frames.none { it in b.frames }) {
                        bestScore = score
                        first = i
                        second = j
                    }
                }
            }
            if (first < 0) return groups
            val a = groups[first]
            val b = groups.removeAt(second)
            for (i in a.sum.indices) a.sum[i] += b.sum[i]
            a.count += b.count
            a.faces += b.faces
            a.frames += b.frames
        }
    }

    companion object {
        /**
         * Default cosine similarity for "same person". The upstream MobileFaceNet sample accepts
         * a pair when squared L2 distance of unit vectors is below 0.8, which is cosine 0.60.
         * It has not been re-calibrated on an independent benchmark.
         */
        const val DEFAULT_SIMILARITY_THRESHOLD = 0.60f
        const val DEFAULT_MIN_GROUP_SIZE = 2
        private const val SEED_MARGIN = 0.08f
    }
}
