package app.ptgallery.ui.common

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.RecoveryAction
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.WaitReason

/** Plain-language messages. Users never see codes alone, class names or stack traces. */
object ErrorText {
    fun message(error: AppError): String = when (error) {
        AppError.NoInternet -> "No internet connection. We'll continue when you're back online."
        AppError.WifiRequired -> "Wi-Fi is required by your backup settings."
        AppError.MobileDataProhibited -> "Your settings don't allow using mobile data right now."
        AppError.RoamingProhibited -> "You're roaming, and transfers while roaming are turned off."
        AppError.TelegramAuthExpired -> "Your Telegram session has ended. Sign in again."
        AppError.InvalidPhoneNumber -> "Telegram doesn't accept that phone number. Check the country and number."
        AppError.PhoneNumberBanned -> "Telegram has blocked this phone number."
        AppError.InvalidCode -> "That code isn't right. Check it and try again."
        AppError.CodeExpired -> "That code has expired. Request a new one."
        AppError.InvalidPassword -> "That two-step verification password isn't right."
        is AppError.FloodWait -> "Telegram asks you to wait ${Formats.waitTime(error.seconds.toLong())} before trying again."
        AppError.ApiConfigurationMissing -> "Add your Telegram API ID and API hash first."
        AppError.InvalidApiCredentials -> "Telegram rejected the API ID or hash. Check them in API setup."
        AppError.ClientTooOld -> "Telegram requires a newer client. Update the app."
        is AppError.Telegram -> "Telegram couldn't complete the request (error ${error.status}, ${error.tag})."
        AppError.MediaPermissionRevoked -> "Photo and video access was removed. Grant access to continue."
        AppError.MediaRemoved -> "The original item is no longer on this device."
        AppError.MediaModified -> "The item changed while it was being read. It will be tried again."
        AppError.MediaUnreadable -> "The item can't be read right now. It may be on a removed SD card."
        AppError.EncryptionFailed -> "Encryption failed. Nothing unencrypted was uploaded."
        AppError.KeystoreKeyInvalidated ->
            "The device security key is no longer valid. With a recoverable backup, enter your passphrase to restore access."

        AppError.WrongRecoverySecret -> "That passphrase or recovery key doesn't open this backup."
        AppError.VaultLocked -> "This backup needs its passphrase or recovery key."
        is AppError.InsufficientStorage ->
            "Not enough free storage. About ${Formats.bytes(error.requiredBytes)} is needed."

        AppError.UploadInterrupted -> "The upload was interrupted. It will resume from the last finished part."
        AppError.RemoteMessageDeleted -> "Part of this backup was deleted from Telegram and can't be restored."
        AppError.CatalogCorrupted -> "The backup index is damaged. Try a recovery scan."
        AppError.CatalogNotFound -> "No backup index was found in this chat. Try a recovery scan."
        AppError.MissingChunk -> "Part of this backup is missing, so it can't be restored."
        AppError.CorruptedData -> "The downloaded data failed its integrity check and was discarded."
        is AppError.UnsupportedFormat -> "This backup uses format version ${error.version}. Update the app."
        AppError.BackgroundRestricted -> "Android is restricting background work for this app."
        is AppError.FileTooLarge -> "Telegram rejected the file as too large."
        AppError.UnsafeDestination ->
            "The chosen chat is no longer private to you, so nothing was uploaded. Choose another destination."

        AppError.ExportFailed -> "The item couldn't be exported to your gallery."
        AppError.LocationRemovalUnsupported ->
            "Location can't be reliably removed from this file format. Nothing was exported."

        is AppError.Unexpected -> "Something went wrong. Try again."
    }

    fun message(code: String?): String? = code?.let { c -> byCode[c] }

    private val byCode: Map<String, String> = listOf(
        AppError.NoInternet, AppError.WifiRequired, AppError.MobileDataProhibited, AppError.RoamingProhibited,
        AppError.TelegramAuthExpired, AppError.InvalidPhoneNumber, AppError.PhoneNumberBanned, AppError.InvalidCode,
        AppError.CodeExpired, AppError.InvalidPassword, AppError.ApiConfigurationMissing, AppError.InvalidApiCredentials,
        AppError.ClientTooOld, AppError.MediaPermissionRevoked, AppError.MediaRemoved, AppError.MediaModified,
        AppError.MediaUnreadable, AppError.EncryptionFailed, AppError.KeystoreKeyInvalidated, AppError.WrongRecoverySecret,
        AppError.VaultLocked, AppError.UploadInterrupted, AppError.RemoteMessageDeleted, AppError.CatalogCorrupted,
        AppError.CatalogNotFound, AppError.MissingChunk, AppError.CorruptedData, AppError.BackgroundRestricted,
        AppError.UnsafeDestination, AppError.ExportFailed, AppError.LocationRemovalUnsupported,
    ).associate { it.code to message(it) } + mapOf(
        "NO_SPACE" to "Not enough free storage.",
        "TG_FLOOD_WAIT" to "Telegram asked the app to slow down.",
        "TG_ERROR" to "Telegram couldn't complete the request.",
        "UNSUPPORTED_FORMAT" to "This backup needs a newer app version.",
        "FILE_TOO_LARGE" to "Telegram rejected the file as too large.",
        "UNEXPECTED" to "Something went wrong.",
    )

