# Translating Nekori

Nekori uses two moko-resources modules. Reuse an existing string when its meaning fits.

| Module | English resources | Use |
| --- | --- | --- |
| `:i18n` (`MR`) | [base](./src/commonMain/moko-resources/base/) | Shared Mihon strings. Contribute upstream translations through [Mihon on Weblate](https://hosted.weblate.org/engage/mihon/). |
| `:i18n-novel` (`TDMR`) | [base](../i18n-novel/src/commonMain/moko-resources/base/) | Novel features and Nekori-specific wording. Submit translations by pull request here. |

For new fork-specific text, add the English key to `:i18n-novel` and use `TDMR.strings` or
`TDMR.plurals` in Kotlin. Translate the corresponding `strings.xml` or `plurals.xml` in the sibling
locale directory, such as [vi](../i18n-novel/src/commonMain/moko-resources/vi/). Preserve resource
names, placeholder numbers and types, markup and escapes. Use the target language's plural forms.

Only `:i18n` generates `locales_config.xml` for the Android language picker. Adding a second copy
in `:i18n-novel` or `:app` replaces the generated list rather than extending it.

The [translation workflow](../.github/workflows/lint-translations.yml) runs `xmllint --noout` on
both modules' string and plural files for relevant pull requests. It checks XML syntax only.
Review formatting arguments and verify the translated text fits its screen.
