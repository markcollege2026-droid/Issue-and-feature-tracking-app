package dev.repositorytracker

import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import retrofit2.Response
import retrofit2.http.*
import java.io.IOException

@Serializable data class GithubUser(val id: Long, val login: String, @SerialName("avatar_url") val avatar: String? = null)
@Serializable data class GithubRepo(val id: Long, val owner: GithubUser, val name: String, val description: String? = null,
    val visibility: String? = null, @SerialName("private") val privateRepo: Boolean = false, val language: String? = null,
    @SerialName("html_url") val url: String, @SerialName("open_issues_count") val openIssues: Int = 0,
    @SerialName("updated_at") val updated: String? = null)
@Serializable data class GithubLabel(val name: String)
@Serializable data class GithubMilestone(val title: String)
@Serializable data class GithubIssue(val id: Long, val number: Int, val title: String, val body: String? = null,
    @SerialName("html_url") val url: String, val state: String, val labels: List<GithubLabel> = emptyList(),
    val assignees: List<GithubUser> = emptyList(), val milestone: GithubMilestone? = null,
    @SerialName("created_at") val created: String? = null, @SerialName("updated_at") val updated: String? = null,
    @SerialName("pull_request") val pull: kotlinx.serialization.json.JsonObject? = null)
@Serializable data class NewIssue(val title: String, val body: String)
const val GITHUB_DEVICE_PAGE = "https://github.com/login/device"
private val githubAppId = Regex("Iv[A-Za-z0-9_.-]{6,126}")
fun isGithubAppClientId(value: String): Boolean = githubAppId.matches(value.trim())

class DeviceCode(val code: String, val verificationUrl: String)
@Serializable class DeviceChallenge(
    @SerialName("device_code") val device: String? = null,
    @SerialName("user_code") val code: String? = null,
    @SerialName("verification_uri") val url: String? = null,
    @SerialName("expires_in") val expires: Long = 0,
    val interval: Long = 5,
    val error: String? = null
) {
    fun prompt(): DeviceCode {
        error?.let { throw deviceError(it) }
        if (url != GITHUB_DEVICE_PAGE || device.isNullOrBlank() || code.isNullOrBlank() || expires !in 1..3600) {
            throw UserError("GitHub returned invalid device authorization information. Try again.")
        }
        return DeviceCode(code, GITHUB_DEVICE_PAGE)
    }
}
@Serializable class DeviceToken(
    @SerialName("access_token") val token: String? = null,
    val error: String? = null,
    val interval: Long? = null,
    @SerialName("refresh_token") val refresh: String? = null,
    @SerialName("expires_in") val expires: Long? = null,
    @SerialName("refresh_token_expires_in") val refreshExpires: Long? = null
)
private val deviceJson = Json { ignoreUnknownKeys = true }

// GitHub's OAuth errors can be returned as JSON with either a successful or a 4xx HTTP status.
internal fun Response<DeviceChallenge>.challengeResult(): DeviceChallenge = deviceResult(DeviceChallenge::error) { deviceJson.decodeFromString<DeviceChallenge>(it) }
internal fun Response<DeviceToken>.tokenResult(): DeviceToken = deviceResult(DeviceToken::error) { deviceJson.decodeFromString<DeviceToken>(it) }

private fun <T> Response<T>.deviceResult(error: (T) -> String?, parse: (String) -> T): T {
    if (isSuccessful) return checked()
    if (code() in 400..404 && headers()["Retry-After"] == null && headers()["X-RateLimit-Remaining"] != "0") {
        val decoded = errorBody()?.use { runCatching { parse(it.string()) }.getOrNull() }
        if (decoded != null && error(decoded) != null) return decoded
        throw UserError("GitHub did not accept this client ID. Check that it belongs to a GitHub App with Device Flow enabled.")
    }
    return checked()
}

fun devicePollInterval(previous: Long, suggested: Long?) = maxOf(previous + 5, suggested ?: 0).coerceAtMost(3600)

fun deviceError(code: String): UserError = UserError(when (code) {
    "device_flow_disabled" -> "Enable Device Flow in the GitHub App settings, save, and try again."
    "incorrect_client_credentials", "invalid_client", "not_found" -> "GitHub did not recognize this client ID. Copy the Client ID from the GitHub App's General settings."
    "access_denied" -> "GitHub authorization was declined. No account changes were saved."
    "expired_token", "token_expired", "incorrect_device_code" -> "The device code expired or is no longer valid. Start sign-in again."
    else -> "GitHub could not complete sign-in. Check the GitHub App's Device Flow settings and try again."
})

