package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

object TtsImageAnnouncement {

    const val MODE_OFF = "off"
    const val MODE_IMAGE = "image"
    const val MODE_ALT = "alt"

    const val DEFAULT_PLACEHOLDER = "Image"

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val TERMINAL_PUNCTUATION = setOf('.', '!', '?', '…', '。', '！', '？')

    fun wireMode(mode: String?): String = when (mode) {
        MODE_IMAGE -> MODE_IMAGE
        MODE_ALT -> MODE_ALT
        else -> MODE_OFF
    }

    /**
     * Announcement text for one image: [MODE_ALT] leads with the image label so arbitrary alt text
     * stays identifiable as an image, [MODE_IMAGE] speaks only the label, and [MODE_OFF] returns null.
     */
    fun placeholderFor(mode: String?, alt: String?, imageLabel: String = DEFAULT_PLACEHOLDER): String? {
        val label = imageLabel.trim().ifEmpty { DEFAULT_PLACEHOLDER }
        return when (wireMode(mode)) {
            MODE_IMAGE -> punctuate(label)
            MODE_ALT -> {
                val cleaned = alt?.trim()?.replace(WHITESPACE_REGEX, " ")?.takeIf { it.isNotEmpty() }
                    ?: return punctuate(label)
                "${punctuate(label)} ${punctuate(cleaned)}"
            }
            else -> null
        }
    }

    private fun punctuate(text: String): String =
        if (text.last() in TERMINAL_PUNCTUATION) text else "$text."
}
