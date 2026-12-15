package eu.kanade.domain.source

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import java.util.concurrent.ConcurrentHashMap

internal class ReactivePreferenceStore : PreferenceStore {

    private val entries = ConcurrentHashMap<String, MutableStateFlow<Any?>>()

    override fun getString(key: String, defaultValue: String): Preference<String> =
        preference(key, defaultValue)

    override fun getLong(key: String, defaultValue: Long): Preference<Long> =
        preference(key, defaultValue)

    override fun getInt(key: String, defaultValue: Int): Preference<Int> =
        preference(key, defaultValue)

    override fun getFloat(key: String, defaultValue: Float): Preference<Float> =
        preference(key, defaultValue)

    override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> =
        preference(key, defaultValue)

    override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> =
        preference(key, defaultValue)

    override fun <T> getObjectFromString(
        key: String,
        defaultValue: T,
        serializer: (T) -> String,
        deserializer: (String) -> T,
    ): Preference<T> = preference(key, defaultValue)

    override fun <T> getObjectFromInt(
        key: String,
        defaultValue: T,
        serializer: (T) -> Int,
        deserializer: (Int) -> T,
    ): Preference<T> = preference(key, defaultValue)

    override fun <T> getObjectSetFromStringSet(
        key: String,
        defaultValue: Set<T>,
        serializer: (T) -> String,
        deserializer: (String) -> T?,
    ): Preference<Set<T>> = preference(key, defaultValue)

    override fun getAll(): Map<String, *> = entries.mapValues { it.value.value }

    private fun <T> preference(key: String, defaultValue: T): Preference<T> {
        val state = entries.getOrPut(key) { MutableStateFlow(UNSET) }
        return ReactivePreference(state, key, defaultValue)
    }

    private class ReactivePreference<T>(
        private val state: MutableStateFlow<Any?>,
        private val key: String,
        private val defaultValue: T,
    ) : Preference<T> {

        override fun key(): String = key

        @Suppress("UNCHECKED_CAST")
        override fun get(): T {
            val raw = state.value
            return if (raw === UNSET) defaultValue else raw as T
        }

        override fun isSet(): Boolean = state.value !== UNSET

        override fun delete() {
            state.value = UNSET
        }

        override fun defaultValue(): T = defaultValue

        override fun changes(): Flow<T> = state.map { raw ->
            @Suppress("UNCHECKED_CAST")
            if (raw === UNSET) defaultValue else raw as T
        }

        override fun stateIn(scope: CoroutineScope): StateFlow<T> =
            changes().stateIn(scope, SharingStarted.Eagerly, get())

        override fun set(value: T) {
            state.value = value
        }
    }

    private companion object {
        val UNSET = Any()
    }
}
