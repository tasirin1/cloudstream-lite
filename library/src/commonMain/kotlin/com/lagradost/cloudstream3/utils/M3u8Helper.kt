package com.lagradost.cloudstream3.utils

import com.lagradost.api.Log
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.amapLimited
import com.lagradost.cloudstream3.Prerelease
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.helper.getPublic
import com.lagradost.cloudstream3.extractors.helper.headersForTarget
import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.AES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** backwards api surface */
class M3u8Helper {
    companion object {
        suspend fun generateM3u8(
            source: String,
            streamUrl: String,
            referer: String,
            quality: Int? = null,
            headers: Map<String, String> = mapOf(),
            name: String = source
        ): List<ExtractorLink> {
            return M3u8Helper2.generateM3u8(source, streamUrl, referer, quality, headers, name)
        }
    }


    data class M3u8Stream(
        val streamUrl: String,
        val quality: Int? = null,
        val headers: Map<String, String> = mapOf()
    )

    suspend fun m3u8Generation(m3u8: M3u8Stream, returnThis: Boolean? = true): List<M3u8Stream> {
        return M3u8Helper2.m3u8Generation(m3u8, returnThis ?: true)
    }
}


// Audit-7 #16: size caps for the HLS fetch path. Segments,
// AES keys and playlists were all read fully into RAM with no
// bound anywhere (body.bytes() / .text), so one rogue URL in
// a playlist could OOM the STB; the rest of the app already
// caps its fetches (plugins 100 MB, manifests 10 MB, subtitle
// archives 50/100 MB). A real AES key is 16 bytes and a real
// playlist is far under a megabyte; the segment cap is sized
// generously for high-bitrate chunks.
private const val MAX_HLS_PLAYLIST_BYTES = 10_000_000L
// Audit-25 #22: 256 MB per segment, times the parallel
// connections, was an OOM waiting to happen on the low-RAM
// STB target — segments are held whole in RAM. 64 MB still
// covers a 10 s segment at ~50 Mbps.
private const val MAX_HLS_SEGMENT_BYTES = 64_000_000L
private const val MAX_HLS_KEY_BYTES = 65_536L
// Audit-27 (Sedang): segment-count and byte-range offset
// caps for hslLazy (see there). 100k segments is ~55 hours
// of 2 s segments; an 8 GiB offset covers any single-file
// VOD while bounding the discard-skip below.
private const val MAX_HLS_SEGMENTS = 100_000
// Audit-28 #3: variants published (and content-vetted)
// per master playlist; real masters carry a handful.
private const val MAX_PUBLISHED_VARIANTS = 64
// Audit-28 (Rendah): tag/line caps for media playlists.
// Segments were capped, but a 10 MB playlist of tiny
// #EXT-X-KEY:METHOD=NONE lines retained ~400k key events
// (and the publish scan walked millions of lines).
// 100k segments with a key tag each stays legal.
private const val MAX_HLS_KEY_EVENTS = 100_001
private const val MAX_HLS_PLAYLIST_LINES = 1_000_000
private const val MAX_HLS_RANGE_OFFSET = 8L * 1024 * 1024 * 1024

// Audit-26 #16: 429/503 (and 408) are transient — the old
// code turned every non-2xx into ErrorLoadingException,
// which resolveLinkSafe treats as permanent and never
// retries, so one rate-limit blip killed the segment.
private class TransientHttpException(
    val code: Int,
    val retryAfterMs: Long?,
) : Exception("transient HTTP $code")

// Audit-25 #14: variant/segment/key/init URLs inside a
// playlist are second-order. When the playlist the caller
// chose is public, those entries must stay public too (a
// hostile master must not pivot into the LAN); a playlist
// that is itself on the LAN was chosen deliberately, so
// its entries are left alone. Redirects of public URLs
// are followed through the guard for the same reason.
private fun isSecondOrderAllowed(entryUrl: String, candidate: String): Boolean =
    !isPublicHttpUrl(entryUrl) || isPublicHttpUrl(candidate)

private suspend fun getGuarded(
    url: String,
    headers: Map<String, String>,
    originUrl: String? = null,
): com.lagradost.nicehttp.NiceResponse? {
    // Audit-26 #47: playlist headers (often carrying a
    // session cookie) must not leak to segment/key hosts.
    val safeHeaders = headersForTarget(headers, originUrl, url)
    return if (isPublicHttpUrl(url)) getPublic(url, headers = safeHeaders)
    else app.get(url, headers = safeHeaders)
}

private fun okio.BufferedSource.readBytesBounded(
    maxBytes: Long,
    what: String,
    contentLength: Long? = null,
): ByteArray {
    // Audit-26 #17: with a trustworthy Content-Length, read
    // straight into the result array — the Buffer path held
    // the segment twice (chunks + readByteArray copy), up
    // to 64 MB extra per parallel segment on a low-RAM STB.
    if (contentLength != null && contentLength in 0..maxBytes) {
        val out = ByteArray(contentLength.toInt())
        var offset = 0
        while (offset < out.size) {
            val read = read(out, offset, out.size - offset)
            if (read < 0) break
            offset += read
        }
        if (offset == out.size) {
            // A body longer than declared must not slip past
            // the cap silently.
            if (!exhausted()) {
                throw ErrorLoadingException("$what exceeds $maxBytes bytes")
            }
            return out
        }
        // Audit-29 #B6: EOF before the declared
        // Content-Length is a truncated segment/playlist,
        // not a shorter valid one — returning the partial
        // copy wrote it into the file and the download
        // finished Done over corrupt data.
        throw ErrorLoadingException(
            "$what truncated: $offset of ${out.size} bytes"
        )
    }
    if (contentLength != null && contentLength > maxBytes) {
        throw ErrorLoadingException("$what exceeds $maxBytes bytes")
    }
    val buffer = okio.Buffer()
    var total = 0L
    while (true) {
        val read = read(buffer, 8192)
        if (read < 0) break
        total += read
        if (total > maxBytes) {
            throw ErrorLoadingException("$what exceeds $maxBytes bytes")
        }
    }
    return buffer.readByteArray()
}

// Audit-26 #18: a Range-ignoring server answers a byte-range
// request with the whole resource. The old prefix read was
// capped at 64 MB, so any segment starting past 64 MB in a
// single-file VOD always failed ("range outside bytes").
// Skip the offset by discarding, then read only the slice.
private fun okio.BufferedSource.readBytesSlice(
    skipBytes: Long,
    length: Long,
    what: String,
): ByteArray {
    if (length > MAX_HLS_SEGMENT_BYTES) {
        throw ErrorLoadingException("$what exceeds $MAX_HLS_SEGMENT_BYTES bytes")
    }
    // Audit-27 (Sedang): skipping discards real network
    // bytes from a Range-ignoring server; bound it so a
    // playlist cannot make the device download-and-discard
    // an unbounded stream per segment.
    if (skipBytes !in 0..MAX_HLS_RANGE_OFFSET) {
        throw ErrorLoadingException(
            "$what range offset $skipBytes out of bounds"
        )
    }
    try {
        skip(skipBytes)
    } catch (e: java.io.EOFException) {
        throw ErrorLoadingException(
            "$what range $skipBytes+$length outside body"
        )
    }
    val out = ByteArray(length.toInt())
    var offset = 0
    while (offset < out.size) {
        val read = read(out, offset, out.size - offset)
        if (read < 0) break
        offset += read
    }
    if (offset < out.size) {
        throw ErrorLoadingException(
            "$what range $skipBytes+$length outside body"
        )
    }
    return out
}

