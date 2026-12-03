package eu.kanade.tachiyomi.data.translation

import android.content.Context
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.translation.model.TranslationTask
import java.io.File

class TranslationStoreTest {
    @Test
    fun `queue restore keeps forced retry ownership independently of FIFO id`(@TempDir dir: File) {
        val store = TranslationStore(mockk<Context> { every { filesDir } returns dir })
        val task = TranslationTask(
            chapterId = 1,
            mangaId = 2,
            sourceLanguage = "en",
            targetLanguage = "vi",
            forceRetranslate = true,
        ).copy(id = -10, retryCount = 1)

        store.save(listOf(task))
        store.load() shouldBe listOf(task)
    }

    @Test
    fun `legacy queue tasks receive an identity that can be persisted`(@TempDir dir: File) {
        File(dir, "translation_queue.json").writeText(
            """[{"id":1,"chapterId":1,"mangaId":2,"sourceLanguage":"en","targetLanguage":"vi","priority":0,"status":"QUEUED","errorMessage":null,"createdAt":42}]""",
        )
        val store = TranslationStore(mockk<Context> { every { filesDir } returns dir })
        val loaded = store.load().single()
        loaded.runId.isNotBlank() shouldBe true
        store.save(listOf(loaded))
        store.load().single().runId shouldBe loaded.runId
    }
}
