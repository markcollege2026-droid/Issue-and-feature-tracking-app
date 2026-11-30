package dev.repositorytracker

import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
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
@Serializable data class DeviceCode(@SerialName("device_code") val device: String, @SerialName("user_code") val code: String,
    @SerialName("verification_uri") val url: String, @SerialName("expires_in") val expires: Long, val interval: Long = 5)
@Serializable data class DeviceToken(@SerialName("access_token") val token: String? = null, val error: String? = null)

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
    @FormUrlEncoded @POST("login/device/code") suspend fun code(@Field("client_id") client: String): Response<DeviceCode>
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
        401 -> "GitHub authorization expired. Connect again to sync."
        403, 404 -> "GitHub did not grant access. Check the app installation and repository permissions."
        429 -> "GitHub rate limit reached. Local editing is still available."
        410 -> "Issues are disabled for this repository. Local tracking still works."
        422 -> "GitHub rejected this issue. Check the repository and issue fields."
        else -> "GitHub could not complete the request. Try again later."
    }
    is UserError -> error.message.orEmpty()
    else -> "Something went wrong. Your local data was not cleared."
}
class UserError(message: String) : Exception(message)
