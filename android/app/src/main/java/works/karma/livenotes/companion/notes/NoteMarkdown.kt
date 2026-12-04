package works.karma.livenotes.companion.notes

/**
 * Turns a note file into what the reader shows: no YAML front matter (title and date are shown
 * above the text instead), no HTML comments like `<!-- ln:transcript -->`, no H1 repeating the
 * title, transcript lines as separate paragraphs, and relative image paths (`assets/…`) replaced
 * by server URLs. Code blocks are left alone.
 */
object NoteMarkdown {
    private val IMAGE = Regex("""!\[([^\]]*)]\(\s*(<[^>]*>|[^)\s]+)(\s+(?:"[^"]*"|'[^']*'))?\s*\)""")
    private val COMMENT = Regex("""<!--[\s\S]*?-->""")
    private val TRANSCRIPT_LINE = Regex("""^\[\d{1,2}:\d{2}(:\d{2})?]\s""")
    private val FENCE = Regex("""^\s{0,3}(```|~~~)""")
    private val BLANK_RUN = Regex("\n{3,}")
    private val ABSOLUTE = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:""")

    fun stripFrontMatter(content: String): String {
        val text = content.removePrefix("\uFEFF")
        val lines = text.lines()
        if (lines.isEmpty() || lines[0].trimEnd() != "---") return text
        for (i in 1 until lines.size) {
            val l = lines[i].trimEnd()
            if (l == "---" || l == "...") return lines.drop(i + 1).joinToString("\n").trimStart('\n')
        }
        return text // unterminated: not front matter
    }

    /** Folder of a note path, "" for the root. */
    fun folderOf(notePath: String): String = notePath.substringBeforeLast('/', "")

    /**
     * Resolves [target] relative to [folder] inside the notes folder. Returns null for absolute
     * URLs, absolute paths and paths that leave the notes folder.
     */
    fun resolve(folder: String, target: String): String? {
        val t = target.trim().removePrefix("<").removeSuffix(">").substringBefore('#').substringBefore('?')
        if (t.isEmpty() || t.startsWith("/") || ABSOLUTE.containsMatchIn(t)) return null
        val decoded = percentDecode(t)
        val parts = ArrayDeque<String>()
        (folder.split('/') + decoded.split('/')).forEach { seg ->
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isEmpty()) return null else parts.removeLast()
                else -> parts.addLast(seg)
            }
        }
        return parts.joinToString("/").ifEmpty { null }
    }

    fun prepare(content: String, notePath: String, title: String, fileUrl: (String) -> String): String {
        val body = stripFrontMatter(content)
        val folder = folderOf(notePath)
        val out = StringBuilder()
        val plain = StringBuilder()
        var inFence = false
        var fenceMarker = ""
        fun flushPlain() {
            if (plain.isNotEmpty()) {
                out.append(transformPlain(plain.toString(), folder, fileUrl))
                plain.clear()
            }
        }
        for (line in body.split('\n')) {
            val fence = FENCE.find(line)
            if (!inFence && fence != null) {
                flushPlain()
                inFence = true
                fenceMarker = fence.groupValues[1]
                out.append(line).append('\n')
            } else if (inFence) {
                out.append(line).append('\n')
                if (line.trim().startsWith(fenceMarker)) inFence = false
            } else {
                plain.append(line).append('\n')
            }
        }
        flushPlain()
        return dropTitleHeading(out.toString(), title).trim('\n') + "\n"
    }

    private fun transformPlain(text: String, folder: String, fileUrl: (String) -> String): String {
        val noComments = COMMENT.replace(text, "")
        val images = IMAGE.replace(noComments) { m ->
            val alt = m.groupValues[1]
            val resolved = resolve(folder, m.groupValues[2])
            if (resolved == null) m.value else "![$alt](${fileUrl(resolved)})"
        }
        // "[00:00:03] Ich (de): …" lines would otherwise merge into one paragraph.
        val sb = StringBuilder()
        for (line in images.split('\n')) {
            sb.append(line).append('\n')
            if (TRANSCRIPT_LINE.containsMatchIn(line)) sb.append('\n')
        }
        // Collapse the blank lines left behind by removed comments.
        return sb.toString().replace(BLANK_RUN, "\n\n")
    }

    private fun dropTitleHeading(md: String, title: String): String {
        val lines = md.split('\n')
        val first = lines.indexOfFirst { it.isNotBlank() }
        if (first < 0) return md
        val l = lines[first].trim()
        if (l.startsWith("# ") && l.removePrefix("# ").trim().equals(title.trim(), ignoreCase = true)) {
            return lines.drop(first + 1).joinToString("\n")
        }
        return md
    }

    private fun percentDecode(s: String): String = try {
        java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        s
    }
}
