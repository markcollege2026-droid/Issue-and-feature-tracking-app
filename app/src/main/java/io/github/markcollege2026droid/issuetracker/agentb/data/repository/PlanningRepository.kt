package io.github.markcollege2026droid.issuetracker.agentb.data.repository

import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.CategoryDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.FeatureDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.HeavyBugDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.ItemLinkDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.RemovalItemDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.CategoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.ItemLinkEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.CategoryFeatureType
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.SyncState
import kotlinx.coroutines.flow.Flow
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlanningRepository @Inject constructor(
    private val categoryDao: CategoryDao,
    private val featureDao: FeatureDao,
    private val removalItemDao: RemovalItemDao,
    private val heavyBugDao: HeavyBugDao,
    private val itemLinkDao: ItemLinkDao
) {
    fun observeCategories(repoId: Long): Flow<List<CategoryEntity>> = categoryDao.observeCategories(repoId)
    fun observeFeatures(repoId: Long): Flow<List<FeatureEntity>> = featureDao.observeFeatures(repoId)
    fun observeRemovalItems(repoId: Long): Flow<List<RemovalItemEntity>> = removalItemDao.observeRemovalItems(repoId)
    fun observeHeavyBugs(repoId: Long): Flow<List<HeavyBugEntity>> = heavyBugDao.observeHeavyBugs(repoId)
    fun observeLinks(repoId: Long): Flow<List<ItemLinkEntity>> = itemLinkDao.observeLinks(repoId)

    suspend fun createCategory(
        repoId: Long,
        name: String,
        featureType: CategoryFeatureType = CategoryFeatureType.BOTH
    ): CategoryEntity {
        val existing = categoryDao.getCategories(repoId)
        val nextOrder = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val category = CategoryEntity(
            repositoryId = repoId,
            name = name.trim(),
            featureType = featureType,
            sortOrder = nextOrder
        )
        categoryDao.upsertCategory(category)
        return category
    }

    suspend fun renameCategory(categoryId: String, newName: String) {
        val existing = categoryDao.getCategoryById(categoryId) ?: return
        categoryDao.upsertCategory(existing.copy(name = newName.trim()))
    }

    suspend fun reorderCategories(orderedIds: List<String>) {
        val updated = orderedIds.mapIndexedNotNull { index, id ->
            categoryDao.getCategoryById(id)?.copy(sortOrder = index)
        }
        if (updated.isNotEmpty()) {
            categoryDao.updateCategories(updated)
        }
    }

    suspend fun mergeCategories(sourceCategoryId: String, targetCategoryId: String) {
        categoryDao.mergeCategories(sourceCategoryId, targetCategoryId)
    }

    suspend fun deleteCategorySafely(categoryId: String, targetCategoryId: String?) {
        categoryDao.deleteCategoryMovingFeatures(categoryId, targetCategoryId)
    }

    suspend fun saveFeature(feature: FeatureEntity) {
        val now = System.currentTimeMillis()
        val existing = featureDao.getFeatureById(feature.id)
        val syncState = if (existing == null) SyncState.LOCAL_ONLY else SyncState.LOCALLY_MODIFIED
        featureDao.upsertFeature(feature.copy(updatedAt = now, syncState = syncState))
    }

    suspend fun duplicateFeature(featureId: String): FeatureEntity? {
        val original = featureDao.getFeatureById(featureId) ?: return null
        val now = System.currentTimeMillis()
        val copy = original.copy(
            id = UUID.randomUUID().toString(),
            title = "${original.title} (Copy)",
            syncState = SyncState.LOCAL_ONLY,
            createdAt = now,
            updatedAt = now
        )
        featureDao.upsertFeature(copy)
        return copy
    }

    suspend fun toggleArchiveFeature(featureId: String) {
        val existing = featureDao.getFeatureById(featureId) ?: return
        featureDao.upsertFeature(
            existing.copy(isArchived = !existing.isArchived, updatedAt = System.currentTimeMillis())
        )
    }

    suspend fun deleteFeature(featureId: String) {
        featureDao.deleteFeatureById(featureId)
    }

    suspend fun reorderFeatures(orderedIds: List<String>) {
        val now = System.currentTimeMillis()
        val updated = orderedIds.mapIndexedNotNull { index, id ->
            featureDao.getFeatureById(id)?.copy(sortOrder = index, updatedAt = now)
        }
        if (updated.isNotEmpty()) {
            featureDao.updateFeatures(updated)
        }
    }

    suspend fun bulkUpdateFeatureStatus(ids: List<String>, status: FeatureStatus) {
        if (ids.isEmpty()) return
        featureDao.bulkUpdateStatus(ids, status, System.currentTimeMillis())
    }

    suspend fun bulkMoveFeaturesToCategory(ids: List<String>, categoryId: String) {
        if (ids.isEmpty()) return
        featureDao.bulkMoveCategory(ids, categoryId, System.currentTimeMillis())
    }

    suspend fun bulkArchiveFeatures(ids: List<String>, archived: Boolean) {
        if (ids.isEmpty()) return
        featureDao.bulkSetArchived(ids, archived, System.currentTimeMillis())
    }

    suspend fun saveRemovalItem(item: RemovalItemEntity) {
        val now = System.currentTimeMillis()
        val existing = removalItemDao.getRemovalItemById(item.id)
        val syncState = if (existing == null) SyncState.LOCAL_ONLY else SyncState.LOCALLY_MODIFIED
        removalItemDao.upsertRemovalItem(item.copy(updatedAt = now, syncState = syncState))
    }

    suspend fun toggleArchiveRemovalItem(itemId: String) {
        val existing = removalItemDao.getRemovalItemById(itemId) ?: return
        removalItemDao.upsertRemovalItem(
            existing.copy(isArchived = !existing.isArchived, updatedAt = System.currentTimeMillis())
        )
    }

    suspend fun deleteRemovalItem(itemId: String) {
        removalItemDao.deleteRemovalItemById(itemId)
    }

    suspend fun saveHeavyBug(bug: HeavyBugEntity) {
        val now = System.currentTimeMillis()
        val existing = heavyBugDao.getHeavyBugById(bug.id)
        val syncState = when {
            existing == null && bug.githubIssueId == null -> SyncState.LOCAL_ONLY
            existing != null && existing.githubIssueId != null -> SyncState.LOCALLY_MODIFIED
            else -> bug.syncState
        }
        heavyBugDao.upsertHeavyBug(bug.copy(updatedAt = now, syncState = syncState))
    }

    suspend fun toggleMarkAsHeavyBug(bugId: String) {
        val existing = heavyBugDao.getHeavyBugById(bugId) ?: return
        heavyBugDao.upsertHeavyBug(
            existing.copy(
                isHeavyBug = !existing.isHeavyBug,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun deleteHeavyBug(bugId: String) {
        heavyBugDao.deleteHeavyBugById(bugId)
    }

    suspend fun addLink(link: ItemLinkEntity) {
        itemLinkDao.upsertLink(link)
    }

    suspend fun deleteLink(linkId: String) {
        itemLinkDao.deleteLinkById(linkId)
    }
}
