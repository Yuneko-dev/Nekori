package eu.kanade.tachiyomi.data.library.ai

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.category.model.Category

class CategoryPlanTest {
    private val categories = listOf(category(1, "Xianxia"), category(2, "LitRPG"))
    private val suggestions = mapOf(10L to listOf("Xianxia"), 11L to listOf("Cozy"), 12L to emptyList())
    private val novels = listOf(novel(10, 1), novel(11, 2), novel(12))

    private fun plan(replace: Boolean = false) =
        CategoryPlan.create(novels, categories, suggestions, listOf("Cozy", "Unused"), replace)

    @Test
    fun `only novels that would move are changed`() {
        plan().changes shouldBe mapOf(11L to setOf("Cozy"))
        plan().usedNewCategories shouldBe listOf("Cozy")
    }

    @Test
    fun `a novel without a suggestion keeps its categories even when they are replaced`() {
        val plan = CategoryPlan.create(
            listOf(novel(10, 1, 2), novel(12, 1)),
            categories,
            suggestions,
            emptyList(),
            true,
        )
        plan.changes shouldBe mapOf(10L to setOf("Xianxia"))
    }

    @Test
    fun `turning down a new category leaves its novels where they are`() {
        val plan = plan().allowNewCategory("Cozy", false)
        plan.changes shouldBe emptyMap()
        plan.usedNewCategories shouldBe emptyList()
        plan.availableCategories shouldBe listOf("Xianxia", "LitRPG", "Unused")
        plan.allowNewCategory("Cozy", true) shouldBe plan()
    }

    @Test
    fun `the user can leave novels out and choose other categories`() {
        plan().select(11, false).changes shouldBe emptyMap()
        plan().selectAll(false).setCategories(12, setOf("LitRPG")).changes shouldBe mapOf(12L to setOf("LitRPG"))
    }

    private fun category(id: Long, name: String) = Category(id, name, id, 0)

    private fun novel(id: Long, vararg categoryIds: Long) =
        LibrarySortManager.Novel(id, "Novel $id", categoryIds.toSet())
}
