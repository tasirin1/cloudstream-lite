package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.NONE_ID
import kotlinx.coroutines.sync.withLock
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.utils.DataStoreHelper

/** Safe abstraction for AuthAPI that provides both a catching interface, and automatic token management. */
abstract class AuthRepo(open val api: AuthAPI) {
    val idPrefix get() = api.idPrefix
    val name get() = api.name
    val icon get() = api.icon
    val requiresLogin get() = api.requiresLogin
    val createAccountUrl get() = api.createAccountUrl
    // Audit-25 #9: inert ABI stubs for old plugins; the app
    // itself never offers OAuth/PIN login.
    val hasOAuth2 get() = false
    val hasPin get() = false
    fun isValidRedirectUrl(url: String) = false
    val hasInApp get() = api.hasInApp
    val inAppLoginRequirement get() = api.inAppLoginRequirement
    val isAvailable get() = !api.requiresLogin || authUser() != null

    companion object {

        // Audit-14 #31: ONE refresh mutex per provider, shared
        // by every repo wrapper around the same API.
        // AccountManager builds separate SubtitleRepo/SyncRepo
        // instances for one API (allApis vs subtitleProviders
        // vs syncApis), so the old per-instance mutex (audit
        // #37) never actually serialized the player path
        // against the account-screen path — both could refresh
        // (for OpenSubtitles: full re-login) at once.
        private val refreshMutexes = mutableMapOf<String, kotlinx.coroutines.sync.Mutex>()

        fun refreshMutexFor(idPrefix: String): kotlinx.coroutines.sync.Mutex =
            synchronized(refreshMutexes) {
                refreshMutexes.getOrPut(idPrefix) { kotlinx.coroutines.sync.Mutex() }
            }
    }

