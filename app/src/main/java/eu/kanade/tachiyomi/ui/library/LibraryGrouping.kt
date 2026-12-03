package eu.kanade.tachiyomi.ui.library

import tachiyomi.domain.category.model.Category

internal fun List<LibraryItem>.groupByLibraryCategories(
    categories: List<Category>,
    showSystemCategory: Boolean,
): Map<Category, List<Long>> {
    val visibleCategories = ArrayList<Category>(categories.size)
    for (category in categories) {
        if (showSystemCategory || !category.isSystemCategory) {
            visibleCategories += category
        }
    }
    if (visibleCategories.isEmpty()) return emptyMap()

    val visibleCategoryById = HashMap<Long, Category>(visibleCategories.size * 2)
    val groupedItems = LinkedHashMap<Category, MutableList<Long>>(visibleCategories.size)
    for (category in visibleCategories) {
        visibleCategoryById[category.id] = category
        groupedItems[category] = mutableListOf()
    }

    for (item in this) {
        // Legacy membership rows need not be unique. Dedup only this read, never stored data.
        val memberships = item.libraryManga.categories
        for (categoryId in if (memberships.size > 1) memberships.distinct() else memberships) {
            val category = visibleCategoryById[categoryId] ?: continue
            groupedItems[category]?.add(item.id)
        }
    }

    return groupedItems
}
