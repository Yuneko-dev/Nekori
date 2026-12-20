package tachiyomi.data.novel

import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.ui.manga.ChapterList
import eu.kanade.tachiyomi.ui.manga.MangaViewModel
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterListSnapshot
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelStructure

class ChapterListObservationTest {
    @Test
    fun `structure-only authoritative repair updates the displayed chapter list without a manual refresh`() =
        runBlocking {
            SourceMetadataSqlFixture.create().use { db ->
                val work = db.work()
                val first = db.chapter(work, "/49")
                db.structure.replace(work.id, structure(listOf(first)), listOf(first))
                val orphan = db.chapter(work, "/50")
                db.chapters.update(ChapterUpdate(orphan.id) { sourceOrder = 1L })
                val rows = db.chapters.getChapterByMangaId(work.id)
                val interactor = GetMangaWithChapters(db.works, db.chapters)
                val observed = interactor.subscribeWithStructure(work.id, applyScanlatorFilter = true).produceIn(this)
                try {
                    val initial = withTimeout(5_000) { observed.receive() }
                    assertEquals(listOf(first.id), displayedIds(initial.first, initial.second))

                    db.sync().await(
                        rows.sortedBy { it.sourceOrder }.map(Chapter::toSChapter),
                        work,
                        mockk(relaxed = true),
                        novelStructureOverride = structure(rows),
                    )

                    val repaired = withTimeout(5_000) { observed.receive() }
                    assertEquals(rows, repaired.second.chapters)
                    assertEquals(rows, db.chapters.getChapterByMangaId(work.id))
                    assertEquals(setOf(first.id, orphan.id), displayedIds(repaired.first, repaired.second).toSet())
                } finally {
                    observed.cancel()
                }
            }
        }

    @Test
    fun `new subscriber sees a structure commit made after the initial screen read`() = runBlocking {
        SourceMetadataSqlFixture.create().use { db ->
            val work = db.work()
            val first = db.chapter(work, "/49")
            db.structure.replace(work.id, structure(listOf(first)), listOf(first))
            val orphan = db.chapter(work, "/50")
            val interactor = GetMangaWithChapters(db.works, db.chapters)
            val initial = interactor.awaitChaptersWithStructure(work.id)
            assertEquals(listOf(first.id), displayedIds(work, initial))

            // The screen is still Loading here. Its observer starts only after Success, and
            // must read current committed data rather than rely on a missed invalidation.
            db.structure.replace(work.id, structure(initial.chapters), initial.chapters)
            val current = withTimeout(5_000) { interactor.subscribeWithStructure(work.id).first() }

            assertEquals(initial.chapters, current.second.chapters)
            assertEquals(setOf(first.id, orphan.id), displayedIds(current.first, current.second).toSet())
        }
    }

    @Test
    fun `chapter and membership commit emits one coherent rendered generation`() = runBlocking {
        SourceMetadataSqlFixture.create().use { db ->
            val work = db.work()
            val first = db.chapter(work, "/49")
            db.structure.replace(work.id, structure(listOf(first)), listOf(first))
            val observed = db.chapters.getChapterListSnapshotAsFlow(work.id).produceIn(this)
            try {
                withTimeout(5_000) { observed.receive() }
                val added = Chapter.create().copy(mangaId = work.id, url = "/50", name = "Chapter 50")
                db.chapters.updateFromRemote(
                    mangaId = work.id,
                    novelStructure = structure(listOf(first, added)),
                    removedIds = emptyList(),
                    added = listOf(added),
                    updated = emptyList(),
                )

                val committed = withTimeout(5_000) { observed.receive() }
                assertEquals(2, committed.chapters.size)
                assertEquals(committed.chapters.map { it.id }.toSet(), displayedIds(work, committed).toSet())
            } finally {
                observed.cancel()
            }
        }
    }

    private fun structure(chapters: List<Chapter>) =
        NovelStructure(NovelLayout.VOLUME, 0, chapters.associate { it.url to "Volume" })

    private fun displayedIds(manga: Manga, snapshot: ChapterListSnapshot): List<Long> = MangaViewModel.State.Success(
        manga = manga,
        source = mockk(relaxed = true),
        isFromSource = false,
        chapters = snapshot.chapters.map { ChapterList.Item(it, Download.State.NOT_DOWNLOADED) },
        availableScanlators = emptySet(),
        excludedScanlators = emptySet(),
        isNovel = true,
        novelStructure = snapshot.structure,
        selectedSection = "Volume",
    ).displayedChapters.map { it.id }
}
