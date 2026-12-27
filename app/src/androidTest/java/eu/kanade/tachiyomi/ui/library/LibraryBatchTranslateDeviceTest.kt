package eu.kanade.tachiyomi.ui.library

import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkManager
import eu.kanade.tachiyomi.data.translation.TranslationJob
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class LibraryBatchTranslateDeviceTest {
    @Test
    fun mixedSelectionRetainsSkippedAndNewSelectionsAndOnlyStartsWorkWhenAdmitted() = runBlocking {
        val qa = LibraryQaFixture()
        qa.requireEmptyQa()
        val g = qa.graph
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val plugin = JsPlugin("batch-qa", "Mixed QA", "", version = "1", defaultContentType = "mixed")
        val mixed = JsSource(
            InstalledJsPlugin(plugin, "", "1", ""),
            g.jsRuntime,
            scope,
            g.networkHelper.domainForwarding,
        )
        // This source is only injected into the UI. No plugin/engine is installed or contacted.
        check(g.sourceManager.get(mixed.id) == null)
        val sources = object : SourceManager by g.sourceManager {
            override fun get(sourceKey: Long) = if (sourceKey == mixed.id) mixed else g.sourceManager.get(sourceKey)
        }
        var delayed = false
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val repository = object : MangaRepository by g.mangaRepository {
            override suspend fun getMangasByIds(ids: List<Long>): List<Manga> {
                if (delayed) {
                    entered.complete(Unit)
                    release.await()
                }
                return g.mangaRepository.getMangasByIds(ids)
            }
        }
        val enabled = g.translationPreferences.translationEnabled()
        val enabledBefore = enabled.get()
        val work = WorkManager.getInstance(qa.context)
        fun workIds() = work.getWorkInfosForUniqueWork("TranslationJob").get(5, TimeUnit.SECONDS).map { it.id }
        val initialWork = workIds()
        val vm = qa.library(sources, repository)
        try {
            enabled.set(true)
            suspend fun book(name: String, type: String) = qa.insert(
                Manga.create().copy(
                    title = name,
                    url = "/fixture/$name",
                    source = mixed.id,
                    isNovel = true,
                    memo = Json.parseToJsonElement("""{"nekori.source.work.v1":{"contentType":"$type"}}""").jsonObject,
                ),
            )
            val image = book("image", "image")
            val novel = book("text", "novel")
            val later = book("later", "video")
            g.getLibraryManga.refreshForced()
            qa.expectVisible(vm, image.id, novel.id, later.id)
            val category = Category(id = 0, name = "", order = 0, flags = 0)
            fun select(
                id: Long,
            ) = vm.toggleSelection(category, vm.state.value.libraryData.favoritesById.getValue(id).libraryManga)

            suspend fun translate(during: suspend () -> Unit = {}) {
                val scopeJob = vm.viewModelScope.coroutineContext.job
                val observers = scopeJob.children.toSet()
                vm.translateSelectedNovels()
                during()
                withTimeout(10_000) { scopeJob.children.filterNot { it in observers }.forEach { it.join() } }
            }

            select(image.id)
            assertTrue(vm.hasPotentiallyNovelSelection(vm.state.value.selectedManga))
            translate()
            assertEquals(setOf(image.id), vm.state.value.selection)
            assertEquals(initialWork, workIds())

            select(novel.id)
            translate() // eligible, but no chapters yet
            assertEquals(setOf(image.id, novel.id), vm.state.value.selection)
            assertEquals(initialWork, workIds())

            g.chapterRepository.addAll(listOf(Chapter.create().copy(mangaId = novel.id, url = "/offline", name = "QA")))
            delayed = true
            translate {
                withTimeout(5_000) { entered.await() }
                select(later.id)
                release.complete(Unit)
            }
            assertEquals(setOf(image.id, later.id), vm.state.value.selection)
            assertEquals(1, (workIds() - initialWork.toSet()).size)
        } finally {
            release.complete(Unit)
            vm.viewModelScope.cancel()
            scope.cancel()
            TranslationJob.cancel(qa.context)
            enabled.set(enabledBefore)
            qa.clean()
        }
    }
}
