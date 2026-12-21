package com.lagradost.cloudstream3.network

import com.lagradost.cloudstream3.InternalAPI
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

// Audit-27 #5: extractor page fetches read the whole body
// into RAM (NiceResponse.text/.document), and OkHttp's
// transparent gzip means a small compressed payload can
// expand without bound — a gzip bomb from any hostile or
// compromised host page OOMs the STB. NiceHttp's API cannot
// be changed without breaking extensions, so the bound
// lives in the shared client as an application interceptor
// (application interceptors see the body AFTER Bridge
// decompression, unlike network interceptors).
//
// Only document-shaped responses are capped: text/*, JSON,
// XML and script types — the things extractors parse.
// Media, archives, octet-stream downloads and 206 range
// responses (player seeking, download resume) pass
// untouched, as do responses with no Content-Type, which
// large-file servers too often omit.
//
// Audit-28 (Sedang): the status check exempted exactly
// the responses extractors also parse whole — a 403/404/
// 500 error page (Cloudflare challenge, dead mirror) was
// read into RAM unbounded, gzip bomb included, whatever
// its Content-Type. Document types are now capped at
// any status, and error statuses (>= 400) are capped
// whatever the type (an error body is never a media
// download; the download path rejects it anyway). 2xx
// media/archive/octet-stream/missing-type bodies stay
// exempt, which the player and downloader legitimately
// stream through this client.
//
// Audit-29 #C1: 206 was exempt wholesale, so a hostile
// host answering an extractor fetch with 206 + a
// document type (gzip bomb included) bypassed the cap
// entirely — nothing forces a 206 to be a media slice.
// A 206 now follows the same type rule as any 2xx:
// document types (playlists included) are capped,
// media range slices still pass untouched.
@InternalAPI
class BoundedBodyInterceptor(
    private val maxBytes: Long = MAX_DOCUMENT_BYTES,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val body = response.body ?: return response
        // 204/304 carry no body worth bounding.
        if (response.code == 204 || response.code == 304) {
            return response
        }
        val contentType = body.contentType()
        val isError = response.code >= 400
        if (!isError &&
            (contentType == null || !isDocumentType(contentType))
        ) {
            return response
        }
        // A truthful over-cap Content-Length fails fast
        // instead of streaming 32 MiB first; a lying or
        // absent one is caught by the limiting source.
        // (After transparent gzip, OkHttp strips
        // Content-Length, so this mainly covers plain
        // oversized documents.)
        if (body.contentLength() > maxBytes) {
            body.close()
            throw IOException(
                "Document body exceeds $maxBytes bytes " +
                    "(${body.contentLength()} declared)"
            )
        }
        return response.newBuilder()
            .body(
                LimitedResponseBody(
                    body, maxBytes, TimeSource.Monotonic.markNow()
                )
            )
            .build()
    }

    private fun isDocumentType(contentType: MediaType): Boolean {
        val type = contentType.type.lowercase()
        val subtype = contentType.subtype.lowercase()
        return type == "text" ||
            subtype == "json" || subtype.endsWith("+json") ||
            subtype == "xml" || subtype.endsWith("+xml") ||
            subtype == "javascript" || subtype == "ecmascript" ||
            subtype == "x-javascript" || subtype == "x-ecmascript" ||
            subtype == "x-www-form-urlencoded" ||
            // HLS playlists are parsed whole like documents
            // (application/vnd.apple.mpegurl, x-mpegurl).
            subtype.contains("mpegurl")
    }

    private class LimitedResponseBody(
        private val delegate: ResponseBody,
        private val maxBytes: Long,
        private val startMark: TimeMark,
    ) : ResponseBody() {
        override fun contentType(): MediaType? = delegate.contentType()

        override fun contentLength(): Long = delegate.contentLength()

        // Audit-29 C#17: every source() call minted a fresh
        // LimitingSource with total=0 over the same delegate,
        // so alternating reads through two sources each got
        // their own cap. One shared buffered source.
        private val buffered: BufferedSource by lazy {
            LimitingSource(delegate.source(), maxBytes, startMark)
                .buffer()
        }

        override fun source(): BufferedSource = buffered
    }

    private class LimitingSource(
        delegate: Source,
        private val maxBytes: Long,
        private val startMark: TimeMark,
    ) : ForwardingSource(delegate) {
        private var total: Long = 0

        override fun read(sink: Buffer, byteCount: Long): Long {
            // Audit-27 (Sedang): total deadline for document
            // bodies — the per-read socket timeout resets on
            // every drip, so a slow-loris page could hold an
            // extractor (and its coroutine) indefinitely.
            // This is the callTimeout the shared client
            // cannot set globally without killing downloads.
            if (startMark.elapsedNow() > MAX_DOCUMENT_TIME) {
                throw IOException(
                    "Document body exceeded $MAX_DOCUMENT_TIME"
                )
            }
            // Read at most one byte past the cap so an
            // over-cap body is detected, not truncated
            // silently into a parseable-looking document.
            val allowed = maxBytes + 1 - total
            if (allowed <= 0) {
                throw IOException("Document body exceeds $maxBytes bytes")
            }
            val read = super.read(sink, minOf(byteCount, allowed))
            // Audit-29 C#17: a single blocking read could
            // return long past the deadline and still be
            // handed to the parser as a timely body.
            if (startMark.elapsedNow() > MAX_DOCUMENT_TIME) {
                throw IOException(
                    "Document body exceeded $MAX_DOCUMENT_TIME"
                )
            }
            if (read > 0) {
                total += read
                if (total > maxBytes) {
                    throw IOException(
                        "Document body exceeds $maxBytes bytes"
                    )
                }
            }
            return read
        }
    }

    companion object {
        const val MAX_DOCUMENT_BYTES: Long = 32L * 1024 * 1024
        val MAX_DOCUMENT_TIME = 60.seconds
    }
}
