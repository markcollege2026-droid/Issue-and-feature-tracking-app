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
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_9, MIGRATION_6_9, MIGRATION_7_9, MIGRATION_8_9, MIGRATION_9_10).build()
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
        val featureOnly = full.copy(packageId = uuid(), records = full.records.filter { it.recordId == feature.id })
        val categoryOnly = full.copy(packageId = uuid(), records = full.records.filter { it.recordId == category.id })
        val first = b.sync.importPackage(featureOnly, USER)
        assertTrue(first.problems > 0)
        b.sync.importPackage(categoryOnly, USER)
        val retry = b.sync.importPackage(featureOnly, USER)
        assertFalse("The previously skipped record must be retryable", retry.duplicatePackage)
        assertNotNull(b.dao.feature(feature.id))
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
        a.sendTo(b)
        a.store.rename(alpha, "Gamma")
        a.store.rename(beta, "Alpha")
        val result = a.sendTo(b)
        assertEquals(0, result.problems)
        assertEquals("Gamma", b.db.syncDao().categoryById(alpha.id)!!.name)
        assertEquals("Alpha", b.db.syncDao().categoryById(beta.id)!!.name)
    }

    @Test fun sameNameCategoriesAutoReconcileOnImport() = runBlocking {
        // Interim two-phone behavior: "Timers" created independently on both devices is one
        // category. Import proceeds, the local ID stays canonical, and incoming features are
        // remapped onto it instead of the import blocking for manual review.
        val source = a.category("Timers")
        val feature = a.feature(source)
        val target = b.category("Timers")
        val result = a.sendTo(b)
        assertFalse(result.blocked)
        assertTrue(source.id != target.id)
        assertNotNull(a.db.syncDao().categoryById(source.id))
        assertEquals(listOf(target.id), b.dao.categories(USER).first().map { it.id })
        assertNull(b.db.syncDao().categoryById(source.id))
        assertEquals(target.id, b.dao.feature(feature.id)!!.categoryId)
        assertTrue(b.sync.openConflicts(USER).isEmpty())
    }

    @Test fun sameNameCategoryReconciliationConvergesBothDirections() = runBlocking {
        val source = a.category("Timers")
        a.feature(source)
        val target = b.category("Timers")
        b.feature(target)
        a.sendTo(b)
        b.sendTo(a)
        // Repeated syncs in both directions must not duplicate the category or its features.
        a.sendTo(b)
        b.sendTo(a)
        assertEquals(1, a.dao.categories(USER).first().size)
        assertEquals(1, b.dao.categories(USER).first().size)
        assertEquals(2, a.dao.features(USER).first().size)
        assertEquals(2, b.dao.features(USER).first().size)
        assertTrue(a.sync.openConflicts(USER).isEmpty())
        assertTrue(b.sync.openConflicts(USER).isEmpty())
    }

    @Test fun featureDeletionWithLocalDependentsIsBlockedInsteadOfUnlinking() = runBlocking {
        val category = a.category("Timers")
        val feature = a.feature(category)
        a.sendTo(b)
        val localBug = Bug(userId = USER, repoId = REPO, title = "Local bug", linkedItemId = feature.id)
        b.store.saveBug(localBug)
        a.store.delete(listOf(a.dao.feature(feature.id)!!))
        val pkg = a.sync.exportPackage(USER)
        val result = b.sync.importPackage(pkg, USER)
        assertTrue(result.blocked)
        assertNotNull(b.dao.feature(feature.id))
        assertEquals(feature.id, b.dao.bug(localBug.id)!!.linkedItemId)
        assertNull(b.db.syncDao().importById(pkg.packageId))
    }

    @Test fun replacementAndOldTombstoneImportWithoutDeletingReplacement() = runBlocking {
        val old = a.category("Timers")
        val target = a.category("Other")
        val feature = a.feature(old)
        a.sendTo(b)
        a.store.merge(old, target)
        val replacement = a.category("Timers")
        val exported = a.sync.exportPackage(USER)
        val summary = b.sync.importPackage(exported, USER)
        assertFalse(summary.blocked)
        assertNull(b.db.syncDao().categoryById(old.id))
        assertNotNull(b.db.syncDao().categoryById(replacement.id))
        assertEquals(target.id, b.dao.feature(feature.id)!!.categoryId)
        assertNotNull(b.db.syncDao().tombstone(SYNC_CATEGORY, old.id))
    }

    @Test fun replacementTrackedBugDoesNotAliasOrDeleteNewRecord() = runBlocking {
        val old = Bug(userId = USER, repoId = REPO, title = "Old", issueId = 777, issueNumber = 9)
        a.store.saveBug(old)
        a.sendTo(b)
        a.db.withTransaction {
            a.store.syncRecorder.tombstoneBug(a.dao.bug(old.id)!!)
            a.db.syncDao().deleteBugById(old.id)
        }
        val replacement = Bug(userId = USER, repoId = REPO, title = "New", issueId = 777, issueNumber = 9)
        a.store.saveBug(replacement)
        val summary = b.sync.importPackage(a.sync.exportPackage(USER), USER)
        assertFalse(summary.blocked)
        assertNull(b.dao.bug(old.id))
        assertEquals("New", b.dao.bug(replacement.id)!!.title)
        assertNotNull(b.db.syncDao().tombstone(SYNC_BUG, old.id))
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
    }

    @Test fun identicalHigherRevisionDoesNotInvalidateSubsequentExport() = runBlocking {
        val category = a.category("Timers")
        a.sendTo(b)
        a.store.rename(category, "Temporary")
        a.store.rename(category, "Timers")
        val incoming = a.sync.exportPackage(USER)
        b.sync.importPackage(incoming, USER)
        val meta = b.db.syncDao().meta(SYNC_CATEGORY, category.id)!!
        assertTrue(meta.baseRevision <= meta.revision)
        assertNotNull(b.sync.exportPackage(USER).records.single { it.recordId == category.id })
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
