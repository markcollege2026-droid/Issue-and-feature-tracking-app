package dev.repositorytracker

import android.app.Application
import android.content.Context
import android.os.Parcel
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class WorkspacePersistenceTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val name = "workspace-test.db"
    private lateinit var db: TrackerDatabase
    private lateinit var server: MockWebServer
    private lateinit var settings: Settings
    private lateinit var store: TrackerStore
    private lateinit var login: DeviceLogin
    @Volatile private var offline = false
    private val repo = Repo(10, 42, "team", "test", "Private test repository", "private", "Kotlin", "", 1, 0)
    private val other = repo.copy(userId = 11)
    private val credentials = object : GithubCredentials {
        private val tokens = mutableMapOf((repo.userId to false) to "read-fixture", (repo.userId to true) to "write-fixture")
        override fun set(user: Long, write: Boolean, token: String) { tokens[user to write] = token }
        override fun get(user: Long, write: Boolean) = tokens[user to write]
        override fun clear(user: Long, write: Boolean) { tokens.remove(user to write) }
        override fun clearIfMatching(user: Long, write: Boolean, token: String) {
            if (get(user, write) == token) clear(user, write)
        }
    }
    private fun open() {
        db = Room.databaseBuilder(context, TrackerDatabase::class.java, name).addMigrations(MIGRATION_1_2).build()
        val client = Retrofit.Builder().baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor { chain ->
                if (offline) throw java.io.IOException("Offline fixture")
                chain.proceed(chain.request())
            }.build())
            .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
            .build()
        val api = client.create(GithubApi::class.java)
        store = TrackerStore(db, api, credentials, settings)
        login = DeviceLogin(client.create(DeviceApi::class.java), api, credentials, db, settings)
    }
    @Before fun setup() {
        context.deleteDatabase(name)
        server = MockWebServer().apply { start() }
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        settings = Settings(context)
        runBlocking { settings.automatic(false) }
        open()
    }
    @After fun teardown() {
        db.close()
        context.deleteDatabase(name)
        server.shutdown()
    }
    private fun json(value: String, status: Int = 200) = MockResponse().setResponseCode(status).setBody(value)
        .setHeader("Content-Type", "application/json")
    private fun issue(body: String = "") = """{"id":123,"number":9,"title":"Crash","state":"open","html_url":"https://github.com/team/test/issues/9","body":"$body"}"""

    @Test fun bugCrudPersistsAllSeveritiesAndArchiveState() = runBlocking {
        assertTrue(db.dao().bugs(repo.userId).first().isEmpty())
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = " Crash ", description = "Details", steps = "Launch", notes = "Impact")
        assertEquals("Medium", bug.severity)
        for (severity in BugSeverity.entries) {
            store.saveBug(bug.copy(severity = severity.label, status = "Closed"))
            db.close(); open()
            val saved = db.dao().bug(bug.id)!!
            assertEquals(severity.label, saved.severity)
            assertEquals("Closed", saved.status)
            assertEquals("Crash", saved.title)
            assertEquals("Details", saved.description)
            assertEquals("Launch", saved.steps)
            assertEquals("Impact", saved.notes)
        }
        store.archiveBug(bug, true)
        assertTrue(db.dao().bug(bug.id)!!.archived)
        store.archiveBug(bug, false)
        assertFalse(db.dao().bug(bug.id)!!.archived)
        assertTrue(db.dao().bugs(other.userId).first().isEmpty())
    }

    @Test fun versionOneToTwoNormalizesOnlyInvalidSeverity() = runBlocking {
        // The schemas are intentionally identical; recreate the v1 data and SQLite version header.
        val invalid = Bug(userId = repo.userId, repoId = repo.id, title = "Old", description = "Keep", severity = "", notes = "Notes", status = "Closed")
        val high = invalid.copy(id = uuid(), severity = "High", archived = true)
        val category = store.createCategory(repo.key, "Timers")
        val feature = Feature(userId = repo.userId, repoId = repo.id, categoryId = category.id, title = "Keep me")
        db.dao().saveFeatures(listOf(feature))
        db.dao().saveBug(invalid); db.dao().saveBug(high)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { db.openHelper.writableDatabase.version = 1 }
        db.close(); open()
        assertEquals(invalid.copy(severity = "Medium"), db.dao().bug(invalid.id))
        assertEquals(high, db.dao().bug(high.id))
        assertEquals(feature, db.dao().feature(feature.id))
    }

    @Test fun categoryReorderMergeAndRemovalGuardPreserveUnrelatedData() = runBlocking {
        val a = store.createCategory(repo.key, "Timers")
        val b = store.createCategory(repo.key, "UI")
        val feature = Feature(userId = repo.userId, repoId = repo.id, categoryId = a.id, title = "Pause")
        val removal = feature.copy(id = uuid(), type = REMOVE, title = "Legacy timer", status = "Proposed")
        store.save(feature, a.name)
        store.save(feature.copy(notes = "Keep these notes"), a.name)
        store.reorderCategories(listOf(a, b), b.id, -1)
        assertEquals(listOf(b.id, a.id), db.dao().categories(repo.userId).first().map { it.id })
        store.merge(a, b)
        store.save(removal, "")
        store.save(removal.copy(reason = "Replaced", status = "Approved"), "")
        db.close(); open()
        assertEquals(b.id, db.dao().feature(feature.id)!!.categoryId)
        assertEquals("Keep these notes", db.dao().feature(feature.id)!!.notes)
        assertEquals("Replaced", db.dao().feature(removal.id)!!.reason)
        assertEquals("Approved", db.dao().feature(removal.id)!!.status)
        val staleArchived = removal.copy(archived = true)
        try { store.delete(listOf(staleArchived)); fail("An active removal must not be deleted") } catch (_: UserError) { }
        store.bulk(listOf(removal), archived = true)
        store.delete(listOf(removal))
        assertNull(db.dao().feature(removal.id))
        assertNotNull(db.dao().feature(feature.id))
    }

    @Test fun failedRefreshKeepsSnapshotAndRepeatedSyncDoesNotDuplicate() = runBlocking {
        db.dao().saveRepos(listOf(repo))
        val initial = json("[${issue()}]")
        server.enqueue(initial); store.syncIssues(repo)
        val original = db.dao().issues(repo.userId, repo.id).first().single()
        store.mark(original)
        store.saveBug(db.dao().bugs(repo.userId).first().single().copy(severity = "Critical", notes = "Local note"))
        server.enqueue(json("{}", 403))
        try { store.syncIssues(repo); fail("Expected a failed refresh") } catch (e: GitFailure) { assertEquals(403, e.status) }
        assertEquals(listOf(original), db.dao().issues(repo.userId, repo.id).first())
        server.enqueue(json("[${issue()}]")); store.syncIssues(repo); store.mark(original)
        assertEquals("Local note", db.dao().bugs(repo.userId).first().single().notes)
        assertEquals("Critical", db.dao().bugs(repo.userId).first().single().severity)
        assertEquals("Bearer read-fixture", server.takeRequest().getHeader("Authorization"))
    }

    @Test fun disconnectedRequestDoesNotReplaceCachedIssues() = runBlocking {
        db.dao().saveRepos(listOf(repo))
        server.enqueue(json("[${issue()}]")); store.syncIssues(repo)
        offline = true
        try { store.syncIssues(repo); fail("Expected transport failure") } catch (_: java.io.IOException) { }
        assertEquals(9, db.dao().issues(repo.userId, repo.id).first().single().number)
        offline = false
        server.enqueue(json("[]")); store.syncIssues(repo)
        assertTrue(db.dao().issues(repo.userId, repo.id).first().isEmpty())
    }

    @Test fun ambiguousPublishPersistsGuardAndReconcilesToExistingIssue() = runBlocking {
        settings.account(repo.userId)
        db.dao().saveRepos(listOf(repo))
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "Crash", notes = "Local impact")
        store.saveBug(bug)
        server.enqueue(json("{}", 502))
        try { store.publish(repo, bug); fail("Expected an unconfirmed publish") } catch (e: UserError) { assertEquals(publishUnconfirmedMessage, e.message) }
        assertEquals("POST", server.takeRequest().method)
        db.close(); open()
        try { store.publish(repo, bug); fail("Expected duplicate guard") } catch (_: UserError) { }
        assertEquals(1, server.requestCount)
        server.enqueue(json("[${issue(publishMarker(bug.id))}]")); store.syncIssues(repo)
        val saved = db.dao().bug(bug.id)!!
        assertEquals(123L, saved.issueId!!)
        assertEquals(9, saved.issueNumber)
        assertEquals("Local impact", saved.notes)
        assertEquals("Synced", saved.syncStatus)
        assertEquals("GET", server.takeRequest().method)
    }

    @Test fun deviceAuthorizationBindsTokenToVerifiedAccountAndLoadsPrivateRepo() = runBlocking {
        server.enqueue(json("""{"device_code":"one-time","user_code":"ABCD-1234","verification_uri":"https://github.com/login/device","expires_in":900}"""))
        server.enqueue(json("""{"access_token":"ghu_test-fixture"}"""))
        server.enqueue(json("""{"id":10,"login":"octocat"}"""))
        login.start(false, "Iv23testfixture") { assertEquals("ABCD-1234", it.code) }
        assertEquals("octocat", db.dao().user(repo.userId).first()!!.username)
        assertEquals("Iv23testfixture", settings.data.first().readClient)
        assertEquals(repo.userId, settings.data.first().active)
        server.enqueue(json("""[{"id":42,"owner":{"id":10,"login":"team"},"name":"test","private":true,"html_url":"https://github.com/team/test"}]"""))
        store.syncRepos(repo.userId)
        assertEquals("private", db.dao().repos(repo.userId).first().single().visibility)
        assertEquals("/login/device/code", server.takeRequest().path)
        assertEquals("/login/oauth/access_token", server.takeRequest().path)
        assertEquals("Bearer ghu_test-fixture", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer ghu_test-fixture", server.takeRequest().getHeader("Authorization"))
        server.enqueue(json("{}", 401))
        try { store.syncRepos(repo.userId); fail("Expected revoked authorization") } catch (e: GitFailure) { assertEquals(401, e.status) }
        assertFalse(store.authorized(repo.userId))
        assertEquals(42L, db.dao().repos(repo.userId).first().single().id)
    }

    @Test fun successfulPublishLinksIssueAndBlocksSecondPost() = runBlocking {
        settings.account(repo.userId)
        db.dao().saveRepos(listOf(repo))
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "Crash", description = "Details", steps = "Launch", severity = "High")
        store.saveBug(bug)
        server.enqueue(json(issue(), 201))
        store.publish(repo, bug)
        val request = server.takeRequest()
        val body = request.body.readUtf8()
        assertEquals("Bearer write-fixture", request.getHeader("Authorization"))
        assertTrue(body.contains("Launch")); assertTrue(body.contains("Severity: High")); assertTrue(body.contains(publishMarker(bug.id)))
        assertEquals(9, db.dao().bug(bug.id)?.issueNumber)
        try { store.publish(repo, bug); fail("A linked bug cannot be published again") } catch (_: UserError) { }
        assertEquals(1, server.requestCount)
    }

    @Test fun editorDraftSurvivesAndroidParcelRoundTrip() {
        val draft = Bug(userId = repo.userId, repoId = repo.id, severity = "Low", title = "Unsaved draft", notes = "Keep draft")
        val parcel = Parcel.obtain()
        try {
            parcel.writeSerializable(draft)
            parcel.setDataPosition(0)
            @Suppress("DEPRECATION")
            assertEquals(draft, parcel.readSerializable())
        } finally { parcel.recycle() }
    }
}
