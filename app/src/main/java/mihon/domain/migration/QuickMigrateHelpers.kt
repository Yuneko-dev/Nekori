package mihon.domain.migration

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.isNovelSource
import tachiyomi.domain.manga.model.Manga

/**
 * Pairs each selectable manga with its plugin path, dropping the ones already favorited on
 * the target source. [existingFavoriteUrls] is the one-shot set of target-source favorite urls, so
 * duplicate detection is in-memory instead of one query per manga.
 *
 * The path is a source identity and is carried across verbatim: upstream normalizes the leading
 * slash to the target source's convention here, which would migrate an entry onto a key that does
 * not match what the plugin returns.
 */
fun quickMigrateTargets(
    selected: List<Manga>,
    existingFavoriteUrls: Set<String>,
): List<Pair<Manga, String>> =
    selected.mapNotNull { manga ->
        if (manga.url in existingFavoriteUrls) null else manga to manga.url
    }

/** The other half of [quickMigrateTargets]: the entries the target source already has. */
fun quickMigrateSkipped(
    selected: List<Manga>,
    existingFavoriteUrls: Set<String>,
): List<Manga> = selected.filter { it.url in existingFavoriteUrls }

/**
 * The sources a library can be quick-migrated to: every novel source except the one it is
 * leaving, by name. Only novel sources are offered whatever the source being left reports, since
 * a source that is no longer installed is a stub that does not know it was a novel source.
 */
fun <T : Source> quickMigrateTargetSources(sources: List<T>, fromSourceId: Long): List<T> =
    sources
        .filter { it.id != fromSourceId && it.isNovelSource() }
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
