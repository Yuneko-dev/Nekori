package tachiyomi.domain.chapter.model

import tachiyomi.domain.novel.model.NovelStructureSnapshot

/** Chapter rows and their section memberships read from the same committed database snapshot. */
data class ChapterListSnapshot(
    val chapters: List<Chapter>,
    val structure: NovelStructureSnapshot?,
)