object M3u8Helper2 {
    private val TAG = "M3u8Helper"

    private val aesCbc = CryptographyProvider.Default.get(AES.CBC)

    suspend fun generateM3u8(
        source: String,
        streamUrl: String,
        referer: String,
        quality: Int? = null,
        headers: Map<String, String> = mapOf(),
        name: String = source
    ): List<ExtractorLink> {
        return m3u8Generation(
            M3u8Helper.M3u8Stream(
                streamUrl = streamUrl,
                quality = quality,
                headers = headers,
            ), true
        )
            .map { stream ->
                newExtractorLink(
                    source,
                    name = name,
                    stream.streamUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = referer
                    this.quality = stream.quality ?: Qualities.Unknown.value
                    this.headers = stream.headers
                }
            }
    }

    // Audit-5 #18: EXT-X-KEY attributes are parsed individually —
    // RFC 8216 allows any attribute order, and the old single
    // regex (METHOD,URI,IV in that exact order) silently skipped
    // legally ordered tags like URI=...,METHOD=AES-128, leaving
    // those segments to be "decrypted" with the wrong/no key.
    /**
     * Audit-23 #38 (A22-8/C-16): quote-aware HLS attribute
     * list parser. The old per-attribute regexes matched the
     * FIRST "IV="/"METHOD="/"URI=" anywhere, including inside
     * a quoted URI value — a key URL containing "IV=..." in
     * its query produced a wrong IV and silently corrupt
     * decryption, and "METHOD=" inside a URI produced a
     * bogus method. Values may be quoted (commas and equals
     * inside quotes are data) or bare up to the next comma.
     */
    private fun parseHlsAttributes(attributes: String): Map<String, String> =
        parseHlsAttributeList(attributes).toMap()

