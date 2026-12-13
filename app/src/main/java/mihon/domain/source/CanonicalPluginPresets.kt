package mihon.domain.source

import eu.kanade.domain.source.interactor.FilterPresetState
import eu.kanade.tachiyomi.source.model.Filter
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import mihon.source.model.CanonicalPluginInputs
import mihon.source.model.CanonicalPluginMapper
import mihon.source.model.PluginInputKind
import mihon.source.model.PluginInputNode
import mihon.source.model.PluginInputValue
import mihon.source.model.PluginInputValues
import mihon.source.model.inputFields

/** Candidates are drafts, not API-validated values. No preference is read, written or repaired here. */
internal data class PluginPresetCandidates(
    val values: PluginInputValues,
    val incompatibleKeys: PersistentSet<String> = persistentSetOf(),
)

/** Stored inside the existing filterState String; the existing array codec remains authoritative for old data. */
internal object CanonicalPluginPresets {
    fun encode(inputs: CanonicalPluginInputs, values: PluginInputValues = inputs.values): String {
        val fields = inputs.definitions.inputFields().toList()
        require(fields.size == values.size && fields.map { it.key }.toSet() == values.keys) {
            "Preset values do not match the input keys"
        }
        return buildJsonObject {
            put("schemaVersion", 1)
            put(
                "values",
                buildJsonObject {
                    fields.forEach { field ->
                        val value = CanonicalPluginMapper.encodeValue(values.getValue(field.key))
                        CanonicalPluginMapper.decodeValue(field.type, value)
                        put(
                            field.key,
                            buildJsonObject {
                                put("type", field.type.wireName)
                                put("value", value)
                            },
                        )
                    }
                },
            )
        }.toString()
    }

    fun restore(inputs: CanonicalPluginInputs, saved: String): PluginPresetCandidates =
        when (val element = CanonicalPluginMapper.parseJson(saved)) {
            is JsonArray -> restoreLegacy(inputs, element)
            is JsonObject -> restoreCanonical(inputs, element)
            else -> throw IllegalArgumentException("Invalid plugin preset structure")
        }

