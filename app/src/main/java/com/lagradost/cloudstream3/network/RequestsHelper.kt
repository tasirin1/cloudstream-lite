package com.lagradost.cloudstream3.network

import android.content.Context
import android.os.Build
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.InternalAPI
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.network.BoundedBodyInterceptor
import com.lagradost.cloudstream3.network.PublicRedirectGuardInterceptor
import com.lagradost.nicehttp.Requests
import com.lagradost.nicehttp.ignoreAllSSLErrors
import okhttp3.Cache
import okhttp3.OkHttpClient
import java.io.File

// Slim #1: no bundled Conscrypt provider. Its native library was
// already excluded from every variant, so installing it only ever
// failed silently; the platform TLS provider (TLS 1.2 + SNI on the
// API 23 STB, TLS 1.3 from API 29) plus the bundled Mozilla CA
// roots below cover modern chains on old and new devices alike.

// Backwards compatible constructor, mark as deprecated later
fun Requests.initClient(context: Context) {
    this.baseClient = buildDefaultClient(context)
}

/** Only use ignoreSSL if you know what you are doing*/
fun Requests.initClient(context: Context, ignoreSSL: Boolean = false) {
    this.baseClient = buildDefaultClient(context, ignoreSSL)
}


// Backwards compatible constructor, mark as deprecated later
fun buildDefaultClient(context: Context): OkHttpClient {
    return buildDefaultClient(context, false)
}

// Audit-23 #36: one process-wide client per (ignoreSSL, DNS
// choice, cache dir). Every buildDefaultClient call used to
// create a fresh OkHttpClient with a fresh DiskLruCache on
// the SAME http_cache directory — app, insecureApp, Coil,
// and the offline player all ran live caches over one
// journal (corruption risk), and every activity recreate /
// DNS change stacked another dispatcher and connection pool
// that was never shut down. Callers that need a variant use
// newBuilder(), which shares dispatcher/pool/cache safely.
private val defaultClients = mutableMapOf<String, OkHttpClient>()

// Audit-27 (Sedang): one shared Cache per ignoreSSL, not
// one 25 MiB cache per (ignoreSSL, DNS) configuration —
// trying a few DNS providers stacked up to 18 caches /
// 450 MiB of journals on the STB. Secure and insecure
// keep separate caches (Audit-24 #7: insecure responses
// must never be served to the secure client); DNS choice
// does not change what a cached response means.
private val defaultCaches = mutableMapOf<Boolean, Cache>()

/** Only use ignoreSSL if you know what you are doing*/
fun buildDefaultClient(context: Context, ignoreSSL: Boolean = false): OkHttpClient {
    val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
    val dns = settingsManager.getInt(context.getString(R.string.dns_key), 0)
    val cacheDir = File(context.cacheDir, "http_cache_$ignoreSSL")
    val key = "$ignoreSSL|$dns|${cacheDir.absolutePath}"
    // Build inside the lock: two racing builders each created
    // a Cache on the same directory before getOrPut.
    synchronized(defaultClients) {
        defaultClients[key]?.let { return it }
        return buildClientLocked(context, ignoreSSL, dns, cacheDir, key)
    }
}

