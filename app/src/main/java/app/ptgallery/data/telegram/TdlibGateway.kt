package app.ptgallery.data.telegram

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.telegram.BackupDestination
import app.ptgallery.common.telegram.CodeDelivery
import app.ptgallery.common.telegram.DestinationType
import app.ptgallery.common.telegram.DocumentPage
import app.ptgallery.common.telegram.GatewayNetwork
import app.ptgallery.common.telegram.RemoteDocument
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramCredentials
import app.ptgallery.common.telegram.TelegramErrorParser
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.common.telegram.UnsupportedLogin
import app.ptgallery.common.telegram.UploadRequest
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.TdlResult
import dev.g000sha256.tdl.dto.AuthenticationCodeInfo
import dev.g000sha256.tdl.dto.AuthenticationCodeType
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeCall
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeFlashCall
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeFragment
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeMissedCall
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeSms
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeSmsPhrase
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeSmsWord
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeTelegramMessage
import dev.g000sha256.tdl.dto.AuthorizationState
import dev.g000sha256.tdl.dto.AuthorizationStateClosed
import dev.g000sha256.tdl.dto.AuthorizationStateClosing
import dev.g000sha256.tdl.dto.AuthorizationStateLoggingOut
import dev.g000sha256.tdl.dto.AuthorizationStateReady
import dev.g000sha256.tdl.dto.AuthorizationStateWaitCode
import dev.g000sha256.tdl.dto.AuthorizationStateWaitEmailAddress
import dev.g000sha256.tdl.dto.AuthorizationStateWaitEmailCode
import dev.g000sha256.tdl.dto.AuthorizationStateWaitOtherDeviceConfirmation
import dev.g000sha256.tdl.dto.AuthorizationStateWaitPassword
import dev.g000sha256.tdl.dto.AuthorizationStateWaitPhoneNumber
import dev.g000sha256.tdl.dto.AuthorizationStateWaitPremiumPurchase
import dev.g000sha256.tdl.dto.AuthorizationStateWaitRegistration
import dev.g000sha256.tdl.dto.AuthorizationStateWaitTdlibParameters
import dev.g000sha256.tdl.dto.Chat
import dev.g000sha256.tdl.dto.ChatListMain
import dev.g000sha256.tdl.dto.ChatMemberStatusCreator
import dev.g000sha256.tdl.dto.ChatTypeBasicGroup
import dev.g000sha256.tdl.dto.ChatTypeSupergroup
import dev.g000sha256.tdl.dto.EmailAddressAuthenticationCode
import dev.g000sha256.tdl.dto.FormattedText
import dev.g000sha256.tdl.dto.InputDocument
import dev.g000sha256.tdl.dto.InputFileLocal
import dev.g000sha256.tdl.dto.InputMessageDocument
import dev.g000sha256.tdl.dto.Message
import dev.g000sha256.tdl.dto.MessageDocument
import dev.g000sha256.tdl.dto.NetworkTypeMobile
import dev.g000sha256.tdl.dto.NetworkTypeMobileRoaming
import dev.g000sha256.tdl.dto.NetworkTypeNone
import dev.g000sha256.tdl.dto.NetworkTypeOther
import dev.g000sha256.tdl.dto.NetworkTypeWiFi
import dev.g000sha256.tdl.dto.ResendCodeReasonUserRequest
import dev.g000sha256.tdl.dto.SearchMessagesFilterDocument
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class TdlibEnvironment(
    /** Session database; must be app-private and excluded from backup. */
    val databaseDirectory: File,
    val filesDirectory: File,
    val systemLanguageCode: String,
    val deviceModel: String,
    val systemVersion: String,
    val applicationVersion: String,
)

/** Remembers across restarts whether a session existed, to tell "expired" from "never signed in". */
interface SessionMemory {
    suspend fun wasAuthorized(): Boolean
    suspend fun setAuthorized(value: Boolean)
}

/**
 * Production Telegram access through TDLib, signed in as the user (never a bot).
 *
 * TDLib's message database is disabled so that no queue of unsent messages is kept between
 * process restarts: uploads only run while this app is actively supervising them, which is
 * what allows the network policy to be enforced. Native TDLib logging is disabled by the
 * wrapper library.
 */
