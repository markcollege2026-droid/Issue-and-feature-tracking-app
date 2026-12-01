package io.github.markcollege2026droid.issuetracker.agentb.data.local.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.CategoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.ItemLinkEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.UserEntity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RepoSyncStatus
import kotlinx.coroutines.flow.Flow

data class RepositoryWithCounts(
    @Embedded val repository: RepositoryEntity,
    val localFeatureCount: Int,
    val localRemovalCount: Int,
    val heavyBugCount: Int
) {
    val totalTrackedCount: Int
        get() = localFeatureCount + localRemovalCount + heavyBugCount
}

@Dao
interface UserDao {
    @Query("SELECT * FROM users ORDER BY username ASC")
    fun observeAllUsers(): Flow<List<UserEntity>>

    @Query("SELECT * FROM users WHERE githubId = :githubId LIMIT 1")
    suspend fun getUserById(githubId: Long): UserEntity?

    @Query("SELECT * FROM users WHERE githubId = :githubId LIMIT 1")
    fun observeUserById(githubId: Long): Flow<UserEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUser(user: UserEntity)

    @Query("DELETE FROM users WHERE githubId = :githubId")
    suspend fun deleteUser(githubId: Long)
}

@Dao
interface RepositoryDao {
    @Query(
        """
        SELECT r.*,
            (SELECT COUNT(*) FROM features f WHERE f.repositoryId = r.githubRepoId AND f.isArchived = 0) AS localFeatureCount,
            (SELECT COUNT(*) FROM removal_items rm WHERE rm.repositoryId = r.githubRepoId AND rm.isArchived = 0) AS localRemovalCount,
            (SELECT COUNT(*) FROM heavy_bugs hb WHERE hb.repositoryId = r.githubRepoId AND hb.isHeavyBug = 1) AS heavyBugCount
        FROM repositories r
        WHERE r.accountGithubId = :accountGithubId
        ORDER BY r.remoteUpdatedAt DESC
        """
    )
    fun observeRepositoriesWithCounts(accountGithubId: Long): Flow<List<RepositoryWithCounts>>

    @Query("SELECT * FROM repositories WHERE githubRepoId = :repoId LIMIT 1")
    fun observeRepository(repoId: Long): Flow<RepositoryEntity?>

    @Query("SELECT * FROM repositories WHERE githubRepoId = :repoId LIMIT 1")
    suspend fun getRepository(repoId: Long): RepositoryEntity?

    @Query("SELECT * FROM repositories WHERE accountGithubId = :accountGithubId")
    suspend fun getRepositoriesForAccount(accountGithubId: Long): List<RepositoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRepositories(repos: List<RepositoryEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRepository(repo: RepositoryEntity)

    @Query(
        """
        UPDATE repositories
        SET syncStatus = :status, lastSyncError = :error, lastSyncedAt = COALESCE(:syncedAt, lastSyncedAt)
        WHERE githubRepoId = :repoId
        """
    )
    suspend fun updateSyncStatus(
        repoId: Long,
        status: RepoSyncStatus,
        error: String? = null,
        syncedAt: Long? = null
    )
}

@Dao
interface CategoryDao {
    @Query("SELECT * FROM categories WHERE repositoryId = :repoId ORDER BY sortOrder ASC, name ASC")
    fun observeCategories(repoId: Long): Flow<List<CategoryEntity>>

    @Query("SELECT * FROM categories WHERE repositoryId = :repoId ORDER BY sortOrder ASC, name ASC")
    suspend fun getCategories(repoId: Long): List<CategoryEntity>

    @Query("SELECT * FROM categories WHERE id = :id LIMIT 1")
    suspend fun getCategoryById(id: String): CategoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCategory(category: CategoryEntity)

    @Update
    suspend fun updateCategories(categories: List<CategoryEntity>)

    @Query("UPDATE features SET categoryId = :targetCategoryId, updatedAt = :now WHERE categoryId = :sourceCategoryId")
    suspend fun moveFeaturesToCategory(sourceCategoryId: String, targetCategoryId: String, now: Long)

    @Query("SELECT COUNT(*) FROM features WHERE categoryId = :categoryId")
    suspend fun countFeaturesInCategory(categoryId: String): Int

    @Query("DELETE FROM categories WHERE id = :categoryId")
    suspend fun deleteCategoryById(categoryId: String)

    @Transaction
    suspend fun mergeCategories(sourceCategoryId: String, targetCategoryId: String) {
        require(sourceCategoryId != targetCategoryId) { "Cannot merge a category into itself" }
        moveFeaturesToCategory(sourceCategoryId, targetCategoryId, System.currentTimeMillis())
        deleteCategoryById(sourceCategoryId)
    }

