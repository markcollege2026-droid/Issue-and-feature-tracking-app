package dev.repositorytracker

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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
import kotlinx.serialization.Serializable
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
        Room.databaseBuilder(context, TrackerDatabase::class.java, "repo-ledger.db").addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_9, MIGRATION_6_9, MIGRATION_7_9, MIGRATION_8_9, MIGRATION_9_10).build()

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
    @Provides internal fun githubCredentials(vault: TokenVault): GithubCredentials = vault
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

internal interface GithubCredentials {
    fun save(user: Long, write: Boolean, credential: Credential)
    fun load(user: Long, write: Boolean): Credential?
    fun set(user: Long, write: Boolean, token: String) = save(user, write, Credential(token))
    fun get(user: Long, write: Boolean) = load(user, write)?.access
    fun clear(user: Long, write: Boolean)
    fun clearIfMatching(user: Long, write: Boolean, token: String)
    fun readPendingDevice(): String? = null
    fun savePendingDevice(value: String) = Unit
    fun clearPendingDevice() = Unit
}

/** Only authenticated ciphertext and its random IV reach disk; the AES key cannot be exported. */
@Singleton
internal class TokenVault @Inject constructor(@ApplicationContext context: Context) : GithubCredentials {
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
    @Synchronized override fun load(user: Long, write: Boolean): Credential? {
        val value = read(name(user, write)) ?: return null
        if (!value.startsWith("{")) return Credential(value) // Existing encrypted access-only slot.
        return try { Json.decodeFromString<Credential>(value) }
        catch (_: Exception) { clear(user, write); null }
    }
    @Synchronized override fun save(user: Long, write: Boolean, credential: Credential) =
        write(name(user, write), Json.encodeToString(Credential.serializer(), credential))

    @Synchronized internal fun read(name: String): String? {
        val data = files.getString(name, null) ?: return null
        return try {
            val bytes = Base64.decode(data, Base64.NO_WRAP)
            require(bytes.size >= 28) // 12-byte IV plus the GCM authentication tag.
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            cipher.updateAAD(name.toByteArray())
            cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
        } catch (_: javax.crypto.AEADBadTagException) {
            erase(name); null
        } catch (_: IllegalArgumentException) {
            erase(name); null
        } catch (_: android.security.keystore.KeyPermanentlyInvalidatedException) {
            // All encrypted slots use this key and can no longer be decrypted.
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(namespace) }
            check(files.edit().clear().commit())
            null
        } catch (_: java.security.GeneralSecurityException) {
            // Do not delete saved credentials on a temporary Keystore/provider failure.
            null
        } catch (_: java.io.IOException) { null }
        catch (_: java.security.ProviderException) { null }
    }
    @Synchronized internal fun write(name: String, token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.toByteArray())
        val encoded = Base64.encodeToString(cipher.iv + cipher.doFinal(token.toByteArray()), Base64.NO_WRAP)
        check(files.edit().putString(name, encoded).commit())
    }
    @Synchronized internal fun erase(name: String) { check(files.edit().remove(name).commit()) }
    @Synchronized override fun clear(user: Long, write: Boolean) = erase(name(user, write))
    override fun readPendingDevice() = read("pending-device-v1")
    override fun savePendingDevice(value: String) = write("pending-device-v1", value)
    override fun clearPendingDevice() = erase("pending-device-v1")
    @Synchronized override fun clearIfMatching(user: Long, write: Boolean, token: String) {
        if (get(user, write) == token) clear(user, write)
    }
}

/** Shared account verification and credential lifecycle for both sign-in methods. */
@Singleton
class GithubAuthorization @Inject internal constructor(private val api: GithubApi, private val vault: GithubCredentials,
    private val db: TrackerDatabase, private val settings: Settings, private val store: TrackerStore) {
    suspend fun initialAccount(write: Boolean): Long? {
        val active = settings.data.first().active
        if (write && (active == null || active == SAMPLE || !store.authorized(active) || store.method(active) == AuthMethod.PAT)) {
            throw UserError("Connect a GitHub account for reading before enabling issue creation.")
        }
        return active
    }

    suspend fun complete(write: Boolean, initialUser: Long?, client: String, token: String) =
        complete(write, initialUser, Credential(token, client = client))

    internal suspend fun complete(write: Boolean, initialUser: Long?, credential: Credential) {
        if (!credential.access.startsWith("ghu_")) throw UserError("GitHub did not return a GitHub App user token.")
        val user = retryRead { api.user(auth(credential.access)).checked() }
        store.accountTransition { saveAuthorization(write, initialUser, credential, user) }
    }

    internal suspend fun verifyPat(token: String, publish: Boolean): PatApproval {
        val trimmed = token.trim()
        if (!trimmed.startsWith("github_pat_") || !trimmed.matches(Regex("[A-Za-z0-9_]{30,512}"))) {
            throw UserError("Enter a fine-grained GitHub personal access token.")
        }
        val active = settings.data.first().active
        val user = retryRead { api.user(auth(trimmed)).checked() }
        // Non-mutating permission/access check. Empty is valid (e.g. approval pending / no selected repos).
        retryRead { api.repos(auth(trimmed)).checked() }
        return PatApproval(active, user, Credential(trimmed, AuthMethod.PAT, publish = publish))
    }

    internal suspend fun acceptPat(approval: PatApproval) = store.accountTransition {
        saveAuthorization(false, approval.initial, approval.credential, approval.user)
    }

    private suspend fun saveAuthorization(write: Boolean, initialUser: Long?, credential: Credential, user: GithubUser) {
        val prefs = settings.data.first()
        if (prefs.active != initialUser) {
            // A process may stop after the durable account commit but before erasing its pending session.
            if (prefs.active == user.id && withContext(Dispatchers.IO) { vault.get(user.id, write) } == credential.access) return
            throw UserError("The active account changed. Start authorization again.")
        }
        if (credential.method != AuthMethod.PAT && credential.client == prefs.githubClient(!write))
            throw UserError("Use separate GitHub Apps for read access and issue creation.")
        val previous = if (initialUser != null) withContext(Dispatchers.IO) { vault.load(initialUser, false) } else null
        if (write && (initialUser != user.id || previous == null || previous.method == AuthMethod.PAT)) {
            throw UserError("Authorize issue creation using the same connected GitHub App account.")
        }
        // Do not leave half a completed sign-in on lifecycle cancellation.
        withContext(kotlinx.coroutines.NonCancellable) {
            if (!write) {
                val dao = db.dao()
                dao.saveUser(User(user.id, user.login, user.avatar, dao.user(user.id).first()?.createdAt ?: now()))
            }
            withContext(Dispatchers.IO) {
                if (!write && (credential.method == AuthMethod.PAT || previous?.method == AuthMethod.PAT || initialUser != user.id)) {
                    vault.clear(user.id, true)
                }
                vault.save(user.id, write, credential)
            }
            if (credential.method == AuthMethod.PAT) settings.account(user.id)
            else settings.connected(user.id, credential.client, write)
            if (!write && initialUser != null && initialUser != SAMPLE && initialUser != user.id) {
                withContext(Dispatchers.IO) { vault.clear(initialUser, true); vault.clear(initialUser, false) }
            }
        }
    }
}

