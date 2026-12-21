package com.lagradost.cloudstream3.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.webkit.*
import com.lagradost.api.Log
import com.lagradost.api.getContext
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.helper.headersForTarget
import com.lagradost.cloudstream3.extractors.helper.isPublicHttpUrl
import com.lagradost.cloudstream3.mvvm.debugException
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.utils.Coroutines.atomicListOf
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.Coroutines.mainWork
import com.lagradost.cloudstream3.utils.Coroutines.runOnMainThread
import com.lagradost.nicehttp.requestCreator
import io.ktor.http.Url
import io.ktor.http.decodeURLPart
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * When used as Interceptor additionalUrls cannot be returned, use WebViewResolver(...).resolveUsingWebView(...)
 * @param interceptUrl will stop the WebView when reaching this url.
 * @param additionalUrls this will make resolveUsingWebView also return all other requests matching the list of Regex.
 * @param userAgent if null then will use the default user agent
 * @param useOkhttp will try to use the okhttp client as much as possible, but this might cause some requests to fail. Disable for cloudflare.
 * @param script pass custom js to execute
 * @param scriptCallback will be called with the result from custom js
 * @param timeout close webview after timeout
 * */
actual class WebViewResolver actual constructor(
    val interceptUrl: Regex,
    val additionalUrls: List<Regex>,
    val userAgent: String?,
    val useOkhttp: Boolean,
    val script: String?,
    val scriptCallback: ((String) -> Unit)?,
    val timeout: Long
) :
    Interceptor {

    actual companion object {
        actual var webViewUserAgent: String? = null
        // Perf #4: internal extractors already pass 15s;
        // the 60s default only let plugin WebViews hang a
        // weak STB for a full minute. 30s is ample.
        actual val DEFAULT_TIMEOUT = 30_000L
        private const val TAG = "WebViewResolver"

        @JvmName("getWebViewUserAgent1")
        fun getWebViewUserAgent(): String? {
            return webViewUserAgent ?: (getContext() as? Context)?.let { ctx ->
                runBlocking {
                    mainWork {
                        WebView(ctx).settings.userAgentString.also { userAgent ->
                            webViewUserAgent = userAgent
                        }
                    }
                }
            }
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        return runBlocking {
            val fixedRequest = resolveUsingWebView(request).first
            return@runBlocking chain.proceed(fixedRequest ?: request)
        }
    }

    actual suspend fun resolveUsingWebView(
        url: String,
        referer: String?,
        method: String,
        requestCallBack: (Request) -> Boolean,
    ): Pair<Request?, List<Request>> =
        resolveUsingWebView(url, referer, emptyMap(), method, requestCallBack)

    actual suspend fun resolveUsingWebView(
        url: String,
        referer: String?,
        headers: Map<String, String>,
        method: String,
        requestCallBack: (Request) -> Boolean,
    ): Pair<Request?, List<Request>> {
        return try {
            resolveUsingWebView(
                requestCreator(method, url, referer = referer, headers = headers), requestCallBack
            )
        } catch (e: java.lang.IllegalArgumentException) {
            logError(e)
            debugException { "ILLEGAL URL IN resolveUsingWebView!" }
            return null to emptyList()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    actual suspend fun resolveUsingWebView(
        request: Request,
        requestCallBack: (Request) -> Boolean
    ): Pair<Request?, List<Request>> {
        val url = request.url.toString()
        val headers = request.headers
        // Audit-27 #4: a public page resolved in this
        // WebView could load subresources (or navigate, or
        // hand back an intercept match) pointing into the
        // device LAN — the WebView itself and the manual
        // OkHttp replay both fetched them. When the origin
        // is public, every network request it spawns must
        // stay public; a deliberately LAN-hosted origin
        // keeps its LAN access. data:/blob:/about: never
        // touch the network and stay allowed.
        val originIsPublic = isPublicHttpUrl(url)
        fun blockedAsLan(webViewUrl: String): Boolean {
            if (!originIsPublic) return false
            val lower = webViewUrl.lowercase()
            if (lower.startsWith("data:") || lower.startsWith("blob:") ||
                lower.startsWith("about:")
            ) return false
            return !isPublicHttpUrl(webViewUrl)
        }
        Log.i(TAG, "Initial web-view request") // Audit-24 #23: URL may carry tokens
        var webView: WebView? = null
        // Extra assurance it exits as it should.
        val shouldExit = java.util.concurrent.atomic.AtomicBoolean(false)

        fun destroyWebView() {
            main {
                webView?.stopLoading()
                webView?.destroy()
                webView = null
                shouldExit.set(true)
                Log.i(TAG, "Destroyed webview")
            }
        }

        val fixedRequest = java.util.concurrent.atomic.AtomicReference<Request?>(null)
        val extraRequestList = atomicListOf<Request>()

        main {
            try {
                webView = WebView(
                    (getContext() as? Context)
                        ?: throw RuntimeException("No base context in WebViewResolver")
                ).apply {
                    // Bare minimum to bypass captcha
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true

                    webViewUserAgent = settings.userAgentString
                    // Don't set user agent, setting user agent will make cloudflare break.
                    if (userAgent != null) {
                        settings.userAgentString = userAgent
                    }
                    // Blocks unnecessary images, remove if captcha fucks.
//                    settings.blockNetworkImage = true
                }

                webView?.webViewClient = object : WebViewClient() {

                    // Audit-28 (Sedang): WebSocket handshakes
                    // bypass shouldInterceptRequest entirely,
                    // so a public page could open ws:// to
                    // the LAN (router/STB services) despite
                    // the veto above. Wrap the constructor
                    // with the same public-host rule. This
                    // is defence in depth, not a hard wall:
                    // a script that captured the original
                    // constructor before injection, or runs
                    // in a subframe that loads first, can
                    // still reach it — there is no WebView
                    // API to disable WebSockets outright.
                    private fun injectWebSocketGuard(view: WebView?) {
                        if (!originIsPublic || view == null) return
                        view.evaluateJavascript(
                            "(function(){if(window.__csWsGuard)return;" +
                            "window.__csWsGuard=true;" +
                            "var Orig=window.WebSocket;" +
                            // Audit-29 #C4: URL.hostname wraps IPv6 in
                            // brackets and normalizes embedded IPv4 to
                            // hex ([::ffff:7f00:1]), so the old prefix
                            // checks ('::1', /^fe[89ab]/) never matched
                            // and every IPv6 literal passed. Unwrap,
                            // expand to hextets, and apply the same
                            // ranges as isPublicHttpUrl.
                            "function pub4(a,b){return !(a===0||a===10||a===127||a>=224||" +
                            "(a===169&&b===254)||(a===172&&b>=16&&b<=31)||" +
                            "(a===192&&(b===168||b===0))||(a===100&&b>=64&&b<=127)||" +
                            "(a===198&&(b===18||b===19||b===51))||(a===203&&b===0));}" +
                            "function v6(h){var p=h.split('::');if(p.length>2)return null;" +
                            "function side(s){return s?s.split(':').map(function(x){" +
                            "return parseInt(x,16);}):[];}var l=side(p[0])," +
                            "r=p.length>1?side(p[1]):null;" +
                            "if(r===null)return l.length===8?l:null;" +
                            "var m=8-l.length-r.length;if(m<1)return null;var z=[];" +
                            "for(var i=0;i<m;i++)z.push(0);return l.concat(z,r);}" +
                            "function blocked(u){try{" +
                            "var url=new URL(u,location.href);" +
                            "var h=url.hostname.toLowerCase().replace(/\\.\$/,'');" +
                            "if(h.charAt(0)==='[')h=h.slice(1,-1);" +
                            "if(!h)return true;" +
                            "if(h==='localhost'||h.endsWith('.localhost')||" +
                            "h.endsWith('.local')||h.endsWith('.lan')||" +
                            "h.endsWith('.home')||h.endsWith('.internal')||" +
                            "h.endsWith('.intranet')||h.endsWith('.corp'))return true;" +
                            "if(h.indexOf('.')<0&&h.indexOf(':')<0)return true;" +
                            "var m=h.match(/^(\\d+)\\.(\\d+)\\.(\\d+)\\.(\\d+)\$/);" +
                            "if(m)return !pub4(+m[1],+m[2]);" +
                            "if(h.indexOf(':')>=0){var g=v6(h);" +
                            "if(!g||g.some(function(x){return isNaN(x)||x<0||x>65535;}))" +
                            "return true;var f=g[0];" +
                            "if((f>=0xfe80&&f<=0xfebf)||(f>=0xfc00&&f<=0xfdff)||" +
                            "f>=0xff00||(f>=0xfec0&&f<=0xfeff))return true;" +
                            "if(f===0x2001&&(g[1]===0xdb8||g[1]===0||g[1]===2))return true;" +
                            "if(f===0x100&&g[1]===0&&g[2]===0&&g[3]===0)return true;" +
                            "if(f===0x3fff&&g[1]<0x1000)return true;" +
                            "if(f===0x5f00||f===0x2002)return true;" +
                            "if(f===0x64&&g[1]===0xff9b&&g[2]===1)return true;" +
                            "function zero(n){for(var i=0;i<n;i++)" +
                            "if(g[i]!==0)return false;return true;}" +
                            "if(zero(6))return true;" +
                            "if((zero(5)&&g[5]===0xffff)||" +
                            "(zero(4)&&g[4]===0xffff&&g[5]===0)||" +
                            "(f===0x64&&g[1]===0xff9b&&g[2]===0&&g[3]===0&&" +
                            "g[4]===0&&g[5]===0))return !pub4(g[6]>>8,g[6]&255);}" +
                            "return false;}catch(e){return true;}}" +
                            "function Guarded(url,protocols){" +
                            "if(blocked(url))throw new DOMException(" +
                            "'WebSocket to non-public host blocked','SecurityError');" +
                            "return protocols===undefined?" +
                            "new Orig(url):new Orig(url,protocols);}" +
                            "Guarded.prototype=Orig.prototype;" +
                            "Guarded.CONNECTING=Orig.CONNECTING;" +
                            "Guarded.OPEN=Orig.OPEN;" +
                            "Guarded.CLOSING=Orig.CLOSING;" +
                            "Guarded.CLOSED=Orig.CLOSED;" +
                            "window.WebSocket=Guarded;})()",
                            null
                        )
                    }

                    override fun onPageStarted(
                        view: WebView?,
                        url: String?,
                        favicon: android.graphics.Bitmap?
                    ) {
                        super.onPageStarted(view, url, favicon)
                        injectWebSocketGuard(view)
                    }

                    override fun onPageFinished(
                        view: WebView?,
                        url: String?
                    ) {
                        super.onPageFinished(view, url)
                        injectWebSocketGuard(view)
                    }

                    // Audit-28 (Sedang): navigations and
                    // client redirects do not reliably pass
                    // through shouldInterceptRequest on
                    // every WebView version; veto a
                    // public-to-LAN navigation here too.
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val target = request?.url?.toString()
                        if (target != null && blockedAsLan(target)) {
                            Log.i(TAG, "Blocked non-public WebView navigation from public origin")
                            return true
                        }
                        return false
                    }

                    @Deprecated("Deprecated in Java")
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        url: String?
                    ): Boolean {
                        if (url != null && blockedAsLan(url)) {
                            Log.i(TAG, "Blocked non-public WebView navigation from public origin")
                            return true
                        }
                        return false
                    }

                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? = runBlocking {
                        val webViewUrl = request.url.toString()
                        Log.i(TAG, "Loading WebView host: ${request.url.host}")

                        // Audit-27 #4: see originIsPublic. This
                        // covers subresources, main-frame
                        // navigations/redirects, and prevents
                        // a LAN URL from ever becoming the
                        // intercept/additional match handed
                        // back to the player/downloader.
                        if (blockedAsLan(webViewUrl)) {
                            Log.i(TAG, "Blocked non-public WebView request from public origin")
                            return@runBlocking WebResourceResponse(
                                "text/plain",
                                null,
                                java.io.ByteArrayInputStream(ByteArray(0))
                            )
                        }

                        // Fork fix (audit #10): the resolver script only
                        // makes sense for the page itself; evaluating it
                        // for every sub-resource (images, XHR, fonts)
                        // multiplied main-thread work and callbacks.
                        if (script != null && request.isForMainFrame) {
                            runOnMainThread {
                                view.evaluateJavascript(script)
                                { scriptCallback?.invoke(it) }
                            }
                        }

                        if (interceptUrl.containsMatchIn(webViewUrl)) {
                            fixedRequest.set(request.toRequest()?.also {
                                requestCallBack(it)
                            })
                            Log.i(TAG, "Web-view request finished") // Audit-23 #61: URL may carry tokens
                            destroyWebView()
                            // Audit-29 C#18: returning null let
                            // the WebView fetch the intercepted
                            // URL itself (a media file could
                            // stream until destroy landed).
                            return@runBlocking WebResourceResponse(
                                "text/plain",
                                null,
                                java.io.ByteArrayInputStream(ByteArray(0))
                            )
                        }

                        if (additionalUrls.any { it.containsMatchIn(webViewUrl) }) {
                            request.toRequest()?.also {
                                if (requestCallBack(it)) destroyWebView()
                            }?.let {
                                // Audit-23 #61: unbounded growth on
                                // chatty pages.
                                extraRequestList.withLock {
                                    if (extraRequestList.size < 64) {
                                        extraRequestList.add(it)
                                    }
                                }
                            }
                        }

                        // Suppress image requests as we don't display them anywhere
                        // Less data, low chance of causing issues.
                        // blockNetworkImage also does this job but i will keep it for the future.
                        val blacklistedFiles = listOf(
                            ".jpg",
                            ".png",
                            ".webp",
                            ".mpg",
                            ".mpeg",
                            ".jpeg",
                            ".webm",
                            ".mp4",
                            ".mp3",
                            ".gifv",
                            ".flv",
                            ".asf",
                            ".mov",
                            ".mng",
                            ".mkv",
                            ".ogg",
                            ".avi",
                            ".wav",
                            ".woff2",
                            ".woff",
                            ".ttf",
                            ".css",
                            ".vtt",
                            ".srt",
                            ".ts",
                            ".gif",
                            // Warning, this might fuck some future sites, but it's used to make Sflix work.
                            "wss://"
                        )

                        /** NOTE!  request.requestHeaders is not perfect!
                         *  They don't contain all the headers the browser actually gives.
                         *  Overriding with okhttp might fuck up otherwise working requests,
                         *  e.g the recaptcha request.
                         * */
                        return@runBlocking try {
                            when {
                                blacklistedFiles.any { Url(webViewUrl).encodedPath.decodeURLPart().contains(it) } || webViewUrl.endsWith(
                                    "/favicon.ico"
                                ) -> WebResourceResponse(
                                    "image/png",
                                    null,
                                    null
                                )

                                webViewUrl.contains("recaptcha") || webViewUrl.contains("/cdn-cgi/") -> super.shouldInterceptRequest(
                                    view,
                                    request
                                )

                                // Audit-23 #39: only GET goes
                                // through OkHttp. WebResourceRequest
                                // does not expose the POST body, so
                                // replaying a POST sent an EMPTY
                                // body — login/captcha/token posts
                                // failed mysteriously. POST falls
                                // through to the WebView itself.
                                // Cookies are synced both ways:
                                // WebView's jar into the request,
                                // Set-Cookie back into the jar
                                // (intercepted responses do not
                                // update it by themselves).
                                useOkhttp && request.method == "GET" -> {
                                    // Audit-24 #9: follow redirects
                                    // manually. The manual Cookie
                                    // header rode OkHttp redirects
                                    // to other hosts (leak A->B),
                                    // and Set-Cookie was stored
                                    // under the START url instead
                                    // of the final one, while
                                    // intermediate Set-Cookie
                                    // headers were lost entirely.
                                    val cookieManager = CookieManager.getInstance()
                                    var currentUrl = webViewUrl
                                    var response: okhttp3.Response? = null
                                    var hops = 0
                                    while (true) {
                                        // Audit-29 C#18: only Cookie
                                        // was re-scoped per hop; the
                                        // page's other credential
                                        // headers rode every redirect
                                        // to any host.
                                        val requestHeaders =
                                            headersForTarget(
                                                request.requestHeaders,
                                                webViewUrl,
                                                currentUrl
                                            ).toMutableMap()
                                        requestHeaders.keys.removeAll {
                                            it.equals("Cookie", ignoreCase = true)
                                        }
                                        cookieManager.getCookie(currentUrl)?.let {
                                            requestHeaders["Cookie"] = it
                                        }
                                        val hop = app.get(
                                            currentUrl,
                                            headers = requestHeaders,
                                            allowRedirects = false,
                                        ).okhttpResponse
                                        hop.headers("Set-Cookie").forEach {
                                            cookieManager.setCookie(currentUrl, it)
                                        }
                                        val location = hop.header("Location")
                                        if (hop.code in 300..399 &&
                                            location != null && hops < 5
                                        ) {
                                            hop.close()
                                            // Audit-27 #4: RFC 3986
                                            // resolution (the old
                                            // string surgery broke
                                            // ../, ?query and forced
                                            // https on //host), then
                                            // the same LAN veto as
                                            // every other hop. The
                                            // shared client's guard
                                            // (#3) is the backstop;
                                            // this keeps the cookie
                                            // jar from being primed
                                            // for a LAN host either.
                                            currentUrl =
                                                com.lagradost.cloudstream3.utils.HlsPlaylistParser.UrlUtil
                                                    .resolveToUrl(currentUrl, location)
                                                    .toString()
                                            if (blockedAsLan(currentUrl)) {
                                                throw java.io.IOException(
                                                    "WebView redirect to non-public host blocked"
                                                )
                                            }
                                            hops++
                                        } else {
                                            response = hop
                                            break
                                        }
                                    }
                                    cookieManager.flush()
                                    response!!.toWebResourceResponse()
                                }

                                else -> super.shouldInterceptRequest(
                                    view,
                                    request
                                )
                            }
                        } catch (_: Exception) {
                            null
                        }
                    }

                    @SuppressLint("WebViewClientOnReceivedSslError")
                    override fun onReceivedSslError(
                        view: WebView?,
                        handler: SslErrorHandler?,
                        error: SslError?
                    ) {
                        // Fork fix (audit #3): do not ignore every SSL
                        // error. Only tolerate expiry/date/untrusted-chain
                        // issues on the target host itself (the sketchy
                        // sites this resolver exists for). A certificate
                        // for the WRONG host, or any error on another
                        // host, aborts the resolve instead of trusting
                        // whatever a network attacker served.
                        val targetHost = runCatching { java.net.URI(url).host }.getOrNull()
                        val errorHost = error?.url?.let {
                            runCatching { java.net.URI(it).host }.getOrNull()
                        }
                        // Audit sesi 15 #5: SslError is a SET of errors;
                        // primaryError is only the highest-ranked one, so
                        // a wrong-host self-signed cert (UNTRUSTED +
                        // IDMISMATCH) used to slip through. Every present
                        // error must be tolerable, and a host mismatch or
                        // an invalid cert always aborts.
                        val tolerable = error != null && errorHost != null &&
                            errorHost == targetHost &&
                            (error.hasError(SslError.SSL_EXPIRED) ||
                                error.hasError(SslError.SSL_NOTYETVALID) ||
                                error.hasError(SslError.SSL_DATE_INVALID) ||
                                error.hasError(SslError.SSL_UNTRUSTED)) &&
                            !error.hasError(SslError.SSL_IDMISMATCH) &&
                            !error.hasError(SslError.SSL_INVALID)
                        if (tolerable) handler?.proceed() else handler?.cancel()
                    }
                }
                webView?.loadUrl(url, headers.toMap())
            } catch (e: Exception) {
                logError(e)
            }
        }

        try {
            var loop = 0
            // Timeouts after this amount, 60s
            val totalTime = timeout

            val delayTime = 100L

            // A bit sloppy, but couldn't find a better way
            while (loop < totalTime / delayTime && !shouldExit.get()) {
                fixedRequest.get()?.let { fixed ->
                    return fixed to extraRequestList.withLock { extraRequestList.toList() }
                }
                delay(delayTime)
                loop += 1
            }

            Log.i(TAG, "Web-view timeout after ${totalTime / 1000}s")
            return fixedRequest.get() to extraRequestList.withLock { extraRequestList.toList() }
        } finally {
            // Audit sesi 15 #21: a cancelled caller exits through
            // delay()'s CancellationException; without this the
            // WebView was never destroyed and kept loading pages for
            // the rest of the process lifetime.
            destroyWebView()
        }
    }
}

fun WebResourceRequest.toRequest(): Request? {
    val webViewUrl = this.url.toString()

    // If invalid url then it can crash with
    // java.lang.IllegalArgumentException: Expected URL scheme 'http' or 'https' but was 'data'
    // At Request.Builder().url(addParamsToUrl(url, params))
    return safe {
        requestCreator(
            this.method,
            webViewUrl,
            this.requestHeaders,
        )
    }
}

fun Response.toWebResourceResponse(): WebResourceResponse {
    val contentTypeValue = this.header("Content-Type")
    // 1. contentType. 2. charset
    val typeRegex = Regex("""(.*);(?:.*charset=(.*)(?:|;)|)""")
    val found = contentTypeValue?.let { typeRegex.find(it) }
    val contentType = found?.groupValues?.getOrNull(1)?.ifBlank { null }
        ?: contentTypeValue ?: "application/octet-stream"
    val charset = found?.groupValues?.getOrNull(2)?.ifBlank { null }
    // Audit-23 #39: preserve status and headers. Every
    // intercepted response used to look like a bare 200 with
    // no headers, so pages could not see 403/404/redirect
    // semantics or cache/CORS headers. Content-Encoding and
    // Content-Length are dropped: OkHttp may have already
    // decompressed the body, so both can lie.
    val headers = this.headers.toMap().filterKeys {
        !it.equals("Content-Encoding", ignoreCase = true) &&
            !it.equals("Content-Length", ignoreCase = true)
    }
    return WebResourceResponse(
        contentType,
        charset,
        this.code,
        this.message.ifBlank { if (this.code in 200..299) "OK" else "Error" },
        headers,
        this.body.byteStream()
    )
}
