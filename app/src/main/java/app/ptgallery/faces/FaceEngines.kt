package app.ptgallery.faces

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.faces.Embeddings
import app.ptgallery.common.faces.FaceAlignment
import app.ptgallery.common.faces.FaceLandmarks
import app.ptgallery.common.faces.Point
import app.ptgallery.common.io.Hashing
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.tensorflow.lite.Interpreter

/** Describes the bundled embedding model. Change [id] whenever the model or preprocessing changes. */
data class FaceModelSpec(
    val id: String,
    val assetName: String,
    val sha256: String,
    val inputSize: Int,
    val embeddingSize: Int,
) {
    companion object {
        /** See THIRD_PARTY_NOTICES.md for origin, licence and training-data caveats. */
        val MOBILE_FACE_NET = FaceModelSpec(
            id = "mobilefacenet-192-v1",
            assetName = "mobilefacenet.tflite",
            sha256 = "d8ba40c0127fb8ca9917e8fddc79bbbda063657bc92a496d34da0bc8a760443b",
            inputSize = FaceAlignment.CROP_SIZE,
            embeddingSize = 192,
        )
    }
}

data class DetectedFace(
    val bounds: Rect,
    /** Null when the eyes were not located, which makes alignment impossible. */
    val landmarks: FaceLandmarks?,
    val yawDegrees: Float,
    val pitchDegrees: Float,
    val hasNose: Boolean,
    val hasMouth: Boolean,
)

/** [close] only releases memory; the next call sets the engine up again. */
interface FaceDetectorEngine : AutoCloseable {
    suspend fun detect(upright: Bitmap): List<DetectedFace>
}

interface FaceEmbedder : AutoCloseable {
    val model: FaceModelSpec

    /** @param alignedFaces square crops of [FaceModelSpec.inputSize]. @return unit vectors. */
    fun embed(alignedFaces: List<Bitmap>): List<FloatArray>
}

/** Google ML Kit (bundled model), used only to locate faces and landmarks, entirely on device. */
class MlKitFaceDetector : FaceDetectorEngine {
    /** Created on first use and again after [close]: a closed ML Kit client rejects every image. */
    private var client: FaceDetector? = null

    @Synchronized
    private fun client(): FaceDetector = client ?: FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.08f)
            .build(),
    ).also { client = it }

    override suspend fun detect(upright: Bitmap): List<DetectedFace> = suspendCancellableCoroutine { continuation ->
        client().process(InputImage.fromBitmap(upright, 0))
            .addOnSuccessListener { faces -> continuation.resume(faces.map { it.toDetected() }) }
            .addOnFailureListener { continuation.resumeWithException(AppException(AppError.Unexpected("FaceDetector"), it)) }
    }

    private fun Face.toDetected(): DetectedFace {
        fun point(type: Int): Point? = getLandmark(type)?.position?.let { Point(it.x, it.y) }
        val eyeA = point(FaceLandmark.LEFT_EYE)
        val eyeB = point(FaceLandmark.RIGHT_EYE)
        val mouthA = point(FaceLandmark.MOUTH_LEFT)
        val mouthB = point(FaceLandmark.MOUTH_RIGHT)
        val nose = point(FaceLandmark.NOSE_BASE)
        val landmarks = if (eyeA != null && eyeB != null) {
            // Order by image position, independent of whose "left" the detector means.
            val (left, right) = if (eyeA.x <= eyeB.x) eyeA to eyeB else eyeB to eyeA
            val mouth = if (mouthA != null && mouthB != null) {
                if (mouthA.x <= mouthB.x) mouthA to mouthB else mouthB to mouthA
            } else {
                null
            }
            FaceLandmarks(left, right, nose, mouth?.first, mouth?.second)
        } else {
            null
        }
        return DetectedFace(
            Rect(boundingBox), landmarks, headEulerAngleY, headEulerAngleX, nose != null,
            mouthA != null && mouthB != null,
        )
    }

    @Synchronized
    override fun close() {
        client?.close()
        client = null
    }
}

/** Runs the embedding model with LiteRT on the CPU. */
class LiteRtFaceEmbedder(
    private val context: Context,
    override val model: FaceModelSpec = FaceModelSpec.MOBILE_FACE_NET,
) : FaceEmbedder {
    private var interpreter: Interpreter? = null

    private fun interpreter(): Interpreter = interpreter ?: run {
        val buffer = context.assets.openFd(model.assetName).use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { stream ->
                stream.channel.map(FileChannel.MapMode.READ_ONLY, descriptor.startOffset, descriptor.declaredLength)
            }
        }
        val bytes = ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }
        // Refuse to run a model that is not the one documented and reviewed.
        check(Hashing.sha256Hex(bytes) == model.sha256) { "Unexpected face model" }
        Interpreter(buffer, Interpreter.Options().setNumThreads(2)).also { interpreter = it }
    }

    @Synchronized
    override fun embed(alignedFaces: List<Bitmap>): List<FloatArray> {
        if (alignedFaces.isEmpty()) return emptyList()
        val runtime = interpreter()
        val shape = runtime.getInputTensor(0).shape()
        // The published graph has a fixed batch of two.
        val batch = shape[0]
        check(shape[1] == model.inputSize && shape[2] == model.inputSize && shape[3] == 3)
        val size = model.inputSize
        val input = ByteBuffer.allocateDirect(batch * size * size * 3 * 4).order(ByteOrder.nativeOrder())
        val pixels = IntArray(size * size)
        return alignedFaces.chunked(batch).flatMap { group ->
            input.rewind()
            for (slot in 0 until batch) {
                val face = group.getOrElse(slot) { group.last() }
                require(face.width == size && face.height == size)
                face.getPixels(pixels, 0, size, 0, 0, size, size)
                for (pixel in pixels) {
                    input.putFloat((((pixel shr 16) and 0xFF) - 127.5f) / 128f)
                    input.putFloat((((pixel shr 8) and 0xFF) - 127.5f) / 128f)
                    input.putFloat(((pixel and 0xFF) - 127.5f) / 128f)
                }
            }
            input.rewind()
            val output = Array(batch) { FloatArray(model.embeddingSize) }
            runtime.run(input, output)
            group.indices.map { Embeddings.l2Normalize(output[it]) }
        }
    }

    @Synchronized
    override fun close() {
        interpreter?.close()
        interpreter = null
    }
}

object FaceCrops {
    /** Rotates and scales the face so its landmarks sit where the model expects them. */
    fun align(source: Bitmap, landmarks: FaceLandmarks): Bitmap {
        val transform = FaceAlignment.transformFor(landmarks)
        val matrix = Matrix().apply {
            setValues(floatArrayOf(transform.a, -transform.b, transform.tx, transform.b, transform.a, transform.ty, 0f, 0f, 1f))
        }
        val size = FaceAlignment.CROP_SIZE
        return createBitmap(size, size).also {
            Canvas(it).drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }
    }

    fun luminance(bitmap: Bitmap): IntArray {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return IntArray(pixels.size) {
            val p = pixels[it]
            (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
        }
    }
}
