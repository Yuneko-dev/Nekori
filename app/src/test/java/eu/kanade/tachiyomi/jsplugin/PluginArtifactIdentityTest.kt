package eu.kanade.tachiyomi.jsplugin

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

class PluginArtifactIdentityTest {
    private fun asset(role: String, path: String?, text: String?) =
        PluginArtifactIdentity.Asset(role, path, text?.toByteArray(Charsets.UTF_8))

    @Test
    fun `identity includes icon bytes declared paths and explicit asset presence`() {
        val assets = listOf(asset("icon", "icon.png", "icon-one"), asset("customJS", "player.js", "code"))
        val original = PluginArtifactIdentity.calculate("exports.default={}", assets)
        assertEquals(original, PluginArtifactIdentity.calculate("exports.default={}", assets.reversed()))
        assertNotEquals(original, PluginArtifactIdentity.calculate("changed-code", assets))
        assertNotEquals(
            original,
            PluginArtifactIdentity.calculate(
                "exports.default={}",
                assets.map {
                    if (it.role == "icon") asset("icon", "icon.png", "icon-two") else it
                },
            ),
        )
        assertNotEquals(
            original,
            PluginArtifactIdentity.calculate(
                "exports.default={}",
                assets.map {
                    if (it.role == "icon") asset("icon", "renamed.png", "icon-one") else it
                },
            ),
        )
        assertNotEquals(
            PluginArtifactIdentity.calculate("code", listOf(asset("customJS", null, null))),
            PluginArtifactIdentity.calculate("code", listOf(asset("customJS", null, ""))),
        )
    }

    @Test
    fun `role framing prevents code asset and path concatenation collisions`() {
        assertNotEquals(
            PluginArtifactIdentity.calculate("ab", listOf(asset("icon", "c", "d"))),
            PluginArtifactIdentity.calculate("a", listOf(asset("icon", "bc", "d"))),
        )
        assertNotEquals(
            PluginArtifactIdentity.calculate("code", listOf(asset("customJS", "x", "same"))),
            PluginArtifactIdentity.calculate("code", listOf(asset("customCSS", "x", "same"))),
        )
    }
}
