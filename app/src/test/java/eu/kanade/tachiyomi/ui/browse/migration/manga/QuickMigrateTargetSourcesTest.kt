package eu.kanade.tachiyomi.ui.browse.migration.manga

import mihon.domain.migration.quickMigrateTargetSources
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.source.model.StubSource

class QuickMigrateTargetSourcesTest {

    private fun source(id: Long, name: String, novel: Boolean) =
        StubSource(id = id, lang = "en", name = name, isNovelSource = novel)

    @Test
    fun `only novel sources are offered`() {
        val sources = listOf(
            source(1, "Manga One", novel = false),
            source(2, "Novel Two", novel = true),
            source(3, "Novel Three", novel = true),
        )

        assertEquals(listOf(3L, 2L), quickMigrateTargetSources(sources, fromSourceId = 99).map { it.id })
    }

    @Test
    fun `leaving an uninstalled source still offers novel sources`() {
        // The source being left is a stub that reports itself as a manga source; that used to
        // open the picker on an empty manga list.
        val leaving = source(10, "", novel = false)
        val sources = listOf(leaving, source(11, "Novel", novel = true))

        assertEquals(listOf(11L), quickMigrateTargetSources(sources, fromSourceId = leaving.id).map { it.id })
    }

    @Test
    fun `the source being left is never a target`() {
        val sources = listOf(source(1, "A", novel = true), source(2, "B", novel = true))

        assertEquals(listOf(2L), quickMigrateTargetSources(sources, fromSourceId = 1).map { it.id })
    }

    @Test
    fun `sorted by name ignoring case`() {
        val sources = listOf(
            source(1, "beta", novel = true),
            source(2, "Alpha", novel = true),
            source(3, "gamma", novel = true),
        )

        assertEquals(listOf("Alpha", "beta", "gamma"), quickMigrateTargetSources(sources, 0).map { it.name })
    }

    @Test
    fun `no novel sources gives an empty list`() {
        assertEquals(emptyList<StubSource>(), quickMigrateTargetSources(listOf(source(1, "M", novel = false)), 0))
    }
}
