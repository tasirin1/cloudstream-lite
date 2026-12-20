package com.lagradost.cloudstream3.syncproviders

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.APIHolder.unixTime
import com.lagradost.cloudstream3.base64Encode
import com.lagradost.cloudstream3.splitUrlParameters
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING
import java.security.SecureRandom
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames


// Audit-25 #9: OAuth/PIN login UI is gone and stays gone, but
// plugins compiled against the old AuthAPI referenced these
// types/members; deleting them broke such plugins at load/call
// time. These are inert ABI stubs only: hasOAuth2/hasPin are
// always false and nothing in the app offers OAuth/PIN login.
data class AuthLoginPage(
    val url: String,
    val payload: String? = null,
)

data class AuthPinData(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val expiresIn: Int,
    val interval: Int,
)

@Serializable
data class AuthToken(
    /**
     * This is the general access tokens/api token representing a logged in user.
     * Access tokens are the thing that applications use to make API requests on behalf of a user.
     */
    @JsonProperty("accessToken") @SerialName("accessToken")
    val accessToken: String? = null,
    /** For OAuth a special refresh token is issues to refresh the access token. */
    @JsonProperty("refreshToken") @SerialName("refreshToken")
    val refreshToken: String? = null,
    /** In UnixTime (sec) when it expires */
    @JsonProperty("accessTokenLifetime") @SerialName("accessTokenLifetime")
    val accessTokenLifetime: Long? = null,
    /** In UnixTime (sec) when it expires */
    @JsonProperty("refreshTokenLifetime") @SerialName("refreshTokenLifetime")
    val refreshTokenLifetime: Long? = null,
    /**
     * Sometimes AuthToken needs to be customized to store e.g. username/password,
     * this acts as a catch all to store text or JSON data.
     */
    @JsonProperty("payload") @SerialName("payload")
    val payload: String? = null,
) {
    fun isAccessTokenExpired(marginSec: Long = 10L) =
        accessTokenLifetime != null && unixTime + marginSec >= accessTokenLifetime

    fun isRefreshTokenExpired(marginSec: Long = 10L) =
        refreshTokenLifetime != null && unixTime + marginSec >= refreshTokenLifetime
}

@OptIn(ExperimentalSerializationApi::class) // JsonNames is an experimental annotation for now
@Serializable
data class AuthUser(
    /** Account display-name, can also be email if name does not exist */
    @JsonProperty("name") @SerialName("name")
    val name: String?,
    /**
     * Unique account identifier. If a subsequent login is done then it
     * will be refused if another account with the same id exists.
     */
    @JsonProperty("id") @SerialName("id")
    val id: Int,
    /** Profile picture URL */
    @JsonProperty("profilePicture") @SerialName("profilePicture")
    val profilePicture: String? = null,
    /** Profile picture Headers of the URL */
    @JsonProperty("profilePictureHeaders") @JsonAlias("profilePictureHeader")
    @SerialName("profilePictureHeaders") @JsonNames("profilePictureHeader")
    val profilePictureHeaders: Map<String, String>? = null,
)

/**
 * Stores all information that should be used to authorize access.
 * Be aware that token and user may change independently when a refresh is needed,
 * and as such there should be no strong pairing between the two.
 *
 * Any local set/get key should use user.id.toString(),
 * as token.accessToken (even hashed) is unsecure, and will rotate.
 */
@Serializable
data class AuthData(
    @JsonProperty("user") @SerialName("user") val user: AuthUser,
    @JsonProperty("token") @SerialName("token") val token: AuthToken,
)


/** The login field requirements to display to the user */
data class AuthLoginRequirement(
    val password: Boolean = false,
    val username: Boolean = false,
    val email: Boolean = false,
    val server: Boolean = false,
)

/** What the user responds to the AuthLoginRequirement */
@Serializable
data class AuthLoginResponse(
    @JsonProperty("password") @SerialName("password") val password: String?,
    @JsonProperty("username") @SerialName("username") val username: String?,
    @JsonProperty("email") @SerialName("email") val email: String?,
    @JsonProperty("server") @SerialName("server") val server: String?,
)

/** Stateless Authentication class used for all personalized content */
abstract class AuthAPI {
    open val name: String = "NONE"
    open val idPrefix: String = "NONE"

    /** Drawable icon of the service */
    open val icon: Int? = null

    /** If this service requires an account to use */
    open val requiresLogin: Boolean = true

    /** Link to a website for creating a new account */
    open val createAccountUrl: String? = null



    /** Stub (Audit-25 #9): OAuth2 login is not offered. */
    open val redirectUrlIdentifier: String? = null

    /** Stub (Audit-25 #9): always false, OAuth2 login is not offered. */
    open val hasOAuth2: Boolean = false

    /** Stub (Audit-25 #9): always false, PIN login is not offered. */
    open val hasPin: Boolean = false

    /** Has in app login support, aka login with a dialog */
    open val hasInApp: Boolean = false

    /** The requirements to login in app */
    open val inAppLoginRequirement: AuthLoginRequirement? = null






    companion object {
        fun splitRedirectUrl(redirectUrl: String): Map<String, String> {
            return splitUrlParameters(
                redirectUrl.replace(APP_STRING, "https").replace("/#", "?")
            )
        }

        fun generateCodeVerifier(): String {
            val secureRandom = SecureRandom()
            val codeVerifierBytes = ByteArray(96)
            secureRandom.nextBytes(codeVerifierBytes)
            return base64Encode(codeVerifierBytes).trimEnd('=')
                .replace("+", "-").replace("/", "_").replace("\n", "")
        }
    }

    /** Stub (Audit-25 #9): no redirect login is accepted. */
    @Throws
    open fun isValidRedirectUrl(url: String): Boolean = false

    /** Stub (Audit-25 #9): OAuth2 login is not offered. */
    @Throws
    open suspend fun login(redirectUrl: String, payload: String?): AuthToken? = null

    /** Stub (Audit-25 #9): OAuth2 login is not offered. */
    @Throws
    open fun loginRequest(): AuthLoginPage? = null

    /** Stub (Audit-25 #9): PIN login is not offered. */
    @Throws
    open suspend fun pinRequest(): AuthPinData? = null

    /** Stub (Audit-25 #9): PIN login is not offered. */
    @Throws
    open suspend fun login(payload: AuthPinData): AuthToken? = null

    /** OAuth2 token refresh, this ensures that all token passed to other functions will be valid */
    @Throws
    open suspend fun refreshToken(token: AuthToken): AuthToken? = throw NotImplementedError()


    /** In app login */
    @Throws
    open suspend fun login(form: AuthLoginResponse): AuthToken? = throw NotImplementedError()

    /** Get the visible user account */
    @Throws
    open suspend fun user(token: AuthToken?): AuthUser? = throw NotImplementedError()

    /**
     * An optional security measure to make sure that even if an attacker gets ahold of the token, it will be invalid.
     *
     * Note that this will currently only be called *once* on logout,
     * and as such any network issues it will fail silently, and the token will not be revoked.
     */
    @Throws
    open suspend fun invalidateToken(token: AuthToken): Nothing = throw NotImplementedError()




}
