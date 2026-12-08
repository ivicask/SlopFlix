package com.edde746.plezy.trackers.mal

import com.edde746.plezy.log.Log
import com.edde746.plezy.trackers.MAX_APP_ANSWER_BYTES
import com.edde746.plezy.trackers.OAuthRelay
import com.edde746.plezy.trackers.RelayResult
import com.edde746.plezy.trackers.RelayStart
import com.edde746.plezy.trackers.TrackerException
import com.edde746.plezy.trackers.TrackerService
import com.edde746.plezy.trackers.client.TrackerHttp
import com.edde746.plezy.trackers.client.flexibleLong
import com.edde746.plezy.trackers.client.string
import dev.whyoleg.cryptography.random.CryptographyRandom
import io.ktor.client.HttpClient
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import io.ktor.http.decodeURLQueryComponent
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes

/**
 * MyAnimeList sign-in inside the app, with no relay server: SlopFlix's MyAnimeList registration is an "android" app
 * (client id only, no secret), so the authorization-code flow runs here with PKCE.
 *
 * [start] gives the authorize URL, which the user opens in a browser on this device; MyAnimeList sends the browser back
 * to [REDIRECT_URI], Android hands that link to the app, and [receive] completes the waiting [poll], which trades the
 * code for tokens. MyAnimeList only takes the `plain` PKCE method, so the challenge is the verifier itself.
 *
 * It plays the [OAuthRelay] port so the account store's relay sign-in drives it unchanged; it serves MyAnimeList only.
 */
class MalAppAuth internal constructor(
    http: HttpClient,
    private val clientId: String,
    maxBodyBytes: Long,
) : OAuthRelay {
    constructor(http: HttpClient, clientId: String) : this(http, clientId, MAX_APP_ANSWER_BYTES)

    private val transport = TrackerHttp(http, TrackerService.MYANIMELIST, maxBodyBytes = maxBodyBytes)

    private class Pending(val verifier: String, val answer: CompletableDeferred<Map<String, String>> = CompletableDeferred())

    override suspend fun start(service: TrackerService): RelayStart {
        if (service != TrackerService.MYANIMELIST) throw TrackerException.SignIn(service, "no sign-in for this service")
        val state = randomToken(24)
        val verifier = randomToken(64)
        synchronized(lock) {
            pending.clear()
            pending[state] = Pending(verifier)
        }
        val url = AUTHORIZE_URL + "?response_type=code" +
            "&client_id=" + clientId.encodeURLParameter() +
            "&code_challenge=" + verifier +
            "&code_challenge_method=plain" +
            "&state=" + state +
            "&redirect_uri=" + REDIRECT_URI.encodeURLParameter()
        return RelayStart(state, url)
    }

    override suspend fun poll(service: TrackerService, session: String): RelayResult? {
        val waiting = synchronized(lock) { pending[session] } ?: throw TrackerException.SignIn(service, "sign-in session unknown")
        val params = try {
            withTimeoutOrNull(SESSION_TIMEOUT) { waiting.answer.await() }
                ?: throw TrackerException.SignIn(service, "sign-in timed out")
        } finally {
            synchronized(lock) { pending.remove(session) }
        }
        params["error"]?.let { error ->
            if (error == "access_denied") return null
            throw TrackerException.SignIn(service, "authorization failed")
        }
        val code = params["code"]?.takeIf { it.isNotEmpty() } ?: throw TrackerException.SignIn(service, "missing authorization code")
        val response = transport.send(
            HttpMethod.Post,
            MalProvider.TOKEN_URL,
            body = TrackerHttp.Body.Form(
                listOf(
                    "client_id" to clientId,
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "code_verifier" to waiting.verifier,
                    "redirect_uri" to REDIRECT_URI,
                ),
            ),
            timeout = TrackerHttp.AUTH_TIMEOUT,
        )
        if (response.status != 200) throw TrackerException.SignIn(service, "token exchange failed: HTTP ${response.status}")
        val body = response.fields()
        val accessToken = body["access_token"].string?.takeIf { it.isNotEmpty() }
            ?: throw TrackerException.SignIn(service, "token answer unreadable")
        return RelayResult(accessToken, body["refresh_token"].string, body["expires_in"].flexibleLong)
    }

    companion object {
        private const val TAG = "trackers"
        const val AUTHORIZE_URL = "https://myanimelist.net/v1/oauth2/authorize"

        /** Registered with MyAnimeList as the app's redirect; the manifest's `slopflix` filter brings it back here. */
        const val REDIRECT_URI = "slopflix://oauth/myanimelist"

        private val SESSION_TIMEOUT = 10.minutes
        private val lock = SynchronizedObject()
        private val pending = mutableMapOf<String, Pending>()
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

        private fun randomToken(length: Int): String {
            val bytes = CryptographyRandom.nextBytes(length)
            return buildString { for (b in bytes) append(ALPHABET[(b.toInt() and 0xFF) % ALPHABET.length]) }
        }

        /**
         * Takes [url] when it is MyAnimeList's redirect back to the app: completes the sign-in waiting on its state and
         * answers true (a stray or stale one is dropped, still true). Any other link answers false.
         */
        fun receive(url: String): Boolean {
            if (!url.trim().startsWith(REDIRECT_URI, ignoreCase = true)) return false
            val query = url.substringAfter('?', "").substringBefore('#')
            val params = query.split('&').filter { it.isNotEmpty() }.associate { part ->
                val name = part.substringBefore('=')
                val value = part.substringAfter('=', "")
                name.decodeURLQueryComponent(plusIsSpace = true) to value.decodeURLQueryComponent(plusIsSpace = true)
            }
            val waiting = params["state"]?.let { state -> synchronized(lock) { pending[state] } }
            if (waiting == null) {
                Log.w(TAG) { "MyAnimeList sign-in link with no sign-in waiting" }
                return true
            }
            waiting.answer.complete(params)
            return true
        }
    }
}
