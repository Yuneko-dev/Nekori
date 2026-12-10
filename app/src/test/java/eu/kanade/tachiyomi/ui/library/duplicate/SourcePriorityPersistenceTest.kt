package eu.kanade.tachiyomi.ui.library.duplicate

import eu.kanade.tachiyomi.ui.library.duplicate.DuplicateDetectionViewModel.SourceType
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.service.SourceManager

@OptIn(ExperimentalCoroutinesApi::class)
class SourcePriorityPersistenceTest {
    private val preferences = LibraryPreferences(InMemoryPreferenceStore())
    private val sourceManager = mockk<SourceManager> { every { sources } returns emptyFlow() }

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun open() = SourcePriorityViewModel(preferences, sourceManager, mockk())

    @Test
    fun `corrupt preference entries do not discard surviving duplicate priorities`() {
        preferences.sourceTypePriorities.set("JS:2;;OLD:5;STUB:bad;LOCAL:2:3;LOCAL:4")
        preferences.specificSourcePriorities.set("unknown:2;42:3;1:bad;missing;;${Long.MAX_VALUE}:7")

        val state = open().state.value
        state.typePriorities shouldBe mapOf(SourceType.JS to 2, SourceType.LOCAL to 4, SourceType.STUB to 0)
        state.sourcePriorities shouldBe mapOf(42L to 3, Long.MAX_VALUE to 7)
    }

    @Test
    fun `resetting one priority survives reopening without clearing unrelated choices`() {
        val editor = open()
        editor.setTypePriority(SourceType.LOCAL, 4)
        editor.setSourcePriority(17L, 5)
        editor.setTypePriority(SourceType.JS, 3)
        editor.setSourcePriority(29L, 2)
        editor.setTypePriority(SourceType.LOCAL, 0)
        editor.setSourcePriority(17L, 0)

        val restored = open().state.value
        restored.typePriorities shouldBe mapOf(SourceType.JS to 3, SourceType.LOCAL to 0, SourceType.STUB to 0)
        restored.sourcePriorities shouldBe mapOf(29L to 2)
    }
}
