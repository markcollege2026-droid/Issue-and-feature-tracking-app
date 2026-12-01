package io.github.markcollege2026droid.issuetracker.agentb

import com.google.common.truth.Truth.assertThat
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.RepositoryWithCounts
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.LinkHeaderParser
import io.github.markcollege2026droid.issuetracker.agentb.data.security.PkceHelper
import io.github.markcollege2026droid.issuetracker.agentb.ui.home.HomeFilterState
import io.github.markcollege2026droid.issuetracker.agentb.ui.home.HomeViewModel
import io.github.markcollege2026droid.issuetracker.agentb.ui.home.RepoSortOption
import io.github.markcollege2026droid.issuetracker.agentb.ui.home.TrackedFilter
import io.github.markcollege2026droid.issuetracker.agentb.ui.home.VisibilityFilter
import org.junit.Test

class HomeFilterAndPkceTest {

    private val sampleRepos = listOf(
        RepositoryWithCounts(
            repository = RepositoryEntity(
                githubRepoId = 1L,
                accountGithubId = 1L,
                owner = "alice",
                name = "TimerApp",
                description = "Android timer",
                isPrivate = false,
                language = "Kotlin",
                htmlUrl = "https://github.com/alice/TimerApp",
                openIssuesCount = 5,
                remoteUpdatedAt = 1000L
            ),
            localFeatureCount = 3,
            localRemovalCount = 1,
            heavyBugCount = 2
        ),
        RepositoryWithCounts(
            repository = RepositoryEntity(
                githubRepoId = 2L,
                accountGithubId = 1L,
                owner = "org",
                name = "BackendApi",
                description = "Python service",
                isPrivate = true,
                language = "Python",
                htmlUrl = "https://github.com/org/BackendApi",
                openIssuesCount = 12,
                remoteUpdatedAt = 2000L
            ),
            localFeatureCount = 0,
            localRemovalCount = 0,
            heavyBugCount = 0
        )
    )

    @Test
    fun homeFiltersAndSortingWorkCorrectly() {
        val byQuery = HomeViewModel.applyFiltersAndSort(sampleRepos, HomeFilterState(query = "timer"))
        assertThat(byQuery.map { it.repository.name }).containsExactly("TimerApp")

        val byPrivate = HomeViewModel.applyFiltersAndSort(sampleRepos, HomeFilterState(visibilityFilter = VisibilityFilter.PRIVATE))
        assertThat(byPrivate.map { it.repository.name }).containsExactly("BackendApi")

        val byTracked = HomeViewModel.applyFiltersAndSort(sampleRepos, HomeFilterState(trackedFilter = TrackedFilter.HAS_TRACKED))
        assertThat(byTracked.map { it.repository.name }).containsExactly("TimerApp")

        val byIssues = HomeViewModel.applyFiltersAndSort(sampleRepos, HomeFilterState(sortOption = RepoSortOption.ISSUES_DESC))
        assertThat(byIssues.map { it.repository.name }).containsExactly("BackendApi", "TimerApp").inOrder()

        val byName = HomeViewModel.applyFiltersAndSort(sampleRepos, HomeFilterState(sortOption = RepoSortOption.NAME_ASC))
        assertThat(byName.map { it.repository.name }).containsExactly("BackendApi", "TimerApp").inOrder()
    }

    @Test
    fun linkHeaderParserAndPkceWork() {
        val header = """<https://api.github.com/user/repos?per_page=100&page=3>; rel="next", <https://api.github.com/user/repos?per_page=100&page=5>; rel="last""""
        assertThat(LinkHeaderParser.parseNextPage(header)).isEqualTo(3)
        assertThat(LinkHeaderParser.parseNextPage(null)).isNull()

        val verifier = PkceHelper.generateCodeVerifier()
        val challenge = PkceHelper.generateCodeChallenge(verifier)
        assertThat(verifier.length).isAtLeast(43)
        assertThat(challenge).isNotEqualTo(verifier)
        assertThat(challenge).doesNotContain("=")
    }
}
