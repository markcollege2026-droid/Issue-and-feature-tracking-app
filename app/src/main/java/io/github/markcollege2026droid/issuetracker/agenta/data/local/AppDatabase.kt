package io.github.markcollege2026droid.issuetracker.agenta.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.CategoryDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.FeatureDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.HeavyBugDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.ItemLinkDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.RemovalItemDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.RepositoryDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.UserDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.CategoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.ItemLinkEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.UserEntity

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
    exportSchema = true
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
        const val DATABASE_NAME = "issue_tracker_agenta.db"

        /**
         * Explicit non-destructive migrations list.
         * Never use fallbackToDestructiveMigration() so local planning data is preserved.
         */
        val ALL_MIGRATIONS: Array<Migration> = emptyArray()
    }
}
