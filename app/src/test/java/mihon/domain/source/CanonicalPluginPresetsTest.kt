package mihon.domain.source

import eu.kanade.domain.source.interactor.FilterPresetState
import eu.kanade.tachiyomi.source.model.Filter
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import mihon.source.model.CanonicalPluginInputs
import mihon.source.model.CanonicalPluginMapper
import mihon.source.model.PluginInputNode
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.inputFields
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CanonicalPluginPresetsTest {
    @Test
    fun `canonical presets follow exact raw key kind and option values rather than labels or layout`() {
        val original = inputs()
        val saved = original.values
            .put("raw.key /#", PluginInputValue.StringValue(" saved /# "))
            .put("pick", PluginInputValue.StringValue("done"))
            .put("enabled", PluginInputValue.BooleanValue(false))
        val state = CanonicalPluginPresets.encode(original, saved)
        val fields = original.definitions.inputFields().toList().reversed().map { field ->
            field.copy(label = "Renamed ${field.label}", options = field.options?.reversed()?.toPersistentList())
        }
        val current = original.copy(
            definitions = persistentListOf(PluginInputNode.Group("Moved", fields.toPersistentList())),
        )
        val restored = CanonicalPluginPresets.restore(current, state)
        assertEquals(saved, restored.values)
        assertEquals(emptySet<String>(), restored.incompatibleKeys)
        assertEquals(PluginInputValue.StringValue(""), original.values["raw.key /#"])
        assertFalse(state.contains("Renamed"))
    }

    @Test
    fun `unknown and changed kinds preserve current values and report incompatible candidates`() {
        val current = inputs()
        val saved = """{"schemaVersion":1,"values":{
          "missing":{"type":"text","value":"keep authored bytes"},
          "enabled":{"type":"text","value":"not a bool"},
          "raw.key /#":{"type":"text","value":"accepted candidate"}
        }}"""
        val restored = CanonicalPluginPresets.restore(current, saved)
        assertEquals(setOf("missing", "enabled"), restored.incompatibleKeys)
        assertEquals(current.values["enabled"], restored.values["enabled"])
        assertEquals(PluginInputValue.StringValue("accepted candidate"), restored.values["raw.key /#"])
        assertEquals(PluginInputValue.NumberValue(0.0), restored.values["rating"])
    }

    @Test
    fun `canonical values remain candidates and never run a native bounds or option validator`() {
        val saved = """{"schemaVersion":1,"values":{
          "rating":{"type":"number","value":-100.125},
          "pick":{"type":"picker","value":"obsolete-value"}
        }}"""
        val restored = CanonicalPluginPresets.restore(inputs(), saved)
        assertEquals(PluginInputValue.NumberValue(-100.125), restored.values["rating"])
        assertEquals(PluginInputValue.StringValue("obsolete-value"), restored.values["pick"])
    }

    @Test
    fun `historical flattened arrays reuse the old codec option labels and validated index fallbacks`() {
        val oldText = object : Filter.Text("Query", " legacy text ") {}
        val oldPicker = object : Filter.Select<String>("State", arrayOf("Done", "Any"), 0) {}
        val oldChecks = object : Filter.Group<Filter.CheckBox>(
            "Tags",
            listOf(object : Filter.CheckBox("Beta", true) {}),
        ) {}
        val oldTri = object : Filter.Group<Filter.TriState>(
            "Exclusions",
            listOf(object : Filter.TriState("Alpha", Filter.TriState.STATE_EXCLUDE) {}),
        ) {}
        val saved = FilterPresetState.serialize(listOf(oldText, oldPicker, oldChecks, oldTri))
        val original = inputs()
        val restored = CanonicalPluginPresets.restore(original, saved).values
        assertEquals(PluginInputValue.StringValue(" legacy text "), restored["raw.key /#"])
        assertEquals(PluginInputValue.StringValue("done"), restored["pick"])
        assertEquals(PluginInputValue.StringList(persistentListOf("b")), restored["tags"])
        assertEquals(PluginInputValue.Exclusions(persistentListOf(), persistentListOf("a")), restored["exclude"])
        assertEquals(original.values["rating"], restored["rating"])
        val indexed = CanonicalPluginPresets.restore(original, """[{"name":"State","state":1}]""")
        assertEquals(PluginInputValue.StringValue("done"), indexed.values["pick"])
        val invalid = CanonicalPluginPresets.restore(original, """[{"name":"State","state":999}]""")
        assertEquals(original.values["pick"], invalid.values["pick"])
    }

    @Test
    fun `recursive old arrays preserve name kind matching while duplicate labels remain ambiguous`() {
        val restored = CanonicalPluginPresets.restore(
            inputs(),
            """[{"name":"Layout","kind":"group","state":[
              {"name":"Query","kind":"text","state":"nested"},
              {"name":"Enabled","kind":"checkbox","state":false}
            ]}]""",
        )
        assertEquals(PluginInputValue.StringValue("nested"), restored.values["raw.key /#"])
        assertEquals(PluginInputValue.BooleanValue(false), restored.values["enabled"])
        val current = inputs()
        val ambiguous = """[{"name":"Query","kind":"text","state":"first"},
          {"name":"Query","kind":"text","state":"second"}]"""
        assertEquals(current.values, CanonicalPluginPresets.restore(current, ambiguous).values)
    }

    @Test
    fun `unchanged legacy option groups do not normalize received arrays or consume unsupported kinds`() {
        val current = inputs().let {
            it.copy(values = it.values.put("tags", PluginInputValue.StringList(persistentListOf("b", "a", "a"))))
        }
        assertEquals(current.values, CanonicalPluginPresets.restore(current, "[]").values)
        val wrongKind = """[{"name":"Rating","kind":"text","state":"not a number"},
          {"name":"Password","kind":"text","state":"do not import as password"}]"""
        assertEquals(current.values, CanonicalPluginPresets.restore(current, wrongKind).values)
    }

    @Test
    fun `layout versus option group label collision never guesses which old array meant`() {
        val original = inputs()
        val current = original.copy(
            definitions = original.definitions.map { node ->
                if (node is PluginInputNode.Group) node.copy(label = "Tags") else node
            }.toPersistentList(),
        )
        val saved = """[{"name":"Tags","kind":"group","state":[{"name":"Beta","kind":"checkbox","state":true}]}]"""
        assertEquals(current.values, CanonicalPluginPresets.restore(current, saved).values)
    }

    @Test
    fun `malformed canonical presets are not silently reinterpreted as historical arrays`() {
        listOf(
            "null",
            "{}",
            """{"schemaVersion":2,"values":{}}""",
            """{"schemaVersion":"1","values":{}}""",
            """{"schemaVersion":1,"values":{"enabled":{"type":"switch","value":"false"}}}""",
        ).forEach { saved ->
            assertThrows<IllegalArgumentException> { CanonicalPluginPresets.restore(inputs(), saved) }
        }
    }

    private fun inputs(): CanonicalPluginInputs = CanonicalPluginMapper.decodeInputs(
        """{"definitions":[{"type":"group","label":"Layout","children":[
          {"type":"text","key":"raw.key /#","label":"Query","defaultValue":""},
          {"type":"picker","key":"pick","label":"State","defaultValue":"any","options":[{"label":"Any","value":"any"},{"label":"Done","value":"done"}]},
          {"type":"switch","key":"enabled","label":"Enabled","defaultValue":true},
          {"type":"checkbox","key":"tags","label":"Tags","defaultValue":[],"options":[{"label":"Alpha","value":"a"},{"label":"Beta","value":"b"}]},
          {"type":"xcheckbox","key":"exclude","label":"Exclusions","defaultValue":{"include":[],"exclude":[]},"options":[{"label":"Alpha","value":"a"},{"label":"Beta","value":"b"}]},
          {"type":"number","key":"rating","label":"Rating","defaultValue":0,"min":0,"max":5},
          {"type":"password","key":"password","label":"Password","defaultValue":""}
        ]}],"values":{"raw.key /#":"","pick":"any","enabled":true,"tags":[],"exclude":{"include":[],"exclude":[]},"rating":0,"password":""}}""",
        PluginInputSchemaKind.FILTER,
    )
}
