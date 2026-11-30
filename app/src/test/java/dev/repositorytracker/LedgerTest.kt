package dev.repositorytracker

import kotlinx.coroutines.test.runTest
import okhttp3.Headers
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Response

class LedgerTest {
    @Test fun simpleFeatureOnlyNeedsTitleWithDefaultCategory() {
        val feature = Feature(userId = 77, repoId = 42, categoryId = "", title = "Change timer duration")
        assertEquals("Simple", feature.difficulty)
        assertEquals("Idea", feature.status)
        assertEquals("Medium", feature.priority)
        assertTrue(featureErrors(feature, "Uncategorized").isEmpty())
        assertEquals(setOf("Title"), featureErrors(feature.copy(title = "  "), "Timers"))
    }

    @Test fun hardFeatureRequiresPlanningFields() {
        val item = Feature(userId = 1, repoId = 2, title = "Multiple timers", categoryId = "timers", difficulty = "Hard")
        assertEquals(setOf("Problem or goal", "Proposed approach", "Affected areas", "Acceptance criteria", "Estimated effort"), featureErrors(item, "Timers"))
        assertTrue(featureErrors(item.copy(goal = "Work in parallel", approach = "Independent timers", area = "Notifications",
            criteria = "Two timers finish independently", effort = "One sprint"), "Timers").isEmpty())
    }

    @Test fun validatesGitHubLinks() {
        assertTrue(validGithubItem(" https://github.com/team/timer-app/issues/3 "))
        assertTrue(validGithubItem("https://github.com/team/timer-app/pull/3"))
        assertFalse(validGithubItem("https://github.com.example/team/timer-app/pull/3"))
        assertFalse(validGithubItem("https://github.com/team/timer-app"))
    }

    @Test fun categoryNormalizationAndReordering() {
        assertEquals("timers", categoryKey(" Timers "))
        assertEquals(listOf("B", "A", "C"), swap(listOf("A", "B", "C"), "B", -1) { it })
        assertEquals(listOf("A", "B"), swap(listOf("A", "B"), "A", -1) { it })
    }

    @Test fun followsNextNotLastAndChecksOrigin() {
        val good = "https://api.github.com/user/repos?page=2"
        assertEquals(good, nextPage("<https://api.github.com/user/repos?page=5>; rel=\"last\", <$good>; rel=\"next\""))
        assertNull(nextPage("<$good>; rel=\"prev\""))
        assertThrows(GitFailure::class.java) { nextPage("<https://api.github.com.example/steal>; rel=\"next\"") }
        assertThrows(GitFailure::class.java) { nextPage("<http://api.github.com/user/repos?page=2>; rel=\"next\"") }
    }

    @Test fun paginatesAndRetriesOnlyTransientFailures() = runTest {
        var calls = 0
        val result = pages({
            calls++
            if (calls < 2) Response.error(502, "".toResponseBody())
            else Response.success(listOf(1), Headers.headersOf("Link", "<https://api.github.com/user/repos?page=2>; rel=\"next\""))
        }, { Response.success(listOf(2, 3)) })
        assertEquals(listOf(1, 2, 3), result)
        assertEquals(2, calls)
    }

    @Test fun detectsRateLimitsWithoutRetrying() = runTest {
        var attempts = 0
        val error = try {
            pages<Int>({ attempts++; Response.error(429, "".toResponseBody()) }, { error("No next page expected") })
            null
        } catch (e: GitFailure) { e }
        assertEquals(429, error?.status)
        assertNotNull(error?.retryAt)
        assertEquals(1, attempts)
    }
}
