package app.ptgallery.common.error

/** What the UI can offer the user to get unstuck. */
enum class RecoveryAction {
    NONE, RETRY, OPEN_NETWORK_SETTINGS, SIGN_IN, GRANT_PERMISSION, CONFIGURE_API, ENTER_SECRET,
    FREE_SPACE, RESET_DEVICE_KEY, REBUILD_CATALOG, UPDATE_APP, OPEN_BATTERY_SETTINGS, CHOOSE_DESTINATION,
}

/**
 * Typed, user-presentable failures. [code] is stable and safe to persist and log;
 * no variant carries secrets, file names or stack traces.
 */
sealed class AppError(val code: String, val action: RecoveryAction, val retryable: Boolean) {
    data object NoInternet : AppError("NO_INTERNET", RecoveryAction.RETRY, true)
    data object WifiRequired : AppError("WIFI_REQUIRED", RecoveryAction.OPEN_NETWORK_SETTINGS, true)
    data object MobileDataProhibited : AppError("MOBILE_PROHIBITED", RecoveryAction.OPEN_NETWORK_SETTINGS, true)
    data object RoamingProhibited : AppError("ROAMING_PROHIBITED", RecoveryAction.OPEN_NETWORK_SETTINGS, true)

    data object TelegramAuthExpired : AppError("TG_AUTH_EXPIRED", RecoveryAction.SIGN_IN, false)
    data object InvalidPhoneNumber : AppError("TG_PHONE_INVALID", RecoveryAction.RETRY, false)
    data object PhoneNumberBanned : AppError("TG_PHONE_BANNED", RecoveryAction.NONE, false)
    data object InvalidCode : AppError("TG_CODE_INVALID", RecoveryAction.RETRY, false)
    data object CodeExpired : AppError("TG_CODE_EXPIRED", RecoveryAction.RETRY, false)
    data object InvalidPassword : AppError("TG_PASSWORD_INVALID", RecoveryAction.RETRY, false)
    data class FloodWait(val seconds: Int) : AppError("TG_FLOOD_WAIT", RecoveryAction.RETRY, true)
    data object ApiConfigurationMissing : AppError("TG_API_MISSING", RecoveryAction.CONFIGURE_API, false)
    data object InvalidApiCredentials : AppError("TG_API_INVALID", RecoveryAction.CONFIGURE_API, false)
    data object ClientTooOld : AppError("TG_UPDATE_REQUIRED", RecoveryAction.UPDATE_APP, false)
    data class Telegram(val status: Int, val tag: String) :
        AppError("TG_ERROR", RecoveryAction.RETRY, status >= 500 || status == 0)

    data object MediaPermissionRevoked : AppError("MEDIA_PERMISSION", RecoveryAction.GRANT_PERMISSION, false)
    data object MediaRemoved : AppError("MEDIA_REMOVED", RecoveryAction.NONE, false)
    data object MediaModified : AppError("MEDIA_MODIFIED", RecoveryAction.RETRY, true)
    data object MediaUnreadable : AppError("MEDIA_UNREADABLE", RecoveryAction.RETRY, true)

    data object EncryptionFailed : AppError("ENCRYPTION_FAILED", RecoveryAction.RETRY, true)
    data object KeystoreKeyInvalidated : AppError("KEYSTORE_INVALIDATED", RecoveryAction.RESET_DEVICE_KEY, false)
    data object WrongRecoverySecret : AppError("WRONG_SECRET", RecoveryAction.ENTER_SECRET, false)
    data object VaultLocked : AppError("VAULT_LOCKED", RecoveryAction.ENTER_SECRET, false)
    data class InsufficientStorage(val requiredBytes: Long) :
        AppError("NO_SPACE", RecoveryAction.FREE_SPACE, true)

    data object UploadInterrupted : AppError("UPLOAD_INTERRUPTED", RecoveryAction.RETRY, true)
    data object RemoteMessageDeleted : AppError("REMOTE_DELETED", RecoveryAction.REBUILD_CATALOG, false)
    data object CatalogCorrupted : AppError("CATALOG_CORRUPT", RecoveryAction.REBUILD_CATALOG, false)
    data object CatalogNotFound : AppError("CATALOG_MISSING", RecoveryAction.REBUILD_CATALOG, false)
    data object MissingChunk : AppError("MISSING_CHUNK", RecoveryAction.RETRY, false)
    data object CorruptedData : AppError("CORRUPTED_DATA", RecoveryAction.RETRY, false)
    data class UnsupportedFormat(val version: Int) :
        AppError("UNSUPPORTED_FORMAT", RecoveryAction.UPDATE_APP, false)

    data object BackgroundRestricted : AppError("BACKGROUND_RESTRICTED", RecoveryAction.OPEN_BATTERY_SETTINGS, true)
    data class FileTooLarge(val limitBytes: Long) : AppError("FILE_TOO_LARGE", RecoveryAction.NONE, false)
    data object UnsafeDestination : AppError("UNSAFE_DESTINATION", RecoveryAction.CHOOSE_DESTINATION, false)
    data object ExportFailed : AppError("EXPORT_FAILED", RecoveryAction.RETRY, true)
    data object LocationRemovalUnsupported : AppError("GPS_REMOVAL_UNSUPPORTED", RecoveryAction.NONE, false)
    data class Unexpected(val tag: String) : AppError("UNEXPECTED", RecoveryAction.RETRY, true)
}

/** Carries an [AppError] through suspend call chains. The message is only ever the stable code. */
class AppException(val error: AppError, cause: Throwable? = null) : Exception(error.code, cause)

sealed interface Outcome<out T> {
    data class Success<T>(val value: T) : Outcome<T>
    data class Failure(val error: AppError) : Outcome<Nothing>

    fun getOrThrow(): T = when (this) {
        is Success -> value
        is Failure -> throw AppException(error)
    }

    fun errorOrNull(): AppError? = (this as? Failure)?.error
}
