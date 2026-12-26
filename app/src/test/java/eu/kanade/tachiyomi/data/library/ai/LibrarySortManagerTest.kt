package eu.kanade.tachiyomi.data.library.ai

import android.content.Context
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.library.ai.LibrarySortManager.State
import eu.kanade.tachiyomi.data.library.ai.LibrarySortManager.Task
import eu.kanade.tachiyomi.data.translation.AiSettingsStore
import eu.kanade.tachiyomi.data.translation.LlmGenerator
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.AlternativeTitlesColumnAdapter
import tachiyomi.data.Chapter
import tachiyomi.data.ChapterThumbnailColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.History
import tachiyomi.data.InstantColumnAdapter
import tachiyomi.data.IntColumnAdapter
import tachiyomi.data.Manga
import tachiyomi.data.Manga_track
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.data.category.CategoryRepositoryImpl
import tachiyomi.data.library.LibraryAiRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.category.interactor.CreateCategoryWithName
import tachiyomi.domain.category.interactor.DeleteCategory
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.model.LibraryAiRank
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.translation.model.AIProvider
import tachiyomi.domain.translation.model.AIProviderType
import tachiyomi.domain.translation.model.LlmGenerationRequest
import tachiyomi.domain.translation.model.LlmResult
import tachiyomi.domain.translation.service.TranslationPreferences

class LibrarySortManagerTest {
    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private lateinit var manager: LibrarySortManager
    private lateinit var repository: LibraryAiRepositoryImpl
    private lateinit var categories: CategoryRepositoryImpl
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val generator = mockk<LlmGenerator>()
    private val requests = mutableListOf<LlmGenerationRequest>()

    @BeforeEach
    fun setUp() = runBlocking<Unit> {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
        database = Database(
            driver,
            historyAdapter = History.Adapter(read_atAdapter = InstantColumnAdapter),
            mangaAdapter = Manga.Adapter(
                remote_genreAdapter = StringListColumnAdapter,
                remote_update_strategyAdapter = UpdateStrategyColumnAdapter,
                remote_memoAdapter = MemoColumnAdapter,
                remote_alternative_titlesAdapter = AlternativeTitlesColumnAdapter,
                user_favorite_atAdapter = InstantColumnAdapter,
                state_chapter_last_updateAdapter = InstantColumnAdapter,
                state_chapter_next_updateAdapter = InstantColumnAdapter,
                state_cover_last_modifiedAdapter = InstantColumnAdapter,
            ),
            chapterAdapter = Chapter.Adapter(
                remote_date_uploadAdapter = InstantColumnAdapter,
                remote_memoAdapter = MemoColumnAdapter,
                user_last_page_readAdapter = IntColumnAdapter,
                state_date_fetchAdapter = InstantColumnAdapter,
                remote_thumbnailAdapter = ChapterThumbnailColumnAdapter,
            ),
            manga_trackAdapter = Manga_track.Adapter(
                start_dateAdapter = InstantColumnAdapter,
                finish_dateAdapter = InstantColumnAdapter,
            ),
        )
        val translation = TranslationPreferences(InMemoryPreferenceStore())
        val aiSettings = AiSettingsStore(translation, Json)
        aiSettings.saveProvider(AIProvider("a", "A", AIProviderType.OPENAI, "https://example.org/v1", "m"), "key")
        val manga = MangaRepositoryImpl(database)
        val libraryPreferences = LibraryPreferences(InMemoryPreferenceStore())
        repository = LibraryAiRepositoryImpl(database)
        categories = CategoryRepositoryImpl(database)
        manager = LibrarySortManager(
            context = mockk<Context>(relaxed = true),
            sorter = LibrarySorter(generator, aiSettings, translation),
            repository = repository,
            mangaRepository = manga,
            categoryRepository = categories,
            getCategories = GetCategories(categories),
            setMangaCategories = SetMangaCategories(manga, mockk(relaxed = true)),
            createCategoryWithName = CreateCategoryWithName(categories, libraryPreferences),
            deleteCategory = DeleteCategory(categories, libraryPreferences, mockk(relaxed = true)),
            sourceManager = mockk(relaxed = true),
            translationPreferences = translation,
            scope = scope,
        )
        (1L..3L).forEach { id ->
            driver.execute(
                null,
                """INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, remote_update_strategy,
                    remote_memo, user_favorite_at, user_notes, user_reader_flags, user_chapter_flags,
                    state_chapter_fetch_interval, state_initialized, state_is_novel)
                    VALUES ($id, 5, '/$id', 'Novel $id', 0, 0, x'7b7d', 1000, '', 0, 0, 0, 1, 1)""",
                0,
            ).await()
        }
        categories.insert(Category(0, "Xianxia", 1, 0, Category.CONTENT_TYPE_NOVEL))
        categories.insert(Category(0, "LitRPG", 2, 0, Category.CONTENT_TYPE_NOVEL))
        manga.setMangaCategories(1, listOf(idOf("Xianxia")))
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        driver.close()
    }

