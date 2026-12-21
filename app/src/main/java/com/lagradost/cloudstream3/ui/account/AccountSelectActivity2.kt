package com.lagradost.cloudstream3.ui.account

import android.annotation.SuppressLint
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.CommonActivity.loadThemes
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.Account
import com.lagradost.cloudstream3.utils.UIHelper.enableEdgeToEdgeCompat
import com.lagradost.cloudstream3.utils.UIHelper.openActivity
import com.lagradost.cloudstream3.utils.UIHelper.setNavigationBarColorCompat
import com.lagradost.cloudstream4.AppSettings
import com.lagradost.cloudstream4.compose.CloudStreamThemeAppSettings
import com.lagradost.cloudstream4.state.SearchableData
import com.lagradost.cloudstream4.state.sortByInt
import kotlinx.collections.immutable.persistentMapOf

class AccountSelectActivity2 : FragmentActivity() {
    companion object {
        var hasLoggedIn: Boolean = false
        const val IS_FROM_MAIN_ACTIVITY = "isFromMainActivity"
        const val IS_EDITING_FROM_MAIN_ACTIVITY = "isEditingFromMainActivity"
        private const val INTERNAL_LAUNCH_TOKEN = "internalLaunchToken"

        // Audit-29 #D1/E1: this activity is exported (it is
        // the launcher + deep-link entry), so any app could
        // set the internal extras above — forcing the
        // account picker past the logged-in/skip-selection
        // shortcuts and into edit mode. Internal launches
        // carry a random in-process token another app
        // cannot guess; the extras are honoured only with
        // it. The token rotates per internal launch and is
        // never persisted or shared.
        @Volatile
        private var pendingInternalToken: String? = null

        fun internalLaunchBundle(): Bundle {
            val token = java.util.UUID.randomUUID().toString()
            pendingInternalToken = token
            return Bundle().apply {
                putBoolean(IS_FROM_MAIN_ACTIVITY, true)
                putString(INTERNAL_LAUNCH_TOKEN, token)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Audit-29 #D1/E1: see internalLaunchBundle — an
        // external intent's extras are not trusted.
        val isInternalLaunch = pendingInternalToken != null &&
            intent.getStringExtra(INTERNAL_LAUNCH_TOKEN) ==
            pendingInternalToken

        // Are we editing and coming from MainActivity?
        val isEditingFromMainActivity = isInternalLaunch &&
            intent.getBooleanExtra(IS_EDITING_FROM_MAIN_ACTIVITY, false)

        // Are we invoked from the main activity to edit it?
        val isFromMainActivity = isInternalLaunch &&
            intent.getBooleanExtra(IS_FROM_MAIN_ACTIVITY, false)

        /**
         * Sometimes we start this activity when we have already logged in
         * For example when using cloudstreamsearch://
         *
         * In those cases we want to just go to the main activity instantly
         **/
        if (hasLoggedIn && !isEditingFromMainActivity && !isFromMainActivity) {
            navigateToMainActivity()
            return
        }

        /**
         * Here we set the themes, this *can* be deferred for faster instant login,
         * but has some consequences that makes it undesirable even if it is slower
         *
         * CommonActivity.init : loads the correct locale for default_account
         * loadThemes : loads the correct color on the toast when logging in
         * */
        CommonActivity.init(this)
        loadThemes(this)
        enableEdgeToEdgeCompat()
        setNavigationBarColorCompat(R.attr.primaryBlackBackground)

        /**
         * To avoid touching the UI layer, we use the raw state before the viewmodel is created
         * to enable us to skip account selection but still use the ergonomics of AccountState
         * */
        val defaultName = getString(R.string.default_account)
        val defaultAccount = Account(
            keyIndex = 0,
            name = defaultName,
            defaultImageIndex = 0,
        )
        val initialState = AccountState(
            canEditAccount = isEditingFromMainActivity,
            lastLoginKeyIndex = DataStoreHelper.selectedKeyIndex,
            accounts = SearchableData.from(
                /** We must always have a default account
                 * even if DataStoreHelper.accounts.size = 0 */
                data = persistentMapOf(defaultAccount.keyIndex to defaultAccount)
                    .puttingAll(DataStoreHelper.accounts.associateBy { it.keyIndex }),
                sortedBy = sortByInt { it.keyIndex }
            )
        )

        val settings = AppSettings(this)
        val skipAccountSelection = settings.security.skipAccountSelection.get()

        /** Don't show account selection if there is only one account that exists */
        if (
            !isFromMainActivity &&
            !isEditingFromMainActivity &&
            (skipAccountSelection || initialState.accounts.data.size == 1)
        ) {
            val currentAccount = initialState.accounts.data[initialState.lastLoginKeyIndex]
            if (currentAccount != null) {
                /**
                 * Show toast if we have many accounts,
                 * as it is unnecessary for 1 account
                 * */
                DataStoreHelper.setAccount(
                    currentAccount,
                    showToast = initialState.accounts.data.size > 1
                )
                /**
                 * We avoid using the viewmodel Login as we
                 * can return *before* we load Compose code!
                 * */
                navigateToMainActivity()
                return
            }
        }

        setContent {
            val viewModel = viewModel<AccountViewModel2> {
                AccountViewModel2(
                    defaultAccount = defaultAccount,
                    initialState = initialState
                )
            }
            val state by viewModel.state.collectAsState()
            // Audit-5 #37: navigation used to run directly in
            // composition — every recomposition while logged in
            // re-fired openActivity()+finish(). As an effect
            // keyed on the login state it runs once per login.
            LaunchedEffect(state.loggedInWith) {
                if (state.loggedInWith != null) {
                    navigateToMainActivity()
                }
            }
            CloudStreamThemeAppSettings {
                AccountScreen.Content(state, viewModel::onAction)
            }
        }
    }

    @SuppressLint("UnsafeIntentLaunch")
    private fun navigateToMainActivity() {
        hasLoggedIn = true
        // We want to propagate any intent we get here to MainActivity since this is just an intermediary
        openActivity(MainActivity::class.java, baseIntent = intent)
        finish() // Finish the account selection activity
    }

}