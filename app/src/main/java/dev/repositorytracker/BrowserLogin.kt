package dev.repositorytracker

import android.content.Intent
import android.os.Bundle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private val random = SecureRandom()
private val urlEncoder = Base64.getUrlEncoder().withoutPadding()
internal fun oauthNonce() = urlEncoder.encodeToString(ByteArray(32).also(random::nextBytes))
internal fun s256(verifier: String) = urlEncoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
internal val nonceFormat = Regex("[A-Za-z0-9_-]{43}")

internal class BrowserAttempt(val state: String, private val host: String, private val expires: Long) {
    val result = CompletableDeferred<String>()
    fun accept(uri: String, elapsed: Long): Boolean = grant(uri, elapsed)?.let(result::complete) ?: false
    fun grant(uri: String, at: Long): String? {
        if (at >= expires) return null
        val parsed = uri.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https" || parsed.host != host || parsed.port != 443 || parsed.encodedPath != "/oauth/return" ||
            parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.fragment != null ||
            parsed.queryParameterNames != setOf("state", "result") || parsed.querySize != 2) return null
        val returnedState = parsed.queryParameter("state") ?: return null
        val grant = parsed.queryParameter("result") ?: return null
        if (!nonceFormat.matches(returnedState) || !nonceFormat.matches(grant) ||
            !MessageDigest.isEqual(state.toByteArray(), returnedState.toByteArray())) return null
        return grant
    }
}

@Serializable internal class PendingBrowser(val session: String, val state: String, val verifier: String,
    val client: String, val owner: Long?, val write: Boolean, val host: String, val expires: Long,
    val grant: String? = null, val exchanged: Credential? = null) {
    fun accepted(grant: String) = PendingBrowser(session, state, verifier, client, owner, write, host, expires, grant)
    fun completed(credential: Credential) = PendingBrowser(session, state, "", client, owner, write, host, expires, grant, credential)
}

@Singleton
internal class BrowserPending @Inject constructor(private val vault: TokenVault) {
    private val slot = "pending-browser-v1"
    val changes = MutableStateFlow(0L)
    @Synchronized fun load(host: String): PendingBrowser? {
        val raw = vault.read(slot) ?: return null
        val pending = runCatching { Json.decodeFromString<PendingBrowser>(raw) }.getOrNull()
        if (pending == null || host != pending.host || now() >= pending.expires) { clear(); return null }
        return pending
    }
    @Synchronized fun save(value: PendingBrowser) {
        vault.write(slot, Json.encodeToString(PendingBrowser.serializer(), value)); changes.value++
    }
    @Synchronized fun clear() { vault.erase(slot); changes.value++ }
    @Synchronized fun accept(uri: String, host: String): Boolean {
        val current = load(host) ?: return false
        if (current.grant != null) return false
        val grant = BrowserAttempt(current.state, current.host, current.expires).grant(uri, now()) ?: return false
        save(current.accepted(grant))
        return true
    }
}

@AndroidEntryPoint
class OAuthReturnActivity : androidx.activity.ComponentActivity() {
    @Inject internal lateinit var pending: BrowserPending
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == Intent.ACTION_VIEW && BuildConfig.OAUTH_HOST.isNotBlank() &&
            intent.dataString?.let { runCatching { pending.accept(it, BuildConfig.OAUTH_HOST) }.getOrDefault(false) } == true) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        finish()
    }
}

@Serializable internal class BrokerStart(val state: String, val challenge: String, val mode: String)
@Serializable internal class BrokerSession(val session: String, @SerialName("authorize_url") val url: String)
@Serializable internal class BrokerRedeem(val session: String, val verifier: String, val result: String)
@Serializable internal class BrokerToken(@SerialName("access_token") val token: String? = null,
    @SerialName("client_id") val client: String? = null, val error: String? = null,
    @SerialName("refresh_token") val refresh: String? = null, @SerialName("expires_in") val expires: Long? = null,
    @SerialName("refresh_token_expires_in") val refreshExpires: Long? = null) {
    fun deviceToken() = DeviceToken(token = token, error = error, refresh = refresh, expires = expires, refreshExpires = refreshExpires)
}
@Serializable internal class BrokerRefresh(@SerialName("client_id") val client: String,
    @SerialName("refresh_token") val refresh: String, val mode: String)
internal interface BrokerApi {
    @POST("oauth/refresh") suspend fun refresh(@Body request: BrokerRefresh): retrofit2.Response<BrokerToken>
    @POST("oauth/start") suspend fun start(@Body request: BrokerStart): retrofit2.Response<BrokerSession>
    @POST("oauth/redeem") suspend fun redeem(@Body request: BrokerRedeem): retrofit2.Response<BrokerToken>
}

