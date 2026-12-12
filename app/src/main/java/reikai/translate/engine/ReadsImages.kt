package reikai.translate.engine

/** An engine whose model can look at a picture: asked one question about one JPEG, it answers in text. */
interface ReadsImages {
    /** How the model in use gives a box on an image, so a reader can ask for it the way the model was trained. */
    val boxes: BoxStyle

    /**
     * Whether Find speech bubbles on Automatic lets the phone's detector lead it: a model on the user's own machine
     * is likely small, and a small model reads far better led by the phone.
     */
    val ledByDefault: Boolean get() = false

    /**
     * Throws [TranslationFailure] when the server cannot be asked or refuses, and [IllegalArgumentException] when its
     * answer cannot be read.
     */
    suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String

    /** As [askAboutImage], for a question whose answer is kept for a later run only when [usable] takes it. */
    suspend fun askAboutImage(jpeg: ByteArray, prompt: String, usable: (String) -> Boolean): String =
        askAboutImage(jpeg, prompt)
}

enum class BoxStyle {
    /** `[x0, y0, x1, y1]` in pixels of the image sent: Claude, GPT. */
    PIXELS,

    /** `box_2d: [ymin, xmin, ymax, xmax]` in 0 to 1000, y first: Gemini, and Gemma, trained the same way. */
    YX_1000,

    /** `[x0, y0, x1, y1]` in 0 to 1000: Qwen's vision models. */
    XY_1000,
}

/** The box convention a model was trained on, by its name, since one OpenAI-compatible server may run any model. */
fun boxStyleOf(model: String): BoxStyle = when {
    model.contains("gemini", ignoreCase = true) || model.contains("gemma", ignoreCase = true) -> BoxStyle.YX_1000
    model.contains("qwen", ignoreCase = true) -> BoxStyle.XY_1000
    else -> BoxStyle.PIXELS
}
