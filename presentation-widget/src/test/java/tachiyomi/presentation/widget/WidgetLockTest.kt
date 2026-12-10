package tachiyomi.presentation.widget

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WidgetLockTest {
    @Test
    fun `only the unlocked widget starts the updates content`() {
        for (locked in listOf(true, false)) {
            val rendered = mutableListOf<String>()
            selectWidgetContent<() -> Unit>(locked, { rendered += "locked" }, { rendered += "updates" })()
            assertEquals(listOf(if (locked) "locked" else "updates"), rendered)
        }
    }
}
