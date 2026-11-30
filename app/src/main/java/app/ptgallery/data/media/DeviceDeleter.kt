package app.ptgallery.data.media

import android.app.RecoverableSecurityException
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface DeleteStep {
    /** Android shows its own confirmation; launch [intentSender] and rescan afterwards. */
    data class SystemConfirmation(val intentSender: IntentSender, val retryAfter: Boolean) : DeleteStep
    data class Deleted(val count: Int) : DeleteStep
    data object Failed : DeleteStep

    /** Android 8 and 9 need the legacy write permission first. */
    data object NeedsWritePermission : DeleteStep
}

/** Removes originals from the device only. Backups are never touched by this class. */
class DeviceDeleter @Inject constructor(@param:ApplicationContext private val context: Context) {

    suspend fun delete(uris: List<String>): DeleteStep = withContext(Dispatchers.IO) {
        val parsed = uris.map(Uri::parse)
        if (parsed.isEmpty()) return@withContext DeleteStep.Deleted(0)
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> requestFromSystem(parsed)
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> deleteOnQ(parsed)
            else -> try {
                DeleteStep.Deleted(parsed.sumOf { context.contentResolver.delete(it, null, null) })
            } catch (_: SecurityException) {
                DeleteStep.NeedsWritePermission
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun requestFromSystem(uris: List<Uri>): DeleteStep = try {
        DeleteStep.SystemConfirmation(
            MediaStore.createDeleteRequest(context.contentResolver, uris).intentSender, retryAfter = false,
        )
    } catch (_: IllegalArgumentException) {
        DeleteStep.Failed
    }

    /** Android 10 grants access one item at a time. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun deleteOnQ(uris: List<Uri>): DeleteStep {
        var deleted = 0
        for (uri in uris) {
            try {
                deleted += context.contentResolver.delete(uri, null, null)
            } catch (e: RecoverableSecurityException) {
                return DeleteStep.SystemConfirmation(e.userAction.actionIntent.intentSender, retryAfter = true)
            } catch (_: SecurityException) {
                return DeleteStep.Failed
            }
        }
        return DeleteStep.Deleted(deleted)
    }
}