    fun actionLabel(action: RecoveryAction): String? = when (action) {
        RecoveryAction.NONE -> null
        RecoveryAction.RETRY -> "Try again"
        RecoveryAction.OPEN_NETWORK_SETTINGS -> "Network settings"
        RecoveryAction.SIGN_IN -> "Sign in"
        RecoveryAction.GRANT_PERMISSION -> "Grant access"
        RecoveryAction.CONFIGURE_API -> "API setup"
        RecoveryAction.ENTER_SECRET -> "Enter secret"
        RecoveryAction.FREE_SPACE -> "Storage settings"
        RecoveryAction.RESET_DEVICE_KEY -> "Recover access"
        RecoveryAction.REBUILD_CATALOG -> "Open restore"
        RecoveryAction.UPDATE_APP -> null
        RecoveryAction.OPEN_BATTERY_SETTINGS -> "Battery settings"
        RecoveryAction.CHOOSE_DESTINATION -> "Choose chat"
    }

    fun waiting(reason: WaitReason): String = when (reason) {
        WaitReason.NO_NETWORK -> "Waiting for a network"
        WaitReason.NO_INTERNET -> "Waiting for internet access"
        WaitReason.WIFI_REQUIRED -> "Waiting for Wi-Fi"
        WaitReason.METERED_WIFI_NOT_ALLOWED -> "Waiting for unmetered Wi-Fi"
        WaitReason.ROAMING_NOT_ALLOWED -> "Paused while roaming"
        WaitReason.MOBILE_PAUSED -> "Paused on mobile data"
        WaitReason.DATA_SAVER -> "Paused by Data Saver"
        WaitReason.MOBILE_FILE_TOO_LARGE -> "Too large for mobile data; waiting for Wi-Fi"
        WaitReason.MOBILE_DAILY_LIMIT -> "Daily mobile data limit reached"
        WaitReason.MANUAL_MODE -> "Manual mode: tap Back up now"
        WaitReason.NOT_CHARGING -> "Waiting for charger"
        WaitReason.BATTERY_LOW -> "Waiting for more battery"
        WaitReason.BATTERY_SAVER -> "Paused by battery saver"
        WaitReason.DEVICE_HOT -> "Paused while the device cools down"
        WaitReason.FLOOD_WAIT -> "Waiting as requested by Telegram"
        WaitReason.RETRY_BACKOFF -> "Will retry automatically"
        WaitReason.USER_PAUSED -> "Paused by you"
        WaitReason.APP_CLOSED -> "Continues when the app is open"
        WaitReason.NOT_SIGNED_IN -> "Waiting for Telegram sign-in"
        WaitReason.ENCRYPTION_NOT_SET_UP -> "Waiting for encryption setup"
    }

    fun status(status: BackupStatus): String = when (status) {
        BackupStatus.DISCOVERED -> "Not backed up"
        BackupStatus.QUEUED -> "Queued"
        BackupStatus.ENCRYPTING -> "Encrypting"
        BackupStatus.WAITING_FOR_WIFI -> "Waiting for Wi-Fi"
        BackupStatus.WAITING_FOR_NETWORK -> "Waiting for network"
        BackupStatus.WAITING_FOR_CHARGING -> "Waiting for charger"
        BackupStatus.WAITING_FOR_CONDITIONS -> "Waiting"
        BackupStatus.UPLOADING -> "Uploading"
        BackupStatus.VERIFYING -> "Verifying"
        BackupStatus.BACKED_UP -> "Backed up"
        BackupStatus.PAUSED -> "Paused"
        BackupStatus.FAILED_RETRYABLE -> "Failed, will retry"
        BackupStatus.FAILED_PERMANENTLY -> "Failed"
        BackupStatus.REMOTE_DELETED -> "Removed from backup"
        BackupStatus.RESTORING -> "Restoring"
        BackupStatus.RESTORED -> "Backed up and restored"
        BackupStatus.SKIPPED_SIZE_LIMIT -> "Skipped: exceeds backup size limit"
        BackupStatus.SIZE_UNKNOWN -> "Needs attention: size unknown"
    }
}
