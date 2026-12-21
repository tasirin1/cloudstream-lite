package com.lagradost.cloudstream4.viewmodels

import com.lagradost.cloudstream3.mvvm.safe

// Audit-5 #36: the AppUpdater interface that used to share this
// file was orphaned (no implementation, no usage anywhere) and
// was removed. DigestPair below is live — it carries the plugin
// digest from the repository manifest to ApkUpdater.

data class DigestPair(
    val algorithm: String,
    val digest: ByteArray,
) {
    companion object {
        // "sha256:XXXX" or "sha256-XXXX" -> "sha256", bytearray(XXXX)
        fun parse(digestPair: String?): DigestPair? {
            if (digestPair == null) return null

            // Audit-29 D#11: "SHA-256-<hex>" split on the
            // first '-' into algorithm "SHA" and a non-hex
            // remainder, so the standard spelling with a
            // dash separator never parsed. Match the known
            // algorithm names first, separator included.
            val known = Regex(
                "^\\s*(sha-?256|sha-?512|sha-?1|md5)\\s*[-:_]\\s*([0-9a-fA-F]+)\\s*$",
                RegexOption.IGNORE_CASE
            ).find(digestPair)
            var split = if (known != null) {
                listOf(known.groupValues[1], known.groupValues[2])
            } else {
                digestPair.split(":", limit = 2)
            }
            if (split.size != 2) {
                split = digestPair.split("-", limit = 2)
            }
            if (split.size != 2) {
                return null
            }

            // Audit-4 #5: tolerate sloppy whitespace around the
            // algorithm name or hex ("sha256 : ...") instead of
            // rejecting every plugin of that repository.
            val rawAlgorithm = split.getOrNull(0)?.trim() ?: return null
            // Audit-6 #7: normalize the spelling to the standard
            // MessageDigest name. Repositories write the same
            // algorithm as "sha256", "SHA-256" or "SHA256"; the
            // raw string used to flow through, so the load-time
            // anchor check (which compares against "sha256")
            // silently stored NO anchor for the "SHA-256"
            // spelling — the download verified, the stored
            // integrity check never happened.
            val digestAlgorithm = when (
                rawAlgorithm.replace("-", "").replace("_", "").lowercase()
            ) {
                "sha256" -> "SHA-256"
                "sha512" -> "SHA-512"
                "sha1" -> "SHA-1"
                "md5" -> "MD5"
                else -> rawAlgorithm
            }
            val digestByteArray = safe { split.getOrNull(1)?.trim()?.hexToByteArray() } ?: return null

            return DigestPair(digestAlgorithm, digestByteArray)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        val other = other as? DigestPair ?: return false

        if (algorithm != other.algorithm) return false
        if (!digest.contentEquals(other.digest)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = algorithm.hashCode()
        result = 31 * result + digest.contentHashCode()
        return result
    }
}
