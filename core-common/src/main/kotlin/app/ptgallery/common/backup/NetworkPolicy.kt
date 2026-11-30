package app.ptgallery.common.backup

import app.ptgallery.common.error.AppError
import app.ptgallery.common.model.WaitReason

enum class Transport { NONE, WIFI, ETHERNET, CELLULAR, OTHER }

/** A point-in-time description of the active default network. */
data class NetworkSnapshot(
    val transport: Transport,
    val validated: Boolean,
    val metered: Boolean,
    val roaming: Boolean,
    /** Data Saver is on and this app is not exempted. */
    val dataSaverRestricted: Boolean,
) {
    val connected: Boolean get() = transport != Transport.NONE

    companion object {
        val OFFLINE = NetworkSnapshot(Transport.NONE, false, false, false, false)
    }
}

enum class BackupMode { WIFI_ONLY, WIFI_OR_MOBILE, MANUAL_ONLY }

data class NetworkPolicySettings(
    val mode: BackupMode = BackupMode.WIFI_ONLY,
    val allowMeteredWifi: Boolean = false,
    val allowRoaming: Boolean = false,
    val pauseOnMobile: Boolean = false,
    /** Only used in MANUAL_ONLY mode: may a user-started backup use mobile data? */
    val manualMayUseMobile: Boolean = false,
    /** Largest single item that may be sent over mobile data; null = no limit. */
    val mobileItemLimitBytes: Long? = null,
    /** Total upload volume per calendar day over mobile data; null = no limit. */
    val mobileDailyLimitBytes: Long? = null,
) {
    fun mobilePermitted(): Boolean = when (mode) {
        BackupMode.WIFI_ONLY -> false
        BackupMode.WIFI_OR_MOBILE -> true
        BackupMode.MANUAL_ONLY -> manualMayUseMobile
    }
}

data class UploadContext(
    val userInitiated: Boolean,
    val itemBytes: Long,
    val mobileBytesUsedToday: Long,
    /** Bytes this upload still needs to send; used to avoid overshooting the daily cap. */
    val bytesToSend: Long = itemBytes,
)

sealed interface NetworkDecision {
    data class Allowed(val countsAsMobile: Boolean) : NetworkDecision
    data class Blocked(val reason: WaitReason) : NetworkDecision
}

/**
 * Pure policy evaluation. It fails closed: any transport that cannot be positively
 * identified as Wi-Fi or Ethernet is treated as mobile data.
 */
object NetworkPolicyEvaluator {
    fun evaluate(
        network: NetworkSnapshot,
        settings: NetworkPolicySettings,
        context: UploadContext,
    ): NetworkDecision {
        if (settings.mode == BackupMode.MANUAL_ONLY && !context.userInitiated) {
            return blocked(WaitReason.MANUAL_MODE)
        }
        if (!network.connected) return blocked(WaitReason.NO_NETWORK)
        if (!network.validated) return blocked(WaitReason.NO_INTERNET)
        if (network.roaming && !settings.allowRoaming) return blocked(WaitReason.ROAMING_NOT_ALLOWED)
        if (network.dataSaverRestricted && network.metered) return blocked(WaitReason.DATA_SAVER)

        val wifiLike = network.transport == Transport.WIFI || network.transport == Transport.ETHERNET
        if (wifiLike) {
            if (network.metered && !settings.allowMeteredWifi) {
                return blocked(WaitReason.METERED_WIFI_NOT_ALLOWED)
            }
            return NetworkDecision.Allowed(countsAsMobile = false)
        }

        if (!settings.mobilePermitted()) return blocked(WaitReason.WIFI_REQUIRED)
        if (settings.pauseOnMobile) return blocked(WaitReason.MOBILE_PAUSED)
        settings.mobileItemLimitBytes?.let {
            if (context.itemBytes > it) return blocked(WaitReason.MOBILE_FILE_TOO_LARGE)
        }
        settings.mobileDailyLimitBytes?.let {
            if (context.mobileBytesUsedToday + context.bytesToSend > it) {
                return blocked(WaitReason.MOBILE_DAILY_LIMIT)
            }
        }
        return NetworkDecision.Allowed(countsAsMobile = true)
    }

    /**
     * Downloads follow the same network choices as uploads. A restore is always started by the
     * user, and the upload size limits don't apply to it. [allowedOnce] is the user's explicit
     * consent to use the current connection for this restore despite those choices.
     */
    fun evaluateRestore(network: NetworkSnapshot, settings: NetworkPolicySettings, allowedOnce: Boolean): NetworkDecision {
        if (allowedOnce && network.connected && network.validated) {
            val wifiLike = network.transport == Transport.WIFI || network.transport == Transport.ETHERNET
            return NetworkDecision.Allowed(countsAsMobile = !wifiLike)
        }
        return evaluate(
            network,
            settings.copy(mobileItemLimitBytes = null, mobileDailyLimitBytes = null),
            UploadContext(userInitiated = true, itemBytes = 0, mobileBytesUsedToday = 0),
        )
    }

    fun errorFor(reason: WaitReason): AppError = when (reason) {
        WaitReason.NO_NETWORK, WaitReason.NO_INTERNET -> AppError.NoInternet
        WaitReason.ROAMING_NOT_ALLOWED -> AppError.RoamingProhibited
        WaitReason.WIFI_REQUIRED, WaitReason.METERED_WIFI_NOT_ALLOWED -> AppError.WifiRequired
        else -> AppError.MobileDataProhibited
    }

    private fun blocked(reason: WaitReason) = NetworkDecision.Blocked(reason)
}
