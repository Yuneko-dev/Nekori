package mihon.source.model

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/** Strict structural mapping only: no option/bounds/date/color/default resolver or source-format branch. */
internal object CanonicalPluginMapper {
    fun decodeInputs(json: String, kind: PluginInputSchemaKind): CanonicalPluginInputs =
        decodeInputs(parseJson(json), kind)

    fun decodeInputs(element: JsonElement, kind: PluginInputSchemaKind): CanonicalPluginInputs {
        val envelope = element.objectWith(setOf("definitions", "values"))
        val keys = mutableSetOf<String>()
        fun nodes(element: JsonElement, depth: Int): PersistentList<PluginInputNode> {
            require(depth <= 100) { "Canonical input tree is too deep" }
            return element.array().map { item ->
                val node = item.objectValue()
                when (node.inputType()) {
                    "group" -> {
                        node.fields(setOf("type", "label", "children"))
                        PluginInputNode.Group(
                            node.getValue("label").string(),
                            nodes(
                                node.getValue("children"),
                                depth + 1,
                            ),
                        )
                    }
                    "separator" -> {
                        node.fields(setOf("type"))
                        PluginInputNode.Separator
                    }
                    else -> decodeField(node, kind).also {
                        require(keys.add(it.key)) { "Duplicate canonical input key" }
                    }
                }
            }.toPersistentList()
        }
        val definitions = nodes(envelope.getValue("definitions"), 0)
        val values = envelope.getValue("values").objectValue()
        require(values.keys == keys) { "Canonical input values do not match the definitions" }
        return CanonicalPluginInputs(
            definitions,
            definitions.inputFields().associate { it.key to decodeValue(it.type, values.getValue(it.key)) }
                .toPersistentMap(),
        )
    }

    private fun decodeField(node: JsonObject, kind: PluginInputSchemaKind): PluginInputNode.Field {
        val type = PluginInputKind.entries.firstOrNull { it.wireName == node.inputType() }
            ?: throw IllegalArgumentException("Unknown canonical input type")
        val optional = buildSet {
            if (kind == PluginInputSchemaKind.SETTING) {
                add("persistence")
                add("requiresRestart")
            }
            when (type) {
                PluginInputKind.TEXT, PluginInputKind.MULTITEXT -> add("autocomplete")
                PluginInputKind.NUMBER, PluginInputKind.RANGE -> addAll(listOf("min", "max", "step"))
                else -> Unit
            }
        }
        val hasOptions = type in optionKinds
        node.fields(
            setOf("type", "key", "label", "defaultValue") + if (hasOptions) setOf("options") else emptySet(),
            optional,
        )
        return PluginInputNode.Field(
            key = node.getValue("key").string(),
            label = node.getValue("label").string(),
            type = type,
            defaultValue = decodeValue(type, node.getValue("defaultValue")),
            options = node["options"]?.let(::decodeOptions),
            min = node["min"]?.number(),
            max = node["max"]?.number(),
            step = node["step"]?.number(),
            autocomplete = node["autocomplete"]?.boolean(),
            requiresRestart = node["requiresRestart"]?.boolean(),
            persistence = node["persistence"]?.string()?.let { value ->
                PluginSettingPersistence.entries.firstOrNull { it.wireName == value }
                    ?: throw IllegalArgumentException("Unknown canonical setting persistence")
            },
        )
    }

    fun encodeInputs(inputs: CanonicalPluginInputs, kind: PluginInputSchemaKind): JsonObject = buildJsonObject {
        put("definitions", encodeNodes(inputs.definitions))
        put("values", encodeValues(inputs.values))
    }.also {
        // One structural checker for decoded and directly constructed models; never resolve/repair values.
        decodeInputs(it, kind)
    }

    private fun encodeNodes(nodes: List<PluginInputNode>, depth: Int = 0): JsonArray {
        require(depth <= 100) { "Canonical input tree is too deep" }
        return JsonArray(
            nodes.map { node ->
                buildJsonObject {
                    when (node) {
                        is PluginInputNode.Group -> {
                            put("type", "group")
                            put("label", node.label)
                            put("children", encodeNodes(node.children, depth + 1))
                        }
                        PluginInputNode.Separator -> put("type", "separator")
                        is PluginInputNode.Field -> {
                            put("type", node.type.wireName)
                            put("key", node.key)
                            put("label", node.label)
                            put("defaultValue", encodeValue(node.defaultValue))
                            node.options?.let { options ->
                                put(
                                    "options",
                                    JsonArray(
                                        options.map { option ->
                                            buildJsonObject {
                                                put("label", option.label)
                                                put("value", option.value)
                                            }
                                        },
                                    ),
                                )
                            }
                            node.min?.let { put("min", finiteNumber(it)) }
                            node.max?.let { put("max", finiteNumber(it)) }
                            node.step?.let { put("step", finiteNumber(it)) }
                            node.autocomplete?.let { put("autocomplete", it) }
                            node.persistence?.let { put("persistence", it.wireName) }
                            node.requiresRestart?.let { put("requiresRestart", it) }
                        }
                    }
                }
            },
        )
    }

    fun decodeValue(type: PluginInputKind, element: JsonElement): PluginInputValue = when (type) {
        PluginInputKind.TEXT, PluginInputKind.PASSWORD, PluginInputKind.DATETIME,
        PluginInputKind.PICKER, PluginInputKind.RADIO, PluginInputKind.COLOR,
        -> PluginInputValue.StringValue(element.string())
        PluginInputKind.NUMBER, PluginInputKind.RANGE -> PluginInputValue.NumberValue(element.number())
        PluginInputKind.SWITCH -> PluginInputValue.BooleanValue(element.boolean())
        PluginInputKind.MULTITEXT, PluginInputKind.CHECKBOX -> PluginInputValue.StringList(element.strings())
        PluginInputKind.XCHECKBOX -> element.objectWith(setOf("include", "exclude")).let {
            PluginInputValue.Exclusions(it.getValue("include").strings(), it.getValue("exclude").strings())
        }
    }

