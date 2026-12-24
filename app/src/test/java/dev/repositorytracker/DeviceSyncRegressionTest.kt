package dev.repositorytracker

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response

/** Integration regressions using two separate Room databases and the real sync service. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class DeviceSyncRegressionTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var settings: Settings
    private val devices = mutableListOf<Device>()
    private val a get() = devices[0]
    private val b get() = devices[1]

    private class FakeVault : GithubCredentials {
        private val tokens = mutableMapOf<Pair<Long, Boolean>, Credential>()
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

    private val api = object : GithubApi {
        override suspend fun user(auth: String) = Response.success(GithubUser(USER, "team"))
        override suspend fun repos(auth: String) = Response.success(emptyList<GithubRepo>())
        override suspend fun issues(auth: String, owner: String, repo: String) = Response.success(emptyList<GithubIssue>())
        override suspend fun repoPage(url: String, auth: String) = Response.success(emptyList<GithubRepo>())
        override suspend fun issuePage(url: String, auth: String) = Response.success(emptyList<GithubIssue>())
        override suspend fun createIssue(auth: String, owner: String, repo: String, body: NewIssue) =
            Response.success(GithubIssue(1, 1, body.title, url = "https://github.com/team/test/issues/1", state = "open"))
    }
    private val deviceApi = object : DeviceApi {
        override suspend fun refresh(client: String, refresh: String, grant: String) = Response.success(DeviceToken())
        override suspend fun code(client: String) = Response.success(DeviceChallenge())
        override suspend fun token(client: String, device: String, grant: String) = Response.success(DeviceToken())
    }

    private inner class Device(val label: String, val db: TrackerDatabase) {
        val dao get() = db.dao()
        val sync = DeviceSyncService(db)
        val store = TrackerStore(db, api, FakeVault(), settings, CredentialRefresh(deviceApi))
        suspend fun category(name: String) = store.createCategory(RepoKey(USER, REPO), name)
        suspend fun feature(category: Category): Feature {
            val row = Feature(userId = USER, repoId = REPO, categoryId = category.id, title = "Feature", notes = "original")
            store.save(row, category.name)
            return dao.feature(row.id)!!
        }
        suspend fun sendTo(other: Device) = other.sync.importPackage(sync.exportPackage(USER), USER)
    }

    @Before fun setup() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        settings = Settings(context)
        runBlocking {
            settings.automatic(false)
            settings.account(null)
            for (label in listOf("a", "b")) {
                val dbName = "sync-regression-$label.db"
                context.deleteDatabase(dbName)
                val db = Room.databaseBuilder(context, TrackerDatabase::class.java, dbName)
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5).build()
                val device = Device(label, db)
                devices += device
                device.sync.setDeviceIdForTests("device-$label")
                device.dao.saveUser(User(USER, "team", null))
                device.dao.saveRepos(listOf(Repo(USER, REPO, "team", "old-name", null, "private", null,
                    "https://github.com/team/old-name", 0, 0)))
            }
        }
    }

    @After fun teardown() {
        devices.forEach { it.db.close(); context.deleteDatabase("sync-regression-${it.label}.db") }
        devices.clear()
    }

    /** Close the device's handle and reopen the same database file for persisted-state asserts. */
    private fun reopenDevice(label: String): TrackerDatabase {
        devices.first { it.label == label }.db.close()
        return Room.databaseBuilder(context, TrackerDatabase::class.java, "sync-regression-$label.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
            .build()
    }

    @Test fun recreatingDeletedCategoryNameStillAllowsExport() = runBlocking {
        val old = a.category("Timers")
        val target = a.category("Other")
        a.store.merge(old, target)
        val replacement = a.category("Timers")
        assertTrue(old.id != replacement.id)
        val exported = a.sync.exportPackage(USER)
        assertTrue(exported.records.any { it.recordId == replacement.id })
        assertTrue(exported.tombstones.any { it.recordId == old.id })
    }

    @Test fun stalePackageDoesNotOverwriteCurrentRepositoryAddress() = runBlocking {
        val oldPackage = a.sync.exportPackage(USER)
        val current = b.dao.repo(USER, REPO)!!.copy(owner = "new-owner", name = "new-name",
            url = "https://github.com/new-owner/new-name")
        b.dao.saveRepos(listOf(current))
        b.sync.importPackage(oldPackage, USER)
        val after = b.dao.repo(USER, REPO)!!
        assertEquals(current.owner, after.owner)
        assertEquals(current.name, after.name)
        assertEquals(current.url, after.url)
        // Reopen B: the current repository address and the recorded stale import persist.
        val reopened = reopenDevice("b")
        try {
            val afterReopen = reopened.dao().repo(USER, REPO)!!
            assertEquals(current.owner, afterReopen.owner)
            assertEquals(current.name, afterReopen.name)
            assertEquals(current.url, afterReopen.url)
            assertNotNull("the stale import is recorded", reopened.syncDao().importById(oldPackage.packageId))
            assertEquals("exactly one import", 1, reopened.syncDao().imports(USER).size)
        } finally { reopened.close() }
    }

    @Test fun choosingImportedVersionCannotDiscardEditsMadeAfterConflictWasCreated() = runBlocking {
        val category = a.category("Timers")
        val feature = a.feature(category)
        a.sendTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "remote"), category.name)
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "local before conflict"), category.name)
        a.sendTo(b)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "new local edit"), category.name)
        val resolution = runCatching { b.sync.resolveConflict(conflict.id, keepLocal = false) }
        if (resolution.isSuccess) {
            val preserved = b.dao.feature(feature.id)?.notes == "new local edit" ||
                b.db.syncDao().conflictList(USER).any {
                    it.localPayloadJson?.contains("new local edit") == true || it.remotePayloadJson?.contains("new local edit") == true
                }
            assertTrue("A post-conflict local edit must be preserved or resolution must be refused", preserved)
        } else {
            assertTrue("A stale conflict should be rejected with a user-facing error", resolution.exceptionOrNull() is UserError)
            assertEquals("new local edit", b.dao.feature(feature.id)?.notes)
        }
        // Reopen B: the preserved row, its frontier and seal, the conflict outcome and both
        // delivered import records persist.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
            .map { it.eventId }.sorted()
        val rowBefore = b.dao.feature(feature.id)
        val statusBefore = b.db.syncDao().conflict(conflict.id)!!.status
        val reopened = reopenDevice("b")
        try {
            assertEquals("the row persists", rowBefore, reopened.dao().feature(feature.id))
            assertEquals("frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!
            assertTrue("the seal names a persisted head", sealRow.eventId in headsBefore)
            assertEquals("expected heads match the persisted frontier",
                encodeExpectedHeads(headsBefore.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
            assertEquals("conflict status persists", statusBefore,
                reopened.syncDao().conflict(conflict.id)!!.status)
            assertEquals("two delivered packages", 2, reopened.syncDao().imports(USER).size)
        } finally { reopened.close() }
    }

    @Test fun choosingLiveVersionOfDeleteEditConflictConvergesOnBothDevices() = runBlocking {
        val category = a.category("Timers")
        val feature = a.feature(category)
        a.sendTo(b)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "keep this edit"), category.name)
        a.sendTo(b)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        assertTrue(conflict.remoteDeleted)
        b.sync.resolveConflict(conflict.id, keepLocal = true)
        b.sendTo(a)
        assertEquals("keep this edit", a.dao.feature(feature.id)?.notes)
        assertTrue(a.sync.openConflicts(USER).none { it.recordId == feature.id })
    }

    @Test fun skippedRecordCanBeRetriedAfterItsDependencyArrives() = runBlocking {
        val category = a.category("Timers")
        val feature = a.feature(category)
        val full = a.sync.exportPackage(USER)
        // Stage 4 targeted corrections: a partial package must keep its records and its
        // event graph in step — the entry points reject any package whose sources disagree,
        // so each partial file carries exactly its own source's heads and events.
        fun only(recordType: String, recordId: String): SyncPackage {
            val source = WireSource(USER, REPO, recordType, recordId)
            val graph = full.eventGraph!!
            return full.copy(
                packageId = uuid(),
                records = full.records.filter { it.recordId == recordId },
                eventGraph = graph.copy(
                    heads = graph.heads.filter { head ->
                        graph.events.first { it.eventId == head.eventId }.source == source },
                    events = graph.events.filter { it.source == source }))
        }
        val featureOnly = only(SYNC_FEATURE, feature.id)
        val categoryOnly = only(SYNC_CATEGORY, category.id)
        val first = b.sync.importPackage(featureOnly, USER)
        assertTrue(first.problems > 0)
        b.sync.importPackage(categoryOnly, USER)
        val retry = b.sync.importPackage(featureOnly, USER)
        assertFalse("The previously skipped record must be retryable", retry.duplicatePackage)
        assertNotNull(b.dao.feature(feature.id))
        // §11(8): reopen B and prove the retried record, its dependency import, the
        // frontier and the seal persist with exact package IDs.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
            .map { it.eventId }.sorted()
        val reopened = reopenDevice("b")
        try {
            assertNotNull("the retried feature persists", reopened.dao().feature(feature.id))
            assertEquals("the frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!
            assertTrue("the seal names a persisted head", sealRow.eventId in headsBefore)
            assertEquals("the expected heads match the frontier",
                encodeExpectedHeads(headsBefore.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
            assertEquals("the exact imports are recorded",
                setOf(featureOnly.packageId, categoryOnly.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
        } finally { reopened.close() }
    }

    @Test fun resolvingConflictWithFullAncestryDoesNotBreakExport() = runBlocking {
        val category = a.category("Timers")
        val feature = a.feature(category)
        a.sendTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "remote branch"), category.name)
        repeat(SYNC_MAX_ANCESTORS_PER_RECORD + 1) { revision ->
            b.store.save(b.dao.feature(feature.id)!!.copy(notes = "local revision $revision"), category.name)
        }
        a.sendTo(b)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == feature.id }
        b.sync.resolveConflict(conflict.id, keepLocal = true)
        val exported = b.sync.exportPackage(USER)
        val resolved = exported.records.single { it.recordId == feature.id }
        assertNotNull(resolved.previousHash)
        assertTrue(resolved.previousHash == resolved.contentHash || resolved.previousHash in resolved.ancestorHashes)
        // Reopen B: the resolved row, its frontier and seal, the resolution and both
        // delivered import records persist.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
            .map { it.eventId }.sorted()
        val rowBefore = b.dao.feature(feature.id)
        val reopened = reopenDevice("b")
        try {
            assertEquals("the resolved row persists", rowBefore, reopened.dao().feature(feature.id))
            assertEquals("frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!
            assertTrue("the seal names a persisted head", sealRow.eventId in headsBefore)
            assertEquals("expected heads match the persisted frontier",
                encodeExpectedHeads(headsBefore.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
            assertEquals("the resolution persists", SyncConflict.RESOLVED,
                reopened.syncDao().conflict(conflict.id)!!.status)
            assertEquals("two delivered packages", 2, reopened.syncDao().imports(USER).size)
        } finally { reopened.close() }
    }

    @Test fun reconciledCategoryIdentitySurvivesRenameOnOtherDevice() = runBlocking {
        val remote = a.category("Timers")
        val local = b.category("Timers")
        assertTrue(remote.id != local.id)
        a.sendTo(b)
        b.sync.openConflicts(USER).filter { it.recordType == SYNC_CATEGORY }.forEach {
            b.sync.resolveConflict(it.id, keepLocal = true)
        }
        a.store.rename(remote, "Schedules")
        a.sendTo(b)
        val categories = b.dao.categories(USER).first().filter { it.repoId == REPO }
        assertEquals(1, categories.size)
        assertEquals(local.id, categories.single().id)
        assertEquals("Schedules", categories.single().name)
    }

    @Test fun changedPreviewRequiresAnotherConfirmation() = runBlocking {
        val category = a.category("Timers")
        val feature = a.feature(category)
        a.sendTo(b)
        a.store.save(a.dao.feature(feature.id)!!.copy(notes = "remote"), category.name)
        val pkg = a.sync.exportPackage(USER)
        val preview = b.sync.preview(pkg, USER)
        b.store.save(b.dao.feature(feature.id)!!.copy(notes = "local after preview"), category.name)
        val result = runCatching { b.sync.importPackage(pkg, USER, preview) }
        assertTrue(result.exceptionOrNull() is SyncPreviewChangedException)
        assertEquals("local after preview", b.dao.feature(feature.id)!!.notes)
        assertNull(b.db.syncDao().importById(pkg.packageId))
        val refreshed = (result.exceptionOrNull() as SyncPreviewChangedException).updatedPlan
        val summary = b.sync.importPackage(pkg, USER, refreshed)
        assertEquals(1, summary.conflictsCreated)
        assertEquals("local after preview", b.dao.feature(feature.id)!!.notes)
        // Reopen B: the preserved local row, the open conflict, the untouched frontier and
        // seal and the refreshed import record persist.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
            .map { it.eventId }.sorted()
        val reopened = reopenDevice("b")
        try {
            assertEquals("local after preview", reopened.dao().feature(feature.id)!!.notes)
            assertNotNull("the refreshed import is recorded", reopened.syncDao().importById(pkg.packageId))
            assertEquals("setup plus this package", 2, reopened.syncDao().imports(USER).size)
            assertTrue("the conflict persists", reopened.syncDao().conflictList(USER)
                .any { it.recordId == feature.id && it.status == SyncConflict.OPEN })
            assertEquals("frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!
            assertTrue("the seal names a persisted head", sealRow.eventId in headsBefore)
            assertEquals("expected heads match the persisted frontier",
                encodeExpectedHeads(headsBefore.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
        } finally { reopened.close() }
    }

    @Test fun recordIdentifierCannotOverwriteAnotherAccount() = runBlocking {
        val incoming = a.category("Incoming")
        val foreign = Category(id = incoming.id, userId = 11, repoId = REPO, name = "Foreign",
            nameKey = "Add:foreign", type = ADD)
        b.dao.saveCategory(foreign)
        val pkg = a.sync.exportPackage(USER)
        val result = runCatching { b.sync.importPackage(pkg, USER) }
        assertTrue(result.exceptionOrNull() is SyncRejectException)
        assertEquals(foreign, b.db.syncDao().categoryById(foreign.id))
        assertNull(b.db.syncDao().importById(pkg.packageId))
        // §11(8): reopen and prove the refused cross-account import wrote nothing.
        val reopened = reopenDevice("b")
        try {
            assertEquals("the foreign row is untouched", foreign,
                reopened.syncDao().categoryById(foreign.id))
            assertNull("no import record", reopened.syncDao().importById(pkg.packageId))
            assertTrue("no imports at all", reopened.syncDao().imports(USER).isEmpty())
        } finally { reopened.close() }
    }

    @Test fun conflictResolutionRechecksDeletedDependency() = runBlocking {
        val category = a.category("Timers")
        val feature = a.feature(category)
        val bug = Bug(userId = USER, repoId = REPO, title = "Bug")
        a.store.saveBug(bug)
        a.sendTo(b)
        a.store.saveBug(a.dao.bug(bug.id)!!.copy(notes = "remote", linkedItemId = feature.id))
        b.store.saveBug(b.dao.bug(bug.id)!!.copy(notes = "local"))
        a.sendTo(b)
        val conflict = b.sync.openConflicts(USER).single { it.recordId == bug.id }
        b.store.delete(listOf(b.dao.feature(feature.id)!!))
        val result = runCatching { b.sync.resolveConflict(conflict.id, keepLocal = false) }
        assertTrue(result.exceptionOrNull() is UserError)
        assertEquals("local", b.dao.bug(bug.id)!!.notes)
        assertNull(b.dao.bug(bug.id)!!.linkedItemId)
        assertEquals(SyncConflict.OPEN, b.db.syncDao().conflict(conflict.id)!!.status)
        // Reopen B: the local bug row, the deleted feature, the bug's frontier and seal, the
        // open conflict and both delivered import records persist.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_BUG, bug.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_BUG, claim.logicalId)
            .map { it.eventId }.sorted()
        val bugBefore = b.dao.bug(bug.id)
        val reopened = reopenDevice("b")
        try {
            assertEquals("the local bug persists", bugBefore, reopened.dao().bug(bug.id))
            assertNull("the feature stays deleted", reopened.dao().feature(feature.id))
            assertEquals("frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_BUG, claim.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_BUG, bug.id)!!
            assertTrue("the seal names a persisted head", sealRow.eventId in headsBefore)
            assertEquals("expected heads match the persisted frontier",
                encodeExpectedHeads(headsBefore.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
            assertEquals("the conflict stays open", SyncConflict.OPEN,
                reopened.syncDao().conflict(conflict.id)!!.status)
            assertEquals("two delivered packages", 2, reopened.syncDao().imports(USER).size)
        } finally { reopened.close() }
    }

    @Test fun generatingExportDoesNotClaimItWasSaved() = runBlocking {
        val exported = a.sync.createExport(USER)
        assertEquals(0L, a.db.syncDao().state()?.lastExportAt ?: 0L)
        a.sync.recordExport(exported.pkg.packageId, 1234L)
        assertEquals(1234L, a.db.syncDao().state()!!.lastExportAt)
        assertEquals(exported.pkg.packageId, a.db.syncDao().state()!!.lastExportPackageId)
    }

    @Test fun renameCanReuseNameFreedByAnotherRename() = runBlocking {
        val alpha = a.category("Alpha")
        val beta = a.category("Beta")
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
        a.store.rename(alpha, "Gamma")
        a.store.rename(beta, "Alpha")
        val secondPkg = a.sync.exportPackage(USER)
        val result = b.sync.importPackage(secondPkg, USER)
        assertEquals(0, result.problems)
        assertEquals("Gamma", b.db.syncDao().categoryById(alpha.id)!!.name)
        assertEquals("Alpha", b.db.syncDao().categoryById(beta.id)!!.name)
        // §11(8): reopen B and prove both renames, the frontier, the seal and the exact
        // imports persist.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, alpha.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
            .map { it.eventId }.sorted()
        val reopened = reopenDevice("b")
        try {
            assertEquals("Gamma", reopened.syncDao().categoryById(alpha.id)!!.name)
            assertEquals("Alpha", reopened.syncDao().categoryById(beta.id)!!.name)
            assertEquals("the exact imports are recorded", setOf(setupPkg.packageId, secondPkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
            assertEquals("the frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_CATEGORY, alpha.id)!!
            assertTrue("the seal names a persisted head", sealRow.eventId in headsBefore)
            assertEquals("the expected heads match the frontier",
                encodeExpectedHeads(headsBefore.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
        } finally { reopened.close() }
    }

    @Test fun differentCategoryIdsWithSameNameAreNotSilentlyMerged() = runBlocking {
        val source = a.category("Timers")
        val target = b.category("Timers")
        val pkg = a.sync.exportPackage(USER)
        val result = b.sync.importPackage(pkg, USER)
        assertTrue(result.blocked)
        assertTrue(source.id != target.id)
        assertNotNull(a.db.syncDao().categoryById(source.id))
        assertNotNull(b.db.syncDao().categoryById(target.id))
        assertNull(b.db.syncDao().categoryById(source.id))
        // §11(8): reopen B and prove the blocked delivery wrote nothing.
        val reopened = reopenDevice("b")
        try {
            assertNull("the blocked source category was not applied", reopened.syncDao().categoryById(source.id))
            assertNotNull("B's own category survives", reopened.syncDao().categoryById(target.id))
            assertNull("no import record for the blocked package", reopened.syncDao().importById(pkg.packageId))
            assertTrue("no imports at all", reopened.syncDao().imports(USER).isEmpty())
        } finally { reopened.close() }
    }

    @Test fun featureDeletionWithLocalDependentsIsBlockedInsteadOfUnlinking() = runBlocking {
        val category = a.category("Timers")
        val feature = a.feature(category)
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
        val localBug = Bug(userId = USER, repoId = REPO, title = "Local bug", linkedItemId = feature.id)
        b.store.saveBug(localBug)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val pkg = a.sync.exportPackage(USER)
        val result = b.sync.importPackage(pkg, USER)
        assertTrue(result.blocked)
        assertNotNull(b.dao.feature(feature.id))
        assertEquals(feature.id, b.dao.bug(localBug.id)!!.linkedItemId)
        assertNull(b.db.syncDao().importById(pkg.packageId))
        // §11(8): reopen B and prove the blocked deletion left the rows, frontier, seal
        // and import list exactly as they were.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_FEATURE, feature.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
            .map { it.eventId }.sorted()
        val reopened = reopenDevice("b")
        try {
            assertNotNull("the feature survives the blocked deletion", reopened.dao().feature(feature.id))
            assertEquals("the local bug keeps its link", feature.id,
                reopened.dao().bug(localBug.id)!!.linkedItemId)
            assertNull("no import record for the blocked package", reopened.syncDao().importById(pkg.packageId))
            assertEquals("only the setup import is recorded", setOf(setupPkg.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
            assertEquals("the frontier is untouched", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_FEATURE, claim.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_FEATURE, feature.id)!!
            assertTrue("the seal names a persisted head", sealRow.eventId in headsBefore)
            assertEquals("the expected heads match the frontier",
                encodeExpectedHeads(headsBefore.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
        } finally { reopened.close() }
    }

    @Test fun replacementAndOldTombstoneImportWithoutDeletingReplacement() = runBlocking {
        val old = a.category("Timers")
        val target = a.category("Other")
        val feature = a.feature(old)
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
        a.store.merge(old, target)
        val replacement = a.category("Timers")
        val exported = a.sync.exportPackage(USER)
        val summary = b.sync.importPackage(exported, USER)
        assertFalse(summary.blocked)
        assertNull(b.db.syncDao().categoryById(old.id))
        assertNotNull(b.db.syncDao().categoryById(replacement.id))
        assertEquals(target.id, b.dao.feature(feature.id)!!.categoryId)
        assertNotNull(b.db.syncDao().tombstone(SYNC_CATEGORY, old.id))
        // §11(8): reopen B and prove the tombstone, replacement, moved dependent,
        // frontier, seal and exact imports persist.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, target.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
            .map { it.eventId }.sorted()
        val reopened = reopenDevice("b")
        try {
            assertNull("the old category stays deleted", reopened.syncDao().categoryById(old.id))
            assertNotNull("the replacement persists", reopened.syncDao().categoryById(replacement.id))
            assertEquals("the feature moves to the target", target.id,
                reopened.dao().feature(feature.id)!!.categoryId)
            assertNotNull("the tombstone persists", reopened.syncDao().tombstone(SYNC_CATEGORY, old.id))
            assertEquals("the exact imports are recorded", setOf(setupPkg.packageId, exported.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
            assertEquals("the frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_CATEGORY, target.id)!!
            assertTrue("the seal names a persisted head", sealRow.eventId in headsBefore)
            assertEquals("the expected heads match the frontier",
                encodeExpectedHeads(headsBefore.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
        } finally { reopened.close() }
    }

    @Test fun replacementTrackedBugDoesNotAliasOrDeleteNewRecord() = runBlocking {
        val old = Bug(userId = USER, repoId = REPO, title = "Old", issueId = 777, issueNumber = 9)
        a.store.saveBug(old)
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
        a.db.withTransaction {
            a.store.syncRecorder.tombstoneBug(a.dao.bug(old.id)!!)
            a.db.syncDao().deleteBugById(old.id)
        }
        val replacement = Bug(userId = USER, repoId = REPO, title = "New", issueId = 777, issueNumber = 9)
        a.store.saveBug(replacement)
        val exported = a.sync.exportPackage(USER)
        val summary = b.sync.importPackage(exported, USER)
        assertFalse(summary.blocked)
        assertNull(b.dao.bug(old.id))
        assertEquals("New", b.dao.bug(replacement.id)!!.title)
        assertNotNull(b.db.syncDao().tombstone(SYNC_BUG, old.id))
        // §11(8): reopen B and prove the old tombstone, replacement row, frontier, seal
        // and exact imports persist.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_BUG, replacement.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_BUG, claim.logicalId)
            .map { it.eventId }.sorted()
        val reopened = reopenDevice("b")
        try {
            assertNull("the old bug stays deleted", reopened.dao().bug(old.id))
            assertEquals("New", reopened.dao().bug(replacement.id)!!.title)
            assertNotNull("the tombstone persists", reopened.syncDao().tombstone(SYNC_BUG, old.id))
            assertEquals("the exact imports are recorded", setOf(setupPkg.packageId, exported.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
            assertEquals("the frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_BUG, claim.logicalId)
                    .map { it.eventId }.sorted())
            val sealRow = reopened.syncEventDao().alignment(USER, REPO, SYNC_BUG, replacement.id)!!
            assertTrue("the seal names a persisted head", sealRow.eventId in headsBefore)
            assertEquals("the expected heads match the frontier",
                encodeExpectedHeads(headsBefore.toSet()), sealRow.expectedHeads)
            assertNull("the seal is not faulted", sealRow.reason)
        } finally { reopened.close() }
    }

    @Test fun reusedPackageIdWithDifferentContentsIsRejected() = runBlocking {
        val category = a.category("Timers")
        a.feature(category)
        val pkg = a.sync.exportPackage(USER)
        b.sync.importPackage(pkg, USER)
        val changed = pkg.copy(createdAt = pkg.createdAt + 1)
        assertTrue(runCatching { b.sync.preview(changed, USER) }.exceptionOrNull() is SyncRejectException)
        assertTrue(runCatching { b.sync.importPackage(changed, USER) }.exceptionOrNull() is SyncRejectException)
        assertEquals(1, b.dao.categories(USER).first().size)
        // §11(8): reopen B and prove the rejected re-use wrote nothing further.
        val reopened = reopenDevice("b")
        try {
            assertEquals("exactly one recorded import", 1, reopened.syncDao().imports(USER).size)
            assertNotNull("the first import persists", reopened.syncDao().importById(pkg.packageId))
            assertEquals("one category", 1, reopened.dao().categories(USER).first().size)
        } finally { reopened.close() }
    }

    @Test fun identicalHigherRevisionDoesNotInvalidateSubsequentExport() = runBlocking {
        val category = a.category("Timers")
        val setupPkg = a.sync.exportPackage(USER)
        b.sync.importPackage(setupPkg, USER)
        a.store.rename(category, "Temporary")
        a.store.rename(category, "Timers")
        val incoming = a.sync.exportPackage(USER)
        b.sync.importPackage(incoming, USER)
        val meta = b.db.syncDao().meta(SYNC_CATEGORY, category.id)!!
        assertTrue(meta.baseRevision <= meta.revision)
        assertNotNull(b.sync.exportPackage(USER).records.single { it.recordId == category.id })
        // §11(8): reopen B and prove the meta bookkeeping, name, frontier and exact
        // imports persist.
        val claim = b.db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, category.id).single()
        val headsBefore = b.db.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
            .map { it.eventId }.sorted()
        val reopened = reopenDevice("b")
        try {
            assertEquals("Timers", reopened.syncDao().categoryById(category.id)!!.name)
            val metaAfter = reopened.syncDao().meta(SYNC_CATEGORY, category.id)!!
            assertTrue(metaAfter.baseRevision <= metaAfter.revision)
            assertEquals("the exact imports are recorded", setOf(setupPkg.packageId, incoming.packageId),
                reopened.syncDao().imports(USER).map { it.packageId }.toSet())
            assertEquals("the frontier persists", headsBefore,
                reopened.syncEventDao().heads(USER, REPO, SYNC_CATEGORY, claim.logicalId)
                    .map { it.eventId }.sorted())
        } finally { reopened.close() }
    }

    @Test fun delayedIntermediateVersionMustNotUndoRepeatedContent() = runBlocking {
        val category = a.category("Timers")
        a.sendTo(b)
        a.store.rename(category, "Temporary")
        val intermediate = a.sync.exportPackage(USER)
        a.store.rename(category, "Timers")
        b.sync.importPackage(a.sync.exportPackage(USER), USER)
        b.sync.importPackage(intermediate, USER)
        assertEquals("Timers", b.db.syncDao().categoryById(category.id)!!.name)
    }

    companion object {
        private const val USER = 10L
        private const val REPO = 42L
    }
}
