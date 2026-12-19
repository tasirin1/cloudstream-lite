package com.lagradost.cloudstream3.ui

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.fragment.app.FragmentActivity
import androidx.navigation.fragment.findNavController
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.databinding.FragmentWebviewBinding
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.AppContextUtils.loadRepository

class WebviewFragment : BaseFragment<FragmentWebviewBinding>(
    BaseFragment.BindingCreator.Inflate(FragmentWebviewBinding::inflate)
) {

    override fun fixLayout(view: View) = Unit

    // Audit-23 #40: the RepoApi bridge is bound to the origin
    // the user actually opened. addJavascriptInterface exposes
    // the object to every frame of every page the WebView
    // visits, so any redirect target or ad iframe could call
    // installRepo and flood confirmation dialogs. The bridge
    // is removed as soon as the main frame leaves the initial
    // host and restored if it returns; RepoApi itself also
    // rate-limits and de-duplicates calls (a same-origin
    // iframe can still reach it while the page is shown).
    private var initialHost: String? = null
    private var initialPort: Int = -1
    private var repoApi: RepoApi? = null

    override fun onBindingCreated(binding: FragmentWebviewBinding) {
        val url = arguments?.getString(WEBVIEW_URL) ?: "".also {
            findNavController().popBackStack()
        }
        // Audit-24 #8: bind to the full https origin
        // (scheme+host+port), not host alone — an https->http
        // downgrade on the same host must not re-arm the bridge.
        val initialUri = Uri.parse(url)
        initialHost = if (initialUri.scheme == "https") initialUri.host else null
        initialPort = initialUri.port
        val api = RepoApi(activity).also { repoApi = it }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                super.onPageStarted(view, pageUrl, favicon)
                val uri = pageUrl?.let { Uri.parse(it) }
                if (uri != null && uri.scheme == "https" &&
                    uri.host != null && uri.host == initialHost &&
                    uri.port == initialPort
                ) {
                    view?.addJavascriptInterface(api, "RepoApi")
                } else {
                    view?.removeJavascriptInterface("RepoApi")
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                // Audit-24 #8: only the main frame may trigger
                // app intent URLs; an ad iframe navigating to
                // cloudstreamrepo:// must not spawn dialogs.
                if (request?.isForMainFrame != true) {
                    return super.shouldOverrideUrlLoading(view, request)
                }
                val requestUrl = request.url.toString()
                val performedAction = MainActivity.handleAppIntentUrl(activity, requestUrl, true)
                if (performedAction) {
                    findNavController().popBackStack()
                    return true
                }

                return super.shouldOverrideUrlLoading(view, request)
            }
        }

        binding.webView.apply {
            WebViewResolver.webViewUserAgent = settings.userAgentString

            // Audit-24 #8: only arm the bridge for an https
            // initial origin; onPageStarted re-checks per page.
            if (initialHost != null) addJavascriptInterface(api, "RepoApi")
            settings.javaScriptEnabled = true
            settings.userAgentString = USER_AGENT
            settings.domStorageEnabled = true

            loadUrl(url)
        }
    }

    override fun onDestroyView() {
        // Audit-23 #40: stop timers/network and drop the bridge
        // instead of leaving a live page holding the activity.
        binding?.webView?.apply {
            removeJavascriptInterface("RepoApi")
            stopLoading()
            webViewClient = WebViewClient()
            destroy()
        }
        repoApi = null
        super.onDestroyView()
    }

    companion object {
        private const val WEBVIEW_URL = "webview_url"
        fun newInstance(webViewUrl: String) =
            Bundle().apply {
                putString(WEBVIEW_URL, webViewUrl)
            }
    }

    private class RepoApi(val activity: FragmentActivity?) {
        private var lastCallAt = 0L
        private var lastRepoUrl: String? = null

        @JavascriptInterface
        fun installRepo(repoUrl: String) {
            // Audit-23 #40: https only, one call per few
            // seconds, and no repeats of the same repository —
            // a script loop must not stack fetch + dialog work.
            if (!repoUrl.startsWith("https://")) return
            val now = System.currentTimeMillis()
            synchronized(this) {
                if (repoUrl == lastRepoUrl && now - lastCallAt < 30_000L) return
                if (now - lastCallAt < 3_000L) return
                lastCallAt = now
                lastRepoUrl = repoUrl
            }
            activity?.loadRepository(repoUrl)
        }
    }
}
