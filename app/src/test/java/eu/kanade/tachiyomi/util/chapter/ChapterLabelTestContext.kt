package eu.kanade.tachiyomi.util.chapter

import android.content.Context
import dev.icerock.moko.resources.StringResource
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR

/** Resource boundary only: exercise production label formatting without an Android runtime. */
internal class ChapterLabelTestContext(var language: String = "en") : AutoCloseable {
    val context = mockk<Context>()

    init {
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        every { context.stringResource(any<StringResource>()) } answers {
            when (lastArg<StringResource>()) {
                TDMR.strings.novel_status_bar_element_chapter -> chapterWord()
                MR.strings.transition_no_next -> "No next chapter"
                else -> error("Unexpected test resource")
            }
        }
        every { context.stringResource(any<StringResource>(), *anyVararg()) } answers {
            val value = lastArg<Array<out Any>>().single().toString()
            when (arg<StringResource>(1)) {
                MR.strings.display_mode_chapter -> "${chapterWord()} $value"
                TDMR.strings.novel_downloads_chapter_format -> "${chapterWord()}: $value"
                TDMR.strings.reader_chapter_finished -> "Finished: $value"
                TDMR.strings.reader_next_chapter -> "Next: $value"
                else -> error("Unexpected test resource")
            }
        }
    }

    private fun chapterWord() = if (language == "vi") "Chương" else "Chapter"

    override fun close() = unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
}
