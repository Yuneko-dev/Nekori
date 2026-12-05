package eu.kanade.tachiyomi.util.chapter

import android.content.Context
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols

// DecimalFormat is mutable, and labels are formatted on both UI and download threads.
private val chapterNumberFormatter = ThreadLocal.withInitial {
    DecimalFormat(
        "#.###",
        DecimalFormatSymbols().apply { decimalSeparator = '.' },
    )
}

fun formatChapterNumber(chapterNumber: Double): String =
    requireNotNull(chapterNumberFormatter.get()).format(chapterNumber)

/** Display-only: never substitute this label into chapter metadata, content or storage identities. */
fun Context.chapterTitleOrNumber(name: String, chapterNumber: Double): String = name.ifBlank {
    if (chapterNumber.isFinite() && chapterNumber >= 0) {
        stringResource(MR.strings.display_mode_chapter, formatChapterNumber(chapterNumber))
    } else {
        stringResource(TDMR.strings.novel_status_bar_element_chapter)
    }
}
