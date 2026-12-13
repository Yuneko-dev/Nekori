package tachiyomi.domain.novel.model

import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.model.SourceMetadata

val Manga.sourceMetadata: SourceMetadata.Work?
    get() = SourceMetadata.work(memo)

val Chapter.sourceMetadata: SourceMetadata.Chapter?
    get() = SourceMetadata.chapter(memo)