    fun encodeValue(value: PluginInputValue): JsonElement = when (value) {
        is PluginInputValue.StringValue -> JsonPrimitive(value.value)
        is PluginInputValue.BooleanValue -> JsonPrimitive(value.value)
        is PluginInputValue.NumberValue -> finiteNumber(value.value)
        is PluginInputValue.StringList -> JsonArray(value.value.map(::JsonPrimitive))
        is PluginInputValue.Exclusions -> buildJsonObject {
            put("include", JsonArray(value.include.map(::JsonPrimitive)))
            put("exclude", JsonArray(value.exclude.map(::JsonPrimitive)))
        }
    }

    fun encodeValues(values: PluginInputValues): JsonObject = JsonObject(values.mapValues { encodeValue(it.value) })

    fun decodeSuggestions(json: String): PersistentList<PluginInputOption> =
        decodeOptions(parseJson(json).objectWith(setOf("suggestions")).getValue("suggestions"))

    private fun decodeOptions(element: JsonElement): PersistentList<PluginInputOption> = element.array().map {
        val option = it.objectWith(setOf("label", "value"))
        PluginInputOption(option.getValue("label").string(), option.getValue("value").string())
    }.toPersistentList()

    fun decodeHomepage(json: String): PluginHomepage = decodeHomepage(parseJson(json))

    fun decodeHomepage(element: JsonElement): PluginHomepage = PluginHomepage(
        element.array().map { item ->
            val node = item.objectValue()
            when (node.inputType()) {
                "popular" -> {
                    node.fields(setOf("type"))
                    PluginHomepageEntry.Popular
                }
                "latest" -> {
                    node.fields(setOf("type"))
                    PluginHomepageEntry.Latest
                }
                "custom" -> {
                    node.fields(setOf("type", "title", "value"))
                    PluginHomepageEntry.Custom(node.getValue("title").string(), node.getValue("value").string())
                }
                else -> throw IllegalArgumentException("Unknown canonical homepage entry")
            }
        }.toPersistentList(),
    ).also { homepage ->
        require(homepage.entries.map { it.action }.distinct().size == homepage.entries.size) {
            "Duplicate canonical homepage action"
        }
    }

    fun encodeHomepage(homepage: PluginHomepage): JsonArray = JsonArray(
        homepage.entries.map { entry ->
            JsonObject(
                encodeAction(entry.action).toMutableMap().apply {
                    if (entry is PluginHomepageEntry.Custom) put("title", JsonPrimitive(entry.title))
                },
            )
        },
    ).also { decodeHomepage(it) }

    fun encodeAction(action: PluginHomepageAction): JsonObject = buildJsonObject {
        when (action) {
            PluginHomepageAction.Popular -> put("type", "popular")
            PluginHomepageAction.Latest -> put("type", "latest")
            is PluginHomepageAction.Custom -> {
                put("type", "custom")
                put("value", action.value)
            }
        }
    }

    /** No session/signal/id/key here. The host attaches its accepted call context separately. */
    fun encodeListing(listing: SubmittedPluginListing, page: Long): JsonObject = buildJsonObject {
        put("page", page)
        when (listing) {
            is SubmittedPluginListing.Homepage -> put("action", encodeAction(listing.action))
            is SubmittedPluginListing.Search -> put("query", listing.query)
        }
        listing.filters?.let { put("filters", encodeValues(it)) }
    }

    fun parseJson(json: String): JsonElement = try {
        Json.parseToJsonElement(json)
    } catch (_: SerializationException) {
        // Parser exceptions can include complete authored text/passwords. Never retain that cause.
        throw IllegalArgumentException("Invalid canonical plugin JSON")
    }

    private fun JsonElement.objectValue(): JsonObject =
        this as? JsonObject ?: throw IllegalArgumentException("Expected a canonical object")

    private fun JsonElement.objectWith(required: Set<String>): JsonObject = objectValue().also { it.fields(required) }

    private fun JsonObject.inputType(): String = this["type"]?.string()
        ?: throw IllegalArgumentException("Missing canonical input type")

    private fun JsonObject.fields(required: Set<String>, optional: Set<String> = emptySet()) {
        require(keys.containsAll(required) && keys.all { it in required || it in optional }) {
            "Unexpected canonical object fields"
        }
    }

    private fun JsonElement.array(): JsonArray =
        this as? JsonArray ?: throw IllegalArgumentException("Expected a canonical array")

    private fun JsonElement.string(): String =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw IllegalArgumentException("Expected a canonical string")

    private fun JsonElement.boolean(): Boolean =
        (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: throw IllegalArgumentException("Expected a canonical boolean")

    private fun JsonElement.number(): Double =
        (this as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }
            ?: throw IllegalArgumentException("Expected a finite canonical number")

    private fun JsonElement.strings() = array().map { it.string() }.toPersistentList()

    private fun finiteNumber(value: Double): JsonPrimitive {
        require(value.isFinite()) { "Expected a finite canonical number" }
        return JsonPrimitive(value)
    }

    private val optionKinds = setOf(
        PluginInputKind.PICKER,
        PluginInputKind.RADIO,
        PluginInputKind.CHECKBOX,
        PluginInputKind.XCHECKBOX,
    )
}
