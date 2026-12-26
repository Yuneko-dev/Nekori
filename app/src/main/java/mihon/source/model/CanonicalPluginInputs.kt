package mihon.source.model

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap

/** Native snapshots of the canonical contract; the shared API owns validation and default resolution. */
@Immutable
data class CanonicalPluginInputs(
    val definitions: PersistentList<PluginInputNode>,
    val values: PluginInputValues,
)

typealias PluginInputValues = PersistentMap<String, PluginInputValue>

@Immutable
sealed interface PluginInputValue {
    data class StringValue(val value: String) : PluginInputValue
    data class BooleanValue(val value: Boolean) : PluginInputValue
    data class NumberValue(val value: Double) : PluginInputValue
    data class StringList(val value: PersistentList<String>) : PluginInputValue
    data class Exclusions(
        val include: PersistentList<String>,
        val exclude: PersistentList<String>,
    ) : PluginInputValue
}

@Immutable
data class PluginInputOption(val label: String, val value: String)

enum class PluginInputKind(val wireName: String) {
    TEXT("text"),
    PASSWORD("password"),
    MULTITEXT("multitext"),
    NUMBER("number"),
    RANGE("range"),
    DATETIME("datetime"),
    SWITCH("switch"),
    PICKER("picker"),
    RADIO("radio"),
    CHECKBOX("checkbox"),
    XCHECKBOX("xcheckbox"),
    COLOR("color"),
}

enum class PluginSettingPersistence(val wireName: String) {
    PERSISTENT("persistent"),
    SESSION("session"),
    UNTIL_UPDATE("until-update"),
}

enum class PluginInputSchemaKind(val wireName: String) {
    FILTER("filter"),
    SETTING("setting"),
}

@Immutable
sealed interface PluginInputNode {
    data class Group(val label: String, val children: PersistentList<PluginInputNode>) : PluginInputNode
    data object Separator : PluginInputNode
    data class Field(
        val key: String,
        val label: String,
        val type: PluginInputKind,
        val defaultValue: PluginInputValue,
        val options: PersistentList<PluginInputOption>? = null,
        val min: Double? = null,
        val max: Double? = null,
        val step: Double? = null,
        val autocomplete: Boolean? = null,
        val persistence: PluginSettingPersistence? = null,
        val requiresRestart: Boolean? = null,
    ) : PluginInputNode
}

/** Groups are presentation only; the complete tree shares one flat, exact-key value namespace. */
internal fun Iterable<PluginInputNode>.inputFields(): Sequence<PluginInputNode.Field> = sequence {
    for (node in this@inputFields) {
        when (node) {
            is PluginInputNode.Field -> yield(node)
            is PluginInputNode.Group -> yieldAll(node.children.inputFields())
            PluginInputNode.Separator -> Unit
        }
    }
}
