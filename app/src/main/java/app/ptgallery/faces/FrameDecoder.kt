package app.ptgallery.faces

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.exifinterface.media.ExifInterface
import java.io.IOException

/** Decodes upright, memory-bounded frames for analysis. Frames are never written to disk. */
interface FrameDecoder {
    fun photo(uri: String): Bitmap?

    /** Calls [onFrame] for each requested position that can be decoded, one frame in memory at a time. */
    suspend fun videoFrames(uri: String, timesMs: List<Long>, onFrame: suspend (Long, Bitmap) -> Unit)
}

class AndroidFrameDecoder(private val context: Context) : FrameDecoder {

    override fun photo(uri: String): Bitmap? = try {
        val parsed = uri.toUri()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) decodeModern(parsed) else decodeLegacy(parsed)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** ImageDecoder applies EXIF orientation itself. */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun decodeModern(uri: Uri): Bitmap {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > MAX_SIDE) {
                val scale = MAX_SIDE.toFloat() / longest
                decoder.setTargetSize(
                    (info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1),
                )
            }
        }.let { if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, false) }
    }

    private fun decodeLegacy(uri: Uri): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val degrees = resolver.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
        if (degrees == 0) return bitmap
        val rotation = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, rotation, true)
    }

    override suspend fun videoFrames(uri: String, timesMs: List<Long>, onFrame: suspend (Long, Bitmap) -> Unit) {
        val retriever = MediaMetadataRetriever()
        try {
            try {
                retriever.setDataSource(context, uri.toUri())
            } catch (_: RuntimeException) {
                return
            }
            for (time in timesMs) {
                val frame = try {
                    retriever.getFrameAtTime(time * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } catch (_: RuntimeException) {
                    null
                } ?: continue
                val scaled = scaleDown(frame)
                onFrame(time, scaled)
                if (scaled !== frame) frame.recycle()
                scaled.recycle()
            }
        } finally {
            retriever.release()
        }
    }

    private fun scaleDown(frame: Bitmap): Bitmap {
        val longest = maxOf(frame.width, frame.height)
        val argb = if (frame.config == Bitmap.Config.ARGB_8888) frame else frame.copy(Bitmap.Config.ARGB_8888, false)
        if (longest <= MAX_SIDE) return argb
        val scale = MAX_SIDE.toFloat() / longest
        return argb.scale((argb.width * scale).toInt(), (argb.height * scale).toInt())
    }

    private companion object {
        const val MAX_SIDE = 1600
    }
}
