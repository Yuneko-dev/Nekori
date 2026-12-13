package eu.kanade.tachiyomi.jsruntime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl
import java.net.URI
import java.util.Locale

/** Immutable version-1 compiled-rule consumer. It never parses declarations or derives grants. */
class JsHostPermissionPolicy private constructor(private val rules: List<Rule>) {
    fun allows(url: String): Boolean {
        val target = target(url) ?: return false
        return rules.any { rule ->
            (rule.scheme == "*" || rule.scheme == target.scheme) &&
                (rule.port == null || rule.port == target.port) &&
                (
                    rule.host == "*" || rule.host == target.host ||
                        (rule.subdomains && target.host.endsWith(".${rule.host}"))
                    )
        }
    }

    fun requireAllowed(url: String) {
        require(allows(url)) { "Source request is not allowed by plugin host permissions" }
    }

    private data class Rule(val scheme: String, val host: String, val subdomains: Boolean, val port: String?)
    private data class Target(val scheme: String, val host: String, val port: String)

    companion object {
        fun decode(json: String): JsHostPermissionPolicy = try {
            decode(Json.parseToJsonElement(json) as? JsonObject ?: invalid())
        } catch (_: Exception) {
            invalid()
        }

        fun decode(json: JsonObject): JsHostPermissionPolicy {
            require(json.keys == setOf("version", "rules")) { INVALID_POLICY }
            val version = json["version"] as? JsonPrimitive ?: invalid()
            require(!version.isString && version.intOrNull == 1) { INVALID_POLICY }
            val rules = json["rules"] as? JsonArray ?: invalid()
            return JsHostPermissionPolicy(
                rules.map { value ->
                    val rule = value as? JsonObject ?: invalid()
                    require(rule.keys == setOf("scheme", "host", "subdomains", "port")) { INVALID_POLICY }
                    val scheme = rule.string("scheme")
                    require(scheme == "http" || scheme == "https" || scheme == "*") { INVALID_POLICY }
                    val host = rule.string("host")
                    val subdomains = (rule["subdomains"] as? JsonPrimitive)?.takeUnless { it.isString }
                        ?.booleanOrNull ?: invalid()
                    val port = when (rule["port"]) {
                        JsonNull -> null
                        else -> rule.string("port").also {
                            val portNumber = it.toIntOrNull()
                            require(
                                it.isNotEmpty() && it.all { c -> c in '0'..'9' } &&
                                    portNumber != null && portNumber in 0..65535 && scheme != "*",
                            ) { INVALID_POLICY }
                        }
                    }
                    require(host == "*" || canonicalHost(host) == host) { INVALID_POLICY }
                    require(!subdomains || (host != "*" && ':' !in host && !isNumericHost(host))) { INVALID_POLICY }
                    Rule(scheme, host, subdomains, port)
                },
            )
        }

        private fun JsonObject.string(key: String): String {
            val value = this[key] as? JsonPrimitive ?: invalid()
            require(value.isString) { INVALID_POLICY }
            return value.content
        }

        private fun invalid(): Nothing = throw IllegalArgumentException(INVALID_POLICY)

        private fun target(value: String): Target? {
            return try {
                if (value.any { it <= ' ' || it == '\u007f' || it == '\\' }) return null
                val uri = URI(value)
                val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
                if (scheme != "http" && scheme != "https") return null
                val authority = uri.rawAuthority ?: return null
                if ('@' in authority) return null
                val host: String
                val portToken: String?
                if (authority.startsWith('[')) {
                    val end = authority.indexOf(']')
                    if (end < 0) return null
                    host = authority.substring(0, end + 1)
                    val suffix = authority.substring(end + 1)
                    if (suffix.isNotEmpty() && !suffix.startsWith(':')) return null
                    portToken = suffix.takeIf { it.isNotEmpty() }?.drop(1)
                } else {
                    if (authority.count { it == ':' } > 1) return null
                    host = authority.substringBefore(':')
                    portToken = if (':' in authority) authority.substringAfter(':') else null
                }
                val port = if (portToken.isNullOrEmpty()) {
                    if (scheme == "https") "443" else "80"
                } else {
                    if (!portToken.all { it in '0'..'9' }) return null
                    val number = portToken.toIntOrNull() ?: return null
                    if (number !in 0..65535) return null
                    number.toString()
                }
                Target(scheme, canonicalHost(host) ?: return null, port)
            } catch (_: Exception) {
                null
            }
        }

        private fun canonicalHost(value: String): String? {
            return try {
                if (value.isEmpty() || value.any { it <= ' ' || it in "*/\\?#@" }) return null
                // The SDK strips trailing DNS dots; OkHttp rejects repeated dots before normalization.
                val input = if (':' !in value && value.endsWith("..")) value.trimEnd('.') else value
                if (input.isEmpty()) return null
                val host = HttpUrl.Builder().scheme("http").host(input).build().host
                if (':' in value) {
                    if (':' in host) return "[$host]"
                    // InetAddress-backed canonicalizers may collapse IPv4-mapped IPv6 into IPv4.
                    val parts = host.split('.').map { it.toIntOrNull() ?: return null }
                    if (parts.size != 4) return null
                    val high = ((parts[0] shl 8) or parts[1]).toString(16)
                    val low = ((parts[2] shl 8) or parts[3]).toString(16)
                    return "[::ffff:$high:$low]"
                }
                val stripped = host.trimEnd('.')
                if (stripped.isEmpty()) return null
                if (!isNumericHost(stripped)) return stripped
                if (input != value || host.length - stripped.length > 1) return null
                canonicalIpv4(stripped)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun isNumericHost(host: String): Boolean {
            val last = host.substringAfterLast('.')
            return (last.isNotEmpty() && last.all { it in '0'..'9' }) ||
                (last.startsWith("0x", ignoreCase = true) && last.drop(2).all { it.digitToIntOrNull(16) != null })
        }

        /** WHATWG URL numeric-host canonicalization only; this is not match-pattern parsing. */
        private fun canonicalIpv4(host: String): String? {
            val parts = host.split('.')
            if (parts.size !in 1..4) return null
            val numbers = parts.map { part ->
                val (digits, radix) = when {
                    part.startsWith("0x", ignoreCase = true) -> part.drop(2) to 16
                    part.length > 1 && part.startsWith('0') -> part.drop(1) to 8
                    else -> part to 10
                }
                if (digits.isEmpty()) 0L else digits.toLongOrNull(radix) ?: return null
            }
            if (numbers.any { it < 0 } || numbers.dropLast(1).any { it > 255 }) return null
            if (numbers.last() >= (1L shl (8 * (5 - parts.size)))) return null
            var address = numbers.last()
            numbers.dropLast(1).forEachIndexed { index, number -> address += number shl (8 * (3 - index)) }
            return (3 downTo 0).joinToString(".") { ((address shr (it * 8)) and 255).toString() }
        }

        private const val INVALID_POLICY = "Invalid compiled plugin request policy"
    }
}
