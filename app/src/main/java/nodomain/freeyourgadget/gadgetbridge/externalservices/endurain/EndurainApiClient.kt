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

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.net.toUri
import com.google.gson.Gson
import nodomain.freeyourgadget.gadgetbridge.GBApplication
import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.gadgetbridge.model.ActivityKind
import nodomain.freeyourgadget.gadgetbridge.util.InternetUtils
import nodomain.freeyourgadget.gadgetbridge.util.StringResponse
import nodomain.freeyourgadget.gadgetbridge.util.gson.GsonSerialized
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import kotlin.math.abs
import java.util.concurrent.ConcurrentHashMap

enum class EndurainAuthType {
    NONE,
    AUTH_TOKEN,
    REFRESH_TOKEN
}

/**
 * Any answer of Endurain's sign-in routes. Up to 0.20 a login answers tokens or `mfa_required`;
 * from 0.21 every answer names its [next_step] (`mfa`, `password_change`, `exchange` or `tokens`)
 * and carries the members of that step.
 */
@GsonSerialized
data class EndurainLoginResponse(
    val next_step: String? = null,
    val session_id: String? = null,
    val access_token: String? = null,
    val refresh_token: String? = null,
    val expires_in: Int? = null,
    val refresh_token_expires_in: Int? = null,
    val token_type: String? = null,
    val mfa_challenge: String? = null,
    val methods: List<String>? = null,
    val password_change_challenge: String? = null,
    val device_id: String? = null,
    val mfa_required: Boolean? = null,
    val username: String? = null,
    val detail: String? = null,
    /** The problem type of a refusal from 0.20 on, such as `urn:endurain:error:session-ended`. */
    val type: String? = null
)

/**
 * Outcome of a logout: whether the server confirmed it, and from 0.21 where the identity provider
 * session it signed in through can be ended too (`idp_logout_url`), when it has one.
 */
data class EndurainLogout(val confirmed: Boolean, val idpLogoutUrl: String?)

/** A sign-in answer together with its HTTP status, which tells a wrong code from an ended sign-in. */
data class EndurainAuthReply(
    val statusCode: Int?,
    val response: EndurainLoginResponse?
)

/** The MFA step up to 0.20, which names the account. */
@GsonSerialized
data class EndurainMfaVerifyRequest(
    val username: String,
    val mfa_code: String
)

/** The MFA step from 0.21, which names the challenge the previous step handed out. */
@GsonSerialized
data class EndurainMfaChallengeRequest(
    val mfa_challenge: String,
    val mfa_code: String
)

@GsonSerialized
data class EndurainTokenExchangeRequest(
    val code_verifier: String
)

/** The password-change step of a 0.21 sign-in. */
@GsonSerialized
data class EndurainPasswordChangeRequest(
    val password_change_challenge: String,
    val password: String
)

/** A page of identity providers, as `GET /public/idp` answers from 0.21. */
@GsonSerialized
data class EndurainIdentityProviderPage(
    val items: List<EndurainIdentityProvider>? = null
)

/** How a mobile client names its session to `/auth/refresh` and `/auth/logout` from 0.21. */
@GsonSerialized
data class EndurainRefreshTokenRequest(
    val refresh_token: String
)

/**
 * The parts of an Endurain activity that the user owns rather than the uploaded file: everything
 * that has to be carried over by hand when an activity is re-created from a new track.
 *
 * [activityType] and [visibility] are integers up to 0.20 and names from 0.21, kept as the string
 * the server sent. [version] is the row version an edit or delete is made against (`If-Match`),
 * which servers before 0.20 do not have.
 *
 * [hasUserContent] reports whether the user has written anything of their own on the activity,
 * which is the signal for refusing to destroy it.
 */
data class EndurainActivityDetails(
    val name: String?,
    val activityType: String?,
    val description: String?,
    val privateNotes: String?,
    val gearId: String?,
    val visibility: String?,
    val hideFlags: Map<String, Boolean>,
    val version: Int? = null
) {
    val hasUserContent: Boolean
        get() = !description.isNullOrBlank() || !privateNotes.isNullOrBlank() || gearId != null
}

/**
 * Result of looking an activity up. [Gone] exists because an activity that is merely absent has
 * to be told apart from a request that failed: the first is re-uploaded, the second retried. See
 * [EndurainApiClient.activityLookupOf].
 */
sealed interface EndurainActivityLookup {
    data class Found(val details: EndurainActivityDetails) : EndurainActivityLookup
    object Gone : EndurainActivityLookup
    object Failed : EndurainActivityLookup
}

/**
 * Result of looking for the activity that starts at a given instant; see
 * [EndurainApiClient.findActivityStartingAt]. [Found.mediaIds] are the ids of its media.
 */
sealed interface EndurainActivitySearch {
    data class Found(val activityId: String, val mediaIds: List<String>) : EndurainActivitySearch
    object NotFound : EndurainActivitySearch
    object Failed : EndurainActivitySearch
}

/** What an upload job (0.20 on) says so far, read from its `status`, `activity_ids` and `error_code`. */
internal sealed interface EndurainJobOutcome {
    data class Created(val activityId: String) : EndurainJobOutcome
    data class Failed(val reason: String?) : EndurainJobOutcome
    object Running : EndurainJobOutcome
}

/**
 * A photo or video attached to an Endurain activity. Ids are integers up to 0.20 and UUIDs from
 * 0.21, so both are kept as the string the server sent.
 */
data class EndurainActivityMedia(
    val id: String,
    val activityId: String
)

@GsonSerialized
data class EndurainIdentityProvider(
    val id: String,
    val name: String,
    val slug: String
)

/**
 * Endurain's API. From 0.20 every activity route moved: an upload becomes a job that is polled for
 * the activity it created, an edit is a `PATCH` on the activity, and media live under it. Which
 * routes a server takes is read from the version it reports; see [usesResourceRoutes].
 */
