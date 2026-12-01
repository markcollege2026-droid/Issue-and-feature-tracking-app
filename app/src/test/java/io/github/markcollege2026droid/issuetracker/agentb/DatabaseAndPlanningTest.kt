package io.github.markcollege2026droid.issuetracker.agentb

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.markcollege2026droid.issuetracker.agentb.data.local.AppDatabase
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.repository.PlanningRepository
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.BugSeverity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureDifficulty
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RemovalRisk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DatabaseAndPlanningTest {

    private lateinit var db: AppDatabase
    private lateinit var planningRepository: PlanningRepository
    private val repoId = 1001L

    @Before
    fun setUp() = runTest {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()

        planningRepository = PlanningRepository(
            categoryDao = db.categoryDao(),
            featureDao = db.featureDao(),
            removalItemDao = db.removalItemDao(),
            heavyBugDao = db.heavyBugDao(),
            itemLinkDao = db.itemLinkDao()
        )

        db.repositoryDao().upsertRepository(
            RepositoryEntity(
                githubRepoId = repoId,
                accountGithubId = 42L,
                owner = "markcollege2026-droid",
                name = "Timer App",
                htmlUrl = "https://github.com/markcollege2026-droid/timer-app"
            )
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun createEditArchiveDuplicateAndDeleteFeatures() = runTest {
        val timers = planningRepository.createCategory(repoId, "Timers")

        val simple = FeatureEntity(
            repositoryId = repoId,
            categoryId = timers.id,
            title = "Change default timer duration",
            difficulty = FeatureDifficulty.SIMPLE,
            status = FeatureStatus.IDEA,
            notes = "Change default from 5 minutes to 10 minutes."
        )
        val hard = FeatureEntity(
            repositoryId = repoId,
            categoryId = timers.id,
            title = "Allow multiple simultaneous timers",
            difficulty = FeatureDifficulty.HARD,
            status = FeatureStatus.PLANNED,
            notes = "Requires timer state management, background execution, and notifications."
        )

        planningRepository.saveFeature(simple)
        planningRepository.saveFeature(hard)

        val saved = planningRepository.observeFeatures(repoId).first()
        assertThat(saved).hasSize(2)
        assertThat(saved.map { it.difficulty }).containsExactly(FeatureDifficulty.SIMPLE, FeatureDifficulty.HARD)

        val copy = planningRepository.duplicateFeature(simple.id)
        assertThat(copy).isNotNull()
        assertThat(copy!!.title).isEqualTo("Change default timer duration (Copy)")

        planningRepository.toggleArchiveFeature(simple.id)
        val archived = db.featureDao().getFeatureById(simple.id)
        assertThat(archived?.isArchived).isTrue()

        planningRepository.deleteFeature(copy.id)
        assertThat(db.featureDao().getFeatures(repoId)).hasSize(2)
    }

    @Test
    fun mergeAndSafeDeleteCategoriesNeverLoseFeatures() = runTest {
        val catA = planningRepository.createCategory(repoId, "Timers")
        val catB = planningRepository.createCategory(repoId, "Alarms")
        val catC = planningRepository.createCategory(repoId, "General")

        val feature = FeatureEntity(
            repositoryId = repoId,
            categoryId = catA.id,
            title = "Add pause/resume button"
        )
        planningRepository.saveFeature(feature)

        // Merge catA into catB
        planningRepository.mergeCategories(catA.id, catB.id)
        assertThat(db.categoryDao().getCategoryById(catA.id)).isNull()
        assertThat(db.featureDao().getFeatureById(feature.id)?.categoryId).isEqualTo(catB.id)

        // Attempting to delete catB without target fails because it still has 1 feature
        var threw = false
        try {
            planningRepository.deleteCategorySafely(catB.id, null)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertThat(threw).isTrue()

        // Deleting catB while moving features to catC succeeds
        planningRepository.deleteCategorySafely(catB.id, catC.id)
        assertThat(db.categoryDao().getCategoryById(catB.id)).isNull()
        assertThat(db.featureDao().getFeatureById(feature.id)?.categoryId).isEqualTo(catC.id)
    }

    @Test
    fun createRemovalItemsAndHeavyBugsAndVerifyRepoCounts() = runTest {
        val timers = planningRepository.createCategory(repoId, "Timers")
        planningRepository.saveFeature(
            FeatureEntity(repositoryId = repoId, categoryId = timers.id, title = "Custom labels")
        )
        planningRepository.saveRemovalItem(
            RemovalItemEntity(
                repositoryId = repoId,
                title = "Remove legacy XML timer screen",
                reason = "Replaced by Compose UI",
                risk = RemovalRisk.HIGH
            )
        )
        planningRepository.saveHeavyBug(
            HeavyBugEntity(
                repositoryId = repoId,
                title = "Timer drifts after doze mode",
                severity = BugSeverity.CRITICAL,
                isHeavyBug = true
            )
        )

        val reposWithCounts = db.repositoryDao().observeRepositoriesWithCounts(42L).first()
        assertThat(reposWithCounts).hasSize(1)
        val counts = reposWithCounts.first()
        assertThat(counts.localFeatureCount).isEqualTo(1)
        assertThat(counts.localRemovalCount).isEqualTo(1)
        assertThat(counts.heavyBugCount).isEqualTo(1)
        assertThat(counts.totalTrackedCount).isEqualTo(3)
    }
}
