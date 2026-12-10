package tachiyomi.presentation.widget.util

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WidgetGridSizeTest {
    @Test
    fun `both widget insets count before the next full cover fits`() {
        fun capacity(width: Int, height: Int) =
            DpSize(width.dp, height.dp).calculateRowAndColumnCount(8.dp, 12.dp)

        assertEquals(1 to 1, capacity(127, 209))
        assertEquals(2 to 2, capacity(128, 210))
        assertEquals(2 to 1, capacity(127, 210))
    }

    @Test
    fun `unreliable host sizes leave at least one cell and respect each Glance limit`() {
        fun capacity(width: Int, height: Int) =
            DpSize(width.dp, height.dp).calculateRowAndColumnCount(12.dp, 12.dp)

        assertEquals(1 to 1, capacity(0, 0))
        assertEquals(1 to 10, capacity(1024, 24))
        assertEquals(10 to 1, capacity(64, 2048))
    }
}
