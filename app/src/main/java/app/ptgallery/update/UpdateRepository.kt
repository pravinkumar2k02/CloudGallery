package app.ptgallery.update

import android.content.Context
import app.ptgallery.BuildConfig
import app.ptgallery.common.update.ReleaseInfo
import app.ptgallery.common.update.UpdateRules
import app.ptgallery.core.SafeLog
import app.ptgallery.data.security.SecretStore
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.di.AppDirectories
import app.ptgallery.di.ApplicationScope
import app.ptgallery.di.Clock
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val checkedAtMs: Long) : UpdateState
    data class Available(val release: ReleaseInfo) : UpdateState
    data class Downloading(val release: ReleaseInfo, val receivedBytes: Long, val totalBytes: Long) : UpdateState
    data class Verifying(val release: ReleaseInfo) : UpdateState

    /** Downloaded and verified; the user still has to allow installs from this app. */
    data class NeedsPermission(val release: ReleaseInfo, val file: File) : UpdateState

    /** Downloaded and verified, waiting for the user to start the installation. */
    data class Ready(val release: ReleaseInfo, val file: File) : UpdateState
    data class Installing(val release: ReleaseInfo) : UpdateState
    data class Failed(val message: String, val release: ReleaseInfo? = null) : UpdateState
}

/**
 * Looks for a newer release on GitHub and installs it. Nothing happens unless the user asks (or
 * has switched on the daily check, which only looks): the download starts on a tap, the file is
 * checked against the release's size and SHA-256 and against this app's own package name,
 * version and signing key, and only then handed to Android's installer.
 */
