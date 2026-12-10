package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import android.content.Context
import android.speech.tts.TextToSpeech
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class TtsControllerTextTest {
    private lateinit var preferences: ReaderPreferences
    private lateinit var callbacks: TtsController.Callbacks
    private lateinit var controller: TtsController
    private lateinit var engine: TextToSpeech

    private fun withEngine(test: () -> Unit) {
        val context = mockk<Context> { every { applicationContext } returns this }
        preferences = mockk<ReaderPreferences> {
            every { novelTtsVoice.get() } returns ""
            every { novelTtsSpeed.get() } returns 1f
            every { novelTtsPitch.get() } returns 1f
            every { novelTtsEnableHighlight.get() } returns true
        }
        engine = mockk<TextToSpeech>(relaxed = true)
        callbacks = mockk<TtsController.Callbacks>(relaxed = true)
        every { callbacks.runOnUiThread(any()) } answers { firstArg<() -> Unit>().invoke() }
        controller = TtsController(
            context,
            preferences,
            mockk(),
            CoroutineScope(Dispatchers.Unconfined),
            callbacks,
        )
        TtsController::class.java.getDeclaredField("tts").apply { isAccessible = true }.set(controller, engine)
        TtsController::class.java.getDeclaredField("ttsInitialized").apply { isAccessible = true }.set(controller, true)
        mockkStatic(TextToSpeech::class)
        try {
            every { TextToSpeech.getMaxSpeechInputLength() } returns 20
            test()
        } finally {
            unmockkStatic(TextToSpeech::class)
        }
    }

    @Test
    fun `filtered paragraphs keep queue and seek indices aligned including single and empty chapters`() = withEngine {
        controller.speak("***\nFirst paragraph.\n\"\"\"\nSecond paragraph with enough words to split.\n---")
        assertEquals(listOf(0, 1, 1, 1), controller.ttsChunkParagraphIndexes)
        controller.seekToParagraph(1)
        assertEquals(1, controller.ttsCurrentChunkIndex)
        verify { callbacks.onChunkStarted(1, any(), any(), 1) }
        controller.speak("***\n[\"Only text\"]\n---")
        assertEquals(listOf("Only text"), controller.ttsChunks)
        assertEquals(listOf(0), controller.ttsChunkParagraphIndexes)
        verify { engine.speak("Only text", TextToSpeech.QUEUE_FLUSH, null, any()) }
        every { preferences.novelTtsEnableHighlight.get() } returns false
        val generation = TtsController::class.java.getDeclaredField("playbackGeneration")
            .apply { isAccessible = true }.getLong(controller)
        TtsController::class.java.getDeclaredMethod("handleUtteranceStart", String::class.java)
            .apply { isAccessible = true }.invoke(controller, "$generation:0")
        // Native progress must keep driving preload even with visual highlighting disabled.
        verify { callbacks.onChunkStarted(0, "Only text", any(), 0) }
        controller.isTtsAutoPlay = true
        controller.speak("***\n\"\"\"\n---")
        assertEquals(emptyList<String>(), controller.ttsChunks)
        assertFalse(controller.isStarting())
        verify { engine.stop() }
    }

    @Test
    fun `resume flushes from the paused paragraph and does not replay on a second resume`() = withEngine {
        controller.speak("First.\nSecond.")
        controller.ttsCurrentChunkIndex = 1
        every { engine.isSpeaking } returns true
        controller.pause()
        assertEquals(1 to 2, controller.getParagraphProgress())
        controller.resume()
        controller.resume()
        assertFalse(controller.isPaused())
        verify(exactly = 1) { engine.speak("First.", TextToSpeech.QUEUE_FLUSH, null, any()) }
        verify(exactly = 1) { engine.speak("Second.", TextToSpeech.QUEUE_FLUSH, null, any()) }
    }

    @Test
    fun `viewport start applies once and falls back to the beginning for a missing paragraph`() = withEngine {
        controller.ttsViewportParagraphIndex = 1
        controller.hasViewportStartOverride = true
        controller.speak("Alpha.\nBeta.")
        verify(exactly = 1) { engine.speak("Beta.", TextToSpeech.QUEUE_FLUSH, null, any()) }
        verify(exactly = 0) { engine.speak("Alpha.", any(), null, any()) }

        controller.speak("Alpha.\nBeta.")
        controller.ttsViewportParagraphIndex = 8
        controller.hasViewportStartOverride = true
        controller.speak("Alpha.\nBeta.")
        verify(exactly = 2) { engine.speak("Alpha.", TextToSpeech.QUEUE_FLUSH, null, any()) }
        verify(exactly = 2) { engine.speak("Beta.", TextToSpeech.QUEUE_ADD, null, any()) }
    }
}
