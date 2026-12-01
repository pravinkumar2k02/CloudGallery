package app.ptgallery.sync

import androidx.room.withTransaction
import app.ptgallery.backup.BackupRepository
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.io.Hashing
import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.telegram.RemoteDocument
import app.ptgallery.common.telegram.RemoteNaming
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.crypto.CatalogCodec
import app.ptgallery.crypto.PtgFormat
import app.ptgallery.crypto.RandomSource
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.crypto.SealedHeader
import app.ptgallery.crypto.SecureRandomSource
import app.ptgallery.data.db.BackupEventEntity
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RemoteInventoryEntity
import app.ptgallery.data.db.RemoteTaskEntity
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.db.RemoteTaskPhase
import app.ptgallery.data.db.RemoteTaskStatus
import app.ptgallery.data.network.NetworkLeases
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.network.toGatewayNetwork
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.restore.CatalogCandidate
import app.ptgallery.restore.RemoteCatalogService
import app.ptgallery.restore.RestoreEngine
import app.ptgallery.restore.VaultCache
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What a run has done so far. Stored with the checkpoint; never holds names or secrets. */
@Serializable
data class TaskSummary(
    /** Items checked: indexes, headers, backups and local files. */
    val checked: Int = 0,
    val remoteFiles: Int = 0,
    val catalogs: Int = 0,
    val corruptedCatalogs: Int = 0,
    /** Backups that need another passphrase, recovery key or device. */
    val locked: Int = 0,
    /** Of [locked], those no passphrase can open: only the device that made them can. */
    val deviceBound: Int = 0,
    val missing: Int = 0,
    val corrupted: Int = 0,
    val incomplete: Int = 0,
    val unreadable: Int = 0,
    val previews: Int = 0,
    val backups: Int = 0,
    val localScanned: Boolean = false,
    val newestIndexAtMs: Long = 0,
    /** Vaults whose newest index has been imported, so a resumed run skips them. */
    val doneVaults: List<String> = emptyList(),
    /** Backups this run added to the index. */
    val discovered: List<String> = emptyList(),
)

private val summaryJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

fun RemoteTaskEntity.summaryData(): TaskSummary =
    if (summary.isEmpty()) {
        TaskSummary()
    } else {
        runCatching { summaryJson.decodeFromString(TaskSummary.serializer(), summary) }.getOrDefault(TaskSummary())
    }

/** How a call to run a task ended. */
sealed interface TaskResult {
    /** Finished, cancelled, failed, or needs the user; the state is saved. */
    data class Done(val status: RemoteTaskStatus) : TaskResult

    /** Try again once the network allows it. */
    data class WaitForNetwork(val error: AppError) : TaskResult

    /** Telegram asked the app to wait until [resumeAtMs]. */
    data class WaitForTelegram(val resumeAtMs: Long) : TaskResult

    /** A newer run replaced this one. */
    data object Superseded : TaskResult
}

/** Recovery secrets for a run, kept in memory only: never in the database or on disk. */
class PendingSecrets {
    private val secrets = ConcurrentHashMap<String, RecoverySecret>()
    fun put(runId: String, secret: RecoverySecret?) {
        if (secret != null) secrets[runId] = secret
    }

    fun get(runId: String): RecoverySecret? = secrets[runId]
    fun forget(runId: String) {
        secrets.remove(runId)
    }
}

/**
 * A long Telegram read that runs in checkpointed phases. Every step saves its progress, so a run
 * can be cancelled at any point and resumed later, including after the app was killed. Results
 * are only recorded for things that were actually checked.
 */
