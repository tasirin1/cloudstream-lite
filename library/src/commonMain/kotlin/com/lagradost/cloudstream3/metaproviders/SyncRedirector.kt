package com.lagradost.cloudstream3.metaproviders

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.mvvm.safeAsync
import com.lagradost.cloudstream3.syncproviders.SyncIdName

object SyncRedirector {
    private val syncIds =
        listOf(
            // Audit-29 C#12: anchor the host so
            // evilmyanimelist.net / myanimelist.net.evil
            // do not match, and capture only the id.
            SyncIdName.MyAnimeList to Regex(
                """(?:^|//)(?:www\.)?myanimelist\.net/anime/(\d+)(?:[/?#]|$)"""
            ),
            SyncIdName.Anilist to Regex(
                """(?:^|//)(?:www\.)?anilist\.co/anime/(\d+)(?:[/?#]|$)"""
            )
        )

    suspend fun redirect(
        url: String,
        providerApi: MainAPI
    ): String {
        // Deprecated since providers should do this instead!

        // Tries built in ID -> ProviderUrl
        

        // Tries provider solution
        // This goes through all sync ids and finds supported id by said provider
        return syncIds.firstNotNullOfOrNull { (syncName, syncRegex) ->
            if (providerApi.supportedSyncNames.contains(syncName)) {
                // Audit-29 C#12: .value is the whole match
                // ("myanimelist.net/anime/123"); getLoadUrl
                // expects the bare id ("123").
                syncRegex.find(url)?.groupValues?.getOrNull(1)?.let {
                    safeAsync {
                        providerApi.getLoadUrl(syncName, it)
                    }
                }
            } else null
        } ?: url
    }
}