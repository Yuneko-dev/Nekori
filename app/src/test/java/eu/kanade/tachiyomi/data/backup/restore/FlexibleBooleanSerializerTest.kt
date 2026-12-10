package eu.kanade.tachiyomi.data.backup.restore

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class FlexibleBooleanSerializerTest {
    @Test
    fun `unrecognized primitive flags restore as false`() {
        for (flag in listOf("null", "\"unknown\"", "0.5", "2147483648")) {
            assertEquals(false, Json.decodeFromString(FlexibleBooleanSerializer, flag), flag)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `binary flags decode using native boolean encoding`() {
        for (flag in listOf(false, true)) {
            val bytes = ProtoBuf.encodeToByteArray(kotlinx.serialization.serializer<Boolean>(), flag)
            assertEquals(flag, ProtoBuf.decodeFromByteArray(FlexibleBooleanSerializer, bytes))
        }
    }
}
