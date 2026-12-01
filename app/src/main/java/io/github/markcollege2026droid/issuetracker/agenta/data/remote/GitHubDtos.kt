package io.github.markcollege2026droid.issuetracker.agenta.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class GitHubUserDto(
    val id: Long,
    val login: String,
    @SerialName("avatar_url") val avatarUrl: String? = null
)

@Serializable
data class GitHubOwnerDto(
    val login: String,
    @SerialName("avatar_url") val avatarUrl: String? = null
)

@Serializable
data class GitHubRepoDto(
    val id: Long,
    val name: String,
    @SerialName("full_name") val fullName: String,
    val owner: GitHubOwnerDto,
    val description: String? = null,
    @SerialName("private") val isPrivate: Boolean = false,
    val language: String? = null,
    @SerialName("html_url") val htmlUrl: String,
    @SerialName("open_issues_count") val openIssuesCount: Int = 0,
    @SerialName("updated_at") val updatedAt: String? = null
)

@Serializable
data class GitHubLabelDto(
    val name: String
)

@Serializable
data class GitHubMilestoneDto(
    val title: String
)

@Serializable
data class GitHubPullRequestRefDto(
    val url: String? = null
)

@Serializable
data class GitHubIssueDto(
    val id: Long,
    val number: Int,
    val title: String,
    val body: String? = null,
    val state: String = "open",
    @SerialName("html_url") val htmlUrl: String,
    val labels: List<GitHubLabelDto> = emptyList(),
    val assignee: GitHubOwnerDto? = null,
    val milestone: GitHubMilestoneDto? = null,
    @SerialName("pull_request") val pullRequest: GitHubPullRequestRefDto? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null
)

@Serializable
data class CreateGitHubIssueRequest(
    val title: String,
    val body: String,
    val labels: List<String> = emptyList()
)

@Serializable
data class GitHubOAuthTokenResponse(
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("token_type") val tokenType: String? = null,
    val scope: String? = null,
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null
)

sealed class GitHubApiException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class AuthExpiredException(message: String = "GitHub session expired or revoked. Please sign in again.") :
        GitHubApiException(message)

    class RateLimitException(val resetEpochSeconds: Long?, message: String = "GitHub API rate limit exceeded.") :
        GitHubApiException(message)

    class PermissionDeniedException(message: String = "Insufficient GitHub permissions for this action.") :
        GitHubApiException(message)

    class NetworkUnavailableException(message: String = "Network unavailable. Operating in offline mode.", cause: Throwable? = null) :
        GitHubApiException(message, cause)

    class ServerException(val code: Int, message: String) : GitHubApiException(message)
}

object LinkHeaderParser {
    private val NEXT_PAGE_REGEX = Regex("""<[^>]*[?&]page=(\d+)[^>]*>;\s*rel="next"""")

    fun parseNextPage(linkHeader: String?): Int? {
        if (linkHeader.isNullOrBlank()) return null
        val match = NEXT_PAGE_REGEX.find(linkHeader) ?: return null
        return match.groupValues.getOrNull(1)?.toIntOrNull()
    }
}
