package io.github.markcollege2026droid.issuetracker.agentb.data.repository

import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.HeavyBugDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.RepositoryDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.preferences.AppPreferences
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.CreateIssueRequestDto
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.GitHubApiService
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.IsoTimeParser
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.LinkHeaderParser
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.SyncResult
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.BugSeverity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.IssueState
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RepoSyncStatus
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.SyncState
import kotlinx.coroutines.delay
import retrofit2.Response
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GitHubSyncRepository @Inject constructor(
    private val gitHubApiService: GitHubApiService,
    private val repositoryDao: RepositoryDao,
    private val heavyBugDao: HeavyBugDao,
    private val appPreferences: AppPreferences
) {
    suspend fun syncRepositories(
        maxRetries: Int = 2,
        retryDelayMs: Long = 500L
    ): SyncResult<Int> {
        val accountId = appPreferences.getActiveAccountGithubIdSync()
            ?: return SyncResult.Unauthorized("No active GitHub account.")

        val allRepos = mutableListOf<RepositoryEntity>()
        var page: Int? = 1
        val now = System.currentTimeMillis()

        while (page != null) {
            val currentPage = page
            val responseResult = executeWithRetry(maxRetries, retryDelayMs) {
                gitHubApiService.getUserRepos(perPage = 100, page = currentPage)
            }
            when (responseResult) {
                is SyncResult.Success -> {
                    val response = responseResult.data
                    val dtos = response.body().orEmpty()
                    dtos.forEach { dto ->
                        val existing = repositoryDao.getRepository(dto.id)
                        allRepos += RepositoryEntity(
                            githubRepoId = dto.id,
                            accountGithubId = accountId,
                            owner = dto.owner.login,
                            name = dto.name,
                            description = dto.description,
                            isPrivate = dto.private,
                            language = dto.language,
                            htmlUrl = dto.htmlUrl,
                            openIssuesCount = dto.openIssuesCount,
                            remoteUpdatedAt = IsoTimeParser.parseEpochMillis(dto.updatedAt),
                            lastSyncedAt = existing?.lastSyncedAt ?: now,
                            syncStatus = RepoSyncStatus.SYNCED,
                            lastSyncError = null
                        )
                    }
                    page = LinkHeaderParser.parseNextPage(response.headers()["Link"])
                }
                is SyncResult.Unauthorized -> return responseResult
                is SyncResult.RateLimited -> return responseResult
                is SyncResult.NetworkError -> return responseResult
                is SyncResult.Error -> return responseResult
            }
        }

        if (allRepos.isNotEmpty()) {
            repositoryDao.upsertRepositories(allRepos)
        }
        return SyncResult.Success(allRepos.size)
    }

    suspend fun syncRepositoryIssues(
        repositoryId: Long,
        includePullRequests: Boolean = false,
        maxRetries: Int = 2,
        retryDelayMs: Long = 500L
    ): SyncResult<Int> {
        val repo = repositoryDao.getRepository(repositoryId)
            ?: return SyncResult.Error("Repository not found locally.")

        repositoryDao.updateSyncStatus(repositoryId, RepoSyncStatus.SYNCING, null, null)

        var importedCount = 0
        var page: Int? = 1
        val now = System.currentTimeMillis()

        while (page != null) {
            val currentPage = page
            val responseResult = executeWithRetry(maxRetries, retryDelayMs) {
                gitHubApiService.getRepositoryIssues(
                    owner = repo.owner,
                    repo = repo.name,
                    state = "all",
                    perPage = 100,
                    page = currentPage
                )
            }
            when (responseResult) {
                is SyncResult.Success -> {
                    val response = responseResult.data
                    val dtos = response.body().orEmpty()
                    dtos.forEach { dto ->
                        if (!includePullRequests && dto.pullRequest != null) {
                            return@forEach
                        }
                        val existing = heavyBugDao.getByGithubIssueId(repositoryId, dto.id)
                        val remoteState = if (dto.state.equals("closed", ignoreCase = true)) {
                            IssueState.CLOSED
                        } else {
                            IssueState.OPEN
                        }
                        val labelsCsv = dto.labels.joinToString(",") { it.name }
                        val remoteUpdated = IsoTimeParser.parseEpochMillis(dto.updatedAt)

                        val merged = if (existing == null) {
                            HeavyBugEntity(
                                repositoryId = repositoryId,
                                githubIssueId = dto.id,
                                issueNumber = dto.number,
                                title = dto.title,
                                description = dto.body.orEmpty(),
                                githubUrl = dto.htmlUrl,
                                status = remoteState,
                                labelsCsv = labelsCsv,
                                assignee = dto.assignee?.login,
                                milestone = dto.milestone?.title,
                                isHeavyBug = false,
                                severity = BugSeverity.MEDIUM,
                                syncState = SyncState.IMPORTED,
                                remoteUpdatedAt = remoteUpdated,
                                createdAt = IsoTimeParser.parseEpochMillis(dto.createdAt).takeIf { it > 0 } ?: now,
                                updatedAt = remoteUpdated.takeIf { it > 0 } ?: now
                            )
                        } else {
                            // Never overwrite local heavy-bug metadata or pending local edits
                            val keepLocalText = existing.syncState == SyncState.LOCALLY_MODIFIED ||
                                existing.syncState == SyncState.PENDING_UPLOAD
                            existing.copy(
                                issueNumber = dto.number,
                                title = if (keepLocalText) existing.title else dto.title,
                                description = if (keepLocalText) existing.description else dto.body.orEmpty(),
                                githubUrl = dto.htmlUrl,
                                status = remoteState,
                                labelsCsv = labelsCsv,
                                assignee = dto.assignee?.login,
                                milestone = dto.milestone?.title,
                                remoteUpdatedAt = remoteUpdated,
                                syncState = if (keepLocalText) existing.syncState else SyncState.SYNCED
                            )
                        }
                        heavyBugDao.upsertHeavyBug(merged)
                        importedCount++
                    }
                    page = LinkHeaderParser.parseNextPage(response.headers()["Link"])
                }
                is SyncResult.Unauthorized -> {
                    repositoryDao.updateSyncStatus(repositoryId, RepoSyncStatus.ERROR, responseResult.message, null)
                    return responseResult
                }
                is SyncResult.RateLimited -> {
                    repositoryDao.updateSyncStatus(repositoryId, RepoSyncStatus.ERROR, responseResult.message, null)
                    return responseResult
                }
                is SyncResult.NetworkError -> {
                    repositoryDao.updateSyncStatus(repositoryId, RepoSyncStatus.OFFLINE, responseResult.message, null)
                    return responseResult
                }
                is SyncResult.Error -> {
                    repositoryDao.updateSyncStatus(repositoryId, RepoSyncStatus.ERROR, responseResult.message, null)
                    return responseResult
                }
            }
        }

        repositoryDao.updateSyncStatus(repositoryId, RepoSyncStatus.SYNCED, null, now)
        return SyncResult.Success(importedCount)
    }

    suspend fun publishHeavyBugToGitHub(bugId: String): SyncResult<HeavyBugEntity> {
        if (!appPreferences.isIssueCreationEnabledSync()) {
            return SyncResult.Error(
                "GitHub issue creation is disabled. Enable it in Settings to publish local bugs."
            )
        }

        val bug = heavyBugDao.getHeavyBugById(bugId)
            ?: return SyncResult.Error("Bug not found.")

        if (bug.githubIssueId != null) {
            return SyncResult.Error("This bug is already linked to GitHub issue #${bug.issueNumber}.")
        }

        val repo = repositoryDao.getRepository(bug.repositoryId)
            ?: return SyncResult.Error("Repository not found.")

        val bodyBuilder = buildString {
            if (bug.description.isNotBlank()) appendLine(bug.description)
            if (bug.impactNotes.isNotBlank()) {
                appendLine()
                appendLine("### Impact")
                appendLine(bug.impactNotes)
            }
            if (bug.reproductionSteps.isNotBlank()) {
                appendLine()
                appendLine("### Reproduction Steps")
                appendLine(bug.reproductionSteps)
            }
            appendLine()
            appendLine("_Severity: ${bug.severity.label}_")
        }

        val labels = bug.labelsCsv.split(",").map { it.trim() }.filter { it.isNotBlank() }
        val result = executeWithRetry(maxRetries = 1, retryDelayMs = 300L) {
            gitHubApiService.createIssue(
                owner = repo.owner,
                repo = repo.name,
                request = CreateIssueRequestDto(
                    title = bug.title,
                    body = bodyBuilder.trim(),
                    labels = labels.ifEmpty { null }
                )
            )
        }

        return when (result) {
            is SyncResult.Success -> {
                val created = result.data.body()
                    ?: return SyncResult.Error("GitHub returned an empty issue response.")
                val updated = bug.copy(
                    githubIssueId = created.id,
                    issueNumber = created.number,
                    githubUrl = created.htmlUrl,
                    syncState = SyncState.SYNCED,
                    updatedAt = System.currentTimeMillis()
                )
                heavyBugDao.upsertHeavyBug(updated)
                SyncResult.Success(updated)
            }
            is SyncResult.Unauthorized -> result
            is SyncResult.RateLimited -> result
            is SyncResult.NetworkError -> {
                heavyBugDao.upsertHeavyBug(bug.copy(syncState = SyncState.PENDING_UPLOAD))
                result
            }
            is SyncResult.Error -> result
        }
    }

    private suspend fun <T> executeWithRetry(
        maxRetries: Int,
        retryDelayMs: Long,
        block: suspend () -> Response<T>
    ): SyncResult<Response<T>> {
        var attempt = 0
        while (true) {
            try {
                val response = block()
                if (response.isSuccessful) {
                    return SyncResult.Success(response)
                }
                val code = response.code()
                when {
                    code == 401 -> return SyncResult.Unauthorized()
                    code == 429 || (code == 403 && response.headers()["X-RateLimit-Remaining"] == "0") -> {
                        val reset = response.headers()["X-RateLimit-Reset"]?.toLongOrNull()
                        return SyncResult.RateLimited(reset)
                    }
                    code in 500..599 && attempt < maxRetries -> {
                        attempt++
                        delay(retryDelayMs * attempt)
                    }
                    else -> return SyncResult.Error("GitHub API error (HTTP $code).")
                }
            } catch (_: IOException) {
                if (attempt < maxRetries) {
                    attempt++
                    delay(retryDelayMs * attempt)
                } else {
                    return SyncResult.NetworkError()
                }
            } catch (e: Exception) {
                return SyncResult.Error("Unexpected sync error: ${e.message ?: "Unknown error"}")
            }
        }
    }
}
