package io.github.markcollege2026droid.issuetracker.agenta.di

import android.content.Context
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.github.markcollege2026droid.issuetracker.agenta.data.local.AppDatabase
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.CategoryDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.FeatureDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.HeavyBugDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.ItemLinkDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.RemovalItemDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.RepositoryDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.UserDao
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.GitHubApiService
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.GitHubAuthApiService
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.GitHubAuthInterceptor
import io.github.markcollege2026droid.issuetracker.agenta.data.security.AppPreferences
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, AppDatabase.DATABASE_NAME)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .build()

    @Provides fun provideUserDao(db: AppDatabase): UserDao = db.userDao()
    @Provides fun provideRepositoryDao(db: AppDatabase): RepositoryDao = db.repositoryDao()
    @Provides fun provideCategoryDao(db: AppDatabase): CategoryDao = db.categoryDao()
    @Provides fun provideFeatureDao(db: AppDatabase): FeatureDao = db.featureDao()
    @Provides fun provideRemovalItemDao(db: AppDatabase): RemovalItemDao = db.removalItemDao()
    @Provides fun provideHeavyBugDao(db: AppDatabase): HeavyBugDao = db.heavyBugDao()
    @Provides fun provideItemLinkDao(db: AppDatabase): ItemLinkDao = db.itemLinkDao()

    @Provides
    @Singleton
    fun provideOkHttpClient(preferences: AppPreferences): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(GitHubAuthInterceptor(preferences))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

    @Provides
    @Singleton
    fun provideGitHubApiService(client: OkHttpClient, json: Json): GitHubApiService =
        Retrofit.Builder()
            .baseUrl("https://api.github.com/")
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(GitHubApiService::class.java)

    @Provides
    @Singleton
    fun provideGitHubAuthApiService(json: Json): GitHubAuthApiService =
        Retrofit.Builder()
            .baseUrl("https://github.com/")
            .client(OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).build())
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(GitHubAuthApiService::class.java)
}
