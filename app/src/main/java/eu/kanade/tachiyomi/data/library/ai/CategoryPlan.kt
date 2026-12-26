package eu.kanade.tachiyomi.data.library.ai

import tachiyomi.domain.category.model.Category

/**
 * The categories the AI suggests, as the user sees and edits them before anything is changed.
 *
 * Categories are named and not numbered here, because the new ones don't exist yet.
 */
data class CategoryPlan(
    val items: List<Item>,
    val existingCategories: List<String>,
    val newCategories: List<String>,
    val rejectedCategories: Set<String> = emptySet(),
    val replace: Boolean,
) {
    data class Item(
        val novelId: Long,
        val title: String,
        val current: Set<String>,
        val suggested: Set<String>,
        val isSelected: Boolean,
    )

    /** Every category a novel can be moved to. */
    val availableCategories: List<String> get() = existingCategories +
        newCategories.filterNot(rejectedCategories::contains)

    /** The categories [item] would get, without the new ones the user turned down. */
    fun targetOf(item: Item): Set<String> = item.suggested - rejectedCategories

    /** Whether applying the plan would do anything to [item]. */
    fun changes(item: Item): Boolean {
        val target = targetOf(item)
        return target.isNotEmpty() && if (replace) target != item.current else !item.current.containsAll(target)
    }

    /** The new categories of all novels to change. */
    val changes: Map<Long, Set<String>>
        get() = items.filter { it.isSelected && changes(it) }.associate { it.novelId to targetOf(it) }

    /** New categories without a novel are not created. */
    val usedNewCategories: List<String>
        get() = changes.values.flatten().toSet().let { used -> newCategories.filter(used::contains) }

    fun select(novelId: Long, isSelected: Boolean): CategoryPlan =
        copy(items = items.map { if (it.novelId == novelId) it.copy(isSelected = isSelected) else it })

    fun selectAll(isSelected: Boolean): CategoryPlan = copy(items = items.map { it.copy(isSelected = isSelected) })

    fun setCategories(novelId: Long, categories: Set<String>): CategoryPlan = copy(
        items = items.map { if (it.novelId == novelId) it.copy(suggested = categories, isSelected = true) else it },
    )

    fun allowNewCategory(name: String, isAllowed: Boolean): CategoryPlan =
        copy(rejectedCategories = if (isAllowed) rejectedCategories - name else rejectedCategories + name)

    companion object {
        fun create(
            novels: List<LibrarySortManager.Novel>,
            categories: List<Category>,
            suggestions: Map<Long, List<String>>,
            newCategories: List<String>,
            replace: Boolean,
        ): CategoryPlan {
            val nameById = categories.associate { it.id to it.name }
            return CategoryPlan(
                items = novels.map { novel ->
                    Item(
                        novelId = novel.id,
                        title = novel.title,
                        current = novel.categoryIds.mapNotNullTo(LinkedHashSet(), nameById::get),
                        suggested = suggestions[novel.id].orEmpty().toCollection(LinkedHashSet()),
                        isSelected = true,
                    )
                },
                existingCategories = categories.map { it.name },
                newCategories = newCategories.toList(),
                replace = replace,
            )
        }
    }
}
