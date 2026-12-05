package eu.kanade.presentation.util

// Keep the presentation entry point for existing callers; downloads share the app-level utility.
fun formatChapterNumber(chapterNumber: Double): String =
    eu.kanade.tachiyomi.util.chapter.formatChapterNumber(chapterNumber)
