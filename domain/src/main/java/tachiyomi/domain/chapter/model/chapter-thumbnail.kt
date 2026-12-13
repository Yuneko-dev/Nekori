@file:Suppress("ktlint:standard:filename")

// Adapted from https://github.com/mihonapp/mihon at 2cf5477dd03632af1ba30b5a1a5da0dfaedb8637.
// Copyright 2024 Mihon Open Source Project, Apache-2.0.

package tachiyomi.domain.chapter.model

import kotlinx.serialization.Serializable

@Serializable
data class ChapterThumbnail(val url: String, val aspectRatio: Double = 1.0) {
    companion object {
        fun of(url: String?, aspectRatio: Double = 1.0): ChapterThumbnail? = url?.takeIf { it.isNotBlank() }?.let {
            val ratio = aspectRatio.takeIf { value -> value.isFinite() } ?: 1.0
            ChapterThumbnail(it, ratio.coerceIn(0.5, 2.0))
        }
    }
}