@Singleton
class UpdateRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsStore,
    private val secrets: SecretStore,
    private val directories: AppDirectories,
    private val clock: Clock,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val client = ReleaseClient(BuildConfig.UPDATE_REPOSITORY, "CloudGallery-Android/${BuildConfig.VERSION_NAME}")
    private val verifier = ApkVerifier(context)
    private val installer = ApkInstaller(context)
    private val mutable = MutableStateFlow<UpdateState>(UpdateState.Idle)
    private var job: Job? = null

    val state: StateFlow<UpdateState> = mutable.asStateFlow()

    /** Debug builds have another package name and key, so a release APK could never replace them. */
    val installsSupported: Boolean get() = !BuildConfig.DEBUG

    init {
        scope.launch {
            InstallResults.latest.filterNotNull().collect { outcome -> onInstallOutcome(outcome) }
        }
    }

    // --- access token for a private repository ---

    suspend fun hasToken(): Boolean = withContext(Dispatchers.IO) { secrets.exists(TOKEN) }

    /** Returns false, saving nothing, for text that can't be a GitHub token. */
    suspend fun saveToken(text: String): Boolean {
        val token = text.trim()
        if (!UpdateRules.isPlausibleToken(token)) return false
        withContext(Dispatchers.IO) { secrets.write(TOKEN, token.toByteArray(Charsets.UTF_8)) }
        return true
    }

    suspend fun clearToken() = withContext(Dispatchers.IO) { secrets.delete(TOKEN) }

    private suspend fun token(): String? = withContext(Dispatchers.IO) {
        runCatching { secrets.read(TOKEN)?.toString(Charsets.UTF_8) }.getOrNull()?.takeIf { UpdateRules.isPlausibleToken(it) }
    }

    // --- looking ---

    fun check() {
        if (busy()) return
        job = scope.launch { checkNow() }
    }

    /** For the daily check: returns the newer release, or null if there is none or GitHub couldn't be asked. */
    suspend fun checkQuietly(): ReleaseInfo? = if (busy()) (mutable.value as? UpdateState.Available)?.release else checkNow()

    private suspend fun checkNow(): ReleaseInfo? {
        mutable.value = UpdateState.Checking
        try {
            val result = client.latest(token())
            val now = clock.now()
            settings.update { it.copy(lastUpdateCheckMs = now) }
            return when (result) {
                is FetchResult.Found ->
                    if (UpdateRules.isNewer(BuildConfig.VERSION_NAME, result.release.version)) {
                        mutable.value = UpdateState.Available(result.release)
                        result.release
                    } else {
                        mutable.value = UpdateState.UpToDate(now)
                        null
                    }

                FetchResult.NoRelease -> fail(
                    if (hasToken()) {
                        "No published release was found in the repository."
                    } else {
                        "No release was found. If the repository is private, add a GitHub access token below."
                    },
                )

                is FetchResult.NoApk -> fail("The newest release (${result.tag}) has no app file to install.")
                FetchResult.BadToken -> fail("GitHub didn't accept the access token. Check that it is correct and may read this repository.")
                FetchResult.RateLimited -> fail("GitHub is limiting requests right now. Try again in a while.")
                is FetchResult.Failed -> fail(result.message)
            }
        } catch (e: CancellationException) {
            mutable.value = UpdateState.Idle
            throw e
        }
    }

    private fun fail(message: String, release: ReleaseInfo? = null): ReleaseInfo? {
        mutable.value = UpdateState.Failed(message, release)
        return null
    }

    // --- installing ---

    /** Downloads the release found by [check], verifies it and hands it to Android. */
    fun install() {
        val release = when (val current = mutable.value) {
            is UpdateState.Available -> current.release
            is UpdateState.Failed -> current.release
            else -> null
        } ?: return
        if (!installsSupported) {
            fail("Updates can only be installed in the release version of the app.", release)
            return
        }
        job = scope.launch { download(release) }
    }

    /** After the user allowed installs from this app, or chose to install a file already downloaded. */
    fun resume() {
        val (release, file) = when (val current = mutable.value) {
            is UpdateState.NeedsPermission -> current.release to current.file
            is UpdateState.Ready -> current.release to current.file
            else -> return
        }
        handOver(release, file)
    }

    fun cancel() {
        job?.cancel()
        job = null
        directories.updates.deleteRecursively()
        val release = when (val current = mutable.value) {
            is UpdateState.Downloading -> current.release
            is UpdateState.Verifying -> current.release
            is UpdateState.NeedsPermission -> current.release
            is UpdateState.Ready -> current.release
            else -> null
        }
        mutable.value = release?.let { UpdateState.Available(it) } ?: UpdateState.Idle
    }

    fun installPermissionScreen() = installer.permissionScreen()

    fun canInstall(): Boolean = installer.canInstall()

    /** Removes downloaded files that are no longer needed, for example after the update was installed. */
    fun cleanUp() {
        if (!busy() && mutable.value !is UpdateState.Ready && mutable.value !is UpdateState.NeedsPermission) {
            directories.updates.deleteRecursively()
        }
    }

    private suspend fun download(release: ReleaseInfo) {
        directories.updates.deleteRecursively()
        val file = File(directories.updates, "CloudGallery-${release.version}.apk")
        mutable.value = UpdateState.Downloading(release, 0, release.apk.sizeBytes)
        var lastShown = 0L
        val result = try {
            client.download(release.apk, token(), file) { received, total ->
                val now = clock.elapsed()
                if (now - lastShown >= PROGRESS_INTERVAL_MS || received == total) {
                    lastShown = now
                    mutable.value = UpdateState.Downloading(release, received, total)
                }
            }
        } catch (e: CancellationException) {
            directories.updates.deleteRecursively()
            throw e
        }
        when (result) {
            is DownloadResult.Failed -> {
                directories.updates.deleteRecursively()
                fail(result.message, release)
            }

            is DownloadResult.Done -> {
                mutable.value = UpdateState.Verifying(release)
                when (val verdict = withContext(Dispatchers.Default) { verifier.verify(file) }) {
                    is Verdict.Rejected -> {
                        file.delete()
                        fail(verdict.reason, release)
                    }

                    is Verdict.Accepted -> handOver(release, file)
                }
            }
        }
    }

    private fun handOver(release: ReleaseInfo, file: File) {
        if (!installer.canInstall()) {
            mutable.value = UpdateState.NeedsPermission(release, file)
            return
        }
        mutable.value = UpdateState.Installing(release)
        try {
            installer.install(file)
        } catch (e: IOException) {
            SafeLog.warn("handing the update to the installer failed", e)
            fail("Android could not start the installation. ${e.message.orEmpty()}".trim(), release)
        }
    }

    private fun onInstallOutcome(outcome: InstallOutcome) {
        val release = (mutable.value as? UpdateState.Installing)?.release ?: return
        val file = File(directories.updates, "CloudGallery-${release.version}.apk")
        when (outcome) {
            InstallOutcome.Success -> {
                mutable.value = UpdateState.UpToDate(clock.now())
                directories.updates.deleteRecursively()
            }

            InstallOutcome.Cancelled ->
                mutable.value = if (file.exists()) UpdateState.Ready(release, file) else UpdateState.Available(release)

            is InstallOutcome.Failed -> {
                directories.updates.deleteRecursively()
                fail(outcome.message, release)
            }
        }
    }

    private fun busy(): Boolean = when (mutable.value) {
        UpdateState.Checking, is UpdateState.Downloading, is UpdateState.Verifying, is UpdateState.Installing -> true
        else -> false
    }

    private companion object {
        const val TOKEN = "github_token"
        const val PROGRESS_INTERVAL_MS = 250L
    }
}
