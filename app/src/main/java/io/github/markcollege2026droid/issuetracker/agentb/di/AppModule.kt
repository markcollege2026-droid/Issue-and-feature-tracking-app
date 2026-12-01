package io.github.markcollege2026droid.issuetracker.agentb.di

import android.content.Context
import androidx.room.Room
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.github.markcollege2026droid.issuetracker.agentb.data.local.AppDatabase
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.CategoryDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.FeatureDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.HeavyBugDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.ItemLinkDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.RemovalItemDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.RepositoryDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.UserDao
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.GitHubApiService
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.GitHubAuthInterceptor
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.GitHubOAuthService
import io.github.markcollege2026droid.issuetracker.agentb.data.security.AndroidKeystoreTokenStorage
import io.github.markcollege2026droid.issuetracker.agentb.data.security.TokenStorage
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit
import javax.inject.Named
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class SecurityBindingsModule {
    @Binds
    @Singleton
    abstract fun bindTokenStorage(impl: AndroidKeystoreTokenStorage): TokenStorage
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AppDatabase {
        return Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            AppDatabase.DATABASE_NAME
        ).build()
    }

    @Provides fun provideUserDao(db: AppDatabase): UserDao = db.userDao()
    @Provides fun provideRepositoryDao(db: AppDatabase): RepositoryDao = db.repositoryDao()
    @Provides fun provideCategoryDao(db: AppDatabase): CategoryDao = db.categoryDao()
    @Provides fun provideFeatureDao(db: AppDatabase): FeatureDao = db.featureDao()
    @Provides fun provideRemovalItemDao(db: AppDatabase): RemovalItemDao = db.removalItemDao()
    @Provides fun provideHeavyBugDao(db: AppDatabase): HeavyBugDao = db.heavyBugDao()
    @Provides fun provideItemLinkDao(db: AppDatabase): ItemLinkDao = db.itemLinkDao()

    @Provides
    @Singleton
    fun provideOkHttpClient(authInterceptor: GitHubAuthInterceptor): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(authInterceptor)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Provides
    @Singleton
    @Named("githubApi")
    fun provideGitHubApiRetrofit(okHttpClient: OkHttpClient, json: Json): Retrofit {
        return Retrofit.Builder()
            .baseUrl("https://api.github.com/")
            .client(okHttpClient)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
    }

    @Provides
    @Singleton
    @Named("githubOAuth")
    fun provideGitHubOAuthRetrofit(json: Json): Retrofit {
        val plainClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        return Retrofit.Builder()
            .baseUrl("https://github.com/")
            .client(plainClient)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
    }

    @Provides
    @Singleton
    fun provideGitHubApiService(@Named("githubApi") retrofit: Retrofit): GitHubApiService {
        return retrofit.create(GitHubApiService::class.java)
    }

    @Provides
    @Singleton
    fun provideGitHubOAuthService(@Named("githubOAuth") retrofit: Retrofit): GitHubOAuthService {
        return retrofit.create(GitHubOAuthService::class.java)
    }
}
