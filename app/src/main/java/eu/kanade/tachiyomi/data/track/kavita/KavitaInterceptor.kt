package eu.kanade.tachiyomi.data.track.kavita

import okhttp3.Interceptor
import okhttp3.Response
import reikai.data.track.REIKAI_TRACKER_USER_AGENT
import java.io.IOException

class KavitaInterceptor(private val kavita: Kavita) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        val apiUrl = kavita.api.getApiFromUrl(originalRequest.url.toString())
        if (kavita.authentications?.getToken(apiUrl) == null) {
            kavita.loadOAuth(apiUrl)
        }
        // RK: without the address, which can be a home server and reaches the log
        val jwtToken = kavita.authentications?.getToken(apiUrl) ?: throw IOException("Could not log in to Kavita")

        // Add the authorization header to the original request.
        val authRequest = originalRequest.newBuilder()
            .addHeader("Authorization", "Bearer $jwtToken")
            .header("User-Agent", REIKAI_TRACKER_USER_AGENT) // RK: identity
            .build()

        return chain.proceed(authRequest)
    }
}
