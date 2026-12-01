package io.github.markcollege2026droid.issuetracker.agenta

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.markcollege2026droid.issuetracker.agenta.data.local.AppDatabase
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.BugSeverity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureDifficulty
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalRisk
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.repository.PlanningRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DatabasePersistenceTest {

    private lateinit var db: AppDatabase
    private lateinit var planningRepo: PlanningRepository
    private val accountId = 1001L
    private val repoId = 2002L

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()

        planningRepo = PlanningRepository(
            repositoryDao = db.repositoryDao(),
            categoryDao = db.categoryDao(),
            featureDao = db.featureDao(),
            removalItemDao = db.removalItemDao(),
            heavyBugDao = db.heavyBugDao(),
            itemLinkDao = db.itemLinkDao()
        )
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun createEditArchiveAndDeleteFeatures_persistsCorrectly() = runTest {
        val timersCat = planningRepo.createCategory(repoId, accountId, "Timers", FeatureDifficulty.SIMPLE)

        val simple = FeatureEntity(
            repositoryId = repoId,
            accountGithubId = accountId,
            title = "Change default timer duration",
            difficulty = FeatureDifficulty.SIMPLE,
            categoryId = timersCat.id,
            status = FeatureStatus.IDEA,
            notes = "Change default from 5 minutes to 10 minutes."
        )
        val hard = FeatureEntity(
            repositoryId = repoId,
            accountGithubId = accountId,
            title = "Allow multiple simultaneous timers",
            difficulty = FeatureDifficulty.HARD,
            categoryId = timersCat.id,
            status = FeatureStatus.PLANNED,
            notes = "Requires timer state management, background execution, and notifications."
        )

        planningRepo.saveFeature(simple)
        planningRepo.saveFeature(hard)

        val stored = planningRepo.observeFeatures(repoId, accountId).first()
        assertEquals(2, stored.size)
        assertEquals(1, stored.count { it.difficulty == FeatureDifficulty.SIMPLE })
        assertEquals(1, stored.count { it.difficulty == FeatureDifficulty.HARD })

        // Archive simple feature
        planningRepo.setFeaturesArchived(listOf(simple.id), true)
        val afterArchive = planningRepo.observeFeatures(repoId, accountId).first()
        assertTrue(afterArchive.first { it.id == simple.id }.isArchived)

        // Delete hard feature
        planningRepo.deleteFeatures(listOf(hard.id))
        val afterDelete = planningRepo.observeFeatures(repoId, accountId).first()
        assertEquals(1, afterDelete.size)
    }

    @Test
    fun mergeCategoriesAndSafeDelete_preservesFeatures() = runTest {
        val catA = planningRepo.createCategory(repoId, accountId, "UI", FeatureDifficulty.SIMPLE)
        val catB = planningRepo.createCategory(repoId, accountId, "Design", FeatureDifficulty.SIMPLE)

        val feature = FeatureEntity(
            repositoryId = repoId,
            accountGithubId = accountId,
            title = "Dark mode polish",
            categoryId = catA.id
        )
        planningRepo.saveFeature(feature)

        // Merge catA into catB
        planningRepo.mergeCategories(catA.id, catB.id)

        val categories = planningRepo.observeCategories(repoId, accountId).first()
        assertEquals(1, categories.size)
        assertEquals(catB.id, categories.first().id)

        val features = planningRepo.observeFeatures(repoId, accountId).first()
        assertEquals(1, features.size)
        assertEquals(catB.id, features.first().categoryId)
    }

    @Test
    fun repositoryWithCounts_reflectsLocalPlanningItems() = runTest {
        db.repositoryDao().upsert(
            RepositoryEntity(
                githubRepoId = repoId,
                accountGithubId = accountId,
                owner = "dev",
                name = "TimerApp",
                fullName = "dev/TimerApp",
                description = "Timer app",
                isPrivate = false,
                primaryLanguage = "Kotlin",
                htmlUrl = "https://github.com/dev/TimerApp",
                openIssuesCount = 3,
                updatedAt = 1000L
            )
        )
        val cat = planningRepo.createCategory(repoId, accountId, "Timers")
        planningRepo.saveFeature(
            FeatureEntity(repositoryId = repoId, accountGithubId = accountId, title = "Pause button", categoryId = cat.id)
        )
        planningRepo.saveRemovalItem(
            RemovalItemEntity(
                repositoryId = repoId,
                accountGithubId = accountId,
                title = "Remove legacy XML screen",
                risk = RemovalRisk.MEDIUM
            )
        )
        planningRepo.saveHeavyBug(
            HeavyBugEntity(
                repositoryId = repoId,
                accountGithubId = accountId,
                title = "Crash on background timer expiry",
                severity = BugSeverity.CRITICAL,
                isHeavyBug = true
            )
        )

        val repos = planningRepo.observeRepositories(accountId).first()
        assertEquals(1, repos.size)
        assertEquals(1, repos.first().featureCount)
        assertEquals(1, repos.first().removalCount)
        assertEquals(1, repos.first().heavyBugCount)
        assertEquals(3, repos.first().totalTrackedCount)
    }
}
