package io.github.markcollege2026droid.issuetracker.agenta.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.CategoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.ItemLinkEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepoSyncStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryWithCounts
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.UserEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface UserDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(user: UserEntity)

    @Query("SELECT * FROM users ORDER BY username ASC")
    fun observeAllUsers(): Flow<List<UserEntity>>

    @Query("SELECT * FROM users WHERE githubId = :githubId LIMIT 1")
    suspend fun getById(githubId: Long): UserEntity?

    @Query("SELECT * FROM users WHERE githubId = :githubId LIMIT 1")
    fun observeById(githubId: Long): Flow<UserEntity?>

    @Query("DELETE FROM users WHERE githubId = :githubId")
    suspend fun deleteById(githubId: Long)
}

@Dao
interface RepositoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(repos: List<RepositoryEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(repo: RepositoryEntity)

    @Query(
        """
        SELECT r.*,
            (SELECT COUNT(*) FROM features f WHERE f.repositoryId = r.githubRepoId AND f.accountGithubId = r.accountGithubId AND f.isArchived = 0) AS featureCount,
            (SELECT COUNT(*) FROM removal_items rm WHERE rm.repositoryId = r.githubRepoId AND rm.accountGithubId = r.accountGithubId AND rm.isArchived = 0) AS removalCount,
            (SELECT COUNT(*) FROM heavy_bugs hb WHERE hb.repositoryId = r.githubRepoId AND hb.accountGithubId = r.accountGithubId AND hb.isHeavyBug = 1) AS heavyBugCount
        FROM repositories r
        WHERE r.accountGithubId = :accountGithubId
        ORDER BY r.updatedAt DESC
        """
    )
    fun observeRepositoriesWithCounts(accountGithubId: Long): Flow<List<RepositoryWithCounts>>

    @Query("SELECT * FROM repositories WHERE githubRepoId = :repoId AND accountGithubId = :accountGithubId LIMIT 1")
    fun observeRepository(repoId: Long, accountGithubId: Long): Flow<RepositoryEntity?>

    @Query("SELECT * FROM repositories WHERE githubRepoId = :repoId AND accountGithubId = :accountGithubId LIMIT 1")
    suspend fun getRepository(repoId: Long, accountGithubId: Long): RepositoryEntity?

    @Query("UPDATE repositories SET syncStatus = :status, lastSyncError = :error WHERE githubRepoId = :repoId AND accountGithubId = :accountGithubId")
    suspend fun updateSyncStatus(repoId: Long, accountGithubId: Long, status: RepoSyncStatus, error: String?)

    @Query("UPDATE repositories SET lastSyncedAt = :syncedAt, syncStatus = :status, lastSyncError = NULL WHERE githubRepoId = :repoId AND accountGithubId = :accountGithubId")
    suspend fun markSynced(repoId: Long, accountGithubId: Long, syncedAt: Long, status: RepoSyncStatus = RepoSyncStatus.SYNCED)
}

@Dao
interface CategoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(category: CategoryEntity)

    @Update
    suspend fun updateAll(categories: List<CategoryEntity>)

    @Delete
    suspend fun delete(category: CategoryEntity)

    @Query("SELECT * FROM categories WHERE repositoryId = :repoId AND accountGithubId = :accountGithubId ORDER BY sortOrder ASC, name ASC")
    fun observeForRepo(repoId: Long, accountGithubId: Long): Flow<List<CategoryEntity>>

    @Query("SELECT * FROM categories WHERE repositoryId = :repoId AND accountGithubId = :accountGithubId ORDER BY sortOrder ASC, name ASC")
    suspend fun getForRepo(repoId: Long, accountGithubId: Long): List<CategoryEntity>

    @Query("SELECT * FROM categories WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): CategoryEntity?

    @Query("UPDATE features SET categoryId = :targetCategoryId, updatedAt = :now WHERE categoryId = :sourceCategoryId")
    suspend fun reassignFeatures(sourceCategoryId: String, targetCategoryId: String, now: Long)

    @Query("DELETE FROM categories WHERE id = :categoryId")
    suspend fun deleteById(categoryId: String)

    @Transaction
    suspend fun mergeCategories(sourceCategoryId: String, targetCategoryId: String, now: Long) {
        if (sourceCategoryId == targetCategoryId) return
        reassignFeatures(sourceCategoryId, targetCategoryId, now)
        deleteById(sourceCategoryId)
    }
}

