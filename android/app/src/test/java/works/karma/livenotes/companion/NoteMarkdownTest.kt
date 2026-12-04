package works.karma.livenotes.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import works.karma.livenotes.companion.notes.NoteMarkdown

class NoteMarkdownTest {
    private val fileUrl = { p: String -> "https://h/v1/file?path=" + java.net.URLEncoder.encode(p, "UTF-8") }

    @Test
    fun stripsFrontMatter() {
        val md = "---\ntitle: A\nlanguages:\n- zh\n---\n\n## Body\n"
        assertEquals("## Body\n", NoteMarkdown.stripFrontMatter(md))
    }

    @Test
    fun keepsTextWithoutOrWithUnterminatedFrontMatter() {
        assertEquals("# A\n---\nb", NoteMarkdown.stripFrontMatter("# A\n---\nb"))
        assertEquals("---\ntitle: A\n", NoteMarkdown.stripFrontMatter("---\ntitle: A\n"))
    }

    @Test
    fun resolvesRelativeToTheNoteFolder() {
        assertEquals("2026/12/assets/a.png", NoteMarkdown.resolve("2026/12", "assets/a.png"))
        assertEquals("2026/assets/a.png", NoteMarkdown.resolve("2026/12", "../assets/a.png"))
        assertEquals("2026/12/assets/a b.png", NoteMarkdown.resolve("2026/12", "<assets/a b.png>"))
        assertEquals("2026/12/assets/a b.png", NoteMarkdown.resolve("2026/12", "assets/a%20b.png"))
        assertEquals("assets/x.png", NoteMarkdown.resolve("", "./assets/x.png"))
    }

    @Test
    fun refusesPathsOutsideTheNotesFolderAndAbsoluteUrls() {
        assertNull(NoteMarkdown.resolve("2026", "../../etc/passwd"))
        assertNull(NoteMarkdown.resolve("2026", "/etc/passwd"))
        assertNull(NoteMarkdown.resolve("2026", "https://example.com/a.png"))
        assertNull(NoteMarkdown.resolve("2026", "data:image/png;base64,AAAA"))
    }

    @Test
    fun prepareRewritesImagesRemovesCommentsAndTitle() {
        val content = """
            ---
            title: Teamrunde
            created: 2026-12-04T10:12:00+01:00
            ---

            # Teamrunde

            <!-- ln:summary -->
            ## Zusammenfassung
            - Punkt

            ![Shot 1](assets/0123456789ab.png)
            ![](<assets/a b.png> "T")
            ![web](https://example.com/x.png)
            <!-- multi
            line -->
            ```
            ![b](assets/b.png)
            <!-- in code -->
            ```

            <!-- ln:transcript -->
            ## Transkript
            [00:00:01] Ich (de): Hallo
            [00:00:04] Andere (zh): 你好
        """.trimIndent()
        val out = NoteMarkdown.prepare(content, "2026/12/2026-12-04 1012 Teamrunde.md", "Teamrunde", fileUrl)
        assertFalse(out, out.contains("title:"))
        assertFalse(out, out.contains("# Teamrunde"))
        assertFalse(out, out.contains("ln:summary"))
        assertFalse(out, out.contains("ln:transcript"))
        assertFalse(out, out.contains("multi"))
        assertTrue(out, out.contains("![Shot 1](https://h/v1/file?path=2026%2F12%2Fassets%2F0123456789ab.png)"))
        assertTrue(out, out.contains("![](https://h/v1/file?path=2026%2F12%2Fassets%2Fa+b.png)"))
        assertTrue(out, out.contains("![web](https://example.com/x.png)"))
        // Code blocks stay as they are.
        assertTrue(out, out.contains("![b](assets/b.png)\n<!-- in code -->"))
        // Transcript lines become separate paragraphs.
        assertTrue(out, out.contains("[00:00:01] Ich (de): Hallo\n\n[00:00:04]"))
        assertTrue(out, out.startsWith("## Zusammenfassung"))
    }

    @Test
    fun keepsAnH1ThatIsNotTheTitle() {
        val out = NoteMarkdown.prepare("# Other\ntext", "a.md", "Title", fileUrl)
        assertTrue(out.startsWith("# Other"))
    }
}
