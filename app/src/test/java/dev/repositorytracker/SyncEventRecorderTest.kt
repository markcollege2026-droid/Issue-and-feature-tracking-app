package dev.repositorytracker

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlinx.serialization.json.Json

/**
 * Coordinator tests for plan section 4 (CK, ID, PE, AT and TS rows of the section 9 matrix).
 * These are automated JVM/Robolectric tests; physical-device behaviour is covered separately.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class SyncEventRecorderTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val name = "sync-event-recorder-test.db"
    private lateinit var db: TrackerDatabase
    private lateinit var settings: Settings
    private lateinit var store: TrackerStore

    private val credentials = object : GithubCredentials {
        private val tokens = mutableMapOf((USER to false) to Credential("read-fixture"), (USER to true) to Credential("write-fixture"))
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

    private fun open() {
        db = Room.databaseBuilder(context, TrackerDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
            .build()
        val client = Retrofit.Builder().baseUrl("http://localhost/")
            .client(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
            .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
            .build()
        store = TrackerStore(db, client.create(GithubApi::class.java), credentials, settings,
            CredentialRefresh(client.create(DeviceApi::class.java)))
    }

    @Before fun setup() {
        context.deleteDatabase(name)
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        settings = Settings(context)
        runBlocking { settings.automatic(false); settings.account(null) }
        open()
    }

    @After fun teardown() {
        db.close()
        context.deleteDatabase(name)
    }

    private val recorder get() = SyncEventRecorder(db)
    private fun exec(sql: String) = db.openHelper.writableDatabase.execSQL(sql)

    private suspend fun claim(type: String, id: String) =
        db.syncEventDao().sources(USER, REPO, type, id).single()

    private suspend fun headEvent(type: String, id: String): WireEvent {
        val dao = db.syncEventDao()
        val head = dao.heads(USER, REPO, type, claim(type, id).logicalId).single()
        return StoredWireEventCodec.load(dao.event(head.eventId)!!, dao.parents(head.eventId))
    }

    private suspend fun headIds(type: String, id: String): Set<String> {
        val dao = db.syncEventDao()
        return dao.heads(USER, REPO, type, claim(type, id).logicalId).map { it.eventId }.toSet()
    }

    private suspend fun alignment(type: String, id: String) =
        db.syncEventDao().alignment(USER, REPO, type, id)

    private suspend fun eventCount(): Int = db.openHelper.readableDatabase
        .query("SELECT COUNT(*) FROM sync_events").use { it.moveToFirst(); it.getInt(0) }

    private fun sourceEventCount(type: String, id: String): Int = db.openHelper.readableDatabase
        .query("SELECT COUNT(*) FROM sync_events WHERE userId = $USER AND repoId = $REPO" +
            " AND recordType = '$type' AND sourceRecordId = '$id'")
        .use { it.moveToFirst(); it.getInt(0) }

    private suspend fun seedCategory(id: String, name: String, nameKey: String = "Add:$id") {
        db.dao().saveCategory(Category(id = id, userId = USER, repoId = REPO, name = name, nameKey = nameKey))
    }

    /** Full comparison of every table the coordinator may touch, for atomicity assertions. */
    private fun dumpAll(): String = buildString {
        for (table in listOf(
            "categories" to "userId, repoId, id",
            "features" to "userId, repoId, id",
            "heavy_bugs" to "userId, repoId, id",
            "sync_tombstones" to "recordType, recordId",
            "sync_meta" to "recordType, recordId",
            "sync_events" to "eventId",
            "sync_event_parents" to "eventId, parentEventId",
            "sync_event_heads" to "userId, repoId, recordType, logicalId, eventId",
            "sync_legacy_checkpoints" to "userId, repoId, recordType, sourceRecordId, checkpointKind",
            "sync_logical_identities" to "userId, repoId, recordType, logicalId",
            "sync_source_identities" to "userId, repoId, recordType, sourceRecordId",
            "sync_projections" to "userId, repoId, recordType, logicalId",
            "sync_record_alignment" to "userId, repoId, recordType, recordId",
            "sync_write_journal" to "userId, repoId, recordType, recordId",
        )) {
            appendLine("-- ${table.first}")
            db.openHelper.readableDatabase
                .query("SELECT * FROM ${table.first} ORDER BY ${table.second}").use { c ->
                    while (c.moveToNext()) {
                        appendLine((0 until c.columnCount).joinToString("|") { c.getString(it) ?: "<null>" })
                    }
                }
        }
    }

    // ---------------------------------------------------------------- legacy checkpoints

    @Test fun ck1LiveLegacyRecordGetsExactlyOneBaseline() = runBlocking {
        seedCategory("ck1-cat", "Legacy")
        recorder.local(setOf(USER)) { }
        val head = headEvent(SYNC_CATEGORY, "ck1-cat")
        assertEquals("checkpoint", head.operation)
        assertTrue(head.parents.isEmpty())
        assertTrue(head.ancestryUnknown)
        assertTrue(db.syncEventDao().event(head.eventId)!!.legacyOrigin)
        assertEquals(head.eventId, db.syncEventDao()
            .checkpoint(USER, REPO, SYNC_CATEGORY, "ck1-cat", "live", db.syncDao().device()!!.deviceId)!!.eventId)
        assertEquals(setOf(head.eventId), headIds(SYNC_CATEGORY, "ck1-cat"))
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    @Test fun ck2LegacyTombstoneGetsDeletedBaselineWithSnapshot() = runBlocking {
        // The payload's id must equal the tombstone's record ID or wire validation rejects it.
        val json = canonicalPayloadJson(SYNC_FEATURE,
            Feature(id = "ck2-feature", userId = USER, repoId = REPO, categoryId = "ck2-cat", title = "Gone", notes = "snapshot"))
        db.syncDao().saveTombstone(SyncTombstone(SYNC_FEATURE, "ck2-feature", USER, REPO, 1, 0, null, 1, "legacy", json))
        recorder.local(setOf(USER)) { }
        val head = headEvent(SYNC_FEATURE, "ck2-feature")
        assertEquals("checkpoint", head.operation)
        assertTrue(head.deleted)
        assertEquals(payloadJsonOf(SYNC_FEATURE, json), head.payload)
        assertEquals(head.eventId, db.syncEventDao()
            .checkpoint(USER, REPO, SYNC_FEATURE, "ck2-feature", "deleted", db.syncDao().device()!!.deviceId)!!.eventId)
    }

    @Test fun ck3RepeatedTransactionsAndReopenAddNoSecondBaseline() = runBlocking {
        seedCategory("ck3-cat", "Stable")
        recorder.local(setOf(USER)) { }
        val first = eventCount()
        val firstHead = headEvent(SYNC_CATEGORY, "ck3-cat").eventId
        recorder.local(setOf(USER)) { }
        recorder.local(setOf(USER)) { }
        assertEquals(first, eventCount())
        db.close(); open()
        recorder.local(setOf(USER)) { }
        assertEquals(first, eventCount())
        assertEquals(firstHead, headEvent(SYNC_CATEGORY, "ck3-cat").eventId)
        assertEquals(1, db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, "ck3-cat").size)
    }

    // D4-2 amendment: the deterministic logical ID makes the two installations share one
    // logical identity (the pre-Stage-4 text asserted they did not). Event IDs stay distinct.
    @Test fun ck4EqualPayloadsAcrossInstallationsShareOneLogicalIdentity() = runBlocking {
        // Fixed timestamps so both installations' canonical payloads are byte-identical.
        val same = Category(id = "ck4-cat", userId = USER, repoId = REPO, name = "Same content",
            nameKey = "Add:ck4-cat", sortOrder = 7, createdAt = 7)
        db.dao().saveCategory(same)
        recorder.local(setOf(USER)) { }
        val here = headEvent(SYNC_CATEGORY, "ck4-cat")
        val otherDb = Room.databaseBuilder(context, TrackerDatabase::class.java, "sync-event-recorder-second.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
            .build()
        try {
            otherDb.dao().saveCategory(same.copy(sortOrder = 7, createdAt = 7))
            runBlocking { SyncEventRecorder(otherDb).local(setOf(USER)) { } }
            val otherDao = otherDb.syncEventDao()
            val otherHead = otherDao.heads(USER, REPO, SYNC_CATEGORY,
                otherDao.sources(USER, REPO, SYNC_CATEGORY, "ck4-cat").single().logicalId).single()
            assertEquals(here.logicalId, otherHead.logicalId)
            assertNotEquals(here.eventId, otherHead.eventId)
            val other = StoredWireEventCodec.load(otherDao.event(otherHead.eventId)!!, otherDao.parents(otherHead.eventId))
            assertEquals(SyncPackageV3Codec.canonicalPayload(here.payload), SyncPackageV3Codec.canonicalPayload(other.payload))
        } finally {
            otherDb.close()
            context.deleteDatabase("sync-event-recorder-second.db")
        }
    }

    @Test fun lg1SameSourceSharesOneLogicalIdentityAcrossInstallations() = runBlocking {
        // LG1: the D4-2 claim is shared at baseline and stays shared after both installations
        // edit the same row differently — event IDs and payloads diverge, the claim does not.
        val same = Category(id = "lg1-cat", userId = USER, repoId = REPO, name = "Shared",
            nameKey = "Add:lg1-cat", sortOrder = 7, createdAt = 7)
        db.dao().saveCategory(same)
        recorder.local(setOf(USER)) { }
        val baseline = headEvent(SYNC_CATEGORY, "lg1-cat")
        val otherDb = Room.databaseBuilder(context, TrackerDatabase::class.java, "sync-event-recorder-second.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
            .build()
        try {
            otherDb.dao().saveCategory(same.copy())
            runBlocking { SyncEventRecorder(otherDb).local(setOf(USER)) { } }
            val otherDao = otherDb.syncEventDao()
            val otherBaseline = otherDao.heads(USER, REPO, SYNC_CATEGORY,
                otherDao.sources(USER, REPO, SYNC_CATEGORY, "lg1-cat").single().logicalId).single()
            assertEquals(baseline.logicalId, otherBaseline.logicalId)
            assertNotEquals(baseline.eventId, otherBaseline.eventId)
            val otherLoaded = StoredWireEventCodec.load(otherDao.event(otherBaseline.eventId)!!, otherDao.parents(otherBaseline.eventId))
            assertEquals(SyncPackageV3Codec.canonicalPayload(baseline.payload),
                SyncPackageV3Codec.canonicalPayload(otherLoaded.payload))
            // Divergent edits: each installation records its own child event under the same
            // logical identity; neither installation gains a second source claim.
            store.rename(db.syncDao().categoryById("lg1-cat")!!, "Edited here")
            runBlocking {
                otherDb.withTransaction {
                    otherDb.dao().saveCategory(same.copy(name = "Edited there", nameKey = "Add:edited there"))
                }
                SyncEventRecorder(otherDb).local(setOf(USER)) { }
            }
            val here = headEvent(SYNC_CATEGORY, "lg1-cat")
            // The raw rename settles as a gap boundary, which keeps the old head beside the
            // new one — read the shown event from the seal instead of expecting a single head.
            val otherSeal = otherDao.alignment(USER, REPO, SYNC_CATEGORY, "lg1-cat")!!
            val otherHead = StoredWireEventCodec.load(otherDao.event(otherSeal.eventId!!)!!,
                otherDao.parents(otherSeal.eventId!!))
            assertEquals(baseline.logicalId, here.logicalId)
            assertEquals(baseline.logicalId, otherHead.logicalId)
            assertNotEquals(baseline.eventId, here.eventId)
            assertNotEquals(baseline.eventId, otherHead.eventId)
            assertNotEquals(here.eventId, otherHead.eventId)
            assertEquals(1, db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, "lg1-cat").size)
            assertEquals(1, otherDao.sources(USER, REPO, SYNC_CATEGORY, "lg1-cat").size)
        } finally {
            otherDb.close()
            context.deleteDatabase("sync-event-recorder-second.db")
        }
    }

    /**
     * Build the pre-D4-2 state of one record: a random logical identity with a create and an
     * edit chain, a matching seal, and a pending raw rename in the journal (as an older build
     * plus an unrecorded write would leave it).
     */
    private suspend fun seedLegacyRandomLineage(): Pair<String, String> {
        // Install the journal triggers with a no-op run for an unused account first: the raw
        // write below must land in the journal exactly as it would on an existing installation.
        recorder.local(setOf(999L)) { }
        val random = uuid()
        val key = RecordKey(USER, REPO, SYNC_CATEGORY, "lg2-cat")
        val row = db.syncDao().categoryById("lg2-cat")!!
        val payload = payloadJsonOf(SYNC_CATEGORY, canonicalPayloadJson(SYNC_CATEGORY, row))
        val create = WireEvent(uuid(), WireSource(USER, REPO, SYNC_CATEGORY, "lg2-cat"), random,
            "create", emptyList(), false, payload, SyncPackageV3Codec.payloadHash(payload),
            "old-device", now(), false)
        val edit = WireEvent(uuid(), WireSource(USER, REPO, SYNC_CATEGORY, "lg2-cat"), random,
            "edit", listOf(create.eventId), false, payload, SyncPackageV3Codec.payloadHash(payload),
            "old-device", now(), false)
        db.withTransaction {
            val dao = db.syncEventDao()
            dao.insertLogicalIdentity(SyncLogicalIdentityRow(USER, REPO, SYNC_CATEGORY, random, now()))
            dao.insertSourceIdentity(SyncSourceIdentityRow(USER, REPO, SYNC_CATEGORY, "lg2-cat", random))
            dao.insertProjection(SyncProjectionRow(USER, REPO, SYNC_CATEGORY, random, "lg2-cat"))
            recorder.persist(create, false)
            recorder.persist(edit, false, create)
            dao.insertEventHead(SyncEventHeadRow(USER, REPO, SYNC_CATEGORY, random, edit.eventId))
            dao.upsertAlignment(SyncRecordAlignmentRow(USER, REPO, SYNC_CATEGORY, "lg2-cat",
                random, edit.eventId, encodeExpectedHeads(setOf(edit.eventId)), null))
            // An unrecorded write: the journal trigger fires without the coordinator running.
            db.dao().saveCategory(row.copy(name = "Edited", nameKey = "Add:edited"))
        }
        return random to edit.eventId
    }

    @Test fun lg2RebindKeepsEveryOldEventEdgeAndHead() = runBlocking {
        seedCategory("lg2-cat", "Old")
        val (random, oldShown) = seedLegacyRandomLineage()
        val before = eventCount()
        assertEquals(2, before) // the old lineage: create + edit, nothing else
        recorder.local(setOf(USER)) { }
        val dao = db.syncEventDao()
        val seal = alignment(SYNC_CATEGORY, "lg2-cat")!!
        val target = logicalIdFor(RecordKey(USER, REPO, SYNC_CATEGORY, "lg2-cat"))
        // The seal now names the deterministic identity and its own zero-parent boundary.
        assertEquals(target, seal.logicalId)
        assertNull(seal.reason)
        val boundary = StoredWireEventCodec.load(dao.event(seal.eventId!!)!!, dao.parents(seal.eventId!!))
        assertEquals("checkpoint", boundary.operation)
        assertTrue(boundary.parents.isEmpty())
        assertFalse(boundary.deleted)
        // The old lineage is untouched: every old event, edge and head is still stored, and
        // the unrecorded write's gap boundary stayed under the old identity (I4, D4-6).
        assertNotNull(dao.event(oldShown))
        val oldCreate = dao.parents(oldShown).single().parentEventId
        assertNotNull(dao.event(oldCreate))
        val oldHeads = dao.heads(USER, REPO, SYNC_CATEGORY, random).map { it.eventId }.toSet()
        assertTrue(oldShown in oldHeads)
        assertEquals(2, oldHeads.size) // the old edit head plus the unrecorded write's boundary
        assertEquals(before + 2, eventCount()) // old-gap boundary + rebind boundary
        // The gap boundary of the pending write is indexed against the old shown event, and
        // the rebind boundary against the boundary that replaced it.
        val oldGap = oldHeads.single { it != oldShown }
        assertEquals(oldGap, dao.checkpoint(USER, REPO, SYNC_CATEGORY, "lg2-cat",
            "gap:$oldShown", db.syncDao().device()!!.deviceId)!!.eventId)
        assertEquals(seal.eventId, dao.checkpoint(USER, REPO, SYNC_CATEGORY, "lg2-cat",
            "gap:$oldGap", db.syncDao().device()!!.deviceId)!!.eventId)
        // Frontier, claims and projection all moved together; the workspace is unchanged.
        assertEquals(setOf(seal.eventId), dao.heads(USER, REPO, SYNC_CATEGORY, target).map { it.eventId }.toSet())
        assertEquals(2, dao.sources(USER, REPO, SYNC_CATEGORY, "lg2-cat").size)
        assertEquals(target, dao.projectionForLocal(USER, REPO, SYNC_CATEGORY, "lg2-cat")!!.logicalId)
        assertEquals("Edited", db.syncDao().categoryById("lg2-cat")!!.name)
    }

    @Test fun lg3RebindIsIdempotentAcrossRunsAndReopen() = runBlocking {
        seedCategory("lg2-cat", "Old")
        seedLegacyRandomLineage()
        recorder.local(setOf(USER)) { }
        val dao = db.syncEventDao()
        val sealed = alignment(SYNC_CATEGORY, "lg2-cat")!!
        val count = eventCount()
        val claims = dao.sources(USER, REPO, SYNC_CATEGORY, "lg2-cat").size
        // Repeated coordinator runs change nothing: the seal already names the deterministic
        // identity, so no second boundary and no third source claim ever appear.
        recorder.local(setOf(USER)) { }
        recorder.local(setOf(USER)) { }
        assertEquals(count, eventCount())
        assertEquals(sealed, alignment(SYNC_CATEGORY, "lg2-cat"))
        assertEquals(claims, dao.sources(USER, REPO, SYNC_CATEGORY, "lg2-cat").size)
        db.close(); open()
        recorder.local(setOf(USER)) { }
        assertEquals(count, eventCount())
        assertEquals(sealed.eventId, alignment(SYNC_CATEGORY, "lg2-cat")!!.eventId)
        assertEquals(claims, db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, "lg2-cat").size)
    }

    @Test fun ck5FailedFirstChangeLeavesNoCheckpointEventHeadOrSeal() = runBlocking {
        seedCategory("ck5-cat", "Old")
        exec("CREATE TRIGGER ck5_fail BEFORE INSERT ON sync_events BEGIN SELECT RAISE(ABORT, 'ck5'); END")
        assertTrue(runCatching { recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("ck5-cat")!!, "New") } }.isFailure)
        exec("DROP TRIGGER ck5_fail")
        assertEquals("Old", db.syncDao().categoryById("ck5-cat")!!.name)
        assertTrue(db.syncEventDao().sources(USER, REPO, SYNC_CATEGORY, "ck5-cat").isEmpty())
        assertEquals(0, eventCount())
        assertNull(alignment(SYNC_CATEGORY, "ck5-cat"))
        // The seed predates trigger installation, and the failed transaction left no journal residue.
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    @Test fun ck6SchemaTwoImportedRecordBecomesBoundaryNotCreate() = runBlocking {
        // An imported update of an existing record: baseline first, then the legacy apply.
        seedCategory("ck6-old", "Before")
        recorder.local(setOf(USER)) { }
        val baseline = headEvent(SYNC_CATEGORY, "ck6-old").eventId
        val key = RecordKey(USER, REPO, SYNC_CATEGORY, "ck6-old")
        recorder.legacy(setOf(USER), "import:pkg-ck6", mapOf(key to null)) {
            db.dao().saveCategory(Category(id = "ck6-old", userId = USER, repoId = REPO, name = "Imported", nameKey = "Add:ck6-old"))
        }
        val dao = db.syncEventDao()
        val importedId = dao.heads(USER, REPO, SYNC_CATEGORY, claim(SYNC_CATEGORY, "ck6-old").logicalId)
            .single { it.eventId != baseline }.eventId
        val imported = StoredWireEventCodec.load(dao.event(importedId)!!, dao.parents(importedId))
        assertEquals("checkpoint", imported.operation)
        assertTrue(imported.parents.isEmpty())
        assertTrue(dao.event(imported.eventId)!!.legacyOrigin)
        assertEquals(imported.eventId, dao.checkpoint(USER, REPO, SYNC_CATEGORY, "ck6-old",
            "import:pkg-ck6", db.syncDao().device()!!.deviceId)!!.eventId)
        assertEquals(setOf(baseline, imported.eventId), headIds(SYNC_CATEGORY, "ck6-old"))

        // A brand-new record arriving by import also gets a boundary, never `create`.
        val newKey = RecordKey(USER, REPO, SYNC_CATEGORY, "ck6-new")
        recorder.legacy(setOf(USER), "import:pkg-ck6", mapOf(newKey to null)) {
            db.dao().saveCategory(Category(id = "ck6-new", userId = USER, repoId = REPO, name = "Fresh import", nameKey = "Add:ck6-new"))
        }
        val fresh = headEvent(SYNC_CATEGORY, "ck6-new")
        assertEquals("checkpoint", fresh.operation)
        assertTrue(fresh.parents.isEmpty())
        assertTrue(dao.checkpoint(USER, REPO, SYNC_CATEGORY, "ck6-new",
            "import:pkg-ck6", db.syncDao().device()!!.deviceId) != null)
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    @Test fun ck7UnrecordedXyXThroughDaoYieldsGapBoundary() = runBlocking {
        val x = Category(id = "ck7-cat", userId = USER, repoId = REPO, name = "X", nameKey = "Add:ck7")
        db.dao().saveCategory(x)
        recorder.local(setOf(USER)) { }
        val baseline = headEvent(SYNC_CATEGORY, "ck7-cat")
        db.dao().saveCategory(x.copy(name = "Y", nameKey = "Add:ck7"))
        db.dao().saveCategory(x.copy(name = "X", nameKey = "Add:ck7"))
        recorder.local(setOf(USER)) { }
        val gap = db.syncEventDao().checkpoint(USER, REPO, SYNC_CATEGORY, "ck7-cat",
            "gap:${baseline.eventId}", db.syncDao().device()!!.deviceId)!!.eventId
        val gapEvent = StoredWireEventCodec.load(db.syncEventDao().event(gap)!!, emptyList())
        assertEquals("checkpoint", gapEvent.operation)
        assertTrue(gapEvent.parents.isEmpty())
        assertEquals(baseline.payload, gapEvent.payload)
        assertEquals(setOf(baseline.eventId, gap), headIds(SYNC_CATEGORY, "ck7-cat"))
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    @Test fun ck8EventsWithoutSealArePreservedAndBounded() = runBlocking {
        seedCategory("ck8-cat", "Prototype")
        val source = WireSource(USER, REPO, SYNC_CATEGORY, "ck8-cat")
        val logical = uuid()
        val dao = db.syncEventDao()
        var prototypeHead = ""
        db.withTransaction {
            dao.insertLogicalIdentity(SyncLogicalIdentityRow(USER, REPO, SYNC_CATEGORY, logical, now()))
            dao.insertSourceIdentity(SyncSourceIdentityRow(USER, REPO, SYNC_CATEGORY, "ck8-cat", logical))
            dao.insertProjection(SyncProjectionRow(USER, REPO, SYNC_CATEGORY, logical, "ck8-cat"))
            val firstPayload = payloadJsonOf(SYNC_CATEGORY,
                canonicalPayloadJson(SYNC_CATEGORY, db.syncDao().categoryById("ck8-cat")!!))
            val first = WireEvent(uuid(), source, logical, "create", emptyList(), false, firstPayload,
                SyncPackageV3Codec.payloadHash(firstPayload), "prototype-device", now(), false)
            recorder.persist(first, false)
            dao.insertEventHead(SyncEventHeadRow(USER, REPO, SYNC_CATEGORY, logical, first.eventId))
            val secondPayload = payloadJsonOf(SYNC_CATEGORY, canonicalPayloadJson(
                SYNC_CATEGORY, db.syncDao().categoryById("ck8-cat")!!.copy(name = "Prototype v2")))
            val second = WireEvent(uuid(), source, logical, "edit", listOf(first.eventId), false, secondPayload,
                SyncPackageV3Codec.payloadHash(secondPayload), "prototype-device", now(), false)
            recorder.persist(second, false, first)
            assertTrue(dao.deleteHead(USER, REPO, SYNC_CATEGORY, logical, first.eventId) == 1)
            dao.insertEventHead(SyncEventHeadRow(USER, REPO, SYNC_CATEGORY, logical, second.eventId))
            prototypeHead = second.eventId
        }
        assertNull(alignment(SYNC_CATEGORY, "ck8-cat"))
        recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("ck8-cat")!!, "Bounded") }
        // Prototype events are untouched; the seal bounds them with a gap boundary, then the
        // local edit becomes a child of that boundary.
        assertNotNull(dao.event(prototypeHead))
        val gapId = dao.checkpoint(USER, REPO, SYNC_CATEGORY, "ck8-cat",
            "gap:$prototypeHead", db.syncDao().device()!!.deviceId)!!.eventId
        val gapEvent = StoredWireEventCodec.load(dao.event(gapId)!!, dao.parents(gapId))
        assertEquals("checkpoint", gapEvent.operation)
        assertTrue(gapEvent.parents.isEmpty())
        val heads = headIds(SYNC_CATEGORY, "ck8-cat")
        assertTrue(prototypeHead in heads)
        assertEquals(2, heads.size)
        val shownId = alignment(SYNC_CATEGORY, "ck8-cat")!!.eventId!!
        val shown = StoredWireEventCodec.load(dao.event(shownId)!!, dao.parents(shownId))
        assertEquals("edit", shown.operation)
        assertEquals(listOf(gapId), shown.parents)
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    @Test fun ck9UnencodableRecordIsMarkedAndCanBeEditedLater() = runBlocking {
        val huge = "x".repeat(SYNC_MAX_TEXT + 10)
        db.dao().saveCategory(Category(id = "ck9-cat", userId = USER, repoId = REPO, name = huge, nameKey = "Add:ck9"))
        recorder.local(setOf(USER)) { }
        val marked = alignment(SYNC_CATEGORY, "ck9-cat")!!
        assertTrue(marked.reason!!.startsWith("unrecordable:"))
        assertNull(marked.eventId)
        assertEquals(0, eventCount())
        recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("ck9-cat")!!, "small") }
        val sealed = alignment(SYNC_CATEGORY, "ck9-cat")!!
        assertNull(sealed.reason)
        assertTrue(sealed.eventId != null)
        assertEquals("small", db.syncDao().categoryById("ck9-cat")!!.name)
        assertEquals(1, headIds(SYNC_CATEGORY, "ck9-cat").size)
        assertEquals(sealed.eventId, db.syncEventDao().checkpoint(USER, REPO, SYNC_CATEGORY, "ck9-cat",
            "live", db.syncDao().device()!!.deviceId)!!.eventId)
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    // ---------------------------------------------------------------- event identity

    @Test fun id1OneCommittedChangeCreatesOneEventPerChangedRecord() = runBlocking {
        seedCategory("id1-cat", "First")
        recorder.local(setOf(USER)) { }
        val before = eventCount()
        val feature = Feature(userId = USER, repoId = REPO, categoryId = "id1-cat", title = "Target")
        recorder.local(setOf(USER)) {
            store.rename(db.syncDao().categoryById("id1-cat")!!, "Second")
            store.save(feature, "Second")
        }
        assertEquals(before + 2, eventCount())
        assertEquals("edit", headEvent(SYNC_CATEGORY, "id1-cat").operation)
        assertEquals("create", headEvent(SYNC_FEATURE, feature.id).operation)
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    @Test fun id2IdsAndEnvelopesIdenticalAfterReopen() = runBlocking {
        seedCategory("id2-cat", "First")
        recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("id2-cat")!!, "Second") }
        val head = headEvent(SYNC_CATEGORY, "id2-cat")
        val parents = db.syncEventDao().parents(head.eventId)
        db.close(); open()
        assertEquals(head, headEvent(SYNC_CATEGORY, "id2-cat"))
        assertEquals(parents, db.syncEventDao().parents(head.eventId))
    }

    @Test fun id3ObservingCommittedStateAgainAddsNoEvent() = runBlocking {
        seedCategory("id3-cat", "Once")
        recorder.local(setOf(USER)) { }
        val after = eventCount()
        recorder.local(setOf(USER)) { }
        assertEquals(after, eventCount())
        // A write made inside the coordinator whose content does not change records nothing (T4).
        recorder.local(setOf(USER)) { db.dao().saveCategory(db.syncDao().categoryById("id3-cat")!!) }
        assertEquals(after, eventCount())
        assertNull(alignment(SYNC_CATEGORY, "id3-cat")!!.reason)
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    @Test fun id5NestedCoordinatorWrapperRecordsOnce() = runBlocking {
        seedCategory("id5-cat", "Outer")
        recorder.local(setOf(USER)) { }
        val before = eventCount()
        recorder.local(setOf(USER)) {
            recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("id5-cat")!!, "Inner") }
        }
        assertEquals(before + 1, eventCount())
        assertEquals("edit", headEvent(SYNC_CATEGORY, "id5-cat").operation)
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    // ---------------------------------------------------------------- parent edges

    @Test fun pe1LocalEditNamesOnlyTheSealedEvent() = runBlocking {
        seedCategory("pe1-cat", "Sealed")
        recorder.local(setOf(USER)) { }
        val sealed = headEvent(SYNC_CATEGORY, "pe1-cat").eventId
        recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("pe1-cat")!!, "Edited") }
        val edit = headEvent(SYNC_CATEGORY, "pe1-cat")
        assertEquals("edit", edit.operation)
        assertEquals(listOf(sealed), edit.parents)
        assertEquals(1, db.syncEventDao().parents(edit.eventId).size)
        assertEquals(edit.eventId, alignment(SYNC_CATEGORY, "pe1-cat")!!.eventId)
    }

    @Test fun pe2EditingAForkedRecordKeepsEveryOtherHead() = runBlocking {
        seedCategory("pe2-cat", "Fork")
        recorder.local(setOf(USER)) { }
        val baseline = headEvent(SYNC_CATEGORY, "pe2-cat").eventId
        db.dao().saveCategory(Category(id = "pe2-cat", userId = USER, repoId = REPO, name = "Unrecorded", nameKey = "Add:pe2"))
        recorder.local(setOf(USER)) { }
        val gap = db.syncEventDao().checkpoint(USER, REPO, SYNC_CATEGORY, "pe2-cat",
            "gap:$baseline", db.syncDao().device()!!.deviceId)!!.eventId
        assertEquals(setOf(baseline, gap), headIds(SYNC_CATEGORY, "pe2-cat"))
        recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("pe2-cat")!!, "Recorded") }
        val heads = headIds(SYNC_CATEGORY, "pe2-cat")
        assertTrue(baseline in heads)
        assertFalse(gap in heads)
        assertEquals(2, heads.size)
        val shownId = alignment(SYNC_CATEGORY, "pe2-cat")!!.eventId!!
        val shown = StoredWireEventCodec.load(db.syncEventDao().event(shownId)!!, db.syncEventDao().parents(shownId))
        assertEquals("edit", shown.operation)
        assertEquals(listOf(gap), shown.parents)
    }

    @Test fun pe4SelfDuplicateAndMissingParentsAreRejected() = runBlocking {
        seedCategory("pe4-cat", "Graph")
        recorder.local(setOf(USER)) { }
        val head = headEvent(SYNC_CATEGORY, "pe4-cat")
        val payload = payloadJsonOf(SYNC_CATEGORY, canonicalPayloadJson(SYNC_CATEGORY, db.syncDao().categoryById("pe4-cat")!!))
        val selfParent = head.copy(parents = listOf(head.eventId))
        val duplicate = head.copy(parents = listOf(head.eventId, head.eventId))
        val fakeParent = head.copy(eventId = "fake0000", parents = listOf("fake0000"))
        // The shown head is a checkpoint, so the legacy marker matches; each case must fail
        // on its parent argument, before anything is written.
        db.withTransaction {
            assertTrue(runCatching { recorder.persist(selfParent, true, null) }.isFailure)
            assertTrue(runCatching { recorder.persist(duplicate, true, head) }.isFailure)
            assertTrue(runCatching { recorder.persist(head.copy(parents = listOf("missing-event")), true, null) }.isFailure)
            assertTrue(runCatching { recorder.persist(fakeParent, true, fakeParent) }.isFailure)
        }
        assertEquals(head, headEvent(SYNC_CATEGORY, "pe4-cat"))
        assertEquals(payload, payloadJsonOf(SYNC_CATEGORY, canonicalPayloadJson(SYNC_CATEGORY, db.syncDao().categoryById("pe4-cat")!!)))
    }

    @Test fun pe5RestoreIsANewEventWhoseParentIsTheDeletion() = runBlocking {
        seedCategory("pe5-cat", "Alive")
        val feature = Feature(userId = USER, repoId = REPO, categoryId = "pe5-cat", title = "Restore me")
        recorder.local(setOf(USER)) { store.save(feature, "Alive") }
        val created = headEvent(SYNC_FEATURE, feature.id).eventId
        recorder.local(setOf(USER)) { store.delete(listOf(db.dao().feature(feature.id)!!)) }
        val deletion = headEvent(SYNC_FEATURE, feature.id)
        assertEquals("delete", deletion.operation)
        assertEquals(listOf(created), deletion.parents)
        recorder.local(setOf(USER)) { store.save(feature, "Alive") }
        val restore = headEvent(SYNC_FEATURE, feature.id)
        assertEquals("restore", restore.operation)
        assertEquals(listOf(deletion.eventId), restore.parents)
        assertEquals(3, sourceEventCount(SYNC_FEATURE, feature.id))
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    // ---------------------------------------------------------------- atomicity

    private suspend fun assertAtomicRollback(triggerTable: String, label: String, op: suspend () -> Unit) {
        seedCategory("at-cat", "Atomic")
        recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("at-cat")!!, "Baseline") }
        val before = dumpAll()
        exec("CREATE TRIGGER ${label}_fail BEFORE INSERT ON $triggerTable BEGIN SELECT RAISE(ABORT, '$label'); END")
        try {
            assertTrue(runCatching { op() }.isFailure)
        } finally {
            exec("DROP TRIGGER ${label}_fail")
        }
        assertEquals(before, dumpAll())
        db.close(); open()
        assertEquals(before, dumpAll())
        assertEquals("Baseline", db.syncDao().categoryById("at-cat")!!.name)
    }

    @Test fun at1RollbackBeforeEventInsert() = runBlocking {
        assertAtomicRollback("sync_events", "at1") {
            recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("at-cat")!!, "Changed") }
        }
    }

    @Test fun at2RollbackAtParentInsert() = runBlocking {
        assertAtomicRollback("sync_event_parents", "at2") {
            recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("at-cat")!!, "Changed") }
        }
    }

    @Test fun at3RollbackAtHeadInsert() = runBlocking {
        assertAtomicRollback("sync_event_heads", "at3") {
            recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("at-cat")!!, "Changed") }
        }
    }

    @Test fun at4RollbackAtSealWriteAfterHead() = runBlocking {
        assertAtomicRollback("sync_record_alignment", "at4") {
            recorder.local(setOf(USER)) { store.rename(db.syncDao().categoryById("at-cat")!!, "Changed") }
        }
    }

    // ---------------------------------------------------------------- tombstones

    @Test fun ts1DeletionEventCarriesDecodableSnapshot() = runBlocking {
        seedCategory("ts1-cat", "Home")
        val feature = Feature(userId = USER, repoId = REPO, categoryId = "ts1-cat", title = "Snapshot", notes = "payload")
        recorder.local(setOf(USER)) { store.save(feature, "Home") }
        val before = db.dao().feature(feature.id)!!
        recorder.local(setOf(USER)) { store.delete(listOf(before)) }
        val deletion = headEvent(SYNC_FEATURE, feature.id)
        assertTrue(deletion.deleted)
        val decoded = decodeFeaturePayload(deletion.payload)
        assertEquals(before.title, decoded.title)
        assertEquals(before.notes, decoded.notes)
        assertEquals(before.id, decoded.id)
        val tombstone = db.syncDao().tombstone(SYNC_FEATURE, feature.id)!!
        assertEquals(SyncPackageV3Codec.canonicalPayload(payloadJsonOf(SYNC_FEATURE, tombstone.payloadJson)),
            SyncPackageV3Codec.canonicalPayload(deletion.payload))
    }

    @Test fun ts2DeleteThenRestoreGivesTwoNewEvents() = runBlocking {
        seedCategory("ts2-cat", "Home")
        val feature = Feature(userId = USER, repoId = REPO, categoryId = "ts2-cat", title = "Twice")
        recorder.local(setOf(USER)) { store.save(feature, "Home") }
        val created = headEvent(SYNC_FEATURE, feature.id).eventId
        recorder.local(setOf(USER)) { store.delete(listOf(db.dao().feature(feature.id)!!)) }
        val deleted = headEvent(SYNC_FEATURE, feature.id)
        recorder.local(setOf(USER)) { store.save(feature, "Home") }
        val restored = headEvent(SYNC_FEATURE, feature.id)
        assertEquals(created, db.syncEventDao().event(created)!!.eventId)
        assertNotEquals(created, deleted.eventId)
        assertNotEquals(deleted.eventId, restored.eventId)
        assertEquals(listOf(deleted.eventId), restored.parents)
        assertEquals(3, sourceEventCount(SYNC_FEATURE, feature.id))
        assertTrue(db.syncEventDao().allJournalEntries().isEmpty())
    }

    companion object {
        const val USER = 10L
        const val REPO = 42L
    }
}
