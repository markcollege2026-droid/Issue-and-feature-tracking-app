package io.github.markcollege2026droid.issuetracker.agentb

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.markcollege2026droid.issuetracker.agentb.data.local.AppDatabase
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.preferences.AppPreferences
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.GitHubApiService
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.SyncResult
import io.github.markcollege2026droid.issuetracker.agentb.data.repository.GitHubSyncRepository
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.BugSeverity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.SyncState
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

@RunWith(RobolectricTestRunner::class)
class GitHubSyncRepositoryTest {

    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var prefs: AppPreferences
    private lateinit var syncRepo: GitHubSyncRepository

    @Before
    fun setUp() = runTest {
        server = MockWebServer()
        server.start()

        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()

        prefs = AppPreferences(ApplicationProvider.getApplicationContext())
        prefs.setActiveAccountGithubId(99L)
        prefs.setIssueCreationEnabled(false)

        val json = Json { ignoreUnknownKeys = true }
        val api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(GitHubApiService::class.java)

        syncRepo = GitHubSyncRepository(
            gitHubApiService = api,
            repositoryDao = db.repositoryDao(),
            heavyBugDao = db.heavyBugDao(),
            appPreferences = prefs
        )
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    @Test
    fun syncRepositoriesHandlesPagination() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Link", "<${server.url("/user/repos?page=2")}>; rel=\"next\"")
                .setBody("""[{"id":1,"name":"RepoOne","owner":{"login":"alice"},"html_url":"https://github.com/alice/RepoOne","open_issues_count":3}]""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""[{"id":2,"name":"RepoTwo","owner":{"login":"alice"},"html_url":"https://github.com/alice/RepoTwo","open_issues_count":0}]""")
        )

        val result = syncRepo.syncRepositories()
        assertThat(result).isInstanceOf(SyncResult.Success::class.java)
        assertThat((result as SyncResult.Success).data).isEqualTo(2)
        assertThat(db.repositoryDao().getRepositoriesForAccount(99L)).hasSize(2)
    }

    @Test
    fun syncIssuesExcludesPullRequestsAndPreservesLocalHeavyBugEdits() = runTest {
        db.repositoryDao().upsertRepository(
            RepositoryEntity(
                githubRepoId = 10L,
                accountGithubId = 99L,
                owner = "alice",
                name = "app",
                htmlUrl = "https://github.com/alice/app"
            )
        )

        val issueJson = """
            [
              {"id":500,"number":12,"title":"Crash on launch","body":"Stacktrace","state":"open","html_url":"https://github.com/alice/app/issues/12","labels":[{"name":"bug"}]},
              {"id":501,"number":13,"title":"PR fix","body":"","state":"open","html_url":"https://github.com/alice/app/pull/13","pull_request":{"url":"https://api.github.com/repos/alice/app/pulls/13"}}
            ]
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(issueJson))
        val firstSync = syncRepo.syncRepositoryIssues(10L)
        assertThat(firstSync).isEqualTo(SyncResult.Success(1))

        val imported = db.heavyBugDao().getByGithubIssueId(10L, 500L)!!
        db.heavyBugDao().upsertHeavyBug(
            imported.copy(
                isHeavyBug = true,
                severity = BugSeverity.CRITICAL,
                impactNotes = "Blocks all users",
                syncState = SyncState.LOCALLY_MODIFIED
            )
        )

        // Second sync should not duplicate and must preserve local heavy-bug metadata
        server.enqueue(MockResponse().setResponseCode(200).setBody(issueJson))
        val secondSync = syncRepo.syncRepositoryIssues(10L)
        assertThat(secondSync).isEqualTo(SyncResult.Success(1))

        val allBugs = db.heavyBugDao().getHeavyBugs(10L)
        assertThat(allBugs).hasSize(1)
        assertThat(allBugs.first().isHeavyBug).isTrue()
        assertThat(allBugs.first().severity).isEqualTo(BugSeverity.CRITICAL)
        assertThat(allBugs.first().impactNotes).isEqualTo("Blocks all users")
    }

    @Test
    fun handlesUnauthorizedRateLimitAndRetry() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        assertThat(syncRepo.syncRepositories()).isInstanceOf(SyncResult.Unauthorized::class.java)

        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .addHeader("X-RateLimit-Remaining", "0")
                .addHeader("X-RateLimit-Reset", "1700000000")
        )
        assertThat(syncRepo.syncRepositories()).isInstanceOf(SyncResult.RateLimited::class.java)

        // Retry on 500 -> 200
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        assertThat(syncRepo.syncRepositories(maxRetries = 2, retryDelayMs = 1L))
            .isEqualTo(SyncResult.Success(0))
    }

    @Test
    fun publishHeavyBugRespectsPermissionAndPreventsDuplicates() = runTest {
        db.repositoryDao().upsertRepository(
            RepositoryEntity(
                githubRepoId = 20L,
                accountGithubId = 99L,
                owner = "alice",
                name = "app",
                htmlUrl = "https://github.com/alice/app"
            )
        )
        val localBug = HeavyBugEntity(
            repositoryId = 20L,
            title = "Memory leak in player",
            severity = BugSeverity.CRITICAL
        )
        db.heavyBugDao().upsertHeavyBug(localBug)

        // Disabled by default
        val blocked = syncRepo.publishHeavyBugToGitHub(localBug.id)
        assertThat(blocked).isInstanceOf(SyncResult.Error::class.java)

        // Enable explicitly
        prefs.setIssueCreationEnabled(true)
        server.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setBody("""{"id":900,"number":44,"title":"Memory leak in player","state":"open","html_url":"https://github.com/alice/app/issues/44"}""")
        )
        val published = syncRepo.publishHeavyBugToGitHub(localBug.id)
        assertThat(published).isInstanceOf(SyncResult.Success::class.java)
        assertThat((published as SyncResult.Success).data.issueNumber).isEqualTo(44)

        // Second attempt must be prevented (duplicate protection)
        val duplicate = syncRepo.publishHeavyBugToGitHub(localBug.id)
        assertThat(duplicate).isInstanceOf(SyncResult.Error::class.java)
    }
}
