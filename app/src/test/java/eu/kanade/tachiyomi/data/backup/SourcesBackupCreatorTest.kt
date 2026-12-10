package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.create.creators.SourcesBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupSource
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager

class SourcesBackupCreatorTest {

    @Test
    fun `uninstalling a plugin does not change its backup identity`() {
        val id = 9007199254740993L
        val installed = mockk<JsSource>()
        every { installed.id } returns id
        every { installed.name } returns "Reader"
        every { installed.lang } returns "vi"
        every { installed.isNovelSource } returns true
        val manager = mockk<SourceManager>()
        every { manager.getOrStub(id) } returns installed
        val creator = SourcesBackupCreator(manager)
        val expected = listOf(BackupSource("Reader", id, "vi", isNovel = true, isJs = true))

        assertEquals(expected, creator.forSourceIds(setOf(id)))
        every { manager.getOrStub(id) } returns StubSource(id, "vi", "Reader", isNovelSource = true, isJsSource = true)
        assertEquals(expected, creator.forSourceIds(setOf(id)))
    }

    @Test
    fun `a local novel and an unidentified source retain distinct metadata`() {
        val manager = mockk<SourceManager>()
        every { manager.getOrStub(1L) } returns StubSource(1L, "en", "Local", isNovelSource = true)
        every { manager.getOrStub(42L) } returns StubSource(42L, "", "")

        val records = SourcesBackupCreator(manager).forSourceIds(setOf(1L, 42L))

        assertEquals(
            setOf(
                BackupSource("Local", 1L, "en", isNovel = true, isJs = false),
                BackupSource("", 42L, "", isNovel = false, isJs = false),
            ),
            records.toSet(),
        )
    }
}