@OptIn(InternalAPI::class)
private fun buildClientLocked(
    context: Context,
    ignoreSSL: Boolean,
    dns: Int,
    cacheDir: File,
    key: String,
): OkHttpClient {

    // Audit-27 (Sedang): drop pre-Audit-27 per-DNS cache
    // directories (http_cache_<ssl>_<dns>) once, off the
    // calling thread; no live client uses those names now.
    Thread {
        runCatching {
            context.cacheDir.listFiles()?.forEach { file ->
                if (file.isDirectory &&
                    file.name.startsWith("http_cache_") &&
                    file.name != "http_cache_true" &&
                    file.name != "http_cache_false"
                ) {
                    file.deleteRecursively()
                }
            }
        }
    }.apply { isDaemon = true }.start()

    val cache = defaultCaches.getOrPut(ignoreSSL) {
        Cache(
            directory = cacheDir,
            maxSize = 25L * 1024L * 1024L // 25 MiB shared (Perf #6)
        )
    }

    val baseClient = OkHttpClient.Builder()
        // Audit-27 (Sedang): explicit timeouts instead of
        // OkHttp's implicit 10 s defaults. No callTimeout
        // here — it would also bound player/download body
        // streaming on this shared client; document bodies
        // get their own total deadline in
        // BoundedBodyInterceptor.
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        // Audit-27 #3: per-hop SSRF guard — a public origin
        // may not redirect (GET or POST) into the LAN, while
        // deliberate LAN sources and public mirrors pass.
        .addInterceptor(PublicRedirectGuardInterceptor(networkPass = false))
        // Audit-27 #5: cap document-shaped bodies (extractor
        // pages) at 32 MiB after gzip decompression.
        .addInterceptor(BoundedBodyInterceptor())
        .addNetworkInterceptor(PublicRedirectGuardInterceptor(networkPass = true))
        .apply {
            if (ignoreSSL) {
                ignoreAllSSLErrors()
            } else {
                // STB Android 6 root store predates current
                // GitHub/jsdelivr chains (Trust anchor not
                // found, 2026-12-21). Trust system roots PLUS
                // the bundled Mozilla roots; verification and
                // hostname checks stay fully on.
                // Slim #11: the composite is lazy — building
                // the client (MainActivity.onCreate, main
                // thread) no longer parses the 186 KB PEM.
                // The bundle is parsed once, on a background
                // thread on old Android and otherwise only
                // when the system store rejects a chain; that
                // first fetch waits for the parse on its
                // network thread and is verified against the
                // bundle before it proceeds.
                val (factory, trustManager) =
                    lazyBundledTrustManager(context)
                sslSocketFactory(factory, trustManager)
            }
        }
        .cache(cache)
        .apply {
            when (dns) {
                1 -> addGoogleDns()
                2 -> addCloudFlareDns()
//                3 -> addOpenDns()
                4 -> addAdGuardDns()
                5 -> addDNSWatchDns()
                6 -> addQuad9Dns()
                7 -> addDnsSbDns()
                8 -> addCanadianShieldDns()
            }
        }
        // Needs to be build as otherwise the other builders will change this object
        .build()
    defaultClients[key] = baseClient
    return baseClient
}

// Composite trust manager: platform roots + bundled Mozilla
// roots (res/raw/cacert.pem). A chain is accepted when either
// store validates it; nothing is accepted blindly.
//
// Slim #11: parsing the bundle (~140 certs) used to run
// synchronously inside buildDefaultClient, i.e. on the main
// thread in MainActivity.onCreate, and again for every new
// client key (DNS change). It now runs at most once per
// process: prewarmed on a daemon thread on Android < 8
// (whose root store is the reason the bundle exists), and
// otherwise lazily on the first chain the system store
// rejects — on that fetch's network thread, before the
// fetch is allowed through. Modern devices whose system
// store validates everything never pay the parse at all.
// A parse failure is remembered and degrades to
// system-roots-only, exactly the previous runCatching
// fallback; hostname verification is untouched.
private val bundledCaLock = Any()

@Volatile
private var bundledTrustManagerCache:
    javax.net.ssl.X509TrustManager? = null

@Volatile
private var bundledCaParseFailed = false

@Volatile
private var bundledCaPrewarmStarted = false

private fun bundledTrustManagerOrNull(
    context: Context
): javax.net.ssl.X509TrustManager? {
    bundledTrustManagerCache?.let { return it }
    if (bundledCaParseFailed) return null
    return synchronized(bundledCaLock) {
        bundledTrustManagerCache?.let { return@synchronized it }
        if (bundledCaParseFailed) return@synchronized null
        val parsed = runCatching {
            parseBundledTrustManager(context.applicationContext)
        }.getOrNull()
        if (parsed == null) {
            bundledCaParseFailed = true
        } else {
            bundledTrustManagerCache = parsed
        }
        parsed
    }
}