    // Audit-29 #C2: every occurrence, in order. The map
    // above keeps only the LAST value of a duplicated
    // attribute, but the player's parser takes the FIRST
    // URI= — a playlist carrying URI="<LAN>" followed by
    // URI="<public>" vetted as public here and fetched
    // the LAN address in the player. The public-playlist
    // vet below therefore checks every occurrence.
    private fun parseHlsAttributeList(
        attributes: String
    ): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        var i = 0
        val n = attributes.length
        while (i < n) {
            while (i < n && (attributes[i] == ',' || attributes[i] == ' ')) i++
            if (i >= n) break
            val keyStart = i
            while (i < n && attributes[i] != '=' && attributes[i] != ',') i++
            if (i >= n || attributes[i] != '=') {
                while (i < n && attributes[i] != ',') i++
                continue
            }
            val key = attributes.substring(keyStart, i).trim().uppercase()
            i++ // '='
            val value: String
            if (i < n && attributes[i] == '"') {
                i++
                val valueStart = i
                while (i < n && attributes[i] != '"') i++
                value = attributes.substring(valueStart, i)
                if (i < n) i++ // closing quote
            } else {
                val valueStart = i
                while (i < n && attributes[i] != ',') i++
                value = attributes.substring(valueStart, i).trim()
            }
            if (key.isNotEmpty()) result.add(key to value)
        }
        return result
    }
    // TS_EXTENSION_REGEX was removed in Audit-5 #4: segment
    // extraction is a line scan in hslLazy now (see there).

    private fun toBytes16Big(n: Int): ByteArray {
        // Audit-4 #19: this was 16 Double pow() calls, and it runs
        // once per segment for the default IV. Same 16-byte
        // big-endian encoding via shifts (n is a media sequence
        // number, never negative).
        val bytes = ByteArray(16)
        var value = n
        for (i in 15 downTo 0) {
            bytes[i] = (value and 0xFF).toByte()
            value = value ushr 8
        }
        return bytes
    }

    private fun defaultIv(index: Int): ByteArray {
        // Audit-16 #9: RFC 8216 §5.2 — without an IV
        // attribute the IV is the segment's media sequence
        // number. The old +1 matched no convention (the
        // internal resolveLink path passes mediaSequence +
        // index explicitly). The default now treats index
        // as the media sequence (a playlist's sequence
        // defaults to 0); callers with a non-zero
        // EXT-X-MEDIA-SEQUENCE must pass the IV explicitly.
        return toBytes16Big(index)
    }

    /**
     * Fork fix (audit #25): an HLS IV attribute is a hexadecimal
     * string (RFC 8216), not text. Decode it into bytes and
     * normalize to the 16-byte AES block size (left-pad short
     * values, keep the low 16 bytes of long ones). Returns an
     * empty array when there is no usable IV, so callers fall
     * back to the media-sequence IV.
     */
    private fun parseEncryptionIv(raw: String?): ByteArray {
        if (raw.isNullOrBlank()) return byteArrayOf()
        // Audit-30 C#4: only the low 16 bytes survive
        // below, so keep at most the last 32 hex digits —
        // a megabyte IV attribute otherwise decoded into
        // a megabyte array one substring at a time.
        val hex = raw.trim().removePrefix("0x").removePrefix("0X")
            .takeWhile { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
            .takeLast(32)
        if (hex.isEmpty()) return byteArrayOf()
        val padded = if (hex.length % 2 == 1) "0$hex" else hex
        val decoded = ByteArray(padded.length / 2) {
            padded.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
        return when {
            decoded.size == 16 -> decoded
            decoded.size < 16 -> ByteArray(16 - decoded.size) + decoded
            else -> decoded.copyOfRange(decoded.size - 16, decoded.size)
        }
    }

    // Audit-5 #20: single-entry cache for the decoded AES key —
    // decoding ran on every segment. Playlists overwhelmingly
    // use one key (rotation between two just re-decodes on the
    // switch, staying correct).
    //
    // Audit-6 #2: the Audit-5 cache kept the raw bytes and the
    // decoded key in TWO plain fields written in sequence (raw
    // first, decoded second), and its comment claimed a wrong
    // key was impossible — it was not: a parallel job could read
    // the NEW raw bytes paired with the OLD decoded key and
    // decrypt a segment with its neighbour's key. The pair now
    // lives in one immutable holder behind a single @Volatile
    // reference, so a reader always sees a consistent pair; two
    // jobs may still race a duplicate decode, but never a
    // mismatched one. The decoded type is AES.CBC.Key, not
    // AES.Key: the CBC subtype carries the cipher() used below.
    private class CachedAesKey(val raw: ByteArray, val decoded: AES.CBC.Key)

    // Audit-7 #35/#36: the holder now stores a COPY of the
    // caller's array (the "immutable" pair could previously be
    // mutated from outside via the retained reference), and the
    // cache keeps the last few keys instead of one — two
    // parallel downloads with different keys used to evict each
    // other's entry on nearly every segment, re-decoding
    // constantly. The list is immutable and swapped atomically
    // behind the same @Volatile, preserving the Audit-6 #2
    // guarantee that a reader never sees a mismatched pair.
    @kotlin.concurrent.Volatile
    private var cachedAesKeys: List<CachedAesKey> = emptyList()

    @OptIn(DelicateCryptographyApi::class)
    fun getDecrypted(
        secretKey: ByteArray,
        data: ByteArray,
        iv: ByteArray = byteArrayOf(),
        index: Int,
    ): ByteArray {
        val ivKey = if (iv.isEmpty()) defaultIv(index) else iv
        val aesKey = cachedAesKeys.firstOrNull {
            it.raw.contentEquals(secretKey)
        }?.decoded ?: aesCbc.keyDecoder()
            .decodeFromByteArrayBlocking(AES.Key.Format.RAW, secretKey)
            .also { decoded ->
                val entry = CachedAesKey(secretKey.copyOf(), decoded)
                cachedAesKeys = (listOf(entry) + cachedAesKeys.filterNot {
                    it.raw.contentEquals(secretKey)
                }).take(4)
            }
        return aesKey.cipher(padding = true).decryptWithIvBlocking(ivKey, data)
    }

    private fun getParentLink(url: String): String {
        val split = url.split("/").toMutableList()
        split.removeAt(split.lastIndex)
        return split.joinToString("/")
    }

    private fun isNotCompleteUrl(url: String): Boolean {
        return !url.startsWith("https://") && !url.startsWith("http://")
    }

    /** Resolves a playlist entry against the playlist url, as done for variants in [HlsPlaylistParser] */
    private fun resolveUrl(playlistUrl: String, url: String): String {
        return if (isNotCompleteUrl(url)) {
            HlsPlaylistParser.UrlUtil.resolveToUrl(playlistUrl, url).toString()
        } else {
            url
        }
    }

    // Audit-27 #6: every second-order URL a playlist
    // names — segment/init/key/part URI lines and URI=
    // attributes (EXT-X-KEY/MAP/MEDIA/I-FRAME-STREAM-INF/
    // SESSION-KEY/SESSION-DATA/PART/PRELOAD-HINT/
    // RENDITION-REPORT) — must stay public when the
    // playlist itself is public. Variant URLs were already
    // vetted individually, but the playlist was then
    // republished as-is for the player, which happily
    // resolved LAN audio/subtitle renditions, session keys
    // and (for a media playlist) LAN segments/keys itself.
    // EXT-X-DEFINE substitution runs first so a variable
    // cannot smuggle the LAN address past the scan.
    // data: URIs (inline keys/session data) never touch
    // the network and stay allowed.
    private fun playlistLeavesPublic(
        playlistUrl: String,
        text: String,
        inheritedVariables: Map<String, String> = emptyMap(),
    ): Boolean {
        if (!isPublicHttpUrl(playlistUrl)) return false
        // Audit-28 #3: the tag whitelist missed URI-bearing
        // tags the player also fetches (EXT-X-CONTENT-
        // STEERING's SERVER-URI, EXT-X-IMAGE-STREAM-INF,
        // EXT-X-DATERANGE's X-ASSET-URI). Vet the URI-shaped
        // attributes of EVERY tag instead of naming tags.
        val uriAttributes = listOf("URI", "SERVER-URI", "X-ASSET-URI")
        val substituted = substituteHlsVariables(
            text, playlistUrl, inheritedVariables
        )
        var scannedLines = 0
        for (rawLine in substituted.lineSequence()) {
            // Audit-28 (Rendah): see MAX_HLS_PLAYLIST_LINES.
            if (++scannedLines > MAX_HLS_PLAYLIST_LINES) return true
            val line = rawLine.trim().trimStart('\uFEFF')
            if (line.isEmpty()) continue
            val candidates = if (line.startsWith("#")) {
                if (!line.startsWith("#EXT") || ':' !in line) continue
                parseHlsAttributeList(line.substringAfter(':'))
                    .filter { it.first in uriAttributes }
                    .map { it.second }
            } else {
                listOf(line)
            }
            for (rawCandidate in candidates) {
                val candidate = rawCandidate.trim()
                    .takeIf { it.isNotEmpty() } ?: continue
                if (candidate.startsWith("data:", ignoreCase = true)) {
                    continue
                }
                // Audit-30 C#4: a candidate the resolver
                // cannot parse is blocked, not an exception
                // that kills the whole generation.
                val resolved = try {
                    resolveUrl(playlistUrl, candidate)
                } catch (_: Exception) {
                    return true
                }
                if (!isPublicHttpUrl(resolved)) return true
            }
        }
        return false
    }

    // Audit-28 #3: a clean master playlist proves nothing
    // about the media playlists it names — the variant the
    // player is handed can still carry LAN segments, keys
    // or init sections. Fetch each variant (bounded,
    // guarded, parallel) and vet its contents before
    // publishing it. A variant that cannot be fetched is
    // kept (the player's own public-origin guard is the
    // backstop); one that redirects out of the public
    // internet or names LAN entries is dropped, and the
    // master itself is then withheld too.
    private suspend fun variantPlaylistLeavesPublic(
        stream: M3u8Helper.M3u8Stream,
        originUrl: String,
        inheritedVariables: Map<String, String>,
    ): Boolean {
        val response = try {
            getGuarded(stream.streamUrl, stream.headers, originUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        } ?: return true
        val body = response.body
        val text = try {
            if (response.code !in 200..299) return false
            body.source()
                .readBytesBounded(MAX_HLS_PLAYLIST_BYTES, "Playlist")
                .decodeToString()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        } finally {
            body.close()
        }
        return playlistLeavesPublic(
            stream.streamUrl, text, inheritedVariables
        )
    }

    // Audit-27 (Rendah): variants without RESOLUTION (or
    // with only a width) were labelled Unknown quality and
    // scored with height = -1 in selection, so a 1080p
    // variant could lose to a 360p one. Estimate from
    // width (16:9 snap to a standard rung) or, failing
    // that, from bandwidth with conservative tiers.
    private fun effectiveQuality(
        format: HlsPlaylistParser.Format,
    ): Int? {
        if (format.height > 0) return format.height
        if (format.width > 0) {
            // Audit-30 C#4: width is playlist-supplied;
            // width * 9 overflowed for absurd values.
            val estimated = (format.width.toLong() * 9 / 16)
                .coerceAtMost(4320).toInt()
            val rungs = listOf(
                144, 240, 360, 480, 540, 720, 1080, 1440, 2160
            )
            return rungs.minByOrNull {
                kotlin.math.abs(it - estimated)
            } ?: estimated
        }
        val bitrate = maxOf(format.averageBitrate, format.bitrate)
        return when {
            bitrate >= 12_000_000 -> 1080
            bitrate >= 5_000_000 -> 720
            bitrate >= 2_500_000 -> 480
            bitrate >= 1_200_000 -> 360
            bitrate >= 600_000 -> 240
            bitrate > 0 -> 144
            else -> null
        }
    }

    private fun variantScore(
        variant: HlsPlaylistParser.Variant,
    ): Long {
        val height = effectiveQuality(variant.format) ?: 0
        val width = if (variant.format.width > 0) {
            variant.format.width
        } else {
            height * 16 / 9
        }
        return width.toLong() * height * 1000L +
            variant.format.averageBitrate.toLong()
                .coerceAtLeast(0)
    }

    @Throws
    suspend fun m3u8Generation(
        m3u8: M3u8Helper.M3u8Stream,
        returnThis: Boolean = true
    ): List<M3u8Helper.M3u8Stream> {
        val list = mutableListOf<M3u8Helper.M3u8Stream>()
        // Audit-3 #4: was verify = false -- the master playlist
        // (which decides every variant/segment URL, for playback
        // AND downloads) was fetched with no certificate check.
        val playlistResp = getGuarded(m3u8.streamUrl, m3u8.headers)
            ?: throw ErrorLoadingException("Playlist redirect left the public internet")
        val responseBody = playlistResp.body
        val response = try {
            // Audit-26 #49: a 403/404 error page was parsed
            // as a playlist and reported as "not a master nor
            // media playlist" (or worse, EXTINF-looking junk
            // in it was accepted). Check status first.
            if (playlistResp.code !in 200..299) {
                throw ErrorLoadingException(
                    "Playlist answered HTTP ${playlistResp.code}"
                )
            }
            responseBody.source()
                .readBytesBounded(MAX_HLS_PLAYLIST_BYTES, "Playlist")
                .decodeToString()
        } finally {
            responseBody.close()
        }
        val parsed = HlsPlaylistParser.parse(m3u8.streamUrl, response)

        var anyFound = false
        // Audit-27 #6: see playlistLeavesPublic.
        var blockedVariants = playlistLeavesPublic(
            m3u8.streamUrl, response
        )
        if (parsed != null) {
            val candidates = mutableListOf<M3u8Helper.M3u8Stream>()
            for (video in parsed.variants) {
                // The m3u8 should not be split it that causes a loss of audio, however this can not be done reliably
                // Therefore that should be figured out on the extension level, so only "trick play" is checked for
                if (video.isTrickPlay()) {
                    continue
                }

                if (!isSecondOrderAllowed(m3u8.streamUrl, video.url.toString())) {
                    blockedVariants = true
                    continue
                }
                candidates.add(
                    M3u8Helper.M3u8Stream(
                        streamUrl = video.url.toString(),
                        quality = effectiveQuality(video.format),
                        headers = headersForTarget(
                            m3u8.headers, m3u8.streamUrl,
                            video.url.toString()
                        )
                    )
                )
            }
            // Audit-28 #3: vet each variant's media
            // playlist contents (see
            // variantPlaylistLeavesPublic). The published
            // variant count is capped; excess variants also
            // withhold the master, whose unvetted tail the
            // player could otherwise pick itself.
            if (candidates.size > MAX_PUBLISHED_VARIANTS) {
                blockedVariants = true
            }
            val capped = candidates.take(MAX_PUBLISHED_VARIANTS)
            val vetted = if (isPublicHttpUrl(m3u8.streamUrl)) {
                capped.amapLimited(8) { stream ->
                    stream to variantPlaylistLeavesPublic(
                        stream, m3u8.streamUrl,
                        parsed.variableDefinitions,
                    )
                }
            } else {
                capped.map { it to false }
            }
            for ((stream, leavesPublic) in vetted) {
                if (leavesPublic) {
                    blockedVariants = true
                    continue
                }
                anyFound = true
                list.add(stream)
            }
        }

        // If it is not a "Master Playlist", or if it does not contain any playable "Media Playlist" or if it should return itself
        if (parsed == null || !anyFound || returnThis) {
            // Only include it if is a "Media Playlist" (any TS files are found), or if it is a "Master Playlist" (parsing is non null)
            // A playlist naming any blocked second-order
            // URL must not be published either: the player
            // would resolve those same LAN entries itself.
            if (!blockedVariants && (parsed != null ||
                response.lineSequence().any {
                    it.trim().trimStart('\uFEFF').startsWith("#EXTINF:")
                })
            ) {
                list += m3u8
            } else {
                // Audit-27 (Rendah): stream URL may carry a token.
                Log.i(TAG, "M3u8 Playlist is not a \"Master Playlist\" nor a \"Media Playlist\". Removing this link as it is invalid and will not open in player.")
            }
        }

        return list
    }

    data class TsLink(
        val url: String,
        val time: Double?,
        // Audit-23 #37: #EXT-X-BYTERANGE slice of [url], and
        // the #EXT-X-MAP initialization section in effect for
        // this segment. includeInit is true only where the
        // init section changes, so concatenation emits it
        // exactly once per change, in segment order.
        val byteRangeStart: Long? = null,
        val byteRangeLength: Long? = null,
        val initUrl: String? = null,
        val initByteRangeStart: Long? = null,
        val initByteRangeLength: Long? = null,
        val includeInit: Boolean = false,
        // Audit-24 #37: EXT-X-KEY in effect where the MAP
        // appeared — RFC 8216 4.3.2.4 encrypts the init too.
        val initKey: ByteArray? = null,
        val initIv: ByteArray? = null,
    )

    data class LazyHlsDownloadData(
        private val encryptionData: ByteArray,
        private val encryptionIv: ByteArray,
        val isEncrypted: Boolean,
        val allTsLinks: List<TsLink>,
        val relativeUrl: String,
        val headers: Map<String, String>,
    ) {

        val size get() = allTsLinks.size

        /** Fork fix (audit #25): base for the default per-segment IV. */
        var mediaSequence: Int = 0

        /**
         * Audit-25 #23: true when the media playlist has no
         * #EXT-X-ENDLIST — a live/event stream whose segment
         * list is only a snapshot. Downloading every segment
         * currently listed is NOT completion.
         */
        @Prerelease
        var isLive: Boolean = false

        /**
         * Audit-4 #11: one encryption key's reign — it applies to
         * segments from [fromIndex] until the next range starts.
         * An empty [key] marks a stretch that is not encrypted
         * (before the first key tag, or a METHOD=NONE range).
         */
        internal class KeyRange(
            val fromIndex: Int,
            val key: ByteArray,
            val iv: ByteArray
        )

        // Audit-4 #11: per-segment key ranges for playlists that
        // rotate #EXT-X-KEY. Empty = the single constructor key
        // applies to every segment (the historical model).
        internal var keyRanges: List<KeyRange> = emptyList()

        suspend fun resolveLinkWhileSafe(
            index: Int,
            tries: Int = 3,
            failDelay: Long = 3000,
            condition: (() -> Boolean)
        ): ByteArray? {
            for (i in 0 until tries) {
                if (!condition()) return null

                try {
                    val out = resolveLink(index)
                    return if (condition()) out else null
                } catch (e: IllegalArgumentException) {
                    return null
                } catch (e: CancellationException) {
                    // Audit-14 #40: rethrow — returning null
                    // relabelled a cancelled download as a
                    // failed segment (same class as the
                    // AesHelper fix, Audit-10 #13).
                    throw e
                } catch (e: TransientHttpException) {
                    if (i < tries - 1) {
                        delay(
                            (e.retryAfterMs ?: failDelay)
                                .coerceIn(0L, 30_000L)
                        )
                    }
                } catch (e: ErrorLoadingException) {
                    // Audit-4 #20: permanent content failures (no
                    // data, ASCII error page) do not fix themselves
                    // within a few seconds — fail fast instead of
                    // burning the full retry budget per segment.
                    return null
                } catch (e: Error) {
                    // Audit-4 #20: never retry/swallow Errors such
                    // as OutOfMemoryError.
                    throw e
                } catch (t: Throwable) {
                    // Audit-5 #19: do not sleep after the final
                    // attempt — the delay only exists to space out
                    // retries, and sleeping before returning null
                    // added a pointless failDelay (3s) to every
                    // exhausted segment.
                    if (i < tries - 1) delay(failDelay)
                }
            }
            return null
        }

        suspend fun resolveLinkSafe(
            index: Int,
            tries: Int = 3,
            failDelay: Long = 3000
        ): ByteArray? {
            for (i in 0 until tries) {
                try {
                    return resolveLink(index)
                } catch (e: IllegalArgumentException) {
                    return null
                } catch (e: CancellationException) {
                    // Audit-14 #40: rethrow — returning null
                    // relabelled a cancelled download as a
                    // failed segment (same class as the
                    // AesHelper fix, Audit-10 #13).
                    throw e
                } catch (e: TransientHttpException) {
                    if (i < tries - 1) {
                        delay(
                            (e.retryAfterMs ?: failDelay)
                                .coerceIn(0L, 30_000L)
                        )
                    }
                } catch (e: ErrorLoadingException) {
                    // Audit-4 #20: see resolveLinkWhileSafe.
                    return null
                } catch (e: Error) {
                    throw e
                } catch (t: Throwable) {
                    // Audit-5 #19: do not sleep after the final
                    // attempt — the delay only exists to space out
                    // retries, and sleeping before returning null
                    // added a pointless failDelay (3s) to every
                    // exhausted segment.
                    if (i < tries - 1) delay(failDelay)
                }
            }
            return null
        }

        // Audit-23 #37: fetch exactly the declared byte range.
        // A server that ignores Range answers 200 with the
        // whole resource; slice locally instead of writing the
        // entire file once per segment.
        private suspend fun fetchRange(
            url: String,
            rangeStart: Long?,
            rangeLength: Long?,
            what: String,
        ): ByteArray {
            if (rangeStart != null && rangeLength != null &&
                (rangeStart < 0 || rangeLength <= 0 ||
                    rangeLength > Long.MAX_VALUE - rangeStart)
            ) throw ErrorLoadingException(
                "$what invalid byte range $rangeStart+$rangeLength"
            )
            val requestHeaders = if (rangeStart != null && rangeLength != null) {
                headers + mapOf(
                    "Range" to "bytes=$rangeStart-${rangeStart + rangeLength - 1}"
                )
            } else {
                headers
            }
            val response = getGuarded(url, requestHeaders, relativeUrl)
                ?: throw ErrorLoadingException("$what redirect left the public internet")
            val body = response.body
            try {
                if (response.code !in 200..299) {
                    if (response.code == 429 || response.code == 503 ||
                        response.code == 408
                    ) {
                        throw TransientHttpException(
                            response.code,
                            response.headers["Retry-After"]
                                ?.trim()?.toLongOrNull()?.times(1000L)
                        )
                    }
                    throw ErrorLoadingException("$what answered HTTP ${response.code}")
                }
                // Audit-24 #37: a 206 was accepted blind — wrong
                // offset or truncated body silently corrupted
                // the download. Validate Content-Range when the
                // server sends one (EOF clamp allowed) and the
                // exact body length either way.
                var expectedSize = rangeLength
                if (response.code == 206 && rangeStart != null && rangeLength != null) {
                    val cr = response.headers["Content-Range"]?.trim()
                    val m = cr?.let { CONTENT_RANGE_REGEX.matchEntire(it) }
                    if (cr != null && m == null)
                        throw ErrorLoadingException("$what bad Content-Range: $cr")
                    if (m != null) {
                        val s = m.groupValues[1].toLongOrNull()
                        val e = m.groupValues[2].toLongOrNull()
                        val total = m.groupValues[3].toLongOrNull()
                        val wantEnd = rangeStart + rangeLength - 1
                        val eofClamp = total != null && e != null &&
                            e == total - 1 && e < wantEnd
                        if (s == null || e == null || s != rangeStart ||
                            (e != wantEnd && !eofClamp)
                        ) throw ErrorLoadingException(
                            "$what Content-Range $cr != requested $rangeStart-$wantEnd"
                        )
                        expectedSize = e - s + 1
                    }
                }
                val cap = when {
                    rangeLength == null -> MAX_HLS_SEGMENT_BYTES
                    else -> rangeLength
                }.coerceAtMost(MAX_HLS_SEGMENT_BYTES)
                if (rangeStart != null && rangeLength != null &&
                    response.code != 206
                ) {
                    return body.source()
                        .readBytesSlice(rangeStart, rangeLength, what)
                }
                val data = run {
                    body.source().readBytesBounded(
                        cap, what,
                        response.headers["Content-Length"]
                            ?.trim()?.toLongOrNull()
                    )
                }
                if (rangeStart == null || rangeLength == null) {
                    if (response.code == 206)
                        throw ErrorLoadingException(
                            "$what answered 206 without a Range request"
                        )
                    return data
                }
                if (response.code == 206) {
                    if (data.size.toLong() != expectedSize)
                        throw ErrorLoadingException(
                            "$what range body ${data.size} != expected $expectedSize bytes"
                        )
                    return data
                }
                // Non-206 ranges returned via readBytesSlice
                // above; only the 206 path reaches here.
                return data
            } finally {
                body.close()
            }
        }

        @Throws
        suspend fun resolveLink(index: Int): ByteArray {
            if (index < 0 || index >= size) throw IllegalArgumentException("index must be in the bounds of the ts")
            val ts = allTsLinks[index]

            val tsData = fetchRange(ts.url, ts.byteRangeStart, ts.byteRangeLength, "Segment")
            if (tsData.isEmpty()) throw ErrorLoadingException("no data")

            // Some sources respond with "error 404" or similar, this checks for small responses that
            // looks like ASCII. A declared byte-range slice may
            // legitimately be small, so only plain segments are
            // checked.
            if (ts.byteRangeLength == null &&
                tsData.size < 128 && tsData.all { it >= 0 }
            ) throw ErrorLoadingException("ASCII found instead of data")

            val mediaData = if (isEncrypted) {
                // Audit-4 #11: with key rotation, the key whose
                // range covers this segment wins. A segment before
                // the first key tag, or inside a METHOD=NONE range,
                // has an empty key and is returned as-is.
                val range = keyRanges.lastOrNull { it.fromIndex <= index }
                val keyData = if (keyRanges.isNotEmpty()) {
                    range?.key ?: byteArrayOf()
                } else {
                    encryptionData
                }
                if (keyData.isEmpty()) {
                    tsData
                } else {
                    val explicitIv = if (keyRanges.isNotEmpty()) {
                        range?.iv ?: byteArrayOf()
                    } else {
                        encryptionIv
                    }
                // Fork fix (audit #25): with no explicit IV attribute,
                // the IV is the segment's media sequence number
                // (RFC 8216 section 5.2), not index + 1.
                    val iv = if (explicitIv.isEmpty()) {
                        toBytes16Big(mediaSequence + index)
                    } else {
                        explicitIv
                    }
                    getDecrypted(keyData, tsData, iv, index)
                }
            } else {
                tsData
            }
            // Audit-23 #37: an fMP4/CMAF download without its
            // #EXT-X-MAP initialization section is unplayable;
            // emit it ahead of the first segment that uses it
            // (and again where the playlist changes it).
            if (ts.includeInit && ts.initUrl != null) {
                val rawInit = fetchRange(
                    ts.initUrl,
                    ts.initByteRangeStart,
                    ts.initByteRangeLength,
                    "Init segment"
                )
                if (rawInit.isEmpty()) throw ErrorLoadingException("no init data")
                // Audit-24 #37: MAP under an AES-128 KEY means
                // the init is encrypted too. The MP4-box guard
                // keeps sloppy playlists (MAP after KEY, plain
                // init) working.
                val looksPlainBox = rawInit.size >= 8 &&
                    rawInit.copyOfRange(4, 8).decodeToString() in
                    setOf("ftyp", "styp", "moov", "free", "skip", "sidx")
                val init = if (ts.initKey?.isNotEmpty() == true && !looksPlainBox) {
                    getDecrypted(
                        ts.initKey, rawInit,
                        ts.initIv?.takeIf { it.isNotEmpty() }
                            ?: toBytes16Big(mediaSequence + index),
                        index
                    )
                } else rawInit
                return init + mediaData
            }
            return mediaData
        }
    }

    @OptIn(Prerelease::class)
    @Throws
    suspend fun hslLazy(
        playlistStream: M3u8Helper.M3u8Stream,
        selectBest: Boolean = true,
        requireAudio: Boolean,
        depth: Int = 3,
        inheritedVariables: Map<String, String> = emptyMap(),
    ): LazyHlsDownloadData {
        // Allow nesting, but not too much:
        // Master Playlist (different videos)
        // -> Media Playlist (different qualities of the same video)
        // -> Media Segments (ts files of a single video)
        if (depth < 0) {
            throw IllegalArgumentException()
        }

        val playlistResp = getGuarded(
            playlistStream.streamUrl,
            playlistStream.headers
        ) ?: throw IllegalStateException(
            "Playlist redirect left the public internet"
        )
        val playlistBody = playlistResp.body
        val playlistResponse = try {
            if (playlistResp.code !in 200..299) { // Audit-26 #49
                throw IllegalStateException(
                    "Playlist answered HTTP ${playlistResp.code}"
                )
            }
            playlistBody.source()
                .readBytesBounded(MAX_HLS_PLAYLIST_BYTES, "Playlist")
                .decodeToString()
        } finally {
            playlistBody.close()
        }

        // Audit-25 #32: inherited DEFINE variables must reach
        // a nested master playlist's IMPORT tags too, not only
        // the media-playlist substitution below.
        val parsed = HlsPlaylistParser.parse(
            playlistStream.streamUrl, playlistResponse, inheritedVariables
        )
        if (parsed != null) {
            // find first with no audio group if audio is required, as otherwise muxing is required
            // as m3u8 files can include separate tracks for dubs/subs
            // Audit-26 #46: isPlayableStandalone rescans
            // audios per variant (quadratic on big masters);
            // precompute muxed-audio groups once. Same
            // semantics as Variant.mustContainAudio.
            val muxedAudioGroups = parsed.audios
                .filter { it.url == null }.mapTo(HashSet()) { it.groupId }
            val variants = (if (requireAudio) {
                parsed.variants.filter {
                    !it.isTrickPlay() &&
                        (it.audioGroupId == null ||
                            it.audioGroupId in muxedAudioGroups)
                }
            } else {
                parsed.variants.filter { !it.isTrickPlay() }
            }).filter {
                isSecondOrderAllowed(playlistStream.streamUrl, it.url.toString())
            }

            if (variants.isEmpty()) {
                throw IllegalStateException(
                    if (requireAudio) "M3u8 contains no video with audio"
                    else "M3u8 contains no video"
                )
            }

            // M3u8 can also include different camera angles (parsed.videos) for the same quality
            // but here the default is used
            // Audit-26 #25: honour the quality the caller
            // asked for (link.quality via M3u8Stream) instead
            // of always taking the largest variant: closest
            // height not exceeding it, else the smallest.
            val wantedQuality = playlistStream.quality
            val bestVideo = if (selectBest && wantedQuality != null && wantedQuality > 0) {
                variants.filter {
                    (effectiveQuality(it.format) ?: 0) in 1..wantedQuality
                }.maxByOrNull { effectiveQuality(it.format) ?: 0 }
                    ?: variants.minBy { variantScore(it) }
            } else if (selectBest) {
                variants.maxBy { variantScore(it) }
            } else {
                variants.minBy { variantScore(it) }
            }

            return hslLazy(
                playlistStream = M3u8Helper.M3u8Stream(
                    bestVideo.url.toString(),
                    effectiveQuality(bestVideo.format),
                    headersForTarget(
                        playlistStream.headers,
                        playlistStream.streamUrl,
                        bestVideo.url.toString()
                    )
                ),
                selectBest = selectBest,
                requireAudio = requireAudio,
                depth = depth - 1,
                inheritedVariables = parsed.variableDefinitions
            )
        }

        // Audit-24 #37: EXT-X-DEFINE substitution for the
        // media playlist (NAME/VALUE, IMPORT from the master,
        // QUERYPARAM from the playlist URL), applied in order
        // so a definition only affects lines after it. The
        // download path used to pass {$var} through raw.
        val playlistText = substituteHlsVariables(
            playlistResponse, playlistStream.streamUrl, inheritedVariables
        )

        // This is already a "Media Segments" file

        // Audit-27 (Sedang): ONE scan collects key events
        // and segments together (the old code scanned the
        // playlist twice, fetching each distinct key
        // sequentially inside the first scan — up to 256
        // serial round trips). Keys are fetched after the
        // scan, distinct URLs only, 8-way parallel.
        // Audit-4 #11 semantics are preserved: every
        // #EXT-X-KEY tag is honoured by position, METHOD is
        // checked, and a segment counts only when its URI
        // line arrives (Audit-7 #37), so a key tag between
        // #EXTINF and its URI applies to that segment.
        class KeyEvent(
            val fromIndex: Int,
            val url: String?,
            val iv: ByteArray,
        )
        val keyEvents = mutableListOf<KeyEvent>()
        val distinctKeyUrls = LinkedHashSet<String>()
        var encryptionState = false

        val relativeUrl = getParentLink(playlistStream.streamUrl)
        val allTsList = mutableListOf<TsLink>()
        // Key-tag count in effect for each segment's init
        // section; resolved to key bytes after the fetch.
        val initKeyTags = mutableListOf<Int>()
        var pendingDuration: Double? = null
        var awaitingSegment = false
        // Audit-23 #37: #EXT-X-BYTERANGE applies to the next
        // segment; a missing offset continues where the
        // previous byte-range segment of the same resource
        // ended. #EXT-X-MAP sets the initialization section
        // for every following segment until replaced.
        var pendingRangeLength: Long? = null
        var pendingRangeOffset: Long? = null
        var lastRangeUrl: String? = null
        var lastRangeEnd: Long = 0
        var currentInitUrl: String? = null
        var currentInitStart: Long? = null
        var currentInitLength: Long? = null
        var currentInitKeyTag = 0
        var currentInitHasKey = false
        var emittedInitKey: String? = null
        var sawEndList = false
        var sawVodType = false
        var mediaSequenceValue = 0
        var scannedLines = 0
        for (rawLine in playlistText.lineSequence()) {
            // Audit-28 (Rendah): see MAX_HLS_PLAYLIST_LINES.
            if (++scannedLines > MAX_HLS_PLAYLIST_LINES) {
                throw IllegalStateException("Too many HLS playlist lines")
            }
            val line = rawLine.trim().trimStart('\uFEFF')
            when {
                line == "#EXT-X-ENDLIST" -> sawEndList = true

                line.equals(
                    "#EXT-X-PLAYLIST-TYPE:VOD", ignoreCase = true
                ) -> sawVodType = true

                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSequenceValue = line
                        .substringAfter("#EXT-X-MEDIA-SEQUENCE:")
                        .trim().toIntOrNull() ?: mediaSequenceValue
                }

                line.startsWith("#EXT-X-KEY:") -> {
                    val attributes = parseHlsAttributes(
                        line.substringAfter("#EXT-X-KEY:")
                    )
                    val method = attributes["METHOD"]
                        ?: throw IllegalStateException("EXT-X-KEY without a METHOD")
                    // Audit-28 (Rendah): cap retained key
                    // events (distinct key URLs were already
                    // capped; METHOD=NONE events were not).
                    if (keyEvents.size >= MAX_HLS_KEY_EVENTS) {
                        throw IllegalStateException(
                            "Too many HLS encryption key tags"
                        )
                    }
                    when {
                        method.equals("NONE", ignoreCase = true) -> {
                            keyEvents += KeyEvent(
                                allTsList.size, null, byteArrayOf()
                            )
                        }
                        method.equals("AES-128", ignoreCase = true) -> {
                            val keyUrl = attributes["URI"]
                                ?.takeIf { it.isNotEmpty() }
                                ?: throw IllegalStateException("EXT-X-KEY without a URI")
                            val resolvedKeyUrl =
                                resolveUrl(playlistStream.streamUrl, keyUrl)
                            if (!isSecondOrderAllowed(
                                    playlistStream.streamUrl, resolvedKeyUrl
                                )
                            ) throw IllegalStateException(
                                "Encryption key URL leaves the public internet"
                            )
                            // Audit-26 #45 cap, kept: distinct
                            // key fetches are bounded.
                            if (resolvedKeyUrl !in distinctKeyUrls &&
                                distinctKeyUrls.size >= 256
                            ) throw IllegalStateException(
                                "Too many distinct HLS encryption keys"
                            )
                            distinctKeyUrls += resolvedKeyUrl
                            keyEvents += KeyEvent(
                                allTsList.size, resolvedKeyUrl,
                                parseEncryptionIv(attributes["IV"])
                            )
                            encryptionState = true
                        }
                        else -> throw IllegalStateException(
                            "Unsupported HLS encryption method: $method"
                        )
                    }
                }

                line.startsWith("#EXTINF:") -> {
                    pendingDuration = line.removePrefix("#EXTINF:")
                        .substringBefore(',').toDoubleOrNull()
                    awaitingSegment = true
                }

                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val value = line.removePrefix("#EXT-X-BYTERANGE:").trim()
                    // Audit-26 #90: validate here — a huge
                    // length/offset overflowed lastRangeEnd
                    // arithmetic below and wrapped negative.
                    // Audit-27 (Sedang): offset is also
                    // capped — an offset near Long.MAX made
                    // the range-ignoring-server path discard
                    // (skip) an unbounded stream.
                    val len = value.substringBefore('@').toLongOrNull()
                    val off = value.substringAfter('@', "").toLongOrNull()
                    pendingRangeLength = len?.takeIf {
                        it in 1..MAX_HLS_SEGMENT_BYTES
                    }
                    pendingRangeOffset = off?.takeIf {
                        it in 0..MAX_HLS_RANGE_OFFSET
                    }
                    if (len != null && pendingRangeLength == null) {
                        throw IllegalStateException(
                            "Invalid EXT-X-BYTERANGE length: $value"
                        )
                    }
                    if (off != null && pendingRangeOffset == null) {
                        throw IllegalStateException(
                            "Invalid EXT-X-BYTERANGE offset: $value"
                        )
                    }
                }

                line.startsWith("#EXT-X-MAP:") -> {
                    val attributes = parseHlsAttributes(
                        line.removePrefix("#EXT-X-MAP:")
                    )
                    val uri = attributes["URI"]
                    if (!uri.isNullOrEmpty()) {
                        currentInitUrl = resolveUrl(playlistStream.streamUrl, uri)
                        if (!isSecondOrderAllowed(
                                playlistStream.streamUrl, currentInitUrl
                            )
                        ) throw IllegalStateException(
                            "Init segment URL leaves the public internet"
                        )
                        val range = attributes["BYTERANGE"]
                        val initLen = range?.substringBefore('@')
                            ?.toLongOrNull()
                        val initOff = range?.substringAfter('@', "")
                            ?.toLongOrNull()
                        // Audit-27 (Sedang): MAP byte range
                        // was unvalidated (negative/huge
                        // offset reached the fetch path).
                        if (initLen != null &&
                            initLen !in 1..MAX_HLS_SEGMENT_BYTES
                        ) throw IllegalStateException(
                            "Invalid EXT-X-MAP byte range: $range"
                        )
                        if (initOff != null &&
                            initOff !in 0..MAX_HLS_RANGE_OFFSET
                        ) throw IllegalStateException(
                            "Invalid EXT-X-MAP byte range: $range"
                        )
                        currentInitLength = initLen
                        currentInitStart = initOff
                            ?: if (initLen != null) 0L else null
                        currentInitKeyTag = keyEvents.size
                        currentInitHasKey =
                            keyEvents.lastOrNull()?.url != null
                    }
                }

                awaitingSegment && line.isNotEmpty() && !line.startsWith("#") -> {
                    // Audit-27 (Sedang): segment count cap —
                    // a 10 MB playlist of tiny entries built
                    // a ~500k-entry list (and download queue)
                    // with no bound.
                    if (allTsList.size >= MAX_HLS_SEGMENTS) {
                        throw IllegalStateException(
                            "Too many HLS segments"
                        )
                    }
                    val url = resolveUrl(playlistStream.streamUrl, line)
                    if (!isSecondOrderAllowed(playlistStream.streamUrl, url)) {
                        throw IllegalStateException(
                            "Segment URL leaves the public internet"
                        )
                    }
                    val rangeLength = pendingRangeLength
                    val rangeStart = if (rangeLength != null) {
                        pendingRangeOffset
                            ?: if (url == lastRangeUrl) lastRangeEnd else 0L
                    } else {
                        null
                    }
                    if (rangeLength != null && rangeStart != null) {
                        if (rangeLength > Long.MAX_VALUE - rangeStart) {
                            throw IllegalStateException(
                                "EXT-X-BYTERANGE overflow"
                            )
                        }
                        lastRangeUrl = url
                        lastRangeEnd = rangeStart + rangeLength
                    }
                    val initKey = currentInitUrl?.let {
                        "$it|${currentInitStart}|${currentInitLength}|" +
                            "${if (currentInitHasKey) currentInitKeyTag else 0}"
                    }
                    allTsList += TsLink(
                        url = url,
                        time = pendingDuration,
                        byteRangeStart = rangeStart,
                        byteRangeLength = rangeLength,
                        initUrl = currentInitUrl,
                        initByteRangeStart = currentInitStart,
                        initByteRangeLength = currentInitLength,
                        includeInit = initKey != null && initKey != emittedInitKey,
                    )
                    initKeyTags += currentInitKeyTag
                    if (initKey != null) emittedInitKey = initKey
                    pendingRangeLength = null
                    pendingRangeOffset = null
                    awaitingSegment = false
                }
            }
        }

        // Fetch distinct keys, bounded-parallel (Audit-27).
        val fetchedKeys: Map<String, ByteArray> =
            distinctKeyUrls.toList().amapLimited(8) { keyUrl ->
                val keyResponse = getGuarded(
                    keyUrl,
                    playlistStream.headers,
                    playlistStream.streamUrl
                ) ?: throw IllegalStateException(
                    "Encryption key redirect left the public internet"
                )
                val keyBody = keyResponse.body
                val keyBytes = try {
                    if (keyResponse.code !in 200..299) {
                        throw IllegalStateException(
                            "Encryption key answered HTTP ${keyResponse.code}"
                        )
                    }
                    keyBody.source()
                        .readBytesBounded(MAX_HLS_KEY_BYTES, "Encryption key")
                } finally {
                    keyBody.close()
                }
                if (keyBytes.size != 16) {
                    throw IllegalStateException(
                        "Encryption key is ${keyBytes.size} bytes, expected 16"
                    )
                }
                keyUrl to keyBytes
            }.toMap()

        val keyRanges = keyEvents.map { event ->
            LazyHlsDownloadData.KeyRange(
                fromIndex = event.fromIndex,
                key = event.url?.let { fetchedKeys[it] }
                    ?: byteArrayOf(),
                iv = event.iv
            )
        }
        var encryptionData = byteArrayOf()
        var encryptionIv = byteArrayOf()
        for (range in keyRanges) {
            if (range.key.isNotEmpty()) {
                encryptionData = range.key
                encryptionIv = range.iv
                break
            }
        }
        // Resolve each segment's init-section key now that
        // key bytes exist (Audit-24 #37 semantics).
        val resolvedTsList = allTsList.mapIndexed { index, ts ->
            if (ts.initUrl == null) {
                ts
            } else {
                val range = keyRanges.getOrNull(initKeyTags[index] - 1)
                ts.copy(
                    initKey = range?.key?.takeIf { it.isNotEmpty() },
                    initIv = range?.iv
                )
            }
        }

        if (allTsList.isEmpty()) throw IllegalStateException("M3u8 must contains TS files")

        val mediaSequence = mediaSequenceValue

        return LazyHlsDownloadData(
            encryptionData = encryptionData,
            encryptionIv = encryptionIv,
            isEncrypted = encryptionState,
            allTsLinks = resolvedTsList,
            relativeUrl = relativeUrl,
            headers = playlistStream.headers
        ).apply {
            this.mediaSequence = mediaSequence
            this.keyRanges = keyRanges
            // Audit-25 #23: see LazyHlsDownloadData.isLive.
            // Audit-26 #84: a VOD playlist that omits
            // ENDLIST (common sloppy-server shape) was marked
            // live, so its download failed forever after
            // fetching every segment. PLAYLIST-TYPE:VOD is
            // definitive: the playlist will not change.
            this.isLive = !sawEndList && !sawVodType
        }
    }

    private val CONTENT_RANGE_REGEX =
        Regex("""bytes\s+(\d+)\s*-\s*(\d+)\s*/\s*(\d+|\*)""")

    private val HLS_VARIABLE_REGEX = Regex("""\{\$([A-Za-z0-9\-_]+)\}""")

    private fun substituteHlsVariables(
        text: String,
        playlistUrl: String,
        inherited: Map<String, String>,
    ): String {
        val vars = mutableMapOf<String, String>()
        fun sub(s: String): String {
            // Audit-26 #11: same DEFINE billion-laughs cap
            // as HlsPlaylistParser — stored values and the
            // expanded line are both bounded.
            var total = s.length.toLong()
            val expanded = s.replace(HLS_VARIABLE_REGEX) {
                val value = vars[it.groupValues[1]]
                if (value == null) it.value else {
                    total += value.length
                    if (total > 16_384) it.value else value
                }
            }
            return if (expanded.length > 16_384) s else expanded
        }
        fun putVar(name: String, value: String) {
            if (value.length <= 4_096 && vars.size < 256) vars[name] = value
        }
        return text.lineSequence().joinToString("\n") { raw ->
            val line = raw.trim()
            if (line.startsWith("#EXT-X-DEFINE:")) {
                val attrs = parseHlsAttributes(line.removePrefix("#EXT-X-DEFINE:"))
                when {
                    attrs["NAME"] != null && attrs["VALUE"] != null ->
                        putVar(attrs["NAME"]!!, sub(attrs["VALUE"]!!))
                    attrs["IMPORT"] != null ->
                        inherited[attrs["IMPORT"]]?.let { putVar(attrs["IMPORT"]!!, it) }
                    attrs["QUERYPARAM"] != null ->
                        runCatching {
                            io.ktor.http.Url(playlistUrl)
                                .parameters[attrs["QUERYPARAM"]!!]
                        }.getOrNull()?.let { putVar(attrs["QUERYPARAM"]!!, it) }
                }
                raw
            } else sub(raw)
        }
    }
}
