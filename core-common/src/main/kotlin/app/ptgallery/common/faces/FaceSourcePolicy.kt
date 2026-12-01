package app.ptgallery.common.faces

import app.ptgallery.common.model.MediaKind

/**
 * What face grouping may look at: still images only. Videos, extracted video frames, video
 * thumbnails and animations are never analysed.
 */
object FaceSourcePolicy {
    /** Still-image types Android can decode. Animated variants are rejected when decoded. */
    val STILL_IMAGE_TYPES: Set<String> = setOf(
        "image/jpeg", "image/jpg", "image/pjpeg", "image/png", "image/webp", "image/heic", "image/heif",
        "image/avif", "image/bmp", "image/x-ms-bmp", "image/x-adobe-dng", "image/gif",
    )

    /** Types that can hold an animation, which only the platform decoder can tell apart. */
    private val MAY_BE_ANIMATED = setOf("image/gif", "image/webp", "image/avif")

    fun normalize(mimeType: String): String = mimeType.substringBefore(';').trim().lowercase()

    fun isStillImageType(mimeType: String): Boolean = normalize(mimeType) in STILL_IMAGE_TYPES

    fun mayBeAnimated(mimeType: String): Boolean = normalize(mimeType) in MAY_BE_ANIMATED

    /** The item-level rule, checked both when selecting work and again before decoding. */
    fun isEligible(kind: MediaKind, mimeType: String): Boolean = kind == MediaKind.PHOTO && isStillImageType(mimeType)

    /** True for MediaStore video collection URIs, which must never be decoded for faces. */
    fun isVideoUri(uri: String): Boolean {
        val segments = uri.substringBefore('?').split('/')
        return segments.any { it == "video" }
    }
}
