package dev.repositorytracker

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response

/**
 * Two-device device-sync tests. Each device is an independent Room database with its own
 * TrackerStore and DeviceSyncService, exercising A-to-B and B-to-A exchanges through the real
 * mutation paths. These are automated JVM/Robolectric tests; they do not claim physical
 * two-device verification (see docs/device-testing.md).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class DeviceSyncTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val devices = mutableListOf<Device>()
    private lateinit var settings: Settings

    private class FakeVault(var credential: Credential?) : GithubCredentials {
        private val tokens = mutableMapOf<Pair<Long, Boolean>, Credential>()
        private var pending: String? = null
        init { credential?.let { tokens[10L to false] = it } }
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

    private val stubApi = object : GithubApi {
        override suspend fun user(auth: String) = Response.success(GithubUser(USER, "team"))
        override suspend fun repos(auth: String) = Response.success(emptyList<GithubRepo>())
        override suspend fun issues(auth: String, owner: String, repo: String) = Response.success(emptyList<GithubIssue>())
        override suspend fun repoPage(url: String, auth: String) = Response.success(emptyList<GithubRepo>())
        override suspend fun issuePage(url: String, auth: String) = Response.success(emptyList<GithubIssue>())
        override suspend fun createIssue(auth: String, owner: String, repo: String, body: NewIssue) =
            Response.success(GithubIssue(1, 1, body.title, url = "https://github.com/team/test/issues/1", state = "open"))
    }
    private val stubDeviceApi = object : DeviceApi {
        override suspend fun refresh(client: String, refresh: String, grant: String) = Response.success(DeviceToken())
        override suspend fun code(client: String) = Response.success(DeviceChallenge())
        override suspend fun token(client: String, device: String, grant: String) = Response.success(DeviceToken())
    }

    private inner class Device(val label: String, val db: TrackerDatabase, val vault: FakeVault) {
        val store = TrackerStore(db, stubApi, vault, settings, CredentialRefresh(stubDeviceApi))
        val sync = DeviceSyncService(db)
        val dao get() = db.dao()
        suspend fun categoryById(id: String): Category? = db.syncDao().categoryById(id)
        suspend fun addCategory(name: String = "Timers", repoId: Long = REPO): Category =
            store.createCategory(RepoKey(USER, repoId), name)
        suspend fun addFeature(category: Category, title: String, notes: String = "",
            linkedSimpleId: String? = null): Feature {
            val feature = Feature(userId = USER, repoId = category.repoId, categoryId = category.id,
                title = title, notes = notes, linkedSimpleId = linkedSimpleId)
            store.save(feature, category.name)
            return dao.feature(feature.id)!!
        }
        suspend fun addBug(title: String, notes: String = "", linkedItemId: String? = null,
            issueId: Long? = null, issueNumber: Int? = null, repoId: Long = REPO): Bug {
            val bug = Bug(userId = USER, repoId = repoId, title = title, notes = notes,
                linkedItemId = linkedItemId, issueId = issueId, issueNumber = issueNumber,
                issueUrl = issueNumber?.let { "https://github.com/team/test/issues/$it" })
            store.saveBug(bug)
            return dao.bug(bug.id)!!
        }
        suspend fun featureTitles(): Set<String> = dao.features(USER).first().map { it.title }.toSet()
        suspend fun exportTo(other: Device): ImportSummary {
            val pkg = sync.exportPackage(USER)
            return other.sync.importPackage(pkg, USER)
        }
        suspend fun syncedFeature(title: String = "Timer presets"): Pair<Feature, Category> {
            val category = addCategory()
            val feature = addFeature(category, title, notes = "original")
            return feature to category
        }
    }

    @Before fun setup() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        settings = Settings(context)
        runBlocking { settings.automatic(false); settings.account(null) }
        newDevice("a", "device-a", Credential("github_pat_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", AuthMethod.PAT))
        newDevice("b", "device-b", Credential("ghu_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", AuthMethod.DEVICE, "Iv23fixture"))
    }

    @After fun teardown() {
        devices.forEach { device ->
            device.db.close()
            context.deleteDatabase("sync-test-${device.label}.db")
        }
        devices.clear()
    }

    private fun repo(id: Long = REPO, owner: String = "team", name: String = "test") =
        Repo(USER, id, owner, name, "desc", "private", "Kotlin", "https://github.com/team/test", 0, 0)

    private fun newDevice(label: String, deviceId: String, credential: Credential): Device {
        val name = "sync-test-$label.db"
        context.deleteDatabase(name)
        val db = Room.databaseBuilder(context, TrackerDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8).build()
        val device = Device(label, db, FakeVault(credential))
        devices += device
        runBlocking {
            device.sync.setDeviceIdForTests(deviceId)
            device.dao.saveUser(User(USER, "team", null))
            device.dao.saveRepos(listOf(repo(), repo(REPO2, name = "second")))
        }
        return device
    }

    private fun device(label: String) = devices.first { it.label == label }

    /** Full observable state of a device used to prove that preview changes nothing at all. */
    private suspend fun Device.snapshot(): String {
        val sdao = db.syncDao()
        return listOf(
            dao.categories(USER).first().toString(),
            dao.features(USER).first().toString(),
            dao.bugs(USER).first().toString(),
            sdao.links(USER).toString(),
            sdao.metas(USER).toString(),
            sdao.tombstones(USER).toString(),
            sdao.conflictList(USER).toString(),
            sdao.imports(USER).toString(),
            sdao.state().toString(),
            sdao.device().toString()
        ).joinToString("\n")
    }
    private val a get() = device("a")
    private val b get() = device("b")

    @Test fun exportImportRoundTripPreservesRecordsAndRelationships() = runBlocking {
        val category = a.addCategory()
        val simple = a.addFeature(category, "Simple link")
        val feature = a.addFeature(category, "Linked feature", linkedSimpleId = simple.id)
        val bug = a.addBug("Crash", linkedItemId = feature.id)
        val summary = a.exportTo(b)
        assertEquals(4, summary.additions)
        assertEquals(simple.id, b.dao.feature(simple.id)?.id)
        assertEquals(simple.id, b.dao.feature(feature.id)?.linkedSimpleId)
        assertEquals(feature.id, b.dao.bug(bug.id)?.linkedItemId)
        assertEquals(category.id, b.dao.feature(feature.id)?.categoryId)
        assertEquals("Timers", b.categoryById(category.id)?.name)
    }

    @Test fun repeatedImportIsIdempotent() = runBlocking {
        val (feature, _) = a.syncedFeature()
        val pkg = a.sync.exportPackage(USER)
        val first = b.sync.importPackage(pkg, USER)
        assertFalse(first.duplicatePackage)
        val before = b.dao.features(USER).first()
        val second = b.sync.importPackage(pkg, USER)
        assertTrue(second.duplicatePackage)
        assertEquals(before, b.dao.features(USER).first())
        b.exportTo(a)
        assertEquals(listOf(feature.id), a.dao.features(USER).first().map { it.id })
        assertTrue(a.sync.openConflicts(USER).isEmpty())
    }

    @Test fun independentlyCreatedFeaturesOnBothDevicesArePreserved() = runBlocking {
        val categoryA = a.addCategory()
        a.addFeature(categoryA, "From A")
        val categoryB = b.addCategory()
        b.addFeature(categoryB, "From B")
        // Equal names are not proof that two independently created categories are the
        // same identity. The blocked file must not discard either device's local work.
        val blocked = a.exportTo(b)
        assertTrue(blocked.blocked)
        assertEquals(setOf("From A"), a.featureTitles())
        assertEquals(setOf("From B"), b.featureTitles())
        b.store.rename(categoryB, "B timers")
        val imported = a.exportTo(b)
        assertFalse(imported.blocked)
        assertEquals(setOf("From A", "From B"), b.featureTitles())
        assertEquals(setOf("Timers", "B timers"), b.dao.categories(USER).first().map { it.name }.toSet())
        b.exportTo(a)
        assertEquals(setOf("From A", "From B"), a.featureTitles())
    }

    @Test fun oneSidedUpdatesPropagateInBothDirections() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        val edited = b.dao.feature(feature.id)!!
        a.store.save(edited.copy(notes = "Edited on A"), category.name)
        a.exportTo(b)
        assertEquals("Edited on A", b.dao.feature(feature.id)?.notes)
        val backOnB = b.dao.feature(feature.id)!!
        b.store.save(backOnB.copy(notes = "Edited on B"), category.name)
        b.exportTo(a)
        assertEquals("Edited on B", a.dao.feature(feature.id)?.notes)
    }

    @Test fun concurrentEditsCreateConflictAndPreserveBothVersions() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A version"), category.name)
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B version"), category.name)
        val summary = a.exportTo(b)
        assertEquals(1, summary.conflictsCreated)
        assertEquals("B version", b.dao.feature(feature.id)?.notes)
        val conflict = b.sync.openConflicts(USER).single()
        assertEquals(feature.id, conflict.recordId)
        assertTrue(conflict.localPayloadJson!!.contains("B version"))
        assertTrue(conflict.remotePayloadJson!!.contains("A version"))
    }

    @Test fun tombstoneDeletionPropagates() = runBlocking {
        val (feature, _) = a.syncedFeature()
        a.addBug("Unrelated bug")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val summary = a.exportTo(b)
        assertEquals(1, summary.deletions)
        assertNull(b.dao.feature(feature.id))
        assertEquals(listOf("Unrelated bug"), b.dao.bugs(USER).first().map { it.title })
        assertNotNull(b.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
    }

    @Test fun deleteVersusEditCreatesConflictsInBothDirections() = runBlocking {
        val (feature, category) = a.syncedFeature("First")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B edit"), category.name)
        a.exportTo(b)
        assertEquals("B edit", b.dao.feature(feature.id)?.notes)
        val deleteVsEdit = b.sync.openConflicts(USER).single()
        assertTrue(deleteVsEdit.remoteDeleted)

        val second = a.addFeature(category, "Second")
        a.exportTo(b)
        b.store.save(b.dao.feature(second.id)!!.copy(notes = "B second edit"), category.name)
        b.exportTo(a)
        assertEquals("B second edit", a.dao.feature(second.id)?.notes)

        val third = a.addFeature(category, "Third")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(third.id)!!))
        b.store.save(b.dao.feature(third.id)!!.copy(notes = "B third edit"), category.name)
        b.exportTo(a)
        assertNull(a.dao.feature(third.id))
        val editVsDelete = a.sync.openConflicts(USER).single { it.recordId == third.id }
        assertTrue(editVsDelete.localDeleted)
        assertTrue(editVsDelete.remotePayloadJson!!.contains("B third edit"))
    }

    @Test fun categoryRenamePreservesDependents() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        a.store.rename(category, "Schedules")
        a.exportTo(b)
        val renamed = b.categoryById(category.id)!!
        assertEquals("Schedules", renamed.name)
        assertEquals(category.id, b.dao.feature(feature.id)?.categoryId)
    }

    @Test fun categoryMergePropagatesAndLocalDependentsBlockDeletion() = runBlocking {
        val timers = a.addCategory("Timers")
        val legacy = a.addCategory("Legacy")
        val feature = a.addFeature(legacy, "Migrated feature")
        a.exportTo(b)
        a.store.merge(legacy, timers)
        a.exportTo(b)
        assertNull(b.categoryById(legacy.id))
        assertEquals(timers.id, b.dao.feature(feature.id)?.categoryId)

        // A local-only feature in a category the other device merged away blocks the deletion.
        val onlyB = b.addFeature(b.categoryById(timers.id)!!, "Only on B")
        assertEquals(timers.id, onlyB.categoryId)
        val localCategory = a.addCategory("Local")
        a.exportTo(b)
        val bLocalCategory = b.dao.categories(USER).first().single { it.name == "Local" }
        b.addFeature(bLocalCategory, "Stays in Local")
        a.store.merge(localCategory, timers)
        a.exportTo(b)
        assertNotNull(b.categoryById(bLocalCategory.id))
        assertTrue(b.sync.openConflicts(USER).any { it.recordId == bLocalCategory.id && it.remoteDeleted })
    }

    @Test fun sameGitHubIssueTrackedIndependentlyIsReconciled() = runBlocking {
        a.addBug("Crash", notes = "A notes", issueId = 777, issueNumber = 9)
        b.addBug("Crash", notes = "B notes", issueId = 777, issueNumber = 9)
        val summary = a.exportTo(b)
        assertEquals(1, b.dao.bugs(USER).first().count { it.issueId == 777L })
        assertEquals("B notes", b.dao.bugs(USER).first().single().notes)
        assertEquals(1, summary.conflictsCreated)
    }

    @Test fun identicalIndependentlyTrackedIssueIsSkippedWithoutConflict() = runBlocking {
        val base = Bug(userId = USER, repoId = REPO, issueId = 888, issueNumber = 3,
            issueUrl = "https://github.com/team/test/issues/3", title = "Same", notes = "Same notes",
            createdAt = 1_000, updatedAt = 1_000)
        a.dao.saveBug(base.copy(id = uuid()))
        b.dao.saveBug(base.copy(id = uuid()))
        val summary = a.exportTo(b)
        assertEquals(0, summary.conflictsCreated)
        assertEquals(1, b.dao.bugs(USER).first().count { it.issueId == 888L })
    }

    @Test fun accountMismatchIsRejectedEvenWhenRepositoryNamesMatch() = runBlocking {
        a.addCategory()
        val pkg = a.sync.exportPackage(USER)
        b.dao.saveUser(User(11, "other", null))
        b.dao.saveRepos(listOf(Repo(11, REPO, "team", "test", null, "private", null, "", 0, 0)))
        val before = b.dao.categories(USER).first()
        assertThrows(SyncRejectException::class.java) { runBlocking { b.sync.importPackage(pkg, 11) } }
        assertThrows(SyncRejectException::class.java) { runBlocking { b.sync.preview(pkg, 11) } }
        assertEquals(before, b.dao.categories(USER).first())
        assertTrue(b.dao.features(11).first().isEmpty())
    }

    @Test fun repositoryIdentityUsesImmutableIdAcrossRenames() = runBlocking {
        val (feature, _) = a.syncedFeature()
        a.exportTo(b)
        a.dao.saveRepos(listOf(repo(owner = "new-team", name = "renamed")))
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "after rename"), "Timers")
        a.exportTo(b)
        val repos = b.dao.repos(USER).first().filter { it.id == REPO }
        assertEquals(1, repos.size)
        // Package metadata is advisory; GitHub refresh, not an imported file, updates the address.
        assertEquals("test", repos.single().name)
        assertEquals("team", repos.single().owner)
        assertEquals("after rename", b.dao.feature(feature.id)?.notes)
    }

    @Test fun authenticationMethodsShareSyncIdentityAndSwitchingIsSafe() = runBlocking {
        assertEquals(AuthMethod.PAT, a.store.method(USER))
        assertEquals(AuthMethod.DEVICE, b.store.method(USER))
        val (feature, category) = a.syncedFeature()
        val pkg = a.sync.exportPackage(USER)
        assertEquals(USER, pkg.gitHubUserId)
        b.sync.importPackage(pkg, USER)
        assertEquals("original", b.dao.feature(feature.id)?.notes)
        val aCountBefore = a.dao.features(USER).first().size
        // Re-sign-in with the other supported method on both devices; identity is the GitHub user ID.
        a.vault.save(USER, false, Credential("ghu_switchedaaaaaaaaaaaaaaaaaaaaaaaaaaaa", AuthMethod.DEVICE, "Iv23fixture"))
        b.vault.save(USER, false, Credential("github_pat_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", AuthMethod.PAT))
        assertEquals(AuthMethod.DEVICE, a.store.method(USER))
        assertEquals(AuthMethod.PAT, b.store.method(USER))
        assertEquals(aCountBefore, a.dao.features(USER).first().size)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "after switch"), category.name)
        a.exportTo(b)
        assertEquals("after switch", b.dao.feature(feature.id)?.notes)
        assertEquals(1, b.dao.features(USER).first().size)
    }

    @Test fun exportedPackageContainsNoCredentials() = runBlocking {
        a.vault.save(USER, false, Credential("github_pat_SECRETACCESSTOKEN000000000000", AuthMethod.PAT, refresh = "ghr_SECRETREFRESH0000000000"))
        a.vault.save(USER, true, Credential("ghu_SECRETWRITE000000000000000000"))
        a.syncedFeature()
        val exported = a.sync.createExport(USER)
        listOf("SECRETACCESSTOKEN", "SECRETREFRESH", "SECRETWRITE", "github_pat_", "ghu_", "ghr_", "access_token", "refresh_token").forEach { secret ->
            assertFalse("package leaked: $secret", exported.json.contains(secret))
        }
        assertFalse(exported.json.contains("Personal access token"))
    }

    @Test fun corruptFutureAndMalformedPackagesAreRejectedWithoutChanges() = runBlocking {
        val (feature, _) = a.syncedFeature()
        a.exportTo(b)
        val snapshot = b.dao.features(USER).first()
        assertThrows(SyncRejectException::class.java) { runBlocking { b.sync.importJson("{not json", USER) } }
        val pkg = a.sync.exportPackage(USER)
        assertThrows(SyncRejectException::class.java) {
            runBlocking { b.sync.importJson(SyncPackageCodec.encode(pkg.copy(schemaVersion = 99)), USER) }
        }
        assertThrows(SyncRejectException::class.java) {
            runBlocking { b.sync.importJson(SyncPackageCodec.encode(pkg.copy(records = pkg.records + pkg.records.first())), USER) }
        }
        val tampered = pkg.copy(records = pkg.records.map { it.copy(contentHash = "00") })
        assertThrows(SyncRejectException::class.java) {
            runBlocking { b.sync.importJson(SyncPackageCodec.encode(tampered), USER) }
        }
        assertEquals(snapshot, b.dao.features(USER).first())
        assertEquals(feature.id, b.dao.features(USER).first().single().id)
        assertNull(b.db.syncDao().importById(pkg.packageId))
    }

    @Test fun missingDependencyIsReportedAndNoBrokenRelationshipIsCreated() = runBlocking {
        val category = CategoryPayload(uuid(), USER, REPO, "Timers", "Add:timers", ADD, 1, 1_000)
        val feature = FeaturePayload(uuid(), USER, REPO, "Orphan", ADD, "missing-category", "", "Simple",
            "Idea", "Medium", "", "", "", "", "", "", "", "", "", null, "Medium", "", "", false,
            1, 1_000, 1_000, "Local only")
        fun envelope(type: String, id: String, json: String) = SyncEnvelope(1, type, id, USER, REPO, 1, 0,
            null, syncContentHash(json), 1_000, "device-x", payload = payloadJsonOf(type, json))
        val pkg = SyncPackage(SYNC_FORMAT, uuid(), 1, 1_000, "device-x", USER,
            listOf(SyncRepoRef(REPO, "team", "test")),
            listOf(envelope(SYNC_CATEGORY, category.id, categoryPayloadJson(category)),
                envelope(SYNC_FEATURE, feature.id, featurePayloadJson(feature))))
        val plan = b.sync.preview(pkg, USER)
        assertEquals(1, plan.problems.size)
        assertEquals(SYNC_FEATURE, plan.problems.single().recordType)
        // Without a per-record durable ledger the safe fallback is all-or-nothing,
        // so the independent category must also remain unapplied and the file retryable.
        val result = b.sync.importPackage(pkg, USER)
        assertTrue(result.blocked)
        assertNull(b.db.syncDao().importById(pkg.packageId))
        assertNull(b.categoryById(category.id))
        assertTrue(b.dao.features(USER).first().none { it.title == "Orphan" })
    }

    @Test fun transactionFailureRollsBackAllChanges() = runBlocking {
        b.addBug("Existing", issueId = 555, issueNumber = 5)
        val category = CategoryPayload(uuid(), USER, REPO, "NewCat", "Add:newcat", ADD, 1, 1_000)
        val categoryJson = categoryPayloadJson(category)
        fun planned(type: String, id: String, json: String) = PlannedRecord(
            SyncEnvelope(1, type, id, USER, REPO, 1, 0, null, syncContentHash(json), 1_000, "device-x",
                payload = payloadJsonOf(type, json)), id, json, syncContentHash(json))
        val pkg = SyncPackage(SYNC_FORMAT, uuid(), 1, 1_000, "device-x", USER, listOf(SyncRepoRef(REPO, "team", "test")))
        // The category applies first; the malformed feature then fails inside the same transaction.
        val plan = MergePlan(pkg.packageId, "device-x", USER, 1, 1_000, pkg.repositories,
            additions = listOf(planned(SYNC_CATEGORY, category.id, categoryJson), planned(SYNC_FEATURE, uuid(), "{}")))
        assertThrows(Exception::class.java) { runBlocking { b.sync.applyPlan(pkg, plan, USER) } }
        assertNull(b.categoryById(category.id))
        assertNull(b.db.syncDao().importById(pkg.packageId))
        assertEquals(1, b.dao.bugs(USER).first().size)
    }

    @Test fun tombstonesSurviveRepeatedExchanges() = runBlocking {
        val (feature, _) = a.syncedFeature()
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        a.exportTo(b)
        assertNotNull(b.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        b.exportTo(a)
        assertNotNull(a.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        a.exportTo(b)
        assertNotNull(b.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        assertNull(a.dao.feature(feature.id))
        assertNull(b.dao.feature(feature.id))
    }

    @Test fun conflictResolutionAppliesChoicePreservesLoserAndPropagates() = runBlocking {
        val category = a.addCategory()
        val first = a.addFeature(category, "First", notes = "original")
        val second = a.addFeature(category, "Second", notes = "original")
        a.exportTo(b)
        a.store.save(a.dao.feature(first.id)!!.copy(notes = "A first"), category.name)
        a.store.save(a.dao.feature(second.id)!!.copy(notes = "A second"), category.name)
        b.store.save(b.dao.feature(first.id)!!.copy(notes = "B first"), category.name)
        b.store.save(b.dao.feature(second.id)!!.copy(notes = "B second"), category.name)
        val pkg = a.sync.exportPackage(USER)
        b.sync.importPackage(pkg, USER)
        val conflicts = b.sync.openConflicts(USER)
        assertEquals(2, conflicts.size)
        val firstConflict = conflicts.single { it.recordId == first.id }
        val secondConflict = conflicts.single { it.recordId == second.id }
        b.sync.resolveConflict(firstConflict.id, keepLocal = true)
        assertEquals("B first", b.dao.feature(first.id)?.notes)
        val resolvedFirst = b.db.syncDao().conflict(firstConflict.id)!!
        assertEquals(SyncConflict.KEPT_LOCAL, resolvedFirst.resolution)
        assertTrue(resolvedFirst.remotePayloadJson!!.contains("A first"))
        b.sync.resolveConflict(secondConflict.id, keepLocal = false)
        assertEquals("A second", b.dao.feature(second.id)?.notes)
        val resolvedSecond = b.db.syncDao().conflict(secondConflict.id)!!
        assertEquals(SyncConflict.ACCEPTED_REMOTE, resolvedSecond.resolution)
        assertTrue(resolvedSecond.localPayloadJson!!.contains("B second"))
        // Re-importing the same package is a no-op and recreates no conflicts.
        val again = b.sync.importPackage(pkg, USER)
        assertTrue(again.duplicatePackage)
        assertTrue(b.sync.openConflicts(USER).isEmpty())
        // Resolutions propagate back to A without new conflicts.
        b.exportTo(a)
        assertEquals("B first", a.dao.feature(first.id)?.notes)
        assertEquals("A second", a.dao.feature(second.id)?.notes)
        assertTrue(a.sync.openConflicts(USER).isEmpty())
    }

    @Test fun categoryReorderPropagates() = runBlocking {
        val first = a.addCategory("Alpha")
        val second = a.addCategory("Beta")
        a.exportTo(b)
        a.store.reorderCategories(listOf(first, second), second.id, -1)
        a.exportTo(b)
        assertEquals(listOf("Beta", "Alpha"), b.dao.categories(USER).first().filter { it.repoId == REPO }.map { it.name })
    }

    @Test fun previewReportsCountsAndDuplicatePackages() = runBlocking {
        a.syncedFeature()
        a.addBug("Preview bug")
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertFalse(plan.duplicatePackage)
        assertEquals(3, plan.additions.size)
        b.sync.importPackage(pkg, USER)
        assertTrue(b.sync.preview(pkg, USER).duplicatePackage)
    }

    @Test fun sampleWorkspaceDataIsNeverExported() = runBlocking {
        a.store.sample()
        runBlocking { settings.account(null) }
        assertTrue(a.dao.features(SAMPLE).first().isNotEmpty())
        assertThrows(UserError::class.java) { runBlocking { a.sync.exportPackage(SAMPLE) } }
        val pkg = a.sync.exportPackage(USER)
        assertTrue(pkg.records.all { it.gitHubUserId == USER && it.gitHubRepositoryId > 0 })
        assertTrue(pkg.repositories.all { it.repoId > 0 })
    }

    @Test fun versionTwoToFiveMigrationPreservesWorkspaceData() = runBlocking {
        val name = "sync-migration.db"
        context.deleteDatabase(name)
        var db = Room.databaseBuilder(context, TrackerDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8).build()
        val category = Category(userId = USER, repoId = REPO, name = "Timers", nameKey = "Add:timers")
        val feature = Feature(userId = USER, repoId = REPO, categoryId = category.id, title = "Keep me", notes = "sentinel")
        val bug = Bug(userId = USER, repoId = REPO, title = "Keep bug", severity = "High")
        db.dao().saveCategory(category)
        db.dao().saveFeatures(listOf(feature))
        db.dao().saveBug(bug)
        val sqlite = db.openHelper.writableDatabase
        listOf("sync_meta", "sync_tombstones", "sync_conflicts", "sync_imports", "sync_device", "sync_state")
            .forEach { sqlite.execSQL("DROP TABLE IF EXISTS `$it`") }
        sqlite.version = 2
        db.close()
        db = Room.databaseBuilder(context, TrackerDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8).build()
        assertEquals(feature, db.dao().feature(feature.id))
        assertEquals(bug, db.dao().bug(bug.id))
        assertEquals(category, db.syncDao().categoryById(category.id))
        assertTrue(db.syncDao().metas(USER).isEmpty())
        // v3->4 ancestry and v4->5 retained-lineage columns are usable after chained migration.
        val hash = syncContentHash(categoryPayloadJson(category.toPayload()))
        val olderHash = syncContentHash("older-category-payload")
        db.syncDao().saveMeta(SyncRecordMeta(SYNC_CATEGORY, category.id, USER, REPO, 2, 1, hash, hash, 1_000, "device-a",
            previousHash = olderHash, previousRevision = 1,
            ancestorHashesJson = encodeAncestorHashes(listOf(olderHash))))
        val migratedMeta = db.syncDao().meta(SYNC_CATEGORY, category.id)!!
        assertEquals(olderHash, migratedMeta.previousHash)
        assertEquals(listOf(olderHash), decodeAncestorHashes(migratedMeta.ancestorHashesJson))
        db.close()
        context.deleteDatabase(name)
        Unit
    }

    @Test fun migrationFourToFiveAddsRetainedHistoryColumnsAndPreservesExistingRows() {
        val name = "sync-v4-migration.db"
        context.deleteDatabase(name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE sync_meta (recordType TEXT NOT NULL)")
                        db.execSQL("CREATE TABLE sync_tombstones (recordType TEXT NOT NULL)")
                        db.execSQL("CREATE TABLE sync_conflicts (recordType TEXT NOT NULL)")
                        db.execSQL("INSERT INTO sync_meta VALUES ('feature')")
                        db.execSQL("INSERT INTO sync_tombstones VALUES ('bug')")
                        db.execSQL("INSERT INTO sync_conflicts VALUES ('category')")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        val sqlite = helper.writableDatabase
        MIGRATION_4_5.migrate(sqlite)
        sqlite.query("SELECT recordType, ancestorHashesJson FROM sync_meta").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("feature", cursor.getString(0))
            assertEquals("[]", cursor.getString(1))
        }
        sqlite.query("SELECT recordType, ancestorHashesJson FROM sync_tombstones").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("bug", cursor.getString(0))
            assertEquals("[]", cursor.getString(1))
        }
        sqlite.query("SELECT recordType, remoteAncestorHashesJson FROM sync_conflicts").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("category", cursor.getString(0))
            assertEquals("[]", cursor.getString(1))
        }
        helper.close()
        context.deleteDatabase(name)
    }

    @Test fun undeliveredExportDoesNotMakeIndependentEditsOverwriteEachOther() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        // A edits and exports, but the package is never delivered to B. Export alone must not
        // make A's edit look like a shared version: B's later independent edit has to conflict
        // with it instead of silently overwriting it (in either direction).
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A unsynchronized"), category.name)
        val undelivered = a.sync.exportPackage(USER)
        val envelope = undelivered.records.single { it.recordId == feature.id }
        assertNull(envelope.baseHash)
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B independent"), category.name)
        val summary = b.exportTo(a)
        assertEquals(0, summary.updates)
        assertEquals(1, summary.conflictsCreated)
        assertEquals("A unsynchronized", a.dao.feature(feature.id)?.notes)
        assertTrue(a.sync.openConflicts(USER).single().remotePayloadJson!!.contains("B independent"))

        val second = a.addFeature(category, "Second")
        a.exportTo(b)
        b.store.save(b.dao.feature(second.id)!!.copy(notes = "B unsynchronized"), category.name)
        b.sync.exportPackage(USER) // undelivered
        a.store.save(a.dao.feature(second.id)!!.copy(notes = "A independent"), category.name)
        val mirror = a.exportTo(b)
        assertEquals(0, mirror.updates)
        assertEquals(1, mirror.conflictsCreated)
        assertEquals("B unsynchronized", b.dao.feature(second.id)?.notes)
    }

    @Test fun deletionAfterUnsynchronizedEditKeepsGenuineCommonBase() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        val syncedHash = syncContentHash(canonicalPayloadJson(SYNC_FEATURE, a.dao.feature(feature.id)!!))
        // A edits without syncing, then deletes. The tombstone must not claim the unsynchronized
        // edit as the common base: its base stays unset and its previous hash is the last
        // synchronized version.
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A unsynchronized edit"), category.name)
        val editedHash = syncContentHash(canonicalPayloadJson(SYNC_FEATURE, a.dao.feature(feature.id)!!))
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val pkg = a.sync.exportPackage(USER)
        val tombstone = pkg.tombstones.single { it.recordId == feature.id }
        assertEquals(editedHash, tombstone.contentHash)
        assertFalse(editedHash == tombstone.baseHash)
        assertEquals(syncedHash, tombstone.previousHash)
        // B never edited the record, so the deletion applies cleanly.
        val summary = b.sync.importPackage(pkg, USER)
        assertEquals(1, summary.deletions)
        assertNull(b.dao.feature(feature.id))

        // Same shape, but B edited independently: delete-versus-edit must conflict, not delete.
        val second = a.addFeature(category, "Second")
        a.exportTo(b)
        a.store.save(a.dao.feature(second.id)!!.copy(notes = "A edit"), category.name)
        a.store.delete(listOf(a.dao.feature(second.id)!!))
        b.store.save(b.dao.feature(second.id)!!.copy(notes = "B edit"), category.name)
        val conflicted = a.exportTo(b)
        assertEquals(0, conflicted.deletions)
        assertEquals(1, conflicted.conflictsCreated)
        assertEquals("B edit", b.dao.feature(second.id)?.notes)
    }

    @Test fun previewDoesNotMutateWorkspaceOrSyncMetadata() = runBlocking {
        val (feature, _) = a.syncedFeature()
        a.exportTo(b)
        // A record with no sync metadata (inserted bypassing the recorder) previously triggered
        // a metadata-repair write during preview. Preview must now be purely read-only.
        val orphan = Feature(userId = USER, repoId = REPO, categoryId = feature.categoryId, title = "No meta yet")
        b.dao.saveFeatures(listOf(orphan))
        val pkg = a.sync.exportPackage(USER)
        val before = b.snapshot()
        b.sync.preview(pkg, USER)
        assertEquals(before, b.snapshot())
        // Failed previews must not mutate anything either.
        assertThrows(SyncRejectException::class.java) { runBlocking { b.sync.previewJson("{not json", USER) } }
        assertEquals(before, b.snapshot())
        assertThrows(SyncRejectException::class.java) { runBlocking { b.sync.preview(pkg.copy(gitHubUserId = 11), USER) } }
        assertEquals(before, b.snapshot())
    }

    @Test fun confirmationReplansAgainstCurrentStateInsteadOfTrustingStalePreview() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A update"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals(1, plan.updates.size)
        // B edits the same record after previewing but before confirming. Confirmation must
        // re-plan against current state and surface a conflict, not apply the stale update.
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B intervening edit"), category.name)
        val summary = b.sync.importPackage(pkg, USER)
        assertEquals(0, summary.updates)
        assertEquals(1, summary.conflictsCreated)
        assertEquals("B intervening edit", b.dao.feature(feature.id)?.notes)
    }

    @Test fun boundedHistoryPrunesOldBaseButUnknownVersionsAndTombstonesStayConservative() = runBlocking {
        val (feature, category) = a.syncedFeature()
        val v0 = a.sync.exportLegacyPackage(USER)
        val v0Hash = syncContentHash(canonicalPayloadJson(SYNC_FEATURE, feature))
        b.sync.importPackage(v0, USER)
        // A successful identical import establishes V0 as an actual common base on A.
        a.sync.importPackage(b.sync.exportLegacyPackage(USER), USER)
        assertEquals(v0Hash, a.db.syncDao().meta(SYNC_FEATURE, feature.id)?.baseHash)

        var v1: SyncPackage? = null
        repeat(SYNC_MAX_ANCESTORS_PER_RECORD + 1) { index ->
            val current = a.dao.feature(feature.id)!!
            a.store.save(current.copy(notes = "A version ${index + 1}"), category.name)
            if (index == 0) v1 = a.sync.exportLegacyPackage(USER)
        }
        val v129 = a.sync.exportLegacyPackage(USER)
        val v129Envelope = v129.records.single { it.recordId == feature.id }
        assertEquals(SYNC_MAX_ANCESTORS_PER_RECORD, v129Envelope.ancestorHashes.size)
        assertEquals(v0Hash, v129Envelope.baseHash)
        assertTrue(v0Hash !in v129Envelope.ancestorHashes)
        // exportLegacyPackage calls the real codec validation; reaching here proves the full
        // package, including the pruned-but-valid base, passes the production validator.

        // B changed independently from V0. A's full history cannot prove which side descends
        // from the old base, so import must preserve B's data in a conflict, never overwrite it.
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B independent"), category.name)
        val bResult = b.sync.importPackage(v129, USER)
        assertEquals(0, bResult.updates)
        assertEquals(1, bResult.conflictsCreated)
        assertEquals("B independent", b.dao.feature(feature.id)?.notes)

        // C imports V129, then the oldest retained ancestor V1: it is recognized and skipped.
        val c = newDevice("c", "device-c", Credential("ghu_cccccccccccccccccccccccccccccccccccc", AuthMethod.DEVICE, "Iv23fixture"))
        c.sync.importPackage(v129, USER)
        val retainedResult = c.sync.importPackage(v1!!.copy(packageId = uuid()), USER)
        assertEquals(0, retainedResult.updates)
        assertEquals(0, retainedResult.conflictsCreated)
        assertEquals("A version ${SYNC_MAX_ANCESTORS_PER_RECORD + 1}", c.dao.feature(feature.id)?.notes)

        // V0 is now outside C's retained window. It is not guessed to be an ancestor: it raises
        // a conflict and cannot replace V129 with the old payload.
        val prunedResult = c.sync.importPackage(v0.copy(packageId = uuid()), USER)
        assertEquals(0, prunedResult.updates)
        assertEquals(0, prunedResult.additions)
        assertEquals(1, prunedResult.conflictsCreated)
        assertEquals("A version ${SYNC_MAX_ANCESTORS_PER_RECORD + 1}", c.dao.feature(feature.id)?.notes)

        // Immediate predecessor is still enough to fast-forward after the pruning boundary.
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A version 130"), category.name)
        val v130 = a.sync.exportLegacyPackage(USER)
        assertEquals(1, c.sync.importPackage(v130, USER).updates)
        assertEquals("A version 130", c.dao.feature(feature.id)?.notes)

        // The deletion carries the same bounded lineage and the old base remains separately
        // present. An independent edit is not in that ancestry and therefore conflicts.
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val deletion = a.sync.exportLegacyPackage(USER)
        val tomb = deletion.tombstones.single { it.recordId == feature.id }
        assertEquals(v0Hash, tomb.baseHash)
        assertEquals(SYNC_MAX_ANCESTORS_PER_RECORD, tomb.ancestorHashes.size)
        assertTrue(v0Hash !in tomb.ancestorHashes)
        val d = newDevice("d", "device-d", Credential("ghu_dddddddddddddddddddddddddddddddddddd", AuthMethod.DEVICE, "Iv23fixture"))
        d.sync.importPackage(v0, USER)
        d.store.save(d.dao.feature(feature.id)!!.copy(notes = "D independent"), category.name)
        val deleteConflict = d.sync.importPackage(deletion, USER)
        assertEquals(0, deleteConflict.deletions)
        assertEquals(1, deleteConflict.conflictsCreated)
        assertEquals("D independent", d.dao.feature(feature.id)?.notes)
    }

    @Test fun delayedAncestorPackagesOlderThanImmediatePredecessorDoNotOverwriteOrConflict() = runBlocking {
        val (feature, category) = a.syncedFeature()
        val v0 = a.sync.exportPackage(USER)
        b.sync.importPackage(v0, USER)

        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "v1"), category.name)
        val v1 = a.sync.exportPackage(USER) // delayed in transit
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "v2"), category.name)
        val v2 = a.sync.exportPackage(USER)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "v3"), category.name)
        val v3 = a.sync.exportPackage(USER)

        val c = newDevice("c", "device-c", Credential("ghu_cccccccccccccccccccccccccccccccccccc", AuthMethod.DEVICE, "Iv23fixture"))
        c.sync.importPackage(v2, USER)
        val delayedV0AtV2 = c.sync.importPackage(v0.copy(packageId = uuid()), USER)
        assertEquals(0, delayedV0AtV2.conflictsCreated)
        assertEquals("v2", c.dao.feature(feature.id)?.notes)

        b.sync.importPackage(v3, USER)
        assertEquals("v3", b.dao.feature(feature.id)?.notes)
        for (old in listOf(v0, v1)) {
            val summary = b.sync.importPackage(old, USER)
            assertEquals("delayed ancestor must not update", 0, summary.updates)
            assertEquals("delayed ancestor must not create a false conflict", 0, summary.conflictsCreated)
            assertEquals("v3", b.dao.feature(feature.id)?.notes)
        }
        // A fresh package with a new package ID exercises merge idempotence, not only package-ID
        // duplicate detection.
        val oldAgain = v0.copy(packageId = uuid())
        val repeated = b.sync.importPackage(oldAgain, USER)
        assertEquals(0, repeated.conflictsCreated)
        assertEquals("v3", b.dao.feature(feature.id)?.notes)
    }

    @Test fun delayedTombstoneRecognizesOldAncestorsAndDoesNotResurrect() = runBlocking {
        val (feature, category) = a.syncedFeature()
        val v0 = a.sync.exportPackage(USER)
        b.sync.importPackage(v0, USER)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "v1"), category.name)
        val v1 = a.sync.exportPackage(USER)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "v2"), category.name)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "v3"), category.name)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val deleted = a.sync.exportPackage(USER)
        assertEquals(1, b.sync.importPackage(deleted, USER).deletions)
        assertNull(b.dao.feature(feature.id))
        for (old in listOf(v0, v1)) {
            val result = b.sync.importPackage(old.copy(packageId = uuid()), USER)
            assertEquals(0, result.additions)
            assertEquals(0, result.conflictsCreated)
            assertNull("delayed ancestor must not resurrect a tombstoned record", b.dao.feature(feature.id))
        }
        // A separate device with an independent edit is not a known ancestor and must conflict.
        val c = newDevice("c", "device-c", Credential("ghu_cccccccccccccccccccccccccccccccccccc", AuthMethod.DEVICE, "Iv23fixture"))
        c.sync.importPackage(v0, USER)
        c.store.save(c.dao.feature(feature.id)!!.copy(notes = "independent"), category.name)
        val conflict = c.sync.importPackage(deleted, USER)
        assertEquals(0, conflict.deletions)
        assertEquals(1, conflict.conflictsCreated)
        assertEquals("independent", c.dao.feature(feature.id)?.notes)
    }

    @Test fun delayedTombstoneDeletesAProvenLiveAncestorAfterNewerPackageArrives() = runBlocking {
        val (feature, category) = a.syncedFeature()
        val v0 = a.sync.exportPackage(USER)
        b.sync.importPackage(v0, USER)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "v1"), category.name)
        a.sync.exportPackage(USER)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "v2"), category.name)
        val v2 = a.sync.exportPackage(USER)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "v3"), category.name)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val delayedDelete = a.sync.exportPackage(USER)

        assertEquals(1, b.sync.importPackage(v2, USER).updates)
        assertEquals("v2", b.dao.feature(feature.id)?.notes)
        val deleted = b.sync.importPackage(delayedDelete, USER)
        assertEquals(1, deleted.deletions)
        assertEquals(0, deleted.conflictsCreated)
        assertNull(b.dao.feature(feature.id))
    }

    @Test fun descendantsExchangeAcrossThreeDevicesAndLegacyPackagesRemainSafe() = runBlocking {
        val (feature, category) = a.syncedFeature()
        val v0 = a.sync.exportPackage(USER)
        b.sync.importPackage(v0, USER)
        val c = newDevice("c", "device-c", Credential("ghu_cccccccccccccccccccccccccccccccccccc", AuthMethod.DEVICE, "Iv23fixture"))
        c.sync.importPackage(v0, USER)

        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A1"), category.name)
        val a1 = a.sync.exportPackage(USER)
        b.sync.importPackage(a1, USER)
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B2"), category.name)
        val b2 = b.sync.exportPackage(USER)
        assertEquals(1, a.sync.importPackage(b2, USER).updates)
        assertEquals(1, c.sync.importPackage(b2, USER).updates)
        assertEquals("B2", a.dao.feature(feature.id)?.notes)
        assertEquals("B2", c.dao.feature(feature.id)?.notes)

        // Convert a captured package to the supported schema-1 shape: it carries no retained
        // ancestry list, while the existing v1 immediate predecessor/base fields keep their old
        // semantics. The receiver's stored v0 lineage recognizes it as stale.
        val legacyRecord = v0.records.single { it.recordId == feature.id }.copy(
            schemaVersion = 1, ancestorHashes = emptyList())
        val legacy = v0.copy(packageId = uuid(), schemaVersion = 1, records = listOf(legacyRecord))
        val result = a.sync.importPackage(legacy, USER)
        assertEquals(0, result.conflictsCreated)
        assertEquals("B2", a.dao.feature(feature.id)?.notes)
        assertEquals(0, a.sync.importPackage(b2.copy(packageId = uuid()), USER).conflictsCreated)
        assertEquals("B2", a.dao.feature(feature.id)?.notes)
    }

    @Test fun delayedOlderPackageDoesNotOverwriteNewerVersion() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "v1"), category.name)
        val older = a.sync.exportPackage(USER) // delayed in transit
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "v2"), category.name)
        val newer = a.sync.exportPackage(USER)
        b.sync.importPackage(newer, USER)
        assertEquals("v2", b.dao.feature(feature.id)?.notes)
        val summary = b.sync.importPackage(older, USER)
        assertEquals(0, summary.updates)
        assertEquals(0, summary.conflictsCreated)
        assertEquals("v2", b.dao.feature(feature.id)?.notes)
    }

    @Test fun derivedLinksAreRebuiltOnImportInBothDirections() = runBlocking {
        val category = a.addCategory()
        val simple = a.addFeature(category, "Simple")
        val feature = a.addFeature(category, "Linked", linkedSimpleId = simple.id)
        a.store.save(a.dao.feature(feature.id)!!.copy(githubUrl = "https://github.com/team/test/issues/7"), category.name)
        a.addBug("Crash", linkedItemId = feature.id, issueId = 4242, issueNumber = 7)
        a.exportTo(b)
        suspend fun linkSet(device: Device): Set<Triple<String, String, String>> =
            device.db.syncDao().links(USER).map { Triple(it.sourceId, it.target, it.relationship) }.toSet()
        assertTrue(linkSet(b).isNotEmpty())
        assertEquals(linkSet(a), linkSet(b))
        // Reverse direction: B changes a link-bearing field and A derives the same rows.
        b.store.save(b.dao.feature(simple.id)!!.copy(githubUrl = "https://github.com/team/test/issues/8"), category.name)
        b.exportTo(a)
        assertEquals(linkSet(a), linkSet(b))
        assertTrue(linkSet(a).any { it.second == "https://github.com/team/test/issues/8" })
    }

    @Test fun legacyImportOfEventTrackedRecordIsPreviewBlockedAndRetryable() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        SyncEventRecorder(b.db).local(setOf(USER)) {
            b.store.save(b.dao.feature(feature.id)!!.copy(notes = "local recorded"), category.name)
        }
        val local = b.dao.feature(feature.id)!!
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val heads = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
        val oldHead = heads.single()
        val oldParents = b.db.syncEventDao().parents(oldHead.eventId).map { it.parentEventId }.sorted()
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "imported legacy"), category.name)
        val pkg = a.sync.exportLegacyPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        // The temporary guard is gone: preview is not blocked, and because both sides
        // changed the schema-2 planner records a conflict instead of refusing the file.
        assertTrue(plan.problems.isEmpty())
        assertTrue(plan.conflicts.any { it.recordType == SYNC_FEATURE && it.recordId == feature.id })
        assertTrue(plan.warnings.any { it.contains("start new history") })
        assertEquals(local, b.dao.feature(feature.id))
        val result = b.sync.importPackage(pkg, USER, plan)
        assertFalse(result.blocked)
        assertEquals(1, result.conflictsCreated)
        assertEquals(local, b.dao.feature(feature.id))
        // Resolving a conflict changes no canonical row: the old head survives with its
        // parents untouched, the seal still names it, and the import is recorded as applied.
        assertEquals(oldHead.eventId, b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId).single().eventId)
        assertEquals(oldParents, b.db.syncEventDao().parents(oldHead.eventId).map { it.parentEventId }.sorted())
        val seal = b.db.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!
        assertEquals(claim.logicalId, seal.logicalId)
        assertEquals(oldHead.eventId, seal.eventId)
        assertNotNull(b.db.syncDao().importById(pkg.packageId))
        assertTrue(b.sync.importPackage(pkg, USER).duplicatePackage)
    }

    @Test fun equalLegacyContentDoesNotEstablishEventAncestry() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        SyncEventRecorder(b.db).local(setOf(USER)) {
            b.store.save(b.dao.feature(feature.id)!!.copy(notes = "recorded"), category.name)
        }
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
            .map { it.eventId }.sorted()
        val sealBefore = b.db.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!.eventId
        val sameContent = b.sync.exportLegacyPackage(USER)
        val plan = b.sync.preview(sameContent, USER)
        // Equal content is not blocked: the planner skips it as identical and no history
        // question arises, so the import applies as a recorded no-op.
        assertTrue(plan.problems.isEmpty())
        assertTrue(plan.skipped.any { it.recordType == SYNC_FEATURE && it.recordId == feature.id && it.reason == "identical" })
        val result = b.sync.importPackage(sameContent, USER, plan)
        assertFalse(result.blocked)
        assertEquals(0, result.updates)
        assertEquals(0, result.conflictsCreated)
        // No new event, no head movement, and the seal still names the local edit's child.
        assertEquals(headsBefore, b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
            .map { it.eventId }.sorted())
        assertEquals(sealBefore, b.db.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!.eventId)
        assertNotNull(b.db.syncDao().importById(sameContent.packageId))
    }

    @Test fun unrelatedLegacyRecordCanStillImportWhenAnotherRecordHasEventHistory() = runBlocking {
        val category = b.addCategory("Tracked")
        SyncEventRecorder(b.db).local(setOf(USER)) { b.store.rename(category, "Recorded") }
        val other = a.addCategory("Other repository", repoId = REPO2)
        val complete = a.sync.exportPackage(USER)
        val pkg = complete.copy(records = complete.records.filter { it.recordId == other.id }, tombstones = emptyList())
        val result = b.sync.importPackage(pkg, USER)
        assertFalse(result.blocked)
        assertEquals(other.id, b.categoryById(other.id)!!.id)
    }

    @Test fun eventHistoryAppearingAfterPreviewInvalidatesConfirmation() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "incoming"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val preview = b.sync.preview(pkg, USER)
        assertTrue(preview.problems.isEmpty())
        val featureKey = "$REPO:$SYNC_FEATURE:${feature.id}"
        // The workspace was already imported, so the feature's seal is that import's
        // boundary — a non-baseline event — and the preview token mirrors it exactly.
        // Read it before the local change below moves the seal.
        val sealAtPreview = b.db.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!.eventId
        assertNotNull("seal exists at preview", sealAtPreview)
        assertEquals(sealAtPreview, preview.previewToken[featureKey])
        SyncEventRecorder(b.db).local(setOf(USER)) {
            b.store.save(b.dao.feature(feature.id)!!.copy(notes = "recorded"), category.name)
        }
        val after = b.dao.feature(feature.id)
        try {
            b.sync.importPackage(pkg, USER, preview)
            throw AssertionError("A stale preview must not authorize an import")
        } catch (expected: SyncPreviewChangedException) {
            // The refusal is now token-based, not a guard problem: the feature gained a
            // newer sealed event while the plan's counts stayed identical.
            assertTrue(expected.updatedPlan.problems.isEmpty())
            assertNotEquals(preview.previewToken[featureKey], expected.updatedPlan.previewToken[featureKey])
            assertNotNull(expected.updatedPlan.previewToken[featureKey])
        }
        assertEquals(after, b.dao.feature(feature.id))
        assertNull(b.db.syncDao().importById(pkg.packageId))
    }

    @Test fun trackedLegacyConflictCanKeepLocalButCannotApplyUnrecordedRemote() = runBlocking {
        val category = b.addCategory("Before")
        SyncEventRecorder(b.db).local(setOf(USER)) { b.store.rename(category, "Local") }
        val local = b.categoryById(category.id)!!
        val remote = local.copy(name = "Remote", nameKey = "Add:remote")
        val meta = b.db.syncDao().meta(SYNC_CATEGORY, category.id)!!
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, category.id).single()
        val heads = b.db.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
        val oldHead = heads.single()
        val oldParents = b.db.syncEventDao().parents(oldHead.eventId).map { it.parentEventId }.sorted()
        fun conflict(id: String, key: String, localState: Category) = SyncConflict(
            id = id, conflictKey = key, recordType = SYNC_CATEGORY,
            recordId = category.id, userId = USER, repoId = REPO,
            localPayloadJson = canonicalPayloadJson(SYNC_CATEGORY, localState), localRevision = meta.revision,
            localModifiedAt = meta.modifiedAt, localOriginDeviceId = meta.originDeviceId, localDeleted = false,
            remotePayloadJson = canonicalPayloadJson(SYNC_CATEGORY, remote), remoteRevision = 4,
            remoteModifiedAt = 10, remoteOriginDeviceId = "legacy-device", remoteDeleted = false,
            status = SyncConflict.OPEN, resolution = null, createdAt = 10, resolvedAt = null)
        b.db.syncDao().saveConflict(conflict("event-protected-conflict", "event-protected-key", local))
        // Accepting the unrecorded remote now applies it: a child of the local seal, with the
        // schema-2 payload kept in sync_conflicts and the old head still a head.
        b.sync.resolveConflict("event-protected-conflict", keepLocal = false)
        assertEquals("Remote", b.categoryById(category.id)!!.name)
        val child = b.db.syncEventDao().alignment(USER, REPO, SYNC_CATEGORY, category.id)!!.eventId!!
        assertNotEquals(oldHead.eventId, child)
        val headsAfterAccept = b.db.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
            .map { it.eventId }.sorted()
        assertEquals((heads.map { it.eventId } + child).sorted(), headsAfterAccept)
        // PE6: a conflict-accepted boundary claims no parents; the old head survives as a
        // co-head instead of becoming a parent edge.
        assertTrue("boundary is parentless", b.db.syncEventDao().parents(child).isEmpty())
        assertEquals(oldParents, b.db.syncEventDao().parents(oldHead.eventId).map { it.parentEventId }.sorted())
        assertEquals(child, b.db.syncEventDao().alignment(USER, REPO, SYNC_CATEGORY, category.id)!!.eventId)
        assertEquals(SyncConflict.ACCEPTED_REMOTE, b.db.syncDao().conflict("event-protected-conflict")!!.resolution)
        assertTrue(b.db.syncDao().conflict("event-protected-conflict")!!.remotePayloadJson!!
            .contains("Remote"))
        // Keeping local in a fresh conflict records the choice without any history change:
        // no new event, no head movement, the seal untouched, both payloads retained.
        val meta2 = b.db.syncDao().meta(SYNC_CATEGORY, category.id)!!
        val kept = conflict("event-kept-conflict", "event-kept-key", b.categoryById(category.id)!!)
            .copy(localRevision = meta2.revision, localModifiedAt = meta2.modifiedAt,
                localOriginDeviceId = meta2.originDeviceId)
        b.db.syncDao().saveConflict(kept)
        b.sync.resolveConflict("event-kept-conflict", keepLocal = true)
        assertEquals("Remote", b.categoryById(category.id)!!.name)
        assertEquals(headsAfterAccept, b.db.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
            .map { it.eventId }.sorted())
        assertEquals(child, b.db.syncEventDao().alignment(USER, REPO, SYNC_CATEGORY, category.id)!!.eventId)
        assertEquals(SyncConflict.KEPT_LOCAL, b.db.syncDao().conflict("event-kept-conflict")!!.resolution)
        assertTrue(b.db.syncDao().conflict("event-kept-conflict")!!.remotePayloadJson!!
            .contains("Remote"))
    }

    @Test fun protectedEventHistoryStillBlocksLegacyImportAfterDatabaseReopen() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        SyncEventRecorder(b.db).local(setOf(USER)) {
            b.store.save(b.dao.feature(feature.id)!!.copy(notes = "persisted local"), category.name)
        }
        val saved = b.dao.feature(feature.id)!!
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val heads = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "remote"), category.name)
        val pkg = a.sync.exportLegacyPackage(USER)
        b.db.close()
        val reopened = Room.databaseBuilder(context, TrackerDatabase::class.java, "sync-test-${b.label}.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8).build()
        try {
            val service = DeviceSyncService(reopened)
            val plan = service.preview(pkg, USER)
            // After reopen the guard is gone too: preview is clean and the import applies
            // as a conflict, leaving the reopened workspace's projection and history intact.
            assertTrue(plan.problems.isEmpty())
            assertTrue(plan.conflicts.any { it.recordType == SYNC_FEATURE && it.recordId == feature.id })
            val result = service.importPackage(pkg, USER, plan)
            assertFalse(result.blocked)
            assertEquals(1, result.conflictsCreated)
            assertEquals(saved, reopened.dao().feature(feature.id))
            assertEquals(heads, reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId))
            assertEquals(heads.single().eventId,
                reopened.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!.eventId)
            assertNotNull(reopened.syncDao().importById(pkg.packageId))
        } finally { reopened.close() }
    }

    @Test fun legacyBugIdentityRemapCannotOverwriteEventTrackedProjection() = runBlocking {
        val local = b.addBug("Local bug", issueId = 4242, issueNumber = 7)
        SyncEventRecorder(b.db).local(setOf(USER)) {
            b.store.saveBug(b.dao.bug(local.id)!!.copy(notes = "recorded notes"))
        }
        val before = b.dao.bug(local.id)!!
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_BUG, local.id).single()
        val heads = b.db.syncEventDao().heads(USER, REPO, SYNC_BUG, claim.logicalId)
        val oldHead = heads.single()
        val foreign = a.addBug("Foreign bug", issueId = 4242, issueNumber = 7)
        assertTrue(local.id != foreign.id)
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        // The remap targets the local bug: the planner records the conflict against the
        // local ID, never as an addition under the foreign ID.
        assertTrue(plan.problems.isEmpty())
        assertTrue(plan.conflicts.any { it.recordType == SYNC_BUG && it.recordId == local.id })
        val result = b.sync.importPackage(pkg, USER, plan)
        assertFalse(result.blocked)
        assertEquals(1, result.conflictsCreated)
        assertEquals(before, b.dao.bug(local.id))
        assertNull(b.dao.bug(foreign.id))
        assertNotNull(b.db.syncDao().importById(pkg.packageId))
        // RM2/RM3: one source claim for the local bug, old head and seal untouched.
        assertEquals(1, b.db.syncEventDao().sources(USER, REPO, SYNC_BUG, local.id).size)
        assertEquals(oldHead.eventId, b.db.syncEventDao().heads(USER, REPO, SYNC_BUG, claim.logicalId).single().eventId)
        assertEquals(oldHead.eventId, b.db.syncEventDao().alignment(USER, REPO, SYNC_BUG, local.id)!!.eventId)
        val conflictRow = b.sync.openConflicts(USER).single { it.recordId == local.id }
        assertTrue(conflictRow.remotePayloadJson!!.contains("Foreign bug"))
    }

    @Test fun xToYToXBetweenPreviewAndConfirmIsStillRefused() = runBlocking {
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "incoming"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val preview = b.sync.preview(pkg, USER)
        assertEquals(1, preview.updates.size)
        val key = "$REPO:$SYNC_FEATURE:${feature.id}"
        val sealAtPreview = b.db.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!.eventId
        assertNotNull("seal exists at preview", sealAtPreview)
        assertEquals(sealAtPreview, preview.previewToken[key])
        // X -> Y -> X leaves the content byte-identical to the previewed state, so only the
        // seal token can tell that this record gained history in between.
        val original = b.dao.feature(feature.id)!!.notes
        SyncEventRecorder(b.db).local(setOf(USER)) {
            b.store.save(b.dao.feature(feature.id)!!.copy(notes = "temporary"), category.name)
            b.store.save(b.dao.feature(feature.id)!!.copy(notes = original), category.name)
        }
        assertThrows(SyncPreviewChangedException::class.java) {
            runBlocking { b.sync.importPackage(pkg, USER, preview) }
        }
        assertEquals(original, b.dao.feature(feature.id)!!.notes)
        assertNull(b.db.syncDao().importById(pkg.packageId))
    }

    @Test fun baselineBetweenPreviewAndRetryDoesNotRefuseTheConfirmedImport() = runBlocking {
        val category = CategoryPayload(uuid(), USER, REPO, "Timers", "Add:timers", ADD, 1, 1_000)
        val feature = FeaturePayload(uuid(), USER, REPO, "Orphan", ADD, "missing-category", "", "Simple",
            "Idea", "Medium", "", "", "", "", "", "", "", "", "", null, "Medium", "", "", false,
            1, 1_000, 1_000, "Local only")
        fun envelope(type: String, id: String, json: String) = SyncEnvelope(1, type, id, USER, REPO, 1, 0,
            null, syncContentHash(json), 1_000, "device-x", payload = payloadJsonOf(type, json))
        val pkg = SyncPackage(SYNC_FORMAT, uuid(), 1, 1_000, "device-x", USER,
            listOf(SyncRepoRef(REPO, "team", "test")),
            listOf(envelope(SYNC_CATEGORY, category.id, categoryPayloadJson(category)),
                envelope(SYNC_FEATURE, feature.id, featurePayloadJson(feature))))
        val plan = b.sync.preview(pkg, USER)
        assertEquals(1, plan.problems.size)
        // A blocked import writes nothing at all — not even a baseline — so a snapshot taken
        // before it is byte-identical afterwards.
        val before = b.snapshot()
        assertTrue(b.sync.importPackage(pkg, USER, plan).blocked)
        assertEquals(before, b.snapshot())
        // A baseline taken by an unrelated local action between preview and retry must not
        // invalidate the confirmation: only non-baseline seals move the token.
        SyncEventRecorder(b.db).local(setOf(USER)) {
            b.dao.saveCategory(Category(userId = USER, repoId = REPO, name = "Local", nameKey = "Add:local"))
        }
        val retried = b.sync.importPackage(pkg, USER, plan)
        assertTrue(retried.blocked)
        assertNull(b.db.syncDao().importById(pkg.packageId))
        assertNull(b.categoryById(category.id))
    }

    @Test fun importedTombstoneForUnknownRecordCreatesADeletedBoundary() = runBlocking {
        // A record this device has never seen: only its tombstone arrives.
        val gone = CategoryPayload(uuid(), USER, REPO, "Gone", "Add:gone", ADD, 1, 1_000)
        fun tombstoneEnvelope() = SyncEnvelope(1, SYNC_CATEGORY, gone.id, USER, REPO, 1, 0,
            null, syncContentHash(categoryPayloadJson(gone)), 1_000, "device-x",
            deleted = true, payload = payloadJsonOf(SYNC_CATEGORY, categoryPayloadJson(gone)))
        val pkg = SyncPackage(SYNC_FORMAT, uuid(), 1, 1_000, "device-x", USER,
            listOf(SyncRepoRef(REPO, "team", "test")), emptyList(), listOf(tombstoneEnvelope()))
        val result = b.sync.importPackage(pkg, USER)
        assertEquals(1, result.deletions)
        val boundary = b.db.syncEventDao()
            .checkpoint(USER, REPO, SYNC_CATEGORY, gone.id, "import:${pkg.packageId}", b.sync.deviceId())
        assertNotNull("import boundary checkpoint", boundary)
        val event = b.db.syncEventDao().event(boundary!!.eventId)!!
        assertEquals("checkpoint", event.operation)
        assertTrue("boundary ancestry unknown", event.ancestryUnknown)
        val loaded = StoredWireEventCodec.load(event, b.db.syncEventDao().parents(event.eventId))
        assertTrue("boundary is deleted", loaded.deleted)
        // Heads are keyed by the record's logical identity, not its source ID.
        val logical = b.db.syncEventDao().alignment(USER, REPO, SYNC_CATEGORY, gone.id)!!.logicalId!!
        assertTrue("boundary is a head", boundary.eventId in b.db.syncEventDao()
            .heads(USER, REPO, SYNC_CATEGORY, logical).map { it.eventId })
        // PE6: a legacy boundary claims no parents.
        assertTrue("boundary is parentless", b.db.syncEventDao().parents(boundary.eventId).isEmpty())
        assertNotNull("import recorded", b.db.syncDao().importById(pkg.packageId))
    }

    @Test fun importedFeatureDeletionUnlinksDependentsInOneImport() = runBlocking {
        val category = a.addCategory()
        val doomed = a.addFeature(category, "Doomed")
        val linker = a.addBug("Linker", linkedItemId = doomed.id)
        a.exportTo(b)
        // A deletes the feature; TrackerStore unlinks A's bug in the same operation, so the
        // package carries the tombstone plus the bug's unlink update. B's bug is untouched,
        // so the planner sees the update as a descendant of B's copy and applies everything.
        a.store.delete(listOf(a.dao.feature(doomed.id)!!))
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertTrue("deletion planned", plan.deletions.any { it.canonicalId == doomed.id })
        assertTrue("no dependency problems: ${plan.problems}", plan.problems.isEmpty())
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(1, result.deletions)
        assertNull("feature deleted", b.dao.feature(doomed.id))
        // R1 (owner-authorized Stage 4 test change): applied keys are not recorded as import
        // boundaries under plan §5.7 — the coordinator trusts the stored incoming events and
        // only checks, per key, that the seal names an event whose payload matches the row.
        assertNull("applied key has no import checkpoint",
            b.db.syncEventDao().checkpoint(USER, REPO, SYNC_FEATURE, doomed.id, "import:${pkg.packageId}", b.sync.deviceId()))
        // The unlink write changed the bug row: §5.3/§5.4 fast-forward replaces the create
        // head with the incoming unlink event — a single head descended from the original
        // create event, not a second parentless boundary beside it.
        val bugClaim = b.db.syncEventDao().sources(USER, REPO, SYNC_BUG, linker.id).single()
        val bugHeads = b.db.syncEventDao().heads(USER, REPO, SYNC_BUG, bugClaim.logicalId)
        val bugSeal = b.db.syncEventDao().alignment(USER, REPO, SYNC_BUG, linker.id)!!.eventId
        assertNotNull("bug sealed", bugSeal)
        assertTrue("bug boundary is a head", bugSeal in bugHeads.map { it.eventId })
        assertEquals("fast-forward leaves one head", 1, bugHeads.size)
        val ancestors = ArrayDeque(
            b.db.syncEventDao().parents(bugHeads.single().eventId).map { it.parentEventId })
        val seen = mutableSetOf<String>()
        var reachedCreate = false
        while (!reachedCreate && ancestors.isNotEmpty()) {
            val id = ancestors.removeLast()
            if (!seen.add(id)) continue
            val event = b.db.syncEventDao().event(id) ?: break
            if (event.operation == "create") { reachedCreate = true; break }
            b.db.syncEventDao().parents(id).forEach { ancestors.addLast(it.parentEventId) }
        }
        assertTrue("incoming unlink descends from the original create", reachedCreate)
        assertNull("bug unlinked", b.dao.bug(linker.id)!!.linkedItemId)
        assertNotNull("import recorded", b.db.syncDao().importById(pkg.packageId))
    }

    @Test fun failureWhileSavingATombstoneLeavesNothingOrTheWholeImport() = runBlocking {
        val (feature, _) = a.syncedFeature()
        a.exportTo(b)
        // B never edited the feature, so the incoming tombstone is a plain deletion (not a
        // delete-edit conflict) and the import really reaches the tombstone insert. The
        // earlier exchange already baselined B's records; capture that sealed state.
        val sealBefore = b.db.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!
        val logical = sealBefore.logicalId!!
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, logical)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val pkg = a.sync.exportPackage(USER)
        val db = b.db.openHelper.writableDatabase
        db.execSQL("CREATE TRIGGER fail_tombstone BEFORE INSERT ON sync_tombstones BEGIN SELECT RAISE(ABORT, 'injected'); END")
        try {
            assertThrows("tombstone insert must abort the import", Exception::class.java) {
                runBlocking { b.sync.importPackage(pkg, USER) }
            }
        } finally {
            db.execSQL("DROP TRIGGER IF EXISTS fail_tombstone")
        }
        // Nothing: the feature still exists, no tombstone, no import record, no boundary,
        // and the sealed history is byte-for-byte what it was before the attempt.
        assertNotNull("feature still exists", b.dao.feature(feature.id))
        assertNull("no tombstone", b.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        assertNull("no import record", b.db.syncDao().importById(pkg.packageId))
        assertEquals("seal unchanged", sealBefore,
            b.db.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id))
        assertEquals("heads unchanged", headsBefore,
            b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, logical))
        assertNull("no boundary", b.db.syncEventDao()
            .checkpoint(USER, REPO, SYNC_FEATURE, feature.id, "import:${pkg.packageId}", b.sync.deviceId()))
    }

    @Test fun failureDuringARemappedImportLeavesNothingOrTheWholeImport() = runBlocking {
        val local = b.addBug("Local bug", issueId = 4242, issueNumber = 7)
        SyncEventRecorder(b.db).local(setOf(USER)) {
            b.store.saveBug(b.dao.bug(local.id)!!.copy(notes = "recorded notes"))
        }
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_BUG, local.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_BUG, claim.logicalId)
        val foreign = a.addBug("Foreign bug", issueId = 4242, issueNumber = 7)
        val lateCategory = a.addCategory("Late")
        val pkg = a.sync.exportPackage(USER)
        val db = b.db.openHelper.writableDatabase
        db.execSQL("CREATE TRIGGER fail_conflict BEFORE INSERT ON sync_conflicts BEGIN SELECT RAISE(ABORT, 'injected'); END")
        try {
            assertThrows(Exception::class.java) { runBlocking { b.sync.importPackage(pkg, USER) } }
        } finally {
            db.execSQL("DROP TRIGGER IF EXISTS fail_conflict")
        }
        // Nothing: the independent category did not land, the remapped bug is untouched,
        // no conflict or import row exists, and history is unchanged.
        assertNull(b.categoryById(lateCategory.id))
        assertEquals("Local bug", b.dao.bug(local.id)!!.title)
        assertEquals("recorded notes", b.dao.bug(local.id)!!.notes)
        assertNull(b.dao.bug(foreign.id))
        assertTrue(b.sync.openConflicts(USER).isEmpty())
        assertNull(b.db.syncDao().importById(pkg.packageId))
        assertEquals(headsBefore, b.db.syncEventDao().heads(USER, REPO, SYNC_BUG, claim.logicalId))
        assertEquals(headsBefore.single().eventId,
            b.db.syncEventDao().alignment(USER, REPO, SYNC_BUG, local.id)!!.eventId)
    }

    @Test fun remappedImportIndexKeepsTheForeignSourceId() = runBlocking {
        val local = b.addCategory("Tracked")
        SyncEventRecorder(b.db).local(setOf(USER)) { b.store.rename(local, "Renamed") }
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, local.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
        val oldHead = headsBefore.single()
        // A legacy import that changes this record records on the local ID while the foreign
        // source ID stays in the boundary index (the import-side `|from:` suffix).
        val key = RecordKey(USER, REPO, SYNC_CATEGORY, local.id)
        SyncEventRecorder(b.db).legacy(setOf(USER), "import:foreign-package", mapOf(key to "foreign-category-id")) {
            b.store.rename(local, "Imported")
        }
        val boundaryId = b.db.syncEventDao().alignment(USER, REPO, SYNC_CATEGORY, local.id)!!.eventId!!
        assertNotEquals(oldHead.eventId, boundaryId)
        val boundary = b.db.syncEventDao()
            .checkpoint(USER, REPO, SYNC_CATEGORY, local.id, "import:foreign-package|from:foreign-category-id", b.sync.deviceId())
        assertNotNull(boundary)
        assertEquals(boundaryId, boundary!!.eventId)
        val headsAfter = b.db.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
            .map { it.eventId }.sorted()
        assertEquals((headsBefore.map { it.eventId } + boundaryId).sorted(), headsAfter)
        // PE6: an imported boundary claims no parents; the old head survives as a co-head.
        assertTrue("boundary is parentless", b.db.syncEventDao().parents(boundaryId).isEmpty())
        // RM2: still exactly one source claim for the local record.
        assertEquals(1, b.db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, local.id).size)
        assertEquals("Imported", b.categoryById(local.id)!!.name)
    }

    // ---------------------------------------------------------------- Stage 4 P4
    // Event-path import (EV1–EV10) and preview binding (PB1–PB4). Every test below takes
    // the §5.1 gate (records and graph agree) unless it says otherwise.

    @Test fun eventPathReimportOfUnchangedWorkspaceSkipsEverything() = runBlocking {
        val category = a.addCategory()
        a.addFeature(category, "Timer presets")
        a.exportTo(b)
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals("no changes planned", 0,
            plan.additions.size + plan.updates.size + plan.deletions.size +
                plan.tombstoneStores.size + plan.conflicts.size)
        assertEquals("both records identical", 2, plan.skipped.size)
        assertTrue("identical skips: ${plan.skipped.map { it.reason }}",
            plan.skipped.all { it.reason == "identical" })
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(0, result.additions + result.updates + result.deletions + result.conflictsCreated)
        assertEquals(2, result.skipped)
        assertNotNull("import recorded", b.db.syncDao().importById(pkg.packageId))
        // §5.7: skipped keys record no boundaries either.
        assertNull(b.db.syncEventDao().checkpoint(
            USER, REPO, SYNC_CATEGORY, category.id, "import:${pkg.packageId}", b.sync.deviceId()))
    }

    @Test fun eventImportAppliesFreshRecordsWithTheirFullAncestry() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Timer presets", notes = "original")
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "edited on A"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals(2, plan.additions.size)
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(2, result.additions)
        assertEquals("edited on A", b.dao.feature(feature.id)!!.notes)
        // The whole chain arrives: one frontier head descending from the original create.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val heads = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
        assertEquals("one frontier head", 1, heads.size)
        assertEquals(heads.single().eventId, b.db.syncEventDao()
            .alignment(USER, REPO, SYNC_FEATURE, feature.id)!!.eventId)
        val ancestors = ArrayDeque(
            b.db.syncEventDao().parents(heads.single().eventId).map { it.parentEventId })
        val seen = mutableSetOf<String>()
        var reachedCreate = false
        while (!reachedCreate && ancestors.isNotEmpty()) {
            val id = ancestors.removeLast()
            if (!seen.add(id)) continue
            val event = b.db.syncEventDao().event(id) ?: break
            if (event.operation == "create") { reachedCreate = true; break }
            b.db.syncEventDao().parents(id).forEach { ancestors.addLast(it.parentEventId) }
        }
        assertTrue("create is in the ancestry", reachedCreate)
        // §5.7: applied keys carry no import boundary.
        assertNull(b.db.syncEventDao().checkpoint(
            USER, REPO, SYNC_FEATURE, feature.id, "import:${pkg.packageId}", b.sync.deviceId()))
        assertNotNull("import recorded", b.db.syncDao().importById(pkg.packageId))
    }

    @Test fun concurrentEditImportsAsEventConflictAndKeepsLocalRow() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Base", notes = "original")
        a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A version"), category.name)
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B version"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals(1, plan.conflicts.size)
        val conflict = plan.conflicts.single()
        assertTrue("event conflict key: ${conflict.conflictKey}",
            conflict.conflictKey.startsWith("event:"))
        assertEquals(SYNC_FEATURE, conflict.recordType)
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
            .map { it.eventId }.sorted()
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(1, result.conflictsCreated)
        assertEquals("B's edit survives", "B version", b.dao.feature(feature.id)!!.notes)
        assertEquals("frontier untouched", headsBefore,
            b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
                .map { it.eventId }.sorted())
        assertTrue("conflict recorded",
            b.sync.openConflicts(USER).any { it.conflictKey == conflict.conflictKey })
        assertNotNull("import recorded", b.db.syncDao().importById(pkg.packageId))
    }

    @Test fun fastForwardEditReplacesContentAndMovesOneHead() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Base", notes = "original")
        a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A v2"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals(1, plan.updates.size)
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(1, result.updates)
        assertEquals("A v2", b.dao.feature(feature.id)!!.notes)
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val heads = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
        assertEquals("one head after fast-forward", 1, heads.size)
        assertEquals(heads.single().eventId, b.db.syncEventDao()
            .alignment(USER, REPO, SYNC_FEATURE, feature.id)!!.eventId)
        assertNull("no import boundary", b.db.syncEventDao().checkpoint(
            USER, REPO, SYNC_FEATURE, feature.id, "import:${pkg.packageId}", b.sync.deviceId()))
    }

    @Test fun fastForwardDeletionStoresTombstoneAndMovesFrontier() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Doomed")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals(1, plan.deletions.size)
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(1, result.deletions)
        assertNull("feature deleted", b.dao.feature(feature.id))
        assertNotNull("tombstone stored", b.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val heads = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
        assertEquals("delete head is the frontier", 1, heads.size)
        assertEquals(heads.single().eventId, b.db.syncEventDao()
            .alignment(USER, REPO, SYNC_FEATURE, feature.id)!!.eventId)
        assertNull("no import boundary", b.db.syncEventDao().checkpoint(
            USER, REPO, SYNC_FEATURE, feature.id, "import:${pkg.packageId}", b.sync.deviceId()))
    }

    @Test fun earlierPackageArrivingAfterItsSuccessorSkipsAsKnownAncestor() = runBlocking {
        val category = a.addCategory("Timers")
        val first = a.sync.exportPackage(USER)
        a.store.rename(category, "Temporary")
        val second = a.sync.exportPackage(USER)
        b.sync.importPackage(second, USER)
        assertEquals("Temporary", b.db.syncDao().categoryById(category.id)!!.name)
        val plan = b.sync.preview(first, USER)
        assertEquals("one stale record", 1, plan.skipped.size)
        assertEquals("known-ancestor", plan.skipped.single().reason)
        val result = b.sync.importPackage(first, USER, plan)
        assertEquals(0, result.additions + result.updates + result.deletions + result.conflictsCreated)
        assertEquals("Temporary", b.db.syncDao().categoryById(category.id)!!.name)
        assertNull("stale skip writes no boundary", b.db.syncEventDao().checkpoint(
            USER, REPO, SYNC_CATEGORY, category.id, "import:${first.packageId}", b.sync.deviceId()))
        assertNotNull("import recorded", b.db.syncDao().importById(first.packageId))
    }

    @Test fun deletionOfNeverSharedRecordArrivesAsTombstone() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Gone before sharing")
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals(1, plan.tombstoneStores.size)
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(1, result.deletions)
        assertNull("no live row", b.dao.feature(feature.id))
        assertNotNull("tombstone stored", b.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val heads = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
        assertEquals("frontier is the delete head", 1, heads.size)
        assertEquals(heads.single().eventId, b.db.syncEventDao()
            .alignment(USER, REPO, SYNC_FEATURE, feature.id)!!.eventId)
        assertNull("no import boundary", b.db.syncEventDao().checkpoint(
            USER, REPO, SYNC_FEATURE, feature.id, "import:${pkg.packageId}", b.sync.deviceId()))
    }

    @Test fun legacyPackageWithoutGraphKeepsSchemaTwoBoundaryBehaviour() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Legacy only")
        val pkg = a.sync.exportLegacyPackage(USER)
        assertNull("legacy export carries no graph", pkg.eventGraph)
        val plan = b.sync.preview(pkg, USER)
        assertEquals(2, plan.additions.size)
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(2, result.additions)
        // The schema-2 path records its import boundary per applied key; the event path does not.
        assertNotNull(b.db.syncEventDao().checkpoint(
            USER, REPO, SYNC_FEATURE, feature.id, "import:${pkg.packageId}", b.sync.deviceId()))
        assertNotNull("import recorded", b.db.syncDao().importById(pkg.packageId))
    }

    @Test fun packageWhoseGraphDisagreesWithItsRecordsFallsBackToSchemaTwo() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Gate check")
        val full = a.sync.exportPackage(USER)
        val graph = full.eventGraph!!
        // Drop the feature source's heads: §5.1 says records and graph disagree, so the
        // event path must refuse to engage and the schema-2 planner keeps the file usable.
        val featureSource = WireSource(USER, REPO, SYNC_FEATURE, feature.id)
        val broken = full.copy(eventGraph = graph.copy(
            heads = graph.heads.filter { head ->
                graph.events.first { it.eventId == head.eventId }.source != featureSource
            }))
        SyncPackageCodec.validate(broken)
        val plan = b.sync.preview(broken, USER)
        assertEquals(2, plan.additions.size)
        b.sync.importPackage(broken, USER, plan)
        // A legacy import boundary proves the schema-2 path ran for the applied keys.
        assertNotNull(b.db.syncEventDao().checkpoint(
            USER, REPO, SYNC_FEATURE, feature.id, "import:${broken.packageId}", b.sync.deviceId()))
    }

    @Test fun deleteVersusEditBecomesEventConflictPreservingBothSides() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Contested", notes = "original")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B kept editing"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals(1, plan.conflicts.size)
        val conflict = plan.conflicts.single()
        assertTrue("incoming side is the deletion", conflict.remoteDeleted)
        assertFalse("local side is the edit", conflict.localDeleted)
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
            .map { it.eventId }.sorted()
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(1, result.conflictsCreated)
        assertNotNull("B's row survives", b.dao.feature(feature.id))
        assertEquals("B kept editing", b.dao.feature(feature.id)!!.notes)
        assertNull("no tombstone", b.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        assertEquals("frontier untouched", headsBefore,
            b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
                .map { it.eventId }.sorted())
        assertTrue(b.sync.openConflicts(USER).any { it.conflictKey == conflict.conflictKey })
    }

    @Test fun frontierChangeBetweenPreviewAndConfirmRefusesTheImport() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Base", notes = "original")
        a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A v2"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        // B gains local history for the same record between preview and confirmation.
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B local edit"), category.name)
        assertThrows(SyncPreviewChangedException::class.java) {
            runBlocking { b.sync.importPackage(pkg, USER, plan) }
        }
        assertEquals("B local edit", b.dao.feature(feature.id)!!.notes)
        assertNull("nothing imported", b.db.syncDao().importById(pkg.packageId))
    }

    @Test fun baselineBetweenPreviewAndConfirmKeepsAnEventPlanValid() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "original")
        val pkg = a.sync.exportPackage(USER)
        // B holds byte-identical rows that have never been sealed.
        b.dao.saveCategory(category)
        b.dao.saveFeatures(listOf(feature))
        val plan = b.sync.preview(pkg, USER)
        assertEquals("two token keys", 2, plan.previewToken.size)
        assertTrue("unsealed rows carry no tokens", plan.previewToken.values.all { it == null })
        assertTrue("equal content skips both records",
            plan.skipped.size == 2 && plan.additions.isEmpty() && plan.conflicts.isEmpty())
        // A baseline between preview and confirmation seals those rows with baseline
        // checkpoints: tokens stay null, frontiers stay empty, and the plans compare equal.
        SyncEventRecorder(b.db).local(setOf(USER)) {
            b.dao.saveCategory(Category(userId = USER, repoId = REPO, name = "Local", nameKey = "Add:local"))
        }
        val result = b.sync.importPackage(pkg, USER, plan)
        assertFalse("confirmed without refusal", result.blocked)
        assertEquals(2, result.skipped)
        assertNotNull("import recorded", b.db.syncDao().importById(pkg.packageId))
    }

    @Test fun duplicateEventPackageImportWritesNothingFurther() = runBlocking {
        val category = a.addCategory()
        a.addFeature(category, "Dup")
        val pkg = a.sync.exportPackage(USER)
        val first = b.sync.importPackage(pkg, USER)
        assertFalse(first.duplicatePackage)
        val before = b.snapshot()
        val plan = b.sync.preview(pkg, USER)
        assertTrue("preview sees the duplicate", plan.duplicatePackage)
        val second = b.sync.importPackage(pkg, USER, plan)
        assertTrue(second.duplicatePackage)
        assertEquals("nothing changed", before, b.snapshot())
    }

    @Test fun blockedEventPackageWritesNothingAtAll() = runBlocking {
        a.addCategory("Timers")
        b.addCategory("Timers")
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals("category name reuse is a problem", 1, plan.problems.size)
        val before = b.snapshot()
        assertTrue(b.sync.importPackage(pkg, USER, plan).blocked)
        assertEquals("blocked writes nothing", before, b.snapshot())
        assertNull("no import record", b.db.syncDao().importById(pkg.packageId))
    }

    // ------------------------------------------------- P5: CF1-CF12 (plan sections 5.5-5.6)
    // Event conflict resolution: real entry points, two or three Room databases, asserting
    // workspace rows, events, edges, frontier, seal, conflicts and the import record, then
    // reopening the database and asserting the persisted state again.

    /** The reviewed `(localHead, incomingHead)` pair encoded in an event conflict key. */
    private fun reviewedHeads(conflictKey: String): Pair<String, String> {
        assertTrue("event conflict key: $conflictKey", conflictKey.startsWith("event:"))
        val parts = conflictKey.removePrefix("event:").split(":")
        assertEquals("the key holds exactly the two reviewed heads", 2, parts.size)
        assertTrue("reviewed heads are non-empty", parts.none { it.isEmpty() })
        return parts[0] to parts[1]
    }

    private suspend fun frontierOf(db: TrackerDatabase, type: String, id: String): Set<String> {
        val dao = db.syncEventDao()
        val claim = dao.sources(USER, REPO, type, id).single()
        return dao.heads(USER, REPO, type, claim.logicalId).map { it.eventId }.toSet()
    }

    private suspend fun assertSealAt(db: TrackerDatabase, type: String, id: String, eventId: String) {
        val seal = db.syncEventDao().alignment(USER, REPO, type, id)!!
        assertEquals(eventId, seal.eventId)
        assertEquals(encodeExpectedHeads(setOf(eventId)), seal.expectedHeads)
        assertNull("the seal is not faulted", seal.reason)
    }

    /** Close the device's handle and reopen the same database file for persisted-state asserts. */
    private fun reopenDevice(label: String): TrackerDatabase {
        device(label).db.close()
        return Room.databaseBuilder(context, TrackerDatabase::class.java, "sync-test-$label.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
                MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
            .build()
    }

    /** The user-visible `notes` value inside a stored canonical payload, for content comparisons. */
    private fun notesIn(payloadJson: String?): String =
        Regex("\"notes\":\"([^\"]*)\"").find(payloadJson ?: "")
            ?.groupValues?.get(1) ?: error("payload has no notes: $payloadJson")

    /** The stored wire form of an event, which carries the deleted flag and payload state. */
    private suspend fun wireEvent(db: TrackerDatabase, eventId: String): WireEvent =
        StoredWireEventCodec.load(db.syncEventDao().event(eventId)!!, db.syncEventDao().parents(eventId))

    @Test fun cf1DeleteEditConflictCapturesReviewedHeadsOnBothDevices() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "base")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B edit"), category.name)
        a.exportTo(b)
        // B reviews A's deletion against its own edit head; the frontier must not move.
        val onB = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        assertTrue(onB.remoteDeleted)
        assertFalse(onB.localDeleted)
        assertEquals(SyncConflict.OPEN, onB.status)
        val (bLocal, bIncoming) = reviewedHeads(onB.conflictKey)
        assertEquals(setOf(bLocal), frontierOf(b.db, SYNC_FEATURE, feature.id))
        assertSealAt(b.db, SYNC_FEATURE, feature.id, bLocal)
        assertEquals("B edit", b.dao.feature(feature.id)!!.notes)
        assertNotNull("the reviewed incoming head is stored", b.db.syncEventDao().event(bIncoming))
        // The same divergence reaches A, which reviews B's edit against its own deletion.
        b.exportTo(a)
        val onA = a.sync.openConflicts(USER).single { it.recordId == feature.id }
        assertTrue(onA.localDeleted)
        assertFalse(onA.remoteDeleted)
        val (aLocal, aIncoming) = reviewedHeads(onA.conflictKey)
        assertEquals("each side's incoming head is the other's local head", bIncoming, aLocal)
        assertEquals(bLocal, aIncoming)
        assertNull("A's row is still deleted", a.dao.feature(feature.id))
        assertEquals(setOf(aLocal), frontierOf(a.db, SYNC_FEATURE, feature.id))
        assertSealAt(a.db, SYNC_FEATURE, feature.id, aLocal)
        // Reopen B: conflict, frontier, seal and import record all persist untouched.
        val reopened = reopenDevice("b")
        try {
            assertEquals(1, reopened.syncDao().conflictList(USER).size)
            assertEquals(SyncConflict.OPEN, reopened.syncDao().conflictList(USER).single().status)
            assertEquals(setOf(bLocal), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, bLocal)
            assertTrue(reopened.syncDao().imports(USER).isNotEmpty())
        } finally { reopened.close() }
    }

    @Test fun cf2KeepLocalLiveChoiceConvergesAfterIncomingDelete() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "base")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B edit"), category.name)
        val pkg = a.sync.exportPackage(USER)
        b.sync.importPackage(pkg, USER)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        val (localHead, incomingHead) = reviewedHeads(conflict.conflictKey)
        b.sync.resolveConflict(conflict.id, keepLocal = true)
        // The resolve event keeps the local payload and names exactly the reviewed pair.
        val resolveId = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        assertNotEquals("a fresh event is created", localHead, resolveId)
        val resolve = b.db.syncEventDao().event(resolveId)!!
        assertEquals("resolve", resolve.operation)
        assertEquals(2, b.db.syncEventDao().parents(resolveId).size)
        assertEquals(setOf(localHead, incomingHead),
            b.db.syncEventDao().parents(resolveId).map { it.parentEventId }.toSet())
        assertFalse("keep-live stays live", wireEvent(b.db, resolveId).deleted)
        assertTrue(resolve.payloadJson.contains("B edit"))
        assertSealAt(b.db, SYNC_FEATURE, feature.id, resolveId)
        assertEquals("B edit", b.dao.feature(feature.id)!!.notes)
        val resolved = b.db.syncDao().conflict(conflict.id)!!
        assertEquals(SyncConflict.RESOLVED, resolved.status)
        assertEquals(SyncConflict.KEPT_LOCAL, resolved.resolution)
        assertTrue("the losing deletion payload is preserved",
            resolved.remotePayloadJson!!.contains("base"))
        assertNotNull(b.db.syncDao().importById(pkg.packageId))
        // B's package converges on A: A's deletion head is a parent, so it fast-forwards.
        b.exportTo(a)
        assertEquals("B edit", a.dao.feature(feature.id)!!.notes)
        assertTrue(a.sync.openConflicts(USER).isEmpty())
        assertEquals(setOf(resolveId), frontierOf(a.db, SYNC_FEATURE, feature.id))
        assertSealAt(a.db, SYNC_FEATURE, feature.id, resolveId)
        // A's view flows back without reopening anything on B.
        a.exportTo(b)
        assertEquals("B edit", b.dao.feature(feature.id)!!.notes)
        assertTrue(b.sync.openConflicts(USER).isEmpty())
        assertEquals(setOf(resolveId), frontierOf(b.db, SYNC_FEATURE, feature.id))
        // Reopen B: frontier, seal, resolved conflict and import record persist.
        val reopened = reopenDevice("b")
        try {
            assertEquals(setOf(resolveId), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, resolveId)
            assertEquals(SyncConflict.RESOLVED, reopened.syncDao().conflict(conflict.id)!!.status)
            assertNotNull(reopened.syncDao().importById(pkg.packageId))
        } finally { reopened.close() }
    }

    @Test fun cf3KeepIncomingLiveChoiceRestoresLocalDeleteAndConverges() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "base")
        a.exportTo(b)
        b.store.delete(listOf(b.dao.feature(feature.id)!!))
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A edit"), category.name)
        val pkg = a.sync.exportPackage(USER)
        b.sync.importPackage(pkg, USER)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        assertTrue(conflict.localDeleted)
        assertFalse(conflict.remoteDeleted)
        val (localHead, incomingHead) = reviewedHeads(conflict.conflictKey)
        b.sync.resolveConflict(conflict.id, keepLocal = false)
        val resolveId = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val resolve = b.db.syncEventDao().event(resolveId)!!
        assertEquals("resolve", resolve.operation)
        assertEquals(setOf(localHead, incomingHead),
            b.db.syncEventDao().parents(resolveId).map { it.parentEventId }.toSet())
        assertFalse("keep-live restores the record", wireEvent(b.db, resolveId).deleted)
        assertEquals("A edit", b.dao.feature(feature.id)!!.notes)
        assertNull("the local tombstone is gone", b.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        assertSealAt(b.db, SYNC_FEATURE, feature.id, resolveId)
        val resolved = b.db.syncDao().conflict(conflict.id)!!
        assertEquals(SyncConflict.ACCEPTED_REMOTE, resolved.resolution)
        assertTrue("the losing deletion payload is preserved",
            resolved.localPayloadJson!!.contains("base"))
        // A already holds its own edit; the exchange only moves its frontier onto the resolve.
        b.exportTo(a)
        assertEquals("A edit", a.dao.feature(feature.id)!!.notes)
        assertTrue(a.sync.openConflicts(USER).isEmpty())
        assertEquals(setOf(resolveId), frontierOf(a.db, SYNC_FEATURE, feature.id))
        assertSealAt(a.db, SYNC_FEATURE, feature.id, resolveId)
        a.exportTo(b)
        assertEquals(setOf(resolveId), frontierOf(b.db, SYNC_FEATURE, feature.id))
        assertTrue(b.sync.openConflicts(USER).isEmpty())
        val reopened = reopenDevice("b")
        try {
            assertEquals("A edit", reopened.dao().feature(feature.id)!!.notes)
            assertNull(reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals(setOf(resolveId), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, resolveId)
            assertEquals(SyncConflict.RESOLVED, reopened.syncDao().conflict(conflict.id)!!.status)
        } finally { reopened.close() }
    }

    @Test fun cf4KeepLocalDeleteChoiceStaysDeletedAndConverges() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "base")
        a.exportTo(b)
        b.store.delete(listOf(b.dao.feature(feature.id)!!))
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A edit"), category.name)
        val pkg = a.sync.exportPackage(USER)
        b.sync.importPackage(pkg, USER)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        val (localHead, incomingHead) = reviewedHeads(conflict.conflictKey)
        b.sync.resolveConflict(conflict.id, keepLocal = true)
        val resolveId = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val resolve = b.db.syncEventDao().event(resolveId)!!
        assertEquals("resolve", resolve.operation)
        assertEquals(setOf(localHead, incomingHead),
            b.db.syncEventDao().parents(resolveId).map { it.parentEventId }.toSet())
        assertTrue("keep-delete stays deleted", wireEvent(b.db, resolveId).deleted)
        assertNull(b.dao.feature(feature.id))
        assertNotNull(b.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        assertSealAt(b.db, SYNC_FEATURE, feature.id, resolveId)
        val resolved = b.db.syncDao().conflict(conflict.id)!!
        assertEquals(SyncConflict.KEPT_LOCAL, resolved.resolution)
        assertTrue("the losing live payload is preserved",
            resolved.remotePayloadJson!!.contains("A edit"))
        // A's edit loses: the deletion fast-forwards onto A without a new conflict.
        b.exportTo(a)
        assertNull(a.dao.feature(feature.id))
        assertNotNull(a.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        assertTrue(a.sync.openConflicts(USER).isEmpty())
        assertEquals(setOf(resolveId), frontierOf(a.db, SYNC_FEATURE, feature.id))
        assertSealAt(a.db, SYNC_FEATURE, feature.id, resolveId)
        val reopened = reopenDevice("b")
        try {
            assertNull(reopened.dao().feature(feature.id))
            assertNotNull(reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals(setOf(resolveId), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, resolveId)
            assertEquals(SyncConflict.RESOLVED, reopened.syncDao().conflict(conflict.id)!!.status)
        } finally { reopened.close() }
    }

    @Test fun cf5KeepIncomingDeleteChoiceDeletesLocalEditAndConverges() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "base")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B edit"), category.name)
        val pkg = a.sync.exportPackage(USER)
        b.sync.importPackage(pkg, USER)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        val (localHead, incomingHead) = reviewedHeads(conflict.conflictKey)
        b.sync.resolveConflict(conflict.id, keepLocal = false)
        val resolveId = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val resolve = b.db.syncEventDao().event(resolveId)!!
        assertEquals("resolve", resolve.operation)
        assertEquals(setOf(localHead, incomingHead),
            b.db.syncEventDao().parents(resolveId).map { it.parentEventId }.toSet())
        assertTrue("the incoming deletion wins", wireEvent(b.db, resolveId).deleted)
        assertNull(b.dao.feature(feature.id))
        val tomb = b.db.syncDao().tombstone(SYNC_FEATURE, feature.id)!!
        assertTrue("the chosen deletion payload is applied", tomb.payloadJson.contains("base"))
        assertSealAt(b.db, SYNC_FEATURE, feature.id, resolveId)
        val resolved = b.db.syncDao().conflict(conflict.id)!!
        assertEquals(SyncConflict.ACCEPTED_REMOTE, resolved.resolution)
        assertTrue("the losing edit payload is preserved",
            resolved.localPayloadJson!!.contains("B edit"))
        // A held the deletion already; the exchange moves its frontier onto the resolve.
        b.exportTo(a)
        assertNull(a.dao.feature(feature.id))
        assertNotNull(a.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        assertTrue(a.sync.openConflicts(USER).isEmpty())
        assertEquals(setOf(resolveId), frontierOf(a.db, SYNC_FEATURE, feature.id))
        assertSealAt(a.db, SYNC_FEATURE, feature.id, resolveId)
        val reopened = reopenDevice("b")
        try {
            assertNull(reopened.dao().feature(feature.id))
            assertNotNull(reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals(setOf(resolveId), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, resolveId)
            assertEquals(SyncConflict.RESOLVED, reopened.syncDao().conflict(conflict.id)!!.status)
        } finally { reopened.close() }
    }

    @Test fun cf6ThreeDeviceConvergenceAfterResolveOnA() = runBlocking {
        val c = newDevice("c", "device-c", Credential("ghu_cccccccccccccccccccccccccccccccccccc", AuthMethod.DEVICE, "Iv23fixture"))
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "base")
        a.exportTo(b)
        a.exportTo(c)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B edit"), category.name)
        // A reviews B's edit against its own deletion and keeps the live edit.
        b.exportTo(a)
        val conflict = a.sync.openConflicts(USER).single { it.recordId == feature.id }
        assertTrue(conflict.localDeleted)
        val (localHead, incomingHead) = reviewedHeads(conflict.conflictKey)
        a.sync.resolveConflict(conflict.id, keepLocal = false)
        val resolveId = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        val resolve = a.db.syncEventDao().event(resolveId)!!
        assertEquals("resolve", resolve.operation)
        assertEquals(setOf(localHead, incomingHead),
            a.db.syncEventDao().parents(resolveId).map { it.parentEventId }.toSet())
        assertFalse(wireEvent(a.db, resolveId).deleted)
        assertEquals("B edit", a.dao.feature(feature.id)!!.notes)
        assertEquals(SyncConflict.ACCEPTED_REMOTE, a.db.syncDao().conflict(conflict.id)!!.resolution)
        // Both other devices converge on the resolve event without any conflict.
        a.exportTo(b)
        a.exportTo(c)
        for (peer in listOf(b, c)) {
            assertEquals("B edit", peer.dao.feature(feature.id)!!.notes)
            assertTrue(peer.sync.openConflicts(USER).isEmpty())
            assertEquals(setOf(resolveId), frontierOf(peer.db, SYNC_FEATURE, feature.id))
            assertSealAt(peer.db, SYNC_FEATURE, feature.id, resolveId)
        }
        assertSealAt(a.db, SYNC_FEATURE, feature.id, resolveId)
        // Reopen A and C: the converged row, frontier and seal persist.
        val reopenedA = reopenDevice("a")
        try {
            assertEquals("B edit", reopenedA.dao().feature(feature.id)!!.notes)
            assertEquals(setOf(resolveId), frontierOf(reopenedA, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedA, SYNC_FEATURE, feature.id, resolveId)
        } finally { reopenedA.close() }
        val reopenedC = reopenDevice("c")
        try {
            assertEquals("B edit", reopenedC.dao().feature(feature.id)!!.notes)
            assertEquals(setOf(resolveId), frontierOf(reopenedC, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedC, SYNC_FEATURE, feature.id, resolveId)
            assertTrue(reopenedC.syncDao().imports(USER).isNotEmpty())
        } finally { reopenedC.close() }
    }

    @Test fun cf7ResolveThenEditPropagatesAsAnOrdinaryChild() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "base")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B edit"), category.name)
        a.exportTo(b)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        b.sync.resolveConflict(conflict.id, keepLocal = true)
        val resolveId = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "after resolve"), category.name)
        val editHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        assertNotEquals(resolveId, editHead)
        val edit = b.db.syncEventDao().event(editHead)!!
        assertEquals("edit", edit.operation)
        assertEquals(listOf(resolveId), b.db.syncEventDao().parents(editHead).map { it.parentEventId })
        b.exportTo(a)
        assertEquals("after resolve", a.dao.feature(feature.id)!!.notes)
        assertTrue(a.sync.openConflicts(USER).isEmpty())
        assertEquals(setOf(editHead), frontierOf(a.db, SYNC_FEATURE, feature.id))
        assertSealAt(a.db, SYNC_FEATURE, feature.id, editHead)
        val reopened = reopenDevice("b")
        try {
            assertEquals("after resolve", reopened.dao().feature(feature.id)!!.notes)
            assertEquals(setOf(editHead), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, editHead)
        } finally { reopened.close() }
    }

    @Test fun cf8ResolveThenDeletePropagatesAsADeletion() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "base")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B edit"), category.name)
        a.exportTo(b)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        b.sync.resolveConflict(conflict.id, keepLocal = true)
        val resolveId = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        b.store.delete(listOf(b.dao.feature(feature.id)!!))
        val deleteHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val deletion = b.db.syncEventDao().event(deleteHead)!!
        assertEquals("delete", deletion.operation)
        assertTrue(wireEvent(b.db, deleteHead).deleted)
        assertEquals(listOf(resolveId), b.db.syncEventDao().parents(deleteHead).map { it.parentEventId })
        assertNull(b.dao.feature(feature.id))
        // A still holds the resolve event; the new deletion fast-forwards over it.
        b.exportTo(a)
        assertNull(a.dao.feature(feature.id))
        assertNotNull(a.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        assertTrue(a.sync.openConflicts(USER).isEmpty())
        assertEquals(setOf(deleteHead), frontierOf(a.db, SYNC_FEATURE, feature.id))
        assertSealAt(a.db, SYNC_FEATURE, feature.id, deleteHead)
        val reopened = reopenDevice("a")
        try {
            assertNull(reopened.dao().feature(feature.id))
            assertNotNull(reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals(setOf(deleteHead), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, deleteHead)
        } finally { reopened.close() }
    }

    @Test fun cf9StaleChoiceAfterLocalEditIsRefusedAndChangesNothing() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "base")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B edit"), category.name)
        a.exportTo(b)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        val (localHead, _) = reviewedHeads(conflict.conflictKey)
        assertEquals(setOf(localHead), frontierOf(b.db, SYNC_FEATURE, feature.id))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "newer local edit"), category.name)
        val afterEdit = frontierOf(b.db, SYNC_FEATURE, feature.id)
        assertNotEquals("the local edit moved the frontier", setOf(localHead), afterEdit)
        val result = runCatching { b.sync.resolveConflict(conflict.id, keepLocal = false) }
        assertTrue("a stale choice is refused", result.exceptionOrNull() is UserError)
        assertEquals("newer local edit", b.dao.feature(feature.id)!!.notes)
        assertEquals(SyncConflict.OPEN, b.db.syncDao().conflict(conflict.id)!!.status)
        // No resolve event exists and the frontier still holds only the post-edit head.
        assertEquals(afterEdit, frontierOf(b.db, SYNC_FEATURE, feature.id))
        assertTrue(afterEdit.none { b.db.syncEventDao().event(it)!!.operation == "resolve" })
        assertSealAt(b.db, SYNC_FEATURE, feature.id, afterEdit.single())
        val reopened = reopenDevice("b")
        try {
            assertEquals("newer local edit", reopened.dao().feature(feature.id)!!.notes)
            assertEquals(afterEdit, frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertEquals(SyncConflict.OPEN, reopened.syncDao().conflict(conflict.id)!!.status)
            assertTrue(reopened.syncDao().conflictList(USER).single().status == SyncConflict.OPEN)
        } finally { reopened.close() }
    }

    @Test fun cf10ReimportOfAResolvedConflictChangesNothing() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "base")
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B edit"), category.name)
        val pkg = a.sync.exportPackage(USER)
        b.sync.importPackage(pkg, USER)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        b.sync.resolveConflict(conflict.id, keepLocal = true)
        val resolveId = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val before = b.snapshot()
        val again = b.sync.importPackage(pkg, USER)
        assertTrue("the replay is a duplicate", again.duplicatePackage)
        assertEquals("nothing changed by the replay", before, b.snapshot())
        assertTrue(b.sync.openConflicts(USER).isEmpty())
        assertEquals(1, b.db.syncDao().conflictList(USER).size)
        assertEquals(SyncConflict.RESOLVED, b.db.syncDao().conflict(conflict.id)!!.status)
        assertEquals(setOf(resolveId), frontierOf(b.db, SYNC_FEATURE, feature.id))
        assertSealAt(b.db, SYNC_FEATURE, feature.id, resolveId)
        val reopened = reopenDevice("b")
        try {
            assertEquals(setOf(resolveId), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, resolveId)
            assertEquals(SyncConflict.RESOLVED, reopened.syncDao().conflict(conflict.id)!!.status)
            assertTrue(reopened.syncDao().imports(USER).isNotEmpty())
        } finally { reopened.close() }
    }

    @Test fun cf11LaterDistinctConflictWithIdenticalContentIsNotSuppressed() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Shared", notes = "base")
        a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A1"), category.name)
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B1"), category.name)
        a.exportTo(b)
        val first = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        b.sync.resolveConflict(first.id, keepLocal = true)
        assertEquals("B1", b.dao.feature(feature.id)!!.notes)
        // Both sides round-trip back to the very contents of the first conflict under fresh heads.
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B2"), category.name)
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B1"), category.name)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A2"), category.name)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A1"), category.name)
        a.exportTo(b)
        val conflicts = b.db.syncDao().conflictList(USER)
        assertEquals("the resolved row stays history", 2, conflicts.size)
        val second = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        assertNotEquals("different reviewed heads make a different conflict",
            first.conflictKey, second.conflictKey)
        assertTrue(second.conflictKey.startsWith("event:"))
        // Same visible content on both sides, yet the resolved conflict never suppresses it.
        assertEquals("B1", notesIn(first.localPayloadJson))
        assertEquals("B1", notesIn(second.localPayloadJson))
        assertEquals("A1", notesIn(first.remotePayloadJson))
        assertEquals("A1", notesIn(second.remotePayloadJson))
        assertEquals(SyncConflict.RESOLVED, b.db.syncDao().conflict(first.id)!!.status)
        assertEquals(SyncConflict.OPEN, second.status)
        assertEquals("B1", b.dao.feature(feature.id)!!.notes)
        val reopened = reopenDevice("b")
        try {
            assertEquals(2, reopened.syncDao().conflictList(USER).size)
            assertEquals(SyncConflict.RESOLVED, reopened.syncDao().conflict(first.id)!!.status)
            assertEquals(SyncConflict.OPEN, reopened.syncDao().conflict(second.id)!!.status)
            assertEquals("B1", reopened.dao().feature(feature.id)!!.notes)
        } finally { reopened.close() }
    }

    @Test fun cf12DependencyRemovedBetweenConflictAndResolutionRefusesTheChoice() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Target")
        val bug = a.addBug("Crash")
        a.exportTo(b)
        a.store.saveBug(a.dao.bug(bug.id)!!.copy(notes = "remote", linkedItemId = feature.id))
        b.store.saveBug(b.dao.bug(bug.id)!!.copy(notes = "local"))
        a.exportTo(b)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == bug.id }
        assertTrue(conflict.conflictKey.startsWith("event:"))
        b.store.delete(listOf(b.dao.feature(feature.id)!!))
        val headsAfterDelete = frontierOf(b.db, SYNC_BUG, bug.id)
        val result = runCatching { b.sync.resolveConflict(conflict.id, keepLocal = false) }
        assertTrue("the choice is refused without its dependency", result.exceptionOrNull() is UserError)
        assertEquals("local", b.dao.bug(bug.id)!!.notes)
        assertNull(b.dao.bug(bug.id)!!.linkedItemId)
        assertEquals(SyncConflict.OPEN, b.db.syncDao().conflict(conflict.id)!!.status)
        // No resolve event was written and nothing about the bug moved.
        assertEquals(headsAfterDelete, frontierOf(b.db, SYNC_BUG, bug.id))
        assertTrue(headsAfterDelete.none { b.db.syncEventDao().event(it)!!.operation == "resolve" })
        val reopened = reopenDevice("b")
        try {
            assertEquals("local", reopened.dao().bug(bug.id)!!.notes)
            assertEquals(SyncConflict.OPEN, reopened.syncDao().conflict(conflict.id)!!.status)
            assertEquals(headsAfterDelete, frontierOf(reopened, SYNC_BUG, bug.id))
        } finally { reopened.close() }
    }

    // ------------------------------------------------- Stage 4 P6: JN1-JN4 (D4-3, E10)
    // Identical-state joins: unrelated heads that already carry exactly the same canonical
    // payload and deleted flag are joined by a local `resolve` event instead of a user
    // decision. Real export/import entry points and two Room databases; each test asserts
    // persisted events, parent edges, frontier, seal, conflicts and the import record, then
    // closes and reopens the database and asserts the persisted state again.

    @Test fun jn1IdenticalLiveStatesJoinAutomatically() = runBlocking {
        val category = a.addCategory("Timers")
        a.exportTo(b)
        // The same change made independently on both devices: identical canonical payloads,
        // independent event IDs, neither head an ancestor of the other.
        a.store.rename(category, "Shared")
        b.store.rename(b.categoryById(category.id)!!, "Shared")
        val localHead = frontierOf(b.db, SYNC_CATEGORY, category.id).single()
        val incomingHead = frontierOf(a.db, SYNC_CATEGORY, category.id).single()
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals("one identical-state fork joins", 1, plan.joins.size)
        val join = plan.joins.single()
        assertEquals(SYNC_CATEGORY, join.recordType)
        assertEquals(category.id, join.recordId)
        assertEquals(listOf(localHead), join.localHeads)
        assertEquals(listOf(incomingHead), join.incomingHeads)
        assertEquals(frontierOf(b.db, SYNC_CATEGORY, category.id), join.localHeads.toSet())
        val rowBefore = b.categoryById(category.id)
        val result = b.sync.importPackage(pkg, USER, plan)
        assertFalse(result.blocked)
        assertEquals(1, result.joins)
        assertEquals(0, result.conflictsCreated)
        assertTrue("no conflict for an equal-state fork",
            b.sync.openConflicts(USER).none { it.recordType == SYNC_CATEGORY && it.recordId == category.id })
        // The workspace row is untouched: both states were already identical.
        assertEquals(rowBefore, b.categoryById(category.id))
        // The generated resolve event: correct parents, local origin, resolve reason,
        // and the exact shared payload and deleted state.
        val joined = frontierOf(b.db, SYNC_CATEGORY, category.id)
        assertEquals("the joined heads leave only their resolve child", 1, joined.size)
        val resolveId = joined.single()
        val row = b.db.syncEventDao().event(resolveId)!!
        assertEquals("resolve", row.operation)
        assertEquals("the join is recorded by this device", b.sync.deviceId(), row.originDeviceId)
        assertFalse("a join is a local event, not a legacy boundary", row.legacyOrigin)
        assertEquals(setOf(localHead, incomingHead),
            b.db.syncEventDao().parents(resolveId).map { it.parentEventId }.toSet())
        val wire = wireEvent(b.db, resolveId)
        assertFalse(wire.deleted)
        assertEquals(SyncPackageV3Codec.canonicalPayload(wireEvent(a.db, incomingHead).payload),
            SyncPackageV3Codec.canonicalPayload(wire.payload))
        assertSealAt(b.db, SYNC_CATEGORY, category.id, resolveId)
        assertNotNull("import recorded", b.db.syncDao().importById(pkg.packageId))
        // A repeated import never joins again: the incoming head is now an ancestor.
        val again = b.sync.importPackage(a.sync.exportPackage(USER).copy(packageId = uuid()), USER)
        assertEquals(0, again.joins)
        assertEquals(0, again.conflictsCreated)
        assertEquals(setOf(resolveId), frontierOf(b.db, SYNC_CATEGORY, category.id))
        assertSealAt(b.db, SYNC_CATEGORY, category.id, resolveId)
        // Both devices converge on the resolve event.
        b.exportTo(a)
        assertEquals(setOf(resolveId), frontierOf(a.db, SYNC_CATEGORY, category.id))
        assertSealAt(a.db, SYNC_CATEGORY, category.id, resolveId)
        assertEquals(setOf(resolveId), frontierOf(b.db, SYNC_CATEGORY, category.id))
        assertEquals(rowBefore, b.categoryById(category.id))
        // The result survives close and reopen.
        val reopened = reopenDevice("b")
        try {
            assertEquals(setOf(resolveId), frontierOf(reopened, SYNC_CATEGORY, category.id))
            assertSealAt(reopened, SYNC_CATEGORY, category.id, resolveId)
            assertEquals(rowBefore, reopened.syncDao().categoryById(category.id))
            assertEquals(setOf(localHead, incomingHead),
                reopened.syncEventDao().parents(resolveId).map { it.parentEventId }.toSet())
        } finally { reopened.close() }
    }

    @Test fun jn2IdenticalDeletedStatesJoinAutomatically() = runBlocking {
        val (feature, _) = a.syncedFeature()
        a.exportTo(b)
        // Both devices delete the same unchanged record: identical payload, identical
        // deleted flag, independent delete heads.
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.delete(listOf(b.dao.feature(feature.id)!!))
        val localHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val incomingHead = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        val tombBefore = b.db.syncDao().tombstone(SYNC_FEATURE, feature.id)
        assertNotNull(tombBefore)
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals(1, plan.joins.size)
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(1, result.joins)
        assertEquals(0, result.conflictsCreated)
        assertTrue(b.sync.openConflicts(USER).none { it.recordId == feature.id })
        // The tombstone is untouched: both sides were already deleted with the same state.
        assertEquals(tombBefore, b.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        val joined = frontierOf(b.db, SYNC_FEATURE, feature.id)
        assertEquals(1, joined.size)
        val resolveId = joined.single()
        val row = b.db.syncEventDao().event(resolveId)!!
        assertEquals("resolve", row.operation)
        assertEquals(b.sync.deviceId(), row.originDeviceId)
        assertFalse(row.legacyOrigin)
        assertEquals(setOf(localHead, incomingHead),
            b.db.syncEventDao().parents(resolveId).map { it.parentEventId }.toSet())
        assertTrue("the join keeps the deleted state", wireEvent(b.db, resolveId).deleted)
        assertSealAt(b.db, SYNC_FEATURE, feature.id, resolveId)
        assertNotNull(b.db.syncDao().importById(pkg.packageId))
        // Convergence: B's package fast-forwards A onto the same resolve event.
        b.exportTo(a)
        assertEquals(setOf(resolveId), frontierOf(a.db, SYNC_FEATURE, feature.id))
        assertSealAt(a.db, SYNC_FEATURE, feature.id, resolveId)
        assertNull(a.dao.feature(feature.id))
        assertEquals(setOf(resolveId), frontierOf(b.db, SYNC_FEATURE, feature.id))
        // The result survives close and reopen.
        val reopened = reopenDevice("b")
        try {
            assertEquals(setOf(resolveId), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, resolveId)
            assertEquals(tombBefore, reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals(setOf(localHead, incomingHead),
                reopened.syncEventDao().parents(resolveId).map { it.parentEventId }.toSet())
        } finally { reopened.close() }
    }

    @Test fun jn3EqualPayloadWithDifferentDeletedStateDoesNotJoin() = runBlocking {
        val category = a.addCategory("Timers")
        a.exportTo(b)
        // A returns the category to its original content (a live head carrying the base
        // payload) while B deletes it: the payload bytes match, the deleted flag does not.
        a.store.rename(category, "Shared")
        a.store.rename(a.categoryById(category.id)!!, "Timers")
        b.store.merge(b.categoryById(category.id)!!, null)
        val headsBefore = frontierOf(b.db, SYNC_CATEGORY, category.id)
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals("different deleted states never join", 0, plan.joins.size)
        assertEquals(1, plan.conflicts.size)
        val planned = plan.conflicts.single()
        assertTrue("event conflict key: ${planned.conflictKey}",
            planned.conflictKey.startsWith("event:"))
        assertEquals("the payloads are equal; only the deleted flag differs",
            planned.localPayloadJson, planned.remotePayloadJson)
        assertTrue(planned.localDeleted)
        assertFalse(planned.remoteDeleted)
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(1, result.conflictsCreated)
        assertEquals(0, result.joins)
        assertEquals("the fork stays a conflict; no head moves", headsBefore,
            frontierOf(b.db, SYNC_CATEGORY, category.id))
        assertTrue("no resolve event was written",
            headsBefore.none { b.db.syncEventDao().event(it)!!.operation == "resolve" })
        assertNull("the deleted state stays deleted", b.categoryById(category.id))
        val open = b.sync.openConflicts(USER).single { it.recordId == category.id }
        assertEquals(SyncConflict.OPEN, open.status)
        assertTrue(open.localDeleted)
        assertFalse(open.remoteDeleted)
        assertNotNull(b.db.syncDao().importById(pkg.packageId))
        val reopened = reopenDevice("b")
        try {
            assertEquals(SyncConflict.OPEN, reopened.syncDao().conflict(open.id)!!.status)
            assertEquals(headsBefore, frontierOf(reopened, SYNC_CATEGORY, category.id))
            assertNull(reopened.syncDao().categoryById(category.id))
        } finally { reopened.close() }
    }

    @Test fun jn4DifferentCanonicalPayloadsDoNotJoin() = runBlocking {
        val category = a.addCategory("Timers")
        a.exportTo(b)
        a.store.rename(category, "Shared")
        b.store.rename(b.categoryById(category.id)!!, "Local only")
        val headsBefore = frontierOf(b.db, SYNC_CATEGORY, category.id)
        val rowBefore = b.categoryById(category.id)
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertEquals("unequal states never join", 0, plan.joins.size)
        assertEquals(1, plan.conflicts.size)
        assertNotEquals("different canonical payloads",
            plan.conflicts.single().localPayloadJson, plan.conflicts.single().remotePayloadJson)
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(1, result.conflictsCreated)
        assertEquals(0, result.joins)
        assertEquals(headsBefore, frontierOf(b.db, SYNC_CATEGORY, category.id))
        assertEquals(rowBefore, b.categoryById(category.id))
        assertTrue("no resolve event was written",
            headsBefore.none { b.db.syncEventDao().event(it)!!.operation == "resolve" })
        val conflict = b.sync.openConflicts(USER).single { it.recordId == category.id }
        assertEquals(SyncConflict.OPEN, conflict.status)
        assertNotNull(b.db.syncDao().importById(pkg.packageId))
        val reopened = reopenDevice("b")
        try {
            assertEquals(SyncConflict.OPEN, reopened.syncDao().conflict(conflict.id)!!.status)
            assertEquals(headsBefore, frontierOf(reopened, SYNC_CATEGORY, category.id))
            assertEquals(rowBefore, reopened.syncDao().categoryById(category.id))
        } finally { reopened.close() }
    }

    companion object {
        const val USER = 10L
        const val REPO = 42L
        const val REPO2 = 43L
    }
}
