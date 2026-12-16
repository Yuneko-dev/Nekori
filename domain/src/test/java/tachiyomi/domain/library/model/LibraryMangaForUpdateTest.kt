package tachiyomi.domain.library.model

import eu.kanade.tachiyomi.source.model.UpdateStrategy
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class LibraryMangaForUpdateTest {

    @Test
    fun `live source type takes precedence over stored type`() {
        novelManga().matchesNovelRestriction(restrictToNovel = true, liveSourceIsNovel = false) shouldBe false
        novelManga().matchesNovelRestriction(restrictToNovel = false, liveSourceIsNovel = false) shouldBe true
    }

    @Test
    fun `stored type is used when the source is unavailable`() {
        novelManga().matchesNovelRestriction(restrictToNovel = true, liveSourceIsNovel = null) shouldBe true
        novelManga().matchesNovelRestriction(restrictToNovel = false, liveSourceIsNovel = null) shouldBe false
    }

    private fun novelManga() = LibraryMangaForUpdate(
        id = 1,
        source = 2,
        url = "novel-path",
        title = "Novel",
        status = 0,
        favoriteAt = Instant.fromEpochMilliseconds(0),
        lastUpdate = null,
        nextUpdate = null,
        updateStrategy = UpdateStrategy.ALWAYS_UPDATE,
        totalChapters = 0,
        readCount = 0,
        categories = emptyList(),
        isNovel = true,
    )
}
