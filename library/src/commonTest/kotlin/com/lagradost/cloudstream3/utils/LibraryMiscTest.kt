package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.SimklSyncServices
import com.lagradost.cloudstream3.fetchUrls
import com.lagradost.cloudstream3.getDurationFromString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull

class LibraryMiscTest {

    // Audit-25 #40
    @Test
    fun quality720p60() {
        assertEquals(720, getQualityFromName("720p60"))
        assertEquals(720, getQualityFromName("720p"))
        assertEquals(1080, getQualityFromPLabel("movie.1080p60fps.mkv"))
        assertEquals(2160, getQualityFromName("4K"))
    }

    @Test
    fun durationForms() {
        assertEquals(135, getDurationFromString("2 Hours 15 Mins"))
        assertEquals(90, getDurationFromString("1h30m"))
        assertEquals(90, getDurationFromString("1:30"))
        assertEquals(90, getDurationFromString("01:30:00"))
        assertEquals(25, getDurationFromString("24:30"))
        assertNull(getDurationFromString("99999999999999999999 hours"))
        assertNull(getDurationFromString(null))
    }

    @Test
    fun fetchUrlsLongTld() {
        assertEquals(
            listOf("https://example.technology/path"),
            fetchUrls("see https://example.technology/path.")
        )
        assertEquals(
            listOf("https://example.international/x"),
            fetchUrls("(https://example.international/x)")
        )
    }

    @Test
    fun addIdNullIsNoOp() {
        assertNull(
            LoadResponse.addIdToString(null, SimklSyncServices.Imdb, null)
        )
        assertEquals(
            "keep",
            LoadResponse.addIdToString("keep", SimklSyncServices.Imdb, " ")
        )
    }

    @Test
    fun unpackerDetectNull() {
        assertFalse(JsUnpacker(null).detect())
    }

    // Audit-26 #51
    @Test
    fun unpackerRoundTrip() {
        val packed = "eval(function(p,a,c,k,e,d){}('0 1 0',36,2,'hello|world'.split('|')))"
        assertTrue(JsUnpacker(packed).detect())
        assertEquals("hello world hello", JsUnpacker(packed).unpack())
    }

    @Test
    fun atomicListSnapshotAndEquality() {
        val list = AtomicMutableList(mutableListOf(1, 2, 3))
        val iterator = list.iterator()
        list.add(4)
        // Snapshot: the in-flight iterator neither throws nor
        // sees the concurrent addition.
        assertEquals(listOf(1, 2, 3), iterator.asSequence().toList())
        assertEquals(AtomicList(listOf(1, 2, 3, 4)), list)
        assertEquals(listOf(1, 2, 3, 4).hashCode(), list.hashCode())
        assertEquals("[1, 2, 3, 4]", list.toString())
    }

    @Test
    fun levenshteinBoundedInput() {
        val long = "a".repeat(100_000)
        assertEquals(100, Levenshtein.ratio(long, long))
        assertEquals(100, Levenshtein.partialRatio(long, long))
    }
}
