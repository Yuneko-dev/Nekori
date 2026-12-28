package tachiyomi.domain.translation.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class TranslationEngineId(val key: String) {
    GOOGLE_FREE("google_free"),
    LLM("llm"),
    LIBRE("libre"),
    DEEPL("deepl"),
    GOOGLE_CLOUD("google_cloud"),
    ;

    companion object {
        fun fromKey(key: String): TranslationEngineId = entries.firstOrNull { it.key == key } ?: GOOGLE_FREE
    }
}

/**
 * A translation entry point. Each one picks its own engine, so browsing a source can stay on a fast
 * free engine while chapter text goes through an LLM.
 *
 * [key] names the preference the choice is stored in, so it must stay stable.
 */
enum class TranslationPurpose(val key: String) {
    /** Chapter text: chunked, cached, resumable. */
    CHAPTER("chapter"),

    /** Entry title, description and tags, both on library update and from the entry screen. */
    METADATA("metadata"),

    /** Entry titles rendered while browsing a source. */
    BROWSE_TITLE("browse_title"),
}

/**
 * Paragraphs of the previous chunk to carry into the next one, or 0 when anchoring does not apply.
 *
 * Anchoring needs the previous chunk's *translation*, which rules out translating chunks at once.
 * Two places depend on that: the dispatcher pins an anchored chapter to one chunk at a time, and the
 * settings screen greys out the parallelism slider it would otherwise silently override. Defined
 * here so both read one rule instead of two copies that drift apart.
 *
 * Only the LLM engine reads context; the others discard it, so anchoring never costs them their
 * parallelism.
 */
fun contextualAnchoringParagraphs(
    engineId: TranslationEngineId,
    enabled: Boolean,
    paragraphs: Int,
): Int = if (engineId == TranslationEngineId.LLM && enabled) paragraphs.coerceAtLeast(0) else 0

data class TranslationContext(
    val previousSourceParagraphs: List<String> = emptyList(),
    val previousTranslatedParagraphs: List<String> = emptyList(),
)

/**
 * Everything needed to run one LLM call: which provider, its keys, and the user's optional
 * guidelines. Shared by translation profiles and AI task profiles - both resolve to the same three
 * values, so they resolve through the same type.
 *
 * Deliberately does not carry a translation engine: [TranslationEngine.translate] already takes a
 * [TranslationRequest], so an engine reference here would make the two types mutually referential.
 */
data class AiExecutionConfig(
    val provider: AIProvider? = null,
    val apiKey: String = "",
    val guidelines: String? = null,
) {
    // Custom authorization takes precedence over the generated Bearer header.
    val apiKeys = if (provider?.overridesAuthorization == true) emptyList() else parseApiKeys(apiKey)

    /** Whether a request can be built at all: a provider to call, a model to call it with, and a key if it needs one. */
    val isComplete: Boolean
        get() = provider != null && provider.endpoint.isNotBlank() && provider.model.isNotBlank() &&
            (!provider.requiresApiKey || apiKey.isNotBlank())
}

data class TranslationRequest(
    val texts: List<String>,
    val sourceLanguage: String,
    val targetLanguage: String,
    val context: TranslationContext? = null,
    /** Filled in by TranslationEngineManager; callers name a purpose instead of building this. */
    val config: AiExecutionConfig? = null,
    /** Snapshotted by the manager so every request in one chapter uses the same output contract. */
    val structuredOutput: Boolean? = null,
)

@Serializable
enum class AIProviderType {
    OPENAI,
    DEEPSEEK,
    GEMINI,
    XAI,
    OPENROUTER,
    GROQ,
    CUSTOM_OPENAI,

    ;

    val apiFamily: AIApiFamily
        get() = if (this == GEMINI) AIApiFamily.GEMINI else AIApiFamily.OPENAI_COMPATIBLE

    val defaultEndpoint: String
        get() = when (this) {
            OPENAI -> "https://api.openai.com/v1"
            DEEPSEEK -> "https://api.deepseek.com/v1"
            GEMINI -> "https://generativelanguage.googleapis.com"
            XAI -> "https://api.x.ai/v1"
            OPENROUTER -> "https://openrouter.ai/api/v1"
            GROQ -> "https://api.groq.com/openai/v1"
            CUSTOM_OPENAI -> "http://localhost:1234/v1"
        }

    val endpointEditable: Boolean get() = this == GEMINI || this == CUSTOM_OPENAI
    val supportsApiMode: Boolean get() = apiFamily == AIApiFamily.OPENAI_COMPATIBLE && this != DEEPSEEK
}

enum class AIApiFamily {
    OPENAI_COMPATIBLE,
    GEMINI,
}

@Serializable
enum class ApiKeyRotation { ROUND_ROBIN, FAILOVER }

/** The existing private preference stores one key per line, including a legacy single key. */
fun parseApiKeys(raw: String): List<String> =
    raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()

