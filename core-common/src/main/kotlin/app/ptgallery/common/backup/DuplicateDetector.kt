package app.ptgallery.common.backup

/** Cheap change indicator from MediaStore. A change here only triggers re-hashing, never re-upload. */
data class ChangeStamp(val sizeBytes: Long, val dateModifiedSeconds: Long, val generation: Long) {
    fun encode(): String = "$sizeBytes:$dateModifiedSeconds:$generation"
}

data class ContentFingerprint(val sizeBytes: Long, val sha256: String)

/** A fully uploaded and verified backup object. */
data class KnownObject(val objectId: String, val fingerprint: ContentFingerprint, val version: Int)

sealed interface DuplicateDecision {
    /** Same bytes as the item's current backup: nothing to upload. */
    data object Unchanged : DuplicateDecision

    /** Identical bytes already backed up (e.g. a copy in another folder). */
    data class LinkExisting(val objectId: String) : DuplicateDecision

    data class UploadNew(val version: Int, val previousObjectId: String?) : DuplicateDecision
}

object DuplicateDetector {
    /** Whether the content must be re-hashed to know if it changed. */
    fun needsFingerprint(lastStamp: String?, current: ChangeStamp): Boolean =
        lastStamp == null || lastStamp != current.encode()

    fun decide(
        current: ContentFingerprint,
        ownBackup: KnownObject?,
        sameContent: KnownObject?,
    ): DuplicateDecision = when {
        ownBackup != null && ownBackup.fingerprint == current -> DuplicateDecision.Unchanged
        sameContent != null && sameContent.fingerprint == current ->
            DuplicateDecision.LinkExisting(sameContent.objectId)

        else -> DuplicateDecision.UploadNew(
            version = (ownBackup?.version ?: 0) + 1,
            previousObjectId = ownBackup?.objectId,
        )
    }
}
