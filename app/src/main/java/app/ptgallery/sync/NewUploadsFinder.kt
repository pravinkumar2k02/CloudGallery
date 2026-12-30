package app.ptgallery.sync

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.toHex
import app.ptgallery.common.telegram.RemoteDocument
import app.ptgallery.common.telegram.RemoteNaming
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.network.NetworkLeases
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.network.toGatewayNetwork
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.preview.ThumbnailStore
import app.ptgallery.restore.RebuiltObject
import app.ptgallery.restore.RemoteCatalogService
import app.ptgallery.restore.RestoreEngine
import app.ptgallery.restore.VaultCache
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/** Why a look for new uploads did not happen. */
enum class UploadsSkipped { OFF, NOT_SET_UP, NOT_SIGNED_IN, TOO_SOON, FLOOD_WAIT, BUSY, NETWORK_NOT_ALLOWED }

/** What one look for new uploads came to. */
sealed interface UploadsCheck {
    /**
     * The chat was read. [imported] files are new in the index; [unfinished] others have only some
     * of their parts in the chat so far (an upload that is still under way).
     */
    data class Looked(val imported: Int, val unfinished: Int) : UploadsCheck

    data class Skipped(val reason: UploadsSkipped) : UploadsCheck

    /** Stopped part way; the next look starts from the same place. */
    data class Failed(val error: AppError) : UploadsCheck
}

/**
 * Finds files that were added to the backup chat by something other than this phone, normally the
 * Windows program's upload, and lists them here without a recovery scan.
 *
 * Such an upload sends encrypted parts only: no new index. Each part starts with a header holding
 * the key slots, so this phone's own key opens it with no passphrase. The look is small and safe to
 * repeat: it reads only chat messages newer than the last look (the first look reads them all),
 * opens one part of each object this phone does not know yet, and adds the objects whose parts are
 * all there. What was added is also put into the next index this phone publishes.
 *
 * A look that fails part way changes nothing that matters: it is simply repeated.
 */
