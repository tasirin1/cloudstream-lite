package com.lagradost.cloudstream3.ui.account

import android.content.Context
import androidx.lifecycle.ViewModel
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKeys
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.getAccounts
import com.lagradost.cloudstream3.utils.DataStoreHelper.getDefaultAccount
import com.lagradost.cloudstream3.utils.DataStoreHelper.setAccount

class AccountViewModel : ViewModel() {
    fun handleAccountUpdate(
        account: DataStoreHelper.Account,
        context: Context
    ) {
        val currentAccounts = getAccounts(context).toMutableList()

        val overrideIndex = currentAccounts.indexOfFirst { it.keyIndex == account.keyIndex }

        if (overrideIndex != -1) {
            currentAccounts[overrideIndex] = account
        } else currentAccounts.add(account)

        val currentHomePage = DataStoreHelper.currentHomePage

        setAccount(account)

        DataStoreHelper.currentHomePage = currentHomePage
        DataStoreHelper.accounts = currentAccounts.toTypedArray()

        MainActivity.reloadAccountEvent(true)
    }

    fun handleAccountDelete(
        account: DataStoreHelper.Account,
        context: Context
    ) {
        // Audit-29 D#22: see AccountHelper — defence in depth.
        if (account.keyIndex == 0) return
        removeKeys(account.keyIndex.toString())
        // Audit-10 #2: purge the profile's provider credentials
        // too (see AccountViewModel2) — they live outside the
        // "<index>/" namespace.
        AccountManager.removeAccountData(account.keyIndex)

        val currentAccounts = getAccounts(context).toMutableList()

        currentAccounts.removeIf { it.keyIndex == account.keyIndex }

        DataStoreHelper.accounts = currentAccounts.toTypedArray()

        if (account.keyIndex == DataStoreHelper.selectedKeyIndex) {
            setAccount(getDefaultAccount(context))
        }

        MainActivity.reloadAccountEvent(true)
    }
}
