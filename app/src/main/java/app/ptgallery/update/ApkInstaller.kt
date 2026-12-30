package app.ptgallery.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import app.ptgallery.core.SafeLog
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** How the last hand-over to Android's installer ended; a successful update normally restarts the app instead. */
sealed interface InstallOutcome {
    data object Success : InstallOutcome
    data object Cancelled : InstallOutcome
    data class Failed(val message: String) : InstallOutcome
}

/** Where [InstallResultReceiver] reports to; a receiver can't be given constructor arguments. */
object InstallResults {
    private val mutable = MutableStateFlow<InstallOutcome?>(null)
    val latest: StateFlow<InstallOutcome?> = mutable.asStateFlow()

    fun report(outcome: InstallOutcome?) {
        mutable.value = outcome
    }
}

/** Installs a verified APK through the system installer, which shows its own confirmation. */
class ApkInstaller(private val context: Context) {

    /** Android asks for "install unknown apps" permission once per app. */
    fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    fun permissionScreen(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    @Throws(IOException::class)
    fun install(apk: File) {
        InstallResults.report(null)
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("update.apk", 0, apk.length()).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                val result = PendingIntent.getBroadcast(
                    context, id,
                    Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName),
                    // The system adds the status to this intent, so it must be mutable.
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(result.intentSender)
            }
        } catch (e: IOException) {
            runCatching { installer.abandonSession(id) }
            throw e
        } catch (e: SecurityException) {
            runCatching { installer.abandonSession(id) }
            throw IOException("Android refused the installation request.", e)
        }
    }
}

/** Passes the installer's answer on: it may need the user to confirm first. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm == null) {
                    InstallResults.report(InstallOutcome.Failed("Android did not show the install screen."))
                } else {
                    try {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: RuntimeException) {
                        SafeLog.warn("install confirmation could not open", e)
                        InstallResults.report(InstallOutcome.Failed("The install screen could not be opened. Keep the app open and try again."))
                    }
                }
            }

            PackageInstaller.STATUS_SUCCESS -> InstallResults.report(InstallOutcome.Success)
            PackageInstaller.STATUS_FAILURE_ABORTED -> InstallResults.report(InstallOutcome.Cancelled)
            else -> InstallResults.report(InstallOutcome.Failed(describe(status)))
        }
    }

    private fun describe(status: Int): String = when (status) {
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "Android blocked the installation. Check the device's install restrictions."
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "Android found a conflict with the installed app, for example a different signing key."
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This update is not compatible with this phone."
        PackageInstaller.STATUS_FAILURE_INVALID -> "Android found the downloaded file invalid."
        PackageInstaller.STATUS_FAILURE_STORAGE -> "There isn't enough storage space to install the update."
        else -> "Android could not install the update."
    }
}