@Dao
interface FeatureDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(feature: FeatureEntity)

    @Update
    suspend fun updateAll(features: List<FeatureEntity>)

    @Delete
    suspend fun delete(feature: FeatureEntity)

    @Query("DELETE FROM features WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("SELECT * FROM features WHERE repositoryId = :repoId AND accountGithubId = :accountGithubId ORDER BY sortOrder ASC, updatedAt DESC")
    fun observeForRepo(repoId: Long, accountGithubId: Long): Flow<List<FeatureEntity>>

    @Query("SELECT * FROM features WHERE repositoryId = :repoId AND accountGithubId = :accountGithubId ORDER BY sortOrder ASC, updatedAt DESC")
    suspend fun getForRepo(repoId: Long, accountGithubId: Long): List<FeatureEntity>

    @Query("SELECT * FROM features WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): FeatureEntity?

    @Query("UPDATE features SET categoryId = :targetCategoryId, updatedAt = :now WHERE id = :featureId")
    suspend fun moveToCategory(featureId: String, targetCategoryId: String, now: Long)

    @Query("UPDATE features SET isArchived = :archived, updatedAt = :now WHERE id IN (:ids)")
    suspend fun setArchived(ids: List<String>, archived: Boolean, now: Long)

    @Query("UPDATE features SET status = :status, updatedAt = :now WHERE id IN (:ids)")
    suspend fun bulkUpdateStatus(ids: List<String>, status: FeatureStatus, now: Long)
}

@Dao
interface RemovalItemDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: RemovalItemEntity)

    @Delete
    suspend fun delete(item: RemovalItemEntity)

    @Query("SELECT * FROM removal_items WHERE repositoryId = :repoId AND accountGithubId = :accountGithubId ORDER BY updatedAt DESC")
    fun observeForRepo(repoId: Long, accountGithubId: Long): Flow<List<RemovalItemEntity>>

    @Query("SELECT * FROM removal_items WHERE repositoryId = :repoId AND accountGithubId = :accountGithubId ORDER BY updatedAt DESC")
    suspend fun getForRepo(repoId: Long, accountGithubId: Long): List<RemovalItemEntity>

    @Query("SELECT * FROM removal_items WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): RemovalItemEntity?
}

@Dao
interface HeavyBugDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(bug: HeavyBugEntity)

    @Delete
    suspend fun delete(bug: HeavyBugEntity)

    @Query("SELECT * FROM heavy_bugs WHERE repositoryId = :repoId AND accountGithubId = :accountGithubId ORDER BY updatedAt DESC")
    fun observeForRepo(repoId: Long, accountGithubId: Long): Flow<List<HeavyBugEntity>>

    @Query("SELECT * FROM heavy_bugs WHERE repositoryId = :repoId AND accountGithubId = :accountGithubId ORDER BY updatedAt DESC")
    suspend fun getForRepo(repoId: Long, accountGithubId: Long): List<HeavyBugEntity>

    @Query("SELECT * FROM heavy_bugs WHERE repositoryId = :repoId AND accountGithubId = :accountGithubId AND githubIssueId = :githubIssueId LIMIT 1")
    suspend fun findByGitHubIssueId(repoId: Long, accountGithubId: Long, githubIssueId: Long): HeavyBugEntity?

    @Query("SELECT * FROM heavy_bugs WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): HeavyBugEntity?

    @Query("SELECT * FROM heavy_bugs WHERE pendingGithubCreate = 1 AND accountGithubId = :accountGithubId")
    suspend fun getPendingGitHubCreations(accountGithubId: Long): List<HeavyBugEntity>
}

@Dao
interface ItemLinkDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(link: ItemLinkEntity)

    @Delete
    suspend fun delete(link: ItemLinkEntity)

    @Query("SELECT * FROM item_links WHERE repositoryId = :repoId ORDER BY createdAt DESC")
    fun observeForRepo(repoId: Long): Flow<List<ItemLinkEntity>>

    @Query("SELECT * FROM item_links WHERE sourceItemId = :sourceItemId")
    suspend fun getForSource(sourceItemId: String): List<ItemLinkEntity>
}
