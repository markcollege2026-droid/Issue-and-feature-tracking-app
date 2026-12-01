package io.github.markcollege2026droid.issuetracker.agentb.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class GitHubUserDto(
    val id: Long,
    val login: String,
    val name: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null
)

@Serializable
data class GitHubOwnerDto(
    val login: String
)

@Serializable
data class GitHubRepoDto(
    val id: Long,
    val name: String,
    val owner: GitHubOwnerDto,
    val description: String? = null,
    val private: Boolean = false,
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
data class GitHubAssigneeDto(
    val login: String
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
    val assignee: GitHubAssigneeDto? = null,
    val milestone: GitHubMilestoneDto? = null,
    @SerialName("pull_request") val pullRequest: GitHubPullRequestRefDto? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null
)

@Serializable
data class CreateIssueRequestDto(
    val title: String,
    val body: String? = null,
    val labels: List<String>? = null
)

@Serializable
data class OAuthTokenResponseDto(
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("token_type") val tokenType: String? = null,
    val scope: String? = null,
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null
)
