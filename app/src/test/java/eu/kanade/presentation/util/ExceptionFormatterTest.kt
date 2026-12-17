package eu.kanade.presentation.util

import android.content.Context
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.jsruntime.JsRuntimeException
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.core.common.i18n.stringResource

class ExceptionFormatterTest {

    @Test
    fun `JsRuntimeException formats message without class name prefix`() {
        val context = mockk<Context>(relaxed = true)
        val exception = JsRuntimeException(message = "Hako HTTP 429", jsStack = "at document (hako.js:39)")

        val formatted = with(context) { exception.formattedMessage }

        assertEquals("Hako HTTP 429", formatted)
    }

    @Test
    fun `JsRuntimeException with blank message falls back to unknown error`() {
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        try {
            val context = mockk<Context>(relaxed = true)
            every { context.stringResource(any<StringResource>()) } returns "Unknown error"
            val exception = JsRuntimeException(message = "   ", jsStack = "")

            val formatted = with(context) { exception.formattedMessage }

            assertEquals("Unknown error", formatted)
        } finally {
            unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        }
    }
}
