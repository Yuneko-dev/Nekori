# AI-Generated Background Assets

The background images in this directory were created with generative AI for use in **Nekori**.

They are intended as decorative reading backgrounds for the novel reader UI, including light and dark themes. The assets were generated and selected specifically for this project, then may have been resized, cropped, color-adjusted, or compressed (for example, to WebP) before being included in the repository.

## How Android uses these files

The bundled set is `default_01.webp` through `default_14.webp`.
[ReaderBackgroundManager](../../../java/eu/kanade/tachiyomi/data/background/ReaderBackgroundManager.kt)
lists supported images in this directory in filename order. Each bundled image has a stable ID
such as `asset:default_01.webp`. Keep existing names intact so saved selections still resolve.
Add new files directly here using zero-padded names; there is no separate image manifest.
User imports live in the user's backgrounds directory and are outside this notice.

[NovelWebViewBackground](../../../java/eu/kanade/tachiyomi/ui/reader/viewer/text/webview/NovelWebViewBackground.kt)
serves only the selected ID through `https://nekori.background` with `Cache-Control: no-store`.
Clearing a selection sends `image: ""`. The [reader host's browser fixture](../../../../../tools/reader-runtime/README.md)
checks background styling with synthetic images. Check new artwork separately in the Android
picker and reader for legibility in both light and dark themes.

## AI disclosure

These images were generated using OpenAI image-generation tools from prompts and creative direction provided by the project contributors.

Some generations may have used user-provided reference images only as visual guidance, such as for aspect ratio, composition, or general appearance. No claim is made that AI-generated output is necessarily unique.

OpenAI's Terms of Use state that, as between the user and OpenAI and to the extent permitted by applicable law, the user owns the generated Output. OpenAI also notes that AI output may not be unique and that other users may receive similar output.

See:

- https://openai.com/policies/terms-of-use/

## Copyright and licensing

Copyright protection for AI-generated material varies by jurisdiction.

In some jurisdictions, purely AI-generated material may not qualify for copyright protection unless there is sufficient human authorship, creative selection, arrangement, editing, or other protectable human contribution. The legal status of a particular image can therefore depend on how it was created and modified.

For example, the U.S. Copyright Office has stated that generative-AI output may be copyrightable only where a human author has determined sufficient expressive elements; merely providing prompts is not, by itself, sufficient.

See:

- https://www.copyright.gov/ai/
- https://www.copyright.gov/ai/Copyright-and-Artificial-Intelligence-Part-2-Copyrightability-Report.pdf

### Project license

To the extent that the Nekori project contributors hold copyright or other licensable rights in these assets, those rights are made available under the repository's license unless a specific file states otherwise.

This notice does **not** claim exclusive copyright over elements that are not eligible for copyright protection under applicable law.

## Third-party rights

The project does not intentionally claim ownership of third-party trademarks, copyrighted characters, logos, or other protected material that may coincidentally resemble elements in an AI-generated image.

Because generative AI can produce outputs that resemble existing works or other generated outputs, contributors should review assets before distribution and avoid using any image that appears to reproduce recognizable protected material too closely.

## Modification and redistribution

These assets may be resized, converted, compressed, recolored, or otherwise modified for use in Nekori.

Redistribution is subject to the repository license and to any rights that may apply under the laws of the jurisdiction in which the assets are used.

## Disclaimer

This notice is provided for transparency and project documentation only. It is not legal advice, and it does not guarantee that any particular AI-generated image is copyrightable, non-infringing, or eligible for exclusive rights in every jurisdiction.
