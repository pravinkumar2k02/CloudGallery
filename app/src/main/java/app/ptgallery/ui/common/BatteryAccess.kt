package app.ptgallery.ui.common

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.ptgallery.ui.LocalSystemScreens

/**
 * Whether Android lets the app work in the background without battery limits, and the system
 * screens that change that.
 *
 * @param allowed true once the app is exempt from battery optimisation.
 */
class BatteryAccess(val allowed: Boolean, val request: () -> Unit, val openAppSettings: () -> Unit)

@Composable
fun rememberBatteryAccess(): BatteryAccess {
    val context = LocalContext.current
    val systemScreens = LocalSystemScreens.current
    var allowed by remember { mutableStateOf(isExempt(context)) }
    // Re-read on resume, so it updates after the system dialog or settings screen.
    LifecycleResumeEffect(Unit) {
        allowed = isExempt(context)
        onPauseOrDispose {}
    }
    return BatteryAccess(
        allowed,
        request = {
            systemScreens.expect()
            requestExemption(context)
        },
        openAppSettings = {
            systemScreens.expect()
            context.startActivity(appDetails(context))
        },
    )
}

private fun isExempt(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

private fun appDetails(context: Context) =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())

/** Backing up the user's own photos as they're taken is why the exemption exists. */
@SuppressLint("BatteryLife")
private fun requestExemption(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri()),
        )
    } catch (_: ActivityNotFoundException) {
        // Some phones leave the dialog out; their app settings have the same choice.
        context.startActivity(appDetails(context))
    }
}
