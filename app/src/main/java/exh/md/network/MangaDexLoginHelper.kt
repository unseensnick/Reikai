package exh.md.network

import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.track.mdlist.MdList
import eu.kanade.tachiyomi.data.track.myanimelist.dto.MALOAuth
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.parseAs
import exh.md.utils.MdApi
import exh.md.utils.MdConstants
import exh.md.utils.MdUtil
import logcat.LogPriority
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient
import reikai.data.track.exchangeLoginCode
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat

class MangaDexLoginHelper(
    private val client: OkHttpClient,
    // The auth endpoints reject Reikai's browser User-Agent (HTTP 400 + the MangaDex web page), so
    // the OAuth calls must carry the delegate's extension headers, the same fix MangaDexService uses.
    private val headers: Headers,
    private val preferences: TrackPreferences,
    private val mdList: MdList,
    private val mangaDexAuthInterceptor: MangaDexAuthInterceptor,
) {

    /**
     *  Login given the generated authorization code
     */
    suspend fun login(authorizationCode: String): Boolean {
        val exchange = preferences.exchangeLoginCode(mdList) { codeVerifier ->
            val loginFormBody = FormBody.Builder()
                .add("client_id", MdConstants.Login.clientId)
                .add("grant_type", MdConstants.Login.authorizationCode)
                .add("code", authorizationCode)
                .add("code_verifier", codeVerifier)
                .add("redirect_uri", MdConstants.Login.redirectUri)
                .build()

            val data = with(MdUtil.jsonParser) {
                client.newCall(
                    POST(MdApi.baseAuthUrl + MdApi.token, headers = headers, body = loginFormBody),
                ).awaitSuccess().parseAs<MALOAuth>()
            }
            mangaDexAuthInterceptor.setAuth(data)
            MdUtil.usernameFromToken(data.accessToken)?.let { mdList.saveDisplayUsername(it) }
        } ?: return false
        val error = exchange.exceptionOrNull()

        return when (error == null) {
            true -> true
            false -> {
                logcat(LogPriority.ERROR, error) { "Error logging in" }
                mdList.logout()
                false
            }
        }
    }

    suspend fun logout(): Boolean {
        val oauth = MdUtil.loadOAuth(preferences, mdList)
        val sessionToken = oauth?.accessToken
        val refreshToken = oauth?.refreshToken
        if (refreshToken.isNullOrEmpty() || sessionToken.isNullOrEmpty()) {
            mdList.logout()
            return true
        }

        val formBody = FormBody.Builder()
            .add("client_id", MdConstants.Login.clientId)
            .add("refresh_token", refreshToken)
            .add("redirect_uri", MdConstants.Login.redirectUri)
            .build()

        val error = runCatchingCancellable {
            val _ = client.newCall(
                POST(
                    url = MdApi.baseAuthUrl + MdApi.logout,
                    headers = headers.newBuilder().add("Authorization", "Bearer $sessionToken").build(),
                    body = formBody,
                ),
            ).awaitSuccess()
            mdList.logout()
        }.exceptionOrNull()

        return when (error == null) {
            true -> {
                mangaDexAuthInterceptor.setAuth(null)
                true
            }
            false -> {
                logcat(LogPriority.ERROR, error) { "Error logging out" }
                false
            }
        }
    }
}
