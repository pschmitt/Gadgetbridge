/*  Copyright (C) 2026 Arjan Schrijver

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.externalservices.endurain

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import nodomain.freeyourgadget.gadgetbridge.externalservices.ExternalServiceOAuthCallbackActivity
import nodomain.freeyourgadget.gadgetbridge.externalservices.PkceHelper
import nodomain.freeyourgadget.gadgetbridge.util.InternetUtils
import org.slf4j.LoggerFactory

class EndurainSetupViewModel(application: Application) : AndroidViewModel(application) {

    private val LOG = LoggerFactory.getLogger(EndurainSetupViewModel::class.java)

    private companion object {
        /** How long an SSO sign-in opened in the browser waits for its callback. */
        const val SSO_MAX_AGE_MILLIS = 15 * 60 * 1000L

        /** Where the SSO verifier was kept before it was kept in memory. */
        const val LEGACY_SSO_PREFS = "endurain_oauth_temp"
    }
    private lateinit var apiClient: EndurainApiClient
    private val pkceHelper = PkceHelper()

    enum class Step {
        SERVER,
        LOGIN_TYPE,
        LOCAL_LOGIN,
        MFA_VERIFY,
        PASSWORD_CHANGE,
        SSO_PROVIDERS
    }

    val endurainTokenManager = EndurainTokenManager(application)
    var step = Step.SERVER
    var server = ""
    var localLoginEnabled = false
    var ssoEnabled = false
    var pendingMfaUsername: String? = null

    /** The MFA challenge of a 0.21 sign-in waiting for its code. */
    private var pendingMfaChallenge: String? = null

    /** The password-change challenge of a 0.21 sign-in waiting for the account's new password. */
    private var pendingPasswordChangeChallenge: String? = null

    /**
     * The PKCE verifier of a 0.21 password sign-in waiting for its MFA code or new password, for
     * the exchange that follows it. Null for an SSO sign-in, whose MFA step answers tokens directly.
     */
    private var pendingCodeVerifier: String? = null
    var availableProviders: List<EndurainIdentityProvider> = emptyList()

    /**
     * Why the server refused the last new password (its password policy), to show the user, or
     * null. Set when [changePassword] answers false and [step] is still [Step.PASSWORD_CHANGE].
     */
    var passwordChangeRefusal: String? = null
        private set

    /**
     * The exact redirect addresses the server lets an SSO sign-in return to (0.21 on), or null
     * when it does not say, as servers before 0.21 do not.
     */
    private var allowedRedirectUris: List<String>? = null

    /** Where an SSO sign-in comes back to: the address the server has to allow. */
    val ssoRedirectUri: String
        get() = ExternalServiceOAuthCallbackActivity.redirectUri(EndurainService)

    /**
     * Whether the server lets an SSO sign-in come back to [ssoRedirectUri]. A server that does
     * not list its allowed addresses is not second-guessed.
     */
    fun isSsoRedirectAllowed(): Boolean =
        allowedRedirectUris?.let { EndurainApiClient.isRedirectAllowed(it, ssoRedirectUri) } ?: true

    /**
     * Fetch server capabilities to determine available login methods
     */
    fun fetchServerCapabilities(serverUrl: String, callback: (Boolean, String?) -> Unit) {
        Thread {
            try {
                val client = EndurainApiClient(serverUrl, endurainTokenManager)
                // Asked afresh, so a server upgraded since it was last asked is given its own sign-in.
                client.fetchVersion()
                var networkReason: String? = null
                val settingsResponse = client.getPublicServerSettings { reason -> networkReason = reason }

                if (settingsResponse != null) {
                    // Parse server settings to determine available authentication methods
                    localLoginEnabled = settingsResponse.optBoolean("local_login_enabled", true)
                    ssoEnabled = settingsResponse.optBoolean("sso_enabled", false)
                    allowedRedirectUris = settingsResponse.optJSONArray("allowed_redirect_uris")?.let { uris ->
                        (0 until uris.length()).mapNotNull { uris.optString(it).takeIf(String::isNotEmpty) }
                    }

                    LOG.info("Server capabilities - Local login: $localLoginEnabled, SSO: $ssoEnabled")

                    // Validate that at least one auth method is available
                    if (!localLoginEnabled && !ssoEnabled) {
                        LOG.warn("Server has no authentication methods enabled, defaulting to local login")
                        localLoginEnabled = true
                    }

                    callback(true, null)
                } else {
                    LOG.error("Failed to fetch server settings")
                    // Default to local login on failure
                    localLoginEnabled = true
                    ssoEnabled = false
                    callback(false, networkReason)
                }
            } catch (e: Exception) {
                LOG.error("Error fetching server capabilities", e)
                // Default to local login on error
                localLoginEnabled = true
                ssoEnabled = false
                callback(false, InternetUtils.networkFailureReason(e))
            }
        }.start()
    }

    /**
     * Fetch available SSO providers
     */
    fun fetchSsoProviders(callback: (Boolean) -> Unit) {
        Thread {
            try {
                apiClient = EndurainApiClient(server, endurainTokenManager)
                val providers = apiClient.getIdentityProviders()

                if (providers != null && providers.isNotEmpty()) {
                    availableProviders = providers
                    callback(true)
                } else {
                    LOG.error("No SSO providers available")
                    callback(false)
                }
            } catch (e: Exception) {
                LOG.error("Error fetching SSO providers", e)
                callback(false)
            }
        }.start()
    }

    /**
     * The PKCE verifier of the SSO sign-in this wizard opened the browser for, kept in memory only
     * and for this wizard only, with when that happened ([SystemClock.elapsedRealtime]). A
     * callback is exchanged only against it; see [exchangeSsoSession].
     */
    private var pendingSsoVerifier: String? = null
    private var ssoLaunchedAt = 0L

    init {
        // Up to now the verifier was kept in plain preferences, where an abandoned sign-in left it.
        application.getSharedPreferences(LEGACY_SSO_PREFS, Context.MODE_PRIVATE).edit { clear() }
    }

    /** Whether the browser was opened for an SSO sign-in that has not come back yet. */
    val isSsoLaunchPending: Boolean
        get() = pendingSsoVerifier != null && !isSsoLaunchExpired()

    private fun isSsoLaunchExpired() = SystemClock.elapsedRealtime() - ssoLaunchedAt > SSO_MAX_AGE_MILLIS

    /** Drops the SSO sign-in the browser was opened for, so a late callback is not exchanged. */
    fun cancelSso() {
        pendingSsoVerifier = null
    }

    /**
     * Generate SSO URL with PKCE for Custom Tabs
     * Returns the URL and also keeps the verifier for the callback
     */
    fun generateSsoUrl(idpSlug: String): String {
        val codeVerifier = pkceHelper.generateCodeVerifier()
        val codeChallenge = pkceHelper.generateCodeChallenge(codeVerifier)
        pendingSsoVerifier = codeVerifier
        ssoLaunchedAt = SystemClock.elapsedRealtime()

        // Build OAuth URL with custom redirect URI for deep linking
        return "$server/api/v1/public/idp/login/${Uri.encode(idpSlug)}".toUri()
            .buildUpon()
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("redirect", ExternalServiceOAuthCallbackActivity.redirectUri(EndurainService))
            .build()
            .toString()
    }

    /**
     * Exchange OAuth session for tokens. From 0.21 an SSO account with MFA is answered the MFA
     * step instead: [callback] then gets true with [step] set to [Step.MFA_VERIFY].
     *
     * The callback link can be opened by anything on the phone, so a session is exchanged only
     * while this wizard waits for the SSO sign-in it opened the browser for, within
     * [SSO_MAX_AGE_MILLIS], and only once. Answers false, with [callback] never called, for a
     * session it does not take.
     */
    fun exchangeSsoSession(sessionId: String, callback: (Boolean) -> Unit): Boolean {
        val verifier = pendingSsoVerifier
        if (verifier == null || step != Step.SSO_PROVIDERS || isSsoLaunchExpired()) {
            LOG.warn("Ignoring an SSO callback this setup is not waiting for")
            return false
        }
        pendingSsoVerifier = null
        Thread {
            try {
                if (!::apiClient.isInitialized) {
                    apiClient = EndurainApiClient(server, endurainTokenManager)
                }

                if (apiClient.usesSignInSteps()) {
                    clearPendingSignIn()
                    // The session is the exchange; an MFA step after it answers tokens directly.
                    val progress = followSignInStep(apiClient.exchangeSession(sessionId, verifier), null)
                    callback(progress != SignInProgress.FAILED)
                    return@Thread
                }

                val response = apiClient.exchangeSession(sessionId, verifier)

                if (response?.access_token != null) {
                    LOG.info("SSO login successful")
                    endurainTokenManager.saveTokens(
                        response.access_token,
                        response.refresh_token!!,
                        response.expires_in!!,
                        response.refresh_token_expires_in!!
                    )
                    callback(true)
                } else {
                    LOG.error("SSO login failed")
                    callback(false)
                }
            } catch (e: Exception) {
                LOG.error("SSO session exchange error", e)
                callback(false)
            }
        }.start()
        return true
    }

    /**
     * Perform local username/password login. When the account asks for a second factor,
     * [callback] gets true with [step] set to [Step.MFA_VERIFY].
     */
    fun performLocalLogin(
        serverUrl: String,
        username: String,
        password: String,
        callback: (Boolean) -> Unit
    ) {
        Thread {
            try {
                apiClient = EndurainApiClient(serverUrl, endurainTokenManager)

                if (apiClient.usesSignInSteps()) {
                    clearPendingSignIn()
                    val verifier = pkceHelper.generateCodeVerifier()
                    val response = apiClient.login(username, password, pkceHelper.generateCodeChallenge(verifier))
                    callback(followSignInStep(response, verifier) != SignInProgress.FAILED)
                    return@Thread
                }

                val response = apiClient.login(username, password)

                when {
                    response == null -> {
                        LOG.error("Login failed: null response")
                        callback(false)
                    }
                    response.mfa_required == true -> {
                        LOG.info("MFA required for user: ${response.username}")
                        pendingMfaUsername = response.username ?: username
                        step = Step.MFA_VERIFY
                        callback(true) // Return true to indicate MFA step is needed
                    }
                    response.access_token != null -> {
                        LOG.info("Login successful")
                        endurainTokenManager.saveTokens(
                            response.access_token,
                            response.refresh_token!!,
                            response.expires_in!!,
                            response.refresh_token_expires_in!!
                        )
                        callback(true)
                    }
                    else -> {
                        LOG.error("Login failed: ${response.detail}")
                        callback(false)
                    }
                }
            } catch (e: Exception) {
                LOG.error("Login error", e)
                callback(false)
            }
        }.start()
    }

    /**
     * Verify MFA code. From 0.21 a wrong code keeps the challenge for another try, while a
     * sign-in that ended (third wrong code, or expired) moves [step] back to where it started:
     * [Step.LOCAL_LOGIN] for a password sign-in, [Step.LOGIN_TYPE] for SSO.
     */
    fun verifyMfa(mfaCode: String, callback: (Boolean) -> Unit) {
        Thread {
            try {
                if (apiClient.usesSignInSteps()) {
                    verifyMfaChallenge(mfaCode, callback)
                    return@Thread
                }

                val username = pendingMfaUsername
                if (username == null) {
                    LOG.error("No pending MFA username")
                    callback(false)
                    return@Thread
                }

                val response = apiClient.verifyMfa(username, mfaCode)

                if (response?.access_token != null) {
                    LOG.info("MFA verification successful")
                    endurainTokenManager.saveTokens(
                        response.access_token,
                        response.refresh_token!!,
                        response.expires_in!!,
                        response.refresh_token_expires_in!!
                    )
                    pendingMfaUsername = null
                    callback(true)
                } else {
                    LOG.error("MFA verification failed")
                    callback(false)
                }
            } catch (e: Exception) {
                LOG.error("MFA verification error", e)
                callback(false)
            }
        }.start()
    }

    /** The MFA step of a 0.21 sign-in. Blocking. */
    private fun verifyMfaChallenge(mfaCode: String, callback: (Boolean) -> Unit) {
        val challenge = pendingMfaChallenge
        if (challenge == null) {
            LOG.error("No pending MFA challenge")
            endSignIn()
            callback(false)
            return
        }
        val verifier = pendingCodeVerifier
        val reply = apiClient.verifyMfaChallenge(challenge, mfaCode)
        if (reply.statusCode == 401) {
            LOG.error("The sign-in ended before the MFA code was accepted; starting over")
            endSignIn()
            callback(false)
            return
        }
        if (reply.response?.next_step == null) {
            // A wrong code (400), a malformed one (422) or no answer: the challenge still holds.
            LOG.error("MFA verification failed (status {})", reply.statusCode)
            callback(false)
            return
        }
        clearPendingSignIn()
        // The MFA step never answers another MFA step; one that did would not be signed in. It
        // can ask for a new password, which [step] tells the caller.
        val progress = followSignInStep(reply.response, verifier)
        if (progress == SignInProgress.FAILED) {
            endSignIn(verifier != null)
        }
        callback(progress == SignInProgress.SIGNED_IN || progress == SignInProgress.PASSWORD_CHANGE_REQUIRED)
    }

    /**
     * Sets the new password a 0.21 sign-in asks for when an administrator set the account's
     * password, and finishes signing in. A password the server's policy refuses keeps the
     * challenge for another try, with the reason in [passwordChangeRefusal]; a sign-in that ended
     * (challenge expired or used) moves [step] back to where it started.
     */
    fun changePassword(newPassword: String, callback: (Boolean) -> Unit) {
        Thread {
            try {
                passwordChangeRefusal = null
                val challenge = pendingPasswordChangeChallenge
                if (challenge == null) {
                    LOG.error("No pending password change")
                    endSignIn()
                    callback(false)
                    return@Thread
                }
                val verifier = pendingCodeVerifier
                val reply = apiClient.completePasswordChange(challenge, newPassword)
                when {
                    reply.statusCode == 422 -> {
                        LOG.warn("Endurain refused the new password: {}", reply.response?.detail)
                        passwordChangeRefusal = reply.response?.detail
                        callback(false)
                    }

                    reply.response?.next_step == null -> {
                        // 401 (challenge gone) or 403 (account disabled) starts over; anything else
                        // (no answer, a rate limit) may leave the challenge usable, so it is kept.
                        LOG.error("Password change at sign-in failed (status {})", reply.statusCode)
                        if (reply.statusCode == 401 || reply.statusCode == 403) {
                            endSignIn()
                        }
                        callback(false)
                    }

                    else -> {
                        clearPendingSignIn()
                        val progress = followSignInStep(reply.response, verifier)
                        if (progress == SignInProgress.FAILED) {
                            endSignIn(verifier != null)
                        }
                        callback(progress == SignInProgress.SIGNED_IN)
                    }
                }
            } catch (e: Exception) {
                LOG.error("Password change error", e)
                callback(false)
            }
        }.start()
    }

    private enum class SignInProgress { SIGNED_IN, MFA_REQUIRED, PASSWORD_CHANGE_REQUIRED, FAILED }

    /**
     * Follows a 0.21 sign-in answer by its `next_step` until it is signed in, needs the MFA code
     * (kept in [pendingMfaChallenge]) or a new password (kept in [pendingPasswordChangeChallenge]),
     * with [codeVerifier] kept for the exchange that follows a password sign-in, or failed. A step
     * this client does not know fails the sign-in and keeps nothing of it. Blocking.
     */
    private fun followSignInStep(response: EndurainLoginResponse?, codeVerifier: String?): SignInProgress {
        if (response == null) {
            LOG.error("Sign-in failed: no answer")
            return SignInProgress.FAILED
        }
        return when (response.next_step) {
            "tokens" -> if (saveTokens(response)) SignInProgress.SIGNED_IN else SignInProgress.FAILED
            "mfa" -> {
                val challenge = response.mfa_challenge ?: return SignInProgress.FAILED
                LOG.info("MFA required, methods: {}", response.methods)
                pendingMfaChallenge = challenge
                pendingCodeVerifier = codeVerifier
                step = Step.MFA_VERIFY
                SignInProgress.MFA_REQUIRED
            }
            "exchange" -> {
                val sessionId = response.session_id
                if (sessionId == null || codeVerifier == null) {
                    LOG.error("Sign-in answered a session to exchange without a session id or a verifier")
                    return SignInProgress.FAILED
                }
                // An exchange after a password sign-in answers tokens: MFA has already passed.
                followSignInStep(apiClient.exchangeSession(sessionId, codeVerifier), null)
            }
            "password_change" -> {
                val challenge = response.password_change_challenge ?: return SignInProgress.FAILED
                LOG.info("Endurain asks for a new password before signing in")
                pendingPasswordChangeChallenge = challenge
                pendingCodeVerifier = codeVerifier
                step = Step.PASSWORD_CHANGE
                SignInProgress.PASSWORD_CHANGE_REQUIRED
            }
            null -> {
                LOG.error("Sign-in failed: {}", response.detail)
                SignInProgress.FAILED
            }
            else -> {
                LOG.error("Sign-in answered unknown step {}; this client needs an update", response.next_step)
                SignInProgress.FAILED
            }
        }
    }

    /** Saves the tokens of a `tokens` answer, answering whether it carried all of them. */
    private fun saveTokens(response: EndurainLoginResponse): Boolean {
        val accessToken = response.access_token
        val refreshToken = response.refresh_token
        val expiresIn = response.expires_in
        val refreshExpiresIn = response.refresh_token_expires_in
        if (accessToken == null || refreshToken == null || expiresIn == null || refreshExpiresIn == null) {
            LOG.error("Sign-in answered tokens without all of them")
            return false
        }
        endurainTokenManager.saveTokens(accessToken, refreshToken, expiresIn, refreshExpiresIn)
        LOG.info("Login successful")
        return true
    }

    private fun clearPendingSignIn() {
        pendingMfaChallenge = null
        pendingPasswordChangeChallenge = null
        pendingCodeVerifier = null
    }

    /** Drops a 0.21 sign-in that cannot go on, and moves [step] back to where it started. */
    private fun endSignIn(passwordSignIn: Boolean = pendingCodeVerifier != null) {
        clearPendingSignIn()
        step = if (passwordSignIn) Step.LOCAL_LOGIN else Step.LOGIN_TYPE
    }
}
