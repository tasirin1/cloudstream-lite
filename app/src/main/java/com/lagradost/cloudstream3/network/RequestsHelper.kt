package com.lagradost.cloudstream3.network

import android.content.Context
import android.os.Build
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.InternalAPI
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.network.BoundedBodyInterceptor
import com.lagradost.cloudstream3.network.PublicRedirectGuardInterceptor
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.nicehttp.Requests
import com.lagradost.nicehttp.ignoreAllSSLErrors
import okhttp3.Cache
import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.io.File
import java.security.Security

/**
 * Fork fix: do not install the bundled Conscrypt provider on
 * Android < 7 (API 24). On the ZTE B860H (Android 6.0.1) the
 * BoringSSL inside Conscrypt aborts the whole process with SIGABRT
 * the first time its SecureRandom seeds itself (CRYPTO_once ->
 * RAND_bytes -> abort), as proven by 10/10 tombstones taken from
 * the device. A native abort cannot be caught by safe{} or by any
 * Java exception handler, and it killed the app right after the
 * splash logo on every launch. Older devices fall back to the
 * platform TLS provider, which still offers TLS 1.2 + SNI.
 */
private fun installConscryptProvider() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        safe { Security.insertProviderAt(Conscrypt.newProvider(), 1) }
    }
}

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

/** Only use ignoreSSL if you know what you are doing*/
fun buildDefaultClient(context: Context, ignoreSSL: Boolean = false): OkHttpClient {
    val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
    val dns = settingsManager.getInt(context.getString(R.string.dns_key), 0)
    // Audit-24 #7: each configuration gets its OWN cache
    // directory. app (secure) and insecureApp are always built
    // together, so sharing one http_cache journal between two
    // live DiskLruCaches remained, and insecure responses could
    // be served to the secure client.
    val cacheDir = File(context.cacheDir, "http_cache_${ignoreSSL}_$dns")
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

    installConscryptProvider()

    val baseClient = OkHttpClient.Builder()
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
            }
        }
        .cache(
            // Note that you need to add a ResponseInterceptor to make this 100% active.
            // The server response dictates if and when stuff should be cached.
            Cache(
                directory = cacheDir,
                maxSize = 25L * 1024L * 1024L // 25 MiB per config (Perf #6)
            )
        ).apply {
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

