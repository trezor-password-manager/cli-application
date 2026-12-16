package tpm2.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PublicSuffixesTest {
    private val list = PublicSuffixes.shipped

    @Test
    fun theRegistrableDomain() {
        assertEquals("facebook.com", list.registrable("accountscenter.facebook.com"))
        assertEquals("facebook.com", list.registrable("facebook.com"))
        assertEquals("example.co.uk", list.registrable("login.example.co.uk"))
        assertEquals("pavel.github.io", list.registrable("pavel.github.io"))
        assertEquals("www.ck", list.registrable("www.ck"), "an exception rule")
        assertNull(list.registrable("co.uk"), "a public suffix")
        assertNull(list.registrable("github.io"))
        assertNull(list.registrable("192.168.1.1"))
        assertNull(list.registrable("localhost"))
    }

    @Test
    fun loginsMatchTheirSiteNotAcrossAPublicSuffix() {
        val page = "https://www.facebook.com/"
        assertTrue(BrowserMatch.matches("https://accountscenter.facebook.com/password_and_security/password/change", page))
        assertFalse(BrowserMatch.exact("https://accountscenter.facebook.com/password_and_security/password/change", page))
        assertTrue(BrowserMatch.matches("facebook.com", "https://accounts.facebook.com/"), "a site above")
        assertTrue(BrowserMatch.exact("facebook.com", page), "www. aside")
        assertFalse(BrowserMatch.matches("https://pavel.github.io", "https://evil.github.io/"))
        assertFalse(BrowserMatch.matches("github.io", "https://evil.github.io/"))
        assertFalse(BrowserMatch.matches("co.uk", "https://example.co.uk/"))
        assertFalse(BrowserMatch.matches("https://facebook.com", "https://facebook.com.evil.net/"))
        assertTrue(BrowserMatch.matches("http://192.168.1.1", "http://192.168.1.1/admin"))
        assertFalse(BrowserMatch.matches("http://192.168.1.1", "http://10.192.168.1.1/"))
    }
}