internal fun brokerApi(host: String) = Retrofit.Builder().baseUrl("https://$host/").client(OkHttpClient.Builder()
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
    .callTimeout(25, TimeUnit.SECONDS).build())
    .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
    .build().create(BrokerApi::class.java)

@Singleton
class BrowserLogin @Inject internal constructor(private val authorization: GithubAuthorization, private val pending: BrowserPending) {
    val configured: Boolean get() = BuildConfig.OAUTH_HOST.isNotBlank()
    private val host get() = BuildConfig.OAUTH_HOST
    internal suspend fun restored() = if (configured) withContext(Dispatchers.IO) { pending.load(host) } else null
    internal suspend fun cancel() = withContext(Dispatchers.IO) { pending.clear() }
    suspend fun start(write: Boolean, launch: (String) -> Unit) {
        check(configured)
        val owner = authorization.initialAccount(write)
        val api = brokerApi(host)
        val verifier = oauthNonce()
        val state = oauthNonce()
        val expires = now() + 600_000
        val response = api.start(BrokerStart(state, s256(verifier), if (write) "write" else "read"))
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            throw UserError(if (write && response.code() == 400) "Browser-based issue authorization isn't configured. Try Device Flow." else "Could not start browser sign-in. Try again or use Device Flow.")
        }
        val session = response.checked()
        val url = session.url.toHttpUrlOrNull()
        if (!nonceFormat.matches(session.session) || url == null || url.scheme != "https" || url.host != "github.com" || url.port != 443 ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null || url.encodedPath != "/login/oauth/authorize" ||
            url.queryParameterNames != setOf("client_id", "redirect_uri", "state", "code_challenge", "code_challenge_method") || url.querySize != 5 ||
            url.queryParameter("state") != session.session || url.queryParameter("redirect_uri") != "https://$host/oauth/github/callback" ||
            url.queryParameter("code_challenge_method") != "S256" || !nonceFormat.matches(url.queryParameter("code_challenge").orEmpty())) {
            throw UserError("The sign-in service returned an invalid authorization link.")
        }
        val client = url.queryParameter("client_id")?.takeIf(::isGithubAppClientId)
            ?: throw UserError("The sign-in service must use a GitHub App.")
        val attempt = PendingBrowser(session.session, state, verifier, client, owner, write, host, expires)
        withContext(Dispatchers.IO) { pending.save(attempt) }
        try { launch(url.toString()) } catch (e: Exception) { cancel(); throw e }
        finish(attempt)
    }

    internal suspend fun finish(attempt: PendingBrowser) {
        var current: PendingBrowser? = null
        val arrived = withTimeoutOrNull((attempt.expires - now()).coerceAtLeast(1)) {
            pending.changes.first {
                current = restored()?.takeIf { it.session == attempt.session }
                current == null || current?.grant != null
            }
            current
        } ?: run { cancel(); throw UserError("Browser sign-in expired or was cancelled. Start again.") }
        val credential = arrived.exchanged ?: try {
            // Finish exchange and commit its result even if the Activity or its ViewModel is cancelled.
            withContext(NonCancellable + Dispatchers.IO) {
                val reply = brokerApi(host).redeem(BrokerRedeem(arrived.session, arrived.verifier, checkNotNull(arrived.grant))).readTokenReply()
                if (reply.client != arrived.client || reply.token.isNullOrBlank()) throw UserError("The sign-in service returned an invalid authorization.")
                issued(reply.deviceToken(), AuthMethod.BROWSER, arrived.client, host = host).also { pending.save(arrived.completed(it)) }
            }
        } catch (e: UserError) { cancel(); throw e }
        try {
            authorization.complete(arrived.write, arrived.owner, credential)
            cancel()
        } catch (e: UserError) { cancel(); throw e }
        catch (e: GitFailure) { if (e.status == 401) cancel(); throw e }
    }
}

internal fun retrofit2.Response<BrokerToken>.readTokenReply(): BrokerToken {
    if (isSuccessful) return checked()
    val error = errorBody()?.use { body -> runCatching { Json { ignoreUnknownKeys = true }.decodeFromString<BrokerToken>(body.string()).error }.getOrNull() }
    throw UserError(when (error) {
        "access_denied" -> "GitHub authorization was declined."
        "invalid_code", "invalid_session" -> "This authorization is no longer valid. Start sign-in again."
        else -> "Could not finish browser sign-in. Try again or use Device Flow."
    })
}
