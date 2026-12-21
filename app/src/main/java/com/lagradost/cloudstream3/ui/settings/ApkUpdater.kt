package com.lagradost.cloudstream3.ui.settings

import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.plugins.RepositoryManager.MAX_PLUGIN_FILE_SIZE_BYTES
import com.lagradost.cloudstream4.viewmodels.DigestPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestException
import java.security.MessageDigest

// Audit-4 #31: this object used to also be the app self-update
// installer (update() implementing the shared AppUpdater
// interface, packageInstallerDownloader, legacyDownloader,
// openApk, clearOldFiles). That path has had no caller since
// the Compose updater was removed in Audit-3 #24 — the fork
// never installs APKs of itself; only the plugin-download
// helpers below (transfer/isFileDigest/calculateDigest, used by
// AndroidRepositoryManager) are alive, so the dead install path
// (~150 lines) is deleted and the AppUpdater supertype dropped.
object ApkUpdater {
    /**
     * Write the "readStream" to the "writeStream", while notifying the "downloadProgress" and
     * calculating the digest
     *
     * ------------------------------------------------------------------------------------------
     *
     * throws a DigestException if a digest was provided but cannot be verified: the algorithm
     * is unknown to MessageDigest, computing it fails, or the computed digest mismatches
     *
     * throws a CancellationException if canceled, but may not be "instant" if the read is blocking
     *
     * throws IOException and similar for reading
     *
     * ------------------------------------------------------------------------------------------
     *
     * Policy (Audit-3 #2; this KDoc reconciled with the code in Audit-4 #5): a provided digest
     * that cannot be verified FAILS the transfer. This deliberately retires the old "ignore
     * digest failures" policy — the algorithm name comes from the repository itself, so
     * ignoring an unknown one would let any repository (or a MITM on a cleartext URL) bypass
     * verification entirely just by naming a bogus algorithm. A repository that provides no
     * digest at all is still accepted for backwards compatibility; then nothing is verified,
     * which is the repository's explicit choice, not a silent fallback.
     * */
    @Throws
    suspend fun transfer(
        writeStream: OutputStream,
        readStream: InputStream,
        length: Long?,
        downloadProgress: (Long, Long?) -> Unit,
        digest: DigestPair?,
    ) = withContext(Dispatchers.IO) {
        val md = digest?.algorithm?.let { digestAlgorithm ->
            safe {
                MessageDigest.getInstance(digestAlgorithm)
            }
        }

        // Audit-3 #2: a digest was provided but its algorithm is
        // unknown to MessageDigest -> fail loudly instead of
        // transferring the file with no verification at all.
        if (digest != null && md == null) {
            throw DigestException("Unsupported digest algorithm: ${digest.algorithm}")
        }

        // Audit-6 #7: a digest with a collision-broken algorithm
        // (MD5, SHA-1) is not verification — anyone can forge a
        // matching file. Fail closed, per the policy in the KDoc
        // above, instead of stamping the transfer "verified".
        // Audit-29 D#25: "SHA1"/"sha_1" spellings bypassed
        // the weak check here (isFileDigest already covered
        // SHA1); normalize before comparing.
        if (digest != null &&
            digest.algorithm.replace("-", "").replace("_", "")
                .lowercase() in setOf("md5", "sha1")
        ) {
            throw DigestException("Weak digest algorithm: ${digest.algorithm}")
        }

        val context = currentCoroutineContext()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var read: Int
        var transferred: Long = 0
        // Audit-27: without a digest, the declared size is
        // the only integrity signal left — advisory cannot
        // mean unbounded (a list declaring 100 KB could
        // stream 99 MB unverified). Allow generous stale-list
        // growth, not orders of magnitude. With a digest the
        // exact check below protects, ceiling only.
        val advisoryLimit = if (digest == null && length != null && length > 0) {
            minOf(
                MAX_PLUGIN_FILE_SIZE_BYTES,
                maxOf(length + 1_000_000L, length * 3 / 2)
            )
        } else {
            MAX_PLUGIN_FILE_SIZE_BYTES
        }
        // Audit-27: progress throttle — the callback drives
        // Compose updateState; firing every 8 KB buffer
        // recomposed the extensions screen thousands of
        // times per plugin.
        var lastProgressBytes = 0L
        var lastProgressAt = 0L
        while ((readStream.read(buffer, 0, DEFAULT_BUFFER_SIZE)
                .also { read = it }) >= 0
        ) {
            writeStream.write(buffer, 0, read)

            // Audit-4 #5: not wrapped in safe{} — if a provided
            // digest cannot be computed, the transfer must fail
            // (see the KDoc policy above), not pass unverified.
            md?.update(buffer, 0, read)

            transferred += read.toLong()
            // Audit-4 #8: enforce an absolute ceiling while
            // copying, so a repository cannot stream unbounded
            // data into the cache dir and fill device storage.
            // The manifest's declared size is NOT enforced as an
            // exact limit: the plugin list on screen can be a
            // stale cached copy while the file at the URL is a
            // newer, slightly larger build (observed live:
            // list said v191/112 KB, file was v193/114643 bytes
            // and every install was rejected). Integrity is the
            // digest check below plus the ceiling here — the
            // same policy as the legacy downloadPluginToFile
            // path. Declared size still drives progress and the
            // truncated-stream check after the loop.
            if (transferred > advisoryLimit) {
                throw IOException(
                    "Plugin download exceeded its size limit ($transferred bytes)"
                )
            }
            val now = System.currentTimeMillis()
            if (transferred - lastProgressBytes >= 256 * 1024 ||
                now - lastProgressAt >= 100
            ) {
                lastProgressBytes = transferred
                lastProgressAt = now
                downloadProgress(transferred, length)
            }
            context.ensureActive()
        }
        writeStream.flush()
        downloadProgress(transferred, length)

        // Audit-6 #28: only EXCEEDING the declared length was
        // checked. A stream that ends early (cut-off chunked
        // response, server closing mid-file) completed as
        // "success" whenever there was no digest to catch it —
        // and the partial file was then installed in place of
        // the working plugin.
        if (length != null && transferred < length) {
            throw IOException(
                "Plugin download incomplete ($transferred of $length bytes)"
            )
        }

        // Audit-4 #5: same fail-closed policy as the KDoc above;
        // a throwing digest() aborts the transfer.
        val check = md?.digest()
        if (check != null && !check.contentEquals(digest?.digest)) {
            throw DigestException("Mismatched digest on transfer ${digest?.algorithm} : ${check.toHexString()} / ${digest?.digest?.toHexString()}")
        }
    }

