package com.lagradost.cloudstream3.extractors.helper

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PublicUrlGuardTest {

    // Audit-30 C#1: credentials belong to an origin
    // (host + effective port), not just a host.
    @Test
    fun headersForTargetSeesPort() {
        val headers = mapOf(
            "Authorization" to "Bearer x",
            "Referer" to "https://example.com/",
        )
        // Same origin, explicit default port: kept.
        assertEquals(
            headers,
            headersForTarget(
                headers,
                "https://example.com/a",
                "https://example.com:443/b",
            )
        )
        // Same host, other port: a different service.
        val stripped = headersForTarget(
            headers,
            "https://example.com/a",
            "https://example.com:8443/b",
        )
        assertFalse("Authorization" in stripped)
        assertEquals("https://example.com/", stripped["Referer"])
        // IPv6 literal with a non-default port likewise.
        val strippedV6 = headersForTarget(
            headers,
            "https://[2001:db8::1]/a",
            "https://[2001:db8::1]:8443/b",
        )
        assertFalse("Authorization" in strippedV6)
    }
}
