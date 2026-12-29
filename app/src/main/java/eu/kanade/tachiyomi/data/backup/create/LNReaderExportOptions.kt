package eu.kanade.tachiyomi.data.backup.create

import dev.icerock.moko.resources.StringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR

data class LNReaderExportOptions(
    val categories: Boolean = true,
    val history: Boolean = true,
    val localNovels: Boolean = true,
    val covers: Boolean = true,
    val plugins: Boolean = true,
    val downloadedChapters: Boolean = false,
) {
    fun asBooleanArray() = booleanArrayOf(categories, history, localNovels, covers, plugins, downloadedChapters)

    data class Entry(
        val label: StringResource,
        val getter: (LNReaderExportOptions) -> Boolean,
        val setter: (LNReaderExportOptions, Boolean) -> LNReaderExportOptions,
    )

    companion object {
        val entries = listOf(
            Entry(MR.strings.categories, LNReaderExportOptions::categories) { options, enabled ->
                options.copy(categories = enabled)
            },
            Entry(TDMR.strings.lnreader_import_history, LNReaderExportOptions::history) { options, enabled ->
                options.copy(history = enabled)
            },
            Entry(TDMR.strings.lnreader_import_local_novels, LNReaderExportOptions::localNovels) { options, enabled ->
                options.copy(localNovels = enabled)
            },
            Entry(TDMR.strings.lnreader_export_covers, LNReaderExportOptions::covers) { options, enabled ->
                options.copy(covers = enabled)
            },
            Entry(TDMR.strings.lnreader_export_plugins, LNReaderExportOptions::plugins) { options, enabled ->
                options.copy(plugins = enabled)
            },
            Entry(MR.strings.downloaded_chapters, LNReaderExportOptions::downloadedChapters) { options, enabled ->
                options.copy(downloadedChapters = enabled)
            },
        )

        fun fromBooleanArray(array: BooleanArray) = LNReaderExportOptions(
            categories = array[0],
            history = array[1],
            localNovels = array[2],
            covers = array[3],
            plugins = array[4],
            downloadedChapters = array[5],
        )
    }
}