    /**
     * Returns true if we have a non-null digest that matches a digest on the specified existing file
     * */
    suspend fun isFileDigest(file: File, digest: DigestPair?): Boolean {
        if (digest == null) {
            return false
        }
        // Audit-23 #53: MD5/SHA-1 matches are not verification
        // (transfer() already rejects them); accepting one
        // here skipped the download AND cleared the load-time
        // anchor for a forgeable match.
        if (digest.algorithm.replace("-", "").replace("_", "")
                .lowercase() in setOf("md5", "sha1")
        ) {
            return false
        }
        try {
            // Audit-5 #31: calculateDigest never closes the
            // stream it is given, so the FileInputStream created
            // here leaked on every call (once per plugin load).
            val fileDigest = file.inputStream().use { stream ->
                calculateDigest(
                    digestAlgorithm = digest.algorithm,
                    readStream = stream
                )
            }
            return fileDigest != null && digest.digest.contentEquals(fileDigest)
        } catch (_: Throwable) {
            // File not found/security/read issues, not very useful errors
        }
        return false
    }

    /**
     * Calculates the digest of a stream with the specified algorithm, use transfer instead if
     * you already download something.
     *
     * Will throw read errors
     * Will return null if the algorithm is null or does not exist/has some error
     * */
    @Throws
    suspend fun calculateDigest(digestAlgorithm: String?, readStream: InputStream) =
        withContext(Dispatchers.IO) {
            if (digestAlgorithm == null) return@withContext null

            val md =
                safe {
                    MessageDigest.getInstance(digestAlgorithm)
                } ?: return@withContext null

            val context = currentCoroutineContext()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var read: Int
            while ((readStream.read(buffer, 0, DEFAULT_BUFFER_SIZE)
                    .also { read = it }) >= 0
            ) {
                try {
                    md.update(buffer, 0, read)
                } catch (_: Throwable) {
                    return@withContext null
                }
                context.ensureActive()
            }
            return@withContext safe { md.digest() }
        }
}
