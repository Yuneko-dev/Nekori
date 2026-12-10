package eu.kanade.tachiyomi.ui.library

import eu.kanade.presentation.library.components.EpubFileInfo
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.Test

class ImportEpubGroupNamingTest {
    private val screen = Class.forName("eu.kanade.tachiyomi.ui.library.ImportEpubScreenKt")
    private val key = screen.getDeclaredMethod("volumeGroupKey", EpubFileInfo::class.java).apply { isAccessible = true }
    private val title = screen.getDeclaredMethod("suggestedGroupTitle", List::class.java).apply { isAccessible = true }

    private fun file(name: String = "Disk Name.epub", title: String = "", collection: String? = null) =
        EpubFileInfo(mockk(), name, title, author = null, description = null, collection = collection)

    private fun groupKey(file: EpubFileInfo) = key.invoke(null, file) as String

    private fun groupTitle(vararg files: EpubFileInfo) = title.invoke(null, files.toList()) as String

    @Test
    fun `a leading group keeps its spelling across multiple smaller challengers`() {
        val volumes = arrayOf(
            file(title = "Sky-Road Book 1", collection = "Star-Road"),
            file(title = "Sky Road Book 2", collection = "Star Road"),
            file(title = "Other", collection = "Second"),
            file(title = "Last", collection = "Third"),
        )
        groupTitle(*volumes) shouldBe "Star-Road"
        groupTitle(
            file(title = "Sky-Road Book 1"),
            file(title = "Sky Road Book 2"),
            file(title = "Other"),
            file(title = "Last"),
        ) shouldBe "Sky-Road"
    }

    @Test
    fun `group key prefers usable collection then metadata then filename`() {
        groupKey(file(title = "Another Book", collection = "  Star-Road Volume II  ")) shouldBe "star road"
        groupKey(file(title = "Blue Sea Book 3", collection = "!!!")) shouldBe "blue sea"
        groupKey(file("Disk-Name Part 2.epub", collection = "  ")) shouldBe "disk name"
        groupKey(file("Disk Name.epub", title = "[draft]")) shouldBe "disk name"
        groupKey(file("[draft].epub")) shouldBe "draft epub"
    }

    @Test
    fun `repeated collection wins over conflicting volume titles and retains first spelling`() {
        groupTitle(
            file(title = "Different", collection = "Other"),
            file(title = "Different", collection = " Sky-Road Volume 1 "),
            file(title = "Different", collection = "SKY ROAD Volume 2"),
        ) shouldBe "Sky-Road"
    }

    @Test
    fun `without repeated collections most frequent series wins and ties keep encounter order`() {
        val first = file(title = "First", collection = "Only once")
        groupTitle(first) shouldBe "First"
        val next = file(title = "Blue-Sea Book 1", collection = "[draft]")
        groupTitle(first, next) shouldBe "First"
        groupTitle(first, next, file(title = "BLUE SEA Book 2", collection = " ")) shouldBe "Blue-Sea"
    }

    @Test
    fun `empty input and unusable series titles have distinct display fallbacks`() {
        groupTitle() shouldBe "Imported EPUB"
        groupTitle(file("[draft].epub")) shouldBe "[draft]"
        groupTitle(file("Disk Name.epub", title = "[draft]")) shouldBe "Disk Name"
    }
}
