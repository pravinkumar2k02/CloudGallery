package app.ptgallery.backup

import android.annotation.SuppressLint
import app.ptgallery.common.backup.BackupSizeLimit
import app.ptgallery.common.backup.ChangeStamp
import app.ptgallery.common.backup.ContentFingerprint
import app.ptgallery.common.backup.DuplicateDecision
import app.ptgallery.common.backup.DuplicateDetector
import app.ptgallery.common.backup.PartPlanner
import app.ptgallery.common.backup.RetryDecision
import app.ptgallery.common.backup.RetryPolicy
import app.ptgallery.common.backup.SizeEligibility
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.io.Hashing
import app.ptgallery.common.io.StreamFingerprint
import app.ptgallery.common.io.hexToBytes
import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.WaitReason
import app.ptgallery.common.telegram.RemoteDocument
import app.ptgallery.common.telegram.RemoteNaming
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.common.telegram.UploadRequest
import app.ptgallery.crypto.ContainerCategory
import app.ptgallery.crypto.ContainerType
import app.ptgallery.crypto.ContainerWriter
import app.ptgallery.crypto.EmbeddedPreview
import app.ptgallery.crypto.PartSpec
import app.ptgallery.crypto.PtgFormat
import app.ptgallery.crypto.RandomSource
import app.ptgallery.crypto.SecureRandomSource
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RemoteFileEntity
import app.ptgallery.data.db.UploadQueueEntity
import app.ptgallery.data.media.MediaSource
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.network.toGatewayNetwork
import app.ptgallery.data.security.ActiveVault
import app.ptgallery.data.security.VaultProvider
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.preview.ThumbnailMaker
import app.ptgallery.preview.ThumbnailStore
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface RunResult {
    /** Nothing more can be done now; [nextRetryAtMs] is set if a back-off is pending. */
    data class Drained(val uploaded: Int, val nextRetryAtMs: Long?) : RunResult
    data class Waiting(val reason: WaitReason, val resumeAtMs: Long? = null) : RunResult
    data class NeedsAttention(val error: AppError) : RunResult
}

data class RunProgress(val completed: Int, val remaining: Int, val currentBytes: Long, val totalBytes: Long)

class EngineConfig(
    val chunkSize: Int = PtgFormat.DEFAULT_CHUNK_BYTES,
    val preferredPartBytes: Long = PartPlanner.PREFERRED_PART_BYTES,
    val authTimeoutMs: Long = 45_000,
    /** Free space that must remain after writing a ciphertext part. */
    val storageHeadroomBytes: Long = 64L * 1024 * 1024,
)

@SuppressLint("UsableSpace") // Deliberately conservative: never relies on the system evicting caches.
/**
 * Drains the upload queue: fingerprint, de-duplicate, encrypt one part at a time into private
 * storage, upload it under supervision, record the server's reference, verify, and only then
 * mark the item backed up. All progress is in the database, so any interruption (including
 * process death) resumes at the last confirmed part.
 */
