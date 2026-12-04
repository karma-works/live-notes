package works.karma.livenotes.companion.pairing

import works.karma.livenotes.companion.api.ApiClient
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

data class Pairing(val baseUrl: String, val token: String)

/** Parses `livenotes://pair?url=<URL-encoded https base>&token=<token>` (docs/companion-api.md). */
object PairLink {
    fun parse(link: String): Pairing? {
        val uri = try {
            URI(link.trim())
        } catch (_: URISyntaxException) {
            return null
        }
        if (!uri.scheme.equals("livenotes", ignoreCase = true)) return null
        if (!uri.authority.equals("pair", ignoreCase = true)) return null
        val params = query(uri.rawQuery ?: return null)
        val url = params["url"]?.let(ApiClient::normalizeBaseUrl) ?: return null
        if (!url.startsWith("https://") && !url.startsWith("http://")) return null
        val token = params["token"]?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isWhitespace) } ?: return null
        return Pairing(url, token)
    }

    private fun query(raw: String): Map<String, String> = raw.split('&')
        .filter { it.isNotEmpty() }
        .associate { part ->
            val key = part.substringBefore('=')
            val value = part.substringAfter('=', "")
            decode(key) to decode(value)
        }

    private fun decode(s: String): String = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
}
