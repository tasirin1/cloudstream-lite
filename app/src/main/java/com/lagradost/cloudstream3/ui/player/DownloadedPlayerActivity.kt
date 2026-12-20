package com.lagradost.cloudstream3.ui.player

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import androidx.appcompat.app.AlertDialog
import com.lagradost.cloudstream3.actions.temp.CloudStreamPackage
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.ui.player.OfflinePlaybackHelper.playLink
import com.lagradost.cloudstream3.ui.player.OfflinePlaybackHelper.playUri
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.attachBackPressedCallback
import com.lagradost.cloudstream3.utils.UIHelper.enableEdgeToEdgeCompat

class DownloadedPlayerActivity : AppCompatActivity() {
    companion object {
        const val TAG = "DownloadedPlayerActivity"
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        CommonActivity.dispatchKeyEvent(this, event) ?: super.dispatchKeyEvent(event)

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean =
        CommonActivity.onKeyDown(this, keyCode, event) ?: super.onKeyDown(keyCode, event)

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        CommonActivity.onUserLeaveHint(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Ignore same intent so the player doesnt totally
        // reload if you are playing the same thing.
        if (isSameIntent(intent)) return
        setIntent(intent)
        Log.i(TAG, "onNewIntent")
        handleIntent(intent)
    }

    private fun isSameIntent(newIntent: Intent): Boolean {
        val old = intent ?: return false
        // Compare URIs first
        // Audit-13 #21: guard itemCount like handleIntent does —
        // getItemAt(0) on a present-but-empty ClipData throws
        // IndexOutOfBoundsException, crashing onNewIntent.
        val oldUri = old.data ?: old.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        val newUri = newIntent.data ?: newIntent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        if (oldUri != null && oldUri == newUri) return true
        // Fall back to comparing EXTRA_TEXT links
        val oldText = safe { old.getStringExtra(Intent.EXTRA_TEXT) }
        val newText = safe { newIntent.getStringExtra(Intent.EXTRA_TEXT) }
        return oldText != null && oldText == newText
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CommonActivity.loadThemes(this)
        CommonActivity.init(this)
        enableEdgeToEdgeCompat()
        setContentView(R.layout.empty_layout)
        Log.i(TAG, "onCreate")
        handleIntent(intent)

        /**
         * Use moveTaskToBack instead of finish() so there is always exactly one task
         * entry in recents, always reflecting the current file.
         *
         * finish() destroys the Activity but may leave the task in recents. Each new file
         * open can create a new task entry, so recents accumulates stale entries for old
         * files. The user then taps a stale entry and gets the wrong file.
         *
         * moveTaskToBack keeps the Activity alive in the background. There is only ever
         * one task entry in recents. New files opened from the file manager arrive via
         * onNewIntent on the live instance, updating the player immediately. The single
         * recents entry always reflects the current state, ensuring we load the
         * correct file.
         */
        attachBackPressedCallback("DownloadedPlayerActivity") { moveTaskToBack(true) }
    }

    // Audit-27 #8: this activity is exported (external player /
    // share target), so ANY app can deliver these intents.
    // content:// (a file the user picked/shared, with its grant)
    // plays directly; network links and the CloudStreamPackage
    // link extras need an explicit confirmation showing the
    // target, and every other scheme (file:, intent:, …) is
    // rejected instead of being handed to the player.
    private fun confirmPlay(label: String, action: () -> Unit) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle(R.string.play_with_app_name)
            .setMessage(getString(R.string.confirm_play_external_link, label))
            .setPositiveButton(android.R.string.ok) { _, _ -> action() }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                finishAndRemoveTask()
            }
            .setOnCancelListener { finishAndRemoveTask() }
            .show()
    }

    private fun playExternalLink(url: String) {
        val uri = safe { android.net.Uri.parse(url.trim()) }
        val scheme = uri?.scheme?.lowercase()
        val host = uri?.host
        when {
            scheme == "magnet" -> confirmPlay("magnet:…") {
                playLink(this, url.trim())
            }
            (scheme == "http" || scheme == "https") && !host.isNullOrBlank() ->
                confirmPlay("$scheme://$host/…") { playLink(this, url.trim()) }
            else -> finishAndRemoveTask()
        }
    }

    private fun playExternalUri(uri: android.net.Uri) {
        when (uri.scheme?.lowercase()) {
            "content" -> playUri(this, uri)
            "magnet", "http", "https" -> playExternalLink(uri.toString())
            else -> finishAndRemoveTask()
        }
    }

    private fun handleIntent(intent: Intent) {
        val data = intent.data
        // CloudStreamPackage extras carry arbitrary link +
        // subtitle URLs from the sender: confirm first, and
        // only then let the helper parse/play them.
        val packageLinks =
            safe { intent.getStringArrayExtra(CloudStreamPackage.LINKS_EXTRA) }
        if (!packageLinks.isNullOrEmpty()) {
            confirmPlay("${packageLinks.size} link(s)") {
                if (!OfflinePlaybackHelper.playIntent(activity = this, intent = intent)) {
                    finishAndRemoveTask()
                }
            }
            return
        }

        if (
            intent.action == Intent.ACTION_SEND ||
            intent.action == Intent.ACTION_VIEW
        ) {
            val extraText = safe { intent.getStringExtra(Intent.EXTRA_TEXT) }
            val cd = intent.clipData
            val item = if (cd != null && cd.itemCount > 0) cd.getItemAt(0) else null
            val url = item?.text?.toString()
            when {
                item?.uri != null -> playExternalUri(item.uri)
                url != null -> playExternalLink(url)
                data != null -> playExternalUri(data)
                extraText != null -> playExternalLink(extraText)
                else -> finishAndRemoveTask()
            }
        } else if (data?.scheme == "content") {
            playUri(this, data)
        } else finishAndRemoveTask()
    }

    override fun onResume() {
        super.onResume()
        CommonActivity.setActivityInstance(this)
    }
}