class BackupEngine(
    private val database: PtgDatabase,
    private val repository: BackupRepository,
    private val gateway: TelegramGateway,
    private val vaults: VaultProvider,
    private val media: MediaSource,
    private val network: NetworkStatusProvider,
    private val supervisor: UploadSupervisor,
    private val catalogSync: CatalogSync,
    private val settings: SettingsStore,
    private val outgoingDirectory: File,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long,
    private val thumbnails: ThumbnailStore,
    private val thumbnailMaker: ThumbnailMaker,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val config: EngineConfig = EngineConfig(),
    private val random: RandomSource = SecureRandomSource,
    private val writer: ContainerWriter = ContainerWriter(random),
    private val usableSpace: (File) -> Long = { it.usableSpace },
) {
    private sealed interface ItemOutcome {
        data object Uploaded : ItemOutcome
        data object Settled : ItemOutcome
        data object Withdrawn : ItemOutcome
        data class Blocked(val reason: WaitReason) : ItemOutcome
        data class Failed(val error: AppError) : ItemOutcome
    }

    private val mutex = Mutex()
    private val mutableRunning = MutableStateFlow(false)

    /** While true, the upload supervisor alone controls the Telegram client's network. */
    val isRunning: StateFlow<Boolean> = mutableRunning.asStateFlow()

    suspend fun run(userRequested: Boolean = false, onProgress: suspend (RunProgress) -> Unit = {}): RunResult =
        mutex.withLock {
            mutableRunning.value = true
            try {
                withContext(io) { runLocked(userRequested, onProgress) }
            } finally {
                mutableRunning.value = false
            }
        }

    private suspend fun runLocked(userRequested: Boolean, onProgress: suspend (RunProgress) -> Unit): RunResult {
        repository.recoverInterrupted()
        val start = settings.current()
        if (!start.cloudBackupEnabled) return RunResult.NeedsAttention(AppError.VaultLocked)
        val hasWork = database.queue().runnableCount() > 0
        if (!hasWork && !start.catalogDirty) return RunResult.Drained(0, null)

        if (start.floodWaitUntilMs > clock()) {
            repository.markAllWaiting(WaitReason.FLOOD_WAIT)
            return RunResult.Waiting(WaitReason.FLOOD_WAIT, start.floodWaitUntilMs)
        }

        // Checked before the Telegram client is allowed onto the network at all.
        val anyUserInitiated = userRequested || database.queue().all().any {
            it.userInitiated && it.status != BackupStatus.PAUSED && it.status != BackupStatus.DISCOVERED
        }
        supervisor.blockingReason(start, anyUserInitiated, 0, 0)?.let { reason ->
            repository.markAllWaiting(reason)
            return RunResult.Waiting(reason)
        }

        val vault = try {
            vaults.activeVault()
        } catch (e: AppException) {
            repository.markAllWaiting(WaitReason.ENCRYPTION_NOT_SET_UP)
            return RunResult.NeedsAttention(e.error)
        }
        try {
            val chatId = when (val prepared = prepareDestination()) {
                is Outcome.Success -> prepared.value
                is Outcome.Failure -> {
                    if (prepared.error == AppError.TelegramAuthExpired) {
                        repository.markAllWaiting(WaitReason.NOT_SIGNED_IN)
                    }
                    if (prepared.error is AppError.FloodWait) return floodWait(prepared.error)
                    return if (prepared.error.retryable) {
                        RunResult.Waiting(WaitReason.NO_INTERNET)
                    } else {
                        RunResult.NeedsAttention(prepared.error)
                    }
                }
            }
            return drain(vault, chatId, anyUserInitiated, onProgress)
        } finally {
            vault.key.close()
        }
    }

    private suspend fun prepareDestination(): Outcome<Long> {
        gateway.setNetwork(network.current().toGatewayNetwork())
        gateway.start()
        val state = withTimeoutOrNull(config.authTimeoutMs) {
            gateway.authState.first {
                it != TelegramAuthState.Initializing && it != TelegramAuthState.LoggingOut
            }
        } ?: return Outcome.Failure(AppError.NoInternet)
        if (state == TelegramAuthState.NeedsApiCredentials) return Outcome.Failure(AppError.ApiConfigurationMissing)
        if (state !is TelegramAuthState.Authorized) return Outcome.Failure(AppError.TelegramAuthExpired)

        var chatId = settings.current().destinationChatId
        if (chatId == 0L) {
            when (val saved = gateway.savedMessages()) {
                is Outcome.Failure -> return saved
                is Outcome.Success -> {
                    chatId = saved.value.chatId
                    settings.update {
                        it.copy(destinationChatId = chatId, destinationTitle = saved.value.title, destinationIsSavedMessages = true)
                    }
                }
            }
        }
        return when (val safe = gateway.isSafeDestination(chatId)) {
            is Outcome.Failure -> safe
            is Outcome.Success -> if (safe.value) Outcome.Success(chatId) else Outcome.Failure(AppError.UnsafeDestination)
        }
    }

    private suspend fun drain(
        vault: ActiveVault,
        chatId: Long,
        anyUserInitiated: Boolean,
        onProgress: suspend (RunProgress) -> Unit,
    ): RunResult {
        var uploaded = 0
        var itemBlock: WaitReason? = null
        val skipped = HashSet<String>()
        while (skipped.size < MAX_SKIPPED) {
            currentCoroutineContext().ensureActive()
            if (settings.current().queuePaused) {
                repository.markAllWaiting(WaitReason.USER_PAUSED)
                return RunResult.Waiting(WaitReason.USER_PAUSED)
            }
            // Before the next file is read and encrypted, not only before it's sent.
            if (supervisor.closedOut(settings.current())) {
                repository.markAllWaiting(WaitReason.APP_CLOSED)
                return RunResult.Waiting(WaitReason.APP_CLOSED)
            }
            val entry = database.queue().nextEligible(clock(), skipped.toList()) ?: break
            val remaining = database.queue().runnableCount()
            val outcome = guarded { processItem(entry, vault, chatId) { done, total -> onProgress(RunProgress(uploaded, remaining, done, total)) } }
            when (outcome) {
                ItemOutcome.Uploaded -> uploaded++
                ItemOutcome.Settled -> Unit
                ItemOutcome.Withdrawn -> skipped += entry.mediaKey
                is ItemOutcome.Blocked -> {
                    skipped += entry.mediaKey
                    repository.transition(entry.mediaKey, outcome.reason.status(), waitReason = outcome.reason)
                    repository.record(EventType.ITEM_WAITING, entry.objectId, outcome.reason.name)
                    if (outcome.reason !in PER_ITEM_REASONS) {
                        repository.markAllWaiting(outcome.reason)
                        return RunResult.Waiting(outcome.reason)
                    }
                    if (outcome.reason != WaitReason.MANUAL_MODE) itemBlock = outcome.reason
                }

                is ItemOutcome.Failed -> {
                    skipped += entry.mediaKey
                    handleFailure(entry, outcome.error)?.let { return it }
                }
            }
        }

        if (settings.current().catalogDirty) {
            when (val result = catalogSync.sync(chatId, vault, anyUserInitiated)) {
                is SupervisedResult.Interrupted -> return RunResult.Waiting(result.reason)
                is SupervisedResult.Failed -> {
                    if (result.error is AppError.FloodWait) return floodWait(result.error)
                    if (result.error == AppError.TelegramAuthExpired) return RunResult.NeedsAttention(result.error)
                    return RunResult.Drained(uploaded, clock() + retryPolicy.backoffDelayMs(1))
                }

                else -> Unit
            }
        }
        itemBlock?.let { return RunResult.Waiting(it) }
        return RunResult.Drained(uploaded, database.queue().nextRetryAt(clock()))
    }

    private suspend fun guarded(block: suspend () -> ItemOutcome): ItemOutcome = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: AppException) {
        ItemOutcome.Failed(e.error)
    } catch (_: SecurityException) {
        ItemOutcome.Failed(AppError.MediaPermissionRevoked)
    } catch (_: IOException) {
        ItemOutcome.Failed(AppError.MediaUnreadable)
    } catch (_: GeneralSecurityException) {
        ItemOutcome.Failed(AppError.EncryptionFailed)
    } catch (e: RuntimeException) {
        ItemOutcome.Failed(AppError.Unexpected(e.javaClass.simpleName))
    }

    private suspend fun floodWait(error: AppError): RunResult {
        val decision = retryPolicy.decide(error, 1) as RetryDecision.GlobalFloodWait
        val until = clock() + decision.delayMs
        settings.update { it.copy(floodWaitUntilMs = until) }
        repository.markAllWaiting(WaitReason.FLOOD_WAIT)
        repository.record(EventType.FLOOD_WAIT, code = error.code)
        return RunResult.Waiting(WaitReason.FLOOD_WAIT, until)
    }

    /** @return a result if the whole run must stop. */
    private suspend fun handleFailure(entry: UploadQueueEntity, error: AppError): RunResult? {
        if (error == AppError.MediaModified) discardPlan(entry.mediaKey)
        if (error == AppError.KeystoreKeyInvalidated || error == AppError.VaultLocked) {
            repository.transition(entry.mediaKey, BackupStatus.WAITING_FOR_CONDITIONS, WaitReason.ENCRYPTION_NOT_SET_UP, error.code)
            return RunResult.NeedsAttention(error)
        }
        val attempt = (database.queue().get(entry.mediaKey)?.attemptCount ?: entry.attemptCount) + 1
        repository.record(EventType.ITEM_FAILED, database.queue().get(entry.mediaKey)?.objectId, error.code)
        return when (val decision = retryPolicy.decide(error, attempt)) {
            is RetryDecision.RetryAfter -> {
                repository.transition(
                    entry.mediaKey, BackupStatus.FAILED_RETRYABLE, WaitReason.RETRY_BACKOFF, error.code,
                    attempt, clock() + decision.delayMs,
                )
                null
            }

            is RetryDecision.GlobalFloodWait -> {
                repository.transition(
                    entry.mediaKey, BackupStatus.FAILED_RETRYABLE, WaitReason.FLOOD_WAIT, error.code,
                    attempt, clock() + decision.delayMs,
                )
                floodWait(error)
            }

            RetryDecision.GiveUp -> {
                repository.transition(
                    entry.mediaKey, BackupStatus.FAILED_PERMANENTLY, errorCode = error.code, attemptCount = attempt,
                )
                null
            }

            RetryDecision.RequireSignIn -> {
                repository.transition(entry.mediaKey, BackupStatus.WAITING_FOR_CONDITIONS, WaitReason.NOT_SIGNED_IN, error.code)
                repository.markAllWaiting(WaitReason.NOT_SIGNED_IN)
                RunResult.NeedsAttention(AppError.TelegramAuthExpired)
            }
        }
    }

    private suspend fun processItem(
        entry: UploadQueueEntity,
        vault: ActiveVault,
        chatId: Long,
        onBytes: suspend (Long, Long) -> Unit,
    ): ItemOutcome {
        val key = entry.mediaKey
        val item = database.localMedia().get(key)
        if (item == null || item.excluded) {
            database.queue().delete(key)
            return ItemOutcome.Settled
        }
        if (item.availability != LocalAvailability.AVAILABLE) return ItemOutcome.Failed(AppError.MediaRemoved)
        // A size that couldn't be determined is never uploaded without the user knowing.
        if (item.sizeBytes <= 0) {
            repository.skipForSize(key, SizeEligibility.UNKNOWN_SIZE)
            return ItemOutcome.Settled
        }
        supervisor.blockingReason(settings.current(), entry.userInitiated, item.sizeBytes, 0)
            ?.let { return ItemOutcome.Blocked(it) }
        if (!repository.transition(key, BackupStatus.ENCRYPTING)) return ItemOutcome.Withdrawn

        val target = when (val plan = plan(item, vault, chatId)) {
            is Plan.AlreadyStored -> {
                repository.markBackedUp(key, plan.objectId)
                repository.record(EventType.ITEM_LINKED, plan.objectId)
                return ItemOutcome.Settled
            }

            is Plan.Skip -> {
                repository.skipForSize(key, plan.eligibility)
                return ItemOutcome.Settled
            }

            is Plan.Upload -> plan.target
        }
        if (!repository.transition(key, BackupStatus.ENCRYPTING, objectId = target.objectId)) return ItemOutcome.Withdrawn
        uploadParts(entry, item, target, vault, chatId, onBytes)?.let { return it }
        return verifyAndComplete(key, target)
    }

    private sealed interface Plan {
        data class AlreadyStored(val objectId: String) : Plan
        data class Upload(val target: BackupObjectEntity) : Plan

        /** Not allowed by the size limit as it stands now, checked just before encryption. */
        data class Skip(val eligibility: SizeEligibility) : Plan
    }

    private suspend fun sizeAllows(sizeBytes: Long): SizeEligibility =
        BackupSizeLimit.evaluate(sizeBytes, settings.current().maxBackupFileBytes)

    private suspend fun uploadIfAllowed(target: BackupObjectEntity): Plan {
        val eligibility = sizeAllows(target.plaintextSize)
        return if (eligibility == SizeEligibility.ELIGIBLE) Plan.Upload(target) else Plan.Skip(eligibility)
    }

    /** Decides what, if anything, must be uploaded, reusing a half-finished object when safe. */
    private suspend fun plan(item: LocalMediaEntity, vault: ActiveVault, chatId: Long): Plan {
        val backup = database.backup()
        val vaultId = vault.key.id.toHex()
        val stamp = currentStamp(item)
        var pending = backup.objectsForMedia(item.mediaKey).firstOrNull { it.state == ObjectState.PENDING }
        if (pending != null && (pending.vaultId != vaultId || pending.chatId != chatId)) {
            abandon(pending)
            pending = null
        }
        if (pending != null && item.fingerprintStamp == stamp.encode() && item.contentSha256 == pending.plaintextSha256) {
            return uploadIfAllowed(pending)
        }

        val partSize = pending?.partPlaintextSize ?: planPartSize(settings.current())
        val (print, redacted) = fingerprint(item, partSize)
        // Hashing takes time; make sure the file stayed the same while it was read.
        if (currentStamp(item) != stamp) throw AppException(AppError.MediaModified)
        database.localMedia().setFingerprint(item.mediaKey, print.sha256, stamp.encode())

        if (pending != null) {
            if (pending.plaintextSha256 == print.sha256) return uploadIfAllowed(pending)
            abandon(pending)
        }
        val content = ContentFingerprint(print.sizeBytes, print.sha256)
        val latest = item.backupObjectId?.let { backup.getObject(it) }
            ?.takeIf { it.state == ObjectState.COMPLETE && it.vaultId == vaultId }
        // A backup that Telegram no longer holds doesn't count as an existing copy.
        val own = latest?.takeIf { it.remoteAvailability.isUsable }
        val same = backup.findCompleteByHash(print.sha256, vaultId)
        return when (val decision = DuplicateDetector.decide(content, own?.known(), same?.known())) {
            // Linking to a stored copy uploads nothing, so the size limit doesn't apply.
            DuplicateDecision.Unchanged -> Plan.AlreadyStored(own!!.objectId)
            is DuplicateDecision.LinkExisting -> Plan.AlreadyStored(decision.objectId)
            is DuplicateDecision.UploadNew -> {
                val eligibility = sizeAllows(print.sizeBytes)
                if (eligibility != SizeEligibility.ELIGIBLE) return Plan.Skip(eligibility)
                // A replacement for a lost backup continues its version history.
                val replaced = latest?.takeIf { own == null }
                val albumId = repository.albumIdFor(item)
                val created = BackupObjectEntity(
                    objectId = random.nextBytes(PtgFormat.ID_BYTES).toHex(),
                    vaultId = vaultId,
                    mediaKey = item.mediaKey,
                    version = replaced?.let { it.version + 1 } ?: decision.version,
                    previousObjectId = replaced?.objectId ?: decision.previousObjectId,
                    kind = item.kind,
                    plaintextSize = print.sizeBytes,
                    plaintextSha256 = print.sha256,
                    chunkSize = config.chunkSize,
                    partPlaintextSize = partSize,
                    partCount = PartPlanner.partCount(print.sizeBytes, partSize),
                    segmentSha256 = print.segmentSha256.joinToString(","),
                    chatId = chatId,
                    metadataJson = item.toMetadata(redacted, albumId).toJson(),
                    state = ObjectState.PENDING,
                    createdAtMs = clock(),
                    completedAtMs = null,
                )
                backup.upsertObject(created)
                Plan.Upload(created)
            }
        }
    }

    private suspend fun currentStamp(item: LocalMediaEntity): ChangeStamp =
        media.stamp(item.uri, item.origin) ?: throw AppException(AppError.MediaRemoved)

    private suspend fun fingerprint(item: LocalMediaEntity, partSize: Long): Pair<StreamFingerprint, Boolean> {
        val context = currentCoroutineContext()
        return media.open(item.uri, item.origin).use { opened ->
            Hashing.fingerprint(opened.stream, partSize) { context.ensureActive() } to opened.locationRedacted
        }
    }

    private suspend fun planPartSize(current: AppSettings): Long {
        val preferred = current.partSizeCapBytes.takeIf { it > 0 }
            ?.let { minOf(it, config.preferredPartBytes) } ?: config.preferredPartBytes
        return PartPlanner.partPlaintextSize(
            config.chunkSize, gateway.reportedUploadLimitBytes() ?: Long.MAX_VALUE, preferred,
        )
    }

    private suspend fun abandon(target: BackupObjectEntity) {
        // CleanupWorker later deletes whatever parts of it already reached Telegram.
        database.backup().setObjectState(target.objectId, ObjectState.DELETE_PENDING, null)
    }

    private suspend fun discardPlan(key: String) {
        database.backup().objectsForMedia(key).filter { it.state == ObjectState.PENDING }.forEach { abandon(it) }
        database.localMedia().setFingerprint(key, "", "")
    }

    /** @return null once every part is confirmed. */
    private suspend fun uploadParts(
        entry: UploadQueueEntity,
        item: LocalMediaEntity,
        target: BackupObjectEntity,
        vault: ActiveVault,
        chatId: Long,
        onBytes: suspend (Long, Long) -> Unit,
    ): ItemOutcome? {
        val key = entry.mediaKey
        val total = target.plaintextSize
        for (index in 0 until target.partCount) {
            currentCoroutineContext().ensureActive()
            var record = database.backup().parts(target.objectId).firstOrNull { it.partIndex == index }
            if (record?.state == PartState.CONFIRMED) continue

            // A prepared part may have reached Telegram just before the process died.
            if (record?.state == PartState.PREPARED) {
                val found = findOnServer(chatId, record.fileName)
                if (found != null && found.sizeBytes == record.ciphertextSize) {
                    confirm(record, found)
                    File(outgoingDirectory, record.fileName).delete()
                    continue
                }
            }

            val partLength = PartPlanner.partLength(total, target.partPlaintextSize, index)
            supervisor.blockingReason(settings.current(), entry.userInitiated, item.sizeBytes, partLength)
                ?.let { return ItemOutcome.Blocked(it) }
            if (!repository.transition(key, BackupStatus.ENCRYPTING)) return ItemOutcome.Withdrawn
            val prepared = preparePart(item, target, vault, chatId, index, record)
            record = prepared.second
            if (!repository.transition(key, BackupStatus.UPLOADING)) return ItemOutcome.Withdrawn

            val doneBefore = target.partPlaintextSize * index
            var lastReport = 0L
            val wanted = database.queue().observeStatus(key)
                .map { it != null && it != BackupStatus.PAUSED && it != BackupStatus.DISCOVERED }
                .distinctUntilChanged()
            val result = supervisor.upload(
                UploadRequest(chatId, prepared.first, RemoteNaming.MEDIA_CAPTION),
                item.sizeBytes, entry.userInitiated, wanted,
            ) { sent ->
                val done = doneBefore + partLength * sent / record.ciphertextSize.coerceAtLeast(1)
                if (done - lastReport >= PROGRESS_STEP || sent >= record.ciphertextSize) {
                    lastReport = done
                    database.queue().setProgress(key, done.coerceAtMost(total), total, clock())
                    onBytes(done.coerceAtMost(total), total)
                }
            }
            when (result) {
                is SupervisedResult.Uploaded -> {
                    val document = result.document
                    if (document.fileName != record.fileName || document.sizeBytes != record.ciphertextSize) {
                        gateway.delete(chatId, listOf(document.messageId))
                        return ItemOutcome.Failed(AppError.UploadInterrupted)
                    }
                    confirm(record, document)
                    prepared.first.delete()
                    database.queue().setProgress(key, doneBefore + partLength, total, clock())
                }

                is SupervisedResult.Failed -> {
                    if (result.error is AppError.FileTooLarge) return shrinkParts(key, target)
                    return ItemOutcome.Failed(result.error)
                }

                is SupervisedResult.Interrupted -> return ItemOutcome.Blocked(result.reason)
                SupervisedResult.Withdrawn -> return ItemOutcome.Withdrawn
            }
        }
        return null
    }

    /** Telegram refused the size: plan again with parts half as large. */
    private suspend fun shrinkParts(key: String, target: BackupObjectEntity): ItemOutcome {
        val smaller = target.partPlaintextSize / 2
        if (smaller < config.chunkSize.toLong() * MIN_CHUNKS_PER_PART) {
            return ItemOutcome.Failed(AppError.FileTooLarge(target.partPlaintextSize))
        }
        settings.update { it.copy(partSizeCapBytes = smaller) }
        discardPlan(key)
        return ItemOutcome.Failed(AppError.UploadInterrupted)
    }

    private suspend fun confirm(record: RemoteFileEntity, document: RemoteDocument) {
        database.backup().upsertPart(
            record.copy(
                chatId = document.chatId, messageId = document.messageId, remoteFileId = document.remoteFileId,
                uniqueId = document.uniqueId, state = PartState.CONFIRMED, uploadedAtMs = clock(),
            ),
        )
    }

    /** Looks for an exact earlier attempt among recent documents. Errors propagate: never guess. */
    private suspend fun findOnServer(chatId: Long, fileName: String): RemoteDocument? {
        var cursor = 0L
        repeat(RECENT_PAGES) {
            val page = gateway.listDocuments(chatId, cursor).getOrThrow()
            page.documents.firstOrNull { it.fileName == fileName }?.let { return it }
            if (page.isLast) return null
            cursor = page.nextCursor
        }
        return null
    }

    private suspend fun preparePart(
        item: LocalMediaEntity,
        target: BackupObjectEntity,
        vault: ActiveVault,
        chatId: Long,
        index: Int,
        existing: RemoteFileEntity?,
    ): Pair<File, RemoteFileEntity> {
        val context = currentCoroutineContext()
        outgoingDirectory.mkdirs()
        if (existing?.state == PartState.PREPARED) {
            val file = File(outgoingDirectory, existing.fileName)
            if (file.isFile && file.length() == existing.ciphertextSize &&
                Hashing.sha256Hex(file) { context.ensureActive() } == existing.ciphertextSha256
            ) {
                return file to existing
            }
            file.delete()
        }

        val partLength = PartPlanner.partLength(target.plaintextSize, target.partPlaintextSize, index)
        val required = partLength + partLength / 512 + config.storageHeadroomBytes
        if (usableSpace(outgoingDirectory) < required) throw AppException(AppError.InsufficientStorage(required))

        val name = RemoteNaming.mediaFileName(target.objectId, index, random.nextBytes(8).toHex())
        val file = File(outgoingDirectory, name)
        val spec = PartSpec(
            type = ContainerType.MEDIA_PART,
            category = if (target.kind == MediaKind.PHOTO) ContainerCategory.PHOTO else ContainerCategory.VIDEO,
            objectId = target.objectId.hexToBytes(),
            partIndex = index,
            totalPlaintextSize = target.plaintextSize,
            partPlaintextSize = target.partPlaintextSize,
            chunkSize = target.chunkSize,
        )
        // The first part carries an encrypted thumbnail, so a preview needs only its first bytes.
        val preview = if (index == 0) embeddedPreview(item, target.objectId) else null
        val metadata = target.toCatalogObject(emptyList()).copy(preview = preview).encodeForPart()
        var complete = false
        try {
            val written = media.open(item.uri, item.origin, spec.partOffset).use { opened ->
                file.outputStream().use { output ->
                    val buffered = output.buffered(WRITE_BUFFER)
                    val result = writer.write(
                        spec, vault.key, vault.slots, metadata, opened.stream, buffered,
                        target.segmentSha256.split(",").getOrNull(index)?.takeIf { it.isNotEmpty() },
                    ) { context.ensureActive() }
                    buffered.flush()
                    output.fd.sync()
                    result
                }
            }
            val record = RemoteFileEntity(
                target.objectId, index, chatId, 0, "", "", name, written.ciphertextSize, written.ciphertextSha256,
                PartState.PREPARED, 0,
            )
            database.backup().upsertPart(record)
            complete = true
            return file to record
        } catch (e: IOException) {
            throw AppException(
                if (usableSpace(outgoingDirectory) < required) AppError.InsufficientStorage(required) else AppError.EncryptionFailed,
                e,
            )
        } finally {
            // Nothing partial survives cancellation or failure.
            if (!complete) file.delete()
        }
    }

    /** Best effort: a backup without a thumbnail is still complete and restorable. */
    private suspend fun embeddedPreview(item: LocalMediaEntity, objectId: String): EmbeddedPreview? {
        val thumbnail = thumbnailMaker.fromMedia(item.uri, item.kind, item.mimeType) ?: return null
        if (thumbnail.jpeg.size > EmbeddedPreview.MAX_JPEG_BYTES || !EmbeddedPreview.isJpeg(thumbnail.jpeg)) return null
        thumbnails.put(objectId, thumbnail.jpeg)
        return EmbeddedPreview.of(thumbnail.jpeg, thumbnail.width, thumbnail.height)
    }

    private suspend fun verifyAndComplete(key: String, target: BackupObjectEntity): ItemOutcome {
        if (!repository.transition(key, BackupStatus.VERIFYING)) return ItemOutcome.Withdrawn
        for (part in database.backup().parts(target.objectId)) {
            val document = gateway.getDocument(part.chatId, part.messageId).getOrThrow()
            if (document == null || document.sizeBytes != part.ciphertextSize) {
                database.backup().setPartState(target.objectId, part.partIndex, PartState.MISSING)
                repository.record(EventType.VERIFICATION_FAILED, target.objectId)
                return ItemOutcome.Failed(AppError.UploadInterrupted)
            }
        }
        repository.completeObject(target.objectId)
        repository.markBackedUp(key, target.objectId)
        settings.update { it.copy(lastSuccessfulBackupMs = clock()) }
        repository.record(EventType.ITEM_BACKED_UP, target.objectId, bytes = target.plaintextSize)
        return ItemOutcome.Uploaded
    }

    private companion object {
        const val MAX_SKIPPED = 900
        const val RECENT_PAGES = 3
        const val MIN_CHUNKS_PER_PART = 4
        const val PROGRESS_STEP = 512L * 1024
        const val WRITE_BUFFER = 256 * 1024
        val PER_ITEM_REASONS = setOf(WaitReason.MOBILE_FILE_TOO_LARGE, WaitReason.MOBILE_DAILY_LIMIT, WaitReason.MANUAL_MODE)
    }
}
