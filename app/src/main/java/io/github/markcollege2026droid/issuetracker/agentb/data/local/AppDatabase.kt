package io.github.markcollege2026droid.issuetracker.agentb.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.CategoryDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.FeatureDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.HeavyBugDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.ItemLinkDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.RemovalItemDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.RepositoryDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.UserDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.CategoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.ItemLinkEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.UserEntity

@Database(
    entities = [
        UserEntity::class,
        RepositoryEntity::class,
        CategoryEntity::class,
        FeatureEntity::class,
        RemovalItemEntity::class,
        HeavyBugEntity::class,
        ItemLinkEntity::class
    ],
    version = 1,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun userDao(): UserDao
    abstract fun repositoryDao(): RepositoryDao
    abstract fun categoryDao(): CategoryDao
    abstract fun featureDao(): FeatureDao
    abstract fun removalItemDao(): RemovalItemDao
    abstract fun heavyBugDao(): HeavyBugDao
    abstract fun itemLinkDao(): ItemLinkDao

    companion object {
        const val DATABASE_NAME = "issue_tracker_agentb.db"
    }
}
