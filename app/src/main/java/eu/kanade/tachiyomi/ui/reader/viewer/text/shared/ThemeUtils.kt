package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import android.content.Context
import android.graphics.Color
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences

object ThemeUtils {

    data class ThemeTokens(
        val cssVariables: String,
        val jsObject: String,
    )

    internal data class ReaderSurfaceRoles(
        val background: Int,
        val onBackground: Int,
        val surface: Int,
        val onSurface: Int,
        val surfaceVariant: Int,
        val onSurfaceVariant: Int,
        val outline: Int,
    )

    fun getThemeColors(context: Context, preferences: ReaderPreferences, theme: String): Pair<Int, Int> {
        val backgroundColor = preferences.novelBackgroundColor.get()
        val fontColor = preferences.novelFontColor.get()

        return when (theme) {
            "app" -> appColors(context)
            "dark" -> 0xFF121212.toInt() to 0xFFE0E0E0.toInt()
            "sepia" -> 0xFFF4ECD8.toInt() to 0xFF5B4636.toInt()
            "black" -> 0xFF000000.toInt() to 0xFFCCCCCC.toInt()
            "grey" -> 0xFF292832.toInt() to 0xFFCCCCCC.toInt()
            "custom" -> {
                val base = if (fontColor != 0 || backgroundColor == 0 || backgroundColor ushr 24 == 255) {
                    Color.WHITE
                } else {
                    appColors(context).first
                }
                customThemeColors(backgroundColor, fontColor, base)
            }
            else -> 0xFFFFFFFF.toInt() to 0xFF000000.toInt()
        }
    }

    internal fun customThemeColors(
        backgroundColor: Int,
        fontColor: Int,
        baseBackground: Int,
    ): Pair<Int, Int> {
        val background = backgroundColor.takeIf { it != 0 } ?: Color.WHITE
        val effectiveBackground = compositeOnOpaque(background, baseBackground)
        val text = fontColor.takeIf { it != 0 } ?: readableTextOn(effectiveBackground)
        return background to text
    }

    internal fun readableTextOn(background: Int): Int =
        if (contrastRatio(0xFFE0E0E0.toInt(), background) > contrastRatio(Color.BLACK, background)) {
            0xFFE0E0E0.toInt()
        } else {
            Color.BLACK
        }

    internal fun contrastRatio(foreground: Int, background: Int): Double {
        val opaqueBackground = compositeOnOpaque(background, Color.WHITE)
        val opaqueForeground = compositeOnOpaque(foreground, opaqueBackground)
        val foregroundLuminance = luminance(opaqueForeground)
        val backgroundLuminance = luminance(opaqueBackground)
        return (maxOf(foregroundLuminance, backgroundLuminance) + 0.05) /
            (minOf(foregroundLuminance, backgroundLuminance) + 0.05)
    }

