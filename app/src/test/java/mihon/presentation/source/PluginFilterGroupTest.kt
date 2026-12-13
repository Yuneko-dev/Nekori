package mihon.presentation.source

import eu.kanade.tachiyomi.ui.browse.source.browse.pluginFilterRows
import kotlinx.collections.immutable.persistentListOf
import kotlinx.serialization.json.Json
import mihon.source.model.CanonicalPluginMapper
import mihon.source.model.PluginBrowseState
import mihon.source.model.PluginHomepage
import mihon.source.model.PluginInputKind
import mihon.source.model.PluginInputNode
import mihon.source.model.PluginInputSchemaKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PluginFilterGroupTest {
    @Test
    fun `layout groups and separators remain sections in authored order, never nested offsets or extra controls`() {
        val field = PluginInputNode.Field(
            "id",
            "Title",
            PluginInputKind.TEXT,
            mihon.source.model.PluginInputValue.StringValue(""),
        )
        val inner = PluginInputNode.Group("Inner", persistentListOf(field))
        val outer = PluginInputNode.Group("Outer", persistentListOf(PluginInputNode.Separator, inner))
        assertEquals(listOf(outer, PluginInputNode.Separator, inner, field), pluginFilterRows(listOf(outer)))
    }

    @Test
    fun `only checkbox and exclusion filters are collapsible choice groups`() {
        assertEquals(
            listOf(PluginInputKind.CHECKBOX, PluginInputKind.XCHECKBOX),
            PluginInputKind.entries.filter { it.isFilterGroup(PluginInputSchemaKind.FILTER) },
        )
        assertTrue(PluginInputKind.entries.none { it.isFilterGroup(PluginInputSchemaKind.SETTING) })
    }

    @Test
    fun `nested choice groups keep original keys and include exclude IDs through filter only search`() {
        val values = """{"type":["01"],"genres":{"include":["include-id"],"exclude":["exclude-id"]}}"""
        val inputs = CanonicalPluginMapper.decodeInputs(
            """{"definitions":[{"type":"group","label":"Filters","children":[
              {"type":"checkbox","key":"type","label":"Type","defaultValue":[],
               "options":[{"label":"Type A","value":"01"}]},
              {"type":"xcheckbox","key":"genres","label":"Thể loại","defaultValue":{"include":[],"exclude":[]},
               "options":[{"label":"Same","value":"include-id"},{"label":"Same","value":"exclude-id"}]}
            ]}],"values":$values}""",
            PluginInputSchemaKind.FILTER,
        )
        val group = inputs.definitions.single() as PluginInputNode.Group
        assertTrue(
            group.children.all {
                (it as PluginInputNode.Field).type.isFilterGroup(PluginInputSchemaKind.FILTER)
            },
        )
        val state = PluginBrowseState.initial(PluginHomepage(persistentListOf()), inputs, null)
        val request = state.openFilters().apply().request!!
        assertEquals(
            Json.parseToJsonElement("""{"page":1,"query":"","filters":$values}"""),
            CanonicalPluginMapper.encodeListing(request, 1),
        )
    }
}
