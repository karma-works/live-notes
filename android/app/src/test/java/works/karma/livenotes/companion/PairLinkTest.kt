package works.karma.livenotes.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import works.karma.livenotes.companion.api.ApiClient
import works.karma.livenotes.companion.pairing.PairLink
import works.karma.livenotes.companion.pairing.Pairing

class PairLinkTest {
    @Test
    fun parsesEncodedUrlAndToken() {
        val p = PairLink.parse("livenotes://pair?url=https%3A%2F%2Fminix.tail1234.ts.net%2F&token=ab12cd34")
        assertEquals(Pairing("https://minix.tail1234.ts.net", "ab12cd34"), p)
    }

    @Test
    fun parameterOrderAndCaseOfSchemeDoNotMatter() {
        val p = PairLink.parse("LiveNotes://pair?token=t0k&url=https%3A%2F%2Fhost.ts.net")
        assertEquals(Pairing("https://host.ts.net", "t0k"), p)
    }

    @Test
    fun keepsPathAndPortOfBaseUrl() {
        val p = PairLink.parse("livenotes://pair?url=http%3A%2F%2F10.0.2.2%3A8765%2Fln&token=x")
        assertEquals("http://10.0.2.2:8765/ln", p?.baseUrl)
    }

    @Test
    fun plusInTokenIsNotASpace() {
        assertEquals("a+b", PairLink.parse("livenotes://pair?url=https%3A%2F%2Fh.ts.net&token=a+b")?.token)
    }

    @Test
    fun rejectsBrokenLinks() {
        assertNull(PairLink.parse("livenotes://pair?url=https%3A%2F%2Fh.ts.net"))
        assertNull(PairLink.parse("livenotes://pair?token=abc"))
        assertNull(PairLink.parse("livenotes://pair?url=&token=abc"))
        assertNull(PairLink.parse("livenotes://other?url=https%3A%2F%2Fh.ts.net&token=abc"))
        assertNull(PairLink.parse("https://pair?url=https%3A%2F%2Fh.ts.net&token=abc"))
        assertNull(PairLink.parse("livenotes://pair?url=ftp%3A%2F%2Fh&token=abc"))
        assertNull(PairLink.parse("livenotes://pair?url=https%3A%2F%2Fh.ts.net&token=a%20b"))
        assertNull(PairLink.parse("not a link"))
    }

    @Test
    fun normalizesTypedAddresses() {
        assertEquals("https://minix.tail.ts.net", ApiClient.normalizeBaseUrl(" minix.tail.ts.net/ "))
        assertEquals("http://10.0.2.2:8765", ApiClient.normalizeBaseUrl("http://10.0.2.2:8765"))
        assertNull(ApiClient.normalizeBaseUrl(""))
        assertNull(ApiClient.normalizeBaseUrl("https://"))
    }
}
