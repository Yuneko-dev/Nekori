package eu.kanade.presentation.more.settings.screen

import androidx.compose.ui.graphics.vector.ImageVector
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import mihon.icons.custommaterialsymbols.CustomMaterialSymbols
import mihon.icons.custommaterialsymbols.rounded.DownloadArrow
import mihon.icons.custommaterialsymbols.rounded.DownloadCircle
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.ChromeReaderMode
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.Error
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.roundedfilled.CheckCircle
import mihon.icons.simpleicons.Discord
import mihon.icons.simpleicons.Github
import mihon.icons.simpleicons.Reddit
import mihon.icons.simpleicons.SimpleIcons
import org.junit.jupiter.api.Test

class MaterialSymbolsAndNekoriIconsTest {

    @Test
    fun `valkyrie icon packs resolve non-empty vectors with expected autoMirror`() {
        val standardIcons: List<Pair<ImageVector, Boolean>> = listOf(
            MaterialSymbols.Rounded.Refresh to false,
            MaterialSymbols.Rounded.Check to false,
            MaterialSymbols.Rounded.Error to false,
            MaterialSymbols.RoundedFilled.CheckCircle to false,
            MaterialSymbols.AutoMirroredRounded.ChromeReaderMode to true,
            CustomMaterialSymbols.Rounded.DownloadCircle to false,
            CustomMaterialSymbols.Rounded.DownloadArrow to false,
            SimpleIcons.Discord to false,
            SimpleIcons.Github to false,
            SimpleIcons.Reddit to false,
        )

        standardIcons.forEach { (vector, expectedAutoMirror) ->
            vector.root.size shouldBeGreaterThan 0
            vector.autoMirror shouldBe expectedAutoMirror
        }
    }

    @Test
    fun `preserved Nekori settings icons resolve non-empty vectors`() {
        AiIcon.name shouldBe "AI"
        AiIcon.viewportWidth shouldBe 64f
        AiIcon.viewportHeight shouldBe 64f
        AiIcon.root.size shouldBeGreaterThan 0
        AiIcon.autoMirror.shouldBeFalse()

        DiscordIcon.name shouldBe "Discord"
        DiscordIcon.viewportWidth shouldBe 16f
        DiscordIcon.viewportHeight shouldBe 16f
        DiscordIcon.root.size shouldBeGreaterThan 0
        DiscordIcon.autoMirror.shouldBeFalse()

        SimpleIcons.Discord.root.size shouldBeGreaterThan 0
    }
}
