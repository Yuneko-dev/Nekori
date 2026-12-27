package eu.kanade.tachiyomi.ui.library

internal fun libraryTagKey(tag: String, caseSensitive: Boolean): String =
    tag.trim().let { if (caseSensitive) it else it.lowercase() }

/** Active tags absent from this tab still need a chip so the user can remove the filter. */
internal fun libraryTagCounts(
    raw: List<Pair<String, Int>>,
    included: Set<String>,
    excluded: Set<String>,
    caseSensitive: Boolean,
): List<Pair<String, Int>> {
    val counts = mutableMapOf<String, Int>()
    for ((tag, count) in raw) {
        val key = libraryTagKey(tag, caseSensitive)
        counts[key] = (counts[key] ?: 0) + count
    }
    for (tag in included + excluded) counts.putIfAbsent(libraryTagKey(tag, caseSensitive), 0)
    return counts.toList()
}

/** Title-case a raw genre tag for display ("dark fantasy" -> "Dark Fantasy"). */
internal fun libraryTagLabel(tag: String): String {
    val lowered = tag.lowercase()
    val result = StringBuilder(lowered.length)
    var capitalizeNext = true
    for (c in lowered) {
        if (c.isWhitespace()) {
            capitalizeNext = true
            result.append(c)
        } else if (capitalizeNext) {
            result.append(c.titlecaseChar())
            capitalizeNext = false
        } else {
            result.append(c)
        }
    }
    return result.toString()
}
