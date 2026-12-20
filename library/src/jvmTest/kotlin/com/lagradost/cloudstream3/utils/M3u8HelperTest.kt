package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.Prerelease
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class M3u8HelperTest {
    private lateinit var server: HttpServer
    private lateinit var host: String
    private val requestedPaths: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val segment = ByteArray(256) { (it or 0x80).toByte() }
    private var flakyHits = 0

    @BeforeTest
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        host = "127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            requestedPaths += path
            if (path == "/a/b/big.mp4") {
                // Range-ignoring server, segment past 64 MB.
                val offset = 67_108_864L
                exchange.sendResponseHeaders(200, offset + segment.size)
                exchange.responseBody.use { out ->
                    val zeros = ByteArray(65_536)
                    var left = offset
                    while (left > 0) {
                        val n = minOf(left, zeros.size.toLong()).toInt()
                        out.write(zeros, 0, n); left -= n
                    }
                    out.write(segment)
                }
                return@createContext
            }
            if (path == "/a/b/flaky.ts" && ++flakyHits == 1) {
                exchange.responseHeaders.add("Retry-After", "0")
                val err = "busy".encodeToByteArray()
                exchange.sendResponseHeaders(503, err.size.toLong())
                exchange.responseBody.use { it.write(err) }
                return@createContext
            }
            val body = when (path) {
                "/a/b/flaky.m3u8" -> (
                    "#EXTM3U\n#EXTINF:10.0,\nflaky.ts\n#EXT-X-ENDLIST\n"
                    ).encodeToByteArray()
                "/a/b/flaky.ts" -> segment
                "/a/b/vod.m3u8" -> (
                    "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n" +
                        "#EXTINF:10.0,\nseg0.ts\n"
                    ).encodeToByteArray()
                "/a/b/live.m3u8" -> (
                    "#EXTM3U\n#EXTINF:10.0,\nseg0.ts\n"
                    ).encodeToByteArray()
                "/a/b/big.m3u8" -> (
                    "#EXTM3U\n#EXTINF:10.0,\n" +
                        "#EXT-X-BYTERANGE:256@67108864\nbig.mp4\n" +
                        "#EXT-X-ENDLIST\n"
                    ).encodeToByteArray()
                "/a/b/index.m3u8" -> playlist(key = null).encodeToByteArray()
                "/a/b/encrypted.m3u8" -> playlist(key = "/keys/k.bin").encodeToByteArray()
                "/a/b/aes.m3u8" -> aesPlaylist(keyLine = "#EXT-X-KEY:METHOD=AES-128,URI=\"/keys/k.bin\"").encodeToByteArray()
                "/a/b/aes-reordered.m3u8" -> aesPlaylist(keyLine = "#EXT-X-KEY:URI=\"/keys/k.bin\",METHOD=AES-128").encodeToByteArray()
                "/a/b/rotation.m3u8" -> rotationPlaylist().encodeToByteArray()
                "/a/b/sample-aes.m3u8" -> aesPlaylist(keyLine = "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"/keys/k.bin\"").encodeToByteArray()
                "/a/b/ranged.m3u8" -> rangedPlaylist().encodeToByteArray()
                "/a/b/movie.mp4" -> rangedMovie
                "/a/b/init.mp4" -> rangedInit
                "/aes/seg0.ts" -> aesCipherSegment
                "/aes/seg1.ts" -> segment
                "/a/b/seg0.ts", "/root/seg1.ts", "/proto/seg2.ts" -> segment
                "/keys/k.bin" -> ByteArray(16)
                else -> null
            }
            val bytes = body ?: "404 not found".encodeToByteArray()
            exchange.sendResponseHeaders(if (body == null) 404 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.stop(0)
    }

    private fun playlist(key: String?): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:10")
        if (key != null) appendLine("#EXT-X-KEY:METHOD=AES-128,URI=\"$key\"")
        appendLine("#EXTINF:10.0,")
        appendLine("seg0.ts")
        appendLine("#EXTINF:10.0,")
        appendLine("/root/seg1.ts")
        appendLine("#EXTINF:10.0,")
        appendLine("//$host/proto/seg2.ts")
        appendLine("#EXT-X-ENDLIST")
    }

    // Audit-26 #16
    @Test
    fun segment503IsRetried() = runBlocking {
        val data = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/flaky.m3u8"),
            requireAudio = false,
        )
        assertContentEquals(
            segment,
            data.resolveLinkSafe(0, tries = 3, failDelay = 1)
        )
        assertEquals(2, flakyHits)
    }

    // Audit-26 #18
    @Test
    fun byteRangePast64MbFromRangeIgnoringServer() = runBlocking {
        val data = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/big.m3u8"),
            requireAudio = false,
        )
        assertContentEquals(segment, data.resolveLink(0))
    }

    // Audit-26 #49
    @Test
    fun playlistHttpErrorIsReported() = runBlocking {
        assertFailsWith<IllegalStateException> {
            M3u8Helper2.hslLazy(
                M3u8Helper.M3u8Stream("http://$host/a/b/missing.m3u8"),
                requireAudio = false,
            )
        }
        Unit
    }

    // Audit-26 #84
    @OptIn(Prerelease::class)
    @Test
    fun vodWithoutEndlistIsNotLive() = runBlocking {
        val vod = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/vod.m3u8"),
            requireAudio = false,
        )
        assertTrue(!vod.isLive)
        val live = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/live.m3u8"),
            requireAudio = false,
        )
        assertTrue(live.isLive)
    }

    @Test
    fun hslLazyResolvesSegmentUrlsAgainstPlaylistUrl() = runBlocking {
        val data = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/index.m3u8?token=abc"),
            requireAudio = false,
        )

        assertEquals(
            listOf(
                "http://$host/a/b/seg0.ts",
                "http://$host/root/seg1.ts",
                "http://$host/proto/seg2.ts",
            ),
            data.allTsLinks.map { it.url },
        )
        for (index in 0 until data.size) {
            assertContentEquals(segment, data.resolveLink(index))
        }
    }

    // Audit-5 #27: fixtures for the Audit-4 #11 key-range branch
    // and the Audit-5 #18 attribute-order parsing. aesCipherSegment
    // is aesPlainSegment encrypted with AES-128-CBC, key = 16 zero
    // bytes (what /keys/k.bin serves), IV = 16 zero bytes — the
    // default IV of segment index 0 at media sequence 0.
    private val aesPlainSegment = ByteArray(240) { ((it * 7 + 3) % 256).toByte() }

    private val aesCipherSegment = byteArrayOf(
        9, 4, 126, -18, -24, -88, 84, 88, 38, -15, 75, -26, 52, 7, -72, -2,
        42, -43, 80, -109, -95, 114, -16, 97, 80, -3, 122, -35, -63, 88, 11, 35,
        -62, 6, -60, 65, -86, 91, 123, -98, -73, 81, 71, 57, -2, -1, -81, -23,
        24, -120, 91, 115, -127, -109, -122, -112, -68, 37, -42, 104, 77, -18, 58, 96,
        122, 23, 40, -82, -94, -97, -65, -24, 38, 115, -115, 23, -16, 126, 32, 97,
        53, 84, -4, 71, -49, -33, 12, -117, 112, -18, -44, -66, -74, 25, -25, -2,
        21, 46, 87, -86, 75, -103, -94, -122, 106, -73, 31, 70, -70, 2, -22, -94,
        61, -49, 55, 48, 28, 114, 41, -120, -69, -27, 19, -127, -73, -58, -50, 68,
        -40, -66, -56, -108, 69, -48, 65, 31, 56, 73, -117, -43, -74, 30, 45, 104,
        104, 86, -126, -52, -89, 125, 70, 3, 121, 75, 73, 48, 29, -61, -16, 55,
        74, -22, 13, 85, 62, -45, 18, -48, -67, -66, -34, -62, 2, -56, 9, 13,
        81, -37, -101, -65, 2, 91, -46, 78, 7, 97, 113, 121, 70, -34, 69, -30,
        109, 2, 85, 114, -101, -4, 25, 47, 108, 10, -99, -32, -34, -1, -95, 7,
        -42, 101, 109, 69, -69, 79, -6, 42, -26, -101, 87, -46, 30, -116, 2, -125,
        -17, -37, -51, -70, -102, 44, 12, 89, -53, 126, -110, -8, -68, 39, -12, 121,
        19, -59, -36, 13, 31, 126, -107, 108, 0, 123, 21, 125, 118, -5, 68, -57,
    )

    private fun aesPlaylist(keyLine: String): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:10")
        appendLine(keyLine)
        appendLine("#EXTINF:10.0,")
        appendLine("/aes/seg0.ts")
        appendLine("#EXT-X-ENDLIST")
    }

    private fun rotationPlaylist(): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:10")
        appendLine("#EXT-X-KEY:METHOD=AES-128,URI=\"/keys/k.bin\"")
        appendLine("#EXTINF:10.0,")
        appendLine("/aes/seg0.ts")
        appendLine("#EXT-X-KEY:METHOD=NONE")
        appendLine("#EXTINF:10.0,")
        appendLine("/aes/seg1.ts")
        appendLine("#EXT-X-ENDLIST")
    }

    @Test
    fun hslLazyResolvesKeyUrlAgainstPlaylistUrl() = runBlocking {
        M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/encrypted.m3u8"),
            requireAudio = false,
        )

        assertTrue("/keys/k.bin" in requestedPaths, "requested: $requestedPaths")
    }

    @Test
    fun hslLazyDecryptsAes128Segments() = runBlocking {
        val data = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/aes.m3u8"),
            requireAudio = false,
        )
        assertContentEquals(aesPlainSegment, data.resolveLink(0))
    }

    @Test
    fun hslLazyKeyAttributeOrderDoesNotMatter() = runBlocking {
        // Audit-5 #18: URI before METHOD is legal RFC 8216
        // attribute order; the old single-order regex skipped
        // such tags and the segment stayed encrypted garbage.
        val data = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/aes-reordered.m3u8"),
            requireAudio = false,
        )
        assertContentEquals(aesPlainSegment, data.resolveLink(0))
    }

    @Test
    fun hslLazyMethodNoneRangeStaysPlaintext() = runBlocking {
        // Audit-4 #11: after a rotation to METHOD=NONE, segments
        // are plain — they must not be run through the previous
        // key, and the encrypted segment before them still
        // decrypts.
        val data = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/rotation.m3u8"),
            requireAudio = false,
        )
        assertContentEquals(aesPlainSegment, data.resolveLink(0))
        assertContentEquals(segment, data.resolveLink(1))
    }

    // Audit-23 #37: single-file VOD via #EXT-X-BYTERANGE plus
    // an #EXT-X-MAP init section. The test server ignores the
    // Range header (answers 200 with the whole file), so this
    // also covers the local-slicing fallback. The second
    // segment omits the offset and must continue at 300.
    private val rangedMovie = ByteArray(1000) { (it % 251).toByte() }
    private val rangedInit = ByteArray(64) { (it or 0x80).toByte() }

    private fun rangedPlaylist(): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:10")
        appendLine("#EXT-X-MAP:URI=\"init.mp4\"")
        appendLine("#EXTINF:10.0,")
        appendLine("#EXT-X-BYTERANGE:200@100")
        appendLine("movie.mp4")
        appendLine("#EXTINF:10.0,")
        appendLine("#EXT-X-BYTERANGE:200")
        appendLine("movie.mp4")
        appendLine("#EXT-X-ENDLIST")
    }

    @Test
    fun hslLazyHonoursByteRangeAndMapInit() = runBlocking {
        val data = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/ranged.m3u8"),
            requireAudio = false,
        )
        assertEquals(2, data.size)
        assertContentEquals(
            rangedInit + rangedMovie.copyOfRange(100, 300),
            data.resolveLink(0)
        )
        assertContentEquals(
            rangedMovie.copyOfRange(300, 500),
            data.resolveLink(1)
        )
    }

    // Audit-25 #31: muxed audio group retained, missing group
    // is not playable standalone, separate audio group is not
    // muxed into the variant.
    @Test
    fun mustContainAudioDistinguishesMuxedSeparateAndMissing() {
        fun master(media: String, audioAttr: String) = """
            #EXTM3U
            $media
            #EXT-X-STREAM-INF:BANDWIDTH=1000,AUDIO="$audioAttr"
            v.m3u8
            """.trimIndent()
        val base = "https://example.com/master.m3u8"

        val muxed = HlsPlaylistParser.parse(
            base,
            master(
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"a\"",
                "aud"
            )
        )!!
        assertEquals(1, muxed.audios.size)
        assertEquals(null, muxed.audios[0].url)
        assertTrue(muxed.variants[0].isPlayableStandalone(muxed))

        val separate = HlsPlaylistParser.parse(
            base,
            master(
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"a\",URI=\"a.m3u8\"",
                "aud"
            )
        )!!
        assertTrue(!separate.variants[0].isPlayableStandalone(separate))

        val missing = HlsPlaylistParser.parse(base, master("", "aud"))!!
        assertTrue(missing.audios.isEmpty())
        assertTrue(!missing.variants[0].isPlayableStandalone(missing))
    }

    // Audit-25 #32
    @OptIn(Prerelease::class)
    @Test
    fun blankLineAfterStreamInfAndDefineImportInMaster() {
        val parsed = HlsPlaylistParser.parse(
            "https://example.com/dir/master.m3u8",
            """
            #EXTM3U
            #EXT-X-DEFINE:IMPORT="token"
            #EXT-X-STREAM-INF:BANDWIDTH=1000

            v.m3u8?sig={${'$'}token}
            """.trimIndent(),
            mapOf("token" to "abc123")
        )!!
        assertEquals(1, parsed.variants.size)
        assertEquals(
            "https://example.com/dir/v.m3u8?sig=abc123",
            parsed.variants[0].url.toString()
        )
        assertEquals("abc123", parsed.variableDefinitions["token"])
    }

    // Audit-26 #11: DEFINE doubling chain is capped.
    @Test
    fun defineBillionLaughsCapped() {
        val sb = StringBuilder("#EXTM3U\n")
        sb.appendLine("#EXT-X-DEFINE:NAME=\"a0\",VALUE=\"xxxxxxxxxx\"")
        for (i in 1..24) {
            sb.appendLine(
                "#EXT-X-DEFINE:NAME=\"a$i\",VALUE=\"{\$a${i - 1}}{\$a${i - 1}}\""
            )
        }
        sb.appendLine("#EXT-X-STREAM-INF:BANDWIDTH=1000")
        sb.appendLine("v.m3u8?t={\$a24}")
        val parsed = HlsPlaylistParser.parse(
            "https://example.com/master.m3u8", sb.toString()
        )!!
        assertTrue(parsed.variants[0].url.toString().length < 20_000)
        assertTrue(
            parsed.variableDefinitions.values.all { it.length <= 4_096 }
        )
    }

    // Audit-26 #53: quoted values must not spoof attributes.
    @Test
    fun masterAttributesQuoteAware() {
        val parsed = HlsPlaylistParser.parse(
            "https://example.com/master.m3u8",
            "#EXTM3U\n" +
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\"," +
                "NAME=\"x,AUDIO=\\\"evil\\\"\",URI=\"a.m3u8\"\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=1000,AUDIO=\"aud\"," +
                "CODECS=\"avc1,BANDWIDTH=999999\"\n" +
                "v.m3u8\n"
        )!!
        assertEquals("aud", parsed.variants[0].audioGroupId)
        assertEquals(1000, parsed.variants[0].format.peakBitrate)
        assertEquals(1, parsed.audios.size)
    }

    // Audit-25 #40: BOM, I-frame-only, lowercase TYPE.
    @Test
    fun bomIFrameOnlyAndLowercaseTypeParse() {
        val base = "https://example.com/master.m3u8"
        val bom = HlsPlaylistParser.parse(
            base,
            "\uFEFF#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nv.m3u8\n"
        )!!
        assertEquals(1, bom.variants.size)

        val iframe = HlsPlaylistParser.parse(
            base,
            "#EXTM3U\n" +
                "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=1000,URI=\"i.m3u8\"\n"
        )!!
        assertEquals(1, iframe.variants.size)
        assertTrue(iframe.variants[0].isTrickPlay())

        val lower = HlsPlaylistParser.parse(
            base,
            "#EXTM3U\n" +
                "#EXT-X-MEDIA:TYPE=audio,GROUP-ID=\"aud\",NAME=\"a\",URI=\"a.m3u8\"\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=1000,AUDIO=\"aud\"\nv.m3u8\n"
        )!!
        assertEquals(1, lower.audios.size)
    }

    @Test
    fun hslLazyRejectsUnsupportedEncryptionMethod() = runBlocking {
        // Not assertFailsWith: hslLazy is suspend, and
        // assertFailsWith takes a non-suspend block.
        var threw = false
        try {
            M3u8Helper2.hslLazy(
                M3u8Helper.M3u8Stream("http://$host/a/b/sample-aes.m3u8"),
                requireAudio = false,
            )
        } catch (e: IllegalStateException) {
            threw = true
        }
        assertTrue(threw, "SAMPLE-AES must be rejected, not silently mis-decrypted")
    }
}
