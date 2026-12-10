package tachiyomi.presentation.widget

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.updates.model.UpdatesWithRelations

class WidgetRefreshTest {
    private fun update(id: Long) = mockk<UpdatesWithRelations> { every { chapterId } returns id }

    @Test
    fun `locking or unlocking forces refresh even for the same chapters`() {
        val rows = listOf(update(1))
        assertFalse(sameWidgetUpdates(rows to false, rows to true))
        assertFalse(sameWidgetUpdates(rows to true, rows to false))
    }

    @Test
    fun `chapter membership changes refresh but duplicate and reordered emissions do not`() {
        val rows = listOf(update(1), update(2))
        assertTrue(sameWidgetUpdates(rows to false, (rows.reversed() + rows.first()) to false))
        assertFalse(sameWidgetUpdates(rows to false, listOf(update(1), update(3)) to false))
    }
}
