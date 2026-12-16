package eu.kanade.tachiyomi.source

import android.content.Context
import android.content.SharedPreferences

interface ConfigurableSource : Source

fun ConfigurableSource.preferenceKey(): String = "source_$id"

fun ConfigurableSource.sourcePreferences(context: Context): SharedPreferences =
    sourcePreferences(context, preferenceKey())

fun sourcePreferences(context: Context, key: String): SharedPreferences =
    context.getSharedPreferences(key, Context.MODE_PRIVATE)
