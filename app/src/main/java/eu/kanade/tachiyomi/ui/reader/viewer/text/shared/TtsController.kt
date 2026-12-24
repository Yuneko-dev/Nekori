package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import android.content.Context
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import eu.kanade.tachiyomi.ui.reader.setting.NovelTtsEngine
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import logcat.LogPriority
import logcat.logcat
import okhttp3.OkHttpClient
import tachiyomi.tts.tiktok.TikTokTtsEngine
import tachiyomi.tts.tiktok.TikTokVoiceCatalog
import java.util.Locale

class TtsController(
    context: Context,
    private val preferences: ReaderPreferences,
    private val networkClient: OkHttpClient,
    private val scope: CoroutineScope,
    private val callbacks: Callbacks,
) {

    // Android's TextToSpeech keeps its Context on a native service connection. Never give that
    // connection a ReaderActivity, even though destroy() also shuts the engine down.
    private val context = context.applicationContext

    interface Callbacks {
        fun requestAudioFocus(): Boolean
        fun onInitialized(pendingRequest: StartRequest?)
        fun onChunkStarted(chunkIndex: Int, chunk: String, startOffset: Int, paragraphIndex: Int)
        fun onClearHighlights()
        fun onLastChunkDone()
        fun onChapterCompleted(chapterId: Long)
        fun onError(error: Throwable)
        fun runOnUiThread(action: () -> Unit)
    }

    enum class StartRequest { NORMAL, VIEWPORT }

    private var tts: TextToSpeech? = null
    private var tikTokTts: TikTokTtsEngine? = null
    private var activeEngine: NovelTtsEngine? = null
    private var initializationGeneration = 0L
    private var boundSystemDefault: String? = null
    private val tikTokListener = object : TikTokTtsEngine.Listener {
        override fun onStart(utteranceId: String) = handleUtteranceStart(utteranceId)

        override fun onDone(utteranceId: String) = handleUtteranceDone(utteranceId)

        override fun onError(utteranceId: String, error: Throwable) {
            handleUtteranceError(utteranceId, error)
        }
    }
    var ttsInitialized = false
        private set

    var isTtsAutoPlay = false
    var ttsPaused = false

    var ttsChunks: List<String> = emptyList()
        private set
    var ttsChunkParagraphIndexes: List<Int> = emptyList()
        private set
    var ttsChunkStartOffsets: List<Int> = emptyList()
        private set
    var ttsPlaybackChapterIndex: Int = 0
        private set
    var ttsPlaybackChapterId: Long? = null
        private set

    @Volatile var ttsCurrentChunkIndex = 0

    @Volatile var ttsResumeChunkIndex: Int = 0
    private var playbackGeneration = 0L
    private var completedGeneration = -1L
    private var needsRespeakOnResume = false
    var ttsViewportParagraphIndex: Int = 0
    var hasViewportStartOverride: Boolean = false
    var pendingStartRequest: StartRequest? = null

    fun ensureInitialized(): Boolean {
        val selectedEngine = selectedEngine()
        if (selectedEngine != activeEngine || systemDefaultChanged(selectedEngine)) {
            stop()
            releaseEngines()
        }
        activeEngine = selectedEngine

        if (selectedEngine is NovelTtsEngine.TikTok) {
            if (tikTokTts == null) tikTokTts = TikTokTtsEngine(networkClient)
            ttsInitialized = true
            return true
        }
        if (tts == null) {
            try {
                val generation = ++initializationGeneration
                // Android may report failure before the constructor returns. Queue the result
                // after the engine and the viewer's pending request have both been assigned.
                val listener = TextToSpeech.OnInitListener { status ->
                    scope.launch(Dispatchers.Main) { onInit(generation, status) }
                }
                tts = when (selectedEngine) {
                    is NovelTtsEngine.Android -> TextToSpeech(context, listener, selectedEngine.packageName)
                    else -> TextToSpeech(context, listener)
                }
                boundSystemDefault = if (selectedEngine is NovelTtsEngine.SystemDefault) {
                    currentSystemDefault()
                } else {
                    null
                }
                logcat(LogPriority.DEBUG) { "TTS: Initialization started" }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR) { "TTS: Failed to create instance: ${e.message}" }
                return false
            }
        }
        return true
    }

    private fun onInit(generation: Long, status: Int) {
        if (generation != initializationGeneration || activeEngine is NovelTtsEngine.TikTok) return
        if (status == TextToSpeech.SUCCESS) {
            ttsInitialized = true
            applySettings()
            setupListener()
            val pending = pendingStartRequest
            pendingStartRequest = null
            callbacks.onInitialized(pending)
        } else {
            ttsInitialized = false
            tts?.shutdown()
            tts = null
            stop()
            logcat(LogPriority.ERROR) { "TTS initialization failed with status: $status" }
        }
    }

    private fun setupListener() {
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                utteranceId?.let(::handleUtteranceStart)
            }

            override fun onDone(utteranceId: String?) {
                utteranceId?.let(::handleUtteranceDone)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                handleUtteranceError(
                    utteranceId.orEmpty(),
                    IllegalStateException("Android TTS failed for utterance $utteranceId"),
                )
            }
        })
    }

    private fun handleUtteranceStart(utteranceId: String) {
        val chunkIndex = utteranceId.chunkIndex() ?: return
        ttsCurrentChunkIndex = chunkIndex
        val chunk = ttsChunks.getOrNull(chunkIndex) ?: return
        val startOffset = ttsChunkStartOffsets.getOrElse(chunkIndex) { 0 }
        val paragraphIndex = ttsChunkParagraphIndexes.getOrElse(chunkIndex) { chunkIndex }
        callbacks.runOnUiThread {
            if (utteranceId.chunkIndex() != chunkIndex || ttsPaused) return@runOnUiThread
            callbacks.onChunkStarted(chunkIndex, chunk, startOffset, paragraphIndex)
        }
    }

    private fun handleUtteranceDone(utteranceId: String) {
        val finishedIndex = utteranceId.chunkIndex() ?: return
        if (usesTikTok() && finishedIndex < ttsChunks.lastIndex) {
            if (!ttsPaused && finishedIndex == ttsCurrentChunkIndex) {
                speakTikTokChunk(finishedIndex + 1)
            }
            return
        }
        if (finishedIndex != ttsChunks.lastIndex || finishedIndex < 0) return

        val generation = playbackGeneration
        val chapterId = ttsPlaybackChapterId
        callbacks.runOnUiThread {
            if (generation != playbackGeneration || chapterId != ttsPlaybackChapterId ||
                completedGeneration == generation
            ) {
                return@runOnUiThread
            }
            completedGeneration = generation
            if (chapterId != null) callbacks.onChapterCompleted(chapterId)
            if (isTtsAutoPlay && preferences.novelTtsAutoNextChapter.get()) {
                scope.launch {
                    delay(LAST_CHUNK_DONE_DELAY_MS)
                    if (generation == playbackGeneration && chapterId == ttsPlaybackChapterId && !isSpeaking()) {
                        callbacks.onLastChunkDone()
                    }
                }
            } else {
                isTtsAutoPlay = false
                callbacks.onClearHighlights()
            }
        }
    }

    private fun handleUtteranceError(utteranceId: String, error: Throwable) {
        if (utteranceId.chunkIndex() == null) return
        logcat(LogPriority.ERROR) {
            "TTS error on utterance $utteranceId: ${error.stackTraceToString()}"
        }
        if (usesTikTok()) {
            callbacks.runOnUiThread { callbacks.onError(error) }
            return
        }
        stop()
        callbacks.runOnUiThread { callbacks.onError(error) }
    }

    private fun String.chunkIndex(): Int? {
        val parts = removePrefix(UTTERANCE_PREFIX).split(':', limit = 2)
        val generation = parts.getOrNull(0)?.toLongOrNull() ?: return null
        if (generation != playbackGeneration) return null
        return parts.getOrNull(1)?.toIntOrNull()
    }

    private fun utteranceId(chunkIndex: Int) = "$UTTERANCE_PREFIX$playbackGeneration:$chunkIndex"

    fun speak(text: String, chapterIndex: Int = 0, chapterId: Long? = null, stayPaused: Boolean = false) {
        val engineUnavailable = if (usesTikTok()) tikTokTts == null else tts == null
        if (!ttsInitialized || engineUnavailable) {
            logcat(LogPriority.WARN) { "TTS not initialized, cannot speak" }
            return
        }
        if (!stayPaused && !callbacks.requestAudioFocus()) return
        ttsPlaybackChapterIndex = chapterIndex
        ttsPlaybackChapterId = chapterId
        playbackGeneration++
        applySettings()
        ttsPaused = false
        needsRespeakOnResume = false

        val maxLength = TextToSpeech.getMaxSpeechInputLength().takeIf { it > 0 } ?: 4000
        val paragraphs = text.lineSequence()
            .map(TtsTextUtils::normalizeText)
            .filter(String::isNotEmpty)
            .toList()
        if (paragraphs.isEmpty()) {
            stop()
            return
        }
        val chunkParagraphIndexes = mutableListOf<Int>()

        val chunks = paragraphs.flatMapIndexed { paragraphIndex, paragraph ->
            val chunks = TtsTextUtils.splitTextForTts(paragraph, maxLength)
            repeat(chunks.size) { chunkParagraphIndexes.add(paragraphIndex) }
            chunks
        }
        ttsChunks = chunks
        ttsChunkParagraphIndexes = chunkParagraphIndexes

        // Compute char offset per chunk so Spannable-based highlight can locate the right occurrence.
        val offsets = mutableListOf<Int>()
        var searchFrom = 0
        for (chunk in ttsChunks) {
            val idx = text.indexOf(chunk, searchFrom)
            if (idx >= 0) {
                offsets.add(idx)
                searchFrom = idx + chunk.length
            } else {
                offsets.add(searchFrom)
            }
        }
        ttsChunkStartOffsets = offsets

        ttsCurrentChunkIndex = 0
        val startIndex = if (hasViewportStartOverride) {
            ttsChunkParagraphIndexes.indexOfFirst { it >= ttsViewportParagraphIndex }
                .takeIf { it >= 0 } ?: 0
        } else {
            0
        }
        hasViewportStartOverride = false

        val clampedStart = startIndex.coerceIn(0, (ttsChunks.size - 1).coerceAtLeast(0))
        ttsCurrentChunkIndex = clampedStart
        if (stayPaused) {
            // Rebuilt chunks replace whatever was paused; resume() must queue them fresh.
            ttsPaused = true
            ttsResumeChunkIndex = clampedStart
            needsRespeakOnResume = true
            if (usesTikTok()) {
                tikTokTts?.invalidatePendingPlayback()
            } else {
                tts?.stop()
            }
            return
        }

        speakChunksFrom(clampedStart)
    }

    fun speakChunksFrom(startIndex: Int) {
        if (ttsChunks.isEmpty() || startIndex >= ttsChunks.size) return
        if (usesTikTok()) {
            speakTikTokChunk(startIndex)
            return
        }
        ttsChunks.drop(startIndex).forEachIndexed { i, chunk ->
            val actualIndex = startIndex + i
            val mode = if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            tts?.speak(chunk, mode, null, utteranceId(actualIndex))
        }
    }

    private fun speakTikTokChunk(chunkIndex: Int) {
        val chunk = ttsChunks.getOrNull(chunkIndex) ?: return
        val engine = tikTokTts ?: return
        val voice = selectedTikTokVoice()
        ttsCurrentChunkIndex = chunkIndex
        engine.speak(
            text = chunk,
            voice = voice,
            rate = preferences.novelTtsSpeed.get(),
            pitch = preferences.novelTtsPitch.get(),
            utteranceId = utteranceId(chunkIndex),
            listener = tikTokListener,
        )
        engine.preload(
            texts = ttsChunks.drop(chunkIndex + 1).take(TIKTOK_PRELOAD_COUNT),
            voice = voice,
        )
    }

    fun pause() {
        if (ttsInitialized && isSpeaking()) {
            ttsPaused = true
            needsRespeakOnResume = false
            ttsResumeChunkIndex = ttsCurrentChunkIndex
            if (usesTikTok()) {
                tikTokTts?.pause()
            } else {
                playbackGeneration++
                tts?.stop()
            }
        }
    }

    fun resume() {
        if (ttsPaused && ttsChunks.isNotEmpty()) {
            if (!callbacks.requestAudioFocus()) return
            ttsPaused = false
            val respeak = needsRespeakOnResume
            needsRespeakOnResume = false
            if (usesTikTok() && !respeak) {
                tikTokTts?.resume()
            } else {
                speakChunksFrom(ttsResumeChunkIndex)
            }
        }
    }

    fun stop() {
        playbackGeneration++
        isTtsAutoPlay = false
        ttsPaused = false
        needsRespeakOnResume = false
        pendingStartRequest = null
        ttsChunks = emptyList()
        ttsChunkParagraphIndexes = emptyList()
        ttsChunkStartOffsets = emptyList()
        ttsCurrentChunkIndex = 0
        ttsResumeChunkIndex = 0
        hasViewportStartOverride = false
        if (ttsInitialized) {
            tts?.stop()
            tikTokTts?.stop()
        }
        ttsPlaybackChapterIndex = 0
        ttsPlaybackChapterId = null
        callbacks.runOnUiThread { callbacks.onClearHighlights() }
    }

    fun stepParagraph(delta: Int, onEmpty: () -> Unit) {
        if (delta == 0) return
        if (ttsChunks.isEmpty()) {
            onEmpty()
            return
        }

        val target = TtsTextUtils.computeTtsStepTargetChunk(
            delta,
            ttsPaused,
            ttsResumeChunkIndex,
            ttsCurrentChunkIndex,
            ttsChunks,
            ttsChunkParagraphIndexes,
        )
        startFromChunk(target)
    }

    /**
     * Jumps directly to the first chunk of [paragraphIndex] (a media-notification seek, or any
     * future direct paragraph-jump caller) - as opposed to [stepParagraph]'s relative +/-1 move.
     * No-ops if nothing is loaded; clamps past the end to the last paragraph's first chunk.
     */
    fun seekToParagraph(paragraphIndex: Int) {
        if (ttsChunks.isEmpty()) return
        val target = TtsTextUtils.getParagraphStartChunk(paragraphIndex, ttsChunkParagraphIndexes)
        startFromChunk(target)
    }

    private fun startFromChunk(target: Int) {
        if (!callbacks.requestAudioFocus()) return
        ttsResumeChunkIndex = target
        ttsCurrentChunkIndex = target
        ttsPaused = false
        needsRespeakOnResume = false
        if (!usesTikTok()) {
            playbackGeneration++
            tts?.stop()
        }
        speakChunksFrom(target)
        val chunk = ttsChunks.getOrNull(target) ?: return
        callbacks.onChunkStarted(
            target,
            chunk,
            ttsChunkStartOffsets.getOrElse(target) { 0 },
            ttsChunkParagraphIndexes.getOrElse(target) { 0 },
        )
    }

    fun isSpeaking(): Boolean = ttsInitialized && ttsChunks.isNotEmpty() && if (usesTikTok()) {
        tikTokTts?.isSpeaking == true
    } else {
        tts?.isSpeaking == true
    }
    fun isPaused(): Boolean = ttsPaused

    fun resetPlaybackChapterIndex() {
        ttsPlaybackChapterIndex = 0
    }
    fun isStarting(): Boolean =
        pendingStartRequest != null ||
            (ttsChunks.isEmpty() && isTtsAutoPlay)

    /**
     * Current (paragraphIndex, paragraphCount) - distinct from chunk index/count: a paragraph too
     * long for a single TTS utterance splits into multiple chunks (see [speak]), so paragraph
     * count is always <= chunk count. Used by the media notification for a "paragraph N of M"
     * display and as the seek-bar's position/duration basis.
     */
    fun getParagraphProgress(): Pair<Int, Int> {
        if (ttsChunks.isEmpty()) return 0 to 0
        val current = (if (ttsPaused) ttsResumeChunkIndex else ttsCurrentChunkIndex)
            .coerceIn(0, ttsChunks.size - 1)
        return TtsTextUtils.getParagraphProgress(current, ttsChunkParagraphIndexes)
    }

    fun applySettings() {
        if (usesTikTok()) {
            selectedTikTokVoice()
            return
        }
        tts?.let { engine ->
            val voicePref = preferences.novelTtsVoice.get()
            if (voicePref.isNotEmpty()) {
                val selected = engine.voices?.find { it.name == voicePref }
                if (selected != null) {
                    engine.voice = selected
                } else {
                    try {
                        engine.language = Locale.forLanguageTag(voicePref)
                    } catch (e: Exception) {
                        engine.language = Locale.getDefault()
                    }
                }
            } else {
                engine.language = Locale.getDefault()
            }
            engine.setSpeechRate(preferences.novelTtsSpeed.get())
            engine.setPitch(preferences.novelTtsPitch.get())
        }
    }

    fun onEngineChanged() {
        stop()
        releaseEngines()
    }

    private fun releaseEngines() {
        initializationGeneration++
        tts?.shutdown()
        tts = null
        tikTokTts?.close()
        tikTokTts = null
        ttsInitialized = false
        needsRespeakOnResume = false
        activeEngine = null
        boundSystemDefault = null
    }

    private fun selectedEngine(): NovelTtsEngine = NovelTtsEngine.fromPreference(preferences.novelTtsEngine.get())

    private fun usesTikTok(): Boolean = activeEngine is NovelTtsEngine.TikTok

    private fun systemDefaultChanged(selectedEngine: NovelTtsEngine): Boolean =
        selectedEngine is NovelTtsEngine.SystemDefault &&
            activeEngine is NovelTtsEngine.SystemDefault &&
            ttsInitialized &&
            currentSystemDefault() != boundSystemDefault

    private fun currentSystemDefault(): String? =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH)

    private fun selectedTikTokVoice(): String {
        val selected = preferences.novelTtsTikTokVoice.get()
        if (TikTokVoiceCatalog.find(selected) != null) return selected
        return TikTokVoiceCatalog.defaultFor(Locale.getDefault()).id.also {
            preferences.novelTtsTikTokVoice.set(it)
        }
    }

    fun destroy() {
        stop()
        releaseEngines()
    }

    companion object {
        private const val LAST_CHUNK_DONE_DELAY_MS = 500L
        private const val TIKTOK_PRELOAD_COUNT = 5
        private const val UTTERANCE_PREFIX = "tts_utterance_"
    }
}
