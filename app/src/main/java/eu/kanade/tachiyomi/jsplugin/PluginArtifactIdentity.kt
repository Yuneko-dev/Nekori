package eu.kanade.tachiyomi.jsplugin

import java.nio.ByteBuffer
import java.security.MessageDigest

/** Length-framed role/path/presence/bytes: version labels and catalog URLs are not artifact identity. */
internal object PluginArtifactIdentity {
    data class Asset(val role: String, val outputPath: String?, val bytes: ByteArray?)

    fun calculate(code: String, assets: List<Asset>): String {
        require(assets.map { it.role }.distinct().size == assets.size) { "Duplicate artifact role" }
        val digest = MessageDigest.getInstance("SHA-256")
        fun field(bytes: ByteArray?) {
            digest.update(ByteBuffer.allocate(4).putInt(bytes?.size ?: -1).array())
            if (bytes != null) digest.update(bytes)
        }
        field("nekori-artifact-v1".toByteArray(Charsets.UTF_8))
        field(code.toByteArray(Charsets.UTF_8))
        assets.sortedBy { it.role }.forEach {
            field(it.role.toByteArray(Charsets.UTF_8))
            field(it.outputPath?.toByteArray(Charsets.UTF_8))
            field(it.bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
