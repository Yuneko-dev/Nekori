package tachiyomi.data.novel

import eu.kanade.domain.chapter.model.toSChapter
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelStructure
import tachiyomi.domain.novel.repository.NovelStructureRepository

/** Real SQLite rows, memberships and rollback; never touches device/application data. */
class ChapterStructureAtomicityTest {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `failure after section replacement rolls back added updated and removed chapter rows`(cancel: Boolean) =
        runBlocking {
            SourceMetadataSqlFixture.create().use { db ->
                val work = db.work()
                val first = db.chapter(work, "/first")
                val removed = db.chapter(work, "/removed")
                val original = listOf(first, removed)
                val beforeStructure = NovelStructure(
                    NovelLayout.VOLUME,
                    0,
                    original.associate { it.url to "Old volume" },
                )
                db.structure.replace(work.id, beforeStructure, original)
                val beforeRows = db.chapters.getChapterByMangaId(work.id)
                val beforeSnapshot = db.structure.get(work.id)
                val failingStructure = object : NovelStructureRepository by db.structure {
                    override suspend fun replace(mangaId: Long, structure: NovelStructure, chapters: List<Chapter>) {
                        db.structure.replace(mangaId, structure, chapters)
                        if (cancel) throw CancellationException("Injected after membership write")
                        error("Injected after membership write")
                    }
                }
                val repository = ChapterRepositoryImpl(db.database, failingStructure)
                val added = Chapter.create().copy(mangaId = work.id, url = "/new", name = "New chapter")
                val replacement = NovelStructure(
                    NovelLayout.VOLUME,
                    0,
                    mapOf(first.url to "New volume", added.url to "New volume"),
                )
                val failure = assertThrows<IllegalStateException> {
                    repository.updateFromRemote(
                        mangaId = work.id,
                        novelStructure = replacement,
                        removedIds = listOf(removed.id),
                        added = listOf(added),
                        updated = listOf(ChapterUpdate(first.id) { name = "Changed title" }),
                    )
                }
                assertEquals(cancel, failure is CancellationException)
                assertEquals(beforeRows, db.chapters.getChapterByMangaId(work.id))
                assertEquals(beforeSnapshot, db.structure.get(work.id))
            }
        }

    @Test
    fun `cancellation requested after section write is checked before commit`() = runBlocking {
        SourceMetadataSqlFixture.create().use { db ->
            val work = db.work()
            val saved = db.chapter(work, "/49")
            db.structure.replace(
                work.id,
                NovelStructure(NovelLayout.VOLUME, 0, mapOf(saved.url to "Volume")),
                listOf(saved),
            )
            val beforeSnapshot = db.structure.get(work.id)
            val cancellingStructure = object : NovelStructureRepository by db.structure {
                override suspend fun replace(mangaId: Long, structure: NovelStructure, chapters: List<Chapter>) {
                    db.structure.replace(mangaId, structure, chapters)
                    currentCoroutineContext().cancel()
                }
            }
            supervisorScope {
                val operation = async {
                    ChapterRepositoryImpl(db.database, cancellingStructure).updateFromRemote(
                        mangaId = work.id,
                        novelStructure = NovelStructure(
                            NovelLayout.VOLUME,
                            0,
                            mapOf(saved.url to "Volume", "/50" to "Volume"),
                        ),
                        removedIds = emptyList(),
                        added = listOf(Chapter.create().copy(mangaId = work.id, url = "/50", name = "Chapter 50")),
                        updated = emptyList(),
                    )
                }
                assertThrows<CancellationException> { operation.await() }
            }
            assertEquals(listOf(saved), db.chapters.getChapterByMangaId(work.id))
            assertEquals(beforeSnapshot, db.structure.get(work.id))
        }
    }

    @Test
    fun `invalid incomplete structure cannot commit a newly inserted chapter`() = runBlocking {
        SourceMetadataSqlFixture.create().use { db ->
            val work = db.work()
            val saved = db.chapter(work, "/49")
            val structure = NovelStructure(NovelLayout.VOLUME, 0, mapOf(saved.url to "Volume"))
            db.structure.replace(work.id, structure, listOf(saved))
            val beforeSnapshot = db.structure.get(work.id)
            assertThrows<IllegalArgumentException> {
                db.chapters.updateFromRemote(
                    mangaId = work.id,
                    novelStructure = structure,
                    removedIds = emptyList(),
                    added = listOf(Chapter.create().copy(mangaId = work.id, url = "/50", name = "Chapter 50")),
                    updated = emptyList(),
                )
            }
            assertEquals(listOf(saved), db.chapters.getChapterByMangaId(work.id))
            assertEquals(beforeSnapshot, db.structure.get(work.id))
        }
    }

    @Test
    fun `authoritative unchanged chapter refresh repairs orphan membership preserving progress`() = runBlocking {
        SourceMetadataSqlFixture.create().use { db ->
            val work = db.work()
            val saved = db.chapter(work, "/49")
            db.structure.replace(
                work.id,
                NovelStructure(NovelLayout.VOLUME, 0, mapOf(saved.url to "Volume")),
                listOf(saved),
            )
            val orphan = db.chapter(work, "/50")
            db.chapters.update(ChapterUpdate(orphan.id) { sourceOrder = 1L })
            val before = db.chapters.getChapterByMangaId(work.id)
            val incoming = before.sortedBy { it.sourceOrder }.map(Chapter::toSChapter)
            val authoritative = NovelStructure(NovelLayout.VOLUME, 0, before.associate { it.url to "Volume" })

            db.sync().await(incoming, work, mockk(relaxed = true), novelStructureOverride = authoritative)

            val after = db.chapters.getChapterByMangaId(work.id)
            assertEquals(before, after)
            assertEquals(setOf(saved.id, orphan.id), db.structure.get(work.id)!!.chapterIds("Volume"))
            before.forEach { old ->
                val current = after.single { it.id == old.id }
                assertEquals(old.read, current.read)
                assertEquals(old.bookmark, current.bookmark)
                assertEquals(old.lastPageRead, current.lastPageRead)
            }
        }
    }
}
