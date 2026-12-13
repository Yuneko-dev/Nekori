package mihon.source.model

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.PersistentList

@Immutable
sealed interface PluginHomepageAction {
    data object Popular : PluginHomepageAction
    data object Latest : PluginHomepageAction
    data class Custom(val value: String) : PluginHomepageAction
}

@Immutable
sealed interface PluginHomepageEntry {
    val action: PluginHomepageAction

    data object Popular : PluginHomepageEntry {
        override val action = PluginHomepageAction.Popular
    }
    data object Latest : PluginHomepageEntry {
        override val action = PluginHomepageAction.Latest
    }
    data class Custom(val title: String, val value: String) : PluginHomepageEntry {
        override val action = PluginHomepageAction.Custom(value)
    }
}

@Immutable
data class PluginHomepage(val entries: PersistentList<PluginHomepageEntry>) {
    /** Empty is legitimate. Neither opening a source nor a failed load invents Popular/Latest. */
    fun initialAction(preferred: PluginHomepageAction? = null): PluginHomepageAction? =
        entries.firstOrNull { it.action == preferred }?.action ?: entries.firstOrNull()?.action
}

/** Session/context belongs to the host call options, not source arguments or native provenance. */
@Immutable
sealed interface SubmittedPluginListing {
    /** Null means omitted, not an explicit empty values object. */
    val filters: PluginInputValues?

    data class Homepage(
        val action: PluginHomepageAction,
        override val filters: PluginInputValues? = null,
    ) : SubmittedPluginListing

    data class Search(
        val query: String,
        override val filters: PluginInputValues? = null,
    ) : SubmittedPluginListing
}
