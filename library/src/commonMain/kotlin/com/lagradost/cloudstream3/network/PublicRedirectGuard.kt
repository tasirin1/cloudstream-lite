package com.lagradost.cloudstream3.network

import com.lagradost.cloudstream3.InternalAPI
import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl
import com.lagradost.cloudstream3.extractors.helper.headersForTarget
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

// Audit-27 #3: the shared OkHttp client followed redirects
// anywhere (followRedirects = true), so any public page an
// extractor fetched could 302 the device into its own LAN
// (router admin, STB services) with a GET — or a 307/308
// POST replaying the extractor's form body there. The
// per-extractor getPublic guard only covered call sites
// that opted in; the global client is the backstop for
// every other app.get/app.post, the player and downloads.
//
// How it works: registered as BOTH an application and a
// network interceptor. The application pass tags the
// request with whether its origin host is public; OkHttp's
// FollowUpInterceptor preserves tags across redirect hops,
// and the network pass runs once per hop, so it can veto
// the first hop that leaves the public internet. A request
// that STARTS on the LAN (a deliberately chosen local
// source) is untouched, and public-to-public redirects
// (legit mirrors/CDNs) pass unchanged. DNS rebinding (a
// public name resolving to a private address) remains the
// documented residual of isPublicHttpUrl.
// Audit-28 #2: the app player needs the same public-host
// veto for the requests OkHttp interceptors cannot see
// (Cronet redirects, second-order segment/key/license
// URLs). InternalAPI keeps it out of the extension ABI.
@InternalAPI
fun isPublicHttpUrlInternal(url: String?): Boolean =
    isPublicHttpUrl(url)

@InternalAPI
class PublicRedirectGuardInterceptor(
    private val networkPass: Boolean,
) : Interceptor {

    private class Origin(val isPublic: Boolean, val url: String)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!networkPass) {
            if (request.tag(Origin::class.java) != null) {
                return chain.proceed(request)
            }
            val origin = Origin(
                isPublicHttpUrl(request.url.toString()),
                request.url.toString(),
            )
            return chain.proceed(
                request.newBuilder().tag(Origin::class.java, origin).build()
            )
        }
        val origin = request.tag(Origin::class.java)
        if (origin != null && origin.isPublic &&
            !isPublicHttpUrl(request.url.toString())
        ) {
            throw IOException(
                "Redirect from a public host to a non-public " +
                    "host blocked: ${request.url.host}"
            )
        }
        // Audit-30 C#3: OkHttp strips Authorization on a
        // cross-host redirect, but a manually-set Cookie /
        // token header rode along to whatever public host
        // the redirect named. Strip credential headers
        // whenever a hop leaves the origin they were minted
        // for (headersForTarget also covers port changes
        // and https -> http downgrades). Referer/User-Agent
        // stay, as CDNs require them cross-host.
        if (origin != null) {
            val headers = request.headers.toMultimap()
                .mapValues { it.value.joinToString(", ") }
            val kept = headersForTarget(
                headers, origin.url, request.url.toString()
            )
            if (kept.size != headers.size) {
                val builder = request.newBuilder()
                headers.keys.forEach { name ->
                    if (name !in kept) builder.removeHeader(name)
                }
                return chain.proceed(builder.build())
            }
        }
        return chain.proceed(request)
    }
}
