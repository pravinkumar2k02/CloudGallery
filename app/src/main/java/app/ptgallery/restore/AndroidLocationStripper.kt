package app.ptgallery.restore

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import androidx.exifinterface.media.ExifInterface
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Removes location from a copy that is about to be exported. The encrypted original in the
 * backup is never modified. Anything that cannot be verified as clean is refused.
 */
class AndroidLocationStripper : LocationStripper {

    override fun strip(source: File, mimeType: String, workDirectory: File): File {
        workDirectory.mkdirs()
        val output = File(workDirectory, "clean-${source.name}")
        var clean = false
        try {
            when {
                mimeType in REWRITABLE_IMAGES -> stripImage(source, output)
                mimeType.startsWith("image/") -> copyOnlyIfAlreadyClean(source, output)
                mimeType in REMUXABLE_VIDEO -> remux(source, output)
                else -> throw AppException(AppError.LocationRemovalUnsupported)
            }
            clean = true
            return output
        } catch (e: IOException) {
            throw AppException(AppError.LocationRemovalUnsupported, e)
        } catch (e: IllegalArgumentException) {
            throw AppException(AppError.LocationRemovalUnsupported, e)
        } catch (e: IllegalStateException) {
            throw AppException(AppError.LocationRemovalUnsupported, e)
        } finally {
            if (!clean) output.delete()
        }
    }

    private fun stripImage(source: File, output: File) {
        source.copyTo(output, overwrite = true)
        val exif = ExifInterface(output)
        GPS_TAGS.forEach { exif.setAttribute(it, null) }
        // XMP can repeat the coordinates, so a packet that mentions GPS is dropped entirely.
        if (xmpMentionsLocation(exif)) exif.setAttribute(ExifInterface.TAG_XMP, null)
        exif.saveAttributes()
        requireClean(output)
    }

    /** Formats Android cannot rewrite are exportable only if they carry no location at all. */
    private fun copyOnlyIfAlreadyClean(source: File, output: File) {
        requireClean(source)
        source.copyTo(output, overwrite = true)
    }

    private fun requireClean(file: File) {
        val exif = ExifInterface(file)
        if (exif.latLong != null || GPS_TAGS.any { exif.getAttribute(it) != null } || xmpMentionsLocation(exif)) {
            throw AppException(AppError.LocationRemovalUnsupported)
        }
    }

    private fun xmpMentionsLocation(exif: ExifInterface): Boolean {
        val xmp = exif.getAttributeBytes(ExifInterface.TAG_XMP)?.toString(Charsets.UTF_8) ?: return false
        return xmp.contains("GPS", ignoreCase = false) || xmp.contains("LocationCreated") || xmp.contains("LocationShown")
    }

    /** Copies the encoded tracks into a new container, which carries no source metadata. */
    private fun remux(source: File, output: File) {
        val rotation = MediaMetadataRetriever().let { retriever ->
            try {
                retriever.setDataSource(source.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            } finally {
                retriever.release()
            }
        }
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(source.absolutePath)
            val created = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = created
            val tracks = HashMap<Int, Int>()
            var bufferSize = DEFAULT_SAMPLE_BYTES
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                // addTrack throws for unsupported codecs; tracks are never silently dropped.
                tracks[index] = created.addTrack(format)
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    bufferSize = maxOf(bufferSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                }
                extractor.selectTrack(index)
            }
            if (rotation != 0) created.setOrientationHint(rotation)
            created.start()
            val buffer = ByteBuffer.allocate(bufferSize)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                info.set(0, size, extractor.sampleTime, flags)
                created.writeSampleData(tracks.getValue(extractor.sampleTrackIndex), buffer, info)
                extractor.advance()
            }
            created.stop()
        } finally {
            extractor.release()
            runCatching { muxer?.release() }
        }
    }

    private companion object {
        const val DEFAULT_SAMPLE_BYTES = 4 * 1024 * 1024
        val REWRITABLE_IMAGES = setOf("image/jpeg", "image/png", "image/webp")
        val REMUXABLE_VIDEO = setOf("video/mp4", "video/3gpp", "video/quicktime", "video/mp4v-es")
        val GPS_TAGS = listOf(
            ExifInterface.TAG_GPS_VERSION_ID, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LATITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_SATELLITES,
            ExifInterface.TAG_GPS_STATUS, ExifInterface.TAG_GPS_MEASURE_MODE, ExifInterface.TAG_GPS_DOP,
            ExifInterface.TAG_GPS_SPEED_REF, ExifInterface.TAG_GPS_SPEED, ExifInterface.TAG_GPS_TRACK_REF,
            ExifInterface.TAG_GPS_TRACK, ExifInterface.TAG_GPS_IMG_DIRECTION_REF, ExifInterface.TAG_GPS_IMG_DIRECTION,
            ExifInterface.TAG_GPS_MAP_DATUM, ExifInterface.TAG_GPS_DEST_LATITUDE_REF,
            ExifInterface.TAG_GPS_DEST_LATITUDE, ExifInterface.TAG_GPS_DEST_LONGITUDE_REF,
            ExifInterface.TAG_GPS_DEST_LONGITUDE, ExifInterface.TAG_GPS_DEST_BEARING_REF,
            ExifInterface.TAG_GPS_DEST_BEARING, ExifInterface.TAG_GPS_DEST_DISTANCE_REF,
            ExifInterface.TAG_GPS_DEST_DISTANCE, ExifInterface.TAG_GPS_PROCESSING_METHOD,
            ExifInterface.TAG_GPS_AREA_INFORMATION, ExifInterface.TAG_GPS_DATESTAMP,
            ExifInterface.TAG_GPS_DIFFERENTIAL, ExifInterface.TAG_GPS_H_POSITIONING_ERROR,
        )
    }
}
