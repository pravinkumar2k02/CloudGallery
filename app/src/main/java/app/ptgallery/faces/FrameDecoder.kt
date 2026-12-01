package app.ptgallery.faces

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import androidx.exifinterface.media.ExifInterface
import app.ptgallery.common.faces.FaceSourcePolicy
import java.io.IOException
import java.io.InputStream

/**
 * Decodes still photos, upright and memory-bounded, for analysis. There is deliberately no
 * way to decode video frames. Nothing is written to disk.
 */
interface FrameDecoder {
    /** @return null for anything that isn't a decodable still image. */
    fun photo(uri: String): Bitmap?
}

class AndroidFrameDecoder(private val context: Context) : FrameDecoder {

    override fun photo(uri: String): Bitmap? = try {
        val parsed = uri.toUri()
        // The provider's own answer is checked too, not only what the index says.
        val type = context.contentResolver.getType(parsed)
        when {
            FaceSourcePolicy.isVideoUri(uri) || type == null || !FaceSourcePolicy.isStillImageType(type) -> null
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> decodeModern(parsed)
            isAnimatedOnOldAndroid(parsed, FaceSourcePolicy.normalize(type)) -> null
            else -> decodeLegacy(parsed)
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** ImageDecoder applies EXIF orientation itself and reports animations. */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun decodeModern(uri: Uri): Bitmap? {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        var animated = false
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            animated = info.isAnimated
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
        }
        if (animated) {
            bitmap.recycle()
            return null
        }
        return if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false)
    }

    /**
     * Android 8 can't report animations, so every GIF is left out, and a WebP is checked for
     * the animation flag in its header.
     */
    private fun isAnimatedOnOldAndroid(uri: Uri, type: String): Boolean = when {
        type == "image/gif" -> true
        FaceSourcePolicy.mayBeAnimated(type) -> context.contentResolver.openInputStream(uri)?.use(::hasWebpAnimationFlag) ?: true
        else -> false
    }

    private fun hasWebpAnimationFlag(input: InputStream): Boolean {
        val header = ByteArray(WEBP_HEADER_BYTES)
        var read = 0
        while (read < header.size) {
            val count = input.read(header, read, header.size - read)
            if (count < 0) return false
            read += count
        }
        val extended = String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(header, 8, 8, Charsets.US_ASCII) == "WEBPVP8X"
        return extended && header[WEBP_FLAGS_OFFSET].toInt() and WEBP_ANIMATION_BIT != 0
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

    private companion object {
        const val MAX_SIDE = 1600
        const val WEBP_HEADER_BYTES = 21
        const val WEBP_FLAGS_OFFSET = 20
        const val WEBP_ANIMATION_BIT = 0x02
    }
}
