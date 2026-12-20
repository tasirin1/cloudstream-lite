package com.lagradost.cloudstream3.ui.settings

import android.content.Context
import android.net.Uri
import android.view.LayoutInflater
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.os.ConfigurationCompat
import androidx.fragment.app.Fragment
import androidx.preference.PreferenceManager
import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.APIHolder.allProviders
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.AddRemoveSitesBinding
import com.lagradost.cloudstream3.databinding.AddSiteInputBinding
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showDialog
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showMultiDialog
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.UIHelper.dismissSafe
import com.lagradost.cloudstream3.utils.USER_PROVIDER_API
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import java.util.Locale
import com.lagradost.cloudstream3.app

// Change local language settings in the app.
fun getCurrentLocale(context: Context): String {
    val conf = context.resources.configuration
    return ConfigurationCompat.getLocales(conf).get(0)?.toLanguageTag() ?: "en"
}

/**
 * List of app supported languages.
 * Language code shall be a IETF BCP 47 conformant tag
 *
 * See locales on:
 * https://github.com/unicode-org/cldr-json/blob/main/cldr-json/cldr-core/availableLocales.json
 * https://www.iana.org/assignments/language-subtag-registry/language-subtag-registry
 * https://android.googlesource.com/platform/frameworks/base/+/android-16.0.0_r2/core/res/res/values/locale_config.xml
 * https://iso639-3.sil.org/code_tables/639/data/all
*/
// Audit-25 #5: only en/in resources ship (values + values-b+in);
// offering 62 languages left the UI in English while claiming
// otherwise. Keep the picker honest.
val appLanguages = arrayListOf(
    Pair("Bahasa Indonesia", "in"),
    Pair("English", "en"),
).sortedBy { it.first.lowercase(Locale.ROOT) }

/** Map a stored app_locale (possibly from the old 62-language
 * picker) to a shipped value: Indonesian variants -> "in",
 * everything else -> "en". */
fun normalizeAppLocale(tag: String?): String {
    val lang = tag?.trim()?.lowercase(Locale.ROOT)
        ?.replace('_', '-')?.substringBefore('-') ?: return "en"
    return if (lang == "in" || lang == "id") "in" else "en"
}

fun Pair<String, String>.nameNextToFlagEmoji(): String {
    // fallback to [A][A] -> [?] question mak flag
    val flag = SubtitleHelper.getFlagFromIso(this.second) ?: "\ud83c\udde6\ud83c\udde6"

    return "$flag\u00a0${this.first}" // \u00a0 non-breaking space
}

class SettingsGeneral {
    // Audit-14 #43: fragment body dead (navigation routes
    // to SettingsGeneral2); CustomSite + companion
    // (pickDownloadPath) are live.
    // Audit-15 #10: the Audit-14 #43 surgery dropped the
    // @OptIn/@Serializable annotations this class carried;
    // restored for scope honesty (persistence runs through
    // Jackson, so this is behaviour-neutral today, but the
    // class must not silently lose its declared contract).
    @OptIn(ExperimentalSerializationApi::class) // JsonNames is an experimental annotation for now
    @Serializable
    data class CustomSite(
        @JsonProperty("parentClassName") @JsonAlias("parentJavaClass")
        @SerialName("parentClassName") @JsonNames("parentJavaClass")
        val parentClassName: String, // ::class.simpleName
        @JsonProperty("name") @SerialName("name") val name: String,
        @JsonProperty("url") @SerialName("url") val url: String,
        @JsonProperty("lang") @SerialName("lang") val lang: String,
    )


