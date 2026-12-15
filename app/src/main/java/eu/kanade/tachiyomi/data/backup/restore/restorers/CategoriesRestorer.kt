package eu.kanade.tachiyomi.data.backup.restore.restorers

import app.cash.sqldelight.async.coroutines.awaitAsOne
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import tachiyomi.data.Database
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class CategoriesRestorer(
    private val database: Database = Injekt.get(),
    private val getCategories: GetCategories = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
) {

    suspend operator fun invoke(backupCategories: List<BackupCategory>) {
        if (backupCategories.isNotEmpty()) {
            val dbCategories = getCategories.await()
            val dbCategoriesByName = dbCategories.groupBy { it.name }.toMutableMap()

            val categories = backupCategories
                .sortedBy { it.order }
                .map {
                    dbCategoriesByName[it.name].orEmpty().restoreMatch(it.contentType)?.let { existing ->
                        return@map existing
                    }
                    val category = database.transactionWithResult {
                        database.categoriesQueries.insert(it.name, it.flags, it.contentType.toLong())
                        val id = database.categoriesQueries.selectLastInsertedRowId().awaitAsOne()
                        val order = database.categoriesQueries.getCategory(id).awaitAsOne().sort
                        it.toCategory(id).copy(order = order)
                    }
                    // Later backup orders with this same raw name must see the row just inserted.
                    dbCategoriesByName[it.name] = dbCategoriesByName[it.name].orEmpty() + category
                    category
                }

            libraryPreferences.categorizedDisplaySettings.set(
                (dbCategories + categories)
                    .distinctBy { it.flags }
                    .size > 1,
            )
        }
    }
}

internal fun List<Category>.restoreMatch(contentType: Int): Category? =
    firstOrNull { it.contentType == contentType } ?: firstOrNull { it.contentType == Category.CONTENT_TYPE_ALL }

/** Memberships for restored novels prefer a typed Novel category, then legacy All, never Manga. */
internal fun List<Category>.restoreMatchForManga(contentType: Int, isNovel: Boolean): Category? =
    if (isNovel) {
        firstOrNull { it.contentType == Category.CONTENT_TYPE_NOVEL }
            ?: firstOrNull { it.contentType == Category.CONTENT_TYPE_ALL }
    } else {
        restoreMatch(contentType)
    }
