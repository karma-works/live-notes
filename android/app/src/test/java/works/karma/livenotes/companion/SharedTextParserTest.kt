package works.karma.livenotes.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import works.karma.livenotes.companion.share.SharedText
import works.karma.livenotes.companion.share.SharedTextParser

class SharedTextParserTest {
    @Test
    fun linkOnlyFromBrowser() {
        assertEquals(
            SharedText("https://example.com/a?b=1", null, "Example"),
            SharedTextParser.parse("https://example.com/a?b=1", "Example"),
        )
    }

    @Test
    fun xShareWithTextAroundTheLink() {
        val text = "Great thread by @someone: https://x.com/someone/status/1234567890?s=20 (worth it)."
        val s = SharedTextParser.parse(text, null)!!
        assertEquals("https://x.com/someone/status/1234567890?s=20", s.url)
        assertEquals(text, s.text)
        assertNull(s.title)
    }

    @Test
    fun youtubeAppSendsTitleAsSubject() {
        val s = SharedTextParser.parse("https://youtu.be/dQw4w9WgXcQ?si=abc", "Never Gonna Give You Up")!!
        assertEquals("https://youtu.be/dQw4w9WgXcQ?si=abc", s.url)
        assertEquals("Never Gonna Give You Up", s.title)
        assertNull(s.text)
    }

    @Test
    fun trailingPunctuationIsNotPartOfTheUrl() {
        assertEquals("https://example.com/x", SharedTextParser.firstUrl("see https://example.com/x."))
        assertEquals("https://example.com/x", SharedTextParser.firstUrl("(https://example.com/x)"))
        assertEquals("https://example.com/x", SharedTextParser.firstUrl("„https://example.com/x“"))
        assertEquals("https://example.com/x", SharedTextParser.firstUrl("https://example.com/x, and more"))
    }

    @Test
    fun balancedParenthesesStay() {
        assertEquals(
            "https://en.wikipedia.org/wiki/Foo_(bar)",
            SharedTextParser.firstUrl("read https://en.wikipedia.org/wiki/Foo_(bar)."),
        )
    }

    @Test
    fun firstOfSeveralUrlsAndHttpToo() {
        assertEquals("http://a.example/1", SharedTextParser.firstUrl("http://a.example/1 https://b.example/2"))
    }

    @Test
    fun plainTextWithoutUrl() {
        assertEquals(SharedText(null, "Just a thought", null), SharedTextParser.parse("  Just a thought ", null))
    }

    @Test
    fun nothingToShare() {
        assertNull(SharedTextParser.parse(null, null))
        assertNull(SharedTextParser.parse("  ", " "))
        assertNull(SharedTextParser.firstUrl("no link here, only https:// and www"))
    }
}
