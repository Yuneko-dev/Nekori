package eu.kanade.presentation.util

import android.content.Context
import eu.kanade.tachiyomi.jsruntime.JsRuntimeException
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ExceptionFormatterTest {

    @Test
    fun `JsRuntimeException uses common class name and message formatting`() {
        val context = mockk<Context>(relaxed = true)
        val exception = JsRuntimeException(message = "Hako HTTP 429", jsStack = "at document (hako.js:39)")

        val formatted = with(context) { exception.formattedMessage }

        assertEquals("JsRuntimeException: Hako HTTP 429", formatted)
    }
}
