package works.karma.livenotes.companion.share

/** What a `text/plain` share becomes on the wire (`POST /v1/share`). */
data class SharedText(val url: String?, val text: String?, val title: String?)

object SharedTextParser {
    private val URL = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
    private const val TRAILING = ".,;:!?'\"»“”’)]}>"

    /** The first http(s) URL in [text], without trailing punctuation from the sentence around it. */
    fun firstUrl(text: String): String? {
        val match = URL.find(text) ?: return null
        var url = match.value
        while (url.isNotEmpty() && url.last() in TRAILING) {
            val last = url.last()
            // Keep a closing bracket that belongs to the URL, e.g. Wikipedia's "Foo_(bar)".
            if (last == ')' && url.count { it == '(' } >= url.count { it == ')' }) break
            if (last == ']' && url.count { it == '[' } >= url.count { it == ']' }) break
            url = url.dropLast(1)
        }
        return url.takeIf { it.length > "https://".length - 1 && it.substringAfter("://").isNotEmpty() }
    }

    /**
     * EXTRA_TEXT and EXTRA_SUBJECT of a share. Apps like X send "Some words https://x.com/…",
     * YouTube sends just the link with the title as subject. The text is only sent when it says
     * more than the link itself.
     */
    fun parse(text: String?, subject: String?): SharedText? {
        val t = text?.trim().orEmpty()
        val title = subject?.trim()?.takeIf { it.isNotEmpty() }
        if (t.isEmpty() && title == null) return null
        val url = firstUrl(t)
        val rest = if (url != null) t.replace(url, "").trim() else t
        return SharedText(url = url, text = if (rest.isEmpty()) null else t, title = title?.takeIf { it != url })
    }
}