    @Test
    fun `suggestions change nothing until they are applied, and undo brings the library back`() = runBlocking<Unit> {
        answer(
            """{"novels":[{"id":101,"categories":["LitRPG"]},{"id":102,"categories":["Cozy"]},{"id":103,"categories":[]}]}""",
        )
        val before = placement()
        suggest(CategoryRules(maxNewCategories = 2))

        val plan = await<State.Review>().plan
        placement() shouldBe before
        names() shouldBe listOf("Xianxia", "LitRPG")
        plan.changes shouldBe mapOf(1L to setOf("LitRPG"), 2L to setOf("Cozy"))

        manager.applyPlan()
        await<State.Applied>().change.novelCount shouldBe 2
        placement() shouldBe mapOf(1L to setOf("Xianxia", "LitRPG"), 2L to setOf("Cozy"), 3L to emptySet())
        categories.getAll().last().contentType shouldBe Category.CONTENT_TYPE_NOVEL

        manager.undo()
        withTimeout(5_000) { while (names().size > 2) kotlinx.coroutines.delay(10) }
        placement() shouldBe before
    }

    @Test
    fun `replacing takes novels out of their old category`() = runBlocking<Unit> {
        answer(
            """{"novels":[{"id":101,"categories":["LitRPG"]},{"id":102,"categories":["Xianxia"]},{"id":103,"categories":[]}]}""",
        )
        suggest(CategoryRules(), replace = true)
        await<State.Review>()
        manager.applyPlan()
        await<State.Applied>()
        placement() shouldBe mapOf(1L to setOf("LitRPG"), 2L to setOf("Xianxia"), 3L to emptySet())
    }

    @Test
    fun `titles from a category are sent as examples only when allowed`() = runBlocking<Unit> {
        answer("""{"novels":[{"id":101,"categories":["Xianxia"]}]}""")
        val library = manager.loadLibrary()
        for (withExamples in listOf(true, false)) {
            manager.suggestCategories(
                library,
                library.novels.filter { it.id == 2L },
                LibrarySortManager.CategoryOptions(CategoryRules(), replace = false, withExamples = withExamples),
            )
            await<State.Review>()
            manager.reset()
        }
        requests[0].systemPrompt shouldContain "- Xianxia (for example: Novel 1)"
        ("Novel 1" in requests[1].systemPrompt) shouldBe false
    }

    @Test
    fun `a ranking asks only for novels without a score`() = runBlocking<Unit> {
        repository.saveRanks("dark", mapOf(1L to LibraryAiRank(90, "Grim"), 2L to LibraryAiRank(10, "Light")))
        answer("""{"novels":[{"id":101,"score":50,"reason":"Mixed"}]}""")
        val novels = manager.loadLibrary().novels

        manager.rank(novels, "dark", again = false)
        await<State.Saved>().novelCount shouldBe 1
        ("Novel 1" in requests.single().input) shouldBe false
        repository.getRanks("dark").mapValues { it.value.score } shouldBe mapOf(1L to 90, 2L to 10, 3L to 50)
        repository.getRanks("funny") shouldBe emptyMap()
        repository.getRankWishesAsFlow().first() shouldBe listOf("dark")

        manager.reset()
        manager.rank(novels, "dark", again = false)
        await<State.Saved>().novelCount shouldBe 0
        requests shouldHaveSize 1
    }

    @Test
    fun `moods are kept in order and go with their novel`() = runBlocking<Unit> {
        answer(
            """{"novels":[{"id":101,"moods":["Tense","Dark"]},{"id":102,"moods":["Cozy"]},{"id":103,"moods":["Dark"]}]}""",
        )
        manager.findMoods(manager.loadLibrary().novels, listOf("Cozy", "Dark", "Tense"), again = false)
        await<State.Saved>()
        repository.getMoods() shouldBe mapOf(1L to listOf("Tense", "Dark"), 2L to listOf("Cozy"), 3L to listOf("Dark"))
        driver.execute(null, "DELETE FROM manga WHERE id = 1", 0).await()
        repository.getMoods().keys shouldBe setOf(2L, 3L)
        repository.deleteAllMoods()
        repository.getMoods().values.shouldBeEmpty()
    }

    @Test
    fun `stopping keeps the suggestions found so far`() = runBlocking<Unit> {
        val secondRequest = CompletableDeferred<Unit>()
        coEvery { generator.generate(any(), any()) } coAnswers {
            requests += secondArg<LlmGenerationRequest>()
            if (requests.size > 1) {
                secondRequest.complete(Unit)
                awaitCancellation()
            }
            LlmResult.Success("""{"novels":[{"id":102,"categories":["LitRPG"]}]}""")
        }
        suggest(CategoryRules())
        withTimeout(5_000) { secondRequest.await() }
        manager.state.value.shouldBeInstanceOf<State.Running>().task shouldBe Task.CATEGORIES
        manager.stop()
        await<State.Review>().plan.changes shouldBe mapOf(2L to setOf("LitRPG"))
    }

    private suspend fun suggest(rules: CategoryRules, replace: Boolean = false) {
        val library = manager.loadLibrary()
        manager.suggestCategories(library, library.novels, LibrarySortManager.CategoryOptions(rules, replace, false))
    }

    private fun answer(text: String) {
        coEvery { generator.generate(any(), any()) } answers {
            requests += secondArg<LlmGenerationRequest>()
            LlmResult.Success(text)
        }
    }

    private suspend inline fun <reified T : State> await(): T = withTimeout(5_000) {
        val end = manager.state.first { it is T || it is State.Failed }
        end.shouldBeInstanceOf<T>()
    }

    private suspend fun names() = categories.getAll().filterNot { it.isSystemCategory }.map { it.name }

    private suspend fun idOf(name: String) = categories.getAll().first { it.name == name }.id

    private suspend fun placement(): Map<Long, Set<String>> {
        val library = manager.loadLibrary()
        val names = library.categories.associate { it.id to it.name }
        return library.novels.associate { novel -> novel.id to novel.categoryIds.map(names::getValue).toSet() }
    }
}
