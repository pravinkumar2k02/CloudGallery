package app.ptgallery.common.backup

import app.ptgallery.common.error.AppError
import kotlin.math.min
import kotlin.random.Random

sealed interface RetryDecision {
    /** Retry this item no earlier than [delayMs] from now. */
    data class RetryAfter(val delayMs: Long) : RetryDecision

    /** Telegram demands a pause. It applies to every request, not just the failed item. */
    data class GlobalFloodWait(val delayMs: Long) : RetryDecision

    data object GiveUp : RetryDecision

    /** The account session is gone; stop the whole queue until the user signs in again. */
    data object RequireSignIn : RetryDecision
}

class RetryPolicy(
    private val baseDelayMs: Long = 30_000,
    private val maxDelayMs: Long = 6 * 60 * 60 * 1000L,
    private val maxAttempts: Int = 8,
    private val random: Random = Random.Default,
) {
    /** Exponential backoff with "equal jitter": uniformly within [ceiling/2, ceiling]. */
    fun backoffDelayMs(attempt: Int): Long {
        val exponent = (attempt - 1).coerceIn(0, 30)
        val ceiling = min(maxDelayMs.toDouble(), baseDelayMs.toDouble() * (1L shl exponent)).toLong()
        val half = ceiling / 2
        return half + random.nextLong(ceiling - half + 1)
    }

    /** @param attempt number of failed attempts so far, including this one. */
    fun decide(error: AppError, attempt: Int): RetryDecision = when {
        error is AppError.FloodWait ->
            // Never shorten what Telegram asked for; add a one second safety margin.
            RetryDecision.GlobalFloodWait((error.seconds.coerceAtLeast(1) + 1) * 1000L)

        error == AppError.TelegramAuthExpired -> RetryDecision.RequireSignIn
        !error.retryable -> RetryDecision.GiveUp
        attempt >= maxAttempts -> RetryDecision.GiveUp
        else -> RetryDecision.RetryAfter(backoffDelayMs(attempt))
    }
}