    companion object {
        // Audit-27: a custom site URL becomes a provider
        // clone's mainUrl. Anything but a plain http(s) URL
        // with a host (no userinfo credentials, no other
        // schemes) is rejected — in the add dialog and when
        // a foreign backup tries to plant custom sites.
        fun isValidCustomSiteUrl(url: String): Boolean {
            val uri = runCatching { java.net.URI(url.trim()) }
                .getOrNull() ?: return false
            return (uri.scheme == "https" || uri.scheme == "http") &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null &&
                url.length <= 2048
        }

        fun Fragment.pickDownloadPath(uri: Uri?, path: String?) {
            if (uri == null) return

            val context = context ?: CloudStreamApp.context ?: return
            val visual = path ?: uri.toString()
            PreferenceManager.getDefaultSharedPreferences(context).edit {
                putString(getString(R.string.download_path_key), uri.toString())
                putString(context.getString(R.string.download_path_key_visual), visual)
            }
        }

        fun getCurrent(): MutableList<CustomSite> {
            return getKey<Array<CustomSite>>(USER_PROVIDER_API)?.toMutableList()
                ?: mutableListOf()
        }
        fun showAdd() {
            val providers = allProviders.distinctBy { it::class }.sortedBy { it.name }
            val context = activity
            context?.showDialog(
                providers.map { "${it.name} (${it.mainUrl})" },
                -1,
                context.getString(R.string.add_site_pref),
                true,
                {}) { selection ->
                val provider = providers.getOrNull(selection) ?: return@showDialog

                val binding : AddSiteInputBinding = AddSiteInputBinding.inflate(LayoutInflater.from(
                    context
                ),null,false)

                val builder =
                    AlertDialog.Builder(context, R.style.AlertDialogCustom)
                        .setView(binding.root)

                val dialog = builder.create()
                dialog.show()

                binding.text2.text = provider.name
                binding.applyBtt.setOnClickListener {
                    val name = binding.siteNameInput.text?.toString()
                    val url = binding.siteUrlInput.text?.toString()
                    val lang = binding.siteLangInput.text?.toString()
                    val realLang = if (lang.isNullOrBlank()) provider.lang else lang
                    val simpleName = provider::class.simpleName
                    if (url.isNullOrBlank() || name.isNullOrBlank() || simpleName == null) {
                        showToast(R.string.error_invalid_data, Toast.LENGTH_SHORT)
                        return@setOnClickListener
                    }
                    if (!isValidCustomSiteUrl(url)) {
                        showToast(R.string.error_invalid_url, Toast.LENGTH_SHORT)
                        return@setOnClickListener
                    }

                    val current = getCurrent()
                    val newSite = CustomSite(simpleName, name.trim(), url.trim(), realLang)
                    current.add(newSite)
                    setKey(USER_PROVIDER_API, current.toTypedArray())
                    // reload apis
                    MainActivity.afterPluginsLoadedEvent.invoke(false)

                    dialog.dismissSafe(activity)
                }
                binding.cancelBtt.setOnClickListener {
                    dialog.dismissSafe(activity)
                }
            }
        }

        fun showDelete() {
            val current = getCurrent()
            val context = activity
            context?.showMultiDialog(
                current.map { it.name },
                listOf(),
                context.getString(R.string.remove_site_pref),
                {}) { indexes ->
                // Audit-17 #12: remove by INDEX, not by
                // value — removeAll on a data class deleted
                // every identical copy, so removing one of
                // two duplicate custom sites removed both.
                indexes.sortedDescending().forEach { current.removeAt(it) }
                setKey(USER_PROVIDER_API, current.toTypedArray())
                // Audit-23 #60: deletion never reloaded the
                // provider list, so the site stayed usable
                // until restart (add already reloaded).
                MainActivity.afterPluginsLoadedEvent.invoke(false)
            }
        }

        fun showAddOrDelete() {
            val context = activity

            val binding : AddRemoveSitesBinding = AddRemoveSitesBinding.inflate(
                LayoutInflater.from(
                    context
                ),null,false)
            val builder =
                AlertDialog.Builder(context ?: return, R.style.AlertDialogCustom)
                    .setView(binding.root)

            val dialog = builder.create()
            dialog.show()

            binding.addSite.setOnClickListener {
                showAdd()
                dialog.dismissSafe(activity)
            }
            binding.removeSite.setOnClickListener {
                showDelete()
                dialog.dismissSafe(activity)
            }
        }
    }
}