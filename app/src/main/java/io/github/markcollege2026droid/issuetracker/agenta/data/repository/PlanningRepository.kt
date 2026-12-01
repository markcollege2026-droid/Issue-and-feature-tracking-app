package io.github.markcollege2026droid.issuetracker.agenta.data.repository

import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.CategoryDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.FeatureDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.HeavyBugDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.ItemLinkDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.RemovalItemDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.RepositoryDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.CategoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureDifficulty
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.ItemLinkEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryWithCounts
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.SyncState
import kotlinx.coroutines.flow.Flow
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlanningRepository @Inject constructor(
    private val repositoryDao: RepositoryDao,
    private val categoryDao: CategoryDao,
    private val featureDao: FeatureDao,
    private val removalItemDao: RemovalItemDao,
    private val heavyBugDao: HeavyBugDao,
    private val itemLinkDao: ItemLinkDao
) {
    fun observeRepositories(accountGithubId: Long): Flow<List<RepositoryWithCounts>> =
        repositoryDao.observeRepositoriesWithCounts(accountGithubId)

    fun observeRepository(repoId: Long, accountGithubId: Long): Flow<RepositoryEntity?> =
        repositoryDao.observeRepository(repoId, accountGithubId)

    fun observeCategories(repoId: Long, accountGithubId: Long): Flow<List<CategoryEntity>> =
        categoryDao.observeForRepo(repoId, accountGithubId)

    fun observeFeatures(repoId: Long, accountGithubId: Long): Flow<List<FeatureEntity>> =
        featureDao.observeForRepo(repoId, accountGithubId)

    fun observeRemovalItems(repoId: Long, accountGithubId: Long): Flow<List<RemovalItemEntity>> =
        removalItemDao.observeForRepo(repoId, accountGithubId)

    fun observeHeavyBugs(repoId: Long, accountGithubId: Long): Flow<List<HeavyBugEntity>> =
        heavyBugDao.observeForRepo(repoId, accountGithubId)

    fun observeLinks(repoId: Long): Flow<List<ItemLinkEntity>> =
        itemLinkDao.observeForRepo(repoId)

    // --- Categories ---
    suspend fun createCategory(
        repoId: Long,
        accountGithubId: Long,
        name: String,
        featureType: FeatureDifficulty = FeatureDifficulty.SIMPLE
    ): CategoryEntity {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Category name cannot be empty." }
        val existing = categoryDao.getForRepo(repoId, accountGithubId)
        val nextOrder = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val entity = CategoryEntity(
            repositoryId = repoId,
            accountGithubId = accountGithubId,
            name = trimmed,
            featureType = featureType,
            sortOrder = nextOrder
        )
        categoryDao.upsert(entity)
        return entity
    }

    suspend fun renameCategory(category: CategoryEntity, newName: String) {
        val trimmed = newName.trim()
        require(trimmed.isNotEmpty()) { "Category name cannot be empty." }
        categoryDao.upsert(category.copy(name = trimmed))
    }

    suspend fun mergeCategories(sourceCategoryId: String, targetCategoryId: String) {
        require(sourceCategoryId != targetCategoryId) { "Cannot merge a category into itself." }
        categoryDao.mergeCategories(sourceCategoryId, targetCategoryId, System.currentTimeMillis())
    }

    suspend fun reorderCategories(ordered: List<CategoryEntity>) {
        val updated = ordered.mapIndexed { idx, cat -> cat.copy(sortOrder = idx) }
        categoryDao.updateAll(updated)
    }

    /**
     * Safe category deletion: if the category has features, a targetCategoryId must be supplied
     * so features are never silently deleted.
     */
    suspend fun deleteCategorySafely(categoryId: String, reassignToCategoryId: String?) {
        val cat = categoryDao.getById(categoryId) ?: return
        val featuresInCat = featureDao.getForRepo(cat.repositoryId, cat.accountGithubId)
            .filter { it.categoryId == categoryId }
        if (featuresInCat.isNotEmpty()) {
            require(!reassignToCategoryId.isNullOrBlank() && reassignToCategoryId != categoryId) {
                "Category has ${featuresInCat.size} features. Choose another category to move them to before deleting."
            }
            categoryDao.mergeCategories(categoryId, reassignToCategoryId, System.currentTimeMillis())
        } else {
            categoryDao.deleteById(categoryId)
        }
    }

    // --- Features ---
    suspend fun saveFeature(feature: FeatureEntity) {
        require(feature.title.isNotBlank()) { "Feature title is required." }
        require(feature.categoryId.isNotBlank()) { "Feature category is required." }
        val now = System.currentTimeMillis()
        featureDao.upsert(feature.copy(title = feature.title.trim(), updatedAt = now))
    }

    suspend fun duplicateFeature(feature: FeatureEntity): FeatureEntity {
        val now = System.currentTimeMillis()
        val copy = feature.copy(
            id = UUID.randomUUID().toString(),
            title = "${feature.title} (Copy)",
            createdAt = now,
            updatedAt = now
        )
        featureDao.upsert(copy)
        return copy
    }

    suspend fun moveFeatureToCategory(featureId: String, targetCategoryId: String) {
        featureDao.moveToCategory(featureId, targetCategoryId, System.currentTimeMillis())
    }

    suspend fun reorderFeatures(ordered: List<FeatureEntity>) {
        val now = System.currentTimeMillis()
        featureDao.updateAll(ordered.mapIndexed { idx, f -> f.copy(sortOrder = idx, updatedAt = now) })
    }

    suspend fun setFeaturesArchived(ids: List<String>, archived: Boolean) {
        if (ids.isEmpty()) return
        featureDao.setArchived(ids, archived, System.currentTimeMillis())
    }

    suspend fun bulkUpdateFeatureStatus(ids: List<String>, status: FeatureStatus) {
        if (ids.isEmpty()) return
        featureDao.bulkUpdateStatus(ids, status, System.currentTimeMillis())
    }

    suspend fun deleteFeatures(ids: List<String>) {
        if (ids.isEmpty()) return
        featureDao.deleteByIds(ids)
    }

    // --- Removal Items ---
    suspend fun saveRemovalItem(item: RemovalItemEntity) {
        require(item.title.isNotBlank()) { "Removal item title is required." }
        removalItemDao.upsert(item.copy(title = item.title.trim(), updatedAt = System.currentTimeMillis()))
    }

    suspend fun deleteRemovalItem(item: RemovalItemEntity) {
        removalItemDao.delete(item)
    }

    // --- Heavy Bugs ---
    suspend fun saveHeavyBug(bug: HeavyBugEntity) {
        require(bug.title.isNotBlank()) { "Bug title is required." }
        val nextSyncState = when (bug.syncState) {
            SyncState.IMPORTED, SyncState.SYNCED -> SyncState.LOCALLY_MODIFIED
            else -> bug.syncState
        }
        heavyBugDao.upsert(
            bug.copy(
                title = bug.title.trim(),
                syncState = nextSyncState,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun toggleHeavyBugFlag(bug: HeavyBugEntity, isHeavy: Boolean) {
        heavyBugDao.upsert(
            bug.copy(
                isHeavyBug = isHeavy,
                syncState = if (bug.githubIssueId != null) SyncState.LOCALLY_MODIFIED else bug.syncState,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun deleteHeavyBug(bug: HeavyBugEntity) {
        heavyBugDao.delete(bug)
    }

    // --- Links ---
    suspend fun addLink(link: ItemLinkEntity) = itemLinkDao.upsert(link)
    suspend fun deleteLink(link: ItemLinkEntity) = itemLinkDao.delete(link)
}
