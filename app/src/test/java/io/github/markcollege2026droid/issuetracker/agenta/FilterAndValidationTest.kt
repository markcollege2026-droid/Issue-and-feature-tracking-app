package io.github.markcollege2026droid.issuetracker.agenta

import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryWithCounts
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.LinkHeaderParser
import io.github.markcollege2026droid.issuetracker.agenta.ui.home.HomeFilterState
import io.github.markcollege2026droid.issuetracker.agenta.ui.home.HomeViewModel
import io.github.markcollege2026droid.issuetracker.agenta.ui.home.RepoSortOption
import io.github.markcollege2026droid.issuetracker.agenta.ui.home.VisibilityFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FilterAndValidationTest {

    private fun sampleRepo(
        id: Long,
        name: String,
        owner: String = "alice",
        lang: String? = "Kotlin",
        isPrivate: Boolean = false,
        issues: Int = 0,
        updatedAt: Long = 1000L,
        features: Int = 0
    ) = RepositoryWithCounts(
        repository = RepositoryEntity(
            githubRepoId = id,
            accountGithubId = 1L,
            owner = owner,
            name = name,
            fullName = "$owner/$name",
            description = "Desc for $name",
            isPrivate = isPrivate,
            primaryLanguage = lang,
            htmlUrl = "https://github.com/$owner/$name",
            openIssuesCount = issues,
            updatedAt = updatedAt
        ),
        featureCount = features,
        removalCount = 0,
        heavyBugCount = 0
    )

    @Test
    fun linkHeaderParser_extractsNextPage() {
        val header = """<https://api.github.com/user/repos?page=2&per_page=50>; rel="next", <https://api.github.com/user/repos?page=5&per_page=50>; rel="last""""
        assertEquals(2, LinkHeaderParser.parseNextPage(header))
        assertNull(LinkHeaderParser.parseNextPage("""<https://api.github.com/user/repos?page=1>; rel="prev""""))
        assertNull(LinkHeaderParser.parseNextPage(null))
    }

    @Test
    fun homeFiltersAndSorting_workCorrectly() {
        val repos = listOf(
            sampleRepo(1, "Zebra", owner = "alice", lang = "Kotlin", isPrivate = false, issues = 5, updatedAt = 100L, features = 2),
            sampleRepo(2, "Alpha", owner = "bob", lang = "Python", isPrivate = true, issues = 12, updatedAt = 300L, features = 0),
            sampleRepo(3, "TimerApp", owner = "alice", lang = "Kotlin", isPrivate = false, issues = 1, updatedAt = 200L, features = 4)
        )

        // Sort by name
        val byName = HomeViewModel.applyFiltersAndSort(repos, HomeFilterState(sortOption = RepoSortOption.NAME))
        assertEquals(listOf("Alpha", "TimerApp", "Zebra"), byName.map { it.repository.name })

        // Filter by private
        val privateOnly = HomeViewModel.applyFiltersAndSort(repos, HomeFilterState(visibilityFilter = VisibilityFilter.PRIVATE))
        assertEquals(listOf("Alpha"), privateOnly.map { it.repository.name })

        // Filter by tracked items & sort by tracked count
        val tracked = HomeViewModel.applyFiltersAndSort(
            repos,
            HomeFilterState(onlyWithTrackedItems = true, sortOption = RepoSortOption.TRACKED)
        )
        assertEquals(listOf("TimerApp", "Zebra"), tracked.map { it.repository.name })

        // Search query
        val search = HomeViewModel.applyFiltersAndSort(repos, HomeFilterState(query = "timer"))
        assertEquals(listOf("TimerApp"), search.map { it.repository.name })
    }
}
