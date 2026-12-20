package com.lagradost.cloudstream3.utils

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShortLinkTest {

    // Audit-25 #36: the shortener pattern names a host, so it
    // must anchor to the whole host.
    @Test
    fun isShortLinkAnchorsToHost() {
        assertTrue(ShortLink.isShortLink("https://adf.ly/abc"))
        assertTrue(ShortLink.isShortLink("https://www.adf.ly/abc"))
        assertTrue(ShortLink.isShortLink("adf.ly/abc"))
        assertFalse(ShortLink.isShortLink("https://adf.ly.evil.example/abc"))
        assertFalse(ShortLink.isShortLink("https://eviladf.ly/abc"))
        assertFalse(ShortLink.isShortLink("https://example.com/adf.ly"))
        assertFalse(ShortLink.isShortLink("https://bucklerXlink/abc"))
        assertFalse(ShortLink.isShortLink("not a url ::"))
        assertFalse(ShortLink.isShortLink(""))
    }

    // Audit-26 #10: hop results are vetted.
    @Test
    fun unshortenVetsHopResults() = runTest {
        val js = "https://linksafe.cc/?url=amF2YXNjcmlwdDphbGVydCgxKQ=="
        assertEquals(js, ShortLink.unshorten(js))
        val lan = "https://linksafe.cc/?url=aHR0cDovLzE5Mi4xNjguMS4xL2FkbWlu"
        assertEquals(lan, ShortLink.unshorten(lan))
        assertEquals(
            "https://example.com/ok",
            ShortLink.unshorten("https://linksafe.cc/?url=aHR0cHM6Ly9leGFtcGxlLmNvbS9vaw==")
        )
    }

    @Test
    fun unshortenToleratesMalformedInput() = runTest {
        assertEquals("not a url ::", ShortLink.unshorten("not a url ::"))
        assertEquals(
            "https://example.com/x",
            ShortLink.unshorten("https://example.com/x")
        )
        assertEquals(
            "https://linksafe.cc/?url=!!!",
            ShortLink.unshortenLinksafe("https://linksafe.cc/?url=!!!")
        )
    }
}