abstract class RemoteTaskEngine(
    val kind: RemoteTaskKind,
    protected val database: PtgDatabase,
    protected val repository: BackupRepository,
    protected val gateway: TelegramGateway,
    protected val catalogs: RemoteCatalogService,
    private val restore: RestoreEngine,
    private val network: NetworkStatusProvider,
    protected val settings: SettingsStore,
    private val leases: NetworkLeases,
    private val secrets: PendingSecrets,
    protected val clock: () -> Long,
    private val authTimeoutMs: Long = 45_000,
    private val random: RandomSource = SecureRandomSource,
) {
    private val mutex = Mutex()

    @Volatile private var runningRunId: String? = null

    private val tasks get() = database.remoteTasks()

    fun observe(): Flow<RemoteTaskEntity?> = tasks.observe(kind)

    suspend fun current(): RemoteTaskEntity? = tasks.get(kind)

    /**
     * Starts a new run, replacing the previous one and its results. While a run is still under
     * way, that run is returned instead, so there is only ever one.
     */
    suspend fun start(secret: RecoverySecret? = null, allowOnce: Boolean = false): String {
        val runId = database.withTransaction {
            val previous = tasks.get(kind)
            if (previous != null && previous.status.isActive && !previous.cancelRequested) {
                return@withTransaction previous.runId
            }
            val fresh = random.nextBytes(PtgFormat.ID_BYTES).toHex()
            val now = clock()
            tasks.upsert(
                RemoteTaskEntity(
                    kind = kind, runId = fresh, status = RemoteTaskStatus.QUEUED, phase = RemoteTaskPhase.CONNECT,
                    allowOnce = allowOnce, startedAtMs = now, updatedAtMs = now,
                ),
            )
            tasks.deleteOrphanedInventory()
            tasks.deleteOrphanedResults()
            fresh
        }
        secrets.put(runId, secret)
        return runId
    }

    /** Continues the last run from its checkpoint. @return null if there's nothing to continue. */
    suspend fun resume(secret: RecoverySecret? = null, allowOnce: Boolean = false): String? {
        val runId = database.withTransaction {
            val task = tasks.get(kind) ?: return@withTransaction null
            if (task.status == RemoteTaskStatus.COMPLETED) return@withTransaction null
            tasks.upsert(
                task.copy(
                    status = RemoteTaskStatus.QUEUED, cancelRequested = false, errorCode = null,
                    allowOnce = allowOnce, finishedAtMs = null, updatedAtMs = clock(),
                ),
            )
            task.runId
        } ?: return null
        secrets.put(runId, secret)
        return runId
    }

    /** Stops the run as soon as possible. Everything already recorded is kept. */
    suspend fun cancel() {
        val task = tasks.get(kind) ?: return
        if (task.status.isFinished) return
        tasks.requestCancel(kind, task.runId, clock())
        // Nothing is executing it (waiting, paused, or left by a killed process), so it ends now.
        if (runningRunId != task.runId) finish(task.runId, RemoteTaskStatus.CANCELLED)
    }

    /** Records a failure that retrying can't get past. */
    suspend fun giveUp(runId: String, error: AppError) {
        finish(runId, RemoteTaskStatus.FAILED, error)
    }

    suspend fun run(runId: String, onProgress: suspend (RemoteTaskEntity) -> Unit = {}): TaskResult = mutex.withLock {
        val task = tasks.get(kind)?.takeIf { it.runId == runId } ?: return@withLock TaskResult.Superseded
        if (task.status.isFinished) return@withLock TaskResult.Done(task.status)
        if (task.cancelRequested) {
            finish(runId, RemoteTaskStatus.CANCELLED)
            return@withLock TaskResult.Done(RemoteTaskStatus.CANCELLED)
        }
        runningRunId = runId
        try {
            leases.hold(task.allowOnce) { supervise(Run(runId, onProgress)) }
        } finally {
            runningRunId = null
        }
    }

    private suspend fun supervise(run: Run): TaskResult = try {
        coroutineScope {
            // Cancel requests interrupt even a long download, not only the next checkpoint.
            val watcher = launch {
                tasks.observe(kind).first { it == null || it.runId != run.runId || it.cancelRequested }
                throw CancelRequested()
            }
            run.update { it.copy(status = RemoteTaskStatus.RUNNING, errorCode = null) }
            var phase = run.task().phase
            while (phase != RemoteTaskPhase.DONE) {
                run.checkpoint()
                phase = run.step(phase)
                run.enter(phase)
            }
            watcher.cancel()
        }
        finish(run.runId, RemoteTaskStatus.COMPLETED)
        TaskResult.Done(RemoteTaskStatus.COMPLETED)
    } catch (_: CancelRequested) {
        withContext(NonCancellable) { finish(run.runId, RemoteTaskStatus.CANCELLED) }
        TaskResult.Done(RemoteTaskStatus.CANCELLED)
    } catch (e: CancellationException) {
        withContext(NonCancellable) {
            // Either the user cancelled, which ends the run, or Android stopped the work, after
            // which it resumes from its checkpoint.
            if (tasks.cancelRequested(kind, run.runId) == true) {
                finish(run.runId, RemoteTaskStatus.CANCELLED)
            } else {
                update(run.runId) { it.copy(status = RemoteTaskStatus.QUEUED) }
            }
        }
        throw e
    } catch (e: AppException) {
        pause(run.runId, e.error)
    } catch (_: IOException) {
        pause(run.runId, AppError.Unexpected("io"))
    } catch (_: SecurityException) {
        pause(run.runId, AppError.MediaPermissionRevoked)
    }

    private suspend fun pause(runId: String, error: AppError): TaskResult {
        suspend fun hold(status: RemoteTaskStatus) {
            update(runId) { it.copy(status = status, errorCode = error.code) }
        }
        return when {
            error == AppError.NoInternet || error == AppError.WifiRequired || error == AppError.MobileDataProhibited ||
                error == AppError.RoamingProhibited -> {
                hold(RemoteTaskStatus.WAITING_NETWORK)
                TaskResult.WaitForNetwork(error)
            }

            error is AppError.FloodWait -> {
                val resumeAt = clock() + (error.seconds.coerceAtLeast(1) + 1) * 1000L
                settings.update { it.copy(floodWaitUntilMs = resumeAt) }
                hold(RemoteTaskStatus.WAITING_TELEGRAM)
                TaskResult.WaitForTelegram(resumeAt)
            }

            error == AppError.TelegramAuthExpired || error == AppError.ApiConfigurationMissing -> {
                hold(RemoteTaskStatus.NEEDS_SIGN_IN)
                TaskResult.Done(RemoteTaskStatus.NEEDS_SIGN_IN)
            }

            error == AppError.VaultLocked -> {
                hold(RemoteTaskStatus.NEEDS_SECRET)
                TaskResult.Done(RemoteTaskStatus.NEEDS_SECRET)
            }

            error == AppError.WrongRecoverySecret -> {
                secrets.forget(runId)
                hold(RemoteTaskStatus.WRONG_SECRET)
                TaskResult.Done(RemoteTaskStatus.WRONG_SECRET)
            }

            // Temporary server errors are retried with back-off; the worker limits attempts.
            error.retryable -> {
                hold(RemoteTaskStatus.WAITING_NETWORK)
                TaskResult.WaitForNetwork(error)
            }

            else -> {
                finish(runId, RemoteTaskStatus.FAILED, error)
                TaskResult.Done(RemoteTaskStatus.FAILED)
            }
        }
    }

    private suspend fun finish(runId: String, status: RemoteTaskStatus, error: AppError? = null) {
        val updated = update(runId) {
            it.copy(
                status = status,
                phase = if (status == RemoteTaskStatus.COMPLETED) RemoteTaskPhase.DONE else it.phase,
                errorCode = error?.code,
                finishedAtMs = clock(),
            )
        } ?: return
        if (status == RemoteTaskStatus.COMPLETED) secrets.forget(runId)
        val event = when {
            status == RemoteTaskStatus.COMPLETED && kind == RemoteTaskKind.SYNC -> EventType.SYNC_COMPLETED
            status == RemoteTaskStatus.COMPLETED -> EventType.RECOVERY_COMPLETED
            status == RemoteTaskStatus.CANCELLED && kind == RemoteTaskKind.RECOVERY -> EventType.RECOVERY_CANCELLED
            else -> null
        }
        if (event != null) repository.record(event, code = updated.errorCode)
    }

    /** Changes the row of one run, keeping any cancel request made meanwhile. */
    private suspend fun update(runId: String, transform: (RemoteTaskEntity) -> RemoteTaskEntity): RemoteTaskEntity? =
        database.withTransaction {
            val current = tasks.get(kind)?.takeIf { it.runId == runId } ?: return@withTransaction null
            transform(current).copy(updatedAtMs = clock()).also { tasks.upsert(it) }
        }

    /** Runs one phase and returns the next. */
    protected abstract suspend fun Run.step(phase: RemoteTaskPhase): RemoteTaskPhase

    /** The state of the run being executed. */
    protected inner class Run(val runId: String, private val onProgress: suspend (RemoteTaskEntity) -> Unit) {
        val secret: RecoverySecret? get() = secrets.get(runId)

        suspend fun task(): RemoteTaskEntity = tasks.get(kind)?.takeIf { it.runId == runId } ?: throw CancelRequested()

        suspend fun update(transform: (RemoteTaskEntity) -> RemoteTaskEntity) {
            val updated = this@RemoteTaskEngine.update(runId, transform) ?: throw CancelRequested()
            onProgress(updated)
        }

        suspend fun summary(): TaskSummary = task().summaryData()

        suspend fun summarize(transform: (TaskSummary) -> TaskSummary) = update {
            it.copy(summary = summaryJson.encodeToString(TaskSummary.serializer(), transform(it.summaryData())))
        }

        /** Called between every step: stops promptly if the work or the user cancelled. */
        suspend fun checkpoint() {
            currentCoroutineContext().ensureActive()
            if (tasks.cancelRequested(kind, runId) != false) throw CancelRequested()
        }

        /** The network settings apply, unless the user allowed this connection for this run. */
        suspend fun requireNetwork() {
            restore.requireNetwork(task().allowOnce)?.let { throw AppException(it) }
            gateway.setNetwork(network.current().toGatewayNetwork())
        }

        suspend fun enter(phase: RemoteTaskPhase) = update {
            it.copy(phase = phase, lastKey = "", processed = 0, total = 0, chatIndex = 0, cursor = 0)
        }

        suspend fun inventory(): Map<Pair<Long, Long>, RemoteDocument> = tasks.inventory(runId).associate {
            (it.chatId to it.messageId) to
                RemoteDocument(it.chatId, it.messageId, it.remoteFileId, it.uniqueId, it.fileName, it.sizeBytes, it.dateSeconds)
        }

        /** Signs in and decides which chats to read: the destination and every chat holding backups. */
        suspend fun connect() {
            requireNetwork()
            gateway.start()
            val auth = withTimeoutOrNull(authTimeoutMs) {
                gateway.authState.first { it != TelegramAuthState.Initializing && it != TelegramAuthState.LoggingOut }
            } ?: throw AppException(AppError.NoInternet)
            if (auth == TelegramAuthState.NeedsApiCredentials) throw AppException(AppError.ApiConfigurationMissing)
            if (auth !is TelegramAuthState.Authorized) throw AppException(AppError.TelegramAuthExpired)
            val chosen = settings.current().destinationChatId
            val destination = if (chosen != 0L) chosen else gateway.savedMessages().getOrThrow().chatId
            val chats = (listOf(destination) + database.backup().chatsWithBackups()).distinct()
            update { it.copy(chatIds = chats.joinToString(",")) }
        }

        /** Lists the app's files in every chat, saving a checkpoint after each page. */
        suspend fun list() {
            val chats = task().chatIds.split(",").mapNotNull { it.toLongOrNull() }
            for (index in task().chatIndex until chats.size) {
                var cursor = if (index == task().chatIndex) task().cursor else 0L
                var pages = 0
                do {
                    checkpoint()
                    requireNetwork()
                    val page = gateway.listDocuments(chats[index], cursor).getOrThrow()
                    // Only files named by this app are recorded; anything else is ignored.
                    val mine = page.documents.filter { RemoteNaming.parse(it.fileName) != null }
                    checkpoint()
                    database.withTransaction {
                        tasks.addInventory(
                            mine.map {
                                RemoteInventoryEntity(
                                    runId, it.chatId, it.messageId, it.remoteFileId, it.uniqueId, it.fileName,
                                    it.sizeBytes, it.dateSeconds,
                                )
                            },
                        )
                    }
                    cursor = page.nextCursor
                    update {
                        it.copy(chatIndex = index, cursor = cursor, pagesRead = it.pagesRead + 1, processed = it.processed + mine.size)
                    }
                    summarize { it.copy(remoteFiles = it.remoteFiles + mine.size) }
                } while (!page.isLast && ++pages < MAX_PAGES)
                update { it.copy(chatIndex = index + 1, cursor = 0) }
            }
        }

        /**
         * Imports the newest valid index of every backup set, falling back to older ones when
         * one is damaged. Sets that need another key are counted as locked.
         */
        suspend fun openCatalogs() {
            catalogs.deleteLeftovers()
            val byVault = catalogs.candidatesIn(inventory().values).groupBy { it.vaultId }
            update { it.copy(total = byVault.size) }
            var locked = 0
            var deviceBound = 0
            VaultCache().use { cache ->
                for ((vaultId, candidates) in byVault) {
                    if (vaultId in summary().doneVaults) continue
                    for (candidate in candidates) {
                        checkpoint()
                        requireNetwork()
                        val outcome = catalogs.withDownload(candidate) { file -> importIndex(file, candidate, cache) }
                        if (outcome is IndexOutcome.Locked) {
                            locked++
                            if (outcome.deviceBound) deviceBound++
                        }
                        // Only a damaged index falls back to the next older one.
                        if (outcome != IndexOutcome.Damaged) break
                    }
                    update { it.copy(processed = it.processed + 1) }
                }
            }
            summarize { it.copy(locked = locked, deviceBound = deviceBound) }
        }

        private suspend fun importIndex(file: File, candidate: CatalogCandidate, cache: VaultCache): IndexOutcome = try {
            val header = file.inputStream().buffered().use { SealedHeader.read(it).header }
            if (header.vaultId.toHex() != candidate.vaultId) throw AppException(AppError.CatalogCorrupted)
            val vault = try {
                catalogs.vaultFor(header, secret, cache)
            } catch (e: AppException) {
                if (e.error != AppError.VaultLocked && e.error != AppError.WrongRecoverySecret) throw e
                null
            }
            if (vault == null) {
                IndexOutcome.Locked(deviceBound = header.keySlots.isEmpty())
            } else {
                val catalog = CatalogCodec.open(file, vault).catalog
                // The sequence in the name is untrusted; it must agree with the sealed content.
                if (catalog.sequence != candidate.sequence) throw AppException(AppError.CatalogCorrupted)
                val sha = Hashing.sha256Hex(file)
                // Nothing is written if the user cancelled while this was downloading.
                checkpoint()
                val imported = catalogs.import(catalog, candidate.document.chatId)
                catalogs.remember(candidate, catalog, sha)
                database.events().insert(BackupEventEntity(atMs = clock(), type = EventType.CATALOG_REBUILT))
                summarize {
                    it.copy(
                        checked = it.checked + 1, catalogs = it.catalogs + 1,
                        discovered = it.discovered + imported.added,
                        doneVaults = it.doneVaults + candidate.vaultId,
                        newestIndexAtMs = maxOf(it.newestIndexAtMs, catalog.createdAtMs),
                    )
                }
                IndexOutcome.Imported
            }
        } catch (e: AppException) {
            if (e.error != AppError.CatalogCorrupted && e.error != AppError.CorruptedData &&
                e.error != AppError.MissingChunk
            ) {
                throw e
            }
            summarize { it.copy(corruptedCatalogs = it.corruptedCatalogs + 1) }
            IndexOutcome.Damaged
        }

        /** The error to report when backups are there but none of the keys open them. */
        suspend fun keyError(): AppError {
            val current = summary()
            // No secret opens a device-bound backup, so a typed one isn't called wrong.
            return if (secret == null || current.locked == current.deviceBound) {
                AppError.VaultLocked
            } else {
                AppError.WrongRecoverySecret
            }
        }

        /**
         * Checks every part of one backup against Telegram and records what was found. A
         * message that isn't in the listing is looked up before it is called missing.
         */
        suspend fun reconcile(
            backup: BackupObjectEntity,
            inventory: Map<Pair<Long, Long>, RemoteDocument>,
        ): RemoteAvailability {
            val parts = database.backup().parts(backup.objectId)
            var result = if (parts.size == backup.partCount) RemoteAvailability.AVAILABLE else RemoteAvailability.MISSING
            for (part in parts) {
                var document = inventory[part.chatId to part.messageId]
                if (document == null) {
                    checkpoint()
                    requireNetwork()
                    document = when (val found = gateway.getDocument(part.chatId, part.messageId)) {
                        is Outcome.Success -> found.value
                        is Outcome.Failure ->
                            if (found.error == AppError.RemoteMessageDeleted) null else throw AppException(found.error)
                    }
                }
                if (document == null) {
                    database.backup().setPartState(backup.objectId, part.partIndex, PartState.MISSING)
                    result = RemoteAvailability.MISSING
                } else if (document.sizeBytes != part.ciphertextSize || document.fileName != part.fileName) {
                    if (result == RemoteAvailability.AVAILABLE) result = RemoteAvailability.CORRUPTED
                } else {
                    val changedId = document.remoteFileId.isNotEmpty() && document.remoteFileId != part.remoteFileId
                    if (part.state == PartState.MISSING || changedId) {
                        database.backup().upsertPart(
                            part.copy(
                                state = PartState.CONFIRMED,
                                remoteFileId = document.remoteFileId.ifEmpty { part.remoteFileId },
                                uniqueId = document.uniqueId.ifEmpty { part.uniqueId },
                            ),
                        )
                    }
                }
            }
            checkpoint()
            repository.setRemoteAvailability(backup.objectId, result)
            return result
        }
    }

    /** The user asked to stop, or a newer run replaced this one. Not a coroutine cancellation. */
    private class CancelRequested : Exception()

    private sealed interface IndexOutcome {
        data object Imported : IndexOutcome
        data object Damaged : IndexOutcome

        /** It needs another passphrase, recovery key or device. */
        data class Locked(val deviceBound: Boolean) : IndexOutcome
    }

    private companion object {
        const val MAX_PAGES = 10_000
    }
}