internal class PatApproval(val initial: Long?, val user: GithubUser, val credential: Credential)

@Serializable internal class PendingDevice(val write: Boolean, val owner: Long?, val client: String,
    val device: String, val code: String, val expires: Long, val interval: Long, val nextPoll: Long,
    val exchanged: Credential? = null) {
    fun next(interval: Long, exchanged: Credential? = null) = PendingDevice(write, owner, client,
        if (exchanged == null) device else "", if (exchanged == null) code else "", expires, interval, now() + interval * 1000, exchanged)
}

@Singleton
class DeviceLogin @Inject internal constructor(private val device: DeviceApi, private val authorization: GithubAuthorization,
    private val settings: Settings, private val vault: GithubCredentials) {
    internal suspend fun restored(): PendingDevice? = withContext(Dispatchers.IO) {
        val raw = vault.readPendingDevice() ?: return@withContext null
        val result = runCatching { Json.decodeFromString<PendingDevice>(raw) }.getOrNull()
        if (result == null || result.expires <= now()) { vault.clearPendingDevice(); null } else result
    }
    internal suspend fun cancel() = withContext(Dispatchers.IO) { vault.clearPendingDevice() }
    private suspend fun remember(attempt: PendingDevice) = withContext(Dispatchers.IO) {
        vault.savePendingDevice(Json.encodeToString(PendingDevice.serializer(), attempt))
    }
    suspend fun start(write: Boolean, enteredClient: String?, onCode: (DeviceCode) -> Unit) {
        val initialUser = authorization.initialAccount(write)
        val prefs = settings.data.first()
        val client = (enteredClient ?: prefs.githubClient(write)).trim()
        if (!isGithubAppClientId(client)) throw UserError("Enter the public Client ID of a GitHub App, not an App ID, token, or client secret.")
        if (client == prefs.githubClient(!write)) throw UserError("Use separate GitHub Apps for read access and issue creation.")
        val challenge = device.code(client).challengeResult()
        val prompt = challenge.prompt()
        val interval = challenge.interval.coerceIn(5, 3600)
        val pending = PendingDevice(write, initialUser, client, checkNotNull(challenge.device), prompt.code,
            now() + challenge.expires * 1000, interval, now() + interval * 1000)
        remember(pending)
        finish(pending, onCode)
    }

    internal suspend fun finish(attempt: PendingDevice, onCode: (DeviceCode) -> Unit) {
        var pending = attempt
        if (pending.exchanged == null) onCode(DeviceCode(pending.code, GITHUB_DEVICE_PAGE))
        try {
            while (now() < pending.expires) {
                val credential = pending.exchanged
                if (credential != null) {
                    try {
                        authorization.complete(pending.write, pending.owner, credential)
                        cancel()
                        return
                    } catch (_: java.io.IOException) { delay(5_000); continue }
                    catch (e: GitFailure) { if (e.status !in 500..599 && e.status != 429) throw e; delay(5_000); continue }
                }
                delay((minOf(pending.nextPoll, pending.expires) - now()).coerceAtLeast(0))
                if (now() >= pending.expires) break
                // A browser round-trip and normal Activity recreation don't own this polling job.
                pending = withContext(kotlinx.coroutines.NonCancellable) {
                    val result = try { device.token(pending.client, pending.device).tokenResult() }
                        catch (_: java.io.IOException) { null }
                        catch (e: GitFailure) { if (e.status in 500..599 || e.status == 429) null else throw e }
                    val next = when {
                        result == null || result.error == "authorization_pending" -> pending.next(pending.interval)
                        result.error == "slow_down" -> pending.next(devicePollInterval(pending.interval, result.interval))
                        result.token != null && result.error == null -> pending.next(pending.interval, issued(result, AuthMethod.DEVICE, pending.client))
                        else -> throw deviceError(result.error.orEmpty())
                    }
                    remember(next)
                    next
                }
            }
            throw deviceError("expired_token")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { cancel(); throw e }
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
