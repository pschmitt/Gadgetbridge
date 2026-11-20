/*  Copyright (C) 2026 Arjan Schrijver, José Rebelo, Dany Mestas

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

import android.content.Context
import androidx.core.content.edit
import nodomain.freeyourgadget.gadgetbridge.externalservices.OAuthTokenStore
import org.slf4j.Logger
import org.slf4j.LoggerFactory

class EndurainTokenManager(context: Context) : OAuthTokenStore(context, "endurain_tokens") {
    companion object {
        private val LOG: Logger = LoggerFactory.getLogger(EndurainTokenManager::class.java)

        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_SERVER = "device_id_server"
    }

    /**
     * The device id the server at [serverUrl] gave this phone on an earlier sign-in (0.21 on),
     * sent back as `X-Device-Id` so it is known as the same device; null for any other server.
     */
    fun getDeviceId(serverUrl: String): String? =
        preferences.getString(KEY_DEVICE_ID, null)
            ?.takeIf { preferences.getString(KEY_DEVICE_SERVER, null) == serverUrl }

    fun saveDeviceId(serverUrl: String, deviceId: String) {
        preferences.edit {
            putString(KEY_DEVICE_ID, deviceId)
            putString(KEY_DEVICE_SERVER, serverUrl)
        }
    }

    /**
     * Drops the tokens but keeps the device id: logging out and in again does not make this phone
     * a new device, as a browser keeps its device cookie.
     */
    override fun clearTokens() {
        val deviceId = preferences.getString(KEY_DEVICE_ID, null)
        val deviceServer = preferences.getString(KEY_DEVICE_SERVER, null)
        super.clearTokens()
        if (deviceId != null && deviceServer != null) {
            saveDeviceId(deviceServer, deviceId)
        }
    }

    /**
     * Renews the token pair against [serverUrl], answering through [callback] whether it worked.
     * A refresh token the server refused for good (see [EndurainApiClient.isSessionEnded]) is
     * dropped with the access token, which logs the service out: retrying it would only be
     * refused again. Runs on a thread of its own.
     */
    fun performTokenRefresh(
        serverUrl: String,
        callback: (Boolean) -> Unit
    ) {
        Thread {
            try {
                val apiClient = EndurainApiClient(serverUrl, this)
                val reply = apiClient.refreshToken()
                val response = reply.response
                val accessToken = response?.access_token

                when {
                    response != null && accessToken != null -> {
                        LOG.info("Token refresh successful")
                        saveTokens(
                            accessToken,
                            response.refresh_token!!,
                            response.expires_in!!,
                            response.refresh_token_expires_in!!
                        )
                        callback(true)
                    }

                    EndurainApiClient.isSessionEnded(reply.statusCode, response) -> {
                        LOG.warn("Endurain ended the session ({}); signing in again is needed", response?.detail)
                        clearTokens()
                        callback(false)
                    }

                    else -> {
                        LOG.error("Token refresh failed (status {}): {}", reply.statusCode, response?.detail)
                        callback(false)
                    }
                }
            } catch (e: Exception) {
                LOG.error("Token refresh error", e)
                callback(false)
            }
        }.start()
    }
}
