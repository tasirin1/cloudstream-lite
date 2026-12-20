package com.lagradost.cloudstream3.plugins

import android.util.Log
import android.widget.Toast
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.CloudStreamApp.Companion.context
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.R
import java.security.MessageDigest
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.Coroutines.main
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

object VotingApi {
    private const val LOGKEY = "VotingApi"
    private const val API_DOMAIN = "https://api.countify.xyz"

    private fun transformUrl(url: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest("${url}#funny-salt".toByteArray())
            .fold("") { str, it -> str + "%02x".format(it) }

    suspend fun SitePlugin.getVotes(): Int = getVotes(url)
    fun SitePlugin.hasVoted(): Boolean = hasVoted(url)
    suspend fun SitePlugin.vote(): Int = vote(url)
    fun SitePlugin.canVote(): Boolean = canVote(this.url)

    // Audit-4 #35: this was a plain HashMap mutated from
    // coroutines on several threads (getVotes check-then-act is
    // not under voteLock) — concurrent HashMap writes can corrupt
    // or lose entries. ConcurrentHashMap makes each operation
    // safe; the remaining getVotes race can only cause a
    // duplicate idempotent fetch.
    // Audit-26 #75: cache entries expire (votes never
    // refreshed for the process lifetime) and a failed fetch
    // is not cached as a real 0.
    private val votesCache =
        java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()
    private const val VOTES_TTL_MS = 15 * 60 * 1000L

    private suspend fun readVote(pluginUrl: String): Int? {
        val id = transformUrl(pluginUrl)
        val url = "$API_DOMAIN/get-total/$id"
        Log.d(LOGKEY, "Requesting GET: $url")
        return app.get(url).parsedSafe<CountifyResult>()?.count
            ?.coerceAtLeast(0)
    }

    private suspend fun writeVote(pluginUrl: String): Boolean {
        val id = transformUrl(pluginUrl)
        val url = "$API_DOMAIN/increment/$id"
        Log.d(LOGKEY, "Requesting POST: $url")
        return app.post(url, emptyMap<String, String>())
            .parsedSafe<CountifyResult>()?.count != null
    }

    suspend fun getVotes(pluginUrl: String): Int {
        votesCache[pluginUrl]?.let { (at, count) ->
            if (System.currentTimeMillis() - at <= VOTES_TTL_MS) {
                return count
            }
        }
        val fresh = readVote(pluginUrl)
            ?: return votesCache[pluginUrl]?.second ?: 0
        votesCache[pluginUrl] = System.currentTimeMillis() to fresh
        return fresh
    }

    fun hasVoted(pluginUrl: String): Boolean =
        getKey<Boolean>("cs3-votes/${transformUrl(pluginUrl)}") ?: false

    fun canVote(pluginUrl: String): Boolean =
        PluginManager.hasPluginUrl(pluginUrl)

    private val voteLock = Mutex()

    suspend fun vote(pluginUrl: String): Int {
        voteLock.withLock {
            if (!canVote(pluginUrl)) {
                main {
                    Toast.makeText(
                        context,
                        R.string.extension_install_first,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return getVotes(pluginUrl)
            }

            if (hasVoted(pluginUrl)) {
                main {
                    Toast.makeText(
                        context,
                        R.string.already_voted,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return getVotes(pluginUrl)
            }

            if (writeVote(pluginUrl)) {
                setKey("cs3-votes/${transformUrl(pluginUrl)}", true)
                votesCache[pluginUrl] = System.currentTimeMillis() to
                    ((votesCache[pluginUrl]?.second ?: 0) + 1)
            }

            return getVotes(pluginUrl)
        }
    }

    @Serializable
    private data class CountifyResult(
        @JsonProperty("id") @SerialName("id") val id: String? = null,
        @JsonProperty("count") @SerialName("count") val count: Int? = null,
    )
}
