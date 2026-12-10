package tachiyomi.presentation.widget

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import coil3.DrawableImage
import coil3.transform.RoundedCornersTransformation
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.updates.model.UpdatesWithRelations

class WidgetDataTest {
    private fun update(id: Long) = mockk<UpdatesWithRelations> { every { mangaId } returns id }

    @Test
    fun `legacy widget rounds covers and loads only the first distinct titles that fit`() {
        val first = update(10)
        val second = update(20)
        val rows = listOf(first, update(10), second, update(30))
        val bitmap = mockk<Bitmap>()
        val drawable = mockk<BitmapDrawable> {
            every { intrinsicWidth } returns 8
            every { intrinsicHeight } returns 12
            every { this@mockk.bitmap } returns bitmap
        }
        every { bitmap.width } returns 8
        every { bitmap.height } returns 12
        val image = mockk<DrawableImage> { every { this@mockk.drawable } returns drawable }
        val loaded = mutableListOf<UpdatesWithRelations>()
        val result = prepareWidgetData(rows, 2, 30, 4f, mockk()) { update, round ->
            loaded += update
            assertEquals(listOf(RoundedCornersTransformation(4f)), round)
            if (update === first) image else null
        }
        assertEquals(listOf(first, second), loaded)
        assertEquals(listOf(10L to bitmap, 20L to null), result)
    }

    @Test
    fun `Android 12 leaves rounding to the host and retains a missing cover row`() {
        val result = prepareWidgetData(listOf(update(7)), 1, 31, 4f, mockk()) { _, round ->
            assertEquals(emptyList<Any>(), round)
            null
        }
        assertEquals(listOf(7L to null), result)
    }
}