    // Audit-29 D#6: runCatching in SyncRepo/SubtitleRepo
    // swallowed CancellationException into Result.failure,
    // so a cancelled caller kept working and reported a
    // fake provider error. Cancellation always rethrows.
    protected suspend inline fun <T> runCatchingCancellable(
        block: suspend () -> T
    ): Result<T> = try {
        Result.success(block())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (t: Throwable) {
        Result.failure(t)
    }

    @Throws
    protected suspend fun freshAuth(): AuthData? {
        // Audit-26 #14: bind the starting profile.
        val profile = DataStoreHelper.currentAccount
        val generation = AccountManager.profileGeneration(profile)
        return refreshMutexFor(idPrefix).withLock {
            // Audit-29 #D4: authData() reads the LIVE
            // profile's cache, but the profile was bound
            // before waiting on the refresh mutex. A profile
            // switch in between (another refresh holding the
            // mutex across its network call is exactly when
            // the user can switch) returned the NEW
            // profile's token to an operation started under
            // the old one — and refreshUser then filed the
            // refreshed token under the old profile when the
            // same provider account existed in both. A
            // switched-away operation is logged out, never
            // cross-profile. Re-check after the read too:
            // the cache swap and the profile switch are not
            // atomic with this read.
            if (DataStoreHelper.currentAccount != profile ||
                AccountManager.profileGeneration(profile) != generation
            ) {
                return@withLock null
            }
            val data = authData() ?: return@withLock null
            if (DataStoreHelper.currentAccount != profile) {
                return@withLock null
            }
            if (data.token.isAccessTokenExpired()) {
                // Audit-25 #41: a failed/unsupported refresh used
                // to vanish silently (or throw NotImplementedError
                // at callers), leaving "logged in but broken"
                // with no trace. Log the provider only, never
                // token material, and treat it as logged out.
                val newToken = try {
                    api.refreshToken(data.token)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logError(t)
                    null
                } ?: run {
                    android.util.Log.w(
                        "AuthRepo",
                        "Token refresh failed for $idPrefix; treating as logged out"
                    )
                    return@withLock null
                }
                val newAuth = AuthData(user = data.user, token = newToken)
                // Audit-29 D#7: persist first (refresh may
                // have rotated/invalidated the old token, so
                // discarding the result would brick the
                // origin profile), then re-check: a switch
                // during the refresh network call used to
                // hand the old profile's fresh token to the
                // operation anyway, undoing D#4.
                // Audit-30 D2: a logout landing during the
                // refresh removed the account; handing the
                // freshly rotated token to the caller anyway
                // kept a logged-out session alive.
                if (!refreshUser(newAuth, profile, generation)) {
                    return@withLock null
                }
                if (DataStoreHelper.currentAccount != profile ||
                    AccountManager.profileGeneration(profile) != generation
                ) {
                    return@withLock null
                }
                return@withLock newAuth
            }
            // Audit-30 D2: same final re-check as the
            // refreshed path — a profile switch after the
            // authData() read must not hand this profile's
            // token to an operation now running under
            // another profile.
            if (DataStoreHelper.currentAccount != profile ||
                AccountManager.profileGeneration(profile) != generation
            ) {
                return@withLock null
            }
            return@withLock data
        }
    }



    suspend fun logout(from: AuthUser) {
        val profile = DataStoreHelper.currentAccount
        val generation = AccountManager.profileGeneration(profile)
        // Audit-10 #4: the read-modify-write runs under the
        // shared write lock so a concurrent refresh/login cannot
        // resurrect the removed account from a stale array. The
        // token invalidation (network) stays outside the lock.
        val oldAccounts = synchronized(AccountManager.accountsWriteLock) {
            // Audit-27: profile purged/reused since logout
            // started — its accounts are already gone (or are
            // a new profile's); do not touch them.
            if (AccountManager.profileGeneration(profile) != generation) {
                return@synchronized emptyList()
            }
            val currentAccounts = AccountManager.accountsForProfile(idPrefix, profile)
            // Audit-13 #26: match on (id, name) — several
            // providers derive user.id from String.hashCode()
            // (OpenSubtitles, Subdl), whose 32-bit
            // collisions made logout remove the OTHER account
            // too. Same account = same id AND same name.
            val (newAccounts, removed) = currentAccounts.partition {
                it.user.id != from.id || it.user.name != from.name
            }
            if (newAccounts.size < currentAccounts.size) {
                // Audit-27 #12: disk first, cache second (inside
                // updateAccounts). If the removal did not reach
                // disk, keep the account everywhere and do not
                // invalidate its token server-side — a restart
                // would resurrect a dead session otherwise.
                if (!AccountManager.updateAccounts(
                        idPrefix, newAccounts.toTypedArray(), profile
                    )
                ) {
                    android.util.Log.e(
                        "AuthRepo",
                        "Logout for $idPrefix could not be stored; keeping account"
                    )
                    return@synchronized emptyList()
                }
                // Audit-14 #7: reset the selection ONLY when the
                // removed account was the selected one. This used
                // to reset unconditionally, so logging out an
                // INACTIVE account silently deselected the active
                // one (id 0 matches no user, so the provider
                // looked fully logged out).
                // Audit-24 #39: id+name as one snapshot.
                val (selectedId, selectedName) =
                    synchronized(AccountManager.cachedAccountIds) {
                        AccountManager.cachedAccountIds[idPrefix] to
                            AccountManager.cachedAccountNames[idPrefix]
                    }
                // Audit-15 #13: match the selection by
                // (id, name) like the removal above — with
                // hashCode-derived ids, logging out the
                // INACTIVE colliding account still reset the
                // active one's selection on the id alone.
                // Audit-22 #9: writers guard both maps with
                // cachedAccountIds; reading names under their
                // own monitor raced those writes.
                // Audit-16 #18: a missing cached name (legacy
                // entries) falls back to id-only matching —
                // otherwise logging out the SELECTED account
                // left the selection pointing at the removed
                // account when its name was never cached.
                if (removed.any {
                        it.user.id == selectedId &&
                            (selectedName == null || it.user.name == selectedName)
                    }) {
                    AccountManager.updateAccountsId(idPrefix, 0, null, profile)
                }
            }
            removed
        }

        for (oldAccount in oldAccounts) {
            try {
                api.invalidateToken(oldAccount.token)
            } catch (_: NotImplementedError) {
                // no-op
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                logError(t)
            }
        }
    }

    /** Returns false when the account no longer exists
     * (logged out / profile purged) so callers do not use
     * the refreshed token. */
    fun refreshUser(
        newAuth: AuthData,
        profile: String = DataStoreHelper.currentAccount,
        generation: Int = AccountManager.profileGeneration(profile)
    ): Boolean {
        // Audit-10 #4: same write lock as logout/setupLogin.
        return synchronized(AccountManager.accountsWriteLock) {
            // Audit-27: see logout — a refresh landing after
            // its profile was purged must not resurrect it.
            if (AccountManager.profileGeneration(profile) != generation) {
                return@synchronized false
            }
            val currentAccounts = AccountManager.accountsForProfile(idPrefix, profile)
            if (currentAccounts.none {
                    it.user.id == newAuth.user.id &&
                        it.user.name == newAuth.user.name
                }
            ) {
                return@synchronized false
            }
            val newAccounts = currentAccounts.map {
                // Audit-13 #26: (id, name), see logout above —
                // an id-only match let a token refresh overwrite
                // a different account whose hashCode collided.
                if (it.user.id == newAuth.user.id && it.user.name == newAuth.user.name) {
                    newAuth
                } else {
                    it
                }
            }.toTypedArray()
            AccountManager.updateAccounts(idPrefix, newAccounts, profile)
            true
        }
    }

    // Audit-10 #5: this used to synchronize on cachedAccountIds
    // while READING cachedAccounts, whose writers lock
    // cachedAccounts itself — no mutual exclusion with them.
    // Lock both maps, in the same order everywhere (accounts
    // first); no other site nests the two locks.
    fun authData(): AuthData? = synchronized(AccountManager.cachedAccounts) {
        synchronized(AccountManager.cachedAccountIds) {
            AccountManager.cachedAccountIds[idPrefix]?.let { id ->
                val accounts = AccountManager.cachedAccounts[idPrefix]
                // Audit-14 #32: when a selection name is stored,
                // prefer the (id, name) match — with hashCode
                // ids, an id-only firstOrNull could pin the
                // WRONG colliding account forever.
                val name = AccountManager.cachedAccountNames[idPrefix]
                // Audit-30 D2: with a stored selection name,
                // the id-only fallback pinned a DIFFERENT
                // hashCode-colliding account when the selected
                // one was gone — its token was then used as
                // the selected account. No (id, name) match
                // means logged out, never a substitute.
                accounts?.firstOrNull { data ->
                    data.user.id == id &&
                        (name == null || data.user.name == name)
                }
            }
        }
    }

    // Audit-14 #32: select an account by its full identity so
    // the name is stored with the id (see AccountManager).
    fun selectAccount(user: AuthUser) {
        AccountManager.updateAccountsId(idPrefix, user.id, user.name)
    }

    fun authToken(): AuthToken? = authData()?.token

    fun authUser(): AuthUser? = authData()?.user

    val accounts
        get() = synchronized(AccountManager.cachedAccounts) {
            AccountManager.cachedAccounts[idPrefix] ?: emptyArray()
        }
    var accountId
        get() = synchronized(AccountManager.cachedAccountIds) {
            AccountManager.cachedAccountIds[idPrefix] ?: NONE_ID
        }
        set(value) {
            AccountManager.updateAccountsId(idPrefix, value)
        }


    private suspend fun setupLogin(
        token: AuthToken,
        profile: String = DataStoreHelper.currentAccount,
        generation: Int = AccountManager.profileGeneration(profile)
    ): Boolean {
        val user = api.user(token) ?: return false

        val newAccount = AuthData(
            token = token,
            user = user,
        )

        // Audit-10 #4: the duplicate check and the append must
        // be atomic against logout/refresh writes.
        synchronized(AccountManager.accountsWriteLock) {
            // Audit-27: profile deleted while login was in
            // flight — fail instead of filing the token under
            // a recycled profile index.
            if (AccountManager.profileGeneration(profile) != generation) {
                throw ErrorLoadingException("Profile changed during login")
            }
            val currentAccounts = AccountManager.accountsForProfile(idPrefix, profile)
            // Audit-13 #26: (id, name), see logout above — an
            // id-only check refused a second, DIFFERENT account
            // as a "duplicate" whenever the hashCodes collided.
            if (currentAccounts.any {
                    it.user.id == newAccount.user.id && it.user.name == newAccount.user.name
                }) {
                throw ErrorLoadingException("Already logged into this account")
            }

            val newAccounts = currentAccounts + newAccount
            // Audit-27 #12: a token that could not be stored
            // is a failed login, not a session that silently
            // evaporates on restart.
            if (!AccountManager.updateAccounts(idPrefix, newAccounts, profile)) {
                throw ErrorLoadingException("Could not store login securely")
            }
            // Audit-14 #32: store the name with the id.
            AccountManager.updateAccountsId(idPrefix, user.id, user.name, profile)
        }
        if (this is SyncRepo) {
            requireLibraryRefresh = true
        }
        return true
    }

    @Throws
    suspend fun login(form: AuthLoginResponse): Boolean {
        // Audit-27: bind profile AND its generation at start.
        val profile = DataStoreHelper.currentAccount
        val generation = AccountManager.profileGeneration(profile)
        return setupLogin(api.login(form) ?: return false, profile, generation)
    }


}