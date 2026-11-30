package app.ptgallery.core

import android.util.Log
import app.ptgallery.common.security.LogRedactor

/**
 * The only permitted way to write to logcat (a unit test enforces it). Messages are
 * redacted, and only the class of a throwable is recorded, because exception messages can
 * contain paths or server text.
 */
object SafeLog {
    private const val TAG = "PTG"

    fun warn(message: String, error: Throwable? = null) {
        Log.w(TAG, format(message, error))
    }

    fun format(message: String, error: Throwable?): String {
        val suffix = error?.let { " (${it.javaClass.simpleName})" }.orEmpty()
        return LogRedactor.redact(message) + suffix
    }
}