    private fun luminance(color: Int): Double {
        fun channel(value: Int): Double {
            val normalized = value / 255.0
            return if (normalized <= 0.03928) normalized / 12.92 else Math.pow((normalized + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel((color shr 16) and 0xFF) +
            0.7152 * channel((color shr 8) and 0xFF) +
            0.0722 * channel(color and 0xFF)
    }

    internal fun readerSurfaceRoles(theme: String, background: Int, text: Int): ReaderSurfaceRoles? {
        if (theme == "app") return null
        return ReaderSurfaceRoles(
            background = background,
            onBackground = text,
            surface = background,
            onSurface = text,
            surfaceVariant = blendArgb(background, text, 0.12f),
            onSurfaceVariant = blendArgb(background, text, 0.75f),
            outline = blendArgb(background, text, 0.5f),
        )
    }

    internal fun readableAccentColor(accent: Int, background: Int, text: Int): Int =
        if (contrastRatio(accent, background) >= MIN_READABLE_CONTRAST) accent else text

    internal fun readerFeedbackBackground(background: Int, text: Int, appSurface: Int): Int {
        val effectiveBackground = compositeOnOpaque(background, appSurface)
        return blendArgb(effectiveBackground, compositeOnOpaque(text, effectiveBackground), 0.05f)
    }

    internal fun readerErrorColor(appError: Int, background: Int, text: Int, appSurface: Int): Int {
        // Check the feedback-owned opaque card, including translucent custom-reader colors;
        // never rewrite authored text or Material's paired error/container roles.
        val card = readerFeedbackBackground(background, text, appSurface)
        val candidates = listOf(appError, 0xFFBA1A1A.toInt(), 0xFFFFB4AB.toInt(), Color.BLACK, Color.WHITE)
        return candidates.first { contrastRatio(it, card) >= 4.5 }
    }

    fun getLinkColor(context: Context, background: Int, text: Int): Int {
        val effectiveBackground = if (background ushr 24 == 0xFF) {
            background
        } else {
            compositeOnOpaque(background, appColors(context).first)
        }
        val accent = resolveColorAttribute(
            context.theme,
            android.util.TypedValue(),
            com.google.android.material.R.attr.colorPrimary,
            text.toLong(),
        )
        return readableAccentColor(accent, effectiveBackground, text)
    }

    private const val MIN_READABLE_CONTRAST = 3.0

    // Keep color arithmetic Android-free so the default/alpha policy is covered by local unit tests.
    private fun compositeOnOpaque(color: Int, background: Int): Int {
        val alpha = color ushr 24
        fun channel(shift: Int): Int =
            (((color ushr shift) and 255) * alpha + ((background ushr shift) and 255) * (255 - alpha)) / 255
        return (255 shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    private fun blendArgb(background: Int, text: Int, fraction: Float): Int {
        fun channel(shift: Int): Int =
            (((background ushr shift) and 255) * (1 - fraction) + ((text ushr shift) and 255) * fraction).toInt()
        return (channel(24) shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    private fun appColors(context: Context): Pair<Int, Int> {
        val typedValue = android.util.TypedValue()
        val theme = context.theme
        val isNight = (
            context.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK
            ) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val background = resolveColorAttribute(
            theme,
            typedValue,
            com.google.android.material.R.attr.colorSurface,
            if (isNight) 0xFF121212L else 0xFFFFFFFFL,
        )
        val text = resolveColorAttribute(
            theme,
            typedValue,
            com.google.android.material.R.attr.colorOnSurface,
            if (isNight) 0xFFE0E0E0L else 0xFF000000L,
        )
        return background to text
    }

    internal fun effectiveSystemBarBackground(background: Int, appSurface: Int): Int =
        if (background ushr 24 == 0xFF) background else compositeOnOpaque(background, appSurface)

    internal fun colorToCss(color: Int): String {
        val alpha = (color ushr 24) and 0xFF
        if (alpha == 0xFF) return colorToHex(color)
        val alphaFraction = "%.3f".format(java.util.Locale.ROOT, alpha / 255.0)
        return "rgba(${(color shr 16) and 0xFF},${(color shr 8) and 0xFF},${color and 0xFF},$alphaFraction)"
    }

    fun getThemeTokens(context: Context, preferences: ReaderPreferences, theme: String): ThemeTokens {
        val (readerBgColor, readerTextColor) = getThemeColors(context, preferences, theme)

        val typedValue = android.util.TypedValue()
        val appTheme = context.theme

        val mdSysColorPrimary =
            resolveColorAttribute(appTheme, typedValue, com.google.android.material.R.attr.colorPrimary, 0xFF006A6A)
        val mdSysColorOnPrimary =
            resolveColorAttribute(appTheme, typedValue, com.google.android.material.R.attr.colorOnPrimary, 0xFFFFFFFF)
        val mdSysColorPrimaryContainer =
            resolveColorAttribute(
                appTheme,
                typedValue,
                com.google.android.material.R.attr.colorPrimaryContainer,
                0xFF6FF7F6,
            )
        val mdSysColorOnPrimaryContainer =
            resolveColorAttribute(
                appTheme,
                typedValue,
                com.google.android.material.R.attr.colorOnPrimaryContainer,
                0xFF002020,
            )
        val mdSysColorSecondary =
            resolveColorAttribute(appTheme, typedValue, com.google.android.material.R.attr.colorSecondary, 0xFF006A6A)
        val mdSysColorOnSecondary =
            resolveColorAttribute(appTheme, typedValue, com.google.android.material.R.attr.colorOnSecondary, 0xFFFFFFFF)
        val mdSysColorSecondaryContainer =
            resolveColorAttribute(
                appTheme,
                typedValue,
                com.google.android.material.R.attr.colorSecondaryContainer,
                0xFF6FF7F6,
            )
        val mdSysColorOnSecondaryContainer =
            resolveColorAttribute(
                appTheme,
                typedValue,
                com.google.android.material.R.attr.colorOnSecondaryContainer,
                0xFF002020,
            )
        val mdSysColorTertiary =
            resolveColorAttribute(appTheme, typedValue, com.google.android.material.R.attr.colorTertiary, 0xFF006A6A)
        val mdSysColorOnTertiary =
            resolveColorAttribute(appTheme, typedValue, com.google.android.material.R.attr.colorOnTertiary, 0xFFFFFFFF)
        val mdSysColorTertiaryContainer =
            resolveColorAttribute(
                appTheme,
                typedValue,
                com.google.android.material.R.attr.colorTertiaryContainer,
                0xFF6FF7F6,
            )
        val mdSysColorOnTertiaryContainer =
            resolveColorAttribute(
                appTheme,
                typedValue,
                com.google.android.material.R.attr.colorOnTertiaryContainer,
                0xFF002020,
            )
        val mdSysColorError =
            resolveColorAttribute(appTheme, typedValue, com.google.android.material.R.attr.colorError, 0xFFB3261E)
        val appSurface = if (readerBgColor ushr 24 == 0xFF) readerBgColor else appColors(context).first
        val readerFeedbackBackground = readerFeedbackBackground(readerBgColor, readerTextColor, appSurface)
        val readerErrorColor = readerErrorColor(
            mdSysColorError,
            readerBgColor,
            readerTextColor,
            appSurface,
        )
        val mdSysColorOnError =
            resolveColorAttribute(appTheme, typedValue, com.google.android.material.R.attr.colorOnError, 0xFFFFFFFF)
        val mdSysColorErrorContainer =
            resolveColorAttribute(
                appTheme,
                typedValue,
                com.google.android.material.R.attr.colorErrorContainer,
                0xFFF9DEDC,
            )
        val mdSysColorOnErrorContainer =
            resolveColorAttribute(
                appTheme,
                typedValue,
                com.google.android.material.R.attr.colorOnErrorContainer,
                0xFF410E0B,
            )
        val readerSurfaceRoles = readerSurfaceRoles(theme, readerBgColor, readerTextColor)
        val mdSysColorBackground = readerSurfaceRoles?.background ?: resolveColorAttribute(
            appTheme,
            typedValue,
            android.R.attr.colorBackground,
            readerBgColor.toLong(),
        )
        val mdSysColorOnBackground = readerSurfaceRoles?.onBackground ?: resolveColorAttribute(
            appTheme,
            typedValue,
            com.google.android.material.R.attr.colorOnBackground,
            readerTextColor.toLong(),
        )
        val mdSysColorSurface = readerSurfaceRoles?.surface ?: resolveColorAttribute(
            appTheme,
            typedValue,
            com.google.android.material.R.attr.colorSurface,
            readerBgColor.toLong(),
        )
        val mdSysColorOnSurface = readerSurfaceRoles?.onSurface ?: resolveColorAttribute(
            appTheme,
            typedValue,
            com.google.android.material.R.attr.colorOnSurface,
            readerTextColor.toLong(),
        )
        val mdSysColorSurfaceVariant = readerSurfaceRoles?.surfaceVariant ?: resolveColorAttribute(
            appTheme,
            typedValue,
            com.google.android.material.R.attr.colorSurfaceVariant,
            0xFFCCC7C0,
        )
        val mdSysColorOnSurfaceVariant = readerSurfaceRoles?.onSurfaceVariant ?: resolveColorAttribute(
            appTheme,
            typedValue,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            0xFF49454E,
        )
        val mdSysColorOutline = readerSurfaceRoles?.outline ?: resolveColorAttribute(
            appTheme,
            typedValue,
            com.google.android.material.R.attr.colorOutline,
            0xFF79747E,
        )

        val cssVariables = """
            :root {
                --md-sys-color-primary: ${colorToCss(mdSysColorPrimary)};
                --md-sys-color-on-primary: ${colorToCss(mdSysColorOnPrimary)};
                --md-sys-color-primary-container: ${colorToCss(mdSysColorPrimaryContainer)};
                --md-sys-color-on-primary-container: ${colorToCss(mdSysColorOnPrimaryContainer)};
                --md-sys-color-secondary: ${colorToCss(mdSysColorSecondary)};
                --md-sys-color-on-secondary: ${colorToCss(mdSysColorOnSecondary)};
                --md-sys-color-secondary-container: ${colorToCss(mdSysColorSecondaryContainer)};
                --md-sys-color-on-secondary-container: ${colorToCss(mdSysColorOnSecondaryContainer)};
                --md-sys-color-tertiary: ${colorToCss(mdSysColorTertiary)};
                --md-sys-color-on-tertiary: ${colorToCss(mdSysColorOnTertiary)};
                --md-sys-color-tertiary-container: ${colorToCss(mdSysColorTertiaryContainer)};
                --md-sys-color-on-tertiary-container: ${colorToCss(mdSysColorOnTertiaryContainer)};
                --md-sys-color-error: ${colorToCss(mdSysColorError)};
                --md-sys-color-on-error: ${colorToCss(mdSysColorOnError)};
                --md-sys-color-error-container: ${colorToCss(mdSysColorErrorContainer)};
                --md-sys-color-on-error-container: ${colorToCss(mdSysColorOnErrorContainer)};
                --md-sys-color-background: ${colorToCss(mdSysColorBackground)};
                --md-sys-color-on-background: ${colorToCss(mdSysColorOnBackground)};
                --md-sys-color-surface: ${colorToCss(mdSysColorSurface)};
                --md-sys-color-on-surface: ${colorToCss(mdSysColorOnSurface)};
                --md-sys-color-surface-variant: ${colorToCss(mdSysColorSurfaceVariant)};
                --md-sys-color-on-surface-variant: ${colorToCss(mdSysColorOnSurfaceVariant)};
                --md-sys-color-outline: ${colorToCss(mdSysColorOutline)};
                --nekori-reader-background: ${colorToCss(readerBgColor)};
                --tsundoku-reader-background: var(--nekori-reader-background);
                --nekori-reader-text: ${colorToCss(readerTextColor)};
                --tsundoku-reader-text: var(--nekori-reader-text);
                --reader-error-color: ${colorToCss(readerErrorColor)};
                --reader-feedback-background-color: ${colorToCss(readerFeedbackBackground)};
            }
        """.trimIndent()

        val jsObject = """
            {
                "mdSysColorPrimary": "${colorToCss(mdSysColorPrimary)}",
                "mdSysColorOnPrimary": "${colorToCss(mdSysColorOnPrimary)}",
                "mdSysColorPrimaryContainer": "${colorToCss(mdSysColorPrimaryContainer)}",
                "mdSysColorOnPrimaryContainer": "${colorToCss(mdSysColorOnPrimaryContainer)}",
                "mdSysColorSecondary": "${colorToCss(mdSysColorSecondary)}",
                "mdSysColorOnSecondary": "${colorToCss(mdSysColorOnSecondary)}",
                "mdSysColorSecondaryContainer": "${colorToCss(mdSysColorSecondaryContainer)}",
                "mdSysColorOnSecondaryContainer": "${colorToCss(mdSysColorOnSecondaryContainer)}",
                "mdSysColorTertiary": "${colorToCss(mdSysColorTertiary)}",
                "mdSysColorOnTertiary": "${colorToCss(mdSysColorOnTertiary)}",
                "mdSysColorTertiaryContainer": "${colorToCss(mdSysColorTertiaryContainer)}",
                "mdSysColorOnTertiaryContainer": "${colorToCss(mdSysColorOnTertiaryContainer)}",
                "mdSysColorError": "${colorToCss(mdSysColorError)}",
                "mdSysColorOnError": "${colorToCss(mdSysColorOnError)}",
                "mdSysColorErrorContainer": "${colorToCss(mdSysColorErrorContainer)}",
                "mdSysColorOnErrorContainer": "${colorToCss(mdSysColorOnErrorContainer)}",
                "mdSysColorBackground": "${colorToCss(mdSysColorBackground)}",
                "mdSysColorOnBackground": "${colorToCss(mdSysColorOnBackground)}",
                "mdSysColorSurface": "${colorToCss(mdSysColorSurface)}",
                "mdSysColorOnSurface": "${colorToCss(mdSysColorOnSurface)}",
                "mdSysColorSurfaceVariant": "${colorToCss(mdSysColorSurfaceVariant)}",
                "mdSysColorOnSurfaceVariant": "${colorToCss(mdSysColorOnSurfaceVariant)}",
                "mdSysColorOutline": "${colorToCss(mdSysColorOutline)}",
                "nekoriReaderBackground": "${colorToCss(readerBgColor)}",
                "tsundokuReaderBackground": "${colorToCss(readerBgColor)}",
                "nekoriReaderText": "${colorToCss(readerTextColor)}",
                "tsundokuReaderText": "${colorToCss(readerTextColor)}",
                "readerErrorColor": "${colorToCss(readerErrorColor)}",
                "readerFeedbackBackgroundColor": "${colorToCss(readerFeedbackBackground)}"
            }
        """.trimIndent()

        return ThemeTokens(cssVariables, jsObject)
    }

    internal fun colorToHex(color: Int): String = String.format("#%06X", 0xFFFFFF and color)

    private fun resolveColorAttribute(
        theme: android.content.res.Resources.Theme,
        typedValue: android.util.TypedValue,
        attr: Int,
        fallback: Long,
    ): Int {
        return if (theme.resolveAttribute(attr, typedValue, true)) {
            typedValue.data
        } else {
            fallback.toInt()
        }
    }
}