class TdlibGateway(
    private val environment: TdlibEnvironment,
    private val credentials: suspend () -> TelegramCredentials?,
    private val databaseKey: suspend () -> ByteArray,
    private val memory: SessionMemory,
    private val scope: CoroutineScope,
    private val clientFactory: () -> TdlClient = { TdlClient.create() },
) : TelegramGateway {

    override val isFake: Boolean = false

    private val mutableState = MutableStateFlow<TelegramAuthState>(TelegramAuthState.Initializing)
    override val authState: StateFlow<TelegramAuthState> = mutableState.asStateFlow()

    private val deletions = MutableSharedFlow<Pair<Long, Long>>(extraBufferCapacity = 256)
    override val remoteDeletions: Flow<Pair<Long, Long>> = deletions.asSharedFlow()

    private sealed interface SendResult {
        class Sent(val message: Message) : SendResult
        class Rejected(val failedId: Long, val error: AppError) : SendResult
    }

    private class Session(val client: TdlClient, val scope: CoroutineScope) {
        /** Keyed by the temporary message id; results can arrive before we start waiting. */
        val sends = MutableStateFlow<Map<Long, SendResult>>(emptyMap())
        val uploadedBytes = ConcurrentHashMap<Int, MutableStateFlow<Long>>()

        @Volatile var parametersApplied = false

        val announcer = NetworkAnnouncer { network ->
            withTimeoutOrNull(NETWORK_ACK_TIMEOUT_MS) { client.setNetworkType(networkType(network)) } is TdlResult.Success
        }
    }

    private val lifecycle = Mutex()

    @Volatile private var session: Session? = null
    @Volatile private var network = GatewayNetwork.NONE
    @Volatile private var userId = 0L
    @Volatile private var logoutRequested = false
    @Volatile private var sessionLost = false

    override suspend fun start() = lifecycle.withLock {
        val existing = session
        if (existing != null) {
            // Parameters may have failed for lack of credentials; try again now.
            val state = mutableState.value
            if (state == TelegramAuthState.NeedsApiCredentials || state is TelegramAuthState.Failed) {
                applyParameters(existing)
            }
            return@withLock
        }
        mutableState.value = TelegramAuthState.Initializing
        val job = SupervisorJob(scope.coroutineContext[Job])
        val created = Session(clientFactory(), CoroutineScope(scope.coroutineContext + job))
        session = created
        subscribe(created)
        // The first request starts the client, so the network restriction is sent first.
        sendNetworkType(created)
    }

    /** Update flows do not replay, so every collector subscribes before the first request. */
    private fun subscribe(current: Session) {
        current.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            current.client.authorizationStateUpdates.collect { onAuthorization(current, it.authorizationState) }
        }
        current.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            current.client.messageSendSucceededUpdates.collect { update ->
                current.sends.update { it + (update.oldMessageId to SendResult.Sent(update.message)) }
            }
        }
        current.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            current.client.messageSendFailedUpdates.collect { update ->
                val error = TelegramErrorParser.parse(update.error.code, update.error.message)
                current.sends.update { it + (update.oldMessageId to SendResult.Rejected(update.message.id, error)) }
            }
        }
        current.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            current.client.fileUpdates.collect { update ->
                current.uploadedBytes[update.file.id]?.value = update.file.remote.uploadedSize
            }
        }
        current.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            current.client.deleteMessagesUpdates.filter { it.isPermanent && !it.fromCache }.collect { update ->
                update.messageIds.forEach { deletions.emit(update.chatId to it) }
            }
        }
    }

    private suspend fun onAuthorization(current: Session, state: AuthorizationState) {
        if (current !== session) return
        when (state) {
            is AuthorizationStateWaitTdlibParameters -> applyParameters(current)
            is AuthorizationStateWaitPhoneNumber -> {
                val expired = memory.wasAuthorized() && !logoutRequested
                if (expired) memory.setAuthorized(false)
                mutableState.value =
                    if (expired) TelegramAuthState.SessionExpired else TelegramAuthState.WaitingForPhoneNumber
            }

            is AuthorizationStateWaitCode -> mutableState.value = codeState(state.codeInfo)
            is AuthorizationStateWaitPassword ->
                mutableState.value = TelegramAuthState.WaitingForPassword(state.passwordHint)

            is AuthorizationStateWaitEmailAddress -> mutableState.value = TelegramAuthState.WaitingForEmailAddress
            is AuthorizationStateWaitEmailCode ->
                mutableState.value = TelegramAuthState.WaitingForEmailCode(state.codeInfo.emailAddressPattern)

            is AuthorizationStateWaitOtherDeviceConfirmation ->
                mutableState.value = TelegramAuthState.Unsupported(UnsupportedLogin.OTHER_DEVICE_CONFIRMATION)

            is AuthorizationStateWaitRegistration ->
                mutableState.value = TelegramAuthState.Unsupported(UnsupportedLogin.ACCOUNT_NOT_REGISTERED)

            is AuthorizationStateWaitPremiumPurchase ->
                mutableState.value = TelegramAuthState.Unsupported(UnsupportedLogin.PREMIUM_PURCHASE_REQUIRED)

            is AuthorizationStateReady -> when (val me = current.client.getMe()) {
                is TdlResult.Success -> {
                    userId = me.result.id
                    sessionLost = false
                    memory.setAuthorized(true)
                    mutableState.value = TelegramAuthState.Authorized(me.result.id)
                }

                is TdlResult.Failure ->
                    mutableState.value = TelegramAuthState.Failed(TelegramErrorParser.parse(me.code, me.message))
            }

            is AuthorizationStateLoggingOut -> {
                // A log-out nobody here asked for means the session was revoked.
                if (!logoutRequested && memory.wasAuthorized()) sessionLost = true
                mutableState.value = TelegramAuthState.LoggingOut
            }

            is AuthorizationStateClosing -> Unit
            is AuthorizationStateClosed -> onClosed(current)
        }
    }

    private suspend fun onClosed(closed: Session) {
        lifecycle.withLock { if (session === closed) session = null }
        userId = 0
        val expired = sessionLost
        sessionLost = false
        if (expired || logoutRequested) memory.setAuthorized(false)
        logoutRequested = false
        if (expired) {
            mutableState.value = TelegramAuthState.SessionExpired
        } else {
            scope.launch { start() }
        }
        closed.scope.cancel()
    }

    private suspend fun applyParameters(current: Session) {
        val api = credentials()
        if (api == null || !api.isWellFormed) {
            mutableState.value = TelegramAuthState.NeedsApiCredentials
            return
        }
        environment.databaseDirectory.mkdirs()
        environment.filesDirectory.mkdirs()
        val key = databaseKey()
        val result = current.client.setTdlibParameters(
            useTestDc = false,
            databaseDirectory = environment.databaseDirectory.absolutePath,
            filesDirectory = environment.filesDirectory.absolutePath,
            databaseEncryptionKey = key,
            useFileDatabase = true,
            useChatInfoDatabase = true,
            useMessageDatabase = false,
            useSecretChats = false,
            apiId = api.apiId,
            apiHash = api.apiHash,
            systemLanguageCode = environment.systemLanguageCode,
            deviceModel = environment.deviceModel,
            systemVersion = environment.systemVersion,
            applicationVersion = environment.applicationVersion,
        )
        if (result is TdlResult.Success) {
            current.parametersApplied = true
            // The network may have changed while the parameters were pending.
            sendNetworkType(current)
        } else if (result is TdlResult.Failure) {
            if (result.message.contains("encryption key", ignoreCase = true)) {
                // The session database cannot be opened any more; start a clean one.
                environment.databaseDirectory.deleteRecursively()
                mutableState.value = TelegramAuthState.Failed(AppError.KeystoreKeyInvalidated)
            } else {
                mutableState.value =
                    TelegramAuthState.Failed(TelegramErrorParser.parse(result.code, result.message))
            }
        }
    }

    private fun codeState(info: AuthenticationCodeInfo) = TelegramAuthState.WaitingForCode(
        delivery = delivery(info.type),
        canResend = info.nextType != null,
        resendAfterSeconds = info.timeout,
    )

    private fun delivery(type: AuthenticationCodeType): CodeDelivery = when (type) {
        is AuthenticationCodeTypeTelegramMessage -> CodeDelivery.TELEGRAM_APP
        is AuthenticationCodeTypeSms, is AuthenticationCodeTypeSmsWord, is AuthenticationCodeTypeSmsPhrase -> CodeDelivery.SMS
        is AuthenticationCodeTypeCall -> CodeDelivery.PHONE_CALL
        is AuthenticationCodeTypeFlashCall, is AuthenticationCodeTypeMissedCall -> CodeDelivery.FLASH_CALL
        is AuthenticationCodeTypeFragment -> CodeDelivery.FRAGMENT
        else -> CodeDelivery.OTHER
    }

    /** Runs one request with a timeout, translating TDLib failures to typed errors. */
    private suspend fun <T> request(
        timeoutMs: Long = REQUEST_TIMEOUT_MS,
        block: suspend (TdlClient) -> TdlResult<T>,
    ): Outcome<T> {
        val current = session ?: return Outcome.Failure(AppError.TelegramAuthExpired)
        val result = withTimeoutOrNull(timeoutMs) { block(current.client) }
            ?: return Outcome.Failure(AppError.NoInternet)
        return when (result) {
            is TdlResult.Success -> Outcome.Success(result.result)
            is TdlResult.Failure -> Outcome.Failure(TelegramErrorParser.parse(result.code, result.message))
        }
    }

    private fun <T> Outcome<T>.discard(): Outcome<Unit> = when (this) {
        is Outcome.Success -> Outcome.Success(Unit)
        is Outcome.Failure -> this
    }

    override suspend fun submitPhoneNumber(e164: String) =
        request { it.setAuthenticationPhoneNumber(phoneNumber = e164) }.discard()

    override suspend fun submitCode(code: String) = request { it.checkAuthenticationCode(code = code) }.discard()

    override suspend fun resendCode() =
        request { it.resendAuthenticationCode(reason = ResendCodeReasonUserRequest()) }.discard()

    override suspend fun submitPassword(password: String) =
        request { it.checkAuthenticationPassword(password = password) }.discard()

    override suspend fun submitEmailAddress(email: String) =
        request { it.setAuthenticationEmailAddress(emailAddress = email) }.discard()

    override suspend fun submitEmailCode(code: String) =
        request { it.checkAuthenticationEmailCode(code = EmailAddressAuthenticationCode(code)) }.discard()

    override suspend fun logOut(): Outcome<Unit> {
        logoutRequested = true
        val result = request { it.logOut() }.discard()
        if (result is Outcome.Failure) logoutRequested = false
        return result
    }

    private fun authorized(): Boolean = mutableState.value is TelegramAuthState.Authorized

    override suspend fun savedMessages(): Outcome<BackupDestination> {
        if (!authorized()) return Outcome.Failure(AppError.TelegramAuthExpired)
        return when (val chat = request { it.createPrivateChat(userId = userId, force = false) }) {
            is Outcome.Success ->
                Outcome.Success(BackupDestination(chat.value.id, "Saved Messages", DestinationType.SAVED_MESSAGES))

            is Outcome.Failure -> chat
        }
    }

    override suspend fun eligibleDestinations(): Outcome<List<BackupDestination>> {
        val saved = when (val result = savedMessages()) {
            is Outcome.Success -> result.value
            is Outcome.Failure -> return result
        }
        // loadChats reports "not found" once everything is loaded, which is not a failure here.
        request { it.loadChats(chatList = ChatListMain(), limit = CHAT_SCAN_LIMIT) }
        val chats = when (val result = request { it.getChats(chatList = ChatListMain(), limit = CHAT_SCAN_LIMIT) }) {
            is Outcome.Success -> result.value.chatIds
            is Outcome.Failure -> return result
        }
        val owned = ArrayList<BackupDestination>()
        for (id in chats) {
            if (id == saved.chatId) continue
            val chat = (request { it.getChat(chatId = id) } as? Outcome.Success)?.value ?: continue
            privateOwnedType(chat)?.let { owned += BackupDestination(chat.id, chat.title, it) }
        }
        return Outcome.Success(listOf(saved) + owned)
    }

    /** Non-null only for a chat the user created, with no public name and no other member. */
    private suspend fun privateOwnedType(chat: Chat): DestinationType? {
        when (val type = chat.type) {
            is ChatTypeSupergroup -> {
                val group = (request { it.getSupergroup(supergroupId = type.supergroupId) } as? Outcome.Success)?.value
                    ?: return null
                val isPublic = group.usernames?.activeUsernames?.isNotEmpty() == true
                if (group.status !is ChatMemberStatusCreator || isPublic || group.hasLinkedChat ||
                    group.isDirectMessagesGroup
                ) {
                    return null
                }
                val full = (request { it.getSupergroupFullInfo(supergroupId = type.supergroupId) } as? Outcome.Success)
                    ?.value ?: return null
                if (full.memberCount > 1) return null
                return if (type.isChannel) DestinationType.PRIVATE_CHANNEL else DestinationType.PRIVATE_GROUP
            }

            is ChatTypeBasicGroup -> {
                val group = (request { it.getBasicGroup(basicGroupId = type.basicGroupId) } as? Outcome.Success)?.value
                    ?: return null
                val mine = group.status is ChatMemberStatusCreator && group.isActive && group.memberCount <= 1
                return if (mine) DestinationType.PRIVATE_GROUP else null
            }

            // Chats with other people (including secret chats) are never destinations.
            else -> return null
        }
    }

    override suspend fun isSafeDestination(chatId: Long): Outcome<Boolean> {
        if (!authorized()) return Outcome.Failure(AppError.TelegramAuthExpired)
        if (chatId == userId) return Outcome.Success(true)
        return when (val chat = ensureChat(chatId)) {
            is Outcome.Success -> Outcome.Success(privateOwnedType(chat.value) != null)
            is Outcome.Failure -> chat
        }
    }

    /** TDLib must have loaded a chat before messages in it can be addressed. */
    private suspend fun ensureChat(chatId: Long): Outcome<Chat> {
        val known = request { it.getChat(chatId = chatId) }
        if (known is Outcome.Success) return known
        if (chatId == userId) return request { it.createPrivateChat(userId = userId, force = false) }
        request { it.loadChats(chatList = ChatListMain(), limit = CHAT_SCAN_LIMIT) }
        return request { it.getChat(chatId = chatId) }
    }

    /** TDLib exposes no option or limit type for the maximum upload size. */
    override suspend fun reportedUploadLimitBytes(): Long? = null

    override suspend fun upload(request: UploadRequest, onProgress: (Long) -> Unit): Outcome<RemoteDocument> {
        val current = session
        if (current == null || !authorized()) return Outcome.Failure(AppError.TelegramAuthExpired)
        ensureChat(request.chatId).let { if (it is Outcome.Failure) return it }
        val content = InputMessageDocument(
            document = InputDocument(
                document = InputFileLocal(request.file.absolutePath),
                thumbnail = null,
                disableContentTypeDetection = true,
            ),
            caption = FormattedText(request.caption, emptyArray()),
        )
        // Not cancellable: the temporary id is needed to be able to abort the transfer.
        val queued = withContext(NonCancellable) {
            current.client.sendMessage(chatId = request.chatId, inputMessageContent = content)
        }
        val pending = when (queued) {
            is TdlResult.Success -> queued.result
            is TdlResult.Failure ->
                return Outcome.Failure(TelegramErrorParser.parse(queued.code, queued.message))
        }
        val fileId = (pending.content as? MessageDocument)?.document?.document?.id
        val progress = fileId?.let { current.uploadedBytes.getOrPut(it) { MutableStateFlow(0L) } } ?: MutableStateFlow(0L)
        var settled = false
        try {
            currentCoroutineContext().ensureActive()
            val result = awaitSend(current, pending.id, progress, onProgress)
            return when (result) {
                null -> Outcome.Failure(if (authorized()) AppError.UploadInterrupted else AppError.TelegramAuthExpired)
                is SendResult.Sent -> {
                    settled = true
                    result.message.toRemoteDocument()?.let { Outcome.Success(it) }
                        ?: Outcome.Failure(AppError.UploadInterrupted)
                }

                is SendResult.Rejected -> {
                    settled = true
                    // Remove the failed placeholder from the chat.
                    withContext(NonCancellable) {
                        current.client.deleteMessages(request.chatId, longArrayOf(result.failedId), revoke = true)
                    }
                    Outcome.Failure(result.error)
                }
            }
        } finally {
            fileId?.let(current.uploadedBytes::remove)
            current.sends.update { it - pending.id }
            if (!settled) {
                // Cancelled or stalled: deleting the pending message aborts the upload.
                withContext(NonCancellable) {
                    current.client.deleteMessages(request.chatId, longArrayOf(pending.id), revoke = true)
                }
            }
        }
    }

    /** Waits for the server's verdict; returns null if signed out or no progress for too long. */
    private suspend fun awaitSend(
        current: Session,
        pendingId: Long,
        progress: StateFlow<Long>,
        onProgress: (Long) -> Unit,
    ): SendResult? {
        var seen = 0L
        while (true) {
            val signal = withTimeoutOrNull(STALL_TIMEOUT_MS) {
                combine(current.sends, progress, authState) { sends, bytes, auth ->
                    Triple(sends[pendingId], bytes, auth)
                }.first { (result, bytes, auth) ->
                    result != null || bytes != seen || auth !is TelegramAuthState.Authorized
                }
            } ?: return null
            val (result, bytes, auth) = signal
            if (bytes != seen) {
                seen = bytes
                onProgress(bytes)
            }
            if (result != null) return result
            if (auth !is TelegramAuthState.Authorized) return null
        }
    }

    private fun Message.toRemoteDocument(): RemoteDocument? {
        // A message that is still sending, or failed, is not a stored backup.
        if (sendingState != null) return null
        val document = (content as? MessageDocument)?.document ?: return null
        return RemoteDocument(
            chatId = chatId,
            messageId = id,
            remoteFileId = document.document.remote.id,
            uniqueId = document.document.remote.uniqueId,
            fileName = document.fileName,
            sizeBytes = document.document.size,
            dateSeconds = date.toLong(),
        )
    }

    override suspend fun listDocuments(chatId: Long, cursor: Long): Outcome<DocumentPage> {
        ensureChat(chatId).let { if (it is Outcome.Failure) return it }
        val found = request {
            it.searchChatMessages(
                chatId = chatId, query = "", fromMessageId = cursor, offset = 0, limit = PAGE_SIZE,
                filter = SearchMessagesFilterDocument(),
            )
        }
        return when (found) {
            is Outcome.Success -> Outcome.Success(
                DocumentPage(found.value.messages.mapNotNull { it.toRemoteDocument() }, found.value.nextFromMessageId),
            )

            is Outcome.Failure -> found
        }
    }

    private suspend fun rawMessage(chatId: Long, messageId: Long): Outcome<Message?> {
        ensureChat(chatId).let { if (it is Outcome.Failure) return it }
        val current = session ?: return Outcome.Failure(AppError.TelegramAuthExpired)
        val result = withTimeoutOrNull(REQUEST_TIMEOUT_MS) { current.client.getMessage(chatId, messageId) }
            ?: return Outcome.Failure(AppError.NoInternet)
        return when (result) {
            is TdlResult.Success -> Outcome.Success(result.result)
            is TdlResult.Failure -> if (result.code == 404) {
                Outcome.Success(null)
            } else {
                Outcome.Failure(TelegramErrorParser.parse(result.code, result.message))
            }
        }
    }

    override suspend fun getDocument(chatId: Long, messageId: Long): Outcome<RemoteDocument?> =
        when (val message = rawMessage(chatId, messageId)) {
            is Outcome.Success -> Outcome.Success(message.value?.toRemoteDocument())
            is Outcome.Failure -> message
        }

    /** File ids are only valid within a session, so they are re-read from the message. */
    private suspend fun fileIdOf(document: RemoteDocument): Outcome<Int> =
        when (val message = rawMessage(document.chatId, document.messageId)) {
            is Outcome.Success -> (message.value?.content as? MessageDocument)?.document?.document?.id
                ?.let { Outcome.Success(it) } ?: Outcome.Failure(AppError.RemoteMessageDeleted)

            is Outcome.Failure -> message
        }

    override suspend fun download(document: RemoteDocument, target: File, onProgress: (Long) -> Unit): Outcome<Unit> {
        val fileId = when (val result = fileIdOf(document)) {
            is Outcome.Success -> result.value
            is Outcome.Failure -> return result
        }
        val current = session ?: return Outcome.Failure(AppError.TelegramAuthExpired)
        var finished = false
        try {
            val result = coroutineScope {
                val progress = launch(start = CoroutineStart.UNDISPATCHED) {
                    current.client.fileUpdates.filter { it.file.id == fileId }
                        .collect { onProgress(it.file.local.downloadedSize) }
                }
                try {
                    current.client.downloadFile(fileId, priority = 1, offset = 0, limit = 0, synchronous = true)
                } finally {
                    progress.cancel()
                }
            }
            finished = true
            return when (result) {
                is TdlResult.Failure -> Outcome.Failure(TelegramErrorParser.parse(result.code, result.message))
                is TdlResult.Success -> if (!result.result.local.isDownloadingCompleted) {
                    Outcome.Failure(AppError.NoInternet)
                } else {
                    try {
                        File(result.result.local.path).copyTo(target, overwrite = true)
                        current.client.deleteFile(fileId)
                        Outcome.Success(Unit)
                    } catch (_: IOException) {
                        Outcome.Failure(AppError.InsufficientStorage(document.sizeBytes))
                    }
                }
            }
        } finally {
            if (!finished) {
                withContext(NonCancellable) { current.client.cancelDownloadFile(fileId, onlyIfPending = false) }
            }
        }
    }

    override suspend fun downloadPrefix(document: RemoteDocument, length: Int): Outcome<ByteArray> {
        val fileId = when (val result = fileIdOf(document)) {
            is Outcome.Success -> result.value
            is Outcome.Failure -> return result
        }
        val wanted = minOf(length.toLong(), document.sizeBytes)
        var finished = false
        val downloaded = try {
            request(PREFIX_TIMEOUT_MS) {
                it.downloadFile(fileId, priority = 1, offset = 0, limit = wanted, synchronous = true)
            }.also { finished = it is Outcome.Success }
        } finally {
            // Cancelled, timed out or failed: TDLib mustn't keep downloading in the background.
            if (!finished) {
                withContext(NonCancellable) { session?.client?.cancelDownloadFile(fileId, onlyIfPending = false) }
            }
        }
        return when (downloaded) {
            is Outcome.Failure -> downloaded
            is Outcome.Success -> try {
                val bytes = File(downloaded.value.local.path).inputStream().use { input ->
                    val buffer = ByteArray(wanted.toInt())
                    var read = 0
                    while (read < buffer.size) {
                        val count = input.read(buffer, read, buffer.size - read)
                        if (count < 0) break
                        read += count
                    }
                    buffer.copyOf(read)
                }
                session?.client?.deleteFile(fileId)
                Outcome.Success(bytes)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                Outcome.Failure(AppError.CorruptedData)
            }
        }
    }

    override suspend fun delete(chatId: Long, messageIds: List<Long>): Outcome<Unit> {
        if (messageIds.isEmpty()) return Outcome.Success(Unit)
        ensureChat(chatId).let { if (it is Outcome.Failure) return it }
        for (batch in messageIds.chunked(DELETE_BATCH)) {
            val result = request { it.deleteMessages(chatId, batch.toLongArray(), revoke = true) }
            if (result is Outcome.Failure) return result
        }
        return Outcome.Success(Unit)
    }

    override suspend fun setNetwork(network: GatewayNetwork) {
        this.network = network
        session?.let { sendNetworkType(it) }
    }

    override suspend fun reconnect(network: GatewayNetwork) {
        this.network = network
        session?.let { sendNetworkType(it, again = true) }
    }

    /**
     * Until it has its parameters TDLib holds this request unanswered, so waiting for the reply
     * then would block forever (for example while API credentials are still missing). Once the
     * parameters are in place the reply is awaited, briefly, so that taking the client offline
     * takes effect before a transfer is cancelled.
     */
    private suspend fun sendNetworkType(current: Session, again: Boolean = false) {
        if (current.parametersApplied) {
            current.announcer.announce({ network }, again)
        } else {
            current.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                current.client.setNetworkType(networkType(network))
            }
        }
    }

    private companion object {
        const val REQUEST_TIMEOUT_MS = 45_000L
        const val PREFIX_TIMEOUT_MS = 90_000L
        const val STALL_TIMEOUT_MS = 10 * 60_000L
        const val CHAT_SCAN_LIMIT = 200
        const val PAGE_SIZE = 100
        const val DELETE_BATCH = 100
        const val NETWORK_ACK_TIMEOUT_MS = 3_000L
    }
}

private fun networkType(value: GatewayNetwork) = when (value) {
    GatewayNetwork.NONE -> NetworkTypeNone()
    GatewayNetwork.WIFI -> NetworkTypeWiFi()
    GatewayNetwork.MOBILE -> NetworkTypeMobile()
    GatewayNetwork.MOBILE_ROAMING -> NetworkTypeMobileRoaming()
    GatewayNetwork.OTHER -> NetworkTypeOther()
}