class NewUploadsFinder(
    private val database: PtgDatabase,
    private val gateway: TelegramGateway,
    private val catalogs: RemoteCatalogService,
    private val restore: RestoreEngine,
    private val network: NetworkStatusProvider,
    private val settings: SettingsStore,
    private val leases: NetworkLeases,
    private val thumbnails: ThumbnailStore,
    private val clock: () -> Long,
    /** True while this phone is itself uploading: its half-finished objects must be left alone. */
    private val uploading: () -> Boolean = { false },
    private val authTimeoutMs: Long = 30_000,
    private val minimumGapMs: Long = MINIMUM_GAP_MS,
) {
    private val looking = Mutex()

    /** Objects found with some parts missing: how many parts were there, so an unchanged one is not read again. */
    private val unfinished = HashMap<String, Int>()

    /** @param force ignore the pause between looks (the user asked). */
    suspend fun check(force: Boolean = false): UploadsCheck {
        if (!looking.tryLock()) return UploadsCheck.Skipped(UploadsSkipped.BUSY)
        return try {
            leases.hold(false) { look(force) }
        } finally {
            looking.unlock()
        }
    }

    private suspend fun look(force: Boolean): UploadsCheck {
        val now = clock()
        val current = settings.current()
        when {
            !current.findNewUploads -> return UploadsCheck.Skipped(UploadsSkipped.OFF)
            !current.cloudBackupEnabled || !(current.telegramWasAuthorized || gateway.isFake) ->
                return UploadsCheck.Skipped(UploadsSkipped.NOT_SET_UP)
            current.floodWaitUntilMs > now -> return UploadsCheck.Skipped(UploadsSkipped.FLOOD_WAIT)
            uploading() -> return UploadsCheck.Skipped(UploadsSkipped.BUSY)
            !force && now - current.lastUploadsCheckMs < minimumGapMs -> return UploadsCheck.Skipped(UploadsSkipped.TOO_SOON)
        }
        if (restore.requireNetwork(false) != null) return UploadsCheck.Skipped(UploadsSkipped.NETWORK_NOT_ALLOWED)
        settings.update { it.copy(lastUploadsCheckMs = now) }
        return try {
            read(now)
        } catch (e: AppException) {
            val error = e.error
            if (error is AppError.FloodWait) {
                val until = now + (error.seconds.coerceAtLeast(1) + 1) * 1000L
                settings.update { it.copy(floodWaitUntilMs = until) }
            }
            UploadsCheck.Failed(error)
        } catch (_: IOException) {
            UploadsCheck.Failed(AppError.NoInternet)
        }
    }

    private suspend fun read(now: Long): UploadsCheck {
        gateway.start()
        val auth = withTimeoutOrNull(authTimeoutMs) {
            gateway.authState.first { it != TelegramAuthState.Initializing && it != TelegramAuthState.LoggingOut }
        }
        if (auth !is TelegramAuthState.Authorized) return UploadsCheck.Skipped(UploadsSkipped.NOT_SIGNED_IN)
        gateway.setNetwork(network.current().toGatewayNetwork())

        val current = settings.current()
        val chat = current.destinationChatId.takeIf { it != 0L } ?: gateway.savedMessages().getOrThrow().chatId
        val seenUpTo = if (current.uploadsSeenChatId == chat) current.uploadsSeenMessageId else 0L

        // Newest first, down to the message the last look ended at.
        val fresh = ArrayList<RemoteDocument>()
        var newest = 0L
        var cursor = 0L
        var pages = 0
        do {
            restore.requireNetwork(false)?.let { throw AppException(it) }
            val page = gateway.listDocuments(chat, cursor).getOrThrow()
            if (newest == 0L) newest = page.documents.maxOfOrNull { it.messageId } ?: 0L
            var reached = false
            for (document in page.documents) {
                if (document.messageId <= seenUpTo) reached = true else fresh += document
            }
            cursor = page.nextCursor
        } while (!page.isLast && !reached && ++pages < MAX_PAGES)

        val parts = HashMap<String, HashMap<Int, RemoteDocument>>()
        for (document in fresh.sortedByDescending { it.messageId }) {
            val parsed = RemoteNaming.parse(document.fileName) as? RemoteNaming.Parsed.MediaPart ?: continue
            // Newest first: a later upload of the same part replaces an older attempt.
            parts.getOrPut(parsed.objectId) { HashMap() }.putIfAbsent(parsed.partIndex, document)
        }
        val known = database.backup().allObjects().mapTo(HashSet()) { it.objectId }
        val gone = database.tombstones().all().mapTo(HashSet()) { it.objectId }
        val strangers = parts.filterKeys { it !in known && it !in gone }

        var imported = 0
        var waiting = 0
        // The oldest message of an object that may still get more parts: the next look must read from there.
        var pin = Long.MAX_VALUE
        VaultCache().use { cache ->
            for ((objectId, documents) in strangers.entries.sortedByDescending { entry -> entry.value.values.maxOf { it.messageId } }) {
                if (uploading()) return UploadsCheck.Skipped(UploadsSkipped.BUSY)
                val oldest = documents.values.minOf { it.messageId }
                if (unfinished[objectId] == documents.size) {
                    waiting++
                    if (!abandoned(documents, now)) pin = minOf(pin, oldest)
                    continue
                }
                try {
                    // The phone's own key opens it; no secret is asked for.
                    when (val rebuilt = catalogs.rebuildFromParts(objectId, documents) { catalogs.vaultFor(it, null, cache) }) {
                        is RebuiltObject.Incomplete -> {
                            unfinished[objectId] = documents.size
                            waiting++
                            if (!abandoned(documents, now)) pin = minOf(pin, oldest)
                        }

                        is RebuiltObject.Complete -> {
                            unfinished.remove(objectId)
                            val entry = rebuilt.entry
                            if (catalogs.importDiscovered(entry, rebuilt.header.vaultId.toHex(), entry.parts.first().chatId)) {
                                rebuilt.described.preview?.decode()?.let { thumbnails.put(objectId, it) }
                                imported++
                            }
                        }
                    }
                } catch (e: AppException) {
                    when (e.error) {
                        // Another backup's file, a device-bound one, or damaged: not for this phone to list.
                        // A recovery scan reports these, with the reason.
                        AppError.VaultLocked, AppError.WrongRecoverySecret, AppError.CorruptedData, AppError.CatalogCorrupted,
                        AppError.RemoteMessageDeleted, AppError.MissingChunk, is AppError.UnsupportedFormat,
                        -> Unit

                        else -> throw e
                    }
                }
            }
        }
        if (imported > 0) catalogs.markCatalogDirty()
        // Never past something that is still arriving; never backwards.
        val covered = maxOf(seenUpTo, if (pin == Long.MAX_VALUE) newest else minOf(newest, pin - 1))
        settings.update { it.copy(uploadsSeenChatId = chat, uploadsSeenMessageId = covered) }
        return UploadsCheck.Looked(imported, waiting)
    }

    /** Parts that have stopped arriving: whatever is missing is not coming, so the look need not wait for it. */
    private fun abandoned(documents: Map<Int, RemoteDocument>, now: Long): Boolean =
        now - documents.values.maxOf { it.dateSeconds } * 1000L > ABANDONED_AFTER_MS

    companion object {
        /** The least time between two looks, unless the user asks: it only stops two callers from looking at once. */
        const val MINIMUM_GAP_MS = 10_000L

        /** An object whose newest part is older than this and still lacks parts is given up on. */
        const val ABANDONED_AFTER_MS = 24 * 60 * 60 * 1000L

        /** A chat of a hundred thousand files, at a hundred to a page. */
        private const val MAX_PAGES = 1_000
    }
}
