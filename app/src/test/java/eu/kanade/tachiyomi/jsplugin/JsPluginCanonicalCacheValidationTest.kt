package eu.kanade.tachiyomi.jsplugin

import eu.kanade.tachiyomi.jsplugin.model.decodeCanonicalRuntimeMetadata
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows

class JsPluginCanonicalCacheValidationTest {
    @TestFactory
    fun `canonical envelope validity matches API field and safety rules`(): List<DynamicTest> =
        CanonicalCacheFixtures.cases.map { case ->
            DynamicTest.dynamicTest(case.name) {
                if (case.valid) {
                    val cache = JsPluginManager.decodeCanonicalMetadataCache(case.body)
                    assertEquals("scan.source", cache.metadata.id)
                    assertEquals("historical label", cache.metadata.version)
                } else {
                    assertThrows<IllegalArgumentException>(case.name) {
                        JsPluginManager.decodeCanonicalMetadataCache(case.body)
                    }
                }
            }
        }

    @Test
    fun `runtime metadata uses the same strict nested validation without applying catalog HTTP rules`() {
        val valid = CanonicalCacheFixtures.cases.first { it.name == "valid non HTTP runtime base URL" }
        val metadata = Json.parseToJsonElement(valid.body).jsonObject.getValue("metadata").toString()
        assertEquals("historical non HTTP URL //# ", decodeCanonicalRuntimeMetadata(metadata).baseUrl)
        val invalid = CanonicalCacheFixtures.cases.first { it.name == "invalid header object" }
        assertThrows<IllegalArgumentException> {
            decodeCanonicalRuntimeMetadata(
                Json.parseToJsonElement(invalid.body).jsonObject.getValue("metadata").toString(),
            )
        }
    }
}