    @Transaction
    suspend fun deleteCategoryMovingFeatures(categoryId: String, targetCategoryId: String?) {
        val count = countFeaturesInCategory(categoryId)
        if (count > 0) {
            require(!targetCategoryId.isNullOrBlank() && targetCategoryId != categoryId) {
                "Target category is required to move $count feature(s) before deleting"
            }
            moveFeaturesToCategory(categoryId, targetCategoryId, System.currentTimeMillis())
        }
        deleteCategoryById(categoryId)
    }
}

@Dao
interface FeatureDao {
    @Query("SELECT * FROM features WHERE repositoryId = :repoId ORDER BY sortOrder ASC, updatedAt DESC")
    fun observeFeatures(repoId: Long): Flow<List<FeatureEntity>>

    @Query("SELECT * FROM features WHERE repositoryId = :repoId ORDER BY sortOrder ASC, updatedAt DESC")
    suspend fun getFeatures(repoId: Long): List<FeatureEntity>

    @Query("SELECT * FROM features WHERE id = :id LIMIT 1")
    suspend fun getFeatureById(id: String): FeatureEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFeature(feature: FeatureEntity)

    @Update
    suspend fun updateFeatures(features: List<FeatureEntity>)

    @Query("DELETE FROM features WHERE id = :id")
    suspend fun deleteFeatureById(id: String)

    @Query("UPDATE features SET status = :status, updatedAt = :now WHERE id IN (:ids)")
    suspend fun bulkUpdateStatus(ids: List<String>, status: FeatureStatus, now: Long)

    @Query("UPDATE features SET categoryId = :categoryId, updatedAt = :now WHERE id IN (:ids)")
    suspend fun bulkMoveCategory(ids: List<String>, categoryId: String, now: Long)

    @Query("UPDATE features SET isArchived = :archived, updatedAt = :now WHERE id IN (:ids)")
    suspend fun bulkSetArchived(ids: List<String>, archived: Boolean, now: Long)
}

@Dao
interface RemovalItemDao {
    @Query("SELECT * FROM removal_items WHERE repositoryId = :repoId ORDER BY updatedAt DESC")
    fun observeRemovalItems(repoId: Long): Flow<List<RemovalItemEntity>>

    @Query("SELECT * FROM removal_items WHERE repositoryId = :repoId ORDER BY updatedAt DESC")
    suspend fun getRemovalItems(repoId: Long): List<RemovalItemEntity>

    @Query("SELECT * FROM removal_items WHERE id = :id LIMIT 1")
    suspend fun getRemovalItemById(id: String): RemovalItemEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRemovalItem(item: RemovalItemEntity)

    @Query("DELETE FROM removal_items WHERE id = :id")
    suspend fun deleteRemovalItemById(id: String)
}

@Dao
interface HeavyBugDao {
    @Query("SELECT * FROM heavy_bugs WHERE repositoryId = :repoId ORDER BY isHeavyBug DESC, updatedAt DESC")
    fun observeHeavyBugs(repoId: Long): Flow<List<HeavyBugEntity>>

    @Query("SELECT * FROM heavy_bugs WHERE repositoryId = :repoId")
    suspend fun getHeavyBugs(repoId: Long): List<HeavyBugEntity>

    @Query("SELECT * FROM heavy_bugs WHERE id = :id LIMIT 1")
    suspend fun getHeavyBugById(id: String): HeavyBugEntity?

    @Query("SELECT * FROM heavy_bugs WHERE repositoryId = :repoId AND githubIssueId = :githubIssueId LIMIT 1")
    suspend fun getByGithubIssueId(repoId: Long, githubIssueId: Long): HeavyBugEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHeavyBug(bug: HeavyBugEntity)

    @Query("DELETE FROM heavy_bugs WHERE id = :id")
    suspend fun deleteHeavyBugById(id: String)
}

@Dao
interface ItemLinkDao {
    @Query("SELECT * FROM item_links WHERE repositoryId = :repoId ORDER BY createdAt DESC")
    fun observeLinks(repoId: Long): Flow<List<ItemLinkEntity>>

    @Query("SELECT * FROM item_links WHERE sourceItemId = :sourceItemId")
    fun observeLinksForItem(sourceItemId: String): Flow<List<ItemLinkEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLink(link: ItemLinkEntity)

    @Query("DELETE FROM item_links WHERE id = :id")
    suspend fun deleteLinkById(id: String)
}