    private fun restoreCanonical(inputs: CanonicalPluginInputs, saved: JsonObject): PluginPresetCandidates {
        require(saved.keys == setOf("schemaVersion", "values")) { "Invalid plugin preset fields" }
        val version = (saved["schemaVersion"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        require(version == 1) { "Unsupported plugin preset version" }
        val values = saved["values"] as? JsonObject ?: throw IllegalArgumentException("Invalid plugin preset values")
        val fields = inputs.definitions.inputFields().associateBy { it.key }
        var result = inputs.values
        val incompatible = mutableSetOf<String>()
        values.forEach { (key, element) ->
            val row = element as? JsonObject ?: throw IllegalArgumentException("Invalid plugin preset field")
            require(row.keys == setOf("type", "value")) { "Invalid plugin preset field properties" }
            val type = (row["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Invalid plugin preset input type")
            val field = fields[key]
            if (field == null || field.type.wireName != type) {
                incompatible.add(key)
            } else {
                // Bounds/options/date/color validity is deliberately left to the shared API at submission.
                result = result.put(key, CanonicalPluginMapper.decodeValue(field.type, row.getValue("value")))
            }
        }
        return PluginPresetCandidates(result, incompatible.toPersistentSet())
    }

    private class LegacyLeaf(
        val key: String,
        val filter: Filter<*>,
        val read: () -> PluginInputValue,
    )

    private fun restoreLegacy(inputs: CanonicalPluginInputs, saved: JsonArray): PluginPresetCandidates {
        // Ephemeral widgets only for the existing historical codec, never a live/form state mirror.
        val leaves = inputs.definitions.inputFields().mapNotNull { field ->
            legacyLeaf(field, inputs.values.getValue(field.key))
        }.toList()
        val before = leaves.associate { it.key to it.read() }
        val byKey = leaves.associateBy { it.key }
        fun tree(nodes: List<PluginInputNode>): List<Filter<*>> = nodes.mapNotNull { node ->
            when (node) {
                is PluginInputNode.Field -> byKey[node.key]?.filter
                is PluginInputNode.Group -> object : Filter.Group<Filter<*>>(node.label, tree(node.children)) {}
                PluginInputNode.Separator -> null
            }
        }
        val layouts = inputs.definitions.filterIsInstance<PluginInputNode.Group>().map { it.label }.toSet()
        val optionGroups = leaves.map { it.filter }.filterIsInstance<Filter.Group<*>>().map { it.name }.toSet()
        // A layout/option group with the same historical label cannot be distinguished. Never guess.
        val safeEntries = JsonArray(
            saved.filterNot { entry ->
                val row = entry as? JsonObject
                val name = (row?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.content
                name in layouts && name in optionGroups && row?.get("state") is JsonArray
            },
        )
        val hasLayout = safeEntries.any { entry ->
            val row = entry as? JsonObject
            val name = (row?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.content
            name in layouts && row?.get("state") is JsonArray
        }
        // Baseline JS presets flattened layout groups. Also accept recursive historical array snapshots.
        val projection = if (hasLayout) tree(inputs.definitions) else leaves.map { it.filter }
        FilterPresetState.restore(projection, safeEntries.toString())
        var result = inputs.values
        leaves.forEach { leaf ->
            val next = leaf.read()
            // Untouched checkbox arrays keep their original ordering/bytes, not option-list order.
            if (next != before[leaf.key]) result = result.put(leaf.key, next)
        }
        return PluginPresetCandidates(result)
    }

    private fun legacyLeaf(field: PluginInputNode.Field, value: PluginInputValue): LegacyLeaf? = when (field.type) {
        PluginInputKind.TEXT -> {
            val filter = object : Filter.Text(field.label, (value as PluginInputValue.StringValue).value) {}
            LegacyLeaf(field.key, filter) { PluginInputValue.StringValue(filter.state) }
        }
        PluginInputKind.MULTITEXT -> {
            val filter = object : Filter.MultiText(field.label, (value as PluginInputValue.StringList).value) {}
            LegacyLeaf(field.key, filter) { PluginInputValue.StringList(filter.state.toPersistentList()) }
        }
        PluginInputKind.SWITCH -> {
            val filter = object : Filter.CheckBox(field.label, (value as PluginInputValue.BooleanValue).value) {}
            LegacyLeaf(field.key, filter) { PluginInputValue.BooleanValue(filter.state) }
        }
        PluginInputKind.PICKER -> legacyPicker(field, value as PluginInputValue.StringValue)
        PluginInputKind.CHECKBOX -> {
            val selected = (value as PluginInputValue.StringList).value
            val options = field.options.orEmpty()
            val checks = options.map { option -> object : Filter.CheckBox(option.label, option.value in selected) {} }
            val filter = object : Filter.Group<Filter.CheckBox>(field.label, checks) {}
            LegacyLeaf(field.key, filter) {
                PluginInputValue.StringList(
                    options.filterIndexed { index, _ -> checks[index].state }.map { it.value }.toPersistentList(),
                )
            }
        }
        PluginInputKind.XCHECKBOX -> {
            val selected = value as PluginInputValue.Exclusions
            val options = field.options.orEmpty()
            val checks = options.map { option ->
                val state = when (option.value) {
                    in selected.include -> Filter.TriState.STATE_INCLUDE
                    in selected.exclude -> Filter.TriState.STATE_EXCLUDE
                    else -> Filter.TriState.STATE_IGNORE
                }
                object : Filter.TriState(option.label, state) {}
            }
            val filter = object : Filter.Group<Filter.TriState>(field.label, checks) {}
            LegacyLeaf(field.key, filter) {
                PluginInputValue.Exclusions(
                    options.filterIndexed { index, _ ->
                        checks[index].isIncluded()
                    }.map { it.value }.toPersistentList(),
                    options.filterIndexed { index, _ ->
                        checks[index].isExcluded()
                    }.map { it.value }.toPersistentList(),
                )
            }
        }
        else -> null // Previously unsupported kinds must not consume an old, same-label Text/Select entry.
    }

    private fun legacyPicker(field: PluginInputNode.Field, value: PluginInputValue.StringValue): LegacyLeaf? {
        val options = field.options.orEmpty()
        val selected = options.indexOfFirst { it.value == value.value }
        if (selected < 0) return null // No fabricated first-option default for an incompatible current value.
        val filter = object : Filter.Select<String>(field.label, options.map { it.label }.toTypedArray(), selected) {}
        return LegacyLeaf(field.key, filter) { PluginInputValue.StringValue(options[filter.state].value) }
    }
}
