package dev.repositorytracker

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.hilt.work.HiltWorker
import androidx.hilt.work.HiltWorkerFactory
import androidx.room.Room
import androidx.work.*
import dagger.Module
import dagger.Provides
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.InstallIn
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

@HiltAndroidApp
class TrackerApp : Application(), Configuration.Provider {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    override val workManagerConfiguration get() = Configuration.Builder().setWorkerFactory(workerFactory).build()
}

@Module @InstallIn(SingletonComponent::class)
object TrackerModule {
    @Provides @Singleton fun database(@ApplicationContext context: Context): TrackerDatabase =
        Room.databaseBuilder(context, TrackerDatabase::class.java, "repo-ledger.db").addMigrations(MIGRATION_1_2).build()

    private fun client(base: String, api: Boolean): Retrofit {
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(35, TimeUnit.SECONDS).addInterceptor { chain ->
                val request = chain.request().newBuilder().header("Accept", if (api) "application/vnd.github+json" else "application/json")
                if (api) request.header("X-GitHub-Api-Version", "2022-11-28")
                chain.proceed(request.build())
            }.build()
        return Retrofit.Builder().baseUrl(base).client(http)
            .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType())).build()
    }
    @Provides @Singleton fun github(): GithubApi = client("https://api.github.com/", true).create(GithubApi::class.java)
    @Provides fun githubCredentials(vault: TokenVault): GithubCredentials = vault
    @Provides @Singleton fun device(): DeviceApi = client("https://github.com/", false).create(DeviceApi::class.java)
}

private val Context.settings by preferencesDataStore("ledger_settings")
data class Preferences(
    val active: Long? = null,
    val pulls: Boolean = false,
    val auto: Boolean = true,
    val readClient: String = BuildConfig.GITHUB_READ_CLIENT_ID,
    val writeClient: String = BuildConfig.GITHUB_WRITE_CLIENT_ID
) {
    fun githubClient(write: Boolean) = if (write) writeClient else readClient
}

