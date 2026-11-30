package app.ptgallery.common.faces

import kotlin.math.abs
import kotlin.math.sqrt

object Embeddings {
    fun l2Normalize(vector: FloatArray): FloatArray {
        var sum = 0.0
        for (v in vector) sum += v * v
        val norm = sqrt(sum.coerceAtLeast(1e-12)).toFloat()
        return FloatArray(vector.size) { vector[it] / norm }
    }

    fun dot(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "Embedding sizes differ" }
        var sum = 0f
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }

    fun cosine(a: FloatArray, b: FloatArray): Float = dot(l2Normalize(a), l2Normalize(b))
}

data class Point(val x: Float, val y: Float)

/** Maps source (x, y) to (a*x - b*y + tx, b*x + a*y + ty): rotation, uniform scale, translation. */
data class SimilarityTransform(val a: Float, val b: Float, val tx: Float, val ty: Float) {
    fun map(p: Point) = Point(a * p.x - b * p.y + tx, b * p.x + a * p.y + ty)
}

data class FaceLandmarks(
    val leftImageEye: Point,
    val rightImageEye: Point,
    val nose: Point? = null,
    val leftImageMouth: Point? = null,
    val rightImageMouth: Point? = null,
)

object FaceAlignment {
    const val CROP_SIZE = 112

    /** Canonical 112x112 landmark positions (ArcFace template), in image-left to image-right order. */
    private val templateEyeLeft = Point(38.2946f, 51.6963f)
    private val templateEyeRight = Point(73.5318f, 51.5014f)
    private val templateNose = Point(56.0252f, 71.7366f)
    private val templateMouthLeft = Point(41.5493f, 92.3655f)
    private val templateMouthRight = Point(70.7299f, 92.2041f)

    fun transformFor(face: FaceLandmarks): SimilarityTransform {
        val pairs = buildList {
            add(face.leftImageEye to templateEyeLeft)
            add(face.rightImageEye to templateEyeRight)
            face.nose?.let { add(it to templateNose) }
            face.leftImageMouth?.let { add(it to templateMouthLeft) }
            face.rightImageMouth?.let { add(it to templateMouthRight) }
        }
        return leastSquares(pairs)
    }

    /** Closed-form least-squares similarity transform (no reflection). */
    fun leastSquares(pairs: List<Pair<Point, Point>>): SimilarityTransform {
        require(pairs.size >= 2) { "Need at least two landmark pairs" }
        val n = pairs.size.toFloat()
        val sx = pairs.sumOf { it.first.x.toDouble() }.toFloat() / n
        val sy = pairs.sumOf { it.first.y.toDouble() }.toFloat() / n
        val dx = pairs.sumOf { it.second.x.toDouble() }.toFloat() / n
        val dy = pairs.sumOf { it.second.y.toDouble() }.toFloat() / n
        var numeratorA = 0f
        var numeratorB = 0f
        var denominator = 0f
        for ((source, target) in pairs) {
            val x = source.x - sx
            val y = source.y - sy
            val u = target.x - dx
            val v = target.y - dy
            numeratorA += x * u + y * v
            numeratorB += x * v - y * u
            denominator += x * x + y * y
        }
        require(denominator > 1e-6f) { "Degenerate landmarks" }
        val a = numeratorA / denominator
        val b = numeratorB / denominator
        return SimilarityTransform(a, b, dx - (a * sx - b * sy), dy - (b * sx + a * sy))
    }
}

data class FaceQualityInput(
    val boxMinSidePx: Int,
    val yawDegrees: Float,
    val pitchDegrees: Float,
    val hasBothEyes: Boolean,
    val hasNose: Boolean,
    val hasMouth: Boolean,
    val sharpness: Double,
)

enum class FaceRejectReason { TOO_SMALL, TURNED_AWAY, OCCLUDED, BLURRY }

/**
 * ML Kit's face detector reports no confidence score, so usable faces are selected by size,
 * pose, landmark visibility (an occlusion proxy) and sharpness.
 */
data class FaceQualityPolicy(
    val minSidePx: Int = 56,
    val maxYawDegrees: Float = 40f,
    val maxPitchDegrees: Float = 30f,
    val minSharpness: Double = 18.0,
) {
    fun reject(input: FaceQualityInput): FaceRejectReason? = when {
        input.boxMinSidePx < minSidePx -> FaceRejectReason.TOO_SMALL
        abs(input.yawDegrees) > maxYawDegrees || abs(input.pitchDegrees) > maxPitchDegrees ->
            FaceRejectReason.TURNED_AWAY

        !input.hasBothEyes || !input.hasNose || !input.hasMouth -> FaceRejectReason.OCCLUDED
        input.sharpness < minSharpness -> FaceRejectReason.BLURRY
        else -> null
    }

    /** 0..1 ranking used to pick representative faces. */
    fun score(input: FaceQualityInput): Float {
        val size = (input.boxMinSidePx / 224f).coerceAtMost(1f)
        val pose = 1f - (abs(input.yawDegrees) / 90f).coerceAtMost(1f)
        val sharp = (input.sharpness / 200.0).coerceAtMost(1.0).toFloat()
        return (size + pose + sharp) / 3f
    }
}

object Sharpness {
    /** Variance of the 4-neighbour Laplacian over a luminance image; low values mean blur. */
    fun laplacianVariance(luma: IntArray, width: Int, height: Int): Double {
        require(luma.size == width * height && width > 2 && height > 2)
        var sum = 0.0
        var sumSquares = 0.0
        var count = 0
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                val i = y * width + x
                val value = (luma[i - 1] + luma[i + 1] + luma[i - width] + luma[i + width] - 4 * luma[i]).toDouble()
                sum += value
                sumSquares += value * value
                count++
            }
        }
        val mean = sum / count
        return sumSquares / count - mean * mean
    }
}
