package io.github.markcollege2026droid.issuetracker.agenta.data.repository

import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.HeavyBugDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.RepositoryDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.BugSeverity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.BugStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepoSyncStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.SyncState
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.CreateGitHubIssueRequest
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.GitHubApiException
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.GitHubApiService
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.LinkHeaderParser
import kotlinx.coroutines.delay
import retrofit2.Response
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GitHubSyncRepository @Inject constructor(
    private val api: GitHubApiService,
    private val repositoryDao: RepositoryDao,
    private val heavyBugDao: HeavyBugDao
) {
    suspend fun syncRepositories(accountGithubId: Long): Result<Int> {
        return try {
            val syncedRepos = mutableListOf<RepositoryEntity>()
            var page: Int? = 1
            val now = System.currentTimeMillis()

            while (page != null) {
                val currentPage = page
                val response = executeWithRetry {
                    api.getUserRepositories(page = currentPage, perPage = 50)
                }
                checkResponse(response)
                val body = response.body().orEmpty()
                for (dto in body) {
                    val existing = repositoryDao.getRepository(dto.id, accountGithubId)
                    syncedRepos.add(
                        RepositoryEntity(
                            githubRepoId = dto.id,
                            accountGithubId = accountGithubId,
                            owner = dto.owner.login,
                            name = dto.name,
                            fullName = dto.fullName,
                            description = dto.description,
                            isPrivate = dto.isPrivate,
                            primaryLanguage = dto.language,
                            htmlUrl = dto.htmlUrl,
                            openIssuesCount = dto.openIssuesCount,
                            updatedAt = parseIsoMillis(dto.updatedAt) ?: now,
                            lastSyncedAt = existing?.lastSyncedAt ?: now,
                            syncStatus = existing?.syncStatus ?: RepoSyncStatus.SYNCED,
                            lastSyncError = null
                        )
                    )
                }
                page = LinkHeaderParser.parseNextPage(response.headers()["Link"])
            }

            if (syncedRepos.isNotEmpty()) {
                repositoryDao.upsertAll(syncedRepos)
            }
            Result.success(syncedRepos.size)
        } catch (e: GitHubApiException) {
            Result.failure(e)
        } catch (e: IOException) {
            Result.failure(GitHubApiException.NetworkUnavailableException(cause = e))
        }
    }

    suspend fun syncRepositoryIssues(
        repo: RepositoryEntity,
        includePullRequests: Boolean = false
    ): Result<Int> {
        repositoryDao.updateSyncStatus(repo.githubRepoId, repo.accountGithubId, RepoSyncStatus.SYNCING, null)
        return try {
            var importedCount = 0
            var page: Int? = 1
            val now = System.currentTimeMillis()

            while (page != null) {
                val currentPage = page
                val response = executeWithRetry {
                    api.getRepositoryIssues(
                        owner = repo.owner,
                        repo = repo.name,
                        state = "all",
                        page = currentPage,
                        perPage = 50
                    )
                }
                checkResponse(response)
                val issues = response.body().orEmpty()
                for (dto in issues) {
                    if (!includePullRequests && dto.pullRequest != null) {
                        continue
                    }
                    val existing = heavyBugDao.findByGitHubIssueId(
                        repoId = repo.githubRepoId,
                        accountGithubId = repo.accountGithubId,
                        githubIssueId = dto.id
                    )
                    val labelsCsv = dto.labels.joinToString(",") { it.name }
                    val remoteUpdated = parseIsoMillis(dto.updatedAt) ?: now
                    val remoteCreated = parseIsoMillis(dto.createdAt) ?: now

                    if (existing == null) {
                        heavyBugDao.upsert(
                            HeavyBugEntity(
                                repositoryId = repo.githubRepoId,
                                accountGithubId = repo.accountGithubId,
                                githubIssueId = dto.id,
                                githubIssueNumber = dto.number,
                                githubHtmlUrl = dto.htmlUrl,
                                title = dto.title,
                                description = dto.body.orEmpty(),
                                githubState = dto.state,
                                labelsCsv = labelsCsv,
                                assignee = dto.assignee?.login,
                                milestone = dto.milestone?.title,
                                severity = BugSeverity.MEDIUM,
                                status = if (dto.state == "closed") BugStatus.CLOSED else BugStatus.OPEN,
                                isHeavyBug = false,
                                syncState = SyncState.IMPORTED,
                                createdAt = remoteCreated,
                                updatedAt = remoteUpdated
                            )
                        )
                    } else {
                        // Preserve local planning annotations (severity, isHeavyBug, reproductionSteps, impactNotes, notes)
                        // Never overwrite local modifications silently.
                        val preserveLocalTitle = existing.syncState == SyncState.LOCALLY_MODIFIED
                        heavyBugDao.upsert(
                            existing.copy(
                                githubIssueNumber = dto.number,
                                githubHtmlUrl = dto.htmlUrl,
                                title = if (preserveLocalTitle) existing.title else dto.title,
                                description = if (preserveLocalTitle) existing.description else dto.body.orEmpty(),
                                githubState = dto.state,
                                labelsCsv = labelsCsv,
                                assignee = dto.assignee?.login,
                                milestone = dto.milestone?.title,
                                updatedAt = maxOf(existing.updatedAt, remoteUpdated)
                            )
                        )
                    }
                    importedCount++
                }
                page = LinkHeaderParser.parseNextPage(response.headers()["Link"])
            }

            repositoryDao.markSynced(repo.githubRepoId, repo.accountGithubId, now)
            Result.success(importedCount)
        } catch (e: GitHubApiException) {
            val status = if (e is GitHubApiException.NetworkUnavailableException) {
                RepoSyncStatus.OFFLINE
            } else {
                RepoSyncStatus.ERROR
            }
            repositoryDao.updateSyncStatus(repo.githubRepoId, repo.accountGithubId, status, e.message)
            Result.failure(e)
        } catch (e: IOException) {
            val err = GitHubApiException.NetworkUnavailableException(cause = e)
            repositoryDao.updateSyncStatus(repo.githubRepoId, repo.accountGithubId, RepoSyncStatus.OFFLINE, err.message)
            Result.failure(err)
        }
    }

    suspend fun createGitHubIssueForHeavyBug(
        repo: RepositoryEntity,
        bug: HeavyBugEntity,
        allowIssueCreation: Boolean
    ): Result<HeavyBugEntity> {
        if (!allowIssueCreation) {
            return Result.failure(
                GitHubApiException.PermissionDeniedException(
                    "GitHub issue creation is disabled. Enable it in Settings first."
                )
            )
        }
        if (bug.githubIssueId != null) {
            return Result.failure(
                IllegalStateException("This heavy bug is already linked to GitHub issue #${bug.githubIssueNumber}.")
            )
        }

        val bodyBuilder = StringBuilder().apply {
            if (bug.description.isNotBlank()) appendLine(bug.description).appendLine()
            appendLine("**Severity:** ${bug.severity.label}")
            if (bug.impactNotes.isNotBlank()) {
                appendLine().appendLine("### Impact").appendLine(bug.impactNotes)
            }
            if (bug.reproductionSteps.isNotBlank()) {
                appendLine().appendLine("### Reproduction Steps").appendLine(bug.reproductionSteps)
            }
            if (bug.notes.isNotBlank()) {
                appendLine().appendLine("### Notes").appendLine(bug.notes)
            }
        }

        return try {
            val response = executeWithRetry {
                api.createIssue(
                    owner = repo.owner,
                    repo = repo.name,
                    request = CreateGitHubIssueRequest(
                        title = bug.title,
                        body = bodyBuilder.toString().trim(),
                        labels = bug.labels
                    )
                )
            }
            checkResponse(response)
            val created = response.body()
                ?: return Result.failure(GitHubApiException.ServerException(response.code(), "Empty issue response"))

            val updated = bug.copy(
                githubIssueId = created.id,
                githubIssueNumber = created.number,
                githubHtmlUrl = created.htmlUrl,
                githubState = created.state,
                syncState = SyncState.SYNCED,
                pendingGithubCreate = false,
                updatedAt = System.currentTimeMillis()
            )
            heavyBugDao.upsert(updated)
            Result.success(updated)
        } catch (e: GitHubApiException.NetworkUnavailableException) {
            val pending = bug.copy(
                pendingGithubCreate = true,
                syncState = SyncState.PENDING_UPLOAD,
                updatedAt = System.currentTimeMillis()
            )
            heavyBugDao.upsert(pending)
            Result.failure(e)
        } catch (e: IOException) {
            val pending = bug.copy(
                pendingGithubCreate = true,
                syncState = SyncState.PENDING_UPLOAD,
                updatedAt = System.currentTimeMillis()
            )
            heavyBugDao.upsert(pending)
            Result.failure(GitHubApiException.NetworkUnavailableException(cause = e))
        } catch (e: GitHubApiException) {
            Result.failure(e)
        }
    }

    private suspend fun <T> executeWithRetry(
        maxAttempts: Int = 3,
        initialDelayMs: Long = 200L,
        block: suspend () -> Response<T>
    ): Response<T> {
        var attempt = 0
        var delayMs = initialDelayMs
        while (true) {
            attempt++
            try {
                val response = block()
                if (response.code() in 500..599 && attempt < maxAttempts) {
                    delay(delayMs)
                    delayMs *= 2
                    continue
                }
                return response
            } catch (e: IOException) {
                if (attempt >= maxAttempts) throw e
                delay(delayMs)
                delayMs *= 2
            }
        }
    }

    private fun <T> checkResponse(response: Response<T>) {
        if (response.isSuccessful) return
        when (response.code()) {
            401 -> throw GitHubApiException.AuthExpiredException()
            403 -> {
                val remaining = response.headers()["X-RateLimit-Remaining"]
                if (remaining == "0") {
                    val reset = response.headers()["X-RateLimit-Reset"]?.toLongOrNull()
                    throw GitHubApiException.RateLimitException(reset)
                }
                throw GitHubApiException.PermissionDeniedException("Access forbidden (403). Check token scopes.")
            }
            429 -> {
                val reset = response.headers()["X-RateLimit-Reset"]?.toLongOrNull()
                throw GitHubApiException.RateLimitException(reset)
            }
            else -> throw GitHubApiException.ServerException(
                response.code(),
                "GitHub API error (${response.code()}): ${response.message()}"
            )
        }
    }

    private fun parseIsoMillis(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()
    }
}
