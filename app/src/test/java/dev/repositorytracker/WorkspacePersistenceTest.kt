package dev.repositorytracker

import android.app.Application
import android.content.Context
import android.os.Parcel
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.TimeUnit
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
    private lateinit var authorization: GithubAuthorization
    @Volatile private var offline = false
    @Volatile private var failAfterPost = false
    private val repo = Repo(10, 42, "team", "test", "Private test repository", "private", "Kotlin", "", 1, 0)
    private val other = repo.copy(userId = 11)
    private val credentials = object : GithubCredentials {
        private val tokens = mutableMapOf((repo.userId to false) to Credential("read-fixture"), (repo.userId to true) to Credential("write-fixture"))
        private var pending: String? = null
        override fun readPendingDevice() = pending
        override fun savePendingDevice(value: String) { pending = value }
        override fun clearPendingDevice() { pending = null }
        override fun save(user: Long, write: Boolean, credential: Credential) { tokens[user to write] = credential }
        override fun load(user: Long, write: Boolean) = tokens[user to write]
        override fun clear(user: Long, write: Boolean) { tokens.remove(user to write) }
        override fun clearIfMatching(user: Long, write: Boolean, token: String) {
            if (get(user, write) == token) clear(user, write)
        }
    }
    private fun open() {
        db = Room.databaseBuilder(context, TrackerDatabase::class.java, name).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8).build()
        val client = Retrofit.Builder().baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor { chain ->
                if (offline) throw java.io.IOException("Offline fixture")
                // Preserve production pagination origin validation, but send fixture traffic to the local test server.
                val request = chain.request()
                val local = server.url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()
                val response = chain.proceed(request.newBuilder().url(local).build())
                if (failAfterPost && request.method == "POST") {
                    response.close()
                    throw java.net.SocketTimeoutException("Test fixture lost response after server received POST")
                }
                response
            }.build())
            .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
            .build()
        val api = client.create(GithubApi::class.java)
        store = TrackerStore(db, api, credentials, settings, CredentialRefresh(client.create(DeviceApi::class.java)))
        authorization = GithubAuthorization(api, credentials, db, settings, store)
        login = DeviceLogin(client.create(DeviceApi::class.java), authorization, settings, credentials)
    }
    @Before fun setup() {
        context.deleteDatabase(name)
        server = MockWebServer().apply { start() }
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        settings = Settings(context)
        runBlocking { settings.automatic(false); settings.account(null) }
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

    @Test fun revokedIssueOnlyRepositoryRemainsBrowsableAndLocallyEditable() = runBlocking {
        val empty = repo.copy(id = repo.id + 1, name = "No cached data")
        db.dao().saveRepos(listOf(repo, empty, other))
        db.dao().hideRepos(other.userId)
        server.enqueue(json("[${issue("Cached details")}]")); store.syncIssues(repo)
        val original = db.dao().issues(repo.userId, repo.id).first().single()
        val before = db.dao().repo(repo.userId, repo.id)!!
        assertTrue(db.dao().features(repo.userId).first().isEmpty())
        assertTrue(db.dao().bugs(repo.userId).first().isEmpty())
        assertTrue(db.dao().categories(repo.userId).first().isEmpty())

        // A successful repository listing that omits a formerly accessible repository revokes access.
        server.enqueue(json("[]")); store.syncRepos(repo.userId)
        db.close(); open()
        val retained = db.dao().browsableRepos(repo.userId).first().single()
        assertEquals(before.copy(available = false), retained)
        assertNotNull(db.dao().repo(empty.userId, empty.id))
        // The same GitHub repository ID's cache must not make it visible in a different account.
        assertEquals(repo.id, other.id)
        assertTrue(db.dao().browsableRepos(other.userId).first().isEmpty())
        assertEquals(listOf(original), db.dao().issues(retained.userId, retained.id).first())

        val requestsBeforeEdit = server.requestCount
        store.mark(original)
        val bug = db.dao().bugs(repo.userId).first().single()
        store.saveBug(bug.copy(notes = "Edited locally after revocation"))
        assertEquals("Edited locally after revocation", db.dao().bug(bug.id)?.notes)
        assertEquals(requestsBeforeEdit, server.requestCount)
        assertEquals(listOf(original), db.dao().issues(repo.userId, repo.id).first())
    }

    @Test fun unavailableRepositoriesWithOnlyPlanningDataRemainBrowsable() = runBlocking {
        val categoryOnly = repo.copy(id = repo.id + 1)
        val bugOnly = repo.copy(id = repo.id + 2)
        val featureOnly = repo.copy(id = repo.id + 3)
        val removalOnly = repo.copy(id = repo.id + 4)
        val repos = listOf(categoryOnly, bugOnly, featureOnly, removalOnly)
        db.dao().saveRepos(repos)
        store.createCategory(categoryOnly.key, "Keep category")
        store.saveBug(Bug(userId = repo.userId, repoId = bugOnly.id, title = "Keep bug", archived = true))
        store.save(Feature(userId = repo.userId, repoId = featureOnly.id, title = "Keep feature", categoryId = ""), "Features")
        store.save(Feature(userId = repo.userId, repoId = removalOnly.id, title = "Keep removal", categoryId = "", type = REMOVE), "")
        db.dao().hideRepos(repo.userId)
        assertEquals(repos.map { it.id }.toSet(), db.dao().browsableRepos(repo.userId).first().map { it.id }.toSet())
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
        server.enqueue(json("{}", 401)); server.enqueue(json("{}", 401))
        try { store.syncRepos(repo.userId); fail("Expected revoked authorization") } catch (e: GitFailure) { assertEquals(401, e.status) }
        assertFalse(store.authorized(repo.userId))
        assertEquals(42L, db.dao().repos(repo.userId).first().single().id)
    }

    @Test fun restartedDeviceFlowCompletesAnAlreadyExchangedTokenWithoutRepolling() = runBlocking {
        val partial = PendingDevice(false, null, "Iv23readfixture", "", "", now() + 100_000, 5, now(),
            Credential("ghu_exchanged", AuthMethod.DEVICE, "Iv23readfixture", "ghr_exchanged"))
        credentials.savePendingDevice(Json.encodeToString(PendingDevice.serializer(), partial))
        db.close(); open()
        server.enqueue(json("""{"id":10,"login":"team"}"""))
        login.finish(checkNotNull(login.restored())) { fail("An exchanged token must not prompt for another code") }
        assertEquals("/user", server.takeRequest().path)
        assertEquals(1, server.requestCount)
        assertEquals(repo.userId, settings.data.first().active)
        assertEquals("ghr_exchanged", credentials.load(repo.userId, false)?.refresh)
        assertNull(login.restored())
    }

    @Test fun replacementPairSurvivesFailedVerificationAndRestart() = runBlocking {
        credentials.save(repo.userId, false, Credential("ghu_expired", AuthMethod.DEVICE, "Iv23readfixture", "ghr_old", now() - 1))
        server.enqueue(json("""{"access_token":"ghu_rotated","refresh_token":"ghr_rotated","expires_in":28800}"""))
        repeat(3) { server.enqueue(json("{}", 503)) }
        try { store.syncRepos(repo.userId); fail("Expected identity verification failure") } catch (e: GitFailure) { assertEquals(503, e.status) }
        assertEquals("ghr_rotated", credentials.load(repo.userId, false)?.refresh)
        assertFalse(credentials.load(repo.userId, false)!!.verified)
        db.close(); open()
        server.enqueue(json("""{"id":10,"login":"team"}""")); server.enqueue(json("[]"))
        store.syncRepos(repo.userId)
        assertTrue(credentials.load(repo.userId, false)!!.verified)
        assertEquals(6, server.requestCount)
    }

    @Test fun simultaneousSyncRotatesDevicePairOnceAndVerifiesBeforeUse() = runBlocking {
        credentials.save(repo.userId, false, Credential("ghu_expired", AuthMethod.DEVICE, "Iv23readfixture", "ghr_old", now() - 1))
        server.enqueue(json("""{"access_token":"ghu_rotated","refresh_token":"ghr_rotated","expires_in":28800,"refresh_token_expires_in":100000}"""))
        server.enqueue(json("""{"id":10,"login":"team"}"""))
        repeat(2) { server.enqueue(json("[]")) }
        val jobs = List(2) { async { store.syncRepos(repo.userId) } }
        jobs.forEach { it.await() }
        val rotation = server.takeRequest()
        assertEquals("/login/oauth/access_token", rotation.path)
        val fields = rotation.body.readUtf8()
        assertTrue(fields.contains("refresh_token=ghr_old"))
        assertFalse(fields.contains("client_secret"))
        repeat(3) { assertEquals("Bearer ghu_rotated", server.takeRequest().getHeader("Authorization")) }
        assertEquals("ghr_rotated", credentials.load(repo.userId, false)?.refresh)
        assertTrue(credentials.load(repo.userId, false)!!.verified)
    }

    @Test fun failedRotationKeepsSnapshotAndCredentialAndCanRecoverAfter401() = runBlocking {
        val old = Credential("ghu_old", AuthMethod.DEVICE, "Iv23readfixture", "ghr_old", now() + 200_000)
        credentials.save(repo.userId, false, old)
        db.dao().saveRepos(listOf(repo))
        server.enqueue(json("{}", 401)); server.enqueue(json("{}", 503))
        try { store.syncRepos(repo.userId); fail("Expected refresh failure") } catch (e: GitFailure) { assertEquals(503, e.status) }
        assertEquals("ghr_old", credentials.load(repo.userId, false)?.refresh)
        assertEquals(repo, db.dao().repo(repo.userId, repo.id))
        server.enqueue(json("{}", 401))
        server.enqueue(json("""{"access_token":"ghu_next","refresh_token":"ghr_next"}"""))
        server.enqueue(json("""{"id":10,"login":"team"}""")); server.enqueue(json("[]"))
        store.syncRepos(repo.userId)
        assertEquals("ghr_next", credentials.load(repo.userId, false)?.refresh)
        assertFalse(db.dao().repo(repo.userId, repo.id)!!.available)
    }

    @Test fun isolated401DoesNotRemoveCredentialWhenIdentityStillValid() = runBlocking {
        server.enqueue(json("{}", 401)); server.enqueue(json("""{"id":10,"login":"team"}"""))
        try { store.syncRepos(repo.userId); fail("Expected a request failure") } catch (e: GitFailure) { assertEquals(401, e.status) }
        assertEquals("read-fixture", credentials.get(repo.userId, false))
    }

    @Test fun pendingPatCannotOverwriteAnAccountThatChangedDuringConfirmation() = runBlocking {
        settings.account(repo.userId)
        val token = "github_pat_" + "x".repeat(40)
        server.enqueue(json("""{"id":10,"login":"team"}""")); server.enqueue(json("[]"))
        val pending = authorization.verifyPat(token, false)
        settings.account(other.userId)
        try { authorization.acceptPat(pending); fail("Applied a stale approval") } catch (_: UserError) { }
        assertEquals(other.userId, settings.data.first().active)
        assertEquals("read-fixture", credentials.get(repo.userId, false))
        assertNull(credentials.get(other.userId, false))
    }

    @Test fun mismatchedRotatedIdentityNeverReadsOrOverwritesWorkspace() = runBlocking {
        credentials.save(repo.userId, false, Credential("ghu_expired", AuthMethod.DEVICE, "Iv23readfixture", "ghr_old", now() - 1))
        db.dao().saveRepos(listOf(repo))
        server.enqueue(json("""{"access_token":"ghu_other","refresh_token":"ghr_other"}"""))
        server.enqueue(json("""{"id":11,"login":"other"}"""))
        try { store.syncRepos(repo.userId); fail("Accepted mismatched rotated identity") } catch (_: UserError) { }
        assertEquals(2, server.requestCount)
        assertNull(credentials.get(repo.userId, false))
        assertEquals("write-fixture", credentials.get(repo.userId, true))
        assertEquals(repo, db.dao().repo(repo.userId, repo.id))
    }

    @Test fun patValidationConfirmationReplacementPermissionAndRemoval() = runBlocking {
        fun pat(fill: Char) = "github_pat_" + fill.toString().repeat(40)
        settings.account(repo.userId); db.dao().saveRepos(listOf(repo))
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "PAT issue")
        store.saveBug(bug)
        server.enqueue(json("{}", 401))
        try { authorization.verifyPat(pat('x'), false); fail("Invalid PAT accepted") } catch (e: GitFailure) { assertEquals(401, e.status) }
        assertEquals("read-fixture", credentials.get(repo.userId, false))
        server.enqueue(json("""{"id":10,"login":"team"}""")); server.enqueue(json("[]"))
        val read = authorization.verifyPat(pat('r'), false)
        assertEquals("team", read.user.login)
        assertEquals("read-fixture", credentials.get(repo.userId, false))
        authorization.acceptPat(read)
        assertNull(credentials.get(repo.userId, true))
        try { store.publish(repo, bug); fail("Read-only setting allowed publication") } catch (_: UserError) { }
        assertEquals(3, server.requestCount)
        server.enqueue(json("""{"id":10,"login":"team"}""")); server.enqueue(json("[]"))
        authorization.acceptPat(authorization.verifyPat(pat('w'), true))
        server.enqueue(json("{}", 403)) // GitHub, not the token's prefix or the UI, enforces Issues write access.
        try { store.publish(repo, bug); fail("Permission rejection ignored") } catch (e: GitFailure) { assertEquals(403, e.status) }
        assertEquals("Local only", db.dao().bug(bug.id)?.syncStatus)
        server.enqueue(json(issue(), 201)); store.publish(repo, bug)
        repeat(5) { server.takeRequest() }
        repeat(2) { assertEquals("Bearer ${pat('w')}", server.takeRequest().getHeader("Authorization")) }
        store.disconnect(repo.userId, false)
        assertNull(credentials.get(repo.userId, false))
        assertNotNull(db.dao().bug(bug.id))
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

    @Test fun sameRepositoryIdIsIsolatedAcrossAccountsIncludingRelationships() = runBlocking {
        db.dao().saveRepos(listOf(repo, other.copy(owner = "other-team")))
        val a = store.createCategory(repo.key, "Timers")
        val b = store.createCategory(other.key, "Timers")
        val first = Feature(userId = repo.userId, repoId = repo.id, categoryId = a.id, title = "First")
        val second = first.copy(id = uuid(), userId = other.userId, categoryId = b.id, title = "Second")
        store.save(first, a.name); store.save(second, b.name)
        for (r in listOf(repo, other)) {
            store.save(Feature(userId = r.userId, repoId = r.id, type = REMOVE, categoryId = "", title = "Remove ${r.userId}"), "")
            store.saveBug(Bug(userId = r.userId, repoId = r.id, title = "Bug ${r.userId}", notes = "Note ${r.userId}"))
            store.mark(GithubIssue(44, 1, "Same issue", url = "https://github.com/team/test/issues/1", state = "open").local(r.key))
        }
        try { store.bulk(listOf(first), category = b); fail("Cross-account category accepted") } catch (_: UserError) { }
        try { store.saveBug(Bug(userId = repo.userId, repoId = repo.id, title = "Invalid", linkedItemId = second.id)); fail("Cross-account link accepted") }
        catch (_: UserError) { }
        db.close(); open()
        assertEquals("team", db.dao().repo(repo.userId, repo.id)!!.owner)
        assertEquals("other-team", db.dao().repo(other.userId, repo.id)!!.owner)
        assertEquals(setOf("First", "Remove 10"), db.dao().features(repo.userId).first().map { it.title }.toSet())
        assertEquals(setOf("Second", "Remove 11"), db.dao().features(other.userId).first().map { it.title }.toSet())
        assertEquals(setOf("Bug 10", "Same issue"), db.dao().bugs(repo.userId).first().map { it.title }.toSet())
        assertEquals(setOf("Bug 11", "Same issue"), db.dao().bugs(other.userId).first().map { it.title }.toSet())
        assertEquals(a.id, db.dao().feature(first.id)!!.categoryId)
        assertEquals(b.id, db.dao().feature(second.id)!!.categoryId)
    }

    @Test fun mismatchedWriteIsRejectedAndSwitchAndLogoutClearOnlyCredentials() = runBlocking {
        settings.account(repo.userId)
        db.dao().saveRepos(listOf(repo))
        server.enqueue(json("""{"id":11,"login":"other"}"""))
        try { authorization.complete(true, repo.userId, "Iv23writefixture", "ghu_mismatch"); fail("Accepted mismatched account") } catch (_: UserError) { }
        assertEquals("write-fixture", credentials.get(repo.userId, true))
        assertNull(credentials.get(other.userId, true))
        server.enqueue(json("""{"id":10,"login":"first"}"""))
        authorization.complete(true, repo.userId, "Iv23writefixture", "ghu_write")
        assertEquals("ghu_write", credentials.get(repo.userId, true))
        assertEquals("read-fixture", credentials.get(repo.userId, false))
        server.enqueue(json("""{"id":11,"login":"other"}"""))
        authorization.complete(false, repo.userId, "Iv23readfixture", "ghu_other")
        assertEquals(other.userId, settings.data.first().active)
        assertNull(credentials.get(repo.userId, false)); assertNull(credentials.get(repo.userId, true))
        assertNotNull(db.dao().repo(repo.userId, repo.id))
        store.disconnect(other.userId, false)
        assertNull(settings.data.first().active); assertNull(credentials.get(other.userId, false))
        assertNotNull(db.dao().user(other.userId).first())
    }

    @Test fun laterPageFailureDoesNotCommitPartialSnapshotOrTimestamp() = runBlocking {
        db.dao().saveRepos(listOf(repo))
        server.enqueue(json("[${issue()}]")); store.syncIssues(repo)
        val before = db.dao().repo(repo.userId, repo.id)!!.lastSyncedAt
        val link = "<https://api.github.com/repos/team/test/issues?page=2>; rel=\"next\""
        server.enqueue(json("[]").setHeader("Link", link))
        server.enqueue(json("{}", 404))
        try { store.syncIssues(repo); fail("Expected a failed second page") } catch (e: GitFailure) { assertEquals(404, e.status) }
        assertEquals(9, db.dao().issues(repo.userId, repo.id).first().single().number)
        assertEquals(before, db.dao().repo(repo.userId, repo.id)!!.lastSyncedAt)
        server.enqueue(json("[]").setHeader("Link", link)); server.enqueue(json("[${issue()}]"))
        store.syncIssues(repo)
        assertEquals(9, db.dao().issues(repo.userId, repo.id).first().single().number)
        server.enqueue(json("[]")); store.syncRepos(repo.userId)
        assertFalse(db.dao().repo(repo.userId, repo.id)!!.available)
    }

    @Test fun simultaneousPublicationSendsOnlyOnePost() = runBlocking {
        settings.account(repo.userId); db.dao().saveRepos(listOf(repo))
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "Duplicate tap")
        store.saveBug(bug)
        server.enqueue(json(issue(), 201))
        val attempts = List(2) { async { try { store.publish(repo, bug); true } catch (_: UserError) { false } } }
        assertEquals(1, attempts.count { it.await() })
        assertEquals(1, server.requestCount)
    }

    @Test fun cancellationAfterPostPersistsGuardAcrossRestartAndReauthorization() = runBlocking {
        settings.account(repo.userId); db.dao().saveRepos(listOf(repo))
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "Interrupted")
        store.saveBug(bug)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = async { store.publish(repo, bug) }
        val request = withContext(Dispatchers.IO) { server.takeRequest(10, TimeUnit.SECONDS) }
        job.cancelAndJoin()
        assertEquals("POST", request?.method)
        db.close(); open()
        server.enqueue(json("""{"id":10,"login":"same"}"""))
        authorization.complete(true, repo.userId, "Iv23writefixture", "ghu_reauthorized")
        try { store.publish(repo, bug); fail("An interrupted post must not retry") } catch (e: UserError) { assertEquals(publishUnconfirmedMessage, e.message) }
        assertEquals(2, server.requestCount)
        assertEquals(PUBLISH_UNCONFIRMED, db.dao().bug(bug.id)!!.syncStatus)
    }

    @Test fun lostSuccessResponseReconcilesWithoutRepeatingPost() = runBlocking {
        settings.account(repo.userId); db.dao().saveRepos(listOf(repo))
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "Response lost")
        store.saveBug(bug)
        server.enqueue(json(issue(), 201)); failAfterPost = true
        try { store.publish(repo, bug); fail("Expected an unconfirmed result") } catch (e: UserError) { assertEquals(publishUnconfirmedMessage, e.message) }
        assertEquals(1, server.requestCount)
        failAfterPost = false
        server.enqueue(json("[${issue(publishMarker(bug.id))}]")); store.syncIssues(repo)
        assertEquals("Synced", db.dao().bug(bug.id)!!.syncStatus)
        assertEquals(2, server.requestCount)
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

    private suspend fun eventHead(type: String, id: String): WireEvent {
        val dao = db.syncEventDao()
        val identity = dao.sources(repo.userId, repo.id, type, id).single()
        val head = dao.heads(repo.userId, repo.id, type, identity.logicalId).single()
        return StoredWireEventCodec.load(dao.event(head.eventId)!!, dao.parents(head.eventId))
    }

    @Test fun categoryRecorderPreservesIdentityAndParentsAcrossReopen() = runBlocking {
        val cat = SyncEventRecorder(db).local(setOf(repo.userId)) { store.createCategory(repo.key, "Timers") }
        val first = eventHead(SYNC_CATEGORY, cat.id)
        assertEquals("create", first.operation); assertTrue(first.parents.isEmpty())
        SyncEventRecorder(db).local(setOf(repo.userId)) { store.rename(cat, "Timing") }
        val edited = eventHead(SYNC_CATEGORY, cat.id)
        assertEquals("edit", edited.operation); assertEquals(first.source, edited.source)
        assertEquals(first.logicalId, edited.logicalId); assertEquals(listOf(first.eventId), edited.parents)
        db.close(); open()
        assertEquals(edited, eventHead(SYNC_CATEGORY, cat.id))
        assertEquals("Timing", db.syncDao().categoryById(cat.id)!!.name)
    }

    @Test fun preexistingCategoryBecomesImmutableCheckpointBeforeRename() = runBlocking {
        val cat = Category(id = "old-cat", userId = repo.userId, repoId = repo.id, name = "Old", nameKey = "Add:old")
        db.dao().saveCategory(cat)
        SyncEventRecorder(db).local(setOf(repo.userId)) { store.rename(cat, "New") }
        val head = eventHead(SYNC_CATEGORY, cat.id)
        val checkpoint = StoredWireEventCodec.load(db.syncEventDao().event(head.parents.single())!!, db.syncEventDao().parents(head.parents.single()))
        assertEquals("checkpoint", checkpoint.operation); assertTrue(checkpoint.ancestryUnknown)
        assertTrue(db.syncEventDao().event(checkpoint.eventId)!!.legacyOrigin)
        val device = db.syncDao().device()!!.deviceId
        assertEquals(checkpoint.eventId, db.syncEventDao().checkpoint(repo.userId, repo.id, SYNC_CATEGORY, cat.id, "live", device)!!.eventId)
        SyncEventRecorder(db).local(setOf(repo.userId)) { store.rename(cat, "Newer") }
        assertEquals(head.eventId, eventHead(SYNC_CATEGORY, cat.id).parents.single())
        assertEquals(checkpoint.eventId, db.syncEventDao().checkpoint(repo.userId, repo.id, SYNC_CATEGORY, cat.id, "live", device)!!.eventId)
    }

    @Test fun featureDeletionAndDependentUnlinkAreOneAtomicRecordedOperation() = runBlocking {
        val cat = SyncEventRecorder(db).local(setOf(repo.userId)) { store.createCategory(repo.key, "Timers") }
        val f = Feature(userId = repo.userId, repoId = repo.id, categoryId = cat.id, title = "Target")
        SyncEventRecorder(db).local(setOf(repo.userId)) { store.save(f, cat.name) }
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "Dependent", linkedItemId = f.id)
        SyncEventRecorder(db).local(setOf(repo.userId)) { store.saveBug(bug) }
        val oldF = db.dao().feature(f.id)!!; val oldBug = db.dao().bug(bug.id)!!
        val fHead = eventHead(SYNC_FEATURE, f.id); val bugHead = eventHead(SYNC_BUG, bug.id)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_record_head BEFORE INSERT ON sync_event_heads BEGIN SELECT RAISE(ABORT, 'injected'); END")
        assertTrue(runCatching { SyncEventRecorder(db).local(setOf(repo.userId)) { store.delete(listOf(oldF)) } }.isFailure)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_record_head")
        assertEquals(oldF, db.dao().feature(f.id)); assertEquals(oldBug, db.dao().bug(bug.id))
        assertEquals(fHead, eventHead(SYNC_FEATURE, f.id)); assertEquals(bugHead, eventHead(SYNC_BUG, bug.id))
        SyncEventRecorder(db).local(setOf(repo.userId)) { store.delete(listOf(oldF)) }
        val deleted = eventHead(SYNC_FEATURE, f.id); val unlinked = eventHead(SYNC_BUG, bug.id)
        assertEquals("delete", deleted.operation); assertEquals(listOf(fHead.eventId), deleted.parents)
        assertEquals("edit", unlinked.operation); assertEquals(listOf(bugHead.eventId), unlinked.parents)
        assertNull(db.dao().feature(f.id)); assertNull(db.dao().bug(bug.id)!!.linkedItemId)
        db.close(); open()
        assertEquals(deleted, eventHead(SYNC_FEATURE, f.id)); assertEquals(unlinked, eventHead(SYNC_BUG, bug.id))
    }

    @Test fun eventPersistenceRejectsCollisionAndAcceptsExactRetry() = runBlocking {
        val cat = SyncEventRecorder(db).local(setOf(repo.userId)) { store.createCategory(repo.key, "Timers") }
        val event = eventHead(SYNC_CATEGORY, cat.id)
        val recorder = SyncEventRecorder(db)
        db.withTransaction { recorder.persist(event, false); recorder.persist(event, false) }
        val different = event.copy(createdAt = event.createdAt + 1)
        assertTrue(runCatching { db.withTransaction { recorder.persist(different, false) } }.isFailure)
        assertEquals(event, eventHead(SYNC_CATEGORY, cat.id))
    }


    @Test fun recorderRestoresLegacyFeatureFromDeletedCheckpoint() = runBlocking {
        val cat = Category(id = "restore-category", userId = repo.userId, repoId = repo.id, name = "Old", nameKey = "Add:old")
        val feature = Feature(id = "restore-feature", userId = repo.userId, repoId = repo.id, categoryId = cat.id, title = "Restore")
        db.dao().saveCategory(cat)
        val json = canonicalPayloadJson(SYNC_FEATURE, feature)
        db.syncDao().saveTombstone(SyncTombstone(SYNC_FEATURE, feature.id, repo.userId, repo.id, 1, 0, null, 1, "legacy", json))
        SyncEventRecorder(db).local(setOf(repo.userId)) { store.save(feature, cat.name) }
        val restored = eventHead(SYNC_FEATURE, feature.id)
        val checkpoint = StoredWireEventCodec.load(db.syncEventDao().event(restored.parents.single())!!, db.syncEventDao().parents(restored.parents.single()))
        assertEquals("restore", restored.operation); assertFalse(restored.deleted)
        assertEquals("checkpoint", checkpoint.operation); assertTrue(checkpoint.deleted && checkpoint.ancestryUnknown)
        assertEquals(payloadJsonOf(SYNC_FEATURE, json), checkpoint.payload)
        assertNull(db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        db.close(); open()
        assertEquals(restored, eventHead(SYNC_FEATURE, feature.id))
    }

    @Test fun recorderRollsBackOnParentEdgeFailure() = runBlocking {
        val old = Category(id = "old-edge", userId = repo.userId, repoId = repo.id, name = "Old", nameKey = "Add:old")
        db.dao().saveCategory(old)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_record_edge BEFORE INSERT ON sync_event_parents BEGIN SELECT RAISE(ABORT, 'injected'); END")
        assertTrue(runCatching { SyncEventRecorder(db).local(setOf(repo.userId)) { store.rename(old, "New") } }.isFailure)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_record_edge")
        assertEquals(old, db.syncDao().categoryById(old.id))
        assertTrue(db.syncEventDao().sources(repo.userId, repo.id, SYNC_CATEGORY, old.id).isEmpty())
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM sync_events").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
        assertNull(db.syncDao().meta(SYNC_CATEGORY, old.id))
    }


    @Test fun recorderKeepsRepeatedContentOccurrencesDistinct() = runBlocking {
        val cat = SyncEventRecorder(db).local(setOf(repo.userId)) { store.createCategory(repo.key, "Timers") }
        val original = Bug(id = "event-bug", userId = repo.userId, repoId = repo.id, title = "Bug", notes = "X")
        SyncEventRecorder(db).local(setOf(repo.userId)) { store.saveBug(original) }
        val first = eventHead(SYNC_BUG, original.id)
        SyncEventRecorder(db).local(setOf(repo.userId)) { store.saveBug(db.dao().bug(original.id)!!.copy(notes = "Y")) }
        val second = eventHead(SYNC_BUG, original.id)
        SyncEventRecorder(db).local(setOf(repo.userId)) { store.saveBug(db.dao().bug(original.id)!!.copy(notes = "X")) }
        val third = eventHead(SYNC_BUG, original.id)
        assertEquals("create", first.operation); assertEquals("edit", second.operation); assertEquals("edit", third.operation)
        assertEquals(listOf(first.eventId), second.parents); assertEquals(listOf(second.eventId), third.parents)
        assertNotEquals(first.eventId, third.eventId)
        assertEquals(cat.id, db.syncDao().categoryById(cat.id)!!.id)
    }

    @Test fun recorderRejectsMultipleHeadsWithoutDiscardingEither() = runBlocking {
        val cat = SyncEventRecorder(db).local(setOf(repo.userId)) { store.createCategory(repo.key, "Timers") }
        val first = eventHead(SYNC_CATEGORY, cat.id)
        val competing = first.copy(eventId = uuid(), operation = "checkpoint", ancestryUnknown = true)
        db.withTransaction {
            SyncEventRecorder(db).persist(competing, true)
            db.syncEventDao().insertEventHead(SyncEventHeadRow(repo.userId, repo.id, SYNC_CATEGORY, first.logicalId, competing.eventId))
        }
        assertTrue(runCatching { SyncEventRecorder(db).local(setOf(repo.userId)) { store.rename(cat, "Changed") } }.isFailure)
        assertEquals(cat, db.syncDao().categoryById(cat.id))
        assertEquals(setOf(first.eventId, competing.eventId), db.syncEventDao().heads(repo.userId, repo.id, SYNC_CATEGORY, first.logicalId).map { it.eventId }.toSet())
    }

    // ---------------------------------------------------------------- P4: local edits

    private suspend fun assertJournalClear(step: String) {
        val pending = db.syncEventDao().allJournalEntries()
        assertTrue("pending journal after $step: $pending", pending.isEmpty())
    }

    private fun eventCount(): Int = db.openHelper.readableDatabase
        .query("SELECT COUNT(*) FROM sync_events").use { it.moveToFirst(); it.getInt(0) }

    @Test fun everyMutationEntryPointRecordsAndLeavesAnEmptyJournal() = runBlocking {
        // MP1: no test wrapper anywhere; each public entry point records its own writes.
        val first = store.createCategory(repo.key, "Timers")
        assertJournalClear("createCategory")
        val second = store.createCategory(repo.key, "Later")
        assertJournalClear("createCategory")
        store.rename(first, "Timing")
        assertJournalClear("rename")
        store.reorderCategories(db.dao().categories(repo.userId).first(), second.id, -1)
        assertJournalClear("reorderCategories")
        val feature = Feature(userId = repo.userId, repoId = repo.id, categoryId = first.id, title = "Item")
        store.save(feature, "Timing")
        assertJournalClear("save")
        store.reorderFeatures(db.dao().features(repo.userId).first(), feature.id, 1)
        assertJournalClear("reorderFeatures")
        store.bulk(listOf(db.dao().feature(feature.id)!!), status = "In progress")
        assertJournalClear("bulk")
        store.saveBug(Bug(userId = repo.userId, repoId = repo.id, title = "Local"))
        assertJournalClear("saveBug")
        store.archiveBug(db.dao().bugs(repo.userId).first().single(), archived = true)
        assertJournalClear("archiveBug")
        store.mark(RemoteIssue(userId = repo.userId, repoId = repo.id, id = 707, number = 7,
            title = "Tracked", description = "", url = "https://example.invalid/7", status = "open",
            labels = "", assignees = "", milestone = null, createdAt = 1, updatedAt = 1, pull = false))
        assertJournalClear("mark")
        store.delete(listOf(db.dao().feature(feature.id)!!))
        assertJournalClear("delete")
        store.merge(second, first)
        assertJournalClear("merge")
        // P5 entry points: publication, reset and refresh also leave no journal behind.
        settings.account(repo.userId)
        db.dao().saveRepos(listOf(repo))
        val publishable = Bug(userId = repo.userId, repoId = repo.id, title = "Publishable")
        store.saveBug(publishable)
        assertJournalClear("saveBug")
        server.enqueue(json(issue(), 201))
        store.publish(repo, publishable)
        assertJournalClear("publish")
        store.resetUnconfirmedPublish(db.dao().bug(publishable.id)!!)
        assertJournalClear("resetUnconfirmedPublish")
        server.enqueue(json("[]"))
        store.syncIssues(repo)
        assertJournalClear("refreshIssues")
        assertTrue("the entry points recorded events", eventCount() > 0)
        db.close(); open()
        assertTrue("journal empty after reopen", db.syncEventDao().allJournalEntries().isEmpty())
    }

    @Test fun categoryCreateRenameReorderAndMergeEachRecord() = runBlocking {
        // MP2: create, rename keeps its source identity, reorder edits, merge deletes.
        val cat1 = store.createCategory(repo.key, "Timers")
        val created = eventHead(SYNC_CATEGORY, cat1.id)
        assertEquals("create", created.operation)
        assertTrue(created.parents.isEmpty())
        val cat2 = store.createCategory(repo.key, "Later")
        val moving = Feature(userId = repo.userId, repoId = repo.id, categoryId = cat2.id, title = "Moving")
        store.save(moving, "Later")
        store.rename(cat1, "Timing")
        val renamed = eventHead(SYNC_CATEGORY, cat1.id)
        assertEquals("edit", renamed.operation)
        assertEquals(created.source, renamed.source)
        assertEquals(created.logicalId, renamed.logicalId)
        assertEquals(listOf(created.eventId), renamed.parents)
        store.reorderCategories(db.dao().categories(repo.userId).first(), cat2.id, -1)
        assertEquals("edit", eventHead(SYNC_CATEGORY, cat2.id).operation)
        store.merge(cat2, cat1)
        val deleted = eventHead(SYNC_CATEGORY, cat2.id)
        assertEquals("delete", deleted.operation)
        assertTrue(deleted.deleted)
        assertEquals(cat1.id, db.dao().feature(moving.id)!!.categoryId)
        assertEquals("edit", eventHead(SYNC_FEATURE, moving.id).operation)
        assertJournalClear("merge")
        db.close(); open()
        assertEquals(deleted, eventHead(SYNC_CATEGORY, cat2.id))
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    @Test fun featureSaveBulkReorderRemoveAndDeleteWithDependentsEachRecord() = runBlocking {
        // MP3: feature create/edit, reorder, removal archive+delete, delete with dependents.
        val cat = store.createCategory(repo.key, "Timers")
        val one = Feature(userId = repo.userId, repoId = repo.id, categoryId = cat.id, title = "One")
        store.save(one, "Timers")
        assertEquals("create", eventHead(SYNC_FEATURE, one.id).operation)
        val two = Feature(userId = repo.userId, repoId = repo.id, categoryId = cat.id, title = "Two")
        store.save(two, "Timers")
        store.bulk(listOf(db.dao().feature(one.id)!!), status = "In progress")
        assertEquals("edit", eventHead(SYNC_FEATURE, one.id).operation)
        store.reorderFeatures(db.dao().features(repo.userId).first(), two.id, -1)
        assertEquals("edit", eventHead(SYNC_FEATURE, two.id).operation)
        val removal = Feature(userId = repo.userId, repoId = repo.id, categoryId = cat.id, type = REMOVE, title = "Retire")
        store.save(removal, "Timers")
        store.bulk(listOf(db.dao().feature(removal.id)!!), archived = true)
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "Linker", linkedItemId = two.id)
        store.saveBug(bug)
        val bugHead = eventHead(SYNC_BUG, bug.id)
        store.delete(listOf(db.dao().feature(two.id)!!))
        assertNull(db.dao().feature(two.id))
        val deleted = eventHead(SYNC_FEATURE, two.id)
        assertEquals("delete", deleted.operation)
        val unlinked = eventHead(SYNC_BUG, bug.id)
        assertEquals("edit", unlinked.operation)
        assertEquals(listOf(bugHead.eventId), unlinked.parents)
        assertNull(db.dao().bug(bug.id)!!.linkedItemId)
        store.delete(listOf(db.dao().feature(removal.id)!!))
        assertNull(db.dao().feature(removal.id))
        assertJournalClear("deletes")
        db.close(); open()
        assertEquals(deleted, eventHead(SYNC_FEATURE, two.id))
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    @Test fun bugSaveMarkArchiveAndRestoreFromArchiveEachRecord() = runBlocking {
        // MP4: bug create, mark from an issue, archive, restore from archive.
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "Local")
        store.saveBug(bug)
        val created = eventHead(SYNC_BUG, bug.id)
        assertEquals("create", created.operation)
        store.mark(RemoteIssue(userId = repo.userId, repoId = repo.id, id = 505, number = 5,
            title = "From issue", description = "", url = "https://example.invalid/5", status = "open",
            labels = "", assignees = "", milestone = null, createdAt = 1, updatedAt = 1, pull = false))
        val marked = db.dao().bugs(repo.userId).first().single { it.issueId == 505L }
        assertEquals("create", eventHead(SYNC_BUG, marked.id).operation)
        store.archiveBug(db.dao().bug(bug.id)!!, archived = true)
        val archivedHead = eventHead(SYNC_BUG, bug.id)
        assertEquals("edit", archivedHead.operation)
        assertEquals(listOf(created.eventId), archivedHead.parents)
        assertTrue(db.dao().bug(bug.id)!!.archived)
        store.archiveBug(db.dao().bug(bug.id)!!, archived = false)
        val restored = eventHead(SYNC_BUG, bug.id)
        assertEquals("edit", restored.operation)
        assertNotEquals(archivedHead.eventId, restored.eventId)
        assertFalse(db.dao().bug(bug.id)!!.archived)
        assertJournalClear("archive and restore")
        db.close(); open()
        assertEquals(restored, eventHead(SYNC_BUG, bug.id))
    }

    @Test fun savingFromAStaleEditorAfterDeletionRecordsRestore() = runBlocking {
        // MP9: the editor still holds the pre-deletion copy; saving it records `restore`.
        val cat = store.createCategory(repo.key, "Timers")
        val draft = Feature(userId = repo.userId, repoId = repo.id, categoryId = cat.id, title = "Draft")
        store.save(draft, "Timers")
        val created = eventHead(SYNC_FEATURE, draft.id)
        assertEquals("create", created.operation)
        store.delete(listOf(db.dao().feature(draft.id)!!))
        val deletion = eventHead(SYNC_FEATURE, draft.id)
        assertEquals("delete", deletion.operation)
        assertEquals(listOf(created.eventId), deletion.parents)
        store.save(draft, "Timers")
        val restored = eventHead(SYNC_FEATURE, draft.id)
        assertEquals("restore", restored.operation)
        assertEquals(listOf(deletion.eventId), restored.parents)
        assertFalse(restored.deleted)
        assertNotNull(db.dao().feature(draft.id))
        assertJournalClear("stale-editor save")
        db.close(); open()
        assertEquals(restored, eventHead(SYNC_FEATURE, draft.id))
    }

    @Test fun aWrapperAroundARecordingMethodRecordsExactlyOnce() = runBlocking {
        // ID5: the explicit wrapper joins the store's own coordinator instead of double-recording.
        val cat = store.createCategory(repo.key, "Timers")
        val before = eventCount()
        SyncEventRecorder(db).local(setOf(repo.userId)) { store.rename(cat, "Timing") }
        assertEquals(before + 1, eventCount())
        val head = eventHead(SYNC_CATEGORY, cat.id)
        assertEquals("edit", head.operation)
        assertEquals(1, db.syncEventDao().heads(repo.userId, repo.id, SYNC_CATEGORY, head.logicalId).size)
        assertJournalClear("wrapped rename")
    }

    @Test fun failureMidwayThroughCategoryMergeOrFeatureDeleteRollsBackEveryRow() = runBlocking {
        // AT5: injected failure after the feature moves but before the tombstone lands.
        val cat1 = store.createCategory(repo.key, "Timers")
        val cat2 = store.createCategory(repo.key, "Later")
        val moving = Feature(userId = repo.userId, repoId = repo.id, categoryId = cat2.id, title = "Moving")
        store.save(moving, "Later")
        store.save(Feature(userId = repo.userId, repoId = repo.id, categoryId = cat1.id, title = "Staying"), "Timers")
        store.saveBug(Bug(userId = repo.userId, repoId = repo.id, title = "Linker", linkedItemId = moving.id))
        suspend fun rows() = listOf(
            db.dao().categories(repo.userId).first(),
            db.dao().features(repo.userId).first(),
            db.dao().bugs(repo.userId).first(),
            db.syncEventDao().allJournalEntries())
        val beforeRows = rows()
        val beforeEvents = eventCount()
        val writer = db.openHelper.writableDatabase
        writer.execSQL("CREATE TRIGGER fail_midway BEFORE INSERT ON sync_tombstones BEGIN SELECT RAISE(ABORT, 'injected'); END")
        try {
            assertTrue(runCatching { store.merge(cat2, cat1) }.isFailure)
            assertEquals("merge rolled back", beforeRows, rows())
            assertEquals("merge added no events", beforeEvents, eventCount())
            assertEquals(cat2.id, db.dao().feature(moving.id)!!.categoryId)
            // The same injection midway through a delete: links cleared, then the tombstone aborts.
            assertTrue(runCatching { store.delete(listOf(db.dao().feature(moving.id)!!)) }.isFailure)
            assertEquals("delete rolled back", beforeRows, rows())
            assertEquals("delete added no events", beforeEvents, eventCount())
            assertNotNull(db.dao().feature(moving.id))
        } finally {
            writer.execSQL("DROP TRIGGER IF EXISTS fail_midway")
        }
        // Without the injection both multi-record operations complete and record.
        store.merge(cat2, cat1)
        assertNull(db.syncDao().categoryById(cat2.id))
        assertEquals(cat1.id, db.dao().feature(moving.id)!!.categoryId)
        assertEquals("delete", eventHead(SYNC_CATEGORY, cat2.id).operation)
        assertEquals("edit", eventHead(SYNC_FEATURE, moving.id).operation)
        store.delete(listOf(db.dao().feature(moving.id)!!))
        assertNull(db.dao().feature(moving.id))
        assertJournalClear("recovered merge and delete")
    }

    @Test fun sampleExportPreferencesAndSignInRecordNothing() = runBlocking {
        // MP8: auxiliary paths stay out of the event log and the journal.
        store.createCategory(repo.key, "Timers")
        db.dao().saveUser(User(repo.userId, "team", null))
        db.dao().saveRepos(listOf(repo))
        val seeded = eventCount()
        store.sample()
        assertEquals("sample recorded nothing", seeded, eventCount())
        assertJournalClear("sample")
        settings.includePulls(true)
        assertEquals("preferences recorded nothing", seeded, eventCount())
        settings.account(repo.userId)
        assertEquals("sign-in bookkeeping recorded nothing", seeded, eventCount())
        val pkg = DeviceSyncService(db).exportPackage(repo.userId)
        assertTrue("export carries the workspace", pkg.records.isNotEmpty())
        assertEquals("export recorded nothing", seeded, eventCount())
        assertJournalClear("export")
    }

    @Test fun publishGuardRejectionAndResetEachRecordAndSurviveRestart() = runBlocking {
        // MP5: each publish state change is recorded and durable; the guard commits before the POST.
        settings.account(repo.userId)
        db.dao().saveRepos(listOf(repo))
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "Crash")
        store.saveBug(bug)
        val created = eventHead(SYNC_BUG, bug.id)
        assertEquals("create", created.operation)
        // Unknown outcome: the guard is committed and recorded before the POST; the lost
        // response leaves the bug unconfirmed.
        server.enqueue(json(issue(), 201)); failAfterPost = true
        try { store.publish(repo, bug); fail("Expected an unknown outcome") } catch (e: UserError) { assertEquals(publishUnconfirmedMessage, e.message) }
        failAfterPost = false
        assertEquals(PUBLISH_UNCONFIRMED, db.dao().bug(bug.id)!!.syncStatus)
        val guarded = eventHead(SYNC_BUG, bug.id)
        assertEquals("edit", guarded.operation)
        assertEquals(listOf(created.eventId), guarded.parents)
        assertJournalClear("publish guard")
        db.close(); open()
        assertEquals(guarded, eventHead(SYNC_BUG, bug.id))
        // Reset records the transition back to local only.
        store.resetUnconfirmedPublish(db.dao().bug(bug.id)!!)
        assertEquals("Local only", db.dao().bug(bug.id)!!.syncStatus)
        val reset = eventHead(SYNC_BUG, bug.id)
        assertEquals("edit", reset.operation)
        assertEquals(listOf(guarded.eventId), reset.parents)
        assertJournalClear("reset")
        // Rejection records the guard before the POST and the transition back afterwards.
        val rejectedBug = Bug(userId = repo.userId, repoId = repo.id, title = "Rejected")
        store.saveBug(rejectedBug)
        server.enqueue(json("{}", 422))
        try { store.publish(repo, rejectedBug); fail("Expected a rejection") } catch (e: GitFailure) { assertEquals(422, e.status) }
        assertEquals("Local only", db.dao().bug(rejectedBug.id)!!.syncStatus)
        val rejected = eventHead(SYNC_BUG, rejectedBug.id)
        assertEquals("edit", rejected.operation)
        val guardOfRejection = StoredWireEventCodec.load(
            db.syncEventDao().event(rejected.parents.single())!!, db.syncEventDao().parents(rejected.parents.single()))
        // payload is a JsonObject; serialize it to check the recorded syncStatus value.
        assertTrue("the guard was recorded before the POST",
            guardOfRejection.payload.toString().contains(PUBLISH_UNCONFIRMED))
        assertJournalClear("rejected publish")
        // Success records the guard and then the acknowledgement.
        val acceptedBug = Bug(userId = repo.userId, repoId = repo.id, title = "Accepted")
        store.saveBug(acceptedBug)
        val beforeAccept = eventCount()
        server.enqueue(json(issue(), 201))
        store.publish(repo, acceptedBug)
        assertEquals(123L, db.dao().bug(acceptedBug.id)!!.issueId!!)
        assertEquals("Synced", db.dao().bug(acceptedBug.id)!!.syncStatus)
        assertEquals("guard and acknowledgement", beforeAccept + 2, eventCount())
        assertEquals("edit", eventHead(SYNC_BUG, acceptedBug.id).operation)
        assertJournalClear("successful publish")
        db.close(); open()
        assertEquals(reset, eventHead(SYNC_BUG, bug.id))
        assertEquals("Synced", db.dao().bug(acceptedBug.id)!!.syncStatus)
    }

    @Test fun refreshThatLinksABugRecordsOneEditAndCacheOnlyRecordsNone() = runBlocking {
        // MP6: the linking refresh records exactly one edit; the cache-only refresh records none.
        settings.account(repo.userId)
        db.dao().saveRepos(listOf(repo))
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "Published", syncStatus = PUBLISH_UNCONFIRMED)
        store.saveBug(bug)
        val created = eventHead(SYNC_BUG, bug.id)
        val beforeLink = eventCount()
        server.enqueue(json("[${issue(publishMarker(bug.id))}]"))
        store.syncIssues(repo)
        assertEquals(123L, db.dao().bug(bug.id)!!.issueId!!)
        assertEquals("Synced", db.dao().bug(bug.id)!!.syncStatus)
        assertEquals("one edit for the link", beforeLink + 1, eventCount())
        val linked = eventHead(SYNC_BUG, bug.id)
        assertEquals("edit", linked.operation)
        assertEquals(listOf(created.eventId), linked.parents)
        assertJournalClear("linking refresh")
        val beforeCache = eventCount()
        server.enqueue(json("[${issue(publishMarker(bug.id))}]"))
        store.syncIssues(repo)
        assertEquals("cache-only refresh recorded nothing", beforeCache, eventCount())
        assertJournalClear("cache-only refresh")
        db.close(); open()
        assertEquals(linked, eventHead(SYNC_BUG, bug.id))
    }

    @Test fun backgroundRefreshPathBehavesLikeTheForegroundRefresh() = runBlocking {
        // MP7: RefreshWorker goes through refreshWorkspace, which shares refreshIssues.
        settings.account(repo.userId)
        db.dao().saveRepos(listOf(repo.copy(watchIssues = true)))
        val bug = Bug(userId = repo.userId, repoId = repo.id, title = "Published", syncStatus = PUBLISH_UNCONFIRMED)
        store.saveBug(bug)
        val created = eventHead(SYNC_BUG, bug.id)
        val beforeLink = eventCount()
        val reposJson = json("""[{"id":42,"owner":{"id":10,"login":"team"},"name":"test","private":true,"html_url":"https://github.com/team/test"}]""")
        server.enqueue(reposJson)
        server.enqueue(json("[${issue(publishMarker(bug.id))}]"))
        store.refreshWorkspace(repo.userId)
        assertEquals(123L, db.dao().bug(bug.id)!!.issueId!!)
        assertEquals("one edit for the link", beforeLink + 1, eventCount())
        val linked = eventHead(SYNC_BUG, bug.id)
        assertEquals("edit", linked.operation)
        assertEquals(listOf(created.eventId), linked.parents)
        assertJournalClear("background link")
        val beforeCache = eventCount()
        server.enqueue(json("""[{"id":42,"owner":{"id":10,"login":"team"},"name":"test","private":true,"html_url":"https://github.com/team/test"}]"""))
        server.enqueue(json("[${issue(publishMarker(bug.id))}]"))
        store.refreshWorkspace(repo.userId)
        assertEquals("background cache-only refresh recorded nothing", beforeCache, eventCount())
        assertJournalClear("background cache-only")
    }

    @Test fun reopenSealedForkedJournaledAndUnrecordableStatesAndContinue() = runBlocking {
        // RO1: sealed, journaled, forked and unrecordable states all survive reopen, and the
        // next operation still succeeds (or refuses, for the fork, until the fork is resolved).
        val sealedCat = store.createCategory(repo.key, "Timers")
        val forkCat = store.createCategory(repo.key, "Forked")
        val forkHead = eventHead(SYNC_CATEGORY, forkCat.id)
        // Journaled: an unwired DAO write waits in the journal across the reopen below.
        db.dao().saveCategory(db.syncDao().categoryById(sealedCat.id)!!.copy(name = "Journaled", nameKey = "Add:journalled"))
        // Unrecordable: an over-long payload cannot be encoded; the insert itself is journaled too.
        db.dao().saveCategory(Category(id = "ro1-unencodable", userId = repo.userId, repoId = repo.id,
            name = "x".repeat(SYNC_MAX_TEXT + 10), nameKey = "Add:ro1"))
        // Forked: a competing head on forkCat's logical identity.
        val competing = forkHead.copy(eventId = uuid(), operation = "checkpoint", ancestryUnknown = true)
        db.withTransaction {
            SyncEventRecorder(db).persist(competing, true)
            db.syncEventDao().insertEventHead(SyncEventHeadRow(repo.userId, repo.id, SYNC_CATEGORY, forkHead.logicalId, competing.eventId))
        }
        assertTrue("journal pending before reopen", db.syncEventDao().allJournalEntries().isNotEmpty())
        db.close(); open()
        assertTrue("journal survived reopen", db.syncEventDao().allJournalEntries().isNotEmpty())
        // The next coordinator run settles the journal and marks the unencodable record.
        SyncEventRecorder(db).local(setOf(repo.userId)) { }
        assertTrue("journal settled", db.syncEventDao().allJournalEntries().isEmpty())
        val marked = db.syncEventDao().alignment(repo.userId, repo.id, SYNC_CATEGORY, "ro1-unencodable")!!
        assertTrue("unrecordable reason stored", marked.reason!!.startsWith("unrecordable:"))
        assertNull("no event for the unrecordable payload", marked.eventId)
        // Sealed + journaled record: the edit continues after reopen. The earlier unwired write
        // became a gap boundary, so the original create head survives as a co-head and the
        // shown event must be read from the seal instead of a single-head query.
        store.rename(db.syncDao().categoryById(sealedCat.id)!!, "Continued")
        assertEquals("Continued", db.syncDao().categoryById(sealedCat.id)!!.name)
        val shownId = db.syncEventDao().alignment(repo.userId, repo.id, SYNC_CATEGORY, sealedCat.id)!!.eventId!!
        val shownEvent = StoredWireEventCodec.load(
            db.syncEventDao().event(shownId)!!, db.syncEventDao().parents(shownId))
        assertEquals("edit", shownEvent.operation)
        val shownHeads = db.syncEventDao().heads(repo.userId, repo.id, SYNC_CATEGORY, shownEvent.logicalId)
        assertEquals("gap kept the original create head as a co-head", 2, shownHeads.size)
        assertTrue("the shown child is a head", shownId in shownHeads.map { it.eventId })
        // Unrecordable record: the edit seals it normally.
        store.rename(db.syncDao().categoryById("ro1-unencodable")!!, "small")
        val sealed = db.syncEventDao().alignment(repo.userId, repo.id, SYNC_CATEGORY, "ro1-unencodable")!!
        assertNull("reason cleared once sealed", sealed.reason)
        assertNotNull("seal created by the edit", sealed.eventId)
        assertEquals("small", db.syncDao().categoryById("ro1-unencodable")!!.name)
        // Forked record: the unexplained head refuses the edit until the fork is removed.
        assertTrue("fork refuses the edit", runCatching { store.rename(db.syncDao().categoryById(forkCat.id)!!, "Changed") }.isFailure)
        assertTrue(db.syncEventDao().deleteHead(repo.userId, repo.id, SYNC_CATEGORY, forkHead.logicalId, competing.eventId) == 1)
        store.rename(db.syncDao().categoryById(forkCat.id)!!, "Changed")
        assertEquals("Changed", db.syncDao().categoryById(forkCat.id)!!.name)
        assertJournalClear("continued operations")
        db.close(); open()
        assertEquals("edit", eventHead(SYNC_CATEGORY, forkCat.id).operation)
        assertEquals("Continued", db.syncDao().categoryById(sealedCat.id)!!.name)
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

}
