package app.ptgallery.common.model

enum class MediaKind { PHOTO, VIDEO }

/** Whether this device still has a readable copy of an item. */
enum class LocalAvailability {
    AVAILABLE,

    /** It was here, and a scan with full access no longer finds it. */
    DELETED,

    /** Access to it was withdrawn, so it may or may not still exist. */
    PERMISSION_LOST,

    /** Not visible for another reason (for example a removed card), or never on this device. */
    UNKNOWN,
}

/** Whether Telegram still holds a usable copy of a backup. Independent of the device side. */
enum class RemoteAvailability {
    AVAILABLE,

    /** A message holding part of the backup no longer exists. */
    MISSING,

    /** The stored data failed an integrity check. */
    CORRUPTED,

    /** Listed in an index but not yet checked against Telegram. */
    UNKNOWN,
    ;

    val isUsable: Boolean get() = this == AVAILABLE || this == UNKNOWN
}

/** Lifecycle of one media item in the backup/restore pipeline. See BackupStateMachine. */
enum class BackupStatus {
    DISCOVERED,
    QUEUED,
    ENCRYPTING,
    WAITING_FOR_WIFI,
    WAITING_FOR_NETWORK,
    WAITING_FOR_CHARGING,
    WAITING_FOR_CONDITIONS,
    UPLOADING,
    VERIFYING,
    BACKED_UP,
    PAUSED,
    FAILED_RETRYABLE,
    FAILED_PERMANENTLY,
    REMOTE_DELETED,
    RESTORING,
    RESTORED,

    /** Deliberately not uploaded: larger than the configured backup file-size limit. */
    SKIPPED_SIZE_LIMIT,

    /** Not uploaded because its size can't be determined; needs the user's attention. */
    SIZE_UNKNOWN;

    /** Left out on purpose; not pending and not a failure. */
    val isSkipped: Boolean get() = this == SKIPPED_SIZE_LIMIT || this == SIZE_UNKNOWN

    val isWaiting: Boolean
        get() = this == WAITING_FOR_WIFI || this == WAITING_FOR_NETWORK ||
            this == WAITING_FOR_CHARGING || this == WAITING_FOR_CONDITIONS

    val isActive: Boolean get() = this == ENCRYPTING || this == UPLOADING || this == VERIFYING

    val isFailed: Boolean get() = this == FAILED_RETRYABLE || this == FAILED_PERMANENTLY

    /** Still expected to be uploaded without further user action. */
    val isPending: Boolean get() = this == QUEUED || isWaiting || isActive || this == FAILED_RETRYABLE

    /** A verified remote copy exists. */
    val hasRemoteCopy: Boolean get() = this == BACKED_UP || this == RESTORING || this == RESTORED
}

/** Why a queued upload is not running right now. Shown to the user verbatim (via UI text). */
enum class WaitReason {
    NO_NETWORK,
    NO_INTERNET,
    WIFI_REQUIRED,
    METERED_WIFI_NOT_ALLOWED,
    ROAMING_NOT_ALLOWED,
    MOBILE_PAUSED,
    DATA_SAVER,
    MOBILE_FILE_TOO_LARGE,
    MOBILE_DAILY_LIMIT,
    MANUAL_MODE,
    NOT_CHARGING,
    BATTERY_LOW,
    BATTERY_SAVER,
    DEVICE_HOT,
    FLOOD_WAIT,
    RETRY_BACKOFF,
    USER_PAUSED,
    /** Backup while the app is closed is turned off, and it is closed. */
    APP_CLOSED,
    NOT_SIGNED_IN,
    ENCRYPTION_NOT_SET_UP;

    fun status(): BackupStatus = when (this) {
        WIFI_REQUIRED, METERED_WIFI_NOT_ALLOWED, MOBILE_PAUSED, DATA_SAVER,
        MOBILE_FILE_TOO_LARGE, MOBILE_DAILY_LIMIT, ROAMING_NOT_ALLOWED,
        -> BackupStatus.WAITING_FOR_WIFI

        NO_NETWORK, NO_INTERNET -> BackupStatus.WAITING_FOR_NETWORK
        NOT_CHARGING -> BackupStatus.WAITING_FOR_CHARGING
        BATTERY_LOW, BATTERY_SAVER, DEVICE_HOT, NOT_SIGNED_IN, ENCRYPTION_NOT_SET_UP, APP_CLOSED ->
            BackupStatus.WAITING_FOR_CONDITIONS

        FLOOD_WAIT, RETRY_BACKOFF -> BackupStatus.FAILED_RETRYABLE
        // Pausing everything leaves items queued, so resuming picks them all up again. Only
        // pausing one item puts that item into PAUSED.
        MANUAL_MODE, USER_PAUSED -> BackupStatus.QUEUED
    }
}