@Singleton
class Settings @Inject constructor(@ApplicationContext private val context: Context) {
    private val active = longPreferencesKey("active_account")
    private val pulls = booleanPreferencesKey("include_pull_requests")
    private val auto = booleanPreferencesKey("automatic_sync")
    private val readClient = stringPreferencesKey("public_github_read_client_id")
    private val writeClient = stringPreferencesKey("public_github_write_client_id")
    val data = context.settings.data.catch { if (it is java.io.IOException) emit(androidx.datastore.preferences.core.emptyPreferences()) else throw it }
        .map { Preferences(it[active], it[pulls] ?: false, it[auto] ?: true,
            it[readClient] ?: BuildConfig.GITHUB_READ_CLIENT_ID, it[writeClient] ?: BuildConfig.GITHUB_WRITE_CLIENT_ID) }
    suspend fun connected(id: Long, client: String, write: Boolean) {
        context.settings.edit {
            it[if (write) writeClient else readClient] = client
            if (!write) it[active] = id
        }
        if (!write) schedule()
    }
    suspend fun account(id: Long?) { context.settings.edit { if (id == null) it.remove(active) else it[active] = id }; schedule() }
    suspend fun includePulls(value: Boolean) { context.settings.edit { it[pulls] = value } }
    suspend fun automatic(value: Boolean) { context.settings.edit { it[auto] = value }; schedule() }
    suspend fun schedule() {
        val pref = data.first()
        val work = WorkManager.getInstance(context)
        if (!pref.auto || pref.active == null || pref.active == SAMPLE) work.cancelUniqueWork("github-refresh")
        else work.enqueueUniquePeriodicWork("github-refresh", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<RefreshWorker>(1, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES).build())
    }
    val online = callbackFlow {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        fun check() { trySend(manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = check()
            override fun onLost(network: Network) = check()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = check()
        }
        manager.registerDefaultNetworkCallback(cb); check()
        awaitClose { manager.unregisterNetworkCallback(cb) }
    }.distinctUntilChanged()
}

interface GithubCredentials {
    fun set(user: Long, write: Boolean, token: String)
    fun get(user: Long, write: Boolean): String?
    fun clear(user: Long, write: Boolean)
    fun clearIfMatching(user: Long, write: Boolean, token: String)
}

/** Only authenticated ciphertext and its random IV reach disk; the AES key cannot be exported. */
@Singleton
class TokenVault @Inject constructor(@ApplicationContext context: Context) : GithubCredentials {
    private val files = context.getSharedPreferences("oauth_ciphertext", Context.MODE_PRIVATE)
    private val namespace = "repo-ledger.oauth.v1"
    private fun name(user: Long, write: Boolean) = "$user:${if (write) "write" else "read"}"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(namespace, null) as? SecretKey ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(namespace, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    @Synchronized override fun get(user: Long, write: Boolean): String? {
        val name = name(user, write)
        val data = files.getString(name, null) ?: return null
        return try {
            val bytes = Base64.decode(data, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            cipher.updateAAD(name.toByteArray())
            cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
        } catch (_: Exception) { files.edit().remove(name).apply(); null }
    }
    @Synchronized override fun set(user: Long, write: Boolean, token: String) {
        val name = name(user, write)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.toByteArray())
        val encoded = Base64.encodeToString(cipher.iv + cipher.doFinal(token.toByteArray()), Base64.NO_WRAP)
        check(files.edit().putString(name, encoded).commit())
    }
    @Synchronized override fun clear(user: Long, write: Boolean) { files.edit().remove(name(user, write)).apply() }
    @Synchronized override fun clearIfMatching(user: Long, write: Boolean, token: String) {
        if (get(user, write) == token) clear(user, write)
    }
}

/** Shared account verification and credential lifecycle for both sign-in methods. */
@Singleton
class GithubAuthorization @Inject constructor(private val api: GithubApi, private val vault: GithubCredentials,
    private val db: TrackerDatabase, private val settings: Settings, private val store: TrackerStore) {
    suspend fun initialAccount(write: Boolean): Long? {
        val active = settings.data.first().active
        if (write && (active == null || active == SAMPLE || withContext(Dispatchers.IO) { vault.get(active, false) } == null)) {
            throw UserError("Connect a GitHub account for reading before enabling issue creation.")
        }
        return active
    }

    suspend fun complete(write: Boolean, initialUser: Long?, client: String, token: String) {
        if (!token.startsWith("ghu_")) throw UserError("Use a GitHub App, not an OAuth App or a personal access token.")
        val user = retryRead { api.user(auth(token)).checked() }
        store.accountTransition { saveAuthorization(write, initialUser, client, token, user) }
    }

    private suspend fun saveAuthorization(write: Boolean, initialUser: Long?, client: String, token: String, user: GithubUser) {
        val prefs = settings.data.first()
        if (prefs.active != initialUser) throw UserError("The active account changed. Start authorization again.")
        if (client == prefs.githubClient(!write)) throw UserError("Use separate GitHub Apps for read access and issue creation.")
        if (write && (initialUser != user.id || withContext(Dispatchers.IO) { vault.get(user.id, false) } == null)) {
            throw UserError("Authorize issue creation using the same connected GitHub account.")
        }
        if (!write) {
            val dao = db.dao()
            dao.saveUser(User(user.id, user.login, user.avatar, dao.user(user.id).first()?.createdAt ?: now()))
        }
        withContext(Dispatchers.IO) { vault.set(user.id, write, token) }
        settings.connected(user.id, client, write)
        if (!write && initialUser != null && initialUser != SAMPLE && initialUser != user.id) {
            withContext(Dispatchers.IO) {
                vault.clear(initialUser, true)
                vault.clear(initialUser, false)
            }
        }
    }
}

@Singleton
class DeviceLogin @Inject constructor(private val device: DeviceApi, private val authorization: GithubAuthorization,
    private val settings: Settings) {
    suspend fun start(write: Boolean, enteredClient: String?, onCode: (DeviceCode) -> Unit) {
        val initialUser = authorization.initialAccount(write)
        val prefs = settings.data.first()
        val client = (enteredClient ?: prefs.githubClient(write)).trim()
        if (!isGithubAppClientId(client)) throw UserError("Enter the public Client ID of a GitHub App, not an App ID, token, or client secret.")
        if (client == prefs.githubClient(!write)) throw UserError("Use separate GitHub Apps for read access and issue creation.")
        val challenge = device.code(client).challengeResult()
        onCode(challenge.prompt())
        val deviceCode = checkNotNull(challenge.device)
        val deadline = SystemClock.elapsedRealtime() + challenge.expires * 1000
        var interval = challenge.interval.coerceIn(5, 3600)
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(minOf(interval * 1000, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)))
            if (SystemClock.elapsedRealtime() >= deadline) break
            val result = try { device.token(client, deviceCode).tokenResult() }
                catch (_: java.io.IOException) { continue }
                catch (e: GitFailure) { if (e.status in 500..599) continue else throw e }
            val token = result.token
            if (token != null && result.error == null) {
                authorization.complete(write, initialUser, client, token)
                return
            }
            when (val error = result.error) {
                "authorization_pending" -> Unit
                "slow_down" -> interval = devicePollInterval(interval, result.interval)
                else -> throw deviceError(error.orEmpty())
            }
        }
        throw deviceError("expired_token")
    }
}

@HiltWorker
class RefreshWorker @AssistedInject constructor(@Assisted context: Context, @Assisted params: WorkerParameters,
    private val store: TrackerStore, private val settings: Settings) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val pref = settings.data.first()
        val id = pref.active?.takeUnless { it == SAMPLE || !pref.auto } ?: return Result.success()
        return try { store.refreshWorkspace(id); Result.success() }
        catch (e: CancellationException) { throw e }
        catch (e: GitFailure) { if (e.status == 429 || e.status in 500..599) Result.retry() else Result.success() }
        catch (_: java.io.IOException) { Result.retry() }
        catch (_: UserError) { Result.success() }
        catch (_: Exception) { Result.failure() }
    }
}
