package app.ptgallery

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.ptgallery.common.faces.Embeddings
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.telegram.GatewayNetwork
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramCredentials
import app.ptgallery.crypto.MediaMetadata
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.data.media.MediaPermissions
import app.ptgallery.data.media.MediaStoreSource
import app.ptgallery.data.telegram.SessionMemory
import app.ptgallery.data.telegram.TdlibEnvironment
import app.ptgallery.data.telegram.TdlibGateway
import app.ptgallery.faces.LiteRtFaceEmbedder
import app.ptgallery.faces.MlKitFaceDetector
import app.ptgallery.restore.AndroidLocationStripper
import app.ptgallery.restore.MediaStoreExporter
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.TdlResult
import dev.g000sha256.tdl.dto.NetworkTypeNone
import dev.g000sha256.tdl.dto.OptionValueString
import java.io.File
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The bundled face model, ML Kit, TDLib's native library, MediaStore and location removal. */
@RunWith(AndroidJUnit4::class)
class NativeAndMediaDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scratch = File(context.cacheDir, "native-test-${UUID.randomUUID()}").apply { mkdirs() }

    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        *(MediaPermissions.required() + listOfNotNull(MediaPermissions.locationMetadata())),
    )

    @After fun cleanUp() {
        scratch.deleteRecursively()
    }

    private fun noise(seed: Int, size: Int = 112): Bitmap {
        val random = Random(seed)
        val pixels = IntArray(size * size) { Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256)) }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }

    @Test fun bundledFaceModelProducesStableUnitEmbeddings() {
        LiteRtFaceEmbedder(context).use { embedder ->
            val a = noise(1)
            val vectors = embedder.embed(listOf(a, noise(2), a))
            assertEquals(3, vectors.size)
            vectors.forEach {
                assertEquals(192, it.size)
                assertEquals(1f, Embeddings.dot(it, it), 0.001f)
            }
            // The same input gives the same embedding in either slot of the fixed batch of two.
            assertTrue(Embeddings.dot(vectors[0], vectors[2]) > 0.999f)
            assertTrue(Embeddings.dot(vectors[0], vectors[1]) < 0.999f)
        }
    }

    @Test fun mlKitDetectorRunsWithTelemetryComponentsRemoved() = runBlocking {
        MlKitFaceDetector().use { detector ->
            val blank = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
            assertTrue(withTimeout(30_000) { detector.detect(blank) }.isEmpty())
        }
    }

    /** Never touches the network: TDLib is restricted to NetworkTypeNone before anything else. */
    @Test fun tdlibNativeLibraryLoadsAndReportsItsVersionOffline() = runBlocking {
        val client = TdlClient.create()
        // Not awaited: TDLib answers this only after it has its parameters.
        val offline = launch { client.setNetworkType(NetworkTypeNone()) }
        val version = withTimeout(30_000) { client.getOption("version") }
        assertEquals(TdlClient.TDL_VERSION, ((version as TdlResult.Success).result as OptionValueString).value)
        offline.cancel()
        withTimeoutOrNull(5_000) { client.close() }
        Unit
    }

    @Test fun productionGatewayAsksForCredentialsThenAPhoneNumberWhileOffline() = runBlocking {
        var credentials: TelegramCredentials? = null
        var client: TdlClient? = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gateway = TdlibGateway(
            environment = TdlibEnvironment(
                File(scratch, "db"), File(scratch, "files"), "en", "test device", "test", "1.0",
            ),
            credentials = { credentials },
            databaseKey = { ByteArray(32) { 5 } },
            memory = object : SessionMemory {
                override suspend fun wasAuthorized() = false
                override suspend fun setAuthorized(value: Boolean) = Unit
            },
            scope = scope,
            clientFactory = { TdlClient.create().also { client = it } },
        )
        try {
            // Regression check: without credentials, none of these calls may block.
            withTimeout(15_000) {
                gateway.setNetwork(GatewayNetwork.NONE)
                gateway.start()
                gateway.setNetwork(GatewayNetwork.NONE)
            }
            withTimeout(30_000) { gateway.authState.first { it == TelegramAuthState.NeedsApiCredentials } }

            // Syntactically valid placeholders; the client stays offline throughout.
            credentials = TelegramCredentials(1, "0".repeat(32))
            withTimeout(15_000) { gateway.start() }
            val state = withTimeout(30_000) {
                gateway.authState.first { it == TelegramAuthState.WaitingForPhoneNumber || it is TelegramAuthState.Failed }
            }
            assertEquals(TelegramAuthState.WaitingForPhoneNumber, state)
            assertTrue("the session database is private", File(scratch, "db").listFiles().orEmpty().isNotEmpty())
            withTimeout(15_000) { gateway.setNetwork(GatewayNetwork.NONE) }
        } finally {
            withTimeoutOrNull(10_000) { client?.close() }
            scope.cancel()
        }
    }

    private fun jpeg(file: File) = file.apply {
        outputStream().use { noise(3, 64).compress(Bitmap.CompressFormat.JPEG, 90, it) }
    }

    @Test fun mediaStoreExportIsDiscoveredReadAndRemoved() = runBlocking {
        val source = MediaStoreSource(context, Dispatchers.IO)
        val exporter = MediaStoreExporter(context)
        assertEquals(MediaAccess.FULL, source.access())
        val file = jpeg(File(scratch, "in.jpg"))
        val name = "ptg-test-${UUID.randomUUID()}.jpg"
        val folder = exporter.targetFolder(MediaKind.PHOTO, "Pictures/PtgDeviceTest/")
        val uri = exporter.export(file, MediaKind.PHOTO, MediaMetadata(name, "image/jpeg", dateTakenMs = 1_700_000_000_000), folder)
        try {
            val found = source.scan().single { it.displayName == name }
            assertEquals("Pictures/PtgDeviceTest/", found.relativePath)
            assertEquals(file.length(), found.sizeBytes)
            assertNotNull(source.stamp(found.uri, found.origin))
            source.open(found.uri, found.origin, offset = 10).use {
                assertArrayEquals(file.readBytes().copyOfRange(10, file.length().toInt()), it.stream.readBytes())
            }
            assertTrue(exporter.findByName(MediaKind.PHOTO, folder, name).single().createdByThisApp)
        } finally {
            assertTrue(exporter.delete(uri))
        }
        assertTrue(source.scan().none { it.displayName == name })
    }

    @Test fun locationIsRemovedFromAnExportedPhotoCopy() {
        val file = jpeg(File(scratch, "gps.jpg"))
        ExifInterface(file).apply {
            setLatLong(51.5007, -0.1246)
            saveAttributes()
        }
        assertNotNull(ExifInterface(file).latLong)

        val clean = AndroidLocationStripper().strip(file, "image/jpeg", File(scratch, "out"))

        assertNull(ExifInterface(clean).latLong)
        assertNull(ExifInterface(clean).getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        assertNotNull("the original is untouched", ExifInterface(file).latLong)
    }

    @Test fun locationIsRemovedFromAnExportedVideoCopy() {
        val video = File(scratch, "gps.mp4")
        encodeVideoWithLocation(video)
        assertNotNull(videoMetadata(video, MediaMetadataRetriever.METADATA_KEY_LOCATION))

        val clean = AndroidLocationStripper().strip(video, "video/mp4", File(scratch, "out"))

        assertNull(videoMetadata(clean, MediaMetadataRetriever.METADATA_KEY_LOCATION))
        assertEquals("160", videoMetadata(clean, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
    }

    private fun videoMetadata(file: File, key: Int): String? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            return retriever.extractMetadata(key)
        } finally {
            retriever.release()
        }
    }

    private fun encodeVideoWithLocation(output: File) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 160, 128).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 200_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 10)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = encoder.createInputSurface()
        encoder.start()
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setLocation(51.5f, -0.12f)
        var track = -1
        val info = MediaCodec.BufferInfo()
        fun drain(untilEnd: Boolean) {
            var idle = 0
            while (true) {
                val index = encoder.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                } else if (index >= 0) {
                    val buffer = encoder.getOutputBuffer(index)!!
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        muxer.writeSampleData(track, buffer, info)
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                } else if (!untilEnd || ++idle > 500) {
                    return
                }
            }
        }
        repeat(12) { frame ->
            val canvas: Canvas = if (Build.VERSION.SDK_INT >= 26) surface.lockHardwareCanvas() else surface.lockCanvas(null)
            canvas.drawColor(if (frame % 2 == 0) Color.BLUE else Color.GREEN)
            canvas.drawCircle(20f + frame * 8, 60f, 18f, Paint().apply { color = Color.WHITE })
            surface.unlockCanvasAndPost(canvas)
            Thread.sleep(40)
            drain(untilEnd = false)
        }
        encoder.signalEndOfInputStream()
        drain(untilEnd = true)
        encoder.stop()
        encoder.release()
        surface.release()
        muxer.stop()
        muxer.release()
    }
}
