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
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.common.telegram.UploadRequest
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * DEVELOPMENT AND TEST ONLY. This source set is not compiled into release builds.
 *
 * Nothing leaves the device: "uploads" are copied into a private folder. Sign-in accepts any
 * number: code 12345 is correct, 00000 is expired, anything else invalid. A number ending
 * in 2 also needs the password "fake-password"; one ending in 429 triggers a flood wait.
 */
class FakeTelegramGateway(
    private val storage: File,
    startAuthorized: Boolean = false,
    private val clock: () -> Long = System::currentTimeMillis,
) : TelegramGateway {

    /** Deterministic failure injection for tests. */
    class Faults {
        /** Consumed one per upload: an error fails that upload, null lets it succeed. */
        val uploadErrors = ArrayDeque<AppError?>()

        /** The server stores the file but the confirmation never arrives. */
        var loseNextConfirmation = false
        var uploadLimitBytes: Long? = null

        /** Largest accepted upload; bigger files are rejected like a server size limit. */
        var rejectAboveBytes: Long = Long.MAX_VALUE
        var chunkDelayMs = 0L

        /** When set, uploads pause halfway until it completes. */
        @Volatile var holdUploads: CompletableDeferred<Unit>? = null
        val unsafeChats = HashSet<Long>()

        /** Runs before each read request ("list", "get", "download", "prefix"); may suspend. */
        @Volatile var beforeRequest: (suspend (String) -> Unit)? = null
    }

    val faults = Faults()
    val networkHistory = CopyOnWriteArrayList<GatewayNetwork>()
    val captions = CopyOnWriteArrayList<String>()

    /** Names of the files downloaded whole, and of those whose first bytes were fetched. */
    val downloads = CopyOnWriteArrayList<String>()
    val prefixDownloads = CopyOnWriteArrayList<String>()

    @Volatile var completedUploads = 0
        private set

    @Volatile var cancelledUploads = 0
        private set

    /** Set while a held upload is waiting, so tests can act at that exact moment. */
    val uploadHalfway = MutableStateFlow(false)

    override val isFake = true

    private val state = MutableStateFlow<TelegramAuthState>(TelegramAuthState.Initializing)
    override val authState: StateFlow<TelegramAuthState> = state.asStateFlow()
    private val deletions = MutableSharedFlow<Pair<Long, Long>>(extraBufferCapacity = 64)
    override val remoteDeletions: Flow<Pair<Long, Long>> = deletions.asSharedFlow()

    private var pendingPhone = ""
    private val sessionMarker get() = File(storage, "session")
    private val documentsDirectory get() = File(storage, "documents")

    init {
        if (startAuthorized) {
            storage.mkdirs()
            sessionMarker.writeText("1")
        }
    }

    override suspend fun start() {
        if (state.value == TelegramAuthState.Initializing || state.value == TelegramAuthState.SessionExpired) {
            state.value = if (sessionMarker.exists()) {
                TelegramAuthState.Authorized(USER_ID)
            } else {
                TelegramAuthState.WaitingForPhoneNumber
            }
        }
    }

    override suspend fun submitPhoneNumber(e164: String): Outcome<Unit> {
        if (!e164.matches(Regex("\\+\\d{7,15}"))) return Outcome.Failure(AppError.InvalidPhoneNumber)
        if (e164.endsWith("429")) return Outcome.Failure(AppError.FloodWait(30))
        pendingPhone = e164
        state.value = TelegramAuthState.WaitingForCode(CodeDelivery.SMS, canResend = true, resendAfterSeconds = 5)
        return ok()
    }

    override suspend fun submitCode(code: String): Outcome<Unit> = when {
        state.value !is TelegramAuthState.WaitingForCode -> Outcome.Failure(AppError.CodeExpired)
        code == "00000" -> Outcome.Failure(AppError.CodeExpired)
        code != "12345" -> Outcome.Failure(AppError.InvalidCode)
        pendingPhone.endsWith("2") -> {
            state.value = TelegramAuthState.WaitingForPassword("fake-password")
            ok()
        }

        else -> authorize()
    }

    override suspend fun resendCode(): Outcome<Unit> = ok()

    override suspend fun submitPassword(password: String): Outcome<Unit> =
        if (password == "fake-password") authorize() else Outcome.Failure(AppError.InvalidPassword)

    override suspend fun submitEmailAddress(email: String): Outcome<Unit> = ok()

    override suspend fun submitEmailCode(code: String): Outcome<Unit> = submitCode(code)

    private fun authorize(): Outcome<Unit> {
        storage.mkdirs()
        sessionMarker.writeText("1")
        state.value = TelegramAuthState.Authorized(USER_ID)
        return ok()
    }

    override suspend fun logOut(): Outcome<Unit> {
        sessionMarker.delete()
        state.value = TelegramAuthState.WaitingForPhoneNumber
        return ok()
    }

    /** Simulates the session being terminated from another device. */
    fun expireSession() {
        sessionMarker.delete()
        state.value = TelegramAuthState.SessionExpired
    }

    private fun authorized() = state.value is TelegramAuthState.Authorized

    /**
     * Like TDLib, requests can't succeed while the client is told to use no network. Until the
     * app sets one, it's unrestricted.
     */
    private fun offline() = networkHistory.lastOrNull() == GatewayNetwork.NONE

    private fun saved() = BackupDestination(USER_ID, "Saved Messages (FAKE)", DestinationType.SAVED_MESSAGES)

    override suspend fun savedMessages(): Outcome<BackupDestination> = when {
        !authorized() -> Outcome.Failure(AppError.TelegramAuthExpired)
        offline() -> Outcome.Failure(AppError.NoInternet)
        else -> Outcome.Success(saved())
    }

    override suspend fun eligibleDestinations(): Outcome<List<BackupDestination>> = if (authorized()) {
        Outcome.Success(listOf(saved(), BackupDestination(-1001L, "My private channel (FAKE)", DestinationType.PRIVATE_CHANNEL)))
    } else {
        Outcome.Failure(AppError.TelegramAuthExpired)
    }

    override suspend fun isSafeDestination(chatId: Long): Outcome<Boolean> =
        Outcome.Success(chatId !in faults.unsafeChats)

    override suspend fun reportedUploadLimitBytes(): Long? = faults.uploadLimitBytes

    override suspend fun upload(request: UploadRequest, onProgress: (Long) -> Unit): Outcome<RemoteDocument> {
        if (!authorized()) return Outcome.Failure(AppError.TelegramAuthExpired)
        if (request.file.length() > faults.rejectAboveBytes) return Outcome.Failure(AppError.FileTooLarge(0))
        captions += request.caption
        documentsDirectory.mkdirs()
        val staging = File(storage, "staging-${System.nanoTime()}")
        var stored = false
        try {
            val bytes = request.file.readBytes()
            var sent = 0
            val step = maxOf(1, bytes.size / STEPS)
            staging.outputStream().use { out ->
                while (sent < bytes.size) {
                    val count = minOf(step, bytes.size - sent)
                    out.write(bytes, sent, count)
                    sent += count
                    onProgress(sent.toLong())
                    delay(faults.chunkDelayMs)
                    val hold = faults.holdUploads
                    if (hold != null && sent >= bytes.size / 2) {
                        uploadHalfway.value = true
                        hold.await()
                        faults.holdUploads = null
                    }
                }
            }
            faults.uploadErrors.removeFirstOrNull()?.let { return Outcome.Failure(it) }
            val document = store(request.chatId, request.file.name, staging)
            stored = true
            completedUploads++
            if (faults.loseNextConfirmation) {
                faults.loseNextConfirmation = false
                return Outcome.Failure(AppError.UploadInterrupted)
            }
            return Outcome.Success(document)
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancelledUploads++
            throw e
        } finally {
            uploadHalfway.value = false
            if (!stored) staging.delete()
        }
    }

    @Synchronized
    private fun store(chatId: Long, fileName: String, content: File): RemoteDocument {
        val id = (allDocuments().maxOfOrNull { it.messageId } ?: 0) + 1
        val date = clock() / 1000
        val target = File(documentsDirectory, "${chatId}~$id~$date~$fileName")
        check(content.renameTo(target))
        return toDocument(target)!!
    }

    private fun toDocument(file: File): RemoteDocument? {
        val fields = file.name.split('~')
        if (fields.size != 4) return null
        val id = fields[1].toLong()
        return RemoteDocument(
            fields[0].toLong(), id, "fake-remote-$id", "fake-unique-$id", fields[3], file.length(), fields[2].toLong(),
        )
    }

    fun allDocuments(): List<RemoteDocument> =
        documentsDirectory.listFiles().orEmpty().mapNotNull(::toDocument).sortedByDescending { it.messageId }

    fun fileFor(messageId: Long): File? =
        documentsDirectory.listFiles().orEmpty().firstOrNull { toDocument(it)?.messageId == messageId }

    /** Simulates a message deleted from the chat in another Telegram client. */
    suspend fun deleteOutsideApp(messageId: Long) {
        val document = allDocuments().first { it.messageId == messageId }
        fileFor(messageId)?.delete()
        deletions.emit(document.chatId to messageId)
    }

    override suspend fun listDocuments(chatId: Long, cursor: Long): Outcome<DocumentPage> {
        if (!authorized()) return Outcome.Failure(AppError.TelegramAuthExpired)
        faults.beforeRequest?.invoke("list")
        if (offline()) return Outcome.Failure(AppError.NoInternet)
        val remaining = allDocuments().filter { it.chatId == chatId && (cursor == 0L || it.messageId < cursor) }
        val page = remaining.take(PAGE_SIZE)
        return Outcome.Success(DocumentPage(page, if (remaining.size > PAGE_SIZE) page.last().messageId else 0))
    }

    override suspend fun getDocument(chatId: Long, messageId: Long): Outcome<RemoteDocument?> {
        if (!authorized()) return Outcome.Failure(AppError.TelegramAuthExpired)
        faults.beforeRequest?.invoke("get")
        if (offline()) return Outcome.Failure(AppError.NoInternet)
        return Outcome.Success(allDocuments().firstOrNull { it.chatId == chatId && it.messageId == messageId })
    }

    override suspend fun download(document: RemoteDocument, target: File, onProgress: (Long) -> Unit): Outcome<Unit> {
        faults.beforeRequest?.invoke("download")
        if (offline()) return Outcome.Failure(AppError.NoInternet)
        val source = fileFor(document.messageId) ?: return Outcome.Failure(AppError.RemoteMessageDeleted)
        delay(faults.chunkDelayMs)
        source.copyTo(target, overwrite = true)
        downloads += document.fileName
        onProgress(target.length())
        return ok()
    }

    override suspend fun downloadPrefix(document: RemoteDocument, length: Int): Outcome<ByteArray> {
        faults.beforeRequest?.invoke("prefix")
        if (offline()) return Outcome.Failure(AppError.NoInternet)
        val source = fileFor(document.messageId) ?: return Outcome.Failure(AppError.RemoteMessageDeleted)
        prefixDownloads += document.fileName
        return Outcome.Success(source.readBytes().let { it.copyOf(minOf(length, it.size)) })
    }

    override suspend fun delete(chatId: Long, messageIds: List<Long>): Outcome<Unit> {
        if (offline()) return Outcome.Failure(AppError.NoInternet)
        messageIds.forEach { fileFor(it)?.delete() }
        return ok()
    }

    override suspend fun setNetwork(network: GatewayNetwork) {
        networkHistory += network
    }

    private fun ok(): Outcome<Unit> = Outcome.Success(Unit)

    companion object {
        const val USER_ID = 1000L
        private const val PAGE_SIZE = 3
        private const val STEPS = 8
    }
}
