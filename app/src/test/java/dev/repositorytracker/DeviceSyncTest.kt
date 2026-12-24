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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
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

    /**
     * Owner policy 2026-12-23 (defect C): builds the in-memory carrier a schema-3 file
     * decodes into — records derived from the events, so the package passes the event-path
     * gate. Used where tests previously hand-built schema-1/2 packages as fixtures.
     */
    private fun eventPackage(
        events: List<WireEvent>,
        heads: List<WireHead>,
        repos: List<WireRepoRef> = listOf(WireRepoRef(REPO, "team", "test", "")),
        external: List<WireExternalEvent> = emptyList(),
    ): SyncPackage = SyncPackageCodec.fromEventGraph(SyncPackageV3(
        SYNC_FORMAT, SYNC_EVENT_SCHEMA_VERSION, uuid(), "device-x", USER, 1_000,
        repos, events, external, heads, emptyList()))

    private fun wire(
        source: WireSource, logical: String, op: String, parents: List<String>,
        payload: kotlinx.serialization.json.JsonObject, deleted: Boolean = false,
        origin: String = "device-x", at: Long = 1_000, unknown: Boolean = false,
    ) = WireEvent(uuid(), source, logical, op, parents, deleted, payload,
        SyncPackageV3Codec.payloadHash(payload), origin, at, unknown)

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
        val pkg = a.sync.exportPackage(USER)
        val summary = b.sync.importPackage(pkg, USER)
        assertEquals(4, summary.additions)
        assertEquals(simple.id, b.dao.feature(simple.id)?.id)
        assertEquals(simple.id, b.dao.feature(feature.id)?.linkedSimpleId)
        assertEquals(feature.id, b.dao.bug(bug.id)?.linkedItemId)
        assertEquals(category.id, b.dao.feature(feature.id)?.categoryId)
        assertEquals("Timers", b.categoryById(category.id)?.name)
        // §11(8): reopen B and prove the round-tripped rows, frontier, seal and import persist.
        val featureHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals("the linked feature persists", feature.id, reopened.dao().feature(feature.id)!!.id)
            assertEquals("the link persists", simple.id, reopened.dao().feature(feature.id)!!.linkedSimpleId)
            assertEquals("the bug link persists", feature.id, reopened.dao().bug(bug.id)!!.linkedItemId)
            assertEquals("the category persists", category.id, reopened.syncDao().categoryById(category.id)!!.id)
            assertEquals("the frontier persists", setOf(featureHead), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, featureHead)
            assertEquals("the exact import is recorded", setOf(pkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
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
        // Reopen both devices: the single import record, the unchanged rows, frontiers and
        // seals and the absence of conflicts all persist.
        val bHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val aHead = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        val reopenedB = reopenDevice("b")
        val reopenedA = reopenDevice("a")
        try {
            assertEquals(listOf(feature.id), reopenedB.dao().features(USER).first().map { it.id })
            assertNotNull("the import record persists", reopenedB.syncDao().importById(pkg.packageId))
            assertEquals("the duplicate wrote nothing extra", 1, reopenedB.syncDao().imports(USER).size)
            assertEquals(setOf(bHead), frontierOf(reopenedB, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedB, SYNC_FEATURE, feature.id, bHead)
            assertEquals(listOf(feature.id), reopenedA.dao().features(USER).first().map { it.id })
            assertEquals("one delivered package", 1, reopenedA.syncDao().imports(USER).size)
            assertEquals(setOf(aHead), frontierOf(reopenedA, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedA, SYNC_FEATURE, feature.id, aHead)
            assertTrue("no conflicts on A", reopenedA.syncDao().conflictList(USER).isEmpty())
        } finally { reopenedB.close(); reopenedA.close() }
    }

    @Test fun independentlyCreatedFeaturesOnBothDevicesArePreserved() = runBlocking {
        val categoryA = a.addCategory()
        a.addFeature(categoryA, "From A")
        val categoryB = b.addCategory()
        b.addFeature(categoryB, "From B")
        // Equal names are not proof that two independently created categories are the
        // same identity. The blocked file must not discard either device's local work.
        val blockedPkg = a.sync.exportPackage(USER)
        val blocked = b.sync.importPackage(blockedPkg, USER)
        assertTrue(blocked.blocked)
        assertEquals(setOf("From A"), a.featureTitles())
        assertEquals(setOf("From B"), b.featureTitles())
        b.store.rename(categoryB, "B timers")
        val appliedPkg = a.sync.exportPackage(USER)
        val imported = b.sync.importPackage(appliedPkg, USER)
        assertFalse(imported.blocked)
        assertEquals(setOf("From A", "From B"), b.featureTitles())
        assertEquals(setOf("Timers", "B timers"), b.dao.categories(USER).first().map { it.name }.toSet())
        val reversePkg = b.sync.exportPackage(USER)
        a.sync.importPackage(reversePkg, USER)
        assertEquals(setOf("From A", "From B"), a.featureTitles())
        // §11(8): reopen both devices and prove the preserved work and exact imports
        // persist; the blocked delivery recorded nothing.
        val reopenedB = reopenDevice("b")
        val reopenedA = reopenDevice("a")
        try {
            assertEquals("B keeps both features", setOf("From A", "From B"),
                reopenedB.dao().features(USER).first().map { it.title }.toSet())
            assertEquals("B keeps both categories", setOf("Timers", "B timers"),
                reopenedB.dao().categories(USER).first().map { it.name }.toSet())
            assertEquals("the blocked delivery wrote no import record", setOf(appliedPkg.packageId),
                reopenedB.syncDao().imports(USER).map { it.packageId }.toSet())
            assertNull("the blocked package is absent", reopenedB.syncDao().importById(blockedPkg.packageId))
            assertEquals("A receives B's work", setOf("From A", "From B"),
                reopenedA.dao().features(USER).first().map { it.title }.toSet())
            assertEquals("A records only the reverse delivery", setOf(reversePkg.packageId),
                reopenedA.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopenedB.close(); reopenedA.close() }
    }

    @Test fun oneSidedUpdatesPropagateInBothDirections() = runBlocking {
        val (feature, category) = a.syncedFeature()
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
        val edited = b.dao.feature(feature.id)!!
        a.store.save(edited.copy(notes = "Edited on A"), category.name)
        val editPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(editPkg, USER)
        assertEquals("Edited on A", b.dao.feature(feature.id)?.notes)
        val backOnB = b.dao.feature(feature.id)!!
        b.store.save(backOnB.copy(notes = "Edited on B"), category.name)
        val backPkg = b.sync.exportPackage(USER)
        a.sync.importPackage(backPkg, USER)
        assertEquals("Edited on B", a.dao.feature(feature.id)?.notes)
        // §11(8): reopen both devices and prove the converged content, frontiers, seals
        // and exact imports persist.
        val aHead = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        val bHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val reopenedA = reopenDevice("a")
        val reopenedB = reopenDevice("b")
        try {
            assertEquals("Edited on B", reopenedB.dao().feature(feature.id)!!.notes)
            assertEquals("B's frontier persists", setOf(bHead), frontierOf(reopenedB, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedB, SYNC_FEATURE, feature.id, bHead)
            assertEquals("B's exact imports", setOf(setupPkg.packageId, editPkg.packageId),
                reopenedB.syncDao().imports(USER).map { it.packageId }.toSet())
            assertEquals("Edited on B", reopenedA.dao().feature(feature.id)!!.notes)
            assertEquals("A's frontier persists", setOf(aHead), frontierOf(reopenedA, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedA, SYNC_FEATURE, feature.id, aHead)
            assertEquals("A's exact imports", setOf(backPkg.packageId),
                reopenedA.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopenedA.close(); reopenedB.close() }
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
        // Reopen B: the preserved local row, the open conflict, the untouched frontier and
        // seal and both delivered import records persist.
        val bHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals("B version", reopened.dao().feature(feature.id)!!.notes)
            assertTrue("the conflict persists", reopened.syncDao().conflictList(USER)
                .any { it.recordId == feature.id && it.status == SyncConflict.OPEN })
            assertEquals(setOf(bHead), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, bHead)
            assertEquals("two delivered packages", 2, reopened.syncDao().imports(USER).size)
        } finally { reopened.close() }
    }

    @Test fun tombstoneDeletionPropagates() = runBlocking {
        val (feature, _) = a.syncedFeature()
        a.addBug("Unrelated bug")
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val deletePkg = a.sync.exportPackage(USER)
        val summary = b.sync.importPackage(deletePkg, USER)
        assertEquals(1, summary.deletions)
        assertNull(b.dao.feature(feature.id))
        assertEquals(listOf("Unrelated bug"), b.dao.bugs(USER).first().map { it.title })
        assertNotNull(b.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        // §11(8): reopen B and prove the tombstone, frontier, seal and exact imports persist.
        val deleteHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val reopened = reopenDevice("b")
        try {
            assertNull("the deletion persists", reopened.dao().feature(feature.id))
            assertNotNull("the tombstone persists", reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals("the untouched bug persists", listOf("Unrelated bug"),
                reopened.dao().bugs(USER).first().map { it.title })
            assertEquals("the frontier persists", setOf(deleteHead), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, deleteHead)
            assertEquals("the exact imports are recorded", setOf(setupPkg.packageId, deletePkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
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
        // Reopen both devices: both rows under conflict, both untouched frontiers and seals,
        // and every delivered import record persist.
        val bHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val aThirdHead = frontierOf(a.db, SYNC_FEATURE, third.id).single()
        val reopenedB = reopenDevice("b")
        val reopenedA = reopenDevice("a")
        try {
            assertEquals("B edit", reopenedB.dao().feature(feature.id)!!.notes)
            assertTrue("B's conflict persists", reopenedB.syncDao().conflictList(USER)
                .any { it.recordId == feature.id && it.status == SyncConflict.OPEN })
            assertEquals(setOf(bHead), frontierOf(reopenedB, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedB, SYNC_FEATURE, feature.id, bHead)
            assertEquals("four delivered packages", 4, reopenedB.syncDao().imports(USER).size)
            assertNull("third stays deleted on A", reopenedA.dao().feature(third.id))
            assertTrue("A's conflict persists", reopenedA.syncDao().conflictList(USER)
                .any { it.recordId == third.id && it.status == SyncConflict.OPEN })
            assertEquals(setOf(aThirdHead), frontierOf(reopenedA, SYNC_FEATURE, third.id))
            assertSealAt(reopenedA, SYNC_FEATURE, third.id, aThirdHead)
            assertEquals("two delivered packages", 2, reopenedA.syncDao().imports(USER).size)
        } finally { reopenedB.close(); reopenedA.close() }
    }

    @Test fun categoryRenamePreservesDependents() = runBlocking {
        val (feature, category) = a.syncedFeature()
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
        a.store.rename(category, "Schedules")
        val renamePkg = a.sync.exportPackage(USER)
        b.sync.importPackage(renamePkg, USER)
        val renamed = b.categoryById(category.id)!!
        assertEquals("Schedules", renamed.name)
        assertEquals(category.id, b.dao.feature(feature.id)?.categoryId)
        // §11(8): reopen B and prove the rename, dependent link, frontier, seal and
        // exact imports persist.
        val catHead = frontierOf(b.db, SYNC_CATEGORY, category.id).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals("Schedules", reopened.syncDao().categoryById(category.id)!!.name)
            assertEquals("the dependent stays linked", category.id,
                reopened.dao().feature(feature.id)!!.categoryId)
            assertEquals("the frontier persists", setOf(catHead), frontierOf(reopened, SYNC_CATEGORY, category.id))
            assertSealAt(reopened, SYNC_CATEGORY, category.id, catHead)
            assertEquals("the exact imports are recorded", setOf(setupPkg.packageId, renamePkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
    }

    @Test fun categoryMergePropagatesAndLocalDependentsBlockDeletion() = runBlocking {
        val timers = a.addCategory("Timers")
        val legacy = a.addCategory("Legacy")
        val feature = a.addFeature(legacy, "Migrated feature")
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
        a.store.merge(legacy, timers)
        val legacyMergePkg = a.sync.exportPackage(USER)
        b.sync.importPackage(legacyMergePkg, USER)
        assertNull(b.categoryById(legacy.id))
        assertEquals(timers.id, b.dao.feature(feature.id)?.categoryId)

        // A local-only feature in a category the other device merged away blocks the deletion.
        val onlyB = b.addFeature(b.categoryById(timers.id)!!, "Only on B")
        assertEquals(timers.id, onlyB.categoryId)
        val localCategory = a.addCategory("Local")
        val localSetupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(localSetupPkg, USER)
        val bLocalCategory = b.dao.categories(USER).first().single { it.name == "Local" }
        val staysFeature = b.addFeature(bLocalCategory, "Stays in Local")
        a.store.merge(localCategory, timers)
        val localMergePkg = a.sync.exportPackage(USER)
        b.sync.importPackage(localMergePkg, USER)
        assertNotNull(b.categoryById(bLocalCategory.id))
        assertTrue(b.sync.openConflicts(USER).any { it.recordId == bLocalCategory.id && it.remoteDeleted })
        // §11(8): reopen B and prove the blocked-deletion outcome persists with exact
        // package IDs: the locally dependent category survives, the remote-deleted
        // conflict stays open and every delivery is recorded.
        val localHead = frontierOf(b.db, SYNC_CATEGORY, bLocalCategory.id).single()
        val reopened = reopenDevice("b")
        try {
            assertNull("the merged-away category stays deleted", reopened.syncDao().categoryById(legacy.id))
            assertEquals("the surviving category keeps its id", timers.id,
                reopened.syncDao().categoryById(timers.id)!!.id)
            assertNotNull("the locally dependent category survives", reopened.syncDao().categoryById(bLocalCategory.id))
            assertEquals("the migrated feature follows the merge", timers.id,
                reopened.dao().feature(feature.id)!!.categoryId)
            assertEquals("the local-only feature persists", onlyB.id,
                reopened.dao().feature(onlyB.id)!!.id)
            assertEquals("the blocking dependent stays in its category", bLocalCategory.id,
                reopened.dao().feature(staysFeature.id)!!.categoryId)
            assertTrue("the remote-deleted conflict persists open", reopened.syncDao().conflictList(USER)
                .any { it.recordId == bLocalCategory.id && it.remoteDeleted && it.status == SyncConflict.OPEN })
            assertEquals("the frontier persists", setOf(localHead),
                frontierOf(reopened, SYNC_CATEGORY, bLocalCategory.id))
            assertSealAt(reopened, SYNC_CATEGORY, bLocalCategory.id, localHead)
            assertEquals("all four deliveries are recorded",
                setOf(setupPkg.packageId, legacyMergePkg.packageId, localSetupPkg.packageId, localMergePkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
    }

    @Test fun sameGitHubIssueTrackedIndependentlyIsReconciled() = runBlocking {
        a.addBug("Crash", notes = "A notes", issueId = 777, issueNumber = 9)
        b.addBug("Crash", notes = "B notes", issueId = 777, issueNumber = 9)
        val pkg = a.sync.exportPackage(USER)
        val summary = b.sync.importPackage(pkg, USER)
        assertEquals(1, b.dao.bugs(USER).first().count { it.issueId == 777L })
        assertEquals("B notes", b.dao.bugs(USER).first().single().notes)
        assertEquals(1, summary.conflictsCreated)
        // §11(8): reopen B and prove the reconciled conflict outcome persists.
        val bugId = b.dao.bugs(USER).first().single().id
        val bugHead = frontierOf(b.db, SYNC_BUG, bugId).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals("B's version survives", "B notes", reopened.dao().bug(bugId)!!.notes)
            assertTrue("the conflict row persists open", reopened.syncDao().conflictList(USER)
                .any { it.recordId == bugId && it.status == SyncConflict.OPEN })
            assertEquals("the frontier persists", setOf(bugHead), frontierOf(reopened, SYNC_BUG, bugId))
            assertSealAt(reopened, SYNC_BUG, bugId, bugHead)
            assertEquals("the exact import is recorded", setOf(pkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
    }

    @Test fun identicalIndependentlyTrackedIssueIsSkippedWithoutConflict() = runBlocking {
        val base = Bug(userId = USER, repoId = REPO, issueId = 888, issueNumber = 3,
            issueUrl = "https://github.com/team/test/issues/3", title = "Same", notes = "Same notes",
            createdAt = 1_000, updatedAt = 1_000)
        a.dao.saveBug(base.copy(id = uuid()))
        b.dao.saveBug(base.copy(id = uuid()))
        val pkg = a.sync.exportPackage(USER)
        val summary = b.sync.importPackage(pkg, USER)
        assertEquals(0, summary.conflictsCreated)
        assertEquals(1, b.dao.bugs(USER).first().count { it.issueId == 888L })
        // §11(8): reopen B and prove the skip outcome persists: one row, no conflict,
        // the import recorded and the frontier unmoved.
        val keptId = b.dao.bugs(USER).first().single().id
        val keptHead = frontierOf(b.db, SYNC_BUG, keptId).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals("one bug survives", 1, reopened.dao().bugs(USER).first().size)
            assertEquals("Same notes", reopened.dao().bug(keptId)!!.notes)
            assertTrue("no conflict was created", reopened.syncDao().conflictList(USER).isEmpty())
            assertEquals("the frontier persists", setOf(keptHead), frontierOf(reopened, SYNC_BUG, keptId))
            assertSealAt(reopened, SYNC_BUG, keptId, keptHead)
            assertEquals("the exact import is recorded", setOf(pkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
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
        // §11(8): reopen and prove the refused import and preview wrote nothing.
        val reopened = reopenDevice("b")
        try {
            assertNull("no import record for the refused package", reopened.syncDao().importById(pkg.packageId))
            assertTrue("no features for the mismatched account", reopened.dao().features(11).first().isEmpty())
            assertEquals("the account's categories stay untouched", before,
                reopened.dao().categories(USER).first())
        } finally { reopened.close() }
    }

    @Test fun repositoryIdentityUsesImmutableIdAcrossRenames() = runBlocking {
        val (feature, _) = a.syncedFeature()
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
        a.dao.saveRepos(listOf(repo(owner = "new-team", name = "renamed")))
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "after rename"), "Timers")
        val renamePkg = a.sync.exportPackage(USER)
        b.sync.importPackage(renamePkg, USER)
        val repos = b.dao.repos(USER).first().filter { it.id == REPO }
        assertEquals(1, repos.size)
        // Package metadata is advisory; GitHub refresh, not an imported file, updates the address.
        assertEquals("test", repos.single().name)
        assertEquals("team", repos.single().owner)
        assertEquals("after rename", b.dao.feature(feature.id)?.notes)
        // §11(8): reopen B and prove the renamed repository address, content, frontier,
        // seal and exact imports persist.
        val featureHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val reopened = reopenDevice("b")
        try {
            val repos = reopened.dao().repos(USER).first().filter { it.id == REPO }
            assertEquals(1, repos.size)
            assertEquals("test", repos.single().name)
            assertEquals("team", repos.single().owner)
            assertEquals("after rename", reopened.dao().feature(feature.id)!!.notes)
            assertEquals("the frontier persists", setOf(featureHead), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, featureHead)
            assertEquals("the exact imports are recorded", setOf(setupPkg.packageId, renamePkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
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
        val afterSwitchPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(afterSwitchPkg, USER)
        assertEquals("after switch", b.dao.feature(feature.id)?.notes)
        assertEquals(1, b.dao.features(USER).first().size)
        // §11(8): reopen B and prove the switched-credential delivery, frontier, seal
        // and exact imports persist.
        val featureHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals("after switch", reopened.dao().feature(feature.id)!!.notes)
            assertEquals("one feature", 1, reopened.dao().features(USER).first().size)
            assertEquals("the frontier persists", setOf(featureHead), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, featureHead)
            assertEquals("the exact imports are recorded", setOf(pkg.packageId, afterSwitchPkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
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
        // §11(8): reopen and prove every rejected variant left no import record behind.
        val reopened = reopenDevice("b")
        try {
            assertNull("no import record for the rejected package", reopened.syncDao().importById(pkg.packageId))
            assertEquals("the workspace row is untouched", setOf(feature.id),
                reopened.dao().features(USER).first().map { it.id }.toSet())
            assertTrue("no conflicts", reopened.syncDao().conflictList(USER).isEmpty())
        } finally { reopened.close() }
    }

    @Test fun schemaOneAndTwoFilesAreRejectedOnEveryPathWithoutWrites() = runBlocking {
        val before = b.snapshot()
        for (version in listOf(1, 2)) {
            // A schema-1/2 document: records/tombstones/envelopes under the old root version.
            val legacyText = legacyPackageText(SyncPackage(SYNC_FORMAT, uuid(), version, 1_000,
                "device-x", USER, listOf(SyncRepoRef(REPO, "team", "test", "")),
                listOf(SyncEnvelope(version, SYNC_CATEGORY, "legacy-cat-$version", USER, REPO, 1, 0,
                    null, syncContentHash(categoryPayloadJson(CategoryPayload("legacy-cat-$version",
                        USER, REPO, "Old", "$ADD:${categoryKey("Old")}", ADD, 1, 1_000))),
                    1_000, "device-x", payload = payloadJsonOf(SYNC_CATEGORY,
                        categoryPayloadJson(CategoryPayload("legacy-cat-$version", USER, REPO,
                            "Old", "$ADD:${categoryKey("Old")}", ADD, 1, 1_000)))))))
            assertThrows(SyncRejectException::class.java) { SyncPackageCodec.decode(legacyText) }
            assertThrows(SyncRejectException::class.java) {
                SyncPackageCodec.decodeBytes(legacyText.toByteArray()) }
            assertThrows(SyncRejectException::class.java) {
                SyncPackageV3Codec.decodeAny(legacyText.toByteArray()) }
            assertThrows(SyncRejectException::class.java) { runBlocking {
                b.sync.importJson(legacyText, USER) } }
            assertThrows(SyncRejectException::class.java) { runBlocking {
                b.sync.previewJson(legacyText, USER) } }
        }
        assertEquals("no writes on any rejection path", before, b.snapshot())
        assertTrue("no import records", b.db.syncDao().imports(USER).isEmpty())
        assertTrue("no rows", b.dao.categories(USER).first().isEmpty())
        // §11(8): reopen and prove the rejected files left nothing behind.
        val reopened = reopenDevice("b")
        try {
            assertTrue("still no imports", reopened.syncDao().imports(USER).isEmpty())
            assertTrue("still no rows", reopened.dao().categories(USER).first().isEmpty())
        } finally { reopened.close() }
    }

    @Test fun schemaOneAndTwoPackagesAreRejectedByInMemoryApisWithoutWrites() = runBlocking {
        val before = b.snapshot()
        for (version in listOf(1, 2)) {
            val pkg = SyncPackage(SYNC_FORMAT, uuid(), version, 1_000, "device-x", USER,
                listOf(SyncRepoRef(REPO, "team", "test", "")))
            assertThrows(SyncRejectException::class.java) { runBlocking { b.sync.preview(pkg, USER) } }
            assertThrows(SyncRejectException::class.java) { runBlocking { b.sync.importPackage(pkg, USER) } }
            assertThrows(SyncRejectException::class.java) { runBlocking {
                b.sync.applyPlan(pkg, MergePlan(pkg.packageId, "device-x", USER, version, 1_000,
                    pkg.repositories), USER) } }
        }
        assertEquals("no writes on any rejection path", before, b.snapshot())
        assertTrue("no import records", b.db.syncDao().imports(USER).isEmpty())
        val reopened = reopenDevice("b")
        try {
            assertTrue("still no imports", reopened.syncDao().imports(USER).isEmpty())
            assertTrue("still no rows", reopened.dao().categories(USER).first().isEmpty())
        } finally { reopened.close() }
    }

    @Test fun missingDependencyIsReportedAndNoBrokenRelationshipIsCreated() = runBlocking {
        val category = CategoryPayload(uuid(), USER, REPO, "Timers", "Add:timers", ADD, 1, 1_000)
        val feature = FeaturePayload(uuid(), USER, REPO, "Orphan", ADD, "missing-category", "", "Simple",
            "Idea", "Medium", "", "", "", "", "", "", "", "", "", null, "Medium", "", "", false,
            1, 1_000, 1_000, "Local only")
        // Schema-3 carrier (defect C): the same content as events, so the package passes
        // the import gate while the dependency problem still comes from the planner.
        val catSource = WireSource(USER, REPO, SYNC_CATEGORY, category.id)
        val featSource = WireSource(USER, REPO, SYNC_FEATURE, feature.id)
        val catLogical = logicalIdFor(RecordKey(USER, REPO, SYNC_CATEGORY, category.id))
        val featLogical = logicalIdFor(RecordKey(USER, REPO, SYNC_FEATURE, feature.id))
        val catEvent = wire(catSource, catLogical, "create", emptyList(),
            payloadJsonOf(SYNC_CATEGORY, categoryPayloadJson(category)))
        val featEvent = wire(featSource, featLogical, "create", emptyList(),
            payloadJsonOf(SYNC_FEATURE, featurePayloadJson(feature)))
        val pkg = eventPackage(listOf(catEvent, featEvent),
            listOf(WireHead(catLogical, catEvent.eventId), WireHead(featLogical, featEvent.eventId)))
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
        // §11(8): reopen B and prove the blocked import still wrote nothing.
        val reopened = reopenDevice("b")
        try {
            assertNull("no import record for the blocked package", reopened.syncDao().importById(pkg.packageId))
            assertNull("the category was not applied", reopened.syncDao().categoryById(category.id))
            assertTrue("the orphan feature was not applied",
                reopened.dao().features(USER).first().none { it.title == "Orphan" })
        } finally { reopened.close() }
    }

    @Test fun transactionFailureRollsBackAllChanges() = runBlocking {
        b.addBug("Existing", issueId = 555, issueNumber = 5)
        val category = CategoryPayload(uuid(), USER, REPO, "NewCat", "Add:newcat", ADD, 1, 1_000)
        val categoryJson = categoryPayloadJson(category)
        fun planned(type: String, id: String, json: String) = PlannedRecord(
            SyncEnvelope(1, type, id, USER, REPO, 1, 0, null, syncContentHash(json), 1_000, "device-x",
                payload = payloadJsonOf(type, json)), id, json, syncContentHash(json))
        // The carrier must pass the defect-C gate; the plan itself stays hand-built so the
        // malformed feature reaches applyPlan and fails inside the transaction.
        val catPayload = payloadJsonOf(SYNC_CATEGORY, categoryJson)
        val catSource = WireSource(USER, REPO, SYNC_CATEGORY, category.id)
        val catLogical = logicalIdFor(RecordKey(USER, REPO, SYNC_CATEGORY, category.id))
        val catEvent = wire(catSource, catLogical, "create", emptyList(), catPayload)
        val pkg = eventPackage(listOf(catEvent), listOf(WireHead(catLogical, catEvent.eventId)))
        // The category applies first; the malformed feature then fails inside the same transaction.
        val plan = MergePlan(pkg.packageId, "device-x", USER, SYNC_SCHEMA_VERSION, 1_000, pkg.repositories,
            additions = listOf(planned(SYNC_CATEGORY, category.id, categoryJson), planned(SYNC_FEATURE, uuid(), "{}")))
        assertThrows(Exception::class.java) { runBlocking { b.sync.applyPlan(pkg, plan, USER) } }
        assertNull(b.categoryById(category.id))
        assertNull(b.db.syncDao().importById(pkg.packageId))
        assertEquals(1, b.dao.bugs(USER).first().size)
        // §11(8): reopen B and prove the aborted transaction still left nothing behind.
        val reopened = reopenDevice("b")
        try {
            assertNull("the category was not applied", reopened.syncDao().categoryById(category.id))
            assertNull("no import record", reopened.syncDao().importById(pkg.packageId))
            assertEquals("the pre-existing bug row is untouched", 1, reopened.dao().bugs(USER).first().size)
        } finally { reopened.close() }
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
        // Reopen both devices: the tombstones, frontiers, seals and every delivered import
        // record persist through the repeated exchanges.
        val bHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val aHead = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        val reopenedB = reopenDevice("b")
        val reopenedA = reopenDevice("a")
        try {
            assertNull(reopenedB.dao().feature(feature.id))
            assertNotNull("B's tombstone persists", reopenedB.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals(setOf(bHead), frontierOf(reopenedB, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedB, SYNC_FEATURE, feature.id, bHead)
            assertEquals("three delivered packages", 3, reopenedB.syncDao().imports(USER).size)
            assertNull(reopenedA.dao().feature(feature.id))
            assertNotNull("A's tombstone persists", reopenedA.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals(setOf(aHead), frontierOf(reopenedA, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedA, SYNC_FEATURE, feature.id, aHead)
            assertEquals("one delivered package", 1, reopenedA.syncDao().imports(USER).size)
        } finally { reopenedB.close(); reopenedA.close() }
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
        // Reopen both devices: both resolved rows, both resolutions, the frontiers, seals and
        // import records persist, and no conflict is left open.
        val bFirstHead = frontierOf(b.db, SYNC_FEATURE, first.id).single()
        val bSecondHead = frontierOf(b.db, SYNC_FEATURE, second.id).single()
        val aFirstHead = frontierOf(a.db, SYNC_FEATURE, first.id).single()
        val reopenedB = reopenDevice("b")
        val reopenedA = reopenDevice("a")
        try {
            assertEquals("B first", reopenedB.dao().feature(first.id)!!.notes)
            assertEquals("A second", reopenedB.dao().feature(second.id)!!.notes)
            assertEquals("kept-local resolution persists", SyncConflict.RESOLVED,
                reopenedB.syncDao().conflict(firstConflict.id)!!.status)
            assertEquals("accepted-remote resolution persists", SyncConflict.RESOLVED,
                reopenedB.syncDao().conflict(secondConflict.id)!!.status)
            assertTrue("no conflict is left open on B",
                reopenedB.syncDao().conflictList(USER).none { it.status == SyncConflict.OPEN })
            assertEquals(setOf(bFirstHead), frontierOf(reopenedB, SYNC_FEATURE, first.id))
            assertSealAt(reopenedB, SYNC_FEATURE, first.id, bFirstHead)
            assertEquals(setOf(bSecondHead), frontierOf(reopenedB, SYNC_FEATURE, second.id))
            assertSealAt(reopenedB, SYNC_FEATURE, second.id, bSecondHead)
            assertEquals("setup plus one package", 2, reopenedB.syncDao().imports(USER).size)
            assertEquals("B first", reopenedA.dao().feature(first.id)!!.notes)
            assertEquals("A second", reopenedA.dao().feature(second.id)!!.notes)
            assertTrue("no conflict is left open on A",
                reopenedA.syncDao().conflictList(USER).none { it.status == SyncConflict.OPEN })
            assertEquals(setOf(aFirstHead), frontierOf(reopenedA, SYNC_FEATURE, first.id))
            assertSealAt(reopenedA, SYNC_FEATURE, first.id, aFirstHead)
            assertEquals("one delivered package", 1, reopenedA.syncDao().imports(USER).size)
        } finally { reopenedB.close(); reopenedA.close() }
    }

    @Test fun categoryReorderPropagates() = runBlocking {
        val first = a.addCategory("Alpha")
        val second = a.addCategory("Beta")
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
        a.store.reorderCategories(listOf(first, second), second.id, -1)
        val reorderPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(reorderPkg, USER)
        assertEquals(listOf("Beta", "Alpha"), b.dao.categories(USER).first().filter { it.repoId == REPO }.map { it.name })
        // §11(8): reopen B and prove the order, frontier, seal and exact imports persist.
        val firstHead = frontierOf(b.db, SYNC_CATEGORY, first.id).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals(listOf("Beta", "Alpha"), reopened.dao().categories(USER).first()
                .filter { it.repoId == REPO }.map { it.name })
            assertEquals("the frontier persists", setOf(firstHead), frontierOf(reopened, SYNC_CATEGORY, first.id))
            assertSealAt(reopened, SYNC_CATEGORY, first.id, firstHead)
            assertEquals("the exact imports are recorded", setOf(setupPkg.packageId, reorderPkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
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
        // §11(8): reopen B and prove the import persists while preview keeps reporting
        // the duplicate on the reopened database.
        val reopened = reopenDevice("b")
        try {
            assertNotNull("the import is recorded", reopened.syncDao().importById(pkg.packageId))
            assertEquals("exactly one import", 1, reopened.syncDao().imports(USER).size)
            assertTrue("preview on the reopened database still sees the duplicate",
                DeviceSyncService(reopened).preview(pkg, USER).duplicatePackage)
        } finally { reopened.close() }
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
        // Reopen both devices: both preserved rows, both open conflicts, the untouched
        // frontiers, seals and every delivered import record persist.
        val aFeatureHead = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        val bSecondHead = frontierOf(b.db, SYNC_FEATURE, second.id).single()
        val reopenedA = reopenDevice("a")
        val reopenedB = reopenDevice("b")
        try {
            assertEquals("A unsynchronized", reopenedA.dao().feature(feature.id)!!.notes)
            assertTrue("A's conflict persists", reopenedA.syncDao().conflictList(USER)
                .any { it.recordId == feature.id && it.status == SyncConflict.OPEN })
            assertEquals(setOf(aFeatureHead), frontierOf(reopenedA, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedA, SYNC_FEATURE, feature.id, aFeatureHead)
            assertEquals("one delivered package", 1, reopenedA.syncDao().imports(USER).size)
            assertEquals("B unsynchronized", reopenedB.dao().feature(second.id)!!.notes)
            assertTrue("B's conflict persists", reopenedB.syncDao().conflictList(USER)
                .any { it.recordId == second.id && it.status == SyncConflict.OPEN })
            assertEquals(setOf(bSecondHead), frontierOf(reopenedB, SYNC_FEATURE, second.id))
            assertSealAt(reopenedB, SYNC_FEATURE, second.id, bSecondHead)
            assertEquals("three delivered packages", 3, reopenedB.syncDao().imports(USER).size)
        } finally { reopenedA.close(); reopenedB.close() }
    }

    @Test fun deletionAfterUnsynchronizedEditKeepsGenuineCommonBase() = runBlocking {
        val (feature, category) = a.syncedFeature()
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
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
        val secondSetupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(secondSetupPkg, USER)
        a.store.save(a.dao.feature(second.id)!!.copy(notes = "A edit"), category.name)
        a.store.delete(listOf(a.dao.feature(second.id)!!))
        b.store.save(b.dao.feature(second.id)!!.copy(notes = "B edit"), category.name)
        val conflictedPkg = a.sync.exportPackage(USER)
        val conflicted = b.sync.importPackage(conflictedPkg, USER)
        assertEquals(0, conflicted.deletions)
        assertEquals(1, conflicted.conflictsCreated)
        assertEquals("B edit", b.dao.feature(second.id)?.notes)
        // §11(8): reopen the receiving device and prove both outcomes persist with exact
        // package IDs: the applied deletion and the delete-versus-edit conflict.
        val featureHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val secondHead = frontierOf(b.db, SYNC_FEATURE, second.id).single()
        val reopened = reopenDevice("b")
        try {
            // Outcome 1: B never edited, so the deletion applied as a tombstone.
            assertNull("the deleted row stays deleted", reopened.dao().feature(feature.id))
            assertNotNull("B's tombstone persists", reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals("the frontier persists", setOf(featureHead),
                frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, featureHead)
            assertNotNull("the deletion import persists", reopened.syncDao().importById(pkg.packageId))
            // Outcome 2: B's independent edit survives in an open conflict.
            assertEquals("B edit", reopened.dao().feature(second.id)!!.notes)
            assertTrue("the delete-versus-edit conflict persists open", reopened.syncDao().conflictList(USER)
                .any { it.recordId == second.id && it.status == SyncConflict.OPEN })
            assertEquals("the frontier persists", setOf(secondHead),
                frontierOf(reopened, SYNC_FEATURE, second.id))
            assertSealAt(reopened, SYNC_FEATURE, second.id, secondHead)
            assertNotNull("the conflicted import persists", reopened.syncDao().importById(conflictedPkg.packageId))
            assertEquals("all four deliveries are recorded",
                setOf(setupPkg.packageId, pkg.packageId, secondSetupPkg.packageId, conflictedPkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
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
        // §11(8): reopen B and prove preview still wrote nothing at all.
        val reopened = reopenDevice("b")
        try {
            assertNull("no import record from preview", reopened.syncDao().importById(pkg.packageId))
            assertEquals("preview recorded no new import", 1, reopened.syncDao().imports(USER).size)
            assertEquals("both rows are untouched", setOf(feature.id, orphan.id),
                reopened.dao().features(USER).first().map { it.id }.toSet())
            assertTrue("no conflicts", reopened.syncDao().conflictList(USER).isEmpty())
        } finally { reopened.close() }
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
        // Reopen B: the preserved local row, the re-planned conflict, the untouched frontier
        // and seal and both import records persist.
        val bHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals("B intervening edit", reopened.dao().feature(feature.id)!!.notes)
            assertTrue("the re-planned conflict persists", reopened.syncDao().conflictList(USER)
                .any { it.recordId == feature.id && it.status == SyncConflict.OPEN })
            assertEquals(setOf(bHead), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, bHead)
            assertNotNull("import record persists", reopened.syncDao().importById(pkg.packageId))
            assertEquals("setup plus this package", 2, reopened.syncDao().imports(USER).size)
        } finally { reopened.close() }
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
        // Reopen both receivers: the applied heads, seals and import records persist, and
        // every delayed package stays recorded as processed without moving anything.
        val bHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val cHead = frontierOf(c.db, SYNC_FEATURE, feature.id).single()
        val reopenedB = reopenDevice("b")
        val reopenedC = reopenDevice("c")
        try {
            assertEquals("v3", reopenedB.dao().feature(feature.id)!!.notes)
            assertEquals("B's frontier persists", setOf(bHead),
                frontierOf(reopenedB, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedB, SYNC_FEATURE, feature.id, bHead)
            assertEquals("B's import records persist",
                setOf(v0.packageId, v1.packageId, v3.packageId, oldAgain.packageId),
                reopenedB.syncDao().imports(USER).map { it.packageId }.toSet())
            assertEquals("v2", reopenedC.dao().feature(feature.id)!!.notes)
            assertEquals("C's frontier persists", setOf(cHead),
                frontierOf(reopenedC, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedC, SYNC_FEATURE, feature.id, cHead)
            assertNotNull("the applied v2 import persists", reopenedC.syncDao().importById(v2.packageId))
            assertEquals("C recorded exactly the two packages it processed",
                2, reopenedC.syncDao().imports(USER).size)
        } finally { reopenedB.close(); reopenedC.close() }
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
        // Reopen both receivers: the tombstone, the untouched conflict state, the frontiers,
        // seals and import records all persist.
        val bHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val cHead = frontierOf(c.db, SYNC_FEATURE, feature.id).single()
        val reopenedB = reopenDevice("b")
        val reopenedC = reopenDevice("c")
        try {
            assertNull("B's record stays deleted", reopenedB.dao().feature(feature.id))
            assertNotNull("B's tombstone persists", reopenedB.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals("B's frontier persists", setOf(bHead),
                frontierOf(reopenedB, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedB, SYNC_FEATURE, feature.id, bHead)
            assertNotNull("the original import persists", reopenedB.syncDao().importById(v0.packageId))
            assertNotNull("the deletion import persists", reopenedB.syncDao().importById(deleted.packageId))
            assertEquals("B recorded its two exports plus two delayed copies",
                4, reopenedB.syncDao().imports(USER).size)
            assertEquals("independent", reopenedC.dao().feature(feature.id)!!.notes)
            assertTrue("C's conflict persists", reopenedC.syncDao().conflictList(USER)
                .any { it.recordId == feature.id && it.status == SyncConflict.OPEN })
            assertEquals("C's frontier persists", setOf(cHead),
                frontierOf(reopenedC, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedC, SYNC_FEATURE, feature.id, cHead)
            assertNotNull("C's setup import persists", reopenedC.syncDao().importById(v0.packageId))
            assertNotNull("C's deletion import persists", reopenedC.syncDao().importById(deleted.packageId))
            assertEquals("C recorded exactly the two packages it processed",
                2, reopenedC.syncDao().imports(USER).size)
        } finally { reopenedB.close(); reopenedC.close() }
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
        // Reopen B: the applied deletion, tombstone, frontier, seal and all three import
        // records persist; the delayed delete moved everything exactly once.
        val bHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val reopened = reopenDevice("b")
        try {
            assertNull("the deletion is applied", reopened.dao().feature(feature.id))
            assertNotNull("the tombstone persists", reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals("B's frontier persists", setOf(bHead),
                frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, bHead)
            assertEquals("B's import records persist",
                setOf(v0.packageId, v2.packageId, delayedDelete.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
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

        // Owner policy 2026-12-23 (defect C): a schema-1-shaped package — even one derived
        // from a captured schema-3 file — is rejected outright with no writes; it is no longer
        // merged as stale history. Repeated schema-3 delivery stays idempotent.
        val legacyRecord = v0.records.single { it.recordId == feature.id }.copy(
            schemaVersion = 1, ancestorHashes = emptyList())
        val legacy = v0.copy(packageId = uuid(), schemaVersion = 1, records = listOf(legacyRecord))
        assertThrows(SyncRejectException::class.java) { runBlocking {
            a.sync.importPackage(legacy, USER) } }
        assertEquals("B2", a.dao.feature(feature.id)?.notes)
        assertNull("a rejected package records no import", a.db.syncDao().importById(legacy.packageId))
        assertEquals(0, a.sync.importPackage(b2.copy(packageId = uuid()), USER).conflictsCreated)
        assertEquals("B2", a.dao.feature(feature.id)?.notes)
        // Reopen A and C: the converged B2 state, frontiers, seals and import records
        // persist; the legacy-shaped and repeated packages changed nothing.
        val aHead = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        val cHead = frontierOf(c.db, SYNC_FEATURE, feature.id).single()
        val reopenedA = reopenDevice("a")
        val reopenedC = reopenDevice("c")
        try {
            assertEquals("B2", reopenedA.dao().feature(feature.id)!!.notes)
            assertEquals("A's frontier persists", setOf(aHead),
                frontierOf(reopenedA, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedA, SYNC_FEATURE, feature.id, aHead)
            assertNotNull("A's b2 import persists", reopenedA.syncDao().importById(b2.packageId))
            assertNull("A's rejected legacy-shaped package wrote no import record",
                reopenedA.syncDao().importById(legacy.packageId))
            assertEquals("A recorded b2 and the repeated b2 — the rejected legacy copy wrote nothing",
                2, reopenedA.syncDao().imports(USER).size)
            assertEquals("B2", reopenedC.dao().feature(feature.id)!!.notes)
            assertEquals("C's frontier persists", setOf(cHead),
                frontierOf(reopenedC, SYNC_FEATURE, feature.id))
            assertSealAt(reopenedC, SYNC_FEATURE, feature.id, cHead)
            assertEquals("C's import records persist",
                setOf(v0.packageId, b2.packageId),
                reopenedC.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopenedA.close(); reopenedC.close() }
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
        // Reopen B: the newer state, frontier, seal and import records persist; the delayed
        // older package is recorded as processed without changing anything.
        val bHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals("v2", reopened.dao().feature(feature.id)!!.notes)
            assertEquals("B's frontier persists", setOf(bHead),
                frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, bHead)
            assertNotNull("the newer import persists", reopened.syncDao().importById(newer.packageId))
            assertNotNull("the delayed older import is recorded", reopened.syncDao().importById(older.packageId))
            assertEquals("setup plus both packages", 3, reopened.syncDao().imports(USER).size)
        } finally { reopened.close() }
    }

    @Test fun derivedLinksAreRebuiltOnImportInBothDirections() = runBlocking {
        val category = a.addCategory()
        val simple = a.addFeature(category, "Simple")
        val feature = a.addFeature(category, "Linked", linkedSimpleId = simple.id)
        a.store.save(a.dao.feature(feature.id)!!.copy(githubUrl = "https://github.com/team/test/issues/7"), category.name)
        a.addBug("Crash", linkedItemId = feature.id, issueId = 4242, issueNumber = 7)
        val forwardPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(forwardPkg, USER)
        suspend fun linkSet(device: Device): Set<Triple<String, String, String>> =
            device.db.syncDao().links(USER).map { Triple(it.sourceId, it.target, it.relationship) }.toSet()
        assertTrue(linkSet(b).isNotEmpty())
        assertEquals(linkSet(a), linkSet(b))
        // Reverse direction: B changes a link-bearing field and A derives the same rows.
        b.store.save(b.dao.feature(simple.id)!!.copy(githubUrl = "https://github.com/team/test/issues/8"), category.name)
        val reversePkg = b.sync.exportPackage(USER)
        a.sync.importPackage(reversePkg, USER)
        assertEquals(linkSet(a), linkSet(b))
        assertTrue(linkSet(a).any { it.second == "https://github.com/team/test/issues/8" })
        // §11(8): reopen both devices and prove the rebuilt links and exact imports persist.
        val expectedLinksB = linkSet(b)
        val expectedLinksA = linkSet(a)
        val reopenedB = reopenDevice("b")
        val reopenedA = reopenDevice("a")
        try {
            assertEquals("B's links persist", expectedLinksB,
                reopenedB.syncDao().links(USER).map { Triple(it.sourceId, it.target, it.relationship) }.toSet())
            assertEquals("B's exact import", setOf(forwardPkg.packageId),
                reopenedB.syncDao().imports(USER).map { it.packageId }.toSet())
            assertEquals("A's links persist", expectedLinksA,
                reopenedA.syncDao().links(USER).map { Triple(it.sourceId, it.target, it.relationship) }.toSet())
            assertEquals("A's exact import", setOf(reversePkg.packageId),
                reopenedA.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopenedB.close(); reopenedA.close() }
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
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        // The temporary guard is gone: preview is not blocked, and because both sides
        // changed, the event planner records a conflict instead of refusing the file.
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
        // Reopen B: the recorded row, unchanged frontier and seal, the open conflict and
        // the import record all persist; the duplicate retry wrote nothing.
        val reopened = reopenDevice("b")
        try {
            assertEquals("local recorded", reopened.dao().feature(feature.id)!!.notes)
            assertEquals("frontier persists", setOf(oldHead.eventId),
                frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, oldHead.eventId)
            assertTrue("the conflict persists", reopened.syncDao().conflictList(USER)
                .any { it.recordId == feature.id && it.status == SyncConflict.OPEN })
            assertNotNull("import record persists", reopened.syncDao().importById(pkg.packageId))
            assertEquals("setup plus this package", 2, reopened.syncDao().imports(USER).size)
        } finally { reopened.close() }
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
        val sameContent = b.sync.exportPackage(USER)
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
        // Reopen B: the recorded row, unchanged frontier, seal and expected-head set and the
        // import record all persist.
        val reopened = reopenDevice("b")
        try {
            assertEquals("recorded", reopened.dao().feature(feature.id)!!.notes)
            assertEquals("frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!
            assertEquals("seal persists", sealBefore, sealRow.eventId)
            assertEquals("expected heads match the persisted frontier",
                encodeExpectedHeads(headsBefore.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
            assertNotNull("import record persists", reopened.syncDao().importById(sameContent.packageId))
            assertEquals("setup plus this package", 2, reopened.syncDao().imports(USER).size)
        } finally { reopened.close() }
    }

    @Test fun cleanStartDevicesShareAncestryForOneRecordAndNeverDivergeIntoUnrelatedBaselines() = runBlocking {
        // Defect D / D4-3 analysis: could two clean-start devices create unrelated parentless
        // baseline heads for the SAME logical record (the auditor's false-conflict sequence)?
        // In the supported lifecycle the answer is no, for two reasons this test pins:
        // 1. every creation goes through the coordinator, which seals a create event with an
        //    empty parent set (not an unsealed row needing a baseline), and
        // 2. a second device can only obtain the same source ID by importing, which fast-
        //    forwards onto the SAME head rather than creating a second parentless baseline.
        val (aFeature, aCategory) = a.syncedFeature("Shared")
        val aClaim = a.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, aFeature.id).single()
        val aFrontier = a.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, aClaim.logicalId)
        assertEquals("the create event is the single sealed head", 1, aFrontier.size)
        val aEvent = a.db.syncEventDao().event(aFrontier.single().eventId)!!
        assertEquals("create", aEvent.operation)
        assertEquals("a create event starts with no parents",
            emptyList<String>(), a.db.syncEventDao().parents(aEvent.eventId).map { it.parentEventId })
        assertFalse("creation seals known ancestry — no baseline needed", aEvent.ancestryUnknown)
        assertNotNull("creation writes a seal", a.db.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, aFeature.id))
        // A second clean start creates its OWN record under its own category: a fresh uuid
        // source ID, so two clean starts never yield two identities for one logical record.
        val bCategory = b.addCategory("Shared B")
        val bFeature = b.addFeature(bCategory, "Shared")
        assertNotEquals("clean starts mint distinct source IDs", aFeature.id, bFeature.id)
        // The only way to put A's record on B is an import — which shares the head.
        val imported = a.exportTo(b)
        assertFalse(imported.blocked)
        val bFrontier = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE,
            b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, aFeature.id).single().logicalId)
        assertEquals("B fast-forwards onto A's head instead of a second baseline",
            aEvent.eventId, bFrontier.single().eventId)
        // The auditor's sequence from there: a one-sided edit on B parents onto the shared
        // head, so importing it back into A is a fast-forward — no false conflict.
        b.store.save(b.dao.feature(aFeature.id)!!.copy(notes = "B1"), aCategory.name)
        val bHead = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE,
            b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, aFeature.id).single().logicalId)
            .single().eventId
        assertEquals("the edit is a child of the shared head",
            listOf(aEvent.eventId), b.db.syncEventDao().parents(bHead).map { it.parentEventId })
        val back = b.exportTo(a)
        assertEquals("no false conflict after shared join", 0, back.conflictsCreated)
        assertEquals("B1", a.dao.feature(aFeature.id)!!.notes)
        // The only way to produce unrelated parentless baselines for one logical record is a
        // raw DAO write (test-only; exportPackage refuses such workspaces). The baseline
        // exclusion tests pin what happens then: an honest boundary/conflict, never a tie-
        // break or invented ancestry (no timestamp/revision/device-ID/payload tie-break).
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
        // §11(8): reopen B and prove the applied record, B's tracked history and the
        // exact import persist (the event path keeps frontier set + seal aligned).
        // The record belongs to REPO2, so its claim, heads and seal are keyed by REPO2.
        val otherClaim = b.db.syncEventDao().sources(USER, REPO2, SYNC_CATEGORY, other.id).single()
        val otherFrontier = b.db.syncEventDao().heads(USER, REPO2, SYNC_CATEGORY, otherClaim.logicalId)
            .map { it.eventId }.toSet()
        val reopened = reopenDevice("b")
        try {
            assertEquals("the unrelated category lands", other.id,
                reopened.syncDao().categoryById(other.id)!!.id)
            assertEquals("B's tracked category survives", "Recorded",
                reopened.syncDao().categoryById(category.id)!!.name)
            assertEquals("the frontier persists", otherFrontier,
                reopened.syncEventDao().heads(USER, REPO2, SYNC_CATEGORY, otherClaim.logicalId)
                    .map { it.eventId }.toSet())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO2, SYNC_CATEGORY, other.id)!!
            assertTrue("the seal names a persisted head", sealRow.eventId in otherFrontier)
            assertEquals("the expected heads match the frontier", encodeExpectedHeads(otherFrontier), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
            assertNotNull("the exact import is recorded", reopened.syncDao().importById(pkg.packageId))
        } finally { reopened.close() }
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
        // Reopen B: the recorded row, its moved frontier and seal and the setup import
        // persist; the refused package wrote no import record.
        val claimNow = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val headsNow = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claimNow.logicalId)
            .map { it.eventId }.sorted()
        val sealNow = b.db.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!.eventId
        val reopened = reopenDevice("b")
        try {
            assertEquals("the recorded row persists", after, reopened.dao().feature(feature.id))
            assertNull("the refused import wrote no record", reopened.syncDao().importById(pkg.packageId))
            assertEquals("the setup import persists", 1, reopened.syncDao().imports(USER).size)
            assertEquals("frontier persists", headsNow,
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claimNow.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!
            assertEquals("seal persists", sealNow, sealRow.eventId)
            assertEquals("expected heads match the persisted frontier",
                encodeExpectedHeads(headsNow.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
        } finally { reopened.close() }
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
        // Reopen B: both resolutions, the two-head frontier and the seal naming the accepted
        // child persist; no import ever happened, so no import record may exist.
        val reopened = reopenDevice("b")
        try {
            assertEquals("Remote", reopened.syncDao().categoryById(category.id)!!.name)
            assertEquals("frontier persists", headsAfterAccept,
                reopened.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_CATEGORY, category.id)!!
            assertEquals("seal names the accepted child", child, sealRow.eventId)
            assertEquals("expected heads match the persisted frontier",
                encodeExpectedHeads(headsAfterAccept.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
            assertEquals("the accepted resolution persists", SyncConflict.ACCEPTED_REMOTE,
                reopened.syncDao().conflict("event-protected-conflict")!!.resolution)
            assertEquals("the kept-local resolution persists", SyncConflict.KEPT_LOCAL,
                reopened.syncDao().conflict("event-kept-conflict")!!.resolution)
            assertTrue("this test imports nothing", reopened.syncDao().imports(USER).isEmpty())
        } finally { reopened.close() }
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
        val pkg = a.sync.exportPackage(USER)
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
        // Reopen B: the local row, untouched frontier and seal, the open remap conflict and
        // the import record all persist; no foreign row appears.
        val reopened = reopenDevice("b")
        try {
            assertEquals("the local row survives", before, reopened.dao().bug(local.id))
            assertNull("no foreign row is created", reopened.dao().bug(foreign.id))
            assertEquals("frontier persists", setOf(oldHead.eventId),
                frontierOf(reopened, SYNC_BUG, local.id))
            assertSealAt(reopened, SYNC_BUG, local.id, oldHead.eventId)
            assertTrue("the remap conflict persists", reopened.syncDao().conflictList(USER)
                .any { it.recordId == local.id && it.status == SyncConflict.OPEN })
            assertNotNull("import record persists", reopened.syncDao().importById(pkg.packageId))
            assertEquals("exactly the remap package", 1, reopened.syncDao().imports(USER).size)
        } finally { reopened.close() }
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
        // Reopen B: the restored row, its frontier and seal and the setup import persist; the
        // refused package wrote no import record.
        val claimNow = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val headsNow = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claimNow.logicalId)
            .map { it.eventId }.sorted()
        val sealNow = b.db.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!.eventId
        val reopened = reopenDevice("b")
        try {
            assertEquals("the restored row persists", original, reopened.dao().feature(feature.id)!!.notes)
            assertNull("the refused import wrote no record", reopened.syncDao().importById(pkg.packageId))
            assertEquals("the setup import persists", 1, reopened.syncDao().imports(USER).size)
            assertEquals("frontier persists", headsNow,
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claimNow.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!
            assertEquals("seal persists", sealNow, sealRow.eventId)
            assertEquals("expected heads match the persisted frontier",
                encodeExpectedHeads(headsNow.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
        } finally { reopened.close() }
    }

    @Test fun baselineBetweenPreviewAndRetryDoesNotRefuseTheConfirmedImport() = runBlocking {
        val category = CategoryPayload(uuid(), USER, REPO, "Timers", "Add:timers", ADD, 1, 1_000)
        val feature = FeaturePayload(uuid(), USER, REPO, "Orphan", ADD, "missing-category", "", "Simple",
            "Idea", "Medium", "", "", "", "", "", "", "", "", "", null, "Medium", "", "", false,
            1, 1_000, 1_000, "Local only")
        // Schema-3 carrier (defect C): same content as events; the missing category still
        // surfaces as the planner's dependency problem.
        val catSource = WireSource(USER, REPO, SYNC_CATEGORY, category.id)
        val featSource = WireSource(USER, REPO, SYNC_FEATURE, feature.id)
        val catLogical = logicalIdFor(RecordKey(USER, REPO, SYNC_CATEGORY, category.id))
        val featLogical = logicalIdFor(RecordKey(USER, REPO, SYNC_FEATURE, feature.id))
        val catEvent = wire(catSource, catLogical, "create", emptyList(),
            payloadJsonOf(SYNC_CATEGORY, categoryPayloadJson(category)))
        val featEvent = wire(featSource, featLogical, "create", emptyList(),
            payloadJsonOf(SYNC_FEATURE, featurePayloadJson(feature)))
        val pkg = eventPackage(listOf(catEvent, featEvent),
            listOf(WireHead(catLogical, catEvent.eventId), WireHead(featLogical, featEvent.eventId)))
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
        // Reopen B: the blocked package wrote no import record and no incoming row, while
        // B's own baselined category, frontier and seal persist.
        val localCategory = b.dao.categories(USER).first().single()
        val localHead = frontierOf(b.db, SYNC_CATEGORY, localCategory.id).single()
        val reopened = reopenDevice("b")
        try {
            assertNull("the blocked import wrote no record", reopened.syncDao().importById(pkg.packageId))
            assertTrue("no imports at all", reopened.syncDao().imports(USER).isEmpty())
            assertNull("the incoming category was never created", reopened.syncDao().categoryById(category.id))
            assertEquals("B's local category persists", "Local",
                reopened.syncDao().categoryById(localCategory.id)!!.name)
            assertEquals(setOf(localHead), frontierOf(reopened, SYNC_CATEGORY, localCategory.id))
            assertSealAt(reopened, SYNC_CATEGORY, localCategory.id, localHead)
        } finally { reopened.close() }
    }

    @Test fun importedTombstoneForUnknownRecordCreatesADeletedBoundary() = runBlocking {
        // A record this device has never seen: only its tombstone arrives. Schema-3 only
        // (defect C): the deletion travels as a parentless, ancestry-unknown checkpoint
        // event — the event path's equivalent of the old schema-2 import boundary.
        val gone = CategoryPayload(uuid(), USER, REPO, "Gone", "Add:gone", ADD, 1, 1_000)
        val payload = payloadJsonOf(SYNC_CATEGORY, categoryPayloadJson(gone))
        val source = WireSource(USER, REPO, SYNC_CATEGORY, gone.id)
        val logical = logicalIdFor(RecordKey(USER, REPO, SYNC_CATEGORY, gone.id))
        val tomb = wire(source, logical, "checkpoint", emptyList(), payload,
            deleted = true, unknown = true)
        val pkg = eventPackage(listOf(tomb), listOf(WireHead(logical, tomb.eventId)))
        val result = b.sync.importPackage(pkg, USER)
        assertEquals(1, result.deletions)
        assertNull("no live row", b.categoryById(gone.id))
        assertNotNull("the tombstone persists locally", b.db.syncDao().tombstone(SYNC_CATEGORY, gone.id))
        // Heads are keyed by the record's deterministic logical identity, not its source ID.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, gone.id).single()
        assertEquals(logical, claim.logicalId)
        val heads = b.db.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, logical)
        assertEquals("the incoming checkpoint is the only head", 1, heads.size)
        val head = b.db.syncEventDao().event(heads.single().eventId)!!
        assertEquals("checkpoint", head.operation)
        assertTrue("boundary ancestry unknown", head.ancestryUnknown)
        val loaded = StoredWireEventCodec.load(head, b.db.syncEventDao().parents(head.eventId))
        assertTrue("boundary is deleted", loaded.deleted)
        // The seal names the incoming head; the event path writes no legacy import boundary.
        val seal = b.db.syncEventDao().alignment(USER, REPO, SYNC_CATEGORY, gone.id)!!
        assertEquals(head.eventId, seal.eventId)
        assertNull("the seal is not faulted", seal.reason)
        assertNull("no legacy import boundary", b.db.syncEventDao().checkpoint(
            USER, REPO, SYNC_CATEGORY, gone.id, "import:${pkg.packageId}", b.sync.deviceId()))
        assertNotNull("import recorded", b.db.syncDao().importById(pkg.packageId))
        // §11(8): reopen B and prove the tombstone, checkpoint head, seal and exact
        // import persist.
        val reopened = reopenDevice("b")
        try {
            assertNull("no live row", reopened.syncDao().categoryById(gone.id))
            assertNotNull("the tombstone persists", reopened.syncDao().tombstone(SYNC_CATEGORY, gone.id))
            assertEquals("the head persists", setOf(head.eventId),
                reopened.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, logical).map { it.eventId }.toSet())
            assertEquals("the seal persists", head.eventId,
                reopened.syncEventDao().alignment(USER, REPO, SYNC_CATEGORY, gone.id)!!.eventId)
            assertNotNull("the exact import is recorded", reopened.syncDao().importById(pkg.packageId))
        } finally { reopened.close() }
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
        // Owner policy 2026-12-23 (defect C): the default schema-3 export carries the
        // deletion as a real delete event with the unlink update alongside it.
        val pkg = a.sync.exportPackage(USER)
        val plan = b.sync.preview(pkg, USER)
        assertTrue("deletion planned", plan.deletions.any { it.canonicalId == doomed.id })
        assertTrue("no dependency problems: ${plan.problems}", plan.problems.isEmpty())
        val result = b.sync.importPackage(pkg, USER, plan)
        assertEquals(1, result.deletions)
        assertNull("feature deleted", b.dao.feature(doomed.id))
        // The deletion is the package's own delete event: one head, known ancestry, no
        // parentless import boundary (the event path never writes one).
        val doomedClaim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, doomed.id).single()
        val doomedHeads = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, doomedClaim.logicalId)
        assertEquals("the incoming delete head is the only head", 1, doomedHeads.size)
        val deleteEvent = b.db.syncEventDao().event(doomedHeads.single().eventId)!!
        assertEquals("delete", deleteEvent.operation)
        assertFalse("ancestry is known", deleteEvent.ancestryUnknown)
        assertNull("no legacy import boundary", b.db.syncEventDao().checkpoint(
            USER, REPO, SYNC_FEATURE, doomed.id, "import:${pkg.packageId}", b.sync.deviceId()))
        // The unlink write moved the bug's seal onto the package's own unlink edit.
        val bugClaim = b.db.syncEventDao().sources(USER, REPO, SYNC_BUG, linker.id).single()
        val bugHeads = b.db.syncEventDao().heads(USER, REPO, SYNC_BUG, bugClaim.logicalId)
        val bugSeal = b.db.syncEventDao().alignment(USER, REPO, SYNC_BUG, linker.id)!!.eventId
        assertNotNull("bug sealed", bugSeal)
        assertTrue("bug seal is a head", bugSeal!! in bugHeads.map { it.eventId })
        assertEquals("the incoming unlink head is the only head", 1, bugHeads.size)
        // The unlink travels as the package's ordinary edit event (the event vocabulary has
        // no separate "unlink" operation — the unlink is carried in the payload).
        assertEquals("edit", b.db.syncEventDao().event(bugSeal!!)!!.operation)
        assertNull("bug unlinked", b.dao.bug(linker.id)!!.linkedItemId)
        assertNotNull("import recorded", b.db.syncDao().importById(pkg.packageId))
        // §11(8): reopen B and prove the applied deletion, unlink, heads, seals and exact
        // import persist on the event path.
        val deviceId = b.sync.deviceId()
        val doomedFrontier = frontierOf(b.db, SYNC_FEATURE, doomed.id)
        val bugHeadSet = bugHeads.map { it.eventId }.toSet()
        val reopened = reopenDevice("b")
        try {
            assertNull("the feature stays deleted", reopened.dao().feature(doomed.id))
            assertNull("the bug stays unlinked", reopened.dao().bug(linker.id)!!.linkedItemId)
            assertEquals("the frontier persists", doomedFrontier, frontierOf(reopened, SYNC_FEATURE, doomed.id))
            assertEquals("the delete head persists", setOf(deleteEvent.eventId),
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, doomedClaim.logicalId).map { it.eventId }.toSet())
            assertEquals("the bug head set persists", bugHeadSet,
                reopened.syncEventDao().heads(USER, REPO, SYNC_BUG, bugClaim.logicalId).map { it.eventId }.toSet())
            val bugSealAfter = reopened.syncEventDao().alignment(USER, REPO, SYNC_BUG, linker.id)!!.eventId
            assertEquals("the bug seal persists", bugSeal, bugSealAfter)
            assertNotNull("the exact import is recorded", reopened.syncDao().importById(pkg.packageId))
        } finally { reopened.close() }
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
        // §11(8): reopen B and prove the aborted import still left nothing behind.
        val deviceId = b.sync.deviceId()
        val reopened = reopenDevice("b")
        try {
            assertNotNull("the feature still exists", reopened.dao().feature(feature.id))
            assertNull("no tombstone", reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertNull("no import record", reopened.syncDao().importById(pkg.packageId))
            assertEquals("seal unchanged after reopen", sealBefore,
                reopened.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id))
            assertEquals("heads unchanged after reopen", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, logical))
            assertNull("no boundary", reopened.syncEventDao()
                .checkpoint(USER, REPO, SYNC_FEATURE, feature.id, "import:${pkg.packageId}", deviceId))
        } finally { reopened.close() }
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
        // §11(8): reopen B and prove the aborted import still left nothing behind.
        val reopened = reopenDevice("b")
        try {
            assertNull("the independent category did not land", reopened.syncDao().categoryById(lateCategory.id))
            assertEquals("Local bug", reopened.dao().bug(local.id)!!.title)
            assertEquals("recorded notes", reopened.dao().bug(local.id)!!.notes)
            assertNull("the foreign bug did not land", reopened.dao().bug(foreign.id))
            assertTrue("no conflicts", reopened.syncDao().conflictList(USER).isEmpty())
            assertNull("no import record", reopened.syncDao().importById(pkg.packageId))
            assertEquals("heads unchanged after reopen", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_BUG, claim.logicalId))
            assertEquals("the seal is unchanged", headsBefore.single().eventId,
                reopened.syncEventDao().alignment(USER, REPO, SYNC_BUG, local.id)!!.eventId)
        } finally { reopened.close() }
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
        // §11(8): reopen B and prove the legacy boundary, heads, seal and source claim
        // persist (this test drives the recorder directly, so no import record exists).
        val reopened = reopenDevice("b")
        try {
            assertEquals("Imported", reopened.syncDao().categoryById(local.id)!!.name)
            assertEquals("the boundary head set persists", headsAfter.toSet(),
                reopened.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId).map { it.eventId }.toSet())
            assertEquals("the boundary seal persists", boundaryId,
                reopened.syncEventDao().alignment(USER, REPO, SYNC_CATEGORY, local.id)!!.eventId)
            assertTrue("the boundary stays parentless", reopened.syncEventDao().parents(boundaryId).isEmpty())
            assertEquals("exactly one source claim", 1,
                reopened.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, local.id).size)
        } finally { reopened.close() }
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
        // §11(8): reopen B and prove the skip-all import persists without moving anything.
        val deviceId = b.sync.deviceId()
        val categoryHead = frontierOf(b.db, SYNC_CATEGORY, category.id).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals("the feature persists", "Timer presets",
                reopened.dao().features(USER).first().single().title)
            assertNotNull("the category persists", reopened.syncDao().categoryById(category.id))
            assertEquals("the frontier persists", setOf(categoryHead),
                frontierOf(reopened, SYNC_CATEGORY, category.id))
            assertSealAt(reopened, SYNC_CATEGORY, category.id, categoryHead)
            assertNotNull("the skip import is recorded", reopened.syncDao().importById(pkg.packageId))
            assertNull("skipped keys record no boundary", reopened.syncEventDao()
                .checkpoint(USER, REPO, SYNC_CATEGORY, category.id, "import:${pkg.packageId}", deviceId))
            assertTrue("no conflicts", reopened.syncDao().conflictList(USER).isEmpty())
        } finally { reopened.close() }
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
        // §11(8): reopen B and prove the applied rows, frontier, seal and import persist.
        val deviceId = b.sync.deviceId()
        val appliedHead = heads.single().eventId
        val reopened = reopenDevice("b")
        try {
            assertEquals("edited on A", reopened.dao().feature(feature.id)!!.notes)
            assertNotNull("the category persists", reopened.syncDao().categoryById(category.id))
            assertEquals("the frontier persists", setOf(appliedHead),
                frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, appliedHead)
            assertNotNull("the exact import is recorded", reopened.syncDao().importById(pkg.packageId))
            assertNull("applied keys carry no boundary", reopened.syncEventDao()
                .checkpoint(USER, REPO, SYNC_FEATURE, feature.id, "import:${pkg.packageId}", deviceId))
        } finally { reopened.close() }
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
        // Reopen B: the local row, untouched frontier, seal, open conflict and the import
        // record all persist.
        val reopened = reopenDevice("b")
        try {
            assertEquals("B's edit survives reopen", "B version", reopened.dao().feature(feature.id)!!.notes)
            val claimAfter = reopened.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
            assertEquals("frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claimAfter.logicalId)
                    .map { it.eventId }.sorted())
            assertSealAt(reopened, SYNC_FEATURE, feature.id, headsBefore.single())
            assertTrue("conflict persists", reopened.syncDao().conflictList(USER)
                .any { it.conflictKey == conflict.conflictKey })
            assertNotNull("import record persists", reopened.syncDao().importById(pkg.packageId))
        } finally { reopened.close() }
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
        // §11(8): reopen B and prove the fast-forwarded content, frontier, seal and
        // import persist.
        val deviceId = b.sync.deviceId()
        val appliedHead = heads.single().eventId
        val reopened = reopenDevice("b")
        try {
            assertEquals("A v2", reopened.dao().feature(feature.id)!!.notes)
            assertEquals("the frontier persists", setOf(appliedHead),
                frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, appliedHead)
            assertNotNull("the exact import is recorded", reopened.syncDao().importById(pkg.packageId))
            assertNull("no import boundary", reopened.syncEventDao()
                .checkpoint(USER, REPO, SYNC_FEATURE, feature.id, "import:${pkg.packageId}", deviceId))
        } finally { reopened.close() }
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
        // §11(8): reopen B and prove the tombstone, delete head, seal and import persist.
        val deviceId = b.sync.deviceId()
        val appliedHead = heads.single().eventId
        val reopened = reopenDevice("b")
        try {
            assertNull("feature stays deleted", reopened.dao().feature(feature.id))
            assertNotNull("the tombstone persists", reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals("the delete head is still the frontier", setOf(appliedHead),
                frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, appliedHead)
            assertNotNull("the exact import is recorded", reopened.syncDao().importById(pkg.packageId))
            assertNull("no import boundary", reopened.syncEventDao()
                .checkpoint(USER, REPO, SYNC_FEATURE, feature.id, "import:${pkg.packageId}", deviceId))
        } finally { reopened.close() }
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
        // Reopen B: the successor's frontier, seal and both import records persist; the
        // stale package was recorded as processed but changed nothing.
        val expectedHead = frontierOf(b.db, SYNC_CATEGORY, category.id).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals("Temporary", reopened.syncDao().categoryById(category.id)!!.name)
            assertEquals("the successor's head is still the single frontier",
                setOf(expectedHead), frontierOf(reopened, SYNC_CATEGORY, category.id))
            assertSealAt(reopened, SYNC_CATEGORY, category.id, expectedHead)
            assertNotNull("the applied import persists", reopened.syncDao().importById(second.packageId))
            assertNotNull("the skipped import is recorded too", reopened.syncDao().importById(first.packageId))
        } finally { reopened.close() }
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
        // §11(8): reopen B and prove the tombstone, delete head, seal and import persist.
        val deviceId = b.sync.deviceId()
        val appliedHead = heads.single().eventId
        val reopened = reopenDevice("b")
        try {
            assertNull("no live row", reopened.dao().feature(feature.id))
            assertNotNull("the tombstone persists", reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            assertEquals("the delete head is still the frontier", setOf(appliedHead),
                frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, appliedHead)
            assertNotNull("the exact import is recorded", reopened.syncDao().importById(pkg.packageId))
            assertNull("no import boundary", reopened.syncEventDao()
                .checkpoint(USER, REPO, SYNC_FEATURE, feature.id, "import:${pkg.packageId}", deviceId))
        } finally { reopened.close() }
    }

    @Test fun packageWhoseGraphDisagreesWithItsRecordsIsRejectedWithoutWrites() = runBlocking {
        val category = a.addCategory()
        val feature = a.addFeature(category, "Gate check")
        // B has its own data, so "nothing was written" is a meaningful snapshot.
        val seeded = b.addCategory("Seeded")
        val full = a.sync.exportPackage(USER)
        val graph = full.eventGraph!!
        // Drop the feature source's heads: §5.1 says records and graph disagree, so the
        // entry points must reject the package outright — no schema-2 planner, no writes
        // (Stage 4 targeted corrections). validate() still passes: the carrier itself is
        // structurally sound; the usable-event-path gate is what refuses it.
        val featureSource = WireSource(USER, REPO, SYNC_FEATURE, feature.id)
        val broken = full.copy(eventGraph = graph.copy(
            heads = graph.heads.filter { head ->
                graph.events.first { it.eventId == head.eventId }.source != featureSource
            }))
        SyncPackageCodec.validate(broken)
        assertFalse(eventPathUsable(broken))
        val before = b.snapshot()
        // Reaching this message (never a MergePlan) proves preview refused before planning:
        // SyncMergePlanner.plan would have returned a plan, not thrown this rejection.
        val previewError = assertThrows(SyncRejectException::class.java) {
            runBlocking { b.sync.preview(broken, USER) }
        }
        assertTrue("${previewError.message}", previewError.message!!.contains("records and event history disagree"))
        val importError = assertThrows(SyncRejectException::class.java) {
            runBlocking { b.sync.importPackage(broken, USER) }
        }
        assertEquals("preview and import share the same pre-transaction gate",
            previewError.message, importError.message)
        assertEquals("no writes on any rejection path", before, b.snapshot())
        assertNull("no addition lands", b.dao.feature(feature.id))
        assertEquals("B's own data survives", "Seeded", b.categoryById(seeded.id)!!.name)
        assertNull("no import record", b.db.syncDao().importById(broken.packageId))
        assertNull("no legacy boundary", b.db.syncEventDao().checkpoint(
            USER, REPO, SYNC_FEATURE, feature.id, "import:${broken.packageId}", b.sync.deviceId()))
        val deviceId = b.sync.deviceId()
        // §11(8): reopen B and prove nothing of the package arrived.
        val reopened = reopenDevice("b")
        try {
            assertNull("no feature addition", reopened.dao().feature(feature.id))
            assertEquals("B's own category survives", "Seeded",
                reopened.syncDao().categoryById(seeded.id)!!.name)
            assertNull("still no import record", reopened.syncDao().importById(broken.packageId))
            assertNull("still no legacy boundary", reopened.syncEventDao().checkpoint(
                USER, REPO, SYNC_FEATURE, feature.id, "import:${broken.packageId}", deviceId))
        } finally { reopened.close() }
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
        // Reopen B: the surviving row, untouched frontier, seal, open conflict and the
        // import record all persist.
        val reopened = reopenDevice("b")
        try {
            assertEquals("B kept editing", reopened.dao().feature(feature.id)!!.notes)
            assertNull("no tombstone", reopened.syncDao().tombstone(SYNC_FEATURE, feature.id))
            val claimAfter = reopened.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
            assertEquals("frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claimAfter.logicalId)
                    .map { it.eventId }.sorted())
            assertSealAt(reopened, SYNC_FEATURE, feature.id, headsBefore.single())
            assertTrue("conflict persists", reopened.syncDao().conflictList(USER)
                .any { it.conflictKey == conflict.conflictKey })
            assertNotNull("import record persists", reopened.syncDao().importById(pkg.packageId))
        } finally { reopened.close() }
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
        // Reopen B: the refused package must have written no import record, while B's own
        // row, frontier and seal persist untouched.
        val localHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val reopened = reopenDevice("b")
        try {
            assertEquals("B local edit", reopened.dao().feature(feature.id)!!.notes)
            assertNull("the refused import wrote no record", reopened.syncDao().importById(pkg.packageId))
            assertTrue("the earlier setup import persists", reopened.syncDao().imports(USER).isNotEmpty())
            assertEquals("B's frontier persists", setOf(localHead),
                frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, localHead)
        } finally { reopened.close() }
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
        // Reopen B: the confirmed import record, both baselined rows, their frontiers and
        // seals all persist.
        val catHead = frontierOf(b.db, SYNC_CATEGORY, category.id).single()
        val featHead = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val reopened = reopenDevice("b")
        try {
            assertNotNull("import record persists", reopened.syncDao().importById(pkg.packageId))
            assertEquals("Timers", reopened.syncDao().categoryById(category.id)!!.name)
            assertEquals("original", reopened.dao().feature(feature.id)!!.notes)
            assertEquals("category frontier persists", setOf(catHead),
                frontierOf(reopened, SYNC_CATEGORY, category.id))
            assertSealAt(reopened, SYNC_CATEGORY, category.id, catHead)
            assertEquals("feature frontier persists", setOf(featHead),
                frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, featHead)
        } finally { reopened.close() }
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
        // Reopen B: the first import's record, row, frontier and seal persist; the duplicate
        // attempt wrote nothing extra.
        val catHead = frontierOf(b.db, SYNC_CATEGORY, category.id).single()
        val reopened = reopenDevice("b")
        try {
            assertNotNull("the first import's record persists", reopened.syncDao().importById(pkg.packageId))
            assertEquals("Timers", reopened.syncDao().categoryById(category.id)!!.name)
            assertEquals("frontier persists", setOf(catHead),
                frontierOf(reopened, SYNC_CATEGORY, category.id))
            assertSealAt(reopened, SYNC_CATEGORY, category.id, catHead)
            assertEquals("the duplicate changed nothing", 1, reopened.syncDao().imports(USER).size)
        } finally { reopened.close() }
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
        // Reopen B: the blocked package must have written no import record, while B's own
        // row, frontier and seal persist untouched.
        val bCategory = b.dao.categories(USER).first().single()
        val localHead = frontierOf(b.db, SYNC_CATEGORY, bCategory.id).single()
        val reopened = reopenDevice("b")
        try {
            assertNull("the blocked import wrote no record", reopened.syncDao().importById(pkg.packageId))
            assertEquals("B's own row is untouched", bCategory.name,
                reopened.syncDao().categoryById(bCategory.id)!!.name)
            assertEquals("B's frontier persists", setOf(localHead),
                frontierOf(reopened, SYNC_CATEGORY, bCategory.id))
            assertSealAt(reopened, SYNC_CATEGORY, bCategory.id, localHead)
        } finally { reopened.close() }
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
            assertNotNull(reopened.syncDao().importById(pkg.packageId))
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
            assertNotNull(reopened.syncDao().importById(pkg.packageId))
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
            assertNotNull(reopened.syncDao().importById(pkg.packageId))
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
            assertTrue("import records persist", reopened.syncDao().imports(USER).isNotEmpty())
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
            assertTrue("import records persist", reopened.syncDao().imports(USER).isNotEmpty())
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
            assertSealAt(reopened, SYNC_FEATURE, feature.id, afterEdit.single())
            assertTrue("import records persist", reopened.syncDao().imports(USER).isNotEmpty())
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
        val finalFrontier = frontierOf(b.db, SYNC_FEATURE, feature.id)
        val reopened = reopenDevice("b")
        try {
            assertEquals(2, reopened.syncDao().conflictList(USER).size)
            assertEquals(SyncConflict.RESOLVED, reopened.syncDao().conflict(first.id)!!.status)
            assertEquals(SyncConflict.OPEN, reopened.syncDao().conflict(second.id)!!.status)
            assertEquals("B1", reopened.dao().feature(feature.id)!!.notes)
            assertEquals("the frontier persists", finalFrontier, frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, finalFrontier.single())
            assertTrue("import records persist", reopened.syncDao().imports(USER).isNotEmpty())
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
            assertSealAt(reopened, SYNC_BUG, bug.id, headsAfterDelete.single())
            assertTrue("import records persist", reopened.syncDao().imports(USER).isNotEmpty())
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
            assertNotNull(reopened.syncDao().importById(pkg.packageId))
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
            assertNotNull(reopened.syncDao().importById(pkg.packageId))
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
            assertSealAt(reopened, SYNC_CATEGORY, category.id, headsBefore.single())
            assertNotNull(reopened.syncDao().importById(pkg.packageId))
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
            assertSealAt(reopened, SYNC_CATEGORY, category.id, headsBefore.single())
            assertNotNull(reopened.syncDao().importById(pkg.packageId))
        } finally { reopened.close() }
    }

    // ------------------------------------------------- P7: CV convergence permutations (plan section 9)
    // Delivery-order permutations over two and three devices, and resolution that joins an
    // unknown boundary. Every scenario runs through the real exportPackage/importPackage/
    // resolveConflict entry points against Room databases and compares persisted logical
    // state: rows, tombstones, immutable event bytes, parent edges, frontiers, seals,
    // conflicts and import records.

    private val allTables = listOf(
        "users", "repos", "categories", "features", "heavy_bugs", "links", "remote_issues",
        "sync_tombstones", "sync_meta", "sync_events", "sync_event_parents", "sync_event_heads",
        "sync_logical_identities", "sync_source_identities", "sync_projections",
        "sync_identity_decisions", "sync_identity_members", "sync_identity_proposals",
        "sync_legacy_checkpoints", "sync_record_alignment", "sync_write_journal",
        "sync_conflicts", "sync_imports", "sync_import_receipts", "sync_state", "sync_device",
    )

    /** Raw dump of every app table for exact before/after equality proofs. */
    private fun fullDump(db: TrackerDatabase): String = buildString {
        for (table in allTables) {
            appendLine("-- $table")
            db.openHelper.readableDatabase.query("SELECT * FROM $table ORDER BY rowid").use { c ->
                while (c.moveToNext()) {
                    appendLine((0 until c.columnCount).joinToString("|") { c.getString(it) ?: "<null>" })
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Canonical fingerprint (CV1/CV2). Volatile values are normalized ONLY in
    // the explicitly whitelisted table/column pairs below; every other column
    // is compared exactly after role-mapping known IDs to stable labels. A
    // content-digest cell is replaced by the label of the stored version bytes
    // it commits to - never a constant - so a wrong, swapped or corrupted
    // digest still changes the fingerprint. cvCanonicalFingerprintDetectsProtectedDifferences
    // proves every protected class is detected, and the integrity helpers at
    // the bottom of this section pin the exact derivation of each digested
    // column independently of the fingerprint.
    // ---------------------------------------------------------------------

    private enum class Volatile {
        /** Clock-generated write time: wall-clock differs per schedule run. */
        TIMESTAMP,
        /** Content digest: replaced by the label of the version bytes it commits to. */
        HASH,
        /** Payload bytes: only embedded clock fields collapse; all else exact. */
        PAYLOAD_CELL,
        /** Per-import trace counts and the package-bytes digest. */
        SUMMARY,
        /** Which package landed last is delivery-order bookkeeping. */
        LAST_PACKAGE,
        /** Package-bytes digest not derivable from stored rows. */
        PACKAGE_DIGEST,
    }

    private val volatileColumns: Map<String, Map<String, Volatile>> = mapOf(
        "users" to mapOf("createdAt" to Volatile.TIMESTAMP),
        "repos" to mapOf("lastSyncedAt" to Volatile.TIMESTAMP),
        "categories" to mapOf(
            "sortOrder" to Volatile.TIMESTAMP, "createdAt" to Volatile.TIMESTAMP),
        "features" to mapOf(
            "sortOrder" to Volatile.TIMESTAMP, "createdAt" to Volatile.TIMESTAMP,
            "updatedAt" to Volatile.TIMESTAMP),
        "heavy_bugs" to mapOf(
            "createdAt" to Volatile.TIMESTAMP, "updatedAt" to Volatile.TIMESTAMP),
        "sync_meta" to mapOf(
            "modifiedAt" to Volatile.TIMESTAMP, "contentHash" to Volatile.HASH,
            "baseHash" to Volatile.HASH, "previousHash" to Volatile.HASH,
            "ancestorHashesJson" to Volatile.HASH),
        "sync_tombstones" to mapOf(
            "modifiedAt" to Volatile.TIMESTAMP, "payloadJson" to Volatile.PAYLOAD_CELL,
            "baseHash" to Volatile.HASH, "previousHash" to Volatile.HASH,
            "ancestorHashesJson" to Volatile.HASH),
        "sync_conflicts" to mapOf(
            "createdAt" to Volatile.TIMESTAMP, "resolvedAt" to Volatile.TIMESTAMP,
            "localModifiedAt" to Volatile.TIMESTAMP, "remoteModifiedAt" to Volatile.TIMESTAMP,
            "localPayloadJson" to Volatile.PAYLOAD_CELL,
            "remotePayloadJson" to Volatile.PAYLOAD_CELL,
            "remoteBaseHash" to Volatile.HASH, "remotePreviousHash" to Volatile.HASH,
            "remoteAncestorHashesJson" to Volatile.HASH),
        "sync_imports" to mapOf(
            "importedAt" to Volatile.TIMESTAMP, "summary" to Volatile.SUMMARY),
        "sync_state" to mapOf(
            "lastExportAt" to Volatile.TIMESTAMP, "lastImportAt" to Volatile.TIMESTAMP,
            "lastRejectedAt" to Volatile.TIMESTAMP,
            "lastExportPackageId" to Volatile.LAST_PACKAGE,
            "lastImportPackageId" to Volatile.LAST_PACKAGE),
        "sync_device" to mapOf("createdAt" to Volatile.TIMESTAMP),
        "sync_events" to mapOf(
            "createdAt" to Volatile.TIMESTAMP, "payloadJson" to Volatile.PAYLOAD_CELL,
            "payloadDigest" to Volatile.HASH),
        "sync_logical_identities" to mapOf("createdAt" to Volatile.TIMESTAMP),
        "sync_identity_decisions" to mapOf("createdAt" to Volatile.TIMESTAMP),
        "sync_identity_members" to mapOf("reviewedPayloadJson" to Volatile.PAYLOAD_CELL),
        "sync_identity_proposals" to mapOf(
            "createdAt" to Volatile.TIMESTAMP, "updatedAt" to Volatile.TIMESTAMP,
            "firstPayloadJson" to Volatile.PAYLOAD_CELL,
            "secondPayloadJson" to Volatile.PAYLOAD_CELL),
        "sync_import_receipts" to mapOf(
            "updatedAt" to Volatile.TIMESTAMP, "packageDigest" to Volatile.PACKAGE_DIGEST),
    )

    private val clockFieldJson = Regex("\"(createdAt|updatedAt|sortOrder)\":[0-9]{13}")
    private val hex64 = Regex("[0-9a-f]{64}")
    private val millis13 = Regex("[0-9]{13}")
    private val summaryCounts = Regex(
        "additions=[0-9]+;updates=[0-9]+;deletions=[0-9]+;conflicts=[0-9]+;skipped=[0-9]+;problems=[0-9]+")

    /** Map every known ID to its stable role label. Role mapping keeps distinct IDs distinct. */
    private fun roleMap(line: String, ids: Map<String, String>): String {
        var s = line
        for ((id, label) in ids.entries.sortedByDescending { it.key.length }) s = s.replace(id, label)
        return s
    }

    private fun tableRows(db: TrackerDatabase, table: String): List<Map<String, String?>> {
        val cols = mutableListOf<String>()
        db.openHelper.readableDatabase.query("PRAGMA table_info($table)").use { c ->
            while (c.moveToNext()) cols += c.getString(c.getColumnIndexOrThrow("name"))
        }
        val rows = mutableListOf<Map<String, String?>>()
        db.openHelper.readableDatabase.query("SELECT * FROM $table ORDER BY rowid").use { c ->
            while (c.moveToNext()) {
                rows += cols.mapIndexed { i, name -> name to c.getString(i) }.toMap()
            }
        }
        return rows
    }

    /**
     * Every content digest stored rows commit to is mapped to the normalized version bytes
     * it names (declaration-order payload with role-mapped IDs and collapsed clock fields).
     * Hash cells therefore compare "which version", never a wall-clock-derived digest
     * constant; a digest naming no stored version surfaces as `<unresolved-hash>`.
     */
    private fun versionAnchors(db: TrackerDatabase, ids: Map<String, String>): Map<String, String> {
        val versions = mutableMapOf<String, String>()
        fun normalized(declJson: String): String =
            clockFieldJson.replace(roleMap(declJson, ids), "\"$1\":\"T\"")
        fun offer(declJson: String) {
            versions.putIfAbsent(syncContentHash(declJson), normalized(declJson))
        }
        for (row in tableRows(db, "sync_events")) {
            val envelope = Json.parseToJsonElement(row.getValue("payloadJson")!!).jsonObject
            val event = envelope.jsonObject["event"]!!.jsonObject
            val payload = event["payload"]!!.jsonObject
            val decl = when (row["recordType"]) {
                SYNC_CATEGORY -> categoryPayloadJson(decodeCategoryPayload(payload))
                SYNC_FEATURE -> featurePayloadJson(decodeFeaturePayload(payload))
                else -> bugPayloadJson(decodeBugPayload(payload))
            }
            offer(decl)
            versions.putIfAbsent(SyncPackageV3Codec.payloadHash(payload), normalized(decl))
        }
        for (row in tableRows(db, "sync_tombstones")) offer(row.getValue("payloadJson")!!)
        for (row in tableRows(db, "sync_conflicts")) {
            row["localPayloadJson"]?.let { offer(it) }
            row["remotePayloadJson"]?.let { offer(it) }
        }
        val labels = versions.values.distinct().sorted()
        return versions.mapValues { "V" + labels.indexOf(it.value) }
    }

    /**
     * Schedule-independent logical fingerprint. Only whitelisted columns normalize;
     * every other column is compared exactly after role mapping, and rows are sorted
     * so insertion order cannot leak in.
     */
    private fun canonicalDump(db: TrackerDatabase, ids: Map<String, String>): String {
        val anchors = versionAnchors(db, ids)
        return buildString {
            for (table in allTables) {
                val kinds = volatileColumns[table] ?: emptyMap()
                val lines = tableRows(db, table).map { row ->
                    row.entries.joinToString("|") { (col, value) ->
                        val role = roleMap(value ?: "<null>", ids)
                        when (kinds[col]) {
                            Volatile.TIMESTAMP -> millis13.replace(role, "T")
                            Volatile.HASH -> hex64.replace(role) {
                                anchors[it.value] ?: "<unresolved-hash>" }
                            Volatile.PAYLOAD_CELL -> hex64.replace(
                                clockFieldJson.replace(role, "\"$1\":\"T\"")) {
                                anchors[it.value] ?: "<unresolved-hash>" }
                            Volatile.SUMMARY -> summaryCounts.replace(role, "counts=*")
                                .replace(Regex("digest=[0-9a-f]{64}"), "digest=package-bytes")
                            Volatile.LAST_PACKAGE -> if (role == "<null>") role else "PKG*"
                            Volatile.PACKAGE_DIGEST -> hex64.replace(role, "package-bytes-digest")
                            null -> role
                        }
                    }
                }
                appendLine("-- $table")
                lines.sorted().forEach { appendLine(it) }
            }
        }
    }

    /** Reports the first differing fingerprint lines compactly: CI annotations truncate. */
    private fun assertFingerprintsEqual(context: String, expected: List<String>, actual: List<String>) {
        if (expected == actual) return
        val diffs = mutableListOf<String>()
        for (i in expected.indices) {
            val a = expected[i].lines()
            val b = actual[i].lines()
            if (a.size != b.size) diffs += "dump$i line-count ${a.size} vs ${b.size}"
            for (j in a.indices) {
                val other = b.getOrNull(j) ?: "<missing>"
                if (a[j] != other) diffs += "dump$i line$j E:${a[j].take(150)} A:${other.take(150)}"
            }
        }
        fail("$context fingerprint differs: ${diffs.take(3).joinToString(" || ")}")
    }

    // ---- Independent integrity checks for the whitelisted derived data ----
    // These pin the exact derivation of every digested column, so the fingerprint's
    // version-anchored hash labels are backed by direct proofs rather than trust.

    private fun eventRowsById(db: TrackerDatabase): Map<String, String> =
        tableRows(db, "sync_events").associate {
            it.getValue("eventId")!! to it.entries.joinToString("|") { (k, v) -> "$k=${v ?: "<null>"}" }
        }

    /** Events are immutable and delivered verbatim: shared events must be identical rows. */
    private fun assertImmutableEventsSharedExactly(vararg devices: TrackerDatabase) {
        for (i in 1 until devices.size) {
            val first = eventRowsById(devices[0])
            val other = eventRowsById(devices[i])
            for ((id, row) in first) {
                val peer = other[id] ?: continue
                assertEquals("shared event $id must be stored byte-identically on every device", row, peer)
            }
        }
    }

    /** payloadDigest must be the digest of the stored envelope's embedded payload bytes. */
    private fun assertEventDigestsDeriveFromStoredBytes(db: TrackerDatabase) {
        for (row in tableRows(db, "sync_events")) {
            val envelope = Json.parseToJsonElement(row.getValue("payloadJson")!!).jsonObject
            val payload = envelope.jsonObject["event"]!!.jsonObject["payload"]!!.jsonObject
            assertEquals("payloadDigest derives from the immutable event bytes",
                SyncPackageV3Codec.payloadHash(payload), row["payloadDigest"])
        }
    }

    /** meta.contentHash must be the content hash of the live row it tracks. */
    private suspend fun assertMetaContentHashesDeriveFromRows(db: TrackerDatabase) {
        for (row in tableRows(db, "sync_meta")) {
            val type = row.getValue("recordType")!!
            val id = row.getValue("recordId")!!
            val json = when (type) {
                SYNC_CATEGORY -> {
                    val e = db.syncDao().categoryById(id)
                    assertNotNull("every meta row tracks a live workspace row", e)
                    canonicalPayloadJson(SYNC_CATEGORY, e!!)
                }
                SYNC_FEATURE -> {
                    val e = db.dao().feature(id)
                    assertNotNull("every meta row tracks a live workspace row", e)
                    canonicalPayloadJson(SYNC_FEATURE, e!!)
                }
                else -> {
                    val e = db.dao().bug(id)
                    assertNotNull("every meta row tracks a live workspace row", e)
                    canonicalPayloadJson(SYNC_BUG, e!!)
                }
            }
            assertEquals("meta.contentHash derives from the live row content",
                syncContentHash(json), row["contentHash"])
        }
    }

    private suspend fun assertSharedHistoryIntegrity(
        sameEventSet: Boolean, vararg devices: TrackerDatabase,
    ) {
        assertImmutableEventsSharedExactly(*devices)
        for (db in devices) {
            assertEventDigestsDeriveFromStoredBytes(db)
            assertMetaContentHashesDeriveFromRows(db)
        }
        if (sameEventSet) {
            for (i in 1 until devices.size) {
                assertEquals("every recorded event is delivered to every device",
                    eventRowsById(devices[0]).keys, eventRowsById(devices[i]).keys)
            }
        }
    }

    private fun eventCount(db: TrackerDatabase, type: String, sourceId: String): Int =
        db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM sync_events WHERE recordType = ? AND sourceRecordId = ?",
            arrayOf(type, sourceId)).use { c -> c.moveToFirst(); c.getInt(0) }

    private fun parentCount(db: TrackerDatabase): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM sync_event_parents")
            .use { c -> c.moveToFirst(); c.getInt(0) }

    private fun permutationsOf(n: Int): List<List<Int>> {
        val result = mutableListOf<List<Int>>()
        fun build(prefix: List<Int>, rest: List<Int>) {
            if (rest.isEmpty()) {
                result += prefix
                return
            }
            for (i in rest.indices) build(prefix + rest[i], rest.filterIndexed { j, _ -> j != i })
        }
        build(emptyList(), (0 until n).toList())
        return result
    }

    /**
     * One two-device schedule of the five fixed operations: A creates feature Z (create), B
     * edits Y (edit), A deletes Y (delete), B edits Y again (edit), A restores Y (restore).
     * Each operation exports immediately, and the five packages are then delivered to the
     * other device in [order] (a permutation of 0..4, so every valid delivery ordering runs).
     * The first delivery is repeated for idempotency and both databases are closed and
     * reopened after the third delivery. Returns the two devices' canonical fingerprints.
     */
    private suspend fun runTwoDeviceSchedule(order: List<Int>): Pair<String, String> {
        devices.forEach { it.db.close() }
        devices.clear()
        context.deleteDatabase("sync-test-a.db")
        context.deleteDatabase("sync-test-b.db")
        val av = newDevice("a", "device-a", Credential("github_pat_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", AuthMethod.PAT))
        val bv = newDevice("b", "device-b", Credential("ghu_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", AuthMethod.DEVICE, "Iv23fixture"))
        var reopenedA: TrackerDatabase? = null
        var reopenedB: TrackerDatabase? = null
        try {
            val x = av.addCategory("Timers")
            val y = av.addFeature(x, "Shared", notes = "original")
            val setupPkg = av.sync.exportPackage(USER)
            assertEquals(2, bv.sync.importPackage(setupPkg, USER).additions)
            val setupX = frontierOf(av.db, SYNC_CATEGORY, x.id).single()
            val setupY = frontierOf(av.db, SYNC_FEATURE, y.id).single()
            val logicalX = av.db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, x.id).single().logicalId
            val logicalY = av.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, y.id).single().logicalId

            val z = av.addFeature(x, "Second", notes = "created")
            val e1 = frontierOf(av.db, SYNC_FEATURE, z.id).single()
            val p1 = av.sync.exportPackage(USER)
            bv.store.save(bv.dao.feature(y.id)!!.copy(notes = "B1"), x.name)
            val e2 = frontierOf(bv.db, SYNC_FEATURE, y.id).single()
            val p2 = bv.sync.exportPackage(USER)
            av.store.delete(listOf(av.dao.feature(y.id)!!))
            val e3 = frontierOf(av.db, SYNC_FEATURE, y.id).single()
            val p3 = av.sync.exportPackage(USER)
            bv.store.save(bv.dao.feature(y.id)!!.copy(notes = "B2"), x.name)
            val e4 = frontierOf(bv.db, SYNC_FEATURE, y.id).single()
            val p4 = bv.sync.exportPackage(USER)
            av.store.save(y.copy(notes = "restored"), x.name)
            val e5 = frontierOf(av.db, SYNC_FEATURE, y.id).single()
            val p5 = av.sync.exportPackage(USER)

            // The fixed op script: create, edit, delete, edit, restore with these exact edges.
            assertEquals(listOf(setupY), wireEvent(av.db, e3).parents)
            assertEquals(listOf(e3), wireEvent(av.db, e5).parents)
            assertEquals(listOf(setupY), wireEvent(bv.db, e2).parents)
            assertEquals(listOf(e2), wireEvent(bv.db, e4).parents)
            assertTrue(wireEvent(av.db, e3).deleted)
            assertFalse(wireEvent(av.db, e5).deleted)

            val logicalZ = av.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, z.id).single().logicalId
            val ids = mutableMapOf(
                x.id to "REC_X", y.id to "REC_Y", z.id to "REC_Z",
                logicalX to "L_X", logicalY to "L_Y", logicalZ to "L_Z",
                setupX to "SETUP_X", setupY to "SETUP_Y",
                e1 to "OP1", e2 to "OP2", e3 to "OP3", e4 to "OP4", e5 to "OP5",
                setupPkg.packageId to "PKG0", p1.packageId to "PKG1", p2.packageId to "PKG2",
                p3.packageId to "PKG3", p4.packageId to "PKG4", p5.packageId to "PKG5",
            )
            val packages = listOf(p1 to true, p2 to false, p3 to true, p4 to false, p5 to true)

            var delivered = 0
            for (index in order) {
                val (pkg, toB) = packages[index]
                if (delivered == 0) {
                    // Repeated delivery: the first package lands twice and must write once.
                    val first = if (toB) bv.sync else av.sync
                    assertFalse(first.importPackage(pkg, USER).duplicatePackage)
                }
                val summary = when {
                    toB -> reopenedB?.let { DeviceSyncService(it) } ?: bv.sync
                    else -> reopenedA?.let { DeviceSyncService(it) } ?: av.sync
                }.importPackage(pkg, USER)
                assertFalse("no delivery is dependency-blocked", summary.blocked)
                assertEquals("exactly one recorded import per package", delivered == 0,
                    summary.duplicatePackage)
                delivered++
                if (delivered == 3) {
                    // Restart at a meaningful intermediate point: the persisted state must
                    // reconstruct the same behaviour on reopened handles.
                    val midA = canonicalDump(av.db, ids)
                    val midB = canonicalDump(bv.db, ids)
                    reopenedA = reopenDevice("a")
                    reopenedB = reopenDevice("b")
                    assertEquals("reopened state is byte-identical", midA, canonicalDump(reopenedA!!, ids))
                    assertEquals("reopened state is byte-identical", midB, canonicalDump(reopenedB!!, ids))
                }
            }
            val dbA = reopenedA ?: av.db
            val dbB = reopenedB ?: bv.db
            // Rows and tombstones: Z converges; Y stays an unresolved fork in every schedule.
            assertEquals("restored", dbA.dao().feature(y.id)!!.notes)
            assertEquals("B2", dbB.dao().feature(y.id)!!.notes)
            for (db in listOf(dbA, dbB)) {
                assertEquals("created", db.dao().feature(z.id)!!.notes)
                assertEquals("Timers", db.syncDao().categoryById(x.id)!!.name)
                assertNull("restored records hold no tombstone", db.syncDao().tombstone(SYNC_FEATURE, y.id))
                assertNull(db.syncDao().tombstone(SYNC_FEATURE, z.id))
            }
            // Full frontiers and seals.
            assertEquals(setOf(e5), frontierOf(dbA, SYNC_FEATURE, y.id))
            assertEquals(setOf(e4), frontierOf(dbB, SYNC_FEATURE, y.id))
            assertEquals(setOf(e1), frontierOf(dbA, SYNC_FEATURE, z.id))
            assertEquals(setOf(e1), frontierOf(dbB, SYNC_FEATURE, z.id))
            assertEquals(setOf(setupX), frontierOf(dbA, SYNC_CATEGORY, x.id))
            assertSealAt(dbA, SYNC_FEATURE, y.id, e5)
            assertSealAt(dbB, SYNC_FEATURE, y.id, e4)
            assertSealAt(dbB, SYNC_FEATURE, z.id, e1)
            // Conflicts: one per concurrently delivered head pair, whatever the delivery order.
            val conflictsA = dbA.syncDao().conflictList(USER).map { it.conflictKey }.toSet()
            val conflictsB = dbB.syncDao().conflictList(USER).map { it.conflictKey }.toSet()
            assertEquals(setOf("event:$e5:$e2", "event:$e5:$e4"), conflictsA)
            assertEquals(setOf("event:$e4:$e3", "event:$e4:$e5"), conflictsB)
            // Import records: the repeated delivery recorded nothing extra.
            assertEquals(setOf(p2.packageId, p4.packageId),
                dbA.syncDao().imports(USER).map { it.packageId }.toSet())
            assertEquals(setOf(setupPkg.packageId, p1.packageId, p3.packageId, p5.packageId),
                dbB.syncDao().imports(USER).map { it.packageId }.toSet())
            assertTrue(dbA.syncEventDao().allJournalEntries().isEmpty())
            assertTrue(dbB.syncEventDao().allJournalEntries().isEmpty())
            val allConflicts = (dbA.syncDao().conflictList(USER) + dbB.syncDao().conflictList(USER))
                .sortedBy { roleMap(it.conflictKey, ids) }
            allConflicts.forEachIndexed { i, c -> ids[c.id] = "CONF${i + 1}" }
            assertSharedHistoryIntegrity(true, dbA, dbB)
            return canonicalDump(dbA, ids) to canonicalDump(dbB, ids)
        } finally {
            reopenedA?.close()
            reopenedB?.close()
            av.db.close()
            bv.db.close()
            devices.clear()
            context.deleteDatabase("sync-test-a.db")
            context.deleteDatabase("sync-test-b.db")
        }
    }

    @Test fun cv1TwoDeviceDeliveryPermutationsConverge() = runBlocking {
        var expected: Pair<String, String>? = null
        val permutations = permutationsOf(5)
        assertEquals("five operations give 120 delivery orderings", 120, permutations.size)
        for (order in permutations) {
            val state = runTwoDeviceSchedule(order)
            val reference = expected
            if (reference == null) expected = state
            else assertFingerprintsEqual("delivery order $order", listOf(reference.first, reference.second),
                listOf(state.first, state.second))
        }
        assertNotNull("at least one schedule ran", expected)
    }

    /**
     * One three-device schedule: A, B and C hold the same feature and independently edit it
     * (E4 conflicts pairwise). The six deliveries go out in [deliveryOrder] (a permutation),
     * the first is repeated, all databases reopen mid-run, and the fixed tail resolves
     * (eA,eB) on A and (eC,R_AB) on C so all three devices converge on the chosen state.
     * Returns the three devices' canonical fingerprints.
     */
    private suspend fun runThreeDeviceSchedule(deliveryOrder: List<Int>): List<String> {
        devices.forEach { it.db.close() }
        devices.clear()
        for (label in listOf("a", "b", "c")) context.deleteDatabase("sync-test-$label.db")
        val av = newDevice("a", "device-a", Credential("github_pat_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", AuthMethod.PAT))
        val bv = newDevice("b", "device-b", Credential("ghu_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", AuthMethod.DEVICE, "Iv23fixture"))
        val cv = newDevice("c", "device-c", Credential("ghu_cccccccccccccccccccccccccccccccccccc", AuthMethod.DEVICE, "Iv23fixture"))
        var dbA: TrackerDatabase = av.db
        var dbB: TrackerDatabase = bv.db
        var dbC: TrackerDatabase = cv.db
        val reopened = mutableListOf<TrackerDatabase>()
        try {
            val x = av.addCategory("Timers")
            val f = av.addFeature(x, "Shared", notes = "base")
            // Each export is its own package: capture both setup package IDs for the map.
            val setupPkgB = av.exportTo(bv).packageId
            val setupPkgC = av.exportTo(cv).packageId
            val setupX = frontierOf(dbA, SYNC_CATEGORY, x.id).single()
            val setupF = frontierOf(dbA, SYNC_FEATURE, f.id).single()
            val logicalX = dbA.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, x.id).single().logicalId
            val logicalF = dbA.syncEventDao().sources(USER, REPO, SYNC_FEATURE, f.id).single().logicalId
            av.store.save(av.dao.feature(f.id)!!.copy(notes = "A1"), x.name)
            val eA = frontierOf(dbA, SYNC_FEATURE, f.id).single()
            bv.store.save(bv.dao.feature(f.id)!!.copy(notes = "B1"), x.name)
            val eB = frontierOf(dbB, SYNC_FEATURE, f.id).single()
            cv.store.save(cv.dao.feature(f.id)!!.copy(notes = "C1"), x.name)
            val eC = frontierOf(dbC, SYNC_FEATURE, f.id).single()
            val pA = av.sync.exportPackage(USER)
            val pB = bv.sync.exportPackage(USER)
            val pC = cv.sync.exportPackage(USER)
            val deliveries = listOf(pA to "b", pA to "c", pB to "a", pB to "c", pC to "a", pC to "b")
            val ids = mutableMapOf(
                x.id to "REC_X", f.id to "REC_F", logicalX to "L_X", logicalF to "L_F",
                setupX to "SETUP_X", setupF to "SETUP_F",
                eA to "EA", eB to "EB", eC to "EC",
                setupPkgB to "PKSB", setupPkgC to "PKSC",
                pA.packageId to "PKA", pB.packageId to "PKB", pC.packageId to "PKC",
            )
            var done = 0
            val deliveredTo = mutableMapOf(
                "a" to mutableSetOf<String>(), "b" to mutableSetOf<String>(), "c" to mutableSetOf<String>())
            for (index in deliveryOrder) {
                val (pkg, target) = deliveries[index]
                if (done == 0) {
                    val first = when (target) {
                        "a" -> DeviceSyncService(dbA)
                        "b" -> DeviceSyncService(dbB)
                        else -> DeviceSyncService(dbC)
                    }
                    assertFalse(first.importPackage(pkg, USER).duplicatePackage)
                }
                val summary = when (target) {
                    "a" -> DeviceSyncService(dbA)
                    "b" -> DeviceSyncService(dbB)
                    else -> DeviceSyncService(dbC)
                }.importPackage(pkg, USER)
                assertFalse(summary.blocked)
                deliveredTo.getValue(target) += pkg.packageId
                done++
                if (done == 3) {
                    val mid = listOf(dbA, dbB, dbC).map { canonicalDump(it, ids) }
                    val rA = reopenDevice("a")
                    val rB = reopenDevice("b")
                    val rC = reopenDevice("c")
                    reopened += rA
                    reopened += rB
                    reopened += rC
                    dbA = rA
                    dbB = rB
                    dbC = rC
                    assertEquals("reopened state is byte-identical",
                        mid, listOf(dbA, dbB, dbC).map { canonicalDump(it, ids) })
                    // The reopen must persist the expected import records themselves, by
                    // package ID — dump equality alone could match two empty tables.
                    assertEquals("A's delivered imports exist after reopen",
                        deliveredTo.getValue("a"), rA.syncDao().imports(USER).map { it.packageId }.toSet())
                    assertEquals("B's setup and delivered imports exist after reopen",
                        deliveredTo.getValue("b") + setupPkgB, rB.syncDao().imports(USER).map { it.packageId }.toSet())
                    assertEquals("C's setup and delivered imports exist after reopen",
                        deliveredTo.getValue("c") + setupPkgC, rC.syncDao().imports(USER).map { it.packageId }.toSet())
                }
            }
            // Tail: two explicit user choices, identical in every schedule, converge all three.
            val conflictAB = dbA.syncDao().conflictList(USER).single { it.conflictKey == "event:$eA:$eB" }
            assertEquals(SyncConflict.OPEN, conflictAB.status)
            DeviceSyncService(dbA).resolveConflict(conflictAB.id, keepLocal = false)
            val rAB = frontierOf(dbA, SYNC_FEATURE, f.id).single()
            assertEquals("resolve joins both reviewed heads", setOf(eA, eB),
                wireEvent(dbA, rAB).parents.toSet())
            val pR1 = DeviceSyncService(dbA).exportPackage(USER)
            ids[pR1.packageId] = "PKR1"
            DeviceSyncService(dbB).importPackage(pR1, USER)
            DeviceSyncService(dbC).importPackage(pR1, USER)
            val conflictC = dbC.syncDao().conflictList(USER).single { it.conflictKey == "event:$eC:$rAB" }
            DeviceSyncService(dbC).resolveConflict(conflictC.id, keepLocal = false)
            val rC = frontierOf(dbC, SYNC_FEATURE, f.id).single()
            assertEquals(setOf(eC, rAB), wireEvent(dbC, rC).parents.toSet())
            ids[rAB] = "R_AB"
            ids[rC] = "R_C"
            val pR2 = DeviceSyncService(dbC).exportPackage(USER)
            ids[pR2.packageId] = "PKR2"
            DeviceSyncService(dbA).importPackage(pR2, USER)
            DeviceSyncService(dbB).importPackage(pR2, USER)
            for (db in listOf(dbA, dbB, dbC)) {
                assertEquals("B1", db.dao().feature(f.id)!!.notes)
                assertEquals(setOf(rC), frontierOf(db, SYNC_FEATURE, f.id))
                assertSealAt(db, SYNC_FEATURE, f.id, rC)
                assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
            }
            // Every expected import record exists on the reopened handles, named explicitly:
            // setup packages, each mid-schedule delivery, and both tail resolutions (A
            // exports pR1 and imports pR2; C exports pR2 and imports pR1).
            assertEquals("A's import records after reopen",
                setOf(pB.packageId, pC.packageId, pR2.packageId),
                dbA.syncDao().imports(USER).map { it.packageId }.toSet())
            assertEquals("B's import records after reopen",
                setOf(setupPkgB, pA.packageId, pC.packageId, pR1.packageId, pR2.packageId),
                dbB.syncDao().imports(USER).map { it.packageId }.toSet())
            assertEquals("C's import records after reopen",
                setOf(setupPkgC, pA.packageId, pB.packageId, pR1.packageId),
                dbC.syncDao().imports(USER).map { it.packageId }.toSet())
            val allConflicts = listOf(dbA, dbB, dbC).flatMap { it.syncDao().conflictList(USER) }
                .sortedBy { roleMap(it.conflictKey, ids) }
            allConflicts.forEachIndexed { i, c -> ids[c.id] = "CONF${i + 1}" }
            assertSharedHistoryIntegrity(true, dbA, dbB, dbC)
            return listOf(dbA, dbB, dbC).map { canonicalDump(it, ids) }
        } finally {
            reopened.forEach { it.close() }
            av.db.close()
            bv.db.close()
            cv.db.close()
            devices.clear()
            for (label in listOf("a", "b", "c")) context.deleteDatabase("sync-test-$label.db")
        }
    }

    @Test fun cv2ThreeDeviceDelayedDeliveryConverges() = runBlocking {
        val inOrder = runThreeDeviceSchedule(listOf(0, 1, 2, 3, 4, 5))
        val delayed = runThreeDeviceSchedule(listOf(4, 2, 5, 0, 3, 1))
        assertFingerprintsEqual("delayed out-of-order delivery", inOrder, delayed)
    }

    @Test fun cv3ResolveJoinsAnUnknownBoundary() = runBlocking {
        val x = b.addCategory("Timers")
        val feature = b.addFeature(x, "Shared", notes = "base")
        // Owner policy 2026-12-23: schema-1/2 imports no longer exist, so A holds the same
        // source record only as an unsealed raw row. The coordinator baselines it into a
        // zero-parent boundary whose ancestry is unknown — the state the resolve-join must
        // handle (raw rows are a test construction; supported paths seal at creation).
        a.dao.saveCategory(x)
        a.dao.saveFeatures(listOf(feature))
        SyncEventRecorder(a.db).local(setOf(USER)) { }
        val boundary = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        assertEquals("base", a.dao.feature(feature.id)!!.notes)
        // B progresses to a real edit; the boundary has no proven relation to it.
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B1"), x.name)
        val eB = frontierOf(b.db, SYNC_FEATURE, feature.id).single()
        val pkg = b.sync.exportPackage(USER)
        val imported = a.sync.importPackage(pkg, USER)
        assertEquals(1, imported.conflictsCreated)
        val conflict = a.sync.openConflicts(USER).single { it.recordId == feature.id }
        assertEquals("event:$boundary:$eB", conflict.conflictKey)
        assertEquals(SyncConflict.OPEN, conflict.status)
        assertEquals("base", a.dao.feature(feature.id)!!.notes)
        // The user accepts the imported version: the resolve event joins the unknown boundary
        // into the record's history instead of discarding either parent.
        a.sync.resolveConflict(conflict.id, keepLocal = false)
        val head = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        val resolve = wireEvent(a.db, head)
        assertEquals("resolve", resolve.operation)
        assertEquals(setOf(boundary, eB), resolve.parents.toSet())
        assertEquals(a.sync.deviceId(), resolve.originDeviceId)
        assertFalse(resolve.deleted)
        assertEquals("B1", a.dao.feature(feature.id)!!.notes)
        assertSealAt(a.db, SYNC_FEATURE, feature.id, head)
        assertNotNull("the boundary is kept as history", a.db.syncEventDao().event(boundary))
        assertNull(a.db.syncDao().tombstone(SYNC_FEATURE, feature.id))
        // The joined history travels: B fast-forwards onto the resolve event.
        b.sync.importPackage(a.sync.exportPackage(USER), USER)
        assertEquals("B1", b.dao.feature(feature.id)!!.notes)
        assertEquals(setOf(head), frontierOf(b.db, SYNC_FEATURE, feature.id))
        assertSealAt(b.db, SYNC_FEATURE, feature.id, head)
        val reopened = reopenDevice("a")
        try {
            assertEquals(setOf(head), frontierOf(reopened, SYNC_FEATURE, feature.id))
            assertSealAt(reopened, SYNC_FEATURE, feature.id, head)
            assertEquals("B1", reopened.dao().feature(feature.id)!!.notes)
            assertNotNull(reopened.syncEventDao().event(boundary))
            assertEquals(SyncConflict.RESOLVED, reopened.syncDao().conflictList(USER).single().status)
            assertEquals(setOf(pkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
            assertTrue(reopened.syncEventDao().allJournalEntries().isEmpty())
        } finally {
            reopened.close()
        }
    }


    /**
     * Regression proof for the fingerprint's normalization whitelist: every protected
     * field class must change the canonical fingerprint (or trip an integrity check),
     * including clock-shaped and digest-shaped strings inside ordinary text fields that
     * the earlier broad regular expressions silently masked. Approved bookkeeping
     * (per-import trace counts, which package landed last) is the only hidden state.
     */
    @Test fun cvCanonicalFingerprintDetectsProtectedDifferences() = runBlocking {
        val x = a.addCategory("Timers")
        val y = a.addFeature(x, "Shared", notes = "base")
        val z = a.addFeature(x, "Gone", notes = "doomed")
        a.exportTo(b)
        a.store.save(a.dao.feature(y.id)!!.copy(notes = "A1"), x.name)
        b.store.save(b.dao.feature(y.id)!!.copy(notes = "B1"), x.name)
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(z.id)!!))
        val eA = frontierOf(a.db, SYNC_FEATURE, y.id).single()
        val yCreate = wireEvent(a.db, eA).parents.single()
        val zDelete = frontierOf(a.db, SYNC_FEATURE, z.id).single()
        val zCreate = wireEvent(a.db, zDelete).parents.single()
        val empty = emptyMap<String, String>()

        fun cell(db: TrackerDatabase, sql: String): String? =
            db.openHelper.readableDatabase.query(sql).use { c -> c.moveToFirst(); c.getString(0) }

        // Raw SQL writes fire the recorder's journal triggers; clear that side effect so
        // each comparison isolates exactly the tampered cell (otherwise the extra journal
        // row alone would make the detection check pass vacuously).
        fun clearJournal(db: TrackerDatabase) =
            db.openHelper.writableDatabase.execSQL("DELETE FROM sync_write_journal")

        fun assertCellChangeDetected(
            label: String, db: TrackerDatabase, table: String, column: String,
            where: String, replacement: String?,
        ) {
            val original = cell(db, "SELECT $column FROM $table WHERE $where")
            clearJournal(db)
            val before = canonicalDump(db, empty)
            db.openHelper.writableDatabase
                .execSQL("UPDATE $table SET $column = ? WHERE $where", arrayOf(replacement))
            clearJournal(db)
            assertNotEquals("$label must be detected", before, canonicalDump(db, empty))
            db.openHelper.writableDatabase
                .execSQL("UPDATE $table SET $column = ? WHERE $where", arrayOf(original))
            clearJournal(db)
            assertEquals("$label restore must reproduce the exact fingerprint",
                before, canonicalDump(db, empty))
        }

        // Workspace payload fields are compared exactly: plain text, clock-shaped text
        // and digest-shaped text alike (the old broad regexes hid the latter two).
        assertCellChangeDetected("a changed workspace payload field", a.db, "features", "notes",
            "id = '${y.id}'", "changed")
        assertCellChangeDetected("a clock-shaped string inside a text field", a.db, "features", "notes",
            "id = '${y.id}'", "call1797871286501")
        assertCellChangeDetected("a digest-shaped string inside a text field", a.db, "features", "notes",
            "id = '${y.id}'", "f".repeat(64))
        // Immutable event bytes: the stored envelope payload and its digest.
        val envelope = cell(a.db, "SELECT payloadJson FROM sync_events WHERE eventId = '$eA'")
        assertCellChangeDetected("tampered immutable event payload bytes", a.db, "sync_events",
            "payloadJson", "eventId = '$eA'",
            envelope!!.replace("\"notes\":\"A1\"", "\"notes\":\"evil\""))
        assertCellChangeDetected("a payloadDigest swapped onto another version", a.db, "sync_events",
            "payloadDigest", "eventId = '$yCreate'",
            cell(a.db, "SELECT payloadDigest FROM sync_events WHERE eventId = '$zCreate'"))
        // Meta provenance: content committed to the wrong version, or to no stored version.
        assertCellChangeDetected("a meta.contentHash committed to the wrong version", a.db,
            "sync_meta", "contentHash", "recordId = '${y.id}'",
            cell(a.db, "SELECT contentHash FROM sync_meta WHERE recordId = '${x.id}'"))
        assertCellChangeDetected("a meta hash naming no stored version", a.db,
            "sync_meta", "baseHash", "recordId = '${y.id}'", "f".repeat(64))
        // Graph, frontiers and seals.
        assertCellChangeDetected("a rewired parent edge", a.db, "sync_event_parents",
            "parentEventId", "eventId = '$eA'", zDelete)
        val logicalY = a.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, y.id).single().logicalId
        assertCellChangeDetected("a changed frontier head", a.db, "sync_event_heads",
            "eventId", "recordType = '$SYNC_FEATURE' AND logicalId = '$logicalY'", zDelete)
        assertCellChangeDetected("a changed seal", a.db, "sync_record_alignment",
            "expectedHeads", "recordId = '${y.id}'", "[\"$zCreate\"]")
        // Tombstones and deletion provenance.
        assertCellChangeDetected("a tombstone hash naming no stored version", a.db,
            "sync_tombstones", "baseHash", "recordId = '${z.id}'", "f".repeat(64))
        val tomb = cell(a.db, "SELECT payloadJson FROM sync_tombstones WHERE recordId = '${z.id}'")
        assertCellChangeDetected("tampered tombstone payload bytes", a.db, "sync_tombstones",
            "payloadJson", "recordId = '${z.id}'",
            tomb!!.replace("\"notes\":\"doomed\"", "\"notes\":\"evil\""))
        // Conflict decisions.
        assertCellChangeDetected("a rewritten conflict status", b.db, "sync_conflicts",
            "status", "recordId = '${y.id}'", SyncConflict.RESOLVED)
        // Event immutability across devices (timestamps are masked in the fingerprint but
        // must match byte-for-byte between devices).
        val createdAt = cell(a.db, "SELECT createdAt FROM sync_events WHERE eventId = '$eA'")
        val beforeShared = runCatching { assertImmutableEventsSharedExactly(a.db, b.db) }
        a.db.openHelper.writableDatabase.execSQL(
            "UPDATE sync_events SET createdAt = ? WHERE eventId = '$eA'", arrayOf("0000000000000"))
        assertThrows(AssertionError::class.java) {
            assertImmutableEventsSharedExactly(a.db, b.db)
        }
        a.db.openHelper.writableDatabase.execSQL(
            "UPDATE sync_events SET createdAt = ? WHERE eventId = '$eA'", arrayOf(createdAt))
        beforeShared.getOrThrow()
        // Approved bookkeeping stays hidden on purpose: per-import trace counts and which
        // package landed last differ with delivery order and carry no logical state.
        val beforeApproved = canonicalDump(a.db, empty)
        a.db.openHelper.writableDatabase.execSQL(
            "UPDATE sync_imports SET summary = 'additions=99;updates=99;deletions=99;" +
                "conflicts=99;skipped=99;problems=99;digest=${"f".repeat(64)}'")
        assertEquals("import trace counts are approved bookkeeping",
            beforeApproved, canonicalDump(a.db, empty))
        a.db.openHelper.writableDatabase.execSQL("UPDATE sync_state SET lastImportPackageId = 'PKZZZ'")
        assertEquals("the last-import package is approved bookkeeping",
            beforeApproved, canonicalDump(a.db, empty))
        // The integrity checks still pin the derivations behind those approved cells.
        assertSharedHistoryIntegrity(false, a.db, b.db)
    }

    // ------------------------------------------------- P7: AT fault injection (plan section 9)
    // A `CREATE TRIGGER ... RAISE(ABORT)` failure is injected at one write boundary of a real
    // importPackage or resolveConflict run. Each case proves the intended write was attempted
    // and aborted, the transaction rolled back to the exact prior state (rows, tombstones,
    // events, edges, heads, seals, conflicts, imports, journal and metadata), the reopened
    // database reconstructs that state, and a retry after removing the fault succeeds without
    // duplicating anything.

    private fun assertFaultAborted(failure: Throwable, label: String) {
        assertTrue("the $label write was attempted and aborted: $failure",
            generateSequence<Throwable>(failure) { it.cause }
                .any { it?.message?.contains(label) == true })
    }

    /**
     * Injects the fault trigger, runs [op] through its real production entry point, then
     * proves rollback, reopen fidelity and [retry] on the reopened database.
     */
    private suspend fun assertFaultRollsBack(
        deviceLabel: String,
        label: String,
        triggerSql: String,
        op: suspend () -> Unit,
        retry: suspend (TrackerDatabase) -> Unit,
    ) {
        val device = device(deviceLabel)
        val before = fullDump(device.db)
        device.db.openHelper.writableDatabase.execSQL(triggerSql)
        val failure = assertThrows(Exception::class.java) { runBlocking { op() } }
        device.db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS ${label}_fail")
        assertFaultAborted(failure, label)
        assertEquals("rollback leaves no partial state", before, fullDump(device.db))
        val reopened = reopenDevice(deviceLabel)
        try {
            assertEquals("reopen reconstructs the exact prior state", before, fullDump(reopened))
            retry(reopened)
        } finally {
            reopened.close()
        }
    }

    @Test fun at1FaultAtResolveEventInsertRollsBackResolution() = runBlocking {
        // A delete/edit event conflict on B; the fault lands at the resolve event insert.
        val (feature, category) = a.syncedFeature()
        a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B edit"), category.name)
        a.exportTo(b)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        val (localHead, incomingHead) = reviewedHeads(conflict.conflictKey)
        val eventsBefore = eventCount(b.db, SYNC_FEATURE, feature.id)
        val parentsBefore = parentCount(b.db)
        assertFaultRollsBack("b", "at1",
            "CREATE TRIGGER at1_fail BEFORE INSERT ON sync_events BEGIN SELECT RAISE(ABORT, 'at1'); END",
            op = { b.sync.resolveConflict(conflict.id, keepLocal = true) },
            retry = { db ->
                DeviceSyncService(db).resolveConflict(conflict.id, keepLocal = true)
                val resolved = db.syncDao().conflict(conflict.id)!!
                assertEquals(SyncConflict.RESOLVED, resolved.status)
                assertEquals(SyncConflict.KEPT_LOCAL, resolved.resolution)
                val head = frontierOf(db, SYNC_FEATURE, feature.id).single()
                val resolve = wireEvent(db, head)
                assertEquals("resolve", resolve.operation)
                assertEquals(setOf(localHead, incomingHead), resolve.parents.toSet())
                assertFalse(resolve.deleted)
                assertEquals("B edit", db.dao().feature(feature.id)!!.notes)
                assertSealAt(db, SYNC_FEATURE, feature.id, head)
                assertEquals("retry records exactly one resolve event",
                    eventsBefore + 1, eventCount(db, SYNC_FEATURE, feature.id))
                assertEquals("retry records exactly two parent edges",
                    parentsBefore + 2, parentCount(db))
                assertEquals("the conflict is resolved in place, not duplicated",
                    1, db.syncDao().conflictList(USER).size)
                assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
            })
    }

    @Test fun at2FaultAtParentEdgeInsertRollsBackImport() = runBlocking {
        // Two edits produce several events and edges; the ingest aborts at the first edge.
        val (feature, category) = a.syncedFeature()
        val setup = a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A1"), category.name)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A2"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val head = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        val eventsBefore = eventCount(b.db, SYNC_FEATURE, feature.id)
        val parentsBefore = parentCount(b.db)
        assertFaultRollsBack("b", "at2",
            "CREATE TRIGGER at2_fail BEFORE INSERT ON sync_event_parents BEGIN SELECT RAISE(ABORT, 'at2'); END",
            op = { b.sync.importPackage(pkg, USER) },
            retry = { db ->
                val summary = DeviceSyncService(db).importPackage(pkg, USER)
                assertEquals(1, summary.updates)
                assertEquals("A2", db.dao().feature(feature.id)!!.notes)
                assertEquals("retry lands each event exactly once",
                    eventsBefore + 2, eventCount(db, SYNC_FEATURE, feature.id))
                assertEquals("retry lands each edge exactly once",
                    parentsBefore + 2, parentCount(db))
                assertEquals(setOf(head), frontierOf(db, SYNC_FEATURE, feature.id))
                assertSealAt(db, SYNC_FEATURE, feature.id, head)
                assertEquals(setOf(setup.packageId, pkg.packageId),
                    db.syncDao().imports(USER).map { it.packageId }.toSet())
                val after = fullDump(db)
                assertTrue("a second retry is a duplicate",
                    DeviceSyncService(db).importPackage(pkg, USER).duplicatePackage)
                assertEquals("a second retry changes nothing", after, fullDump(db))
            })
    }

    @Test fun at3FaultAtHeadChangeRollsBackImport() = runBlocking {
        // Fast-forward moves the frontier; the abort lands at the new head insert, after the
        // old head row was already deleted inside the transaction.
        val (feature, category) = a.syncedFeature()
        val setup = a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A1"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val head = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        val eventsBefore = eventCount(b.db, SYNC_FEATURE, feature.id)
        assertFaultRollsBack("b", "at3",
            "CREATE TRIGGER at3_fail BEFORE INSERT ON sync_event_heads BEGIN SELECT RAISE(ABORT, 'at3'); END",
            op = { b.sync.importPackage(pkg, USER) },
            retry = { db ->
                val summary = DeviceSyncService(db).importPackage(pkg, USER)
                assertEquals(1, summary.updates)
                assertEquals("A1", db.dao().feature(feature.id)!!.notes)
                assertEquals(eventsBefore + 1, eventCount(db, SYNC_FEATURE, feature.id))
                assertEquals(setOf(head), frontierOf(db, SYNC_FEATURE, feature.id))
                assertSealAt(db, SYNC_FEATURE, feature.id, head)
                assertEquals(setOf(setup.packageId, pkg.packageId),
                    db.syncDao().imports(USER).map { it.packageId }.toSet())
                val after = fullDump(db)
                assertTrue(DeviceSyncService(db).importPackage(pkg, USER).duplicatePackage)
                assertEquals("a second retry changes nothing", after, fullDump(db))
            })
    }

    @Test fun at4FaultAtSealWriteRollsBackImport() = runBlocking {
        // The frontier rows are already swapped when the seal write aborts.
        val (feature, category) = a.syncedFeature()
        val setup = a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A1"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val head = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        assertFaultRollsBack("b", "at4",
            "CREATE TRIGGER at4_fail BEFORE INSERT ON sync_record_alignment BEGIN SELECT RAISE(ABORT, 'at4'); END",
            op = { b.sync.importPackage(pkg, USER) },
            retry = { db ->
                val summary = DeviceSyncService(db).importPackage(pkg, USER)
                assertEquals(1, summary.updates)
                assertEquals("A1", db.dao().feature(feature.id)!!.notes)
                assertEquals(setOf(head), frontierOf(db, SYNC_FEATURE, feature.id))
                assertSealAt(db, SYNC_FEATURE, feature.id, head)
                assertEquals(setOf(setup.packageId, pkg.packageId),
                    db.syncDao().imports(USER).map { it.packageId }.toSet())
                val after = fullDump(db)
                assertTrue(DeviceSyncService(db).importPackage(pkg, USER).duplicatePackage)
                assertEquals("a second retry changes nothing", after, fullDump(db))
            })
    }

    @Test fun at5FaultAtWorkspaceRowInsertRollsBackImport() = runBlocking {
        // An addition is the workspace-row insert write of an import.
        val category = a.addCategory("Timers")
        a.exportTo(b)
        val created = a.addFeature(category, "Second", notes = "created")
        val pkg = a.sync.exportPackage(USER)
        val head = frontierOf(a.db, SYNC_FEATURE, created.id).single()
        assertFaultRollsBack("b", "at5a",
            "CREATE TRIGGER at5a_fail BEFORE INSERT ON features BEGIN SELECT RAISE(ABORT, 'at5a'); END",
            op = { b.sync.importPackage(pkg, USER) },
            retry = { db ->
                val summary = DeviceSyncService(db).importPackage(pkg, USER)
                assertEquals(1, summary.additions)
                assertEquals("created", db.dao().feature(created.id)!!.notes)
                assertEquals(1, eventCount(db, SYNC_FEATURE, created.id))
                assertEquals(setOf(head), frontierOf(db, SYNC_FEATURE, created.id))
                assertSealAt(db, SYNC_FEATURE, created.id, head)
                val after = fullDump(db)
                assertTrue(DeviceSyncService(db).importPackage(pkg, USER).duplicatePackage)
                assertEquals("a second retry changes nothing", after, fullDump(db))
            })
    }

    @Test fun at5bFaultAtWorkspaceRowUpdateRollsBackImport() = runBlocking {
        // A fast-forward over an existing row is the workspace-row update write of an import.
        val (feature, category) = a.syncedFeature()
        val setup = a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A1"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val head = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        assertFaultRollsBack("b", "at5b",
            "CREATE TRIGGER at5b_fail BEFORE UPDATE ON features BEGIN SELECT RAISE(ABORT, 'at5b'); END",
            op = { b.sync.importPackage(pkg, USER) },
            retry = { db ->
                val summary = DeviceSyncService(db).importPackage(pkg, USER)
                assertEquals(1, summary.updates)
                assertEquals("A1", db.dao().feature(feature.id)!!.notes)
                assertEquals(setOf(head), frontierOf(db, SYNC_FEATURE, feature.id))
                assertSealAt(db, SYNC_FEATURE, feature.id, head)
                assertEquals(setOf(setup.packageId, pkg.packageId),
                    db.syncDao().imports(USER).map { it.packageId }.toSet())
                val after = fullDump(db)
                assertTrue(DeviceSyncService(db).importPackage(pkg, USER).duplicatePackage)
                assertEquals("a second retry changes nothing", after, fullDump(db))
            })
    }

    @Test fun at6FaultAtTombstoneWriteRollsBackImport() = runBlocking {
        // A deletion of content equal to the live row writes a tombstone during the import.
        val (feature, category) = a.syncedFeature()
        val setup = a.exportTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val pkg = a.sync.exportPackage(USER)
        val head = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        assertFaultRollsBack("b", "at6",
            "CREATE TRIGGER at6_fail BEFORE INSERT ON sync_tombstones BEGIN SELECT RAISE(ABORT, 'at6'); END",
            op = { b.sync.importPackage(pkg, USER) },
            retry = { db ->
                val summary = DeviceSyncService(db).importPackage(pkg, USER)
                assertEquals(1, summary.deletions)
                assertNull(db.dao().feature(feature.id))
                assertNotNull(db.syncDao().tombstone(SYNC_FEATURE, feature.id))
                assertEquals(setOf(head), frontierOf(db, SYNC_FEATURE, feature.id))
                assertSealAt(db, SYNC_FEATURE, feature.id, head)
                assertTrue(wireEvent(db, head).deleted)
                assertEquals(setOf(setup.packageId, pkg.packageId),
                    db.syncDao().imports(USER).map { it.packageId }.toSet())
                val after = fullDump(db)
                assertTrue(DeviceSyncService(db).importPackage(pkg, USER).duplicatePackage)
                assertEquals("a second retry changes nothing", after, fullDump(db))
            })
    }

    @Test fun at7FaultAtConflictWriteRollsBackImport() = runBlocking {
        // Concurrent edits create an event conflict; the abort lands at the conflict insert
        // after the incoming history was already ingested.
        val (feature, category) = a.syncedFeature()
        val setup = a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A1"), category.name)
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "B1"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val eventsBefore = eventCount(b.db, SYNC_FEATURE, feature.id)
        assertFaultRollsBack("b", "at7",
            "CREATE TRIGGER at7_fail BEFORE INSERT ON sync_conflicts BEGIN SELECT RAISE(ABORT, 'at7'); END",
            op = { b.sync.importPackage(pkg, USER) },
            retry = { db ->
                val summary = DeviceSyncService(db).importPackage(pkg, USER)
                assertEquals(1, summary.conflictsCreated)
                assertEquals("B1", db.dao().feature(feature.id)!!.notes)
                val conflict = db.syncDao().conflictList(USER).single()
                assertEquals(SyncConflict.OPEN, conflict.status)
                assertTrue(conflict.conflictKey.startsWith("event:"))
                assertEquals("the incoming history lands exactly once despite the abort",
                    eventsBefore + 1, eventCount(db, SYNC_FEATURE, feature.id))
                assertEquals(setOf(setup.packageId, pkg.packageId),
                    db.syncDao().imports(USER).map { it.packageId }.toSet())
                val after = fullDump(db)
                assertTrue(DeviceSyncService(db).importPackage(pkg, USER).duplicatePackage)
                assertEquals("a second retry changes nothing", after, fullDump(db))
            })
    }

    @Test fun at8FaultAtImportRecordWriteRollsBackImport() = runBlocking {
        // The import record is the last write of a successful apply: everything else (events,
        // edges, row, meta, head, seal, import state) is already written when it aborts.
        val (feature, category) = a.syncedFeature()
        val setup = a.exportTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "A1"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val head = frontierOf(a.db, SYNC_FEATURE, feature.id).single()
        assertFaultRollsBack("b", "at8",
            "CREATE TRIGGER at8_fail BEFORE INSERT ON sync_imports BEGIN SELECT RAISE(ABORT, 'at8'); END",
            op = { b.sync.importPackage(pkg, USER) },
            retry = { db ->
                val summary = DeviceSyncService(db).importPackage(pkg, USER)
                assertEquals(1, summary.updates)
                assertEquals("A1", db.dao().feature(feature.id)!!.notes)
                assertEquals(setOf(head), frontierOf(db, SYNC_FEATURE, feature.id))
                assertSealAt(db, SYNC_FEATURE, feature.id, head)
                assertEquals(setOf(setup.packageId, pkg.packageId),
                    db.syncDao().imports(USER).map { it.packageId }.toSet())
                assertEquals(pkg.packageId, db.syncDao().state()!!.lastImportPackageId)
                val after = fullDump(db)
                assertTrue(DeviceSyncService(db).importPackage(pkg, USER).duplicatePackage)
                assertEquals("a second retry changes nothing", after, fullDump(db))
            })
    }

    companion object {
        const val USER = 10L
        const val REPO = 42L
        const val REPO2 = 43L
    }
}
