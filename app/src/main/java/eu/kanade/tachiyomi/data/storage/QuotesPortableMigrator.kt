package eu.kanade.tachiyomi.data.storage

import android.content.Context
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.ui.reader.quote.NovelQuotes
import eu.kanade.tachiyomi.ui.reader.quote.QuoteManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager

/**
 * Moves quotes from the legacy id-keyed layout (quotes/novel_{id}.json) to the portable
 * source/title layout used by [QuoteManager]. Invoked manually from Advanced settings;
 * idempotent (only touches files still in the legacy layout).
 */
@Inject
class QuotesPortableMigrator(
    private val storageManager: StorageManager,
    private val mangaRepository: MangaRepository,
    private val sourceManager: SourceManager,
    private val quoteManager: QuoteManager,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun run(): Int = withContext(Dispatchers.IO) {
        val quotesDir = storageManager.getQuotesDirectory() ?: return@withContext 0
        val legacyFiles = quotesDir.listFiles()
            ?.filter { f -> f.name?.let { it.startsWith("novel_") && it.endsWith(".json") } == true }
            ?: return@withContext 0

        val quoteManager = this@QuotesPortableMigrator.quoteManager
        var migrated = 0
        for (file in legacyFiles) {
            val name = file.name ?: continue
            val novelId = name.removePrefix("novel_").removeSuffix(".json").toLongOrNull() ?: continue
            try {
                val content = file.openInputStream().use { String(it.readBytes()) }
                val quotes = json.decodeFromString<NovelQuotes>(content).quotes
                if (quotes.isEmpty()) {
                    file.delete()
                    continue
                }
                val manga = mangaRepository.getMangaByIdOrNull(novelId) ?: continue
                val sourceName = sourceManager.getOrStub(manga.source).toString()
                // Only drop the legacy file once the new one is confirmed written,
                // so a failed write can't lose quotes.
                if (quoteManager.saveQuotes(sourceName, manga.title, quotes)) {
                    file.delete()
                    migrated++
                } else {
                    logcat(LogPriority.WARN) { "Quote migration write failed for $name, keeping legacy file" }
                }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Failed to migrate quotes file $name" }
            }
        }
        migrated
    }
}