private fun prewarmBundledCa(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) return
    synchronized(bundledCaLock) {
        if (bundledCaPrewarmStarted) return
        bundledCaPrewarmStarted = true
    }
    Thread {
        bundledTrustManagerOrNull(context.applicationContext)
    }.apply {
        isDaemon = true
        name = "bundled-ca-prewarm"
    }.start()
}

private fun systemTrustManager(): javax.net.ssl.X509TrustManager {
    val factory = javax.net.ssl.TrustManagerFactory.getInstance(
        javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()
    )
    factory.init(null as java.security.KeyStore?)
    return factory.trustManagers
        .filterIsInstance<javax.net.ssl.X509TrustManager>().first()
}

private fun lazyBundledTrustManager(
    context: Context
): Pair<javax.net.ssl.SSLSocketFactory, javax.net.ssl.X509TrustManager> {
    prewarmBundledCa(context)
    val system = systemTrustManager()
    val appContext = context.applicationContext
    val composite = object : javax.net.ssl.X509TrustManager {
        override fun checkClientTrusted(
            chain: Array<java.security.cert.X509Certificate>,
            authType: String
        ) = system.checkClientTrusted(chain, authType)

        override fun checkServerTrusted(
            chain: Array<java.security.cert.X509Certificate>,
            authType: String
        ) {
            try {
                system.checkServerTrusted(chain, authType)
            } catch (e: java.security.cert.CertificateException) {
                // First fetch that needs the bundle waits
                // for the one-time parse here (network
                // thread) and is verified against it; a
                // failed parse rethrows the system verdict.
                val bundled = bundledTrustManagerOrNull(appContext)
                    ?: throw e
                bundled.checkServerTrusted(chain, authType)
            }
        }

        // Non-blocking on purpose: OkHttp may read this
        // while building the client on the main thread.
        // Server verification above is authoritative and
        // loads the bundle on demand; this list only
        // feeds client-cert issuer hints (unused here).
        override fun getAcceptedIssuers():
            Array<java.security.cert.X509Certificate> =
            system.acceptedIssuers +
                (bundledTrustManagerCache?.acceptedIssuers
                    ?: emptyArray())
    }
    val sslContext = javax.net.ssl.SSLContext.getInstance("TLS")
    sslContext.init(null, arrayOf(composite), null)
    return sslContext.socketFactory to composite
}

private val pemNonBase64 = Regex("[^A-Za-z0-9+/=]")

private fun parseBundledTrustManager(
    context: Context
): javax.net.ssl.X509TrustManager {
    val keyStore = java.security.KeyStore.getInstance(
        java.security.KeyStore.getDefaultType()
    ).apply { load(null, null) }
    val certFactory =
        java.security.cert.CertificateFactory.getInstance("X.509")
    // Parse PEM manually: the Android 6 certificate factory
    // chokes on the comment lines between bundled certs and
    // the whole bundle silently failed to load (v4.9.46).
    val pem = context.resources.openRawResource(R.raw.cacert)
        .bufferedReader().use { it.readText() }
    var index = 0
    pem.split("-----BEGIN CERTIFICATE-----").drop(1).forEach { block ->
        val base64 = block.substringBefore("-----END CERTIFICATE-----")
            .replace(pemNonBase64, "")
        if (base64.isEmpty()) return@forEach
        runCatching {
            val der = android.util.Base64.decode(
                base64, android.util.Base64.DEFAULT
            )
            val cert = certFactory.generateCertificate(
                java.io.ByteArrayInputStream(der)
            )
            keyStore.setCertificateEntry("bundled-${index++}", cert)
        }
    }
    check(index > 50) { "Bundled CA roots failed to parse: $index" }
    val bundledFactory = javax.net.ssl.TrustManagerFactory.getInstance(
        javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()
    ).apply { init(keyStore) }
    return bundledFactory.trustManagers
        .filterIsInstance<javax.net.ssl.X509TrustManager>().first()
}
