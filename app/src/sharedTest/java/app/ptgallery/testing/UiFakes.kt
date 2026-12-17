package app.ptgallery.testing

import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.common.telegram.TelegramCredentials
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.telegram.CredentialSource
import app.ptgallery.data.telegram.CredentialStore
import app.ptgallery.lock.AuthAvailability
import app.ptgallery.lock.AuthRequest
import app.ptgallery.lock.AuthResult
import app.ptgallery.lock.BiometricAuthenticator
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** Scripted authentication results; anything unscripted is treated as a cancelled prompt. */
class FakeAuthenticator : BiometricAuthenticator {
    val results = ArrayDeque<AuthResult>()
    val requests = CopyOnWriteArrayList<AuthRequest>()
    var available = AuthAvailability.AVAILABLE
    var proofKeyResets = 0

    override fun availability(allowDeviceCredential: Boolean) = available

    override suspend fun authenticate(request: AuthRequest): AuthResult {
        requests += request
        return results.removeFirstOrNull() ?: AuthResult.CANCELLED
    }

    override fun resetProofKey() {
        proofKeyResets++
    }
}

class InMemoryCredentials(private var value: TelegramCredentials? = null) : CredentialStore {
    override fun load() = value
    override fun source() = if (value == null) CredentialSource.NONE else CredentialSource.ENTERED_IN_APP
    override fun save(credentials: TelegramCredentials) {
        value = credentials
    }

    override fun clear() {
        value = null
    }
}

/** Records what was scheduled and, like WorkManager would, runs the real engines. */
class FakeScheduler(private val harness: () -> Harness) : BackupScheduler {
    val calls = CopyOnWriteArrayList<String>()
    private val work = SupervisorJob()
    private val scope = CoroutineScope(work + Dispatchers.IO)

    /** Stops work that's still running, as the process ending would, before its database closes. */
    fun shutDown() = runBlocking { work.cancelAndJoin() }

    private fun record(name: String) {
        calls += name
    }

    override suspend fun backupNow() {
        record("backupNow")
        scope.launch { harness().engine.run(userRequested = true) }
    }

    override suspend fun upload(userInitiated: Boolean, delayMs: Long) = record("upload")

    override suspend fun scan() = record("scan")

    override fun scanAgain() = record("scanAgain")

    override suspend fun initialBackup() = record("initialBackup")

    override fun setPeriodic(everyMinutes: Long?) = record("periodic=${everyMinutes ?: "off"}")

    override fun watchForNewMedia(rearm: Boolean) = record(if (rearm) "rewatch" else "watch")

    override fun stopWatchingMedia() = record("stopWatching")

    override fun restore(allowMobile: Boolean) {
        record("restore(mobile=$allowMobile)")
        scope.launch { harness().restore.runPending(allowMobile) }
    }

    override suspend fun faceIndex(chargingOnly: Boolean, idleOnly: Boolean, replace: Boolean) = record("faces")

    override fun faceIndexNow() = record("facesNow")

    override fun cancelFaceIndex() = record("cancelFaces")

    override fun cancelUploads() = record("cancelUploads")

    override suspend fun remoteTask(kind: RemoteTaskKind, runId: String, allowOnce: Boolean, delayMs: Long) {
        record("task:$kind")
        if (delayMs == 0L) scope.launch { harness().taskEngine(kind).run(runId) }
    }

    override fun cancelRemoteTask(kind: RemoteTaskKind) = record("cancelTask:$kind")

    override suspend fun previews() {
        record("previews")
        scope.launch { harness().previews.processPending() }
    }

    override suspend fun openForViewing(objectId: String, allowOnce: Boolean) {
        record("open:$objectId")
        scope.launch {
            harness().restore.restore(objectId, allowOnce)
            harness().previews.adopt(objectId)
        }
    }

    override fun cancelOpen(objectId: String) = record("cancelOpen:$objectId")
}