@Serializable
enum class AIApiMode {
    RESPONSES,
    CHAT_COMPLETIONS,
}

@Serializable
enum class ReasoningEffort {
    NONE,
    MINIMAL,
    LOW,
    MEDIUM,
    HIGH,
    XHIGH,
}

@Serializable
data class AIHeader(
    val name: String,
    val value: String,
)

@Serializable
data class AIProvider(
    val id: String,
    val alias: String,
    val type: AIProviderType,
    val endpoint: String,
    val model: String,
    val apiMode: AIApiMode = AIApiMode.RESPONSES,
    val reasoning: Boolean = false,
    val reasoningEffort: ReasoningEffort = ReasoningEffort.LOW,
    val customHeaders: List<AIHeader> = emptyList(),
    val keyRotation: ApiKeyRotation = ApiKeyRotation.ROUND_ROBIN,
) {
    val requiresApiKey: Boolean get() = type != AIProviderType.CUSTOM_OPENAI

    val overridesAuthorization: Boolean
        get() = type.apiFamily == AIApiFamily.OPENAI_COMPATIBLE &&
            customHeaders.any { it.name.trim().equals("Authorization", ignoreCase = true) }
}

/**
 * A named set of optional user instructions appended to whichever AI task is running - translation
 * today, chapter summaries next. It is not the task's system prompt: each task owns that, along with
 * its output contract, and the user cannot replace it.
 *
 * Field names are the ones the pre-rename `SystemPrompt` serialized, so stored JSON still reads.
 */
@Serializable
data class UserGuidelines(
    val id: String,
    val name: String,
    val guidelines: String = "",
) {
    val deletable: Boolean get() = id != DEFAULT_ID

    companion object {
        const val DEFAULT_ID = "default"
        val DEFAULT = UserGuidelines(DEFAULT_ID, "Default")

        const val PREFERENCE_KEY = "translation_system_prompts"

        fun decode(raw: String): List<UserGuidelines> {
            val values = Json.decodeFromString<List<UserGuidelines>>(raw)
            require(values.all { it.id.isNotBlank() && it.name.isNotBlank() }) { "Invalid guidelines definition" }
            require(values.map { it.id }.distinct().size == values.size) { "Duplicate guidelines ID" }
            return if (values.any { it.id == DEFAULT_ID }) values else listOf(DEFAULT) + values
        }
    }
}

/**
 * The provider a task named, or the first one when it named none - so a fresh install with a single
 * provider works before the user picks anything.
 *
 * A named provider that has since been deleted resolves to null rather than silently borrowing
 * another: the task is unconfigured, and saying so beats running against a provider the user did not
 * pick. Defined here so the store and the settings UI share one rule instead of two copies.
 */
fun List<AIProvider>.resolve(id: String?): AIProvider? =
    if (id.isNullOrBlank()) firstOrNull() else firstOrNull { it.id == id }

/** Blank means None; a missing named definition falls back to the user's saved Default text. */
fun List<UserGuidelines>.resolve(id: String?): UserGuidelines =
    if (id.isNullOrBlank()) {
        UserGuidelines.DEFAULT
    } else {
        firstOrNull { it.id == id } ?: firstOrNull { it.id == UserGuidelines.DEFAULT_ID } ?: UserGuidelines.DEFAULT
    }

data class HeaderValidationResult(val errors: List<String>) {
    val isValid: Boolean get() = errors.isEmpty()
}

fun validateCustomHeaders(headers: List<AIHeader>): HeaderValidationResult {
    val errors = mutableListOf<String>()
    val names = mutableSetOf<String>()
    headers.forEachIndexed { index, header ->
        val name = header.name.trim()
        when {
            name.isEmpty() -> errors += "Header ${index + 1}: name is empty"
            name.equals("Host", true) || name.equals("Content-Length", true) ->
                errors += "Header ${index + 1}: $name cannot be overridden"
            '\n' in name || '\r' in name || '\n' in header.value || '\r' in header.value ->
                errors += "Header ${index + 1}: newlines are not allowed"
            !names.add(name.lowercase()) -> errors += "Duplicate header: $name"
        }
    }
    return HeaderValidationResult(errors)
}

fun mergeHeaders(defaults: Map<String, String>, custom: List<AIHeader>): Map<String, String> {
    val validation = validateCustomHeaders(custom)
    require(validation.isValid) { validation.errors.joinToString() }
    val overridden = custom.map { it.name.trim().lowercase() }.toSet()
    return buildMap {
        defaults.filterKeys { it.lowercase() !in overridden }.forEach(::put)
        custom.forEach { put(it.name.trim(), it.value) }
    }
}

fun AIProvider.normalized(): AIProvider = copy(
    alias = alias.trim(),
    endpoint = endpoint.trim().trimEnd('/'),
    model = model.trim(),
    customHeaders = customHeaders.map { it.copy(name = it.name.trim()) },
)
