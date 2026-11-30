package app.ptgallery.common.backup

import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.BackupStatus.BACKED_UP
import app.ptgallery.common.model.BackupStatus.DISCOVERED
import app.ptgallery.common.model.BackupStatus.ENCRYPTING
import app.ptgallery.common.model.BackupStatus.FAILED_PERMANENTLY
import app.ptgallery.common.model.BackupStatus.FAILED_RETRYABLE
import app.ptgallery.common.model.BackupStatus.PAUSED
import app.ptgallery.common.model.BackupStatus.QUEUED
import app.ptgallery.common.model.BackupStatus.REMOTE_DELETED
import app.ptgallery.common.model.BackupStatus.RESTORED
import app.ptgallery.common.model.BackupStatus.RESTORING
import app.ptgallery.common.model.BackupStatus.UPLOADING
import app.ptgallery.common.model.BackupStatus.VERIFYING

/**
 * The only legal status changes. The repository refuses anything else, so a bug cannot
 * jump an item to BACKED_UP without going through verification (or de-duplication
 * against an already verified object, which happens before encryption completes).
 */
object BackupStateMachine {
    private val waiting = BackupStatus.entries.filter { it.isWaiting }.toSet()

    /** States a running or runnable item may be parked in. */
    private val parked = waiting + setOf(PAUSED, FAILED_RETRYABLE, FAILED_PERMANENTLY, QUEUED, DISCOVERED)

    private val transitions: Map<BackupStatus, Set<BackupStatus>> = buildMap {
        put(DISCOVERED, setOf(QUEUED, BACKED_UP))
        put(QUEUED, parked + setOf(ENCRYPTING, BACKED_UP))
        waiting.forEach { put(it, parked + setOf(ENCRYPTING, BACKED_UP)) }
        put(ENCRYPTING, parked + setOf(UPLOADING, VERIFYING, BACKED_UP))
        put(UPLOADING, parked + setOf(ENCRYPTING, VERIFYING))
        put(VERIFYING, parked + setOf(UPLOADING, BACKED_UP))
        put(BACKED_UP, setOf(QUEUED, DISCOVERED, REMOTE_DELETED, RESTORING))
        put(PAUSED, setOf(QUEUED, DISCOVERED))
        put(FAILED_RETRYABLE, parked + setOf(ENCRYPTING))
        put(FAILED_PERMANENTLY, setOf(QUEUED, DISCOVERED))
        put(REMOTE_DELETED, setOf(QUEUED, DISCOVERED))
        put(RESTORING, setOf(RESTORED, BACKED_UP, FAILED_RETRYABLE, FAILED_PERMANENTLY))
        put(RESTORED, setOf(BACKED_UP, RESTORING, QUEUED, REMOTE_DELETED, DISCOVERED))
    }

    fun canTransition(from: BackupStatus, to: BackupStatus): Boolean =
        from == to || to in transitions.getValue(from)

    fun requireTransition(from: BackupStatus, to: BackupStatus): BackupStatus {
        check(canTransition(from, to)) { "Illegal backup transition $from -> $to" }
        return to
    }

    /** After process death nothing is actually running, so in-flight states return to the queue. */
    fun recoverAfterProcessDeath(status: BackupStatus): BackupStatus =
        if (status.isActive) QUEUED else status

    val uploadPathStates: Set<BackupStatus> = setOf(ENCRYPTING, UPLOADING, VERIFYING)
    val restoreStates: Set<BackupStatus> = setOf(RESTORING, RESTORED, REMOTE_DELETED)
}
