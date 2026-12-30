package eu.kanade.tachiyomi.ui.library.sort

import eu.kanade.tachiyomi.data.library.ai.LibrarySortManager
import eu.kanade.tachiyomi.data.library.ai.LibrarySortManager.Novel
import eu.kanade.tachiyomi.data.library.ai.LibrarySortManager.Task
import eu.kanade.tachiyomi.ui.library.sort.LibrarySortViewModel.Scope
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.model.LibraryAiRank
import tachiyomi.domain.library.repository.LibraryAiRepository
import tachiyomi.domain.library.service.LibraryPreferences

@OptIn(ExperimentalCoroutinesApi::class)
class LibrarySortViewModelTest {
    private val run = MutableStateFlow<LibrarySortManager.State>(LibrarySortManager.State.Idle)
    private val manager = mockk<LibrarySortManager>(relaxed = true) {
        every { state } returns run
        coEvery { loadLibrary() } returns LibrarySortManager.Library(
            novels = listOf(Novel(1, "A", setOf(5)), Novel(2, "B", emptySet()), Novel(3, "C", setOf(5))),
            categories = listOf(Category(5, "Xianxia", 1, 0)),
        )
    }
    private val repository = mockk<LibraryAiRepository> {
        every { getRankWishesAsFlow() } returns flowOf(listOf("dark"))
        every { getRanksAsFlow(any()) } returns flowOf(emptyMap())
        every { getRanksAsFlow("dark") } returns flowOf(mapOf(1L to LibraryAiRank(20, ""), 2L to LibraryAiRank(80, "")))
        every { getMoodsAsFlow() } returns flowOf(emptyMap())
    }

    @BeforeEach
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `the screen loads when it is opened during a run`() {
        run.value = LibrarySortManager.State.Running(Task.MOODS, 20, 60)
        val viewModel = viewModel()
        viewModel.state.value.library?.novels?.size shouldBe 3
        run.value = LibrarySortManager.State.Running(Task.MOODS, 40, 60)
        coVerify(exactly = 1) { manager.loadLibrary() }
        run.value = LibrarySortManager.State.Idle
        coVerify(exactly = 2) { manager.loadLibrary() }
    }

    @Test
    fun `new novels are offered first, and a selection before them`() {
        viewModel().state.value.scope shouldBe Scope.UNCATEGORIZED
        val state = viewModel(selection = setOf(1, 3), categoryId = 5).state.value
        state.scope shouldBe Scope.SELECTION
        state.novelsByScope.mapValues { (_, novels) -> novels.map { it.id } } shouldBe mapOf(
            Scope.SELECTION to listOf(1L, 3L),
            Scope.UNCATEGORIZED to listOf(2L),
            Scope.CATEGORY to listOf(1L, 3L),
            Scope.LIBRARY to listOf(1L, 2L, 3L),
        )
    }

    @Test
    fun `only novels without a score count as open`() {
        val viewModel = viewModel()
        viewModel.update { it.copy(task = Task.RANKING, scope = Scope.LIBRARY, wish = " dark ") }
        val state = viewModel.state.value
        state.openCount shouldBe 1
        state.rankedNovels.map { it.first.id } shouldBe listOf(2L, 1L)
        state.copy(again = true).openCount shouldBe 3
        state.copy(wish = " ").canStart shouldBe false
    }

    private fun viewModel(selection: Set<Long> = emptySet(), categoryId: Long? = null) = LibrarySortViewModel(
        selectedIds = selection,
        categoryId = categoryId,
        manager = manager,
        sorter = mockk(relaxed = true),
        repository = repository,
        getCategories = mockk(relaxed = true),
        setSortModeForCategory = mockk(relaxed = true),
        libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
    )
}