class EndurainApiClient(
    private val baseUrl: String,
    private val tokenManager: EndurainTokenManager
) {
    private val gson = Gson()
    private val LOG = LoggerFactory.getLogger(EndurainApiClient::class.java)

    /**
     * The version this server reports. Asked again once the one known is [VERSION_MAX_AGE_MILLIS]
     * old, so a server upgraded while the app runs is followed, and whenever [fetchVersion] runs.
     * When asking fails, the version known last is kept. Blocking.
     */
    private fun serverVersion(): String? {
        val known = VERSION_BY_SERVER[baseUrl]
        val now = System.currentTimeMillis()
        if (known != null && now - known.readAt < VERSION_MAX_AGE_MILLIS) {
            return known.version
        }
        fetchVersion()?.let { return it }
        if (known == null) return null
        // Kept for a while longer, so a server that cannot be reached is not asked on every call.
        VERSION_BY_SERVER[baseUrl] = known.copy(readAt = now - VERSION_MAX_AGE_MILLIS + VERSION_RETRY_MILLIS)
        return known.version
    }

    /**
     * Whether this server takes the 0.20 routes. A server whose version cannot be read is given
     * the older routes. Blocking.
     */
    private fun resourceRoutes(): Boolean = serverVersion()?.let { usesResourceRoutes(it) } ?: false

    /**
     * Whether this server signs in the 0.21 way: PKCE on the password login, every answer naming
     * its `next_step`, and the refresh token sent in the body. A server whose version cannot be
     * read is given the older sign-in. Blocking.
     */
    fun usesSignInSteps(): Boolean = serverVersion()?.let { Companion.usesSignInSteps(it) } ?: false

    /**
     * Whether this server takes the 0.21 shapes beyond the sign-in: the `/jobs` route and
     * activity types sent by name. Blocking.
     */
    private fun usesV021Api(): Boolean = serverVersion()?.let { isAtLeast(it, 21) } ?: false

    /**
     * Whether [id] is an integer id from Endurain up to 0.20 on a server that is now 0.21 or
     * later, whose upgrade converted every id to a UUID without keeping a mapping: it names
     * nothing there any more, and asking about it is answered 422. Blocking.
     */
    fun isOutdatedId(id: String): Boolean = isLegacyId(id) && usesV021Api()

    /** Ids are integers up to 0.20 and UUIDs from 0.21; either is kept as the string the server sent. */
    private fun activityPath(activityId: String) = "$baseUrl/api/v1/activities/${Uri.encode(activityId)}"

    /**
     * Where an upload job is read: `/activities/ingestion-jobs/{id}` on 0.20, `/jobs/{id}` from
     * 0.21. Blocking.
     */
    private fun jobPath(jobId: String): String {
        return if (usesV021Api()) "$baseUrl/api/v1/jobs/${Uri.encode(jobId)}"
        else "$baseUrl/api/v1/activities/ingestion-jobs/${Uri.encode(jobId)}"
    }

    /**
     * Build headers with authentication tokens
     */
    private fun buildHeaders(auth: EndurainAuthType): MutableMap<String, String> {
        val headers = mutableMapOf("X-Client-Type" to "mobile")

        when (auth) {
            EndurainAuthType.AUTH_TOKEN -> {
                tokenManager.getAccessToken()?.let { token ->
                    headers["Authorization"] = "Bearer $token"
                }
            }
            EndurainAuthType.REFRESH_TOKEN -> {
                tokenManager.getRefreshToken()?.let { token ->
                    headers["Authorization"] = "Bearer $token"
                }
            }
            else -> {}
        }

        return headers
    }

    /**
     * The settings the server shows before signing in (which sign-in methods it offers), or null
     * when they cannot be read. [onError] receives the network reason of a request that failed.
     * The route is `/public/server_settings` up to 0.20 and `/public/server-settings` from 0.21.
     * Blocking.
     */
    fun getPublicServerSettings(onError: (reason: String) -> Unit = {}): JSONObject? {
        val path = if (usesSignInSteps()) "public/server-settings" else "public/server_settings"
        return InternetUtils.doJsonRequest(
            uri = "$baseUrl/api/v1/$path".toUri(),
            requestHeaders = buildHeaders(EndurainAuthType.NONE),
            onError = onError
        )
    }

    /**
     * Headers for a 0.21 sign-in step: the device id this server gave on an earlier sign-in, so
     * signing in again from this phone is not reported to the user as a new device.
     */
    private fun signInHeaders(): MutableMap<String, String> = buildHeaders(EndurainAuthType.NONE).apply {
        if (usesSignInSteps()) {
            tokenManager.getDeviceId(baseUrl)?.let { put("X-Device-Id", it) }
        }
    }

    /** Keeps the device id a sign-in answer carries, for [signInHeaders]. */
    private fun rememberDeviceId(response: EndurainLoginResponse?) {
        response?.device_id?.takeIf { it.isNotBlank() }?.let { tokenManager.saveDeviceId(baseUrl, it) }
    }

    /**
     * Username/Password Login. From 0.21 a mobile client must send [codeChallenge] (S256) with
     * the credentials, and the sign-in ends in a session to exchange with its verifier.
     */
    fun login(username: String, password: String, codeChallenge: String? = null): EndurainLoginResponse? {
        try {
            val uri = "$baseUrl/api/v1/auth/login".toUri()

            // Form-encoded body
            var body = "username=${Uri.encode(username)}&password=${Uri.encode(password)}"
            if (codeChallenge != null) {
                body += "&code_challenge=${Uri.encode(codeChallenge)}&code_challenge_method=S256"
            }

            val headers = signInHeaders()
            headers["Content-Type"] = "application/x-www-form-urlencoded"

            // Not redirected: the body carries the credentials.
            val responseText = InternetUtils.doStringRequestNoRedirects(
                uri = uri,
                method = "POST",
                requestHeaders = headers,
                body = body
            ).body

            return if (responseText != null) {
                gson.fromJson(responseText, EndurainLoginResponse::class.java).also { rememberDeviceId(it) }
            } else {
                LOG.error("Login failed: empty response")
                null
            }
        } catch (e: Exception) {
            LOG.error("Login error", e)
            return null
        }
    }

    /**
     * MFA Verification
     */
    fun verifyMfa(username: String, mfaCode: String): EndurainLoginResponse? {
        try {
            val uri = "$baseUrl/api/v1/auth/mfa/verify".toUri()

            val request = EndurainMfaVerifyRequest(username, mfaCode)
            val body = gson.toJson(request)

            val headers = buildHeaders(EndurainAuthType.NONE)
            headers["Content-Type"] = "application/json"

            // Not redirected: the body carries the credentials.
            val responseText = InternetUtils.doStringRequestNoRedirects(
                uri = uri,
                method = "POST",
                requestHeaders = headers,
                body = body
            ).body

            return if (responseText != null) {
                gson.fromJson(responseText, EndurainLoginResponse::class.java)
            } else {
                LOG.error("MFA verification failed: empty response")
                null
            }
        } catch (e: Exception) {
            LOG.error("MFA verification error", e)
            return null
        }
    }

    /**
     * The MFA step of a 0.21 sign-in: [mfaChallenge] comes from the step before. A wrong code is
     * answered 400 and keeps the challenge; a sign-in that ended (third wrong code, or expired)
     * is answered 401 and has to start over.
     */
    fun verifyMfaChallenge(mfaChallenge: String, mfaCode: String): EndurainAuthReply {
        try {
            val headers = signInHeaders()
            headers["Content-Type"] = "application/json"
            val response = InternetUtils.doStringRequestNoRedirects(
                uri = "$baseUrl/api/v1/auth/mfa/verify".toUri(),
                method = "POST",
                requestHeaders = headers,
                body = gson.toJson(EndurainMfaChallengeRequest(mfaChallenge, mfaCode))
            )
            val answer = parseLoginResponse(response.body).also { rememberDeviceId(it) }
            return EndurainAuthReply(response.statusCode, answer)
        } catch (e: Exception) {
            LOG.error("MFA verification error", e)
            return EndurainAuthReply(null, null)
        }
    }

    /**
     * The body that names the session to `/auth/refresh` and `/auth/logout`: empty up to 0.20,
     * where the refresh token goes in the `Authorization` header, and the refresh token itself
     * from 0.21, where that header carries access tokens only. Null when there is no refresh
     * token to send to a 0.21 server.
     */
    private fun refreshTokenRequest(): Pair<MutableMap<String, String>, String>? {
        val headers: MutableMap<String, String>
        val body: String
        if (usesSignInSteps()) {
            val token = tokenManager.getRefreshToken() ?: return null
            headers = buildHeaders(EndurainAuthType.NONE)
            body = gson.toJson(EndurainRefreshTokenRequest(token))
        } else {
            headers = buildHeaders(EndurainAuthType.REFRESH_TOKEN)
            body = "{}"
        }
        headers["Content-Type"] = "application/json"
        return headers to body
    }

    /**
     * Token Refresh. The status tells a refresh token the server refused for good apart from a
     * request that failed; see [isSessionEnded].
     */
    fun refreshToken(): EndurainAuthReply {
        try {
            val uri = "$baseUrl/api/v1/auth/refresh".toUri()

            fun send(): StringResponse? {
                val (headers, body) = refreshTokenRequest() ?: return null
                // Not redirected: from 0.21 the body carries the refresh token.
                return InternetUtils.doStringRequestNoRedirects(
                    uri = uri,
                    method = "POST",
                    requestHeaders = headers,
                    body = body
                )
            }

            var response = send() ?: run {
                LOG.error("Token refresh failed: no refresh token stored")
                return EndurainAuthReply(null, null)
            }
            if (response.statusCode == 422 && !usesSignInSteps() &&
                fetchVersion()?.let { Companion.usesSignInSteps(it) } == true
            ) {
                // Upgraded to 0.21 since its version was read: the token goes in the body now.
                LOG.info("Endurain {} now signs in the 0.21 way, refreshing again", baseUrl)
                response = send() ?: return EndurainAuthReply(null, null)
            }
            if (response.body == null) {
                LOG.error("Token refresh failed: no answer")
            }
            return EndurainAuthReply(response.statusCode, parseLoginResponse(response.body))
        } catch (e: Exception) {
            LOG.error("Token refresh error", e)
            return EndurainAuthReply(null, null)
        }
    }

    /**
     * Ends the session on the server; see [EndurainLogout]. The session is named by the refresh
     * token (see [refreshTokenRequest]): the access token answers 401. The stored tokens are left
     * to the caller.
     */
    fun logout(): EndurainLogout {
        return try {
            val (headers, body) = refreshTokenRequest() ?: run {
                LOG.warn("Logout: no refresh token stored, no session to end")
                return EndurainLogout(true, null)
            }
            // Not redirected: from 0.21 the body carries the refresh token.
            val response = InternetUtils.doStringRequestNoRedirects(
                uri = "$baseUrl/api/v1/auth/logout".toUri(),
                method = "POST",
                requestHeaders = headers,
                body = body
            )
            val confirmed = response.statusCode?.let { it in 200..299 } == true
            if (!confirmed) {
                LOG.warn("Logout answered {}", response.statusCode)
            }
            EndurainLogout(confirmed, if (confirmed) idpLogoutUrlOf(response.body) else null)
        } catch (e: Exception) {
            LOG.error("Logout error", e)
            EndurainLogout(false, null)
        }
    }

    /**
     * Get list of available identity providers
     */
    fun getIdentityProviders(): List<EndurainIdentityProvider>? {
        try {
            // A bare array up to 0.20; from 0.21 a page, asked for in full.
            val page = usesSignInSteps()
            val uri = if (page) "$baseUrl/api/v1/public/idp".toUri().buildUpon()
                .appendQueryParameter("num_records", MAX_PAGE_RECORDS.toString())
                .build()
            else "$baseUrl/api/v1/public/idp".toUri()

            val headers = buildHeaders(EndurainAuthType.NONE)
            headers["Content-Type"] = "application/json"

            val responseText = InternetUtils.doStringRequest(
                uri = uri,
                requestHeaders = headers
            )

            return if (responseText != null) {
                parseIdentityProviders(responseText, page)
            } else {
                LOG.error("Failed to fetch identity providers")
                null
            }
        } catch (e: Exception) {
            LOG.error("Error fetching identity providers", e)
            return null
        }
    }

    /**
     * The password-change step of a 0.21 sign-in, for an account whose password an administrator
     * set: [challenge] comes from the step before. A password the account's policy refuses is
     * answered 422 and keeps the challenge; an expired or used challenge is answered 401.
     */
    fun completePasswordChange(challenge: String, password: String): EndurainAuthReply {
        try {
            val headers = signInHeaders()
            headers["Content-Type"] = "application/json"
            val response = InternetUtils.doStringRequestNoRedirects(
                uri = "$baseUrl/api/v1/auth/password-change".toUri(),
                method = "POST",
                requestHeaders = headers,
                body = gson.toJson(EndurainPasswordChangeRequest(challenge, password))
            )
            val answer = parseLoginResponse(response.body).also { rememberDeviceId(it) }
            return EndurainAuthReply(response.statusCode, answer)
        } catch (e: Exception) {
            LOG.error("Password change error", e)
            return EndurainAuthReply(null, null)
        }
    }

    /**
     * Exchanges a sign-in session for tokens with the PKCE [codeVerifier]. Up to 0.20 only SSO
     * sign-ins have one, at `/public/idp/session/{id}/tokens`; from 0.21 password and SSO sign-ins
     * alike, at `/auth/sessions/{id}/tokens`, and an SSO account with MFA is answered the `mfa`
     * step instead of tokens.
     */
    fun exchangeSession(sessionId: String, codeVerifier: String): EndurainLoginResponse? {
        try {
            val path = if (usesSignInSteps()) "auth/sessions/${Uri.encode(sessionId)}/tokens"
            else "public/idp/session/${Uri.encode(sessionId)}/tokens"
            val uri = "$baseUrl/api/v1/$path".toUri()

            val request = EndurainTokenExchangeRequest(codeVerifier)
            val body = gson.toJson(request)

            val headers = signInHeaders()
            headers["Content-Type"] = "application/json"

            val response = InternetUtils.doStringRequestNoRedirects(
                uri = uri,
                method = "POST",
                requestHeaders = headers,
                body = body
            )

            if (response.statusCode !in 200..299) {
                LOG.error("Session token exchange failed (status {}): {}", response.statusCode, detailOf(response.body))
            }
            return parseLoginResponse(response.body).also { rememberDeviceId(it) }
        } catch (e: Exception) {
            LOG.error("Session token exchange error", e)
            return null
        }
    }

    /** Reads a sign-in answer, or null when there is none or it is not JSON. */
    private fun parseLoginResponse(text: String?): EndurainLoginResponse? =
        try {
            text?.let { gson.fromJson(it, EndurainLoginResponse::class.java) }
        } catch (e: Exception) {
            LOG.error("Cannot read the sign-in answer", e)
            null
        }

    /**
     * Generic authenticated API request
     */
    fun doAuthenticatedRequest(
        endpoint: String,
        method: String = "GET",
        body: String? = null
    ): String? {
        try {
            val uri = "$baseUrl$endpoint".toUri()

            val headers = buildHeaders(EndurainAuthType.AUTH_TOKEN)
            headers["Content-Type"] = "application/json"

            return InternetUtils.doStringRequest(
                uri = uri,
                method = method,
                requestHeaders = headers,
                body = body
            )
        } catch (e: Exception) {
            LOG.error("Authenticated request error", e)
            return null
        }
    }

    /**
     * Upload an activity file. Endurain accepts FIT or GPX; Gadgetbridge currently always sends
     * FIT (built from the workout). [callback] receives the new activity id on success, or a
     * null id plus a human-readable [reason] on failure.
     */
    fun uploadActivity(file: File, callback: (id: String?, reason: String?) -> Unit) {
        Thread {
            try {
                if (resourceRoutes()) {
                    uploadThroughJob(file, callback)
                    return@Thread
                }
                val uri = "$baseUrl/api/v1/activities/create/upload".toUri()
                val headers = buildHeaders(EndurainAuthType.AUTH_TOKEN)

                InternetUtils.uploadBinaryFile(
                    uri = uri,
                    file = file,
                    requestHeaders = headers
                ) { success, statusCode, responseText, reason ->
                    if (success && statusCode != null && statusCode in 200..299 && responseText != null) {
                        LOG.debug("Response $statusCode from Endurain: $responseText")
                        val jsonArray = JSONArray(responseText)
                        val firstObject = jsonArray.getJSONObject(0)
                        callback(idOf(firstObject.opt("id")), null)
                    } else {
                        LOG.error("Activity upload failed (status {}, reason {})", statusCode, reason)
                        callback(null, reason ?: statusCode?.let { "HTTP $it" })
                    }
                }
            } catch (e: Exception) {
                LOG.error("Activity upload error", e)
                callback(null, e.localizedMessage)
            }
        }.start()
    }

    /**
     * Uploads [file] the 0.20 way: the server answers 202 with a job, which is polled until it
     * names the activity it created. Blocking.
     *
     * The `Idempotency-Key` is the file's own fingerprint, so a retry after a lost answer or a job
     * that outlived [JOB_WAIT_MILLIS] is handed back the job the first attempt started rather than
     * a second one. The server keeps the key for as long as it keeps the job, and still answers
     * with that job after the user deleted its activity
     * (<https://github.com/endurain-project/endurain/issues/843>). A job naming an activity that is
     * gone is therefore uploaded again under a key that also names that activity (see
     * [idempotencyKeyFor]).
     */
    private fun uploadThroughJob(file: File, callback: (id: String?, reason: String?) -> Unit) {
        val fingerprint = sha256Hex(file)
        var replaced: String? = null
        repeat(MAX_REPLAYED_JOBS) {
            val outcome = runUploadJob(file, idempotencyKeyFor(fingerprint, replaced))
            if (outcome !is EndurainJobOutcome.Created) {
                return callback(null, (outcome as? EndurainJobOutcome.Failed)?.reason)
            }
            if (getActivityDetails(outcome.activityId) !is EndurainActivityLookup.Gone) {
                return callback(outcome.activityId, null)
            }
            LOG.info("Endurain answered the upload with deleted activity {}, uploading it as a new one", outcome.activityId)
            replaced = outcome.activityId
        }
        callback(null, null)
    }

    /**
     * Uploads [file] under [idempotencyKey] and polls the job until it names an activity, fails, or
     * outlives [JOB_WAIT_MILLIS]. Blocking. Never answers [EndurainJobOutcome.Running].
     */
    private fun runUploadJob(file: File, idempotencyKey: String): EndurainJobOutcome {
        var job: JSONObject? = null
        var failure: String? = null
        var keyRefused = false
        var jobLocation: String? = null
        var retryAfter: Long? = null
        fun post(version: String?) {
            val headers = buildHeaders(EndurainAuthType.AUTH_TOKEN)
            headers["Idempotency-Key"] = idempotencyKeyHeaderOf(idempotencyKey, version)
            InternetUtils.uploadBinaryFile(
                uri = "$baseUrl/api/v1/activities/upload".toUri(),
                file = file,
                requestHeaders = headers,
                onHeaders = { answered ->
                    jobLocation = headerOf(answered, "Content-Location")
                    retryAfter = retryAfterMillisOf(headerOf(answered, "Retry-After"))
                }
            ) { success, statusCode, responseText, reason ->
                if (success && statusCode != null && statusCode in 200..299) {
                    job = jsonObjectOrNull(responseText)
                } else {
                    LOG.error("Activity upload failed (status {}): {}", statusCode,
                        detailOf(responseText) ?: reason)
                    val type = jsonObjectOrNull(responseText)?.optString("type")
                    keyRefused = statusCode == 400 && type == IDEMPOTENCY_KEY_INVALID_TYPE
                    // Too many uploads open, the same one still running (409) or a rate limit
                    // (429) pass on their own, so they fail without a reason: the next run tries
                    // again without telling the user. Anything else, a file too large (413) or of
                    // a type the server does not take (415) among them, says why.
                    failure = when {
                        isBusy(statusCode) -> null
                        type == MFA_ENROLMENT_REQUIRED_TYPE ->
                            GBApplication.getContext().getString(R.string.endurain_mfa_enrolment_required)
                        else -> detailOf(responseText) ?: reason ?: statusCode?.let { "HTTP $it" }
                    }
                }
            }
        }
        post(serverVersion())
        if (keyRefused) {
            // A server upgraded to 0.22 since its version was read takes only a quoted key.
            LOG.info("Endurain refused the idempotency key, reading its version again")
            fetchVersion()?.let { post(it) }
        }
        var current = job ?: return EndurainJobOutcome.Failed(failure)
        // Where the server says the job is read (0.21 on), which stays right when the version
        // read earlier is out of date; else where this version keeps its jobs.
        val pollUri = (jobLocationOf(baseUrl, jobLocation) ?: jobPath(current.optString("id"))).toUri()
        var wait = retryAfter ?: JOB_POLL_MILLIS
        val deadline = System.currentTimeMillis() + JOB_WAIT_MILLIS
        while (true) {
            when (val outcome = jobOutcomeOf(current)) {
                is EndurainJobOutcome.Created -> return outcome
                is EndurainJobOutcome.Failed -> {
                    LOG.error("Endurain could not import the upload: {}", outcome.reason)
                    return outcome
                }
                EndurainJobOutcome.Running -> Unit
            }
            if (System.currentTimeMillis() + wait > deadline) {
                LOG.warn("Endurain upload job {} still running, leaving it to the next attempt", current.optString("id"))
                return EndurainJobOutcome.Failed(GBApplication.getContext().getString(R.string.auto_upload_timed_out))
            }
            Thread.sleep(wait)
            val response = InternetUtils.doStringRequestWithStatus(
                uri = pollUri,
                requestHeaders = buildHeaders(EndurainAuthType.AUTH_TOKEN)
            )
            wait = retryAfterMillisOf(response.header("Retry-After")) ?: JOB_POLL_MILLIS
            if (isBusy(response.statusCode)) {
                // Rate limited: the job runs on regardless, so it is asked about again.
                LOG.info("Reading Endurain upload job {} was refused for now ({})", current.optString("id"),
                    response.statusCode)
                continue
            }
            current = response.takeIf { it.statusCode in 200..299 }
                ?.let { jsonObjectOrNull(it.body) }
                ?: return EndurainJobOutcome.Failed(detailOf(response.body) ?: response.statusCode?.let { "HTTP $it" })
        }
    }

    /**
     * Upload activity photo. [callback], when provided, fires with the id of the created media
     * entry, or null on failure, so callers off the main thread (the auto-upload worker's photo
     * sync) can wait for the result and remember which entry to replace later.
     */
    fun uploadActivityPhoto(activityId: String, file: File, callback: ((mediaId: String?) -> Unit)? = null) {
        Thread {
            var converted: File? = null
            try {
                val uploadFile = if (file.extension.lowercase() in ALLOWED_PHOTO_EXTENSIONS) {
                    file
                } else {
                    converted = convertToJpeg(file)
                    if (converted == null) {
                        callback?.invoke(null)
                        return@Thread
                    }
                    converted
                }
                val uri = (if (resourceRoutes()) "${activityPath(activityId)}/media"
                else "$baseUrl/api/v1/activities_media/upload/activity_id/${Uri.encode(activityId)}").toUri()
                val headers = buildHeaders(EndurainAuthType.AUTH_TOKEN)

                InternetUtils.uploadBinaryFile(
                    uri = uri,
                    file = uploadFile,
                    requestHeaders = headers
                ) { success, statusCode, responseText, reason ->
                    if (success && statusCode in 200..299 && responseText != null) {
                        LOG.debug("Response ($statusCode) from Endurain: $responseText")
                        val mediaId = try {
                            idOf(JSONObject(responseText).opt("id"))
                        } catch (e: Exception) {
                            LOG.warn("Could not read media id from Endurain response", e)
                            null
                        }
                        callback?.invoke(mediaId)
                    } else {
                        LOG.error("Activity photo upload to Endurain failed. Response ($statusCode, reason {}) received: $responseText", reason)
                        callback?.invoke(null)
                    }
                }
            } catch (e: Exception) {
                LOG.error("Activity photo upload error", e)
                callback?.invoke(null)
            } finally {
                converted?.delete()
            }
        }.start()
    }

    /** Re-encodes [file] as a JPEG in the cache directory, or answers null when it cannot be decoded. */
    private fun convertToJpeg(file: File): File? {
        val bitmap = BitmapFactory.decodeFile(file.path)
        if (bitmap == null) {
            LOG.warn("Cannot decode photo {} to convert it for Endurain", file.name)
            return null
        }
        return try {
            val jpeg = File.createTempFile("endurain_photo", ".jpg", GBApplication.getContext().cacheDir)
            val written = jpeg.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            if (!written) {
                LOG.warn("Cannot encode photo {} as JPEG for Endurain", file.name)
                jpeg.delete()
                return null
            }
            LOG.debug("Converted photo {} to JPEG for Endurain", file.name)
            jpeg
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Looks among the caller's own activities (0.21 on) for the one that starts at [startMillis],
     * which is how an activity is found again once its id changed: the 0.21 upgrade gave every
     * activity a UUID and kept no mapping from the old ids. The list is filtered by local day, so
     * the days either side of the UTC one are asked for too. The closest start within
     * [START_MATCH_MILLIS] wins. Blocking.
     */
    fun findActivityStartingAt(startMillis: Long): EndurainActivitySearch {
        try {
            val day = Instant.ofEpochMilli(startMillis).atOffset(ZoneOffset.UTC).toLocalDate()
            val uri = "$baseUrl/api/v1/activities".toUri().buildUpon()
                .appendQueryParameter("start_date", day.minusDays(1).toString())
                .appendQueryParameter("end_date", day.plusDays(1).toString())
                .appendQueryParameter("num_records", MAX_PAGE_RECORDS.toString())
                .build()
            val response = InternetUtils.doStringRequestWithStatus(
                uri = uri,
                requestHeaders = buildHeaders(EndurainAuthType.AUTH_TOKEN)
            )
            if (response.statusCode !in 200..299 || response.body == null) {
                LOG.error("Listing activities around {} failed (status {})", day, response.statusCode)
                return EndurainActivitySearch.Failed
            }
            return activityStartingAt(response.body, startMillis)
        } catch (e: Exception) {
            LOG.error("Error looking for the activity starting at {}", startMillis, e)
            return EndurainActivitySearch.Failed
        }
    }

    /** Reads back the user-owned parts of [activityId]. An [isOutdatedId] is [EndurainActivityLookup.Gone]. */
    fun getActivityDetails(activityId: String): EndurainActivityLookup {
        try {
            if (isOutdatedId(activityId)) {
                LOG.info("Endurain activity {} is an id from before 0.21, which names nothing now", activityId)
                return EndurainActivityLookup.Gone
            }
            val response = InternetUtils.doStringRequestWithStatus(
                uri = activityPath(activityId).toUri(),
                requestHeaders = buildHeaders(EndurainAuthType.AUTH_TOKEN)
            )
            return activityLookupOf(response.statusCode, response.body).also {
                when (it) {
                    is EndurainActivityLookup.Gone -> LOG.info("Endurain activity {} no longer exists", activityId)
                    is EndurainActivityLookup.Failed ->
                        LOG.error("Reading activity {} failed (status {})", activityId, response.statusCode)
                    is EndurainActivityLookup.Found -> Unit
                }
            }
        } catch (e: Exception) {
            LOG.error("Error reading activity {}", activityId, e)
            return EndurainActivityLookup.Failed
        }
    }

    /**
     * Deletes an activity and everything derived from it; one that is already gone counts as
     * deleted. Up to 0.19 the endpoint answers 200 with a message body, from 0.20 204.
     *
     * From 0.21 the delete names the version it was decided on (`If-Match`): that of [details]
     * when the caller has just read them, else the one read here. An activity changed since (412)
     * is not deleted, so the caller's decision is taken again on what it holds now.
     */
    fun deleteActivity(activityId: String, details: EndurainActivityDetails? = null): Boolean {
        try {
            if (!resourceRoutes()) {
                val response = InternetUtils.doStringRequestWithStatus(
                    uri = "${activityPath(activityId)}/delete".toUri(),
                    method = "DELETE",
                    requestHeaders = buildHeaders(EndurainAuthType.AUTH_TOKEN)
                )
                return deleteSucceeded(activityId, response)
            }
            val version = details?.version ?: when (val read = getActivityDetails(activityId)) {
                is EndurainActivityLookup.Found -> read.details.version
                is EndurainActivityLookup.Gone -> return true
                is EndurainActivityLookup.Failed -> return false
            }
            val response = InternetUtils.doStringRequestWithStatus(
                uri = activityPath(activityId).toUri(),
                method = "DELETE",
                requestHeaders = ifMatchHeaders(version)
            )
            return deleteSucceeded(activityId, response)
        } catch (e: Exception) {
            LOG.error("Error deleting activity {}", activityId, e)
            return false
        }
    }

    private fun deleteSucceeded(activityId: String, response: StringResponse): Boolean {
        if (isActivityNotFound(response.statusCode, response.body)) {
            LOG.info("Endurain activity {} was already deleted", activityId)
            return true
        }
        if (response.statusCode !in 200..299) {
            LOG.error("Deleting activity {} failed (status {}): {}", activityId, response.statusCode, response.body)
            return false
        }
        return true
    }

    /**
     * Sends a write of [activityId] made against [version], naming it in `If-Match`; no header
     * when the server gave the row no version. A 412 means the activity changed since it was
     * read, so the write is sent once more against the version read afresh: fit only for a write
     * that should win over that change, as setting the name and type from the workout does.
     * Blocking.
     */
    private fun sendIfMatch(
        activityId: String,
        version: Int?,
        send: (headers: MutableMap<String, String>) -> StringResponse
    ): StringResponse {
        val response = send(ifMatchHeaders(version))
        if (response.statusCode != 412) return response
        val fresh = getActivityDetails(activityId) as? EndurainActivityLookup.Found ?: return response
        LOG.info("Endurain activity {} changed since it was read, writing against version {}",
            activityId, fresh.details.version)
        return send(ifMatchHeaders(fresh.details.version))
    }

    private fun ifMatchHeaders(version: Int?): MutableMap<String, String> =
        buildHeaders(EndurainAuthType.AUTH_TOKEN).apply {
            version?.let { put("If-Match", ifMatchOf(it)) }
        }

    /**
     * Restores the user-owned fields of [details] onto [activityId], for an activity that has
     * just been re-created from a new track. [name] and [activityKind] come from the local
     * workout and win over what [details] carried.
     */
    fun restoreActivityDetails(
        activityId: String,
        activityKind: ActivityKind,
        name: String?,
        details: EndurainActivityDetails
    ): Boolean {
        val fields = JSONObject().apply {
            put("activity_type", activityTypeOf(activityKind))
            displayNameOf(name)?.let { put("name", it) }
            details.description?.let { put("description", it) }
            details.privateNotes?.let { put("private_notes", it) }
            details.gearId?.let { put("gear_id", jsonIdOf(it)) }
            details.visibility?.let { put("visibility", jsonEnumOf(it)) }
            for ((flag, value) in details.hideFlags) {
                put(flag, value)
            }
        }
        return writeActivity(activityId, fields)
    }

    /**
     * Writes [fields] onto [activityId], leaving the others alone. Up to 0.19 that is
     * `PUT /activities/edit` with the id in the body; from 0.20 a `PATCH` on the activity, which
     * refuses an `id` (or any other unknown key) in the body with a 422, and which from 0.21 has
     * to name the version it was made against (`If-Match`, else 428), read here first.
     */
    private fun writeActivity(activityId: String, fields: JSONObject): Boolean {
        try {
            val response = if (resourceRoutes()) {
                val version = when (val read = getActivityDetails(activityId)) {
                    is EndurainActivityLookup.Found -> read.details.version
                    // Nothing left to set the fields on, and nothing a retry would change.
                    is EndurainActivityLookup.Gone -> return true
                    is EndurainActivityLookup.Failed -> return false
                }
                sendIfMatch(activityId, version) { headers ->
                    headers["Content-Type"] = "application/json"
                    InternetUtils.doStringRequestWithStatus(
                        uri = activityPath(activityId).toUri(),
                        method = "PATCH",
                        requestHeaders = headers,
                        body = fields.toString()
                    )
                }
            } else {
                fields.put("id", jsonIdOf(activityId))
                val headers = buildHeaders(EndurainAuthType.AUTH_TOKEN)
                headers["Content-Type"] = "application/json"
                InternetUtils.doStringRequestWithStatus(
                    uri = "$baseUrl/api/v1/activities/edit".toUri(),
                    method = "PUT",
                    requestHeaders = headers,
                    body = fields.toString()
                )
            }
            if (response.statusCode !in 200..299) {
                LOG.error("Editing activity {} failed (status {}): {}", activityId, response.statusCode,
                    detailOf(response.body))
                return false
            }
            return true
        } catch (e: Exception) {
            LOG.error("Error editing activity {}", activityId, e)
            return false
        }
    }

    /**
     * Media currently attached to [activityId], or null when the request failed. An activity
     * with no media returns an empty list.
     */
    fun listActivityMedia(activityId: String): List<EndurainActivityMedia>? {
        try {
            val resourceRoutes = resourceRoutes()
            val uri = (if (resourceRoutes) "${activityPath(activityId)}/media"
            else "$baseUrl/api/v1/activities_media/activity_id/${Uri.encode(activityId)}").toUri()
            val response = InternetUtils.doStringRequestWithStatus(
                uri = uri,
                requestHeaders = buildHeaders(EndurainAuthType.AUTH_TOKEN)
            )
            if (response.statusCode !in 200..299 || response.body == null) {
                LOG.error("Listing media of activity {} failed (status {})", activityId, response.statusCode)
                return null
            }
            return parseMediaList(response.body, resourceRoutes)
        } catch (e: Exception) {
            LOG.error("Error listing media of activity {}", activityId, e)
            return null
        }
    }

    /**
     * Deletes the media entry [mediaId] of [activityId]. The endpoint answers 204 with no body.
     */
    fun deleteActivityMedia(activityId: String, mediaId: String): Boolean {
        try {
            val uri = (if (resourceRoutes()) "${activityPath(activityId)}/media/${Uri.encode(mediaId)}"
            else "$baseUrl/api/v1/activities_media/${Uri.encode(mediaId)}").toUri()
            val response = InternetUtils.doStringRequestWithStatus(
                uri = uri,
                method = "DELETE",
                requestHeaders = buildHeaders(EndurainAuthType.AUTH_TOKEN)
            )
            if (response.statusCode !in 200..299) {
                LOG.error("Deleting media {} failed (status {}): {}", mediaId, response.statusCode, response.body)
                return false
            }
            return true
        } catch (e: Exception) {
            LOG.error("Error deleting media {}", mediaId, e)
            return false
        }
    }

    /** Sets the activity type and, when [name] is not null, the name of [id]. */
    fun editActivity(id: String, activityKind: ActivityKind, name: String?): Boolean {
        val fields = JSONObject().apply {
            put("activity_type", activityTypeOf(activityKind))
            displayNameOf(name)?.let { put("name", it) }
        }
        return writeActivity(id, fields)
    }

    /**
     * Fetch server version string, and remember it as the version that decides which routes and
     * which sign-in this server is given, so a server upgraded since it was last asked is followed.
     */
    fun fetchVersion(): String? {
        try {
            val uri = "$baseUrl/api/v1/about".toUri()

            val headers = buildHeaders(EndurainAuthType.NONE)

            val result = InternetUtils.doJsonRequest(
                uri = uri,
                requestHeaders = headers,
            )
            return result?.getString("version")?.also {
                if (VERSION_BY_SERVER.put(baseUrl, KnownVersion(it, System.currentTimeMillis()))?.version != it) {
                    LOG.debug(
                        "Endurain {} reports {}, 0.20 routes: {}, 0.21 sign-in: {}",
                        baseUrl, it, usesResourceRoutes(it), Companion.usesSignInSteps(it)
                    )
                }
            }
        } catch (e: Exception) {
            LOG.error("Fetching server version error", e)
            return null
        }
    }

    /** Endurain's activity type for a workout whose kind it has no code for. */
    private val GENERIC_ACTIVITY_TYPE = 10

    /**
     * The activity type [kind] is sent as: the integer code of [activityLookup] up to 0.20, and
     * its name from 0.21, which refuses the integer with a 422. Blocking.
     */
    private fun activityTypeOf(kind: ActivityKind): Any {
        val code = activityLookup[kind.ordinal] ?: GENERIC_ACTIVITY_TYPE
        return if (usesV021Api()) activityTypeNameOf(code) else code
    }

    /** The only photo extensions Endurain accepts; anything else is answered 400 EXTENSION_NOT_ALLOWED. */
    private val ALLOWED_PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "png")

    /**
     * Lookup map to convert ActivityKind to the integer Endurain expects,
     * based on https://docs.endurain.com/developer-guide/supported-types/
     */
    val activityLookup = mapOf(
        ActivityKind.RUNNING.ordinal to 1,
        ActivityKind.TRAIL_RUN.ordinal to 2,
        ActivityKind.VIRTUAL_RUN.ordinal to 3,
        ActivityKind.CYCLING.ordinal to 4,
        ActivityKind.ROAD_BIKE.ordinal to 4,
        ActivityKind.GRAVEL_BIKE.ordinal to 5,
        ActivityKind.MOUNTAIN_BIKE.ordinal to 6,
        ActivityKind.POOL_SWIM.ordinal to 8,
        ActivityKind.SWIMMING_OPENWATER.ordinal to 9,
        ActivityKind.TRAINING.ordinal to 10,
        ActivityKind.WALKING.ordinal to 11,
        ActivityKind.HIKING.ordinal to 12,
        ActivityKind.ROWING.ordinal to 13,
        ActivityKind.YOGA.ordinal to 14,
        ActivityKind.SKIING.ordinal to 15,
        ActivityKind.SNOWBOARDING.ordinal to 17,
        ActivityKind.TRANSITION.ordinal to 18,
        ActivityKind.STRENGTH_TRAINING.ordinal to 19,
        ActivityKind.CROSSFIT.ordinal to 20,
        ActivityKind.TENNIS.ordinal to 21,
        ActivityKind.TABLE_TENNIS.ordinal to 22,
        ActivityKind.BADMINTON.ordinal to 23,
        ActivityKind.SQUASH.ordinal to 24,
        ActivityKind.RACQUETBALL.ordinal to 25,
        ActivityKind.PICKLEBALL.ordinal to 26,
        ActivityKind.BIKE_COMMUTE.ordinal to 27,
        ActivityKind.INDOOR_CYCLING.ordinal to 28,
        ActivityKind.WINDSURFING.ordinal to 30,
        ActivityKind.INDOOR_WALKING.ordinal to 31,
        ActivityKind.STAND_UP_PADDLEBOARDING.ordinal to 32,
        ActivityKind.SURFING.ordinal to 33,
        ActivityKind.TRACK_RUN.ordinal to 34,
        ActivityKind.E_BIKE.ordinal to 35,
        ActivityKind.E_MOUNTAIN_BIKE.ordinal to 36,
        ActivityKind.ICE_SKATING.ordinal to 37,
        ActivityKind.SOCCER.ordinal to 38,
        ActivityKind.PADEL.ordinal to 39,
        ActivityKind.TREADMILL.ordinal to 40,
        ActivityKind.CARDIO.ordinal to 41,
        ActivityKind.KAYAKING.ordinal to 42,
        ActivityKind.SAILING.ordinal to 43,
        ActivityKind.INLINE_SKATING.ordinal to 45,
        ActivityKind.HIIT.ordinal to 46,
        ActivityKind.OUTDOOR_RUNNING.ordinal to 1,
        ActivityKind.STREET_RUNNING.ordinal to 1,
        ActivityKind.ULTRA_RUN.ordinal to 1,
        ActivityKind.CROSS_COUNTRY_RUNNING.ordinal to 2,
        ActivityKind.INDOOR_TRACK_RUNNING.ordinal to 34,
        ActivityKind.INDOOR_RUNNING.ordinal to 40,
        ActivityKind.OUTDOOR_CYCLING.ordinal to 4,
        ActivityKind.BIKE_TOUR.ordinal to 4,
        ActivityKind.CYCLING_DOWNHILL.ordinal to 6,
        ActivityKind.CYCLO_CROSS.ordinal to 29,
        ActivityKind.DYNAMIC_CYCLE.ordinal to 28,
        ActivityKind.SWIMMING.ordinal to 8,
        ActivityKind.ARTISTIC_SWIMMING.ordinal to 8,
        ActivityKind.OUTDOOR_WALKING.ordinal to 11,
        ActivityKind.RACE_WALKING.ordinal to 11,
        ActivityKind.AIR_WALKER.ordinal to 41,
        ActivityKind.MOUNTAIN_HIKE.ordinal to 12,
        ActivityKind.TRAIL_HIKE.ordinal to 12,
        ActivityKind.ROWING_MACHINE.ordinal to 13,
        ActivityKind.SAIL_RACE.ordinal to 43,
        ActivityKind.SAIL_EXPEDITION.ordinal to 43,
        ActivityKind.ELLIPTICAL_TRAINER.ordinal to 41,
        ActivityKind.MMA_HIIT.ordinal to 46,
        ActivityKind.JUMP_ROPING.ordinal to 47,
        ActivityKind.BACKCOUNTRY_SKIING.ordinal to 15,
        ActivityKind.INDOOR_SKIING.ordinal to 15,
        ActivityKind.CROSS_COUNTRY_SKIING.ordinal to 16,
        ActivityKind.XC_CLASSIC_SKI.ordinal to 16,
        ActivityKind.XC_SKATE_SKI.ordinal to 16,
        ActivityKind.BACKCOUNTRY_SNOWBOARDING.ordinal to 17,
        ActivityKind.SNOWSHOE.ordinal to 44,
        ActivityKind.INDOOR_ICE_SKATING.ordinal to 37,
        ActivityKind.ROLLER_SKATING.ordinal to 45,
        ActivityKind.PLATFORM_TENNIS.ordinal to 21,
        ActivityKind.BEACH_SOCCER.ordinal to 38
    )

    companion object {
        /** How long an upload job is polled for the activity it creates, and how often. */
        private const val JOB_WAIT_MILLIS = 60_000L
        private const val JOB_POLL_MILLIS = 1_000L

        /** How many replayed jobs of deleted activities one upload works through before failing. */
        private const val MAX_REPLAYED_JOBS = 3

        /** The version each server reported last, by base URL. */
        private val VERSION_BY_SERVER = ConcurrentHashMap<String, KnownVersion>()

        private data class KnownVersion(val version: String, val readAt: Long)

        /** How long a version a server reported is trusted before it is asked again. */
        private const val VERSION_MAX_AGE_MILLIS = 60 * 60 * 1000L

        /** How long a version is kept once asking for it again failed, before trying again. */
        private const val VERSION_RETRY_MILLIS = 5 * 60 * 1000L

        /** 0.22's answer to an `Idempotency-Key` that is not a quoted string. */
        private const val IDEMPOTENCY_KEY_INVALID_TYPE = "urn:endurain:error:idempotency-key-invalid"

        /**
         * Per-activity display toggles the user can set. Listed so they survive an activity being
         * re-created, since the new upload would otherwise reset them to their defaults.
         */
        private val HIDE_FLAGS = listOf(
            "hide_start_time", "hide_location", "hide_map", "hide_hr", "hide_power",
            "hide_cadence", "hide_elevation", "hide_speed", "hide_pace", "hide_laps",
            "hide_workout_sets_steps", "hide_gear"
        )

        /**
         * Whether a 404 is Endurain saying that the activity does not exist, which it does with a
         * JSON `detail` naming its id: "Activity ID 7 for user 1 not found" up to 0.19, "Activity 7
         * not found" or "Activity with id 7 not found" (problem+json) from 0.20. An unknown route,
         * or a proxy in front of the server, answers 404 without such a `detail`.
         */
        internal fun isActivityNotFound(statusCode: Int?, responseText: String?): Boolean {
            if (statusCode != 404) return false
            val detail = jsonObjectOrNull(responseText)?.optString("detail") ?: return false
            return ACTIVITY_NOT_FOUND.matches(detail)
        }

        private val ACTIVITY_NOT_FOUND = Regex("""^Activity\D*\d+.*not found$""")

        /**
         * Reads the answer to `GET /api/v1/activities/{id}`. Up to 0.19, an activity that does not
         * exist is answered 200 with a body of `null`
         * (<https://github.com/endurain-project/endurain/issues/758>); from 0.20 it is a 404, see
         * [isActivityNotFound].
         */
        internal fun activityLookupOf(statusCode: Int?, responseText: String?): EndurainActivityLookup {
            if (isActivityNotFound(statusCode, responseText)) return EndurainActivityLookup.Gone
            if (statusCode !in 200..299 || responseText == null) return EndurainActivityLookup.Failed
            if (responseText.isBlank() || responseText.trim() == "null") return EndurainActivityLookup.Gone
            val json = jsonObjectOrNull(responseText) ?: return EndurainActivityLookup.Failed
            val hideFlags = HIDE_FLAGS
                .filter { json.has(it) && !json.isNull(it) }
                .associateWith { json.getBoolean(it) }
            return EndurainActivityLookup.Found(
                EndurainActivityDetails(
                    name = json.optStringOrNull("name"),
                    activityType = scalarOf(json.opt("activity_type")),
                    description = json.optStringOrNull("description"),
                    privateNotes = json.optStringOrNull("private_notes"),
                    gearId = idOf(json.opt("gear_id")),
                    visibility = scalarOf(json.opt("visibility")),
                    hideFlags = hideFlags,
                    version = json.optIntOrNull("version")
                )
            )
        }

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) getString(key) else null

        private fun JSONObject.optIntOrNull(key: String): Int? =
            if (has(key) && !isNull(key)) getInt(key) else null

        /**
         * Whether [version], as `GET /api/v1/about` reports it ("v0.19.3", "v0.20.0-beta1"), is
         * 0.20 or later, which moved every activity route.
         */
        internal fun usesResourceRoutes(version: String): Boolean = isAtLeast(version, 20)

        /**
         * Whether [version], as `GET /api/v1/about` reports it, is 0.21 or later, which changed the
         * sign-in: see [EndurainApiClient.usesSignInSteps].
         */
        internal fun usesSignInSteps(version: String): Boolean = isAtLeast(version, 21)

        /** Whether [version] is 0.[minor] or later; an unreadable version is not. */
        private fun isAtLeast(version: String, minor: Int): Boolean {
            val match = Regex("""^v?(\d+)\.(\d+)""").find(version.trim()) ?: return false
            return match.groupValues[1].toInt() > 0 || match.groupValues[2].toInt() >= minor
        }

        /**
         * The `Idempotency-Key` for a file with SHA-256 [fingerprint]. Endurain replays a key's job
         * even after the activity it created was deleted, so an upload following the deletion of
         * activity [replaced] needs a key of its own.
         */
        internal fun idempotencyKeyFor(fingerprint: String, replaced: String?): String =
            "gadgetbridge-$fingerprint" + (replaced?.let { "-after-$it" } ?: "")

        /**
         * Reads an upload job. A finished one is `completed` on 0.20 and `succeeded` from 0.21,
         * whose `activity_ids` are UUIDs rather than integers; any other status but `failed`
         * (`pending`/`processing` on 0.20, `queued`/`running` from 0.21) is still running.
         */
        internal fun jobOutcomeOf(job: JSONObject): EndurainJobOutcome = when (job.optString("status")) {
            "completed", "succeeded" -> job.optJSONArray("activity_ids")?.takeIf { it.length() > 0 }
                ?.let { idOf(it.opt(0)) }
                ?.let { EndurainJobOutcome.Created(it) }
                ?: EndurainJobOutcome.Failed("no_activities_found")

            "failed" -> EndurainJobOutcome.Failed(job.optString("error_code").ifEmpty { "failed" })
            else -> EndurainJobOutcome.Running
        }

        /**
         * An id as the server sent it, a number up to 0.20 or a UUID string from 0.21, or null
         * when there is none. A number that is not a positive whole one names nothing.
         */
        internal fun idOf(value: Any?): String? = when (value) {
            null, JSONObject.NULL -> null
            is Number -> value.toLong().takeIf { it > 0 && it.toDouble() == value.toDouble() }?.toString()
            else -> value.toString().trim().takeIf { it.isNotEmpty() }
        }

        /**
         * [id] as it goes back into a request body: a number for an id up to 0.20, whose fields are
         * strict integers, and the string itself for a 0.21 UUID, which is never all digits.
         */
        internal fun jsonIdOf(id: String): Any = id.toLongOrNull() ?: id

        /**
         * [EndurainApiClient.isOutdatedId] for the server at [baseUrl], answered from the version
         * it last reported, or null when that is not known yet.
         */
        fun isOutdatedIdOnKnownServer(baseUrl: String, id: String): Boolean? =
            VERSION_BY_SERVER[baseUrl]?.let { isLegacyId(id) && isAtLeast(it.version, 21) }

        /**
         * Whether a refusal of `/auth/refresh` is final, so the refresh token will never be taken
         * again and only signing in again helps. 0.21 answers every refusal 401 with the problem
         * type `urn:endurain:error:session-ended`; 0.20 answers 401 typed
         * `urn:endurain:error:unauthorized` (a token that is invalid, expired or reused), and
         * servers before it 401 with a bare `detail`. A 401 with none of these, as a proxy in
         * front of the server may answer, says nothing about the session.
         */
        internal fun isSessionEnded(statusCode: Int?, response: EndurainLoginResponse?): Boolean {
            if (statusCode != 401 || response == null) return false
            return when (response.type) {
                SESSION_ENDED_TYPE, UNAUTHORIZED_TYPE -> true
                null -> response.detail != null
                else -> false
            }
        }

        private const val SESSION_ENDED_TYPE = "urn:endurain:error:session-ended"

        /** How 0.20 types every refusal of its refresh route, all of which are final. */
        private const val UNAUTHORIZED_TYPE = "urn:endurain:error:unauthorized"

        /** Reads `GET /public/idp`: a bare array up to 0.20, a page (`{items, ...}`) from 0.21. */
        internal fun parseIdentityProviders(body: String, page: Boolean): List<EndurainIdentityProvider>? {
            val gson = Gson()
            if (page) {
                return gson.fromJson(body, EndurainIdentityProviderPage::class.java)?.items
            }
            val type = object : com.google.gson.reflect.TypeToken<List<EndurainIdentityProvider>>() {}.type
            return gson.fromJson(body, type)
        }

        /**
         * Whether [redirect] is one of [allowed], compared as the server does
         * (`validate_redirect_url`): the scheme in any letter case, the rest exactly.
         */
        internal fun isRedirectAllowed(allowed: List<String>, redirect: String): Boolean {
            val wanted = normaliseRedirect(redirect)
            return allowed.any { normaliseRedirect(it) == wanted }
        }

        /** [uri] with its scheme, up to the first `:`, in lower case. */
        private fun normaliseRedirect(uri: String): String {
            val value = uri.trim()
            val colon = value.indexOf(':')
            return if (colon <= 0) value else value.substring(0, colon).lowercase() + value.substring(colon)
        }

        /** How far an activity's start may lie from a workout's for the two to be taken as one. */
        private const val START_MATCH_MILLIS = 60_000L

        /** The largest page a 0.21 list answers. */
        private const val MAX_PAGE_RECORDS = 200

        /**
         * Picks from a 0.21 page of activities (`{items, ...}`, each with a UTC `start_time` and
         * its `media`) the one whose start is closest to [startMillis], within
         * [START_MATCH_MILLIS].
         */
        internal fun activityStartingAt(body: String, startMillis: Long): EndurainActivitySearch {
            val items = JSONObject(body).getJSONArray("items")
            var best: JSONObject? = null
            var bestDistance = Long.MAX_VALUE
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val start = instantOf(item.opt("start_time")) ?: continue
                val distance = abs(start - startMillis)
                if (distance <= START_MATCH_MILLIS && distance < bestDistance) {
                    best = item
                    bestDistance = distance
                }
            }
            val match = best ?: return EndurainActivitySearch.NotFound
            val activityId = idOf(match.opt("id")) ?: return EndurainActivitySearch.NotFound
            val media = match.optJSONArray("media")
            val mediaIds = (0 until (media?.length() ?: 0)).mapNotNull { i ->
                media?.optJSONObject(i)?.let { idOf(it.opt("id")) }
            }
            return EndurainActivitySearch.Found(activityId, mediaIds)
        }

        /** An ISO 8601 instant in epoch milliseconds; one without an offset is taken as UTC. */
        private fun instantOf(value: Any?): Long? {
            val text = (value as? String)?.takeIf { it.isNotBlank() } ?: return null
            return try {
                OffsetDateTime.parse(text).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
                try {
                    LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli()
                } catch (_: DateTimeParseException) {
                    null
                }
            }
        }

        /**
         * The `Idempotency-Key` header value for [key] on a server reporting [version]: the key
         * itself up to 0.21, and from 0.22, which refuses a bare one with a 400, quoted as a
         * Structured Field String. 0.22 reads the quoted key as the bare one, so jobs started
         * before the server was upgraded are still replayed.
         */
        internal fun idempotencyKeyHeaderOf(key: String, version: String?): String =
            if (version != null && isAtLeast(version, 22)) "\"$key\"" else key

        /**
         * Whether an upload refused with [statusCode] will go through on its own later: too many
         * uploads open or one with the same key still running (409), or a rate limit (429).
         */
        internal fun isBusy(statusCode: Int?): Boolean = statusCode == 409 || statusCode == 429

        /**
         * [name] as 0.21 takes an activity name (`DisplayName`): without the text direction
         * controls and other control characters it refuses, trimmed, and at most
         * [MAX_NAME_CODE_POINTS] characters; null when nothing is left, so no name is sent and the
         * rest of the edit still goes through.
         */
        internal fun displayNameOf(name: String?): String? {
            val cleaned = name?.filterNot { it in DIRECTION_CONTROLS || it.isISOControl() }?.trim()
            if (cleaned.isNullOrEmpty()) return null
            if (cleaned.codePointCount(0, cleaned.length) <= MAX_NAME_CODE_POINTS) return cleaned
            return cleaned.substring(0, cleaned.offsetByCodePoints(0, MAX_NAME_CODE_POINTS)).trimEnd()
        }

        /** The characters 0.21 refuses in a name (`core/types.py` `DIRECTION_CONTROLS`). */
        private val DIRECTION_CONTROLS = setOf(
            '\u200e', '\u200f', '\u061c', '\u202a', '\u202b', '\u202c', '\u202d', '\u202e',
            '\u2066', '\u2067', '\u2068', '\u2069', '\u2060', '\ufeff'
        )

        private const val MAX_NAME_CODE_POINTS = 250

        /**
         * The `idp_logout_url` of a 0.21 logout answer, when it is an https address: it is opened
         * in the browser, so nothing else a server might put there is.
         */
        internal fun idpLogoutUrlOf(body: String?): String? {
            val url = jsonObjectOrNull(body)?.optString("idp_logout_url")?.takeIf { it.isNotBlank() }
                ?: return null
            return url.takeIf { it.startsWith("https://", ignoreCase = true) }
        }

        /** 0.21's refusal of an account an administrator requires two-step verification of. */
        private const val MFA_ENROLMENT_REQUIRED_TYPE = "urn:endurain:error:mfa-enrolment-required"

        /** The header [name] of [headers], looked up regardless of letter case. */
        private fun headerOf(headers: Map<String, String>, name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        /**
         * The address of a job named by a 202's `Content-Location` (`/api/v1/jobs/{id}`), on the
         * server at [baseUrl]. An absolute address is taken only when it is on that same server,
         * since the request carries the access token; anything else is null.
         */
        internal fun jobLocationOf(baseUrl: String, contentLocation: String?): String? {
            val location = contentLocation?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return try {
                val base = URI(baseUrl)
                val origin = "${base.scheme}://${base.rawAuthority}"
                if (location.startsWith("/") && !location.startsWith("//")) return origin + location
                val target = URI(location)
                if (target.isAbsolute && target.scheme.equals(base.scheme, ignoreCase = true) &&
                    target.rawAuthority.equals(base.rawAuthority, ignoreCase = true)
                ) location else null
            } catch (_: Exception) {
                null
            }
        }

        /**
         * A `Retry-After` given in seconds, in milliseconds and kept within a second and
         * [MAX_RETRY_AFTER_MILLIS]; null when there is none or it is a date.
         */
        internal fun retryAfterMillisOf(value: String?): Long? =
            value?.trim()?.toLongOrNull()?.let { (it * 1000).coerceIn(1000, MAX_RETRY_AFTER_MILLIS) }

        private const val MAX_RETRY_AFTER_MILLIS = 30_000L

        /** Whether [id] is an integer id, as Endurain gave them up to 0.20; a UUID never is. */
        internal fun isLegacyId(id: String): Boolean = id.isNotEmpty() && id.all { it in '0'..'9' }

        /** A scalar field as text: an integer enum up to 0.20 or a name from 0.21, null when absent. */
        private fun scalarOf(value: Any?): String? = when (value) {
            null, JSONObject.NULL -> null
            else -> value.toString()
        }

        /**
         * An enum field read by [scalarOf] as it goes back into a request body: a number up to
         * 0.20, whose fields are strict integers, and the name itself from 0.21.
         */
        internal fun jsonEnumOf(value: String): Any = value.toIntOrNull() ?: value

        /** The `If-Match` value naming row [version]: its ETag, the quoted version on 0.20 and 0.21. */
        internal fun ifMatchOf(version: Int): String = "\"$version\""

        /**
         * The 0.21 name of activity type [code], per the server's `ActivityType`
         * (`backend/app/modules/activities/activity/constants.py`); `workout` for a code it lacks.
         */
        internal fun activityTypeNameOf(code: Int): String = ACTIVITY_TYPE_NAMES[code] ?: "workout"

        private val ACTIVITY_TYPE_NAMES = mapOf(
            1 to "run", 2 to "trail_run", 3 to "virtual_run", 4 to "ride", 5 to "gravel_ride",
            6 to "mtb_ride", 7 to "virtual_ride", 8 to "lap_swimming", 9 to "open_water_swimming",
            10 to "workout", 11 to "walk", 12 to "hike", 13 to "rowing", 14 to "yoga",
            15 to "alpine_ski", 16 to "nordic_ski", 17 to "snowboard", 18 to "transition",
            19 to "strength_training", 20 to "crossfit", 21 to "tennis", 22 to "table_tennis",
            23 to "badminton", 24 to "squash", 25 to "racquetball", 26 to "pickleball",
            27 to "commuting_ride", 28 to "indoor_ride", 29 to "mixed_surface_ride", 30 to "windsurf",
            31 to "indoor_walk", 32 to "stand_up_paddling", 33 to "surf", 34 to "track_run",
            35 to "ebike_ride", 36 to "ebike_mountain_ride", 37 to "ice_skate", 38 to "soccer",
            39 to "padel", 40 to "treadmill_run", 41 to "cardio_training", 42 to "kayaking",
            43 to "sailing", 44 to "snow_shoeing", 45 to "inline_skating", 46 to "hiit",
            47 to "jump_rope"
        )

        /**
         * Reads a media list. Up to 0.19 it is an array, or `null` when the activity has none; from
         * 0.20 a page whose entries are under `items`.
         */
        internal fun parseMediaList(body: String, resourceRoutes: Boolean): List<EndurainActivityMedia> {
            if (body.isBlank() || body == "null") {
                return emptyList()
            }
            val array = if (resourceRoutes) JSONObject(body).getJSONArray("items") else JSONArray(body)
            return (0 until array.length()).map { i ->
                val entry = array.getJSONObject(i)
                EndurainActivityMedia(
                    idOf(entry.opt("id")) ?: throw JSONException("media entry without an id"),
                    idOf(entry.opt("activity_id")) ?: throw JSONException("media entry without an activity id")
                )
            }
        }

        private fun jsonObjectOrNull(text: String?): JSONObject? =
            try {
                text?.let { JSONObject(it) }
            } catch (_: Exception) {
                null
            }

        /** The `detail` Endurain gives with an error, which says what was wrong. */
        private fun detailOf(responseText: String?): String? =
            jsonObjectOrNull(responseText)?.optString("detail")?.takeIf { it.isNotEmpty() }

        private fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
