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
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import nodomain.freeyourgadget.gadgetbridge.GBApplication
import nodomain.freeyourgadget.gadgetbridge.externalservices.ExternalServiceOAuthCallbackActivity
import nodomain.freeyourgadget.gadgetbridge.externalservices.PkceHelper
import nodomain.freeyourgadget.gadgetbridge.util.InternetUtils
import org.slf4j.LoggerFactory

class EndurainSetupViewModel(application: Application) : AndroidViewModel(application) {

    private val LOG = LoggerFactory.getLogger(EndurainSetupViewModel::class.java)
    private lateinit var apiClient: EndurainApiClient
    private val pkceHelper = PkceHelper()

    enum class Step {
        SERVER,
        LOGIN_TYPE,
        LOCAL_LOGIN,
        MFA_VERIFY,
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

    /**
     * The PKCE verifier of a 0.21 password sign-in waiting for its MFA code, for the exchange
     * that follows it. Null for an SSO sign-in, whose MFA step answers tokens directly.
     */
    private var pendingCodeVerifier: String? = null
    var availableProviders: List<EndurainIdentityProvider> = emptyList()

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
     * Generate SSO URL with PKCE for Custom Tabs
     * Returns the URL and also stores the verifier for later
     */
    fun generateSsoUrl(idpSlug: String): String {
        val codeVerifier = pkceHelper.generateCodeVerifier()
        val codeChallenge = pkceHelper.generateCodeChallenge(codeVerifier)

        LOG.debug("Initiating PKCE with verifier=$codeVerifier and challenge=$codeChallenge")

        // Store verifier in shared preferences for the callback activity
        getApplication<GBApplication>().getSharedPreferences("endurain_oauth_temp", Context.MODE_PRIVATE)
            .edit {
                putString("code_verifier", codeVerifier)
            }

        // Build OAuth URL with custom redirect URI for deep linking
        return "$server/api/v1/public/idp/login/$idpSlug".toUri()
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
     */
    fun exchangeSsoSession(sessionId: String, callback: (Boolean) -> Unit) {
        Thread {
            try {
                // Retrieve the stored code verifier
                val prefs = getApplication<GBApplication>()
                    .getSharedPreferences("endurain_oauth_temp", Context.MODE_PRIVATE)

                val verifier = prefs.getString("code_verifier", null)
                if (verifier == null) {
                    LOG.error("No pending code verifier")
                    callback(false)
                    return@Thread
                }

                // Clear the verifier
                prefs.edit { remove("code_verifier") }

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
        // The MFA step never answers another MFA step; one that did would not be signed in.
        val progress = followSignInStep(reply.response, verifier)
        if (progress == SignInProgress.FAILED) {
            endSignIn(verifier != null)
        }
        callback(progress == SignInProgress.SIGNED_IN)
    }

    private enum class SignInProgress { SIGNED_IN, MFA_REQUIRED, FAILED }

    /**
     * Follows a 0.21 sign-in answer by its `next_step` until it is signed in, needs the MFA code
     * (kept in [pendingMfaChallenge], with [codeVerifier] for the exchange that follows a password
     * sign-in), or failed. A step this client does not know, or a password change the server asks
     * for, fails the sign-in and keeps nothing of it. Blocking.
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
                LOG.error("Endurain asks for a new password before signing in, which this client cannot set yet")
                SignInProgress.FAILED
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
        pendingCodeVerifier = null
    }

    /** Drops a 0.21 sign-in that cannot go on, and moves [step] back to where it started. */
    private fun endSignIn(passwordSignIn: Boolean = pendingCodeVerifier != null) {
        clearPendingSignIn()
        step = if (passwordSignIn) Step.LOCAL_LOGIN else Step.LOGIN_TYPE
    }
}
