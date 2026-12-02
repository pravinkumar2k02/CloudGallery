package app.ptgallery.common.telegram

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.Outcome
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

class TelegramCredentials(val apiId: Int, val apiHash: String) {
    val isWellFormed: Boolean get() = apiId > 0 && API_HASH.matches(apiHash)

    // Deliberately not a data class: a generated toString() would leak the hash into logs.
    override fun toString(): String = "TelegramCredentials(redacted)"

    private companion object {
        val API_HASH = Regex("[0-9a-fA-F]{32}")
    }
}

enum class CodeDelivery { TELEGRAM_APP, SMS, PHONE_CALL, FLASH_CALL, FRAGMENT, EMAIL, OTHER }

enum class UnsupportedLogin { ACCOUNT_NOT_REGISTERED, PREMIUM_PURCHASE_REQUIRED, OTHER_DEVICE_CONFIRMATION }

sealed interface TelegramAuthState {
    data object Initializing : TelegramAuthState
    data object NeedsApiCredentials : TelegramAuthState
    data object WaitingForPhoneNumber : TelegramAuthState
    data class WaitingForCode(
        val delivery: CodeDelivery,
        val canResend: Boolean,
        /** Seconds the server asks to wait before a resend. */
        val resendAfterSeconds: Int,
    ) : TelegramAuthState

    data class WaitingForPassword(val hint: String) : TelegramAuthState
    data object WaitingForEmailAddress : TelegramAuthState
    data class WaitingForEmailCode(val emailPattern: String) : TelegramAuthState
    data class Authorized(val userId: Long) : TelegramAuthState
    data class Unsupported(val reason: UnsupportedLogin) : TelegramAuthState
    data object LoggingOut : TelegramAuthState

    /** Telegram revoked a session that had been authorized (terminated elsewhere, expired, banned). */
    data object SessionExpired : TelegramAuthState
    data class Failed(val error: AppError) : TelegramAuthState
}

/**
 * What to show for [live]. The client is only started once it's needed, so until then it
 * reports [TelegramAuthState.Initializing] even though nothing is connecting. Someone who
 * signed in before is left on that state, because the client is about to restore the session.
 */
fun displayedAuthState(live: TelegramAuthState, signedInBefore: Boolean, hasCredentials: () -> Boolean): TelegramAuthState =
    when {
        live != TelegramAuthState.Initializing || signedInBefore -> live
        hasCredentials() -> TelegramAuthState.WaitingForPhoneNumber
        else -> TelegramAuthState.NeedsApiCredentials
    }

enum class DestinationType { SAVED_MESSAGES, PRIVATE_CHANNEL, PRIVATE_GROUP }

data class BackupDestination(val chatId: Long, val title: String, val type: DestinationType)

data class RemoteDocument(
    val chatId: Long,
    val messageId: Long,
    val remoteFileId: String,
    val uniqueId: String,
    val fileName: String,
    val sizeBytes: Long,
    val dateSeconds: Long,
)

data class DocumentPage(val documents: List<RemoteDocument>, val nextCursor: Long) {
    val isLast: Boolean get() = nextCursor == 0L
}

/** [file] must already contain ciphertext only, and be named exactly as it should appear remotely. */
data class UploadRequest(val chatId: Long, val file: File, val caption: String)

enum class GatewayNetwork { NONE, WIFI, MOBILE, MOBILE_ROAMING, OTHER }

/**
 * The only door to Telegram. Production uses TDLib; tests and the clearly labelled debug-only
 * fake mode use deterministic implementations. Nothing above this interface may know which.
 */
interface TelegramGateway {
    val isFake: Boolean
    val authState: StateFlow<TelegramAuthState>

    /** Message ids that Telegram reports as permanently deleted, as (chatId, messageId). */
    val remoteDeletions: Flow<Pair<Long, Long>>

    /** Creates the client (if needed) and applies credentials. Safe to call repeatedly. */
    suspend fun start()

    suspend fun submitPhoneNumber(e164: String): Outcome<Unit>
    suspend fun submitCode(code: String): Outcome<Unit>
    suspend fun resendCode(): Outcome<Unit>
    suspend fun submitPassword(password: String): Outcome<Unit>
    suspend fun submitEmailAddress(email: String): Outcome<Unit>
    suspend fun submitEmailCode(code: String): Outcome<Unit>
    suspend fun logOut(): Outcome<Unit>

    suspend fun savedMessages(): Outcome<BackupDestination>

    /** Saved Messages plus private chats the user created and is the only member of. */
    suspend fun eligibleDestinations(): Outcome<List<BackupDestination>>

    /** Re-checked before every upload run so a chat that became public is never written to. */
    suspend fun isSafeDestination(chatId: Long): Outcome<Boolean>

    /**
     * Largest document the client reports this account may upload, or null when the client
     * exposes no such value. No limit is ever guessed: callers then rely on their own part
     * size and shrink it if the server rejects a file as too large.
     */
    suspend fun reportedUploadLimitBytes(): Long?

    /**
     * Returns only after Telegram's server has confirmed the message. Cancelling the calling
     * coroutine must abort the transfer.
     */
    suspend fun upload(request: UploadRequest, onProgress: (Long) -> Unit): Outcome<RemoteDocument>

    suspend fun listDocuments(chatId: Long, cursor: Long): Outcome<DocumentPage>

    /** Null means the message no longer exists. */
    suspend fun getDocument(chatId: Long, messageId: Long): Outcome<RemoteDocument?>

    suspend fun download(document: RemoteDocument, target: File, onProgress: (Long) -> Unit): Outcome<Unit>

    /** First [length] bytes (or the whole file if shorter); used by the recovery scan. */
    suspend fun downloadPrefix(document: RemoteDocument, length: Int): Outcome<ByteArray>

    suspend fun delete(chatId: Long, messageIds: List<Long>): Outcome<Unit>

    /** Tells the client which network it may use. NONE stops all Telegram traffic immediately. */
    suspend fun setNetwork(network: GatewayNetwork)

    /** The device moved to another network: connections are reopened even if its kind is the same. */
    suspend fun reconnect(network: GatewayNetwork) = setNetwork(network)
}
