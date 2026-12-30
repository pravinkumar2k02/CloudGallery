package app.ptgallery.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import app.ptgallery.common.update.UpdateRules
import java.io.File
import java.security.MessageDigest

/** What checking a downloaded APK against the installed app found. */
sealed interface Verdict {
    data class Accepted(val versionName: String, val versionCode: Long) : Verdict
    data class Rejected(val reason: String) : Verdict
}

/**
 * Android itself refuses an update signed by a different key; this check says so before the
 * system dialog appears and, more importantly, refuses a file that is not this app, is not newer,
 * or is unsigned, without ever handing it to the installer.
 */
class ApkVerifier(private val context: Context) {

    fun verify(apk: File): Verdict {
        val packages = context.packageManager
        val downloaded = archiveInfo(packages, apk) ?: return Verdict.Rejected("The downloaded file is not a valid Android app.")
        if (downloaded.packageName != context.packageName) {
            return Verdict.Rejected("The downloaded file is for a different app.")
        }
        val installed = installedInfo(packages)
        if (codeOf(downloaded) <= codeOf(installed)) {
            return Verdict.Rejected("The downloaded file is not newer than the installed app.")
        }
        if (!UpdateRules.sameSigners(signers(installed), signers(downloaded))) {
            return Verdict.Rejected("The downloaded file is not signed with the same key as this app, so it will not be installed.")
        }
        return Verdict.Accepted(downloaded.versionName.orEmpty(), codeOf(downloaded))
    }

    private fun flags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun archiveInfo(packages: PackageManager, apk: File): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packages.getPackageArchiveInfo(apk.path, PackageManager.PackageInfoFlags.of(flags().toLong()))
        } else {
            @Suppress("DEPRECATION")
            packages.getPackageArchiveInfo(apk.path, flags())
        }

    private fun installedInfo(packages: PackageManager): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packages.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags().toLong()))
        } else {
            @Suppress("DEPRECATION")
            packages.getPackageInfo(context.packageName, flags())
        }

    private fun codeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    /** SHA-256 of each certificate that currently signs the package. */
    private fun signers(info: PackageInfo): Set<String> {
        val certificates: Array<out Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners.orEmpty()
        } else {
            @Suppress("DEPRECATION")
            info.signatures.orEmpty()
        }
        return certificates.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}
