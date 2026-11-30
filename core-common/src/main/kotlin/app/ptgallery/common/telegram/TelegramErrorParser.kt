package app.ptgallery.common.telegram

import app.ptgallery.common.error.AppError

/** Maps TDLib (code, message) pairs to typed errors. */
object TelegramErrorParser {
    private val retryAfter = Regex("(?i)retry after (\\d+)")
    private val floodWait = Regex("(?:FLOOD_WAIT|FLOOD_PREMIUM_WAIT|SLOWMODE_WAIT)_(\\d+)")
    private val safeTag = Regex("[A-Z][A-Z0-9_]{2,63}")

    fun parse(code: Int, message: String): AppError {
        val flood = retryAfter.find(message) ?: floodWait.find(message)
        if (flood != null) {
            return AppError.FloodWait(flood.groupValues[1].toLongOrNull()?.coerceAtMost(MAX_WAIT)?.toInt() ?: 60)
        }
        if (code == 429) return AppError.FloodWait(60)
        val upper = message.uppercase()
        return when {
            "PHONE_NUMBER_INVALID" in upper -> AppError.InvalidPhoneNumber
            "PHONE_NUMBER_BANNED" in upper -> AppError.PhoneNumberBanned
            "PHONE_CODE_EXPIRED" in upper || "EMAIL_VERIFY_EXPIRED" in upper -> AppError.CodeExpired
            "PHONE_CODE_INVALID" in upper || "PHONE_CODE_EMPTY" in upper ||
                "CODE_INVALID" in upper -> AppError.InvalidCode

            "PASSWORD_HASH_INVALID" in upper -> AppError.InvalidPassword
            "PHONE_PASSWORD_FLOOD" in upper -> AppError.FloodWait(3600)
            "API_ID_INVALID" in upper || "API_ID_PUBLISHED_FLOOD" in upper -> AppError.InvalidApiCredentials
            "UPDATE_APP_TO_LOGIN" in upper -> AppError.ClientTooOld
            code == 401 -> AppError.TelegramAuthExpired
            "MESSAGE NOT FOUND" in upper || "MESSAGE_ID_INVALID" in upper -> AppError.RemoteMessageDeleted
            "NETWORK" in upper || "CONNECTION" in upper || "TIMEOUT" in upper || "TIMED OUT" in upper ->
                AppError.NoInternet

            "FILE_PARTS_INVALID" in upper || "FILE IS TOO BIG" in upper || "FILE_TOO_BIG" in upper ->
                AppError.FileTooLarge(0)

            // Only forward server tags made of capitals; free text could echo user input.
            else -> AppError.Telegram(code, safeTag.find(message)?.value ?: "UNSPECIFIED")
        }
    }

    private const val MAX_WAIT = 7L * 24 * 3600
}
