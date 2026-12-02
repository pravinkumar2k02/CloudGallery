package app.ptgallery.common.gallery

/** The size of a video's picture on screen, in pixels. */
data class PictureSize(val width: Float, val height: Float)

/** How a video's picture is fitted to the screen, with the choices VLC offers, in its order. */
enum class VideoAspect(
    val label: String,
    /** The shape the video is stretched to, width over height; null keeps the video's own. */
    private val ratio: Float? = null,
) {
    /** The whole picture, as large as it fits. */
    BEST_FIT("Best fit"),

    /** Fills the screen in the video's own shape, cutting off what sticks out. */
    FIT_SCREEN("Fit screen"),

    /** Fills the screen exactly, stretching the picture. */
    FILL("Fill"),
    RATIO_16_9("16:9", 16f / 9),
    RATIO_4_3("4:3", 4f / 3),
    RATIO_16_10("16:10", 16f / 10),
    RATIO_221_1("2.21:1", 2.21f),
    RATIO_235_1("2.35:1", 2.35f),
    RATIO_239_1("2.39:1", 2.39f),
    RATIO_5_4("5:4", 5f / 4),

    /** One pixel of the video to one pixel of the screen. */
    ORIGINAL("Original"),
    ;

    fun next(): VideoAspect = entries[(ordinal + 1) % entries.size]

    /**
     * The picture is centred on the screen; whatever falls outside it is cut off.
     *
     * @param videoWidth the video's width in square pixels, before any turning by the user.
     * @param quarterTurned the user has turned the picture by 90 or 270 degrees.
     * @return the size on screen. Until the video's size is known, that of the screen.
     */
    fun pictureSize(
        screenWidth: Float,
        screenHeight: Float,
        videoWidth: Float,
        videoHeight: Float,
        quarterTurned: Boolean,
    ): PictureSize {
        val screen = PictureSize(screenWidth, screenHeight)
        if (this == FILL || videoWidth <= 0 || videoHeight <= 0 || screenWidth <= 0 || screenHeight <= 0) return screen
        // The video as it lies on screen.
        val width = if (quarterTurned) videoHeight else videoWidth
        val height = if (quarterTurned) videoWidth else videoHeight
        if (this == ORIGINAL) return PictureSize(width, height)
        val shape = ratio?.let { if (quarterTurned) 1 / it else it } ?: (width / height)
        val wider = shape > screenWidth / screenHeight
        // Fitting keeps the longer side on the screen; filling it lets that side stick out.
        return if (wider == (this != FIT_SCREEN)) {
            PictureSize(screenWidth, screenWidth / shape)
        } else {
            PictureSize(screenHeight * shape, screenHeight)
        }
    }
}