interface GithubApi {
    @GET("user") suspend fun user(@Header("Authorization") auth: String): Response<GithubUser>
    @GET("user/repos?per_page=100&sort=full_name") suspend fun repos(@Header("Authorization") auth: String): Response<List<GithubRepo>>
    @GET("repos/{owner}/{repo}/issues?state=all&per_page=100") suspend fun issues(@Header("Authorization") auth: String,
        @Path("owner") owner: String, @Path("repo") repo: String): Response<List<GithubIssue>>
    @GET suspend fun repoPage(@Url url: String, @Header("Authorization") auth: String): Response<List<GithubRepo>>
    @GET suspend fun issuePage(@Url url: String, @Header("Authorization") auth: String): Response<List<GithubIssue>>
    @POST("repos/{owner}/{repo}/issues") suspend fun createIssue(@Header("Authorization") auth: String,
        @Path("owner") owner: String, @Path("repo") repo: String, @Body body: NewIssue): Response<GithubIssue>
}
interface DeviceApi {
    @FormUrlEncoded @POST("login/oauth/access_token") suspend fun refresh(@Field("client_id") client: String,
        @Field("refresh_token") refresh: String, @Field("grant_type") grant: String = "refresh_token"): Response<DeviceToken>
    @FormUrlEncoded @POST("login/device/code") suspend fun code(@Field("client_id") client: String): Response<DeviceChallenge>
    @FormUrlEncoded @POST("login/oauth/access_token") suspend fun token(@Field("client_id") client: String,
        @Field("device_code") code: String, @Field("grant_type") grant: String = "urn:ietf:params:oauth:grant-type:device_code"): Response<DeviceToken>
}
class GitFailure(val status: Int, val retryAt: Long? = null) : Exception()
fun auth(token: String) = "Bearer $token"
fun <T> Response<T>.checked(): T {
    if (isSuccessful) return body() ?: throw GitFailure(502)
    val h = headers()
    errorBody()?.close()
    if (code() == 429 || code() == 403 && (h["X-RateLimit-Remaining"] == "0" || h["Retry-After"] != null)) {
        val retry = h["Retry-After"]?.toLongOrNull()?.let { now() + it * 1000 }
            ?: h["X-RateLimit-Reset"]?.toLongOrNull()?.times(1000) ?: now() + 60_000
        throw GitFailure(429, retry)
    }
    throw GitFailure(code())
}

fun nextPage(link: String?): String? {
    val url = link?.split(',')?.firstNotNullOfOrNull { part ->
        Regex("^\\s*<([^>]+)>;\\s*rel=\"next\".*$").matchEntire(part)?.groupValues?.get(1)
    }?.toHttpUrlOrNull() ?: return null
    if (url.scheme != "https" || url.host != "api.github.com" || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) {
        throw GitFailure(502)
    }
    return url.toString()
}

suspend fun <T> retryRead(block: suspend () -> T): T {
    repeat(2) { attempt ->
        try { return block() }
        catch (e: IOException) { /* Transient transport failure. */ }
        catch (e: GitFailure) { if (e.status !in 500..599) throw e }
        delay(500L shl attempt)
    }
    return block()
}

suspend fun <T> pages(first: suspend () -> Response<List<T>>, next: suspend (String) -> Response<List<T>>): List<T> {
    val result = mutableListOf<T>()
    val visited = mutableSetOf<String>()
    fun append(response: Response<List<T>>): String? {
        result.addAll(response.checked())
        return nextPage(response.headers()["Link"])
    }
    var cursor = append(retryRead { first().also { it.requirePageSuccess() } })
    while (cursor != null) {
        val url = cursor
        if (!visited.add(url)) throw GitFailure(502)
        cursor = append(retryRead { next(url).also { it.requirePageSuccess() } })
    }
    return result
}
private fun Response<*>.requirePageSuccess() { if (!isSuccessful) checked() }

fun GithubIssue.local(key: RepoKey) = RemoteIssue(key.userId, key.repoId, id, number, title, body.orEmpty(), url,
    if (state == "closed") "Closed" else "Open", labels.joinToString(" · ") { it.name },
    assignees.joinToString(" · ") { it.login }, milestone?.title, githubTime(created), githubTime(updated), pull != null)

fun userMessage(error: Exception): String = when (error) {
    is IOException -> "GitHub is unreachable. Your local changes are safe."
    is GitFailure -> when (error.status) {
        401 -> "GitHub did not accept the credential. Retry sync or reconnect if it was revoked or expired."
        403, 404 -> "GitHub did not grant access. Check the GitHub App installation or token permissions for this repository."
        429 -> "GitHub rate limit reached. Local editing is still available."
        410 -> "Issues are disabled for this repository. Local tracking still works."
        422 -> "GitHub rejected this issue. Check the repository and issue fields."
        else -> "GitHub could not complete the request. Try again later."
    }
    is UserError -> error.message.orEmpty()
    else -> "Could not complete the action. Try again."
}
class UserError(message: String) : Exception(message)
