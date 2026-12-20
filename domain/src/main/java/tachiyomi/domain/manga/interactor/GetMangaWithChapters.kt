package tachiyomi.domain.manga.interactor

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterListSnapshot
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository

@Inject
class GetMangaWithChapters(
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
) {

    suspend fun subscribe(id: Long, applyScanlatorFilter: Boolean = false): Flow<Pair<Manga, List<Chapter>>> {
        return combine(
            mangaRepository.getMangaByIdAsFlow(id),
            chapterRepository.getChapterByMangaIdAsFlow(id, applyScanlatorFilter),
        ) { manga, chapters ->
            Pair(manga, chapters)
        }
    }

    suspend fun subscribeWithStructure(
        id: Long,
        applyScanlatorFilter: Boolean = false,
    ): Flow<Pair<Manga, ChapterListSnapshot>> = combine(
        mangaRepository.getMangaByIdAsFlow(id),
        chapterRepository.getChapterListSnapshotAsFlow(id, applyScanlatorFilter),
    ) { manga, snapshot -> manga to snapshot }

    suspend fun awaitChaptersWithStructure(
        id: Long,
        applyScanlatorFilter: Boolean = false,
    ): ChapterListSnapshot = chapterRepository.getChapterListSnapshot(id, applyScanlatorFilter)

    suspend fun awaitManga(id: Long): Manga {
        return mangaRepository.getMangaById(id)
    }

    suspend fun awaitChapters(id: Long, applyScanlatorFilter: Boolean = false): List<Chapter> {
        return chapterRepository.getChapterByMangaId(id, applyScanlatorFilter)
    }
}
