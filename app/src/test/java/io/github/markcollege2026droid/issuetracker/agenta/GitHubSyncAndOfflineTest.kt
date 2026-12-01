package io.github.markcollege2026droid.issuetracker.agenta

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.markcollege2026droid.issuetracker.agenta.data.local.AppDatabase
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.BugSeverity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.SyncState
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.GitHubApiException
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.GitHubApiService
import io.github.markcollege2026droid.issuetracker.agenta.data.repository.GitHubSyncRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GitHubSyncAndOfflineTest {

    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var syncRepo: GitHubSyncRepository
    private val accountId = 42L

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()

        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
        val api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(GitHubApiService::class.java)

        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()

        syncRepo = GitHubSyncRepository(api, db.repositoryDao(), db.heavyBugDao())
    }

    @After
    fun teardown() {
        db.close()
        server.shutdown()
    }

    @Test
    fun syncRepositories_handlesPaginationAcrossMultiplePages() = runTest {
        val page1 = """
            [{"id":1,"name":"RepoOne","full_name":"u/RepoOne","owner":{"login":"u"},"html_url":"https://github.com/u/RepoOne","open_issues_count":2}]
        """.trimIndent()
        val page2 = """
            [{"id":2,"name":"RepoTwo","full_name":"u/RepoTwo","owner":{"login":"u"},"html_url":"https://github.com/u/RepoTwo","open_issues_count":0}]
        """.trimIndent()

        server.enqueue(
            MockResponse()
                .setBody(page1)
                .addHeader("Link", """<${server.url("/user/repos?page=2")}>; rel="next"""")
        )
        server.enqueue(MockResponse().setBody(page2))

        val result = syncRepo.syncRepositories(accountId)
        assertTrue(result.isSuccess)
        assertEquals(2, result.getOrNull())

        val cached = db.repositoryDao().observeRepositoriesWithCounts(accountId).first()
        assertEquals(2, cached.size)
    }

    @Test
    fun syncIssues_excludesPullRequestsAndPreservesLocalHeavyBugAnnotations() = runTest {
        val repo = RepositoryEntity(
            githubRepoId = 10L,
            accountGithubId = accountId,
            owner = "u",
            name = "App",
            fullName = "u/App",
            description = null,
            isPrivate = false,
            primaryLanguage = "Kotlin",
            htmlUrl = "https://github.com/u/App",
            openIssuesCount = 1,
            updatedAt = 0L
        )
        db.repositoryDao().upsert(repo)

        val issuesJson = """
            [
              {"id":500,"number":1,"title":"Crash on launch","body":"Stacktrace","state":"open","html_url":"https://github.com/u/App/issues/1"},
              {"id":501,"number":2,"title":"PR fix","body":"","state":"open","html_url":"https://github.com/u/App/pull/2","pull_request":{"url":"https://api.github.com/repos/u/App/pulls/2"}}
            ]
        """.trimIndent()

        server.enqueue(MockResponse().setBody(issuesJson))
        val firstSync = syncRepo.syncRepositoryIssues(repo)
        assertTrue(firstSync.isSuccess)
        assertEquals(1, firstSync.getOrNull()) // PR excluded!

        // User marks issue #1 as Heavy Bug with custom impact notes offline
        val imported = db.heavyBugDao().getForRepo(repo.githubRepoId, accountId).first()
        db.heavyBugDao().upsert(
            imported.copy(
                isHeavyBug = true,
                severity = BugSeverity.CRITICAL,
                impactNotes = "Blocks all users",
                syncState = SyncState.LOCALLY_MODIFIED
            )
        )

        // Second sync should NOT overwrite local annotations or duplicate the issue
        server.enqueue(MockResponse().setBody(issuesJson))
        val secondSync = syncRepo.syncRepositoryIssues(repo)
        assertTrue(secondSync.isSuccess)

        val afterSecondSync = db.heavyBugDao().getForRepo(repo.githubRepoId, accountId)
        assertEquals(1, afterSecondSync.size)
        assertTrue(afterSecondSync.first().isHeavyBug)
        assertEquals(BugSeverity.CRITICAL, afterSecondSync.first().severity)
        assertEquals("Blocks all users", afterSecondSync.first().impactNotes)
    }

    @Test
    fun syncRepositories_handlesAuthErrorRateLimitAndRetry() = runTest {
        // 401 Auth expired
        server.enqueue(MockResponse().setResponseCode(401))
        val authRes = syncRepo.syncRepositories(accountId)
        assertTrue(authRes.exceptionOrNull() is GitHubApiException.AuthExpiredException)

        // 429 Rate limit
        server.enqueue(MockResponse().setResponseCode(429).addHeader("X-RateLimit-Reset", "1900000000"))
        val rateRes = syncRepo.syncRepositories(accountId)
        assertTrue(rateRes.exceptionOrNull() is GitHubApiException.RateLimitException)

        // 500 followed by 200 retry succeeds
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setBody("[]"))
        val retryRes = syncRepo.syncRepositories(accountId)
        assertTrue(retryRes.isSuccess)
    }

    @Test
    fun createGitHubIssue_respectsPermissionGateAndPreventsDuplicates() = runTest {
        val repo = RepositoryEntity(
            githubRepoId = 10L, accountGithubId = accountId, owner = "u", name = "App",
            fullName = "u/App", description = null, isPrivate = false, primaryLanguage = "Kotlin",
            htmlUrl = "https://github.com/u/App", openIssuesCount = 0, updatedAt = 0L
        )
        val localBug = HeavyBugEntity(
            repositoryId = repo.githubRepoId,
            accountGithubId = accountId,
            title = "Memory leak in timer service",
            severity = BugSeverity.HIGH,
            isHeavyBug = true
        )
        db.heavyBugDao().upsert(localBug)

        // Disabled by default -> PermissionDeniedException
        val denied = syncRepo.createGitHubIssueForHeavyBug(repo, localBug, allowIssueCreation = false)
        assertTrue(denied.exceptionOrNull() is GitHubApiException.PermissionDeniedException)

        // Enabled -> creates issue
        server.enqueue(
            MockResponse().setBody(
                """{"id":999,"number":42,"title":"Memory leak in timer service","state":"open","html_url":"https://github.com/u/App/issues/42"}"""
            )
        )
        val created = syncRepo.createGitHubIssueForHeavyBug(repo, localBug, allowIssueCreation = true)
        assertTrue(created.isSuccess)
        val syncedBug = created.getOrThrow()
        assertEquals(999L, syncedBug.githubIssueId)
        assertEquals(SyncState.SYNCED, syncedBug.syncState)

        // Second attempt on already-linked bug -> prevented!
        val duplicate = syncRepo.createGitHubIssueForHeavyBug(repo, syncedBug, allowIssueCreation = true)
        assertTrue(duplicate.isFailure)
    }
}
