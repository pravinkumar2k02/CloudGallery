package app.ptgallery.common.recovery

import app.ptgallery.common.model.RemoteAvailability

/** The result groups of a recovery scan, in the order they're shown. */
enum class RecoveryCategory {
    /** No copy on this phone; the encrypted backup is intact. */
    DELETED_LOCALLY,

    /** A copy on this phone remains, but part of the backup is gone or damaged. */
    BACKUP_MISSING,

    /** A backup found in Telegram that this app's index didn't have yet. */
    DISCOVERED,

    /** A file on this phone with no backup of its current content. */
    NOT_BACKED_UP,

    /** Neither the phone nor Telegram has a usable copy. */
    UNRECOVERABLE,

    /** Present on both sides, or backed up while the phone copy can't be checked. */
    PROTECTED,
}

/** The device side of one backup, as established by the scan. */
enum class LocalCopy {
    /** A readable file with the same content, or the original the backup was made from. */
    PRESENT,

    /** It was on this phone and a scan with full access no longer finds it. */
    DELETED,

    /** This phone has never had it, and a scan with full access finds no identical file. */
    NEVER_SEEN,

    /** It can't be checked: access is limited, withdrawn, or its storage is not mounted. */
    NOT_VISIBLE,
}

/** Extra detail shown under an item and used to decide which actions are possible. */
enum class RecoveryNote {
    NONE,
    NEVER_ON_THIS_DEVICE,
    ALSO_ON_DEVICE,
    LOCAL_NOT_VISIBLE,
    REMOTE_CORRUPTED,
    EXCLUDED,
    EXCEEDS_SIZE_LIMIT,
    SIZE_UNKNOWN,
    ALREADY_QUEUED,
}

/** What the user can do about an item. */
enum class RepairAction { RESTORE, BACK_UP, BACK_UP_AGAIN, REMOVE_ENTRY }

data class RecoveryVerdict(val category: RecoveryCategory, val note: RecoveryNote = RecoveryNote.NONE)

object RecoveryClassifier {
    /**
     * @return null while the remote side is [RemoteAvailability.UNKNOWN]: an item that hasn't
     *   been checked against Telegram is never reported as missing.
     */
    fun classifyBackup(remote: RemoteAvailability, local: LocalCopy, discoveredNow: Boolean): RecoveryVerdict? =
        when (remote) {
            RemoteAvailability.UNKNOWN -> null
            RemoteAvailability.AVAILABLE -> when {
                discoveredNow -> RecoveryVerdict(
                    RecoveryCategory.DISCOVERED,
                    if (local == LocalCopy.PRESENT) RecoveryNote.ALSO_ON_DEVICE else RecoveryNote.NONE,
                )

                local == LocalCopy.PRESENT -> RecoveryVerdict(RecoveryCategory.PROTECTED)
                local == LocalCopy.DELETED -> RecoveryVerdict(RecoveryCategory.DELETED_LOCALLY)
                local == LocalCopy.NEVER_SEEN ->
                    RecoveryVerdict(RecoveryCategory.DELETED_LOCALLY, RecoveryNote.NEVER_ON_THIS_DEVICE)

                // Deletion can't be confirmed, so it isn't claimed.
                else -> RecoveryVerdict(RecoveryCategory.PROTECTED, RecoveryNote.LOCAL_NOT_VISIBLE)
            }

            RemoteAvailability.MISSING, RemoteAvailability.CORRUPTED -> {
                val corrupted = remote == RemoteAvailability.CORRUPTED
                val note = if (corrupted) RecoveryNote.REMOTE_CORRUPTED else RecoveryNote.NONE
                when (local) {
                    LocalCopy.PRESENT -> RecoveryVerdict(RecoveryCategory.BACKUP_MISSING, note)
                    LocalCopy.NOT_VISIBLE ->
                        RecoveryVerdict(RecoveryCategory.BACKUP_MISSING, RecoveryNote.LOCAL_NOT_VISIBLE)

                    LocalCopy.DELETED, LocalCopy.NEVER_SEEN -> RecoveryVerdict(RecoveryCategory.UNRECOVERABLE, note)
                }
            }
        }

    /**
     * Only actions that can actually succeed are offered. Restoring needs an intact backup;
     * backing up needs a readable file on this phone that passes the current policies.
     */
    fun actions(verdict: RecoveryVerdict): Set<RepairAction> = when (verdict.category) {
        RecoveryCategory.DELETED_LOCALLY -> setOf(RepairAction.RESTORE)
        RecoveryCategory.DISCOVERED ->
            if (verdict.note == RecoveryNote.ALSO_ON_DEVICE) emptySet() else setOf(RepairAction.RESTORE)

        RecoveryCategory.BACKUP_MISSING ->
            if (verdict.note in BLOCKS_BACKUP) emptySet() else setOf(RepairAction.BACK_UP_AGAIN)

        RecoveryCategory.NOT_BACKED_UP ->
            if (verdict.note in BLOCKS_BACKUP) emptySet() else setOf(RepairAction.BACK_UP)

        RecoveryCategory.UNRECOVERABLE -> setOf(RepairAction.REMOVE_ENTRY)
        RecoveryCategory.PROTECTED -> emptySet()
    }

    private val BLOCKS_BACKUP = setOf(
        RecoveryNote.LOCAL_NOT_VISIBLE,
        RecoveryNote.EXCLUDED,
        RecoveryNote.EXCEEDS_SIZE_LIMIT,
        RecoveryNote.SIZE_UNKNOWN,
        RecoveryNote.ALREADY_QUEUED,
    )
}
